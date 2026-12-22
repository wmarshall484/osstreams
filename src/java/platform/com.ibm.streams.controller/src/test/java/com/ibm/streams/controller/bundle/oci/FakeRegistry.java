/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.bundle.oci;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLContext;

/**
 * A plain-HTTP OCI registry on the JDK's HTTP server, for tests: manifests by tag and digest,
 * blobs, optionally Basic or Bearer (token) authentication, a redirect of blobs to another server,
 * corrupted blobs. Counts the requests.
 */
public class FakeRegistry implements AutoCloseable {

  public enum Auth {
    NONE,
    BASIC,
    BEARER
  }

  public static final String USER = "robot";
  public static final String PASSWORD = "s3cret";
  public static final String SERVICE = "fake-registry";
  private static final ObjectMapper MAPPER = new ObjectMapper();

  private final HttpServer server;
  private final Map<String, byte[]> blobs = new ConcurrentHashMap<>();
  private final Map<String, byte[]> manifests = new ConcurrentHashMap<>();
  private final Map<String, String> manifestTypes = new ConcurrentHashMap<>();
  private final Map<String, byte[]> corrupted = new ConcurrentHashMap<>();

  public volatile Auth auth = Auth.NONE;
  /* The token endpoint wants the credentials (a private repository). */
  public volatile boolean tokenNeedsCredentials = false;
  /* The token endpoint answers {"access_token": ...} instead of {"token": ...}. */
  public volatile boolean accessToken = false;
  /* Blobs are redirected to this base URL (another server) when set. */
  public volatile String blobRedirect;
  /* Answers every request with 503 (an outage) when set. */
  public volatile boolean down = false;

  public final AtomicInteger manifestRequests = new AtomicInteger();
  /* HEAD requests, of manifests and blobs (not counted in manifestRequests and blobRequests). */
  public final AtomicInteger headRequests = new AtomicInteger();
  public final AtomicInteger blobRequests = new AtomicInteger();
  public final AtomicInteger tokenRequests = new AtomicInteger();
  public final AtomicInteger storageRequests = new AtomicInteger();
  /* The Authorization header of every request to /storage/ ("" when there was none). */
  public final List<String> storageAuthorizations = new CopyOnWriteArrayList<>();
  /* The query of every token request. */
  public final List<String> tokenQueries = new CopyOnWriteArrayList<>();

  private final String token = "token-" + System.nanoTime();

  public FakeRegistry() throws IOException {
    this(null);
  }

  /**
   * A registry served with HTTPS with that TLS context (its certificate), or plain HTTP if null.
   */
  public FakeRegistry(SSLContext tls) throws IOException {
    var address = new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
    if (tls != null) {
      var https = HttpsServer.create(address, 0);
      https.setHttpsConfigurator(new HttpsConfigurator(tls));
      server = https;
    } else {
      server = HttpServer.create(address, 0);
    }
    server.createContext("/v2/", this::registry);
    server.createContext("/token", this::token);
    server.createContext("/storage/", this::storage);
    server.start();
  }

  /** host:port of the registry. */
  public String authority() {
    return "127.0.0.1:" + server.getAddress().getPort();
  }

  public String url(String repositoryAndReference) {
    return "oci://" + authority() + "/" + repositoryAndReference;
  }

  @Override
  public void close() {
    server.stop(0);
  }

  /** Stores a blob and returns its digest. */
  public String putBlob(byte[] content) {
    var digest = Digest.sha256(content).toString();
    blobs.put(digest, content);
    return digest;
  }

  /** Forgets the blob of that digest (a garbage collection). */
  public void deleteBlob(String digest) {
    blobs.remove(digest);
  }

  /** Forgets the manifest of that reference (tag or digest) of the repository. */
  public void deleteManifest(String repository, String reference) {
    manifests.remove(repository + "@" + reference);
    manifestTypes.remove(repository + "@" + reference);
  }

  /** Serves other content for the blob of that digest. */
  public void corrupt(String digest, byte[] content) {
    corrupted.put(digest, content);
  }

  /** Stores a manifest under its digest and the tag (if not null), returns its digest. */
  public String putManifest(String repository, String tag, String json, String mediaType) {
    var bytes = json.getBytes(StandardCharsets.UTF_8);
    var digest = Digest.sha256(bytes).toString();
    putManifestAs(repository, digest, bytes, mediaType);
    if (tag != null) {
      putManifestAs(repository, tag, bytes, mediaType);
    }
    return digest;
  }

  /** Stores the bytes as the manifest of that reference, whatever their digest. */
  public void putManifestAs(String repository, String reference, byte[] bytes, String mediaType) {
    manifests.put(repository + "@" + reference, bytes);
    manifestTypes.put(repository + "@" + reference, mediaType);
  }

