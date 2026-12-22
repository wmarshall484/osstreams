/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.bundle.oci;

import static com.ibm.streams.controller.bundle.oci.OciManifest.SAB_MEDIA_TYPE;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * streams-k8s-bundle-pull, the program of the init container of PE pods: pulls a pinned bundle by
 * its digest from the fake registry, with the controller's rules.
 */
public class BundlePullTest {

  private static final byte[] V1 = "PK\u0003\u0004 bundle v1".getBytes(StandardCharsets.UTF_8);
  private static final byte[] V2 = "PK\u0003\u0004 bundle v2!".getBytes(StandardCharsets.UTF_8);
  private static final HttpClient HTTP =
      HttpClient.newBuilder()
          .connectTimeout(Duration.ofSeconds(5))
          .followRedirects(HttpClient.Redirect.NEVER)
          .build();

  @Rule public TemporaryFolder folder = new TemporaryFolder();

  private FakeRegistry registry;
  private Path output;
  private String manifest;
  private String out;
  private String err;

  @Before
  public void setUp() throws IOException {
    registry = new FakeRegistry();
    output = folder.getRoot().toPath().resolve("bundle.sab");
    manifest = registry.push("team/app", "1.0", V1, SAB_MEDIA_TYPE);
  }

  @After
  public void tearDown() {
    registry.close();
  }

  private List<String> args(byte[] blob, long size) {
    return new ArrayList<>(
        List.of(
            "--reference",
            registry.url("team/app@" + manifest),
            "--blob",
            Digest.sha256(blob).toString(),
            "--size",
            Long.toString(size),
            "--output",
            output.toString()));
  }

  private int run(List<String> args, Set<String> insecure) {
    var o = new ByteArrayOutputStream();
    var e = new ByteArrayOutputStream();
    int status;
    try (var po = new PrintStream(o, true, StandardCharsets.UTF_8);
        var pe = new PrintStream(e, true, StandardCharsets.UTF_8)) {
      status =
          BundlePull.run(
              args.toArray(new String[0]),
              insecure,
              HTTP,
              Duration.ofSeconds(10),
              Duration.ofSeconds(10),
              po,
              pe);
    }
    out = o.toString(StandardCharsets.UTF_8);
    err = e.toString(StandardCharsets.UTF_8);
    return status;
  }

  private int run(List<String> args) {
    return run(args, Set.of(registry.authority()));
  }

  private static void assertContains(String expected, String actual) {
    assertTrue("'" + actual + "' does not contain '" + expected + "'", actual.contains(expected));
  }

  private Path dockerConfig(String registryKey) throws IOException {
    var auth =
        Base64.getEncoder()
            .encodeToString(
                (FakeRegistry.USER + ":" + FakeRegistry.PASSWORD).getBytes(StandardCharsets.UTF_8));
    var file = folder.newFile("config.json").toPath();
    Files.writeString(file, "{\"auths\":{\"" + registryKey + "\":{\"auth\":\"" + auth + "\"}}}");
    return file;
  }

  private void assertNoOutputFile() throws IOException {
    assertFalse(Files.exists(output));
    try (var files = Files.list(folder.getRoot().toPath())) {
      assertTrue(files.noneMatch(f -> f.getFileName().toString().endsWith(".partial")));
    }
  }

  /* The blob of the pin, by digest, though the tag names another bundle now: no manifest. */
  @Test
  public void pullsTheBlobByDigest() throws IOException {
    registry.push("team/app", "1.0", V2, SAB_MEDIA_TYPE);
    var manifests = registry.manifestRequests.get();
    assertEquals(err, 0, run(args(V1, V1.length)));
    assertArrayEquals(V1, Files.readAllBytes(output));
    assertEquals(manifests, registry.manifestRequests.get());
    assertEquals(1, registry.blobRequests.get());
    assertContains("anonymously over plain HTTP (insecure registry)", out);
    assertContains(
        "pulled "
            + registry.authority()
            + "/team/app@"
            + Digest.sha256(V1)
            + ": "
            + V1.length
            + " bytes in ",
        out);
    assertContains("digest verified, in " + output, out);
    assertEquals("", err);
    try (var files = Files.list(folder.getRoot().toPath())) {
      assertEquals(1, files.count());
    }
  }

  @Test
  public void digestMismatchIsRefused() throws IOException {
    var corrupted = V1.clone();
    corrupted[0] ^= 1;
    registry.corrupt(Digest.sha256(V1).toString(), corrupted);
    assertEquals(1, run(args(V1, V1.length)));
    assertContains("does not match its digest " + Digest.sha256(V1), err);
    assertNoOutputFile();
  }

  @Test
  public void sizeMismatchIsRefused() throws IOException {
    assertEquals(1, run(args(V1, V1.length - 1)));
    assertContains("more than " + (V1.length - 1), err);
    assertNoOutputFile();
    assertEquals(1, run(args(V1, OciRegistryClient.MAX_BLOB_SIZE + 1)));
    assertContains("too large", err);
    assertEquals(1, registry.blobRequests.get());
  }

