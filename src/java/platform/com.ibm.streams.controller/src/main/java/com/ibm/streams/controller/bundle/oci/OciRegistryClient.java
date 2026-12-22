/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.bundle.oci;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ibm.streams.controller.bundle.BundleLoadException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SSLException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Pulls a manifest and a blob of one repository from an OCI registry with the distribution API (GET
 * /v2/&lt;name&gt;/manifests/&lt;reference&gt; and /v2/&lt;name&gt;/blobs/&lt;digest&gt;).
 *
 * <p>HTTPS, except for the registries the controller is told are plain HTTP. Anonymous at first; on
 * 401 it answers the challenge: Basic with the credentials, or Bearer with a token from the
 * challenge's realm (the token authentication of Docker Hub, GHCR, distribution...), requested with
 * the credentials if there are any. The credentials go to the registry and to the token realm its
 * challenge names, which may be another host (Docker Hub's is auth.docker.io), over HTTPS, or plain
 * HTTP to an insecure registry. Redirects (blobs often move to object storage) are followed without
 * the Authorization header when they leave the origin, and never from HTTPS to plain HTTP.
 * Manifests and blobs are checked against their digests.
 */
public class OciRegistryClient {

  private static final Logger LOGGER = LoggerFactory.getLogger(OciRegistryClient.class);
  private static final ObjectMapper MAPPER = new ObjectMapper();

  /** The largest manifest accepted, as containerd. */
  static final long MAX_MANIFEST_SIZE = 4L << 20;
  /** The largest bundle accepted: Redis's largest string. */
  public static final long MAX_BLOB_SIZE = 512L << 20;

  private static final long MAX_TOKEN_SIZE = 1L << 20;
  private static final long MAX_ERROR_SIZE = 16L << 10;
  private static final int MAX_REDIRECTS = 5;

  private final HttpClient http;
  private final OciReference ref;
  private final Optional<RegistryCredentials> credentials;
  private final Set<String> insecureRegistries;
  private final Duration timeout;
  private final Duration blobTimeout;
  private String authorization;

  /**
   * @param http the client; it must not follow redirects itself
   * @param ref the repository (and tag or digest)
   * @param credentials for the registry, if any
   * @param insecureRegistries the host[:port] of registries reached with plain HTTP, lower case
   * @param timeout of each request but the blob's
   * @param blobTimeout of the blob's download
   */
  public OciRegistryClient(
      HttpClient http,
      OciReference ref,
      Optional<RegistryCredentials> credentials,
      Set<String> insecureRegistries,
      Duration timeout,
      Duration blobTimeout) {
    this.http = http;
    this.ref = ref;
    this.credentials = credentials;
    this.insecureRegistries = insecureRegistries;
    this.timeout = timeout;
    this.blobTimeout = blobTimeout;
  }

  /** The base URI of the repository's API, http for an insecure registry, else https. */
  URI repositoryUri() {
    var scheme = insecureRegistries.contains(ref.registry()) ? "http" : "https";
    return URI.create(scheme + "://" + ref.apiHost() + "/v2/" + ref.repository() + "/");
  }

  /**
   * The manifest of the reference, checked against the reference's digest if it has one.
   *
   * @throws BundleLoadException if it cannot be pulled, or does not match the digest
   */
  public OciManifest getManifest() {
    var uri = repositoryUri().resolve("manifests/" + ref.manifestReference());
    var response =
        get(uri, String.join(", ", OciManifest.ACCEPT), MAX_MANIFEST_SIZE, timeout, null);
    if (response.statusCode() != 200) {
      throw failure("manifest", uri, response);
    }
    var body = response.body();
    var expected = ref.digest();
    var digest = expected != null ? Digest.of(expected.algorithm(), body) : Digest.sha256(body);
    if (expected != null && !expected.equals(digest)) {
      throw new BundleLoadException(
          "the manifest of " + ref + " does not match its digest (it is " + digest + ")");
    }
    try {
      return OciManifest.parse(
          body, digest, response.headers().firstValue("Content-Type").orElse(null));
    } catch (IllegalArgumentException e) {
      throw new BundleLoadException(ref + " is not a bundle: " + e.getMessage());
    }
  }

  /**
   * The content of a blob of the repository, checked against the descriptor's size and digest.
   *
   * @throws BundleLoadException if it cannot be pulled, or does not match
   */
  public byte[] getBlob(OciManifest.Descriptor blob) {
    if (blob.size() > MAX_BLOB_SIZE) {
      throw new BundleLoadException(
          "the bundle of " + ref + " is too large: " + blob.size() + " bytes");
    }
    var uri = repositoryUri().resolve("blobs/" + blob.digest());
    var response = get(uri, "*/*", blob.size(), blobTimeout, null);
    if (response.statusCode() != 200) {
      throw failure("bundle " + blob.digest(), uri, response);
    }
    var body = response.body();
    if (body.length != blob.size()) {
      throw new BundleLoadException(
          "the bundle of "
              + ref
              + " ("
              + blob.digest()
              + ") has "
              + body.length
              + " bytes instead of "
              + blob.size());
    }
    if (!blob.digest().matches(body)) {
      throw new BundleLoadException(
          "the bundle of "
              + ref
              + " does not match its digest "
              + blob.digest()
              + " (it is "
              + Digest.of(blob.digest().algorithm(), body)
              + ")");
    }
    return body;
  }

  /**
   * Downloads a blob of the repository into a file, as it comes (the blob is never in memory
   * whole), and checks it against the descriptor's size and digest. The file is deleted if the
   * download fails or does not match.
   *
   * @throws BundleLoadException if it cannot be pulled, or does not match
   */
  public void getBlob(OciManifest.Descriptor blob, Path file) {
    if (blob.size() > MAX_BLOB_SIZE) {
      throw new BundleLoadException(
          "the bundle of " + ref + " is too large: " + blob.size() + " bytes");
    }
    var uri = repositoryUri().resolve("blobs/" + blob.digest());
    try {
      var response = get(uri, "*/*", blob.size(), blobTimeout, file);
      if (response.statusCode() != 200) {
        throw failure("bundle " + blob.digest(), uri, response);
      }
      long size;
      Digest digest;
      try {
        size = Files.size(file);
        digest = Digest.of(blob.digest().algorithm(), file);
      } catch (IOException e) {
        throw new BundleLoadException("cannot read " + file + ": " + e.getMessage(), e);
      }
      if (size != blob.size()) {
        throw new BundleLoadException(
            "the bundle of "
                + ref
                + " ("
                + blob.digest()
                + ") has "
                + size
                + " bytes instead of "
                + blob.size());
      }
      if (!digest.equals(blob.digest())) {
        throw new BundleLoadException(
            "the bundle of "
                + ref
                + " does not match its digest "
                + blob.digest()
                + " (it is "
                + digest
                + ")");
      }
    } catch (BundleLoadException e) {
      try {
        Files.deleteIfExists(file);
      } catch (IOException ignored) {
        // The error that matters is the download's.
      }
      throw e;
    }
  }

  /**
   * True if the registry still has the blob (HEAD /v2/&lt;name&gt;/blobs/&lt;digest&gt;; a redirect
   * counts), false if it answers 404: a registry may garbage-collect what no tag names any more.
   *
   * @throws BundleLoadException if the registry cannot be asked, or answers anything else
   */
  public boolean hasBlob(Digest digest) {
    return exists(repositoryUri().resolve("blobs/" + digest), "*/*", "bundle " + digest);
  }

  /**
   * True if the registry still has the manifest of that digest, false if it answers 404.
   *
   * @throws BundleLoadException if the registry cannot be asked, or answers anything else
   */
  public boolean hasManifest(Digest digest) {
    return exists(
        repositoryUri().resolve("manifests/" + digest),
        String.join(", ", OciManifest.ACCEPT),
        "manifest " + digest);
  }

  private boolean exists(URI uri, String accept, String what) {
    var response = head(uri, accept, authorization);
    if (response.statusCode() == 401) {
      var challenges = AuthChallenge.parse(response.headers().allValues("WWW-Authenticate"));
      authorization = authenticate(challenges);
      response = head(uri, accept, authorization);
    }
    var status = response.statusCode();
    if (status == 200 || (status >= 300 && status < 400)) {
      return true;
    }
    if (status == 404) {
      return false;
    }
    LOGGER.error("HEAD {}: HTTP {}", uri, status);
    throw new BundleLoadException(
        "cannot check the "
            + what
            + " of "
            + ref
            + ": "
            + (status == 401 || status == 403
                ? "access denied" + (credentials.isEmpty() ? " (no credentials)" : "")
                : "HTTP " + status)
            + " (HEAD "
            + uri
            + ")");
  }

  /* HEAD, without following redirects (a presigned URL of a redirect may be for GET only). */
  private HttpResponse<Void> head(URI uri, String accept, String auth) {
    checkScheme(uri);
    var builder =
        HttpRequest.newBuilder(uri)
            .method("HEAD", HttpRequest.BodyPublishers.noBody())
            .header("Accept", accept);
    if (auth != null) {
      builder.header("Authorization", auth);
    }
    LOGGER.debug("HEAD {}", uri);
    var future = http.sendAsync(builder.build(), HttpResponse.BodyHandlers.discarding());
    try {
      return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
    } catch (TimeoutException e) {
      future.cancel(true);
      throw new BundleLoadException(
          "HEAD " + uri + " for " + ref + " timed out after " + timeout.toSeconds() + " s");
    } catch (InterruptedException e) {
      future.cancel(true);
      Thread.currentThread().interrupt();
      throw new BundleLoadException("HEAD " + uri + " for " + ref + " interrupted");
    } catch (ExecutionException e) {
      var cause = e.getCause() != null ? e.getCause() : e;
      var message = cause.getMessage() != null ? cause.getMessage() : cause.toString();
      throw new BundleLoadException("HEAD " + uri + " for " + ref + " failed: " + message, cause);
    }
  }

  private BundleLoadException failure(String what, URI uri, HttpResponse<byte[]> response) {
    var status = response.statusCode();
    var reason =
        status == 404
            ? "not found"
            : status == 401 || status == 403
                ? "access denied" + (credentials.isEmpty() ? " (no credentials)" : "")
                : "HTTP " + status;
    var detail = new String(response.body(), StandardCharsets.UTF_8).strip();
    if (detail.length() > 200) {
      detail = detail.substring(0, 200) + "...";
    }
    LOGGER.error("GET {}: HTTP {} {}", uri, status, detail);
    return new BundleLoadException(
        "cannot pull the " + what + " of " + ref + ": " + reason + " (GET " + uri + ")");
  }

  /**
   * GET, answering one authentication challenge of the registry. The body of a successful response
   * goes to the file if there is one (the response then has an empty body), else in memory.
   */
  private HttpResponse<byte[]> get(
      URI uri, String accept, long limit, Duration timeout, Path file) {
    var response = exchange(uri, accept, limit, timeout, authorization, file);
    if (response.statusCode() == 401) {
      var challenges = AuthChallenge.parse(response.headers().allValues("WWW-Authenticate"));
      authorization = authenticate(challenges);
      response = exchange(uri, accept, limit, timeout, authorization, file);
    }
    return response;
  }

  /** The Authorization header that answers the challenges. */
  private String authenticate(List<AuthChallenge> challenges) {
    var bearer = challenges.stream().filter(c -> c.scheme().equals("bearer")).findFirst();
    if (bearer.isPresent()) {
      return "Bearer " + token(bearer.get());
    }
    if (challenges.stream().anyMatch(c -> c.scheme().equals("basic"))) {
      return credentials
          .map(RegistryCredentials::basicAuthorization)
          .orElseThrow(
              () ->
                  new BundleLoadException(
                      "the registry "
                          + ref.registry()
                          + " requires credentials: name a secret of type"
                          + " kubernetes.io/dockerconfigjson in spec.bundle.secret"));
    }
    throw new BundleLoadException(
        "the registry "
            + ref.registry()
            + " asks for an unsupported authentication: "
            + (challenges.isEmpty() ? "no WWW-Authenticate challenge" : challenges));
  }

  /** A token from the realm of a Bearer challenge (anonymous without credentials). */
  private String token(AuthChallenge challenge) {
    var realm =
        challenge
            .param("realm")
            .orElseThrow(
                () ->
                    new BundleLoadException(
                        "the registry "
                            + ref.registry()
                            + " sent a Bearer challenge without realm"));
    var query = new StringBuilder();
    challenge.param("service").ifPresent(s -> query.append("service=").append(encode(s)));
    var scope = challenge.param("scope").orElse("repository:" + ref.repository() + ":pull");
    for (var s : scope.split(" ")) {
      if (!s.isEmpty()) {
        query.append(query.length() > 0 ? "&" : "").append("scope=").append(encode(s));
      }
    }
    URI uri;
    try {
      var base = URI.create(realm);
      uri = URI.create(realm + (base.getRawQuery() == null ? "?" : "&") + query);
    } catch (IllegalArgumentException e) {
      throw new BundleLoadException(
          "the registry " + ref.registry() + " sent an invalid token realm: " + realm);
    }
    var response =
        exchange(
            uri,
            "application/json",
            MAX_TOKEN_SIZE,
            timeout,
            credentials.map(RegistryCredentials::basicAuthorization).orElse(null),
            null);
    if (response.statusCode() != 200) {
      throw failure("token", uri, response);
    }
    try {
      var json = MAPPER.readTree(response.body());
      var token = json.path("token").asText("");
      if (token.isEmpty()) {
        token = json.path("access_token").asText("");
      }
      if (token.isEmpty()) {
        throw new BundleLoadException("the token response of " + realm + " has no token");
      }
      return token;
    } catch (IOException e) {
      throw new BundleLoadException("the token response of " + realm + " is not JSON");
    }
  }

  private static String encode(String s) {
    return URLEncoder.encode(s, StandardCharsets.UTF_8);
  }

  private static boolean sameOrigin(URI a, URI b) {
    return a.getScheme().equalsIgnoreCase(b.getScheme())
        && a.getHost() != null
        && a.getHost().equalsIgnoreCase(b.getHost())
        && port(a) == port(b);
  }

  private static int port(URI uri) {
    if (uri.getPort() >= 0) {
      return uri.getPort();
    }
    return uri.getScheme().equalsIgnoreCase("https") ? 443 : 80;
  }

  /** Throws unless the URI is HTTPS, or plain HTTP to an insecure registry. */
  private void checkScheme(URI uri) {
    var scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
    if (scheme.equals("https")) {
      return;
    }
    if (scheme.equals("http")) {
      var authority = uri.getRawAuthority() == null ? "" : uri.getRawAuthority();
      if (insecureRegistries.contains(authority.toLowerCase(Locale.ROOT))) {
        return;
      }
      throw new BundleLoadException(
          "refusing plain HTTP to "
              + authority
              + " for "
              + ref
              + ": it is not one of the controller's insecure registries"
              + " (STREAMS_INSECURE_REGISTRIES, Helm value controller.insecureRegistries)");
    }
    throw new BundleLoadException("unsupported URL " + uri + " for " + ref);
  }

  /** GET, following redirects; the Authorization header stays with the first origin. */
  private HttpResponse<byte[]> exchange(
      URI uri, String accept, long limit, Duration timeout, String auth, Path file) {
    var current = uri;
    for (int redirects = 0; ; redirects += 1) {
      checkScheme(current);
      var builder = HttpRequest.newBuilder(current).GET().header("Accept", accept);
      if (auth != null) {
        builder.header("Authorization", auth);
      }
      var response = send(builder.build(), limit, timeout, file);
      var status = response.statusCode();
      if (status != 301 && status != 302 && status != 303 && status != 307 && status != 308) {
        return response;
      }
      if (redirects == MAX_REDIRECTS) {
        throw new BundleLoadException("too many redirects from " + uri + " for " + ref);
      }
      var location = response.headers().firstValue("Location");
      if (location.isEmpty()) {
        throw new BundleLoadException("redirect without Location from " + current + " for " + ref);
      }
      URI next;
      try {
        next = current.resolve(location.get());
      } catch (IllegalArgumentException e) {
        throw new BundleLoadException("invalid redirect from " + current + " for " + ref);
      }
      if (current.getScheme().equalsIgnoreCase("https")
          && !next.getScheme().equalsIgnoreCase("https")) {
        throw new BundleLoadException(
            "refusing a redirect from HTTPS to " + next.getScheme() + " for " + ref);
      }
      LOGGER.debug("GET {}: {} to {}", current, status, next);
      if (!sameOrigin(current, next)) {
        auth = null;
      }
      current = next;
    }
  }

  private HttpResponse<byte[]> send(HttpRequest request, long limit, Duration timeout, Path file) {
    LOGGER.debug("GET {}", request.uri());
    var future =
        http.sendAsync(
            request,
            info ->
                info.statusCode() == 200 && file != null
                    ? new FileBody(limit, info, file)
                    : new LimitedBody(info.statusCode() == 200 ? limit : MAX_ERROR_SIZE, info));
    try {
      return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
    } catch (TimeoutException e) {
      future.cancel(true);
      throw new BundleLoadException(
          "GET "
              + request.uri()
              + " for "
              + ref
              + " timed out after "
              + timeout.toSeconds()
              + " s");
    } catch (InterruptedException e) {
      future.cancel(true);
      Thread.currentThread().interrupt();
      throw new BundleLoadException("GET " + request.uri() + " for " + ref + " interrupted");
    } catch (ExecutionException e) {
      var cause = e.getCause() != null ? e.getCause() : e;
      var message = cause.getMessage() != null ? cause.getMessage() : cause.toString();
      /* Most likely a plain-HTTP registry: say how to allow it. */
      var hint =
          cause instanceof SSLException
              ? " (a plain-HTTP registry must be one of the controller's insecure registries:"
                  + " STREAMS_INSECURE_REGISTRIES, Helm value controller.insecureRegistries)"
              : "";
      throw new BundleLoadException(
          "GET " + request.uri() + " for " + ref + " failed: " + message + hint, cause);
    }
  }

  /**
   * Writes the body of a successful response, of at most {@code limit} bytes, to a file (created or
   * truncated), and fails beyond. The response's body is then empty.
   */
  private static final class FileBody implements HttpResponse.BodySubscriber<byte[]> {
    private final long limit;
    private final Path file;
    private final CompletableFuture<byte[]> result = new CompletableFuture<>();
    private FileChannel channel;
    private long written;
    private Flow.Subscription subscription;

    FileBody(long limit, HttpResponse.ResponseInfo info, Path file) {
      this.limit = limit;
      this.file = file;
      var length = info.headers().firstValueAsLong("Content-Length");
      if (length.isPresent() && length.getAsLong() > limit) {
        result.completeExceptionally(
            new IOException(
                "the response has " + length.getAsLong() + " bytes, more than " + limit));
      }
    }

    @Override
    public CompletionStage<byte[]> getBody() {
      return result;
    }

    @Override
    public void onSubscribe(Flow.Subscription subscription) {
      this.subscription = subscription;
      if (!result.isDone()) {
        try {
          channel =
              FileChannel.open(
                  file,
                  StandardOpenOption.CREATE,
                  StandardOpenOption.TRUNCATE_EXISTING,
                  StandardOpenOption.WRITE);
        } catch (IOException e) {
          result.completeExceptionally(e);
        }
      }
      if (result.isDone()) {
        subscription.cancel();
      } else {
        subscription.request(Long.MAX_VALUE);
      }
    }

    @Override
    public void onNext(List<ByteBuffer> items) {
      if (result.isDone()) {
        return;
      }
      try {
        for (var buffer : items) {
          written += buffer.remaining();
          if (written > limit) {
            fail(new IOException("the response has more than " + limit + " bytes"));
            return;
          }
          while (buffer.hasRemaining()) {
            channel.write(buffer);
          }
        }
      } catch (IOException e) {
        fail(e);
      }
    }

    private void fail(IOException e) {
      subscription.cancel();
      close();
      result.completeExceptionally(e);
    }

    private void close() {
      try {
        if (channel != null) {
          channel.close();
        }
      } catch (IOException ignored) {
        // Reported by the download that failed, or by the checks of the file.
      }
    }

    @Override
    public void onError(Throwable throwable) {
      close();
      result.completeExceptionally(throwable);
    }

    @Override
    public void onComplete() {
      if (result.isDone()) {
        return;
      }
      try {
        channel.close();
        result.complete(new byte[0]);
      } catch (IOException e) {
        result.completeExceptionally(e);
      }
    }
  }

  /**
   * Collects a response body of at most {@code limit} bytes: a successful response fails beyond,
   * the body of an error response is truncated.
   */
  private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
    private final long limit;
    private final boolean truncate;
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final CompletableFuture<byte[]> result = new CompletableFuture<>();
    private Flow.Subscription subscription;

    LimitedBody(long limit, HttpResponse.ResponseInfo info) {
      this.limit = limit;
      this.truncate = info.statusCode() != 200;
      if (!truncate) {
        HttpHeaders headers = info.headers();
        var length = headers.firstValueAsLong("Content-Length");
        if (length.isPresent() && length.getAsLong() > limit) {
          result.completeExceptionally(
              new IOException(
                  "the response has " + length.getAsLong() + " bytes, more than " + limit));
        }
      }
    }

    @Override
    public CompletionStage<byte[]> getBody() {
      return result;
    }

    @Override
    public void onSubscribe(Flow.Subscription subscription) {
      this.subscription = subscription;
      if (result.isDone()) {
        subscription.cancel();
      } else {
        subscription.request(Long.MAX_VALUE);
      }
    }

    @Override
    public void onNext(List<ByteBuffer> items) {
      if (result.isDone()) {
        return;
      }
      for (var buffer : items) {
        var room = limit - out.size();
        if (buffer.remaining() > room) {
          if (!truncate) {
            subscription.cancel();
            result.completeExceptionally(
                new IOException("the response has more than " + limit + " bytes"));
            return;
          }
          buffer.limit(buffer.position() + (int) Math.max(room, 0));
        }
        var chunk = new byte[buffer.remaining()];
        buffer.get(chunk);
        out.write(chunk, 0, chunk.length);
      }
    }

    @Override
    public void onError(Throwable throwable) {
      result.completeExceptionally(throwable);
    }

    @Override
    public void onComplete() {
      result.complete(out.toByteArray());
    }
  }
}