  /** An OCI image manifest as oras makes it: empty config, these layers. */
  public static String manifestJson(List<Map<String, Object>> layers) {
    var manifest = new HashMap<String, Object>();
    manifest.put("schemaVersion", 2);
    manifest.put("mediaType", OciManifest.OCI_MANIFEST);
    manifest.put("artifactType", "application/vnd.osstreams.bundle.test");
    manifest.put(
        "config",
        Map.of(
            "mediaType",
            "application/vnd.oci.empty.v1+json",
            "digest",
            "sha256:44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a",
            "size",
            2));
    manifest.put("layers", layers);
    try {
      return MAPPER.writeValueAsString(manifest);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  public static Map<String, Object> layer(String mediaType, byte[] content, String title) {
    var layer = new HashMap<String, Object>();
    layer.put("mediaType", mediaType);
    layer.put("digest", Digest.sha256(content).toString());
    layer.put("size", content.length);
    if (title != null) {
      layer.put("annotations", Map.of("org.opencontainers.image.title", title));
    }
    return layer;
  }

  /** Pushes a one-layer bundle artifact under the tag; returns the manifest digest. */
  public String push(String repository, String tag, byte[] content, String mediaType) {
    putBlob(content);
    var json = manifestJson(List.of(layer(mediaType, content, "app.sab")));
    return putManifest(repository, tag, json, OciManifest.OCI_MANIFEST);
  }

  private static void send(HttpExchange ex, int status, String contentType, byte[] body)
      throws IOException {
    if (contentType != null) {
      ex.getResponseHeaders().set("Content-Type", contentType);
    }
    if ("HEAD".equals(ex.getRequestMethod())) {
      ex.getResponseHeaders().set("Content-Length", Integer.toString(body.length));
      ex.sendResponseHeaders(status, -1);
      ex.close();
      return;
    }
    ex.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
    if (body.length > 0) {
      try (var out = ex.getResponseBody()) {
        out.write(body);
      }
    }
    ex.close();
  }

  private static void error(HttpExchange ex, int status, String code) throws IOException {
    var body = "{\"errors\":[{\"code\":\"" + code + "\",\"message\":\"" + code + "\"}]}";
    send(ex, status, "application/json", body.getBytes(StandardCharsets.UTF_8));
  }

  private String basic() {
    var pair = USER + ":" + PASSWORD;
    return "Basic " + Base64.getEncoder().encodeToString(pair.getBytes(StandardCharsets.UTF_8));
  }

  /* True if the request may proceed; else it answered 401 with a challenge. */
  private boolean authorized(HttpExchange ex, String repository) throws IOException {
    var given = ex.getRequestHeaders().getFirst("Authorization");
    switch (auth) {
      case BASIC:
        if (basic().equals(given)) {
          return true;
        }
        ex.getResponseHeaders().add("WWW-Authenticate", "Basic realm=\"fake\"");
        break;
      case BEARER:
        if (("Bearer " + token).equals(given)) {
          return true;
        }
        ex.getResponseHeaders()
            .add(
                "WWW-Authenticate",
                "Bearer realm=\"http://"
                    + authority()
                    + "/token\",service=\""
                    + SERVICE
                    + "\",scope=\"repository:"
                    + repository
                    + ":pull\"");
        break;
      default:
        return true;
    }
    error(ex, 401, "UNAUTHORIZED");
    return false;
  }

  private void registry(HttpExchange ex) throws IOException {
    if (down) {
      error(ex, 503, "UNAVAILABLE");
      return;
    }
    var path = ex.getRequestURI().getPath().substring("/v2/".length());
    var m = path.lastIndexOf("/manifests/");
    var b = path.lastIndexOf("/blobs/");
    var head = "HEAD".equals(ex.getRequestMethod());
    if (head) {
      headRequests.incrementAndGet();
    }
    if (m > 0) {
      if (!head) {
        manifestRequests.incrementAndGet();
      }
      var repository = path.substring(0, m);
      var reference = path.substring(m + "/manifests/".length());
      if (!authorized(ex, repository)) {
        return;
      }
      var bytes = manifests.get(repository + "@" + reference);
      if (bytes == null) {
        error(ex, 404, "MANIFEST_UNKNOWN");
        return;
      }
      ex.getResponseHeaders().set("Docker-Content-Digest", Digest.sha256(bytes).toString());
      send(ex, 200, manifestTypes.get(repository + "@" + reference), bytes);
    } else if (b > 0) {
      if (!head) {
        blobRequests.incrementAndGet();
      }
      var repository = path.substring(0, b);
      var digest = path.substring(b + "/blobs/".length());
      if (!authorized(ex, repository)) {
        return;
      }
      if (!blobs.containsKey(digest)) {
        error(ex, 404, "BLOB_UNKNOWN");
        return;
      }
      if (blobRedirect != null) {
        ex.getResponseHeaders().set("Location", blobRedirect + "/storage/" + digest);
        send(ex, 307, null, new byte[0]);
        return;
      }
      send(ex, 200, "application/octet-stream", corrupted.getOrDefault(digest, blobs.get(digest)));
    } else {
      error(ex, 404, "NAME_UNKNOWN");
    }
  }

  private void storage(HttpExchange ex) throws IOException {
    storageRequests.incrementAndGet();
    var given = ex.getRequestHeaders().getFirst("Authorization");
    storageAuthorizations.add(given == null ? "" : given);
    var digest = ex.getRequestURI().getPath().substring("/storage/".length());
    var content = corrupted.getOrDefault(digest, blobs.get(digest));
    if (content == null) {
      error(ex, 404, "BLOB_UNKNOWN");
      return;
    }
    send(ex, 200, "application/octet-stream", content);
  }

  private void token(HttpExchange ex) throws IOException {
    tokenRequests.incrementAndGet();
    var query = ex.getRequestURI().getRawQuery();
    tokenQueries.add(query == null ? "" : URLDecoder.decode(query, StandardCharsets.UTF_8));
    var given = ex.getRequestHeaders().getFirst("Authorization");
    if (tokenNeedsCredentials && !basic().equals(given)) {
      error(ex, 401, "UNAUTHORIZED");
      return;
    }
    if (given != null && !basic().equals(given)) {
      error(ex, 401, "UNAUTHORIZED");
      return;
    }
    var params = new ArrayList<String>();
    params.add("\"" + (accessToken ? "access_token" : "token") + "\":\"" + token + "\"");
    params.add("\"expires_in\":300");
    var body = "{" + String.join(",", params) + "}";
    send(ex, 200, "application/json", body.getBytes(StandardCharsets.UTF_8));
  }
}