  @Test
  public void missingBlob() throws IOException {
    assertEquals(1, run(args(V2, V2.length)));
    assertContains("not found", err);
    assertNoOutputFile();
  }

  @Test
  public void basicAuthenticationWithTheDockerConfig() throws IOException {
    registry.auth = FakeRegistry.Auth.BASIC;
    var args = args(V1, V1.length);
    assertEquals(1, run(args));
    assertContains("requires credentials", err);
    args.addAll(List.of("--docker-config", dockerConfig(registry.authority()).toString()));
    assertEquals(err, 0, run(args));
    assertArrayEquals(V1, Files.readAllBytes(output));
    assertContains("with the job's credentials", out);
    var basic =
        Base64.getEncoder()
            .encodeToString(
                (FakeRegistry.USER + ":" + FakeRegistry.PASSWORD).getBytes(StandardCharsets.UTF_8));
    for (var text : List.of(out, err)) {
      assertFalse(text, text.contains(FakeRegistry.PASSWORD));
      assertFalse(text, text.contains(basic));
    }
  }

  @Test
  public void bearerTokenWithTheDockerConfig() throws IOException {
    registry.auth = FakeRegistry.Auth.BEARER;
    registry.tokenNeedsCredentials = true;
    var args = args(V1, V1.length);
    args.addAll(List.of("--docker-config", dockerConfig(registry.authority()).toString()));
    assertEquals(err, 0, run(args));
    assertArrayEquals(V1, Files.readAllBytes(output));
    assertEquals(1, registry.tokenRequests.get());
  }

  /* The credentials of the Docker configuration are for their registry only. */
  @Test
  public void credentialsOfAnotherRegistry() throws IOException {
    registry.auth = FakeRegistry.Auth.BASIC;
    var args = args(V1, V1.length);
    args.addAll(List.of("--docker-config", dockerConfig("other.example.com").toString()));
    assertEquals(1, run(args));
    assertContains("has no credentials for " + registry.authority() + "; pulling anonymously", out);
    assertContains("requires credentials", err);
  }

  /* A blob served by another host: followed, without the credentials. */
  @Test
  public void redirectWithoutTheCredentials() throws IOException {
    try (var storage = new FakeRegistry()) {
      storage.putBlob(V1);
      registry.auth = FakeRegistry.Auth.BASIC;
      registry.blobRedirect = "http://" + storage.authority();
      var args = args(V1, V1.length);
      args.addAll(List.of("--docker-config", dockerConfig(registry.authority()).toString()));
      assertEquals(err, 0, run(args, Set.of(registry.authority(), storage.authority())));
      assertArrayEquals(V1, Files.readAllBytes(output));
      assertEquals(List.of(""), storage.storageAuthorizations);
    }
  }

  /* HTTPS unless the registry is one of the insecure registries. */
  @Test
  public void plainHttpOnlyToInsecureRegistries() throws IOException {
    assertEquals(1, run(args(V1, V1.length), Set.of()));
    assertContains("GET https://" + registry.authority(), err);
    assertContains("STREAMS_INSECURE_REGISTRIES", err);
    assertEquals(0, registry.blobRequests.get());
    assertNoOutputFile();
    /* A redirect to a plain-HTTP host that is not one is refused. */
    try (var storage = new FakeRegistry()) {
      storage.putBlob(V1);
      registry.blobRedirect = "http://" + storage.authority();
      assertEquals(1, run(args(V1, V1.length)));
      assertContains("refusing plain HTTP to " + storage.authority(), err);
      assertEquals(0, storage.storageRequests.get());
    }
  }

  @Test
  public void unreadableDockerConfig() throws IOException {
    var args = args(V1, V1.length);
    args.addAll(List.of("--docker-config", folder.getRoot() + "/missing/config.json"));
    assertEquals(1, run(args));
    assertContains("cannot read the registry credentials", err);
    assertContains("kubernetes.io/dockerconfigjson", err);
    assertEquals(0, registry.blobRequests.get());
    var invalid = folder.newFile("invalid.json").toPath();
    Files.writeString(invalid, "{\"auths\": 1}");
    args = args(V1, V1.length);
    args.addAll(List.of("--docker-config", invalid.toString()));
    assertEquals(1, run(args));
    assertContains("no \"auths\" object", err);
  }

  @Test
  public void invalidArguments() {
    var args = args(V1, V1.length);
    args.subList(2, 4).clear();
    assertEquals(2, run(args));
    assertContains("--blob is required", err);
    assertContains("usage: streams-k8s-bundle-pull", err);
    args = args(V1, V1.length);
    args.add("--verbose");
    assertEquals(2, run(args));
    assertContains("unknown argument --verbose", err);
    args = args(V1, V1.length);
    args.set(5, "many");
    assertEquals(2, run(args));
    assertContains("invalid --size many", err);
    args = args(V1, V1.length);
    args.set(3, "md5:0");
    assertEquals(2, run(args));
    args = args(V1, V1.length);
    args.set(1, "oci://registry.example.com/app");
    assertEquals(2, run(args));
    assertContains("no tag or digest", err);
    assertEquals(0, registry.blobRequests.get());
  }
}
