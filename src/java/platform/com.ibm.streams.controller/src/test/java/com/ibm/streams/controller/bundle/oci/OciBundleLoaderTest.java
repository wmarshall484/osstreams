/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.bundle.oci;

import static com.ibm.streams.controller.bundle.oci.OciManifest.SAB_MEDIA_TYPE;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.ibm.streams.controller.bundle.BundleLoadException;
import com.ibm.streams.controller.bundle.EBundlePullPolicy;
import com.ibm.streams.controller.bundle.MemoryBundleRepository;
import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** Pulls bundles from a fake registry (FakeRegistry), with the pull policies and authentication. */
public class OciBundleLoaderTest {

  private static final byte[] V1 = "PK\u0003\u0004 bundle v1".getBytes(StandardCharsets.UTF_8);
  private static final byte[] V2 = "PK\u0003\u0004 bundle v2".getBytes(StandardCharsets.UTF_8);
  private static final Optional<RegistryCredentials> CREDENTIALS =
      Optional.of(new RegistryCredentials(FakeRegistry.USER, FakeRegistry.PASSWORD));
  private static final HttpClient HTTP =
      HttpClient.newBuilder()
          .connectTimeout(Duration.ofSeconds(5))
          .followRedirects(HttpClient.Redirect.NEVER)
          .build();

  private FakeRegistry registry;
  private MemoryBundleRepository repository;
  private OciBundleLoader loader;

  @Before
  public void setUp() throws IOException {
    registry = new FakeRegistry();
    repository = new MemoryBundleRepository();
    loader = loader(Set.of(registry.authority()));
  }

  @After
  public void tearDown() {
    registry.close();
  }

  private static OciBundleLoader loader(Set<String> insecure) {
    return new OciBundleLoader(HTTP, insecure, Duration.ofSeconds(10), Duration.ofSeconds(10));
  }

  private byte[] load(String ref, EBundlePullPolicy policy) {
    return load(ref, policy, Optional.empty());
  }

  private byte[] load(
      String ref, EBundlePullPolicy policy, Optional<RegistryCredentials> credentials) {
    return loader
        .load("app.sab", OciReference.parse(registry.url(ref)), policy, credentials, repository)
        .content();
  }

  private BundleLoadException loadFails(String ref, Optional<RegistryCredentials> credentials) {
    return assertThrows(
        BundleLoadException.class, () -> load(ref, EBundlePullPolicy.IfNotPresent, credentials));
  }

  private static void assertContains(String expected, String actual) {
    assertTrue("'" + actual + "' does not contain '" + expected + "'", actual.contains(expected));
  }

  @Test
  public void pullByTag() {
    var manifest = registry.push("team/app", "1.0", V1, SAB_MEDIA_TYPE);
    assertArrayEquals(V1, load("team/app:1.0", EBundlePullPolicy.IfNotPresent));
    assertArrayEquals(V1, repository.bundles.get("app.sab"));
    var source = OciBundleLoader.parseSource(repository.sources.get("app.sab")).get();
    assertEquals(registry.authority() + "/team/app:1.0", source.reference);
    assertEquals(manifest, source.manifest.toString());
    assertEquals(Digest.sha256(V1), source.blob);
    assertEquals(1, registry.manifestRequests.get());
    assertEquals(1, registry.blobRequests.get());
  }

  @Test
  public void pullByDigest() {
    var manifest = registry.push("team/app", "1.0", V1, SAB_MEDIA_TYPE);
    registry.push("team/app", "1.0", V2, SAB_MEDIA_TYPE);
    /* The tag moved to V2; the digest still names V1. */
    assertArrayEquals(V1, load("team/app@" + manifest, EBundlePullPolicy.IfNotPresent));
    assertArrayEquals(V1, repository.bundles.get("app.sab"));
  }

  @Test
  public void pullByTagAndDigestUsesTheDigest() {
    var manifest = registry.push("team/app", "1.0", V1, SAB_MEDIA_TYPE);
    registry.push("team/app", "1.0", V2, SAB_MEDIA_TYPE);
    assertArrayEquals(V1, load("team/app:1.0@" + manifest, EBundlePullPolicy.Always));
  }

  @Test
  public void manifestNotMatchingTheReferenceDigest() {
    registry.push("team/app", "1.0", V1, SAB_MEDIA_TYPE);
    var other = Digest.sha256("something else".getBytes(StandardCharsets.UTF_8)).toString();
    /* A registry that serves some manifest for a digest it does not match. */
    var json = FakeRegistry.manifestJson(List.of(FakeRegistry.layer(SAB_MEDIA_TYPE, V1, null)));
    registry.putManifestAs(
        "team/app", other, json.getBytes(StandardCharsets.UTF_8), OciManifest.OCI_MANIFEST);
    var e = loadFails("team/app@" + other, Optional.empty());
    assertContains("does not match its digest", e.getMessage());
    assertTrue(repository.bundles.isEmpty());
    assertEquals(0, registry.blobRequests.get());
  }

  @Test
  public void blobNotMatchingItsDigest() {
    registry.push("team/app", "1.0", V1, SAB_MEDIA_TYPE);
    var corrupted = V1.clone();
    corrupted[corrupted.length - 1] ^= 1;
    registry.corrupt(Digest.sha256(V1).toString(), corrupted);
    var e = loadFails("team/app:1.0", Optional.empty());
    assertContains("does not match its digest " + Digest.sha256(V1), e.getMessage());
    assertTrue(repository.bundles.isEmpty());
    assertTrue(repository.sources.isEmpty());
  }

  @Test
  public void blobLongerThanItsDescriptor() {
    registry.push("team/app", "1.0", V1, SAB_MEDIA_TYPE);
    var longer = new byte[V1.length + 10];
    registry.corrupt(Digest.sha256(V1).toString(), longer);
    var e = loadFails("team/app:1.0", Optional.empty());
    assertContains("more than " + V1.length, e.getMessage());
    assertTrue(repository.bundles.isEmpty());
  }

  @Test
  public void blobTooLarge() {
    registry.putBlob(V1);
    var layer = FakeRegistry.layer(SAB_MEDIA_TYPE, V1, null);
    layer.put("size", OciRegistryClient.MAX_BLOB_SIZE + 1);
    registry.putManifest(
        "team/app", "1.0", FakeRegistry.manifestJson(List.of(layer)), OciManifest.OCI_MANIFEST);
    assertContains("too large", loadFails("team/app:1.0", Optional.empty()).getMessage());
    assertEquals(0, registry.blobRequests.get());
  }

  @Test
  public void missingArtifact() {
    registry.push("team/app", "1.0", V1, SAB_MEDIA_TYPE);
    var e = loadFails("team/app:2.0", Optional.empty());
    assertContains("not found", e.getMessage());
    assertContains("team/app:2.0", e.getMessage());
    e = loadFails("team/other:1.0", Optional.empty());
    assertContains("not found", e.getMessage());
    assertTrue(repository.bundles.isEmpty());
  }

  @Test
  public void bearerTokenWithCredentials() {
    registry.auth = FakeRegistry.Auth.BEARER;
    registry.tokenNeedsCredentials = true;
    registry.push("team/app", "1.0", V1, SAB_MEDIA_TYPE);
    assertArrayEquals(V1, load("team/app:1.0", EBundlePullPolicy.Always, CREDENTIALS));
    /* One token for the manifest and the blob. */
    assertEquals(1, registry.tokenRequests.get());
    assertEquals(
        List.of("service=" + FakeRegistry.SERVICE + "&scope=repository:team/app:pull"),
        registry.tokenQueries);
    /* 401, then with the token. */
    assertEquals(2, registry.manifestRequests.get());
    assertEquals(1, registry.blobRequests.get());
  }

  @Test
  public void bearerTokenAsAccessToken() {
    registry.auth = FakeRegistry.Auth.BEARER;
    registry.accessToken = true;
    registry.push("team/app", "1.0", V1, SAB_MEDIA_TYPE);
    assertArrayEquals(V1, load("team/app:1.0", EBundlePullPolicy.Always, CREDENTIALS));
  }

  @Test
  public void bearerTokenAnonymous() {
    registry.auth = FakeRegistry.Auth.BEARER;
    registry.push("team/app", "1.0", V1, SAB_MEDIA_TYPE);
    assertArrayEquals(V1, load("team/app:1.0", EBundlePullPolicy.Always));
    assertEquals(1, registry.tokenRequests.get());
  }

  @Test
  public void bearerTokenDeniedWithoutCredentials() {
    registry.auth = FakeRegistry.Auth.BEARER;
    registry.tokenNeedsCredentials = true;
    registry.push("team/app", "1.0", V1, SAB_MEDIA_TYPE);
    var e = loadFails("team/app:1.0", Optional.empty());
    assertContains("cannot pull the token", e.getMessage());
    assertContains("access denied (no credentials)", e.getMessage());
  }

  @Test
  public void bearerTokenDeniedWithWrongCredentials() {
    registry.auth = FakeRegistry.Auth.BEARER;
    registry.tokenNeedsCredentials = true;
    registry.push("team/app", "1.0", V1, SAB_MEDIA_TYPE);
    var wrong = Optional.of(new RegistryCredentials(FakeRegistry.USER, "wrong"));
    assertContains("access denied", loadFails("team/app:1.0", wrong).getMessage());
  }

  @Test
  public void basicAuthentication() {
    registry.auth = FakeRegistry.Auth.BASIC;
    registry.push("team/app", "1.0", V1, SAB_MEDIA_TYPE);
    var e = loadFails("team/app:1.0", Optional.empty());
    assertContains("requires credentials", e.getMessage());
    assertArrayEquals(V1, load("team/app:1.0", EBundlePullPolicy.Always, CREDENTIALS));
    assertEquals(0, registry.tokenRequests.get());
  }

  @Test
  public void redirectToStorageWithoutAuthorization() throws IOException {
    try (var storage = new FakeRegistry()) {
      loader = loader(Set.of(registry.authority(), storage.authority()));
      registry.auth = FakeRegistry.Auth.BASIC;
      registry.blobRedirect = "http://" + storage.authority();
      registry.push("team/app", "1.0", V1, SAB_MEDIA_TYPE);
      storage.putBlob(V1);
      assertArrayEquals(V1, load("team/app:1.0", EBundlePullPolicy.Always, CREDENTIALS));
      assertEquals(1, storage.storageRequests.get());
      assertEquals(List.of(""), storage.storageAuthorizations);
    }
  }

  @Test
  public void redirectWithinTheRegistryKeepsAuthorization() {
    registry.auth = FakeRegistry.Auth.BASIC;
    registry.blobRedirect = "http://" + registry.authority();
    registry.push("team/app", "1.0", V1, SAB_MEDIA_TYPE);
    assertArrayEquals(V1, load("team/app:1.0", EBundlePullPolicy.Always, CREDENTIALS));
    assertEquals(1, registry.storageRequests.get());
    assertTrue(registry.storageAuthorizations.get(0).startsWith("Basic "));
  }

  @Test
  public void plainHttpOnlyForInsecureRegistries() throws IOException {
    /* Not listed: HTTPS, which this plain-HTTP registry does not speak. */
    loader = loader(Set.of("other-registry:5000"));
    registry.push("team/app", "1.0", V1, SAB_MEDIA_TYPE);
    var e = loadFails("team/app:1.0", Optional.empty());
    assertContains(
        "GET https://" + registry.authority() + "/v2/team/app/manifests/1.0", e.getMessage());
    assertContains("insecure registries", e.getMessage());
    assertEquals(0, registry.manifestRequests.get());
    /* A listed registry that redirects to a plain-HTTP server that is not listed. */
    try (var storage = new FakeRegistry()) {
      loader = loader(Set.of(registry.authority()));
      registry.blobRedirect = "http://" + storage.authority();
      storage.putBlob(V1);
      e = loadFails("team/app:1.0", Optional.empty());
      assertContains("refusing plain HTTP to " + storage.authority(), e.getMessage());
      assertEquals(0, storage.storageRequests.get());
    }
  }

  @Test
  public void httpsByDefault() {
    var ref = OciReference.parse("oci://registry.example.com:5000/team/app:1.0");
    var client =
        new OciRegistryClient(
            HTTP, ref, Optional.empty(), Set.of(), Duration.ofSeconds(1), Duration.ofSeconds(1));
    assertEquals(
        "https://registry.example.com:5000/v2/team/app/", client.repositoryUri().toString());
    client =
        new OciRegistryClient(
            HTTP,
            ref,
            Optional.empty(),
            Set.of("registry.example.com:5000"),
            Duration.ofSeconds(1),
            Duration.ofSeconds(1));
    assertEquals(
        "http://registry.example.com:5000/v2/team/app/", client.repositoryUri().toString());
    var hub = OciReference.parse("oci://docker.io/library/app:1.0");
    client =
        new OciRegistryClient(
            HTTP, hub, Optional.empty(), Set.of(), Duration.ofSeconds(1), Duration.ofSeconds(1));
    assertEquals("https://registry-1.docker.io/v2/library/app/", client.repositoryUri().toString());
  }

  @Test
  public void ifNotPresentUsesTheRepository() {
    registry.push("team/app", "1.0", V1, SAB_MEDIA_TYPE);
    assertArrayEquals(V1, load("team/app:1.0", EBundlePullPolicy.IfNotPresent));
    /* The tag moves: IfNotPresent keeps what it pulled, without asking the registry. */
    registry.push("team/app", "1.0", V2, SAB_MEDIA_TYPE);
    assertArrayEquals(V1, load("team/app:1.0", EBundlePullPolicy.IfNotPresent));
    assertEquals(1, registry.manifestRequests.get());
    assertEquals(1, registry.blobRequests.get());
    /* Always follows the tag. */
    assertArrayEquals(V2, load("team/app:1.0", EBundlePullPolicy.Always));
    assertArrayEquals(V2, repository.bundles.get("app.sab"));
    assertEquals(2, registry.blobRequests.get());
  }

  @Test
  public void ifNotPresentPullsAnotherReference() {
    registry.push("team/app", "1.0", V1, SAB_MEDIA_TYPE);
    registry.push("team/app", "2.0", V2, SAB_MEDIA_TYPE);
    assertArrayEquals(V1, load("team/app:1.0", EBundlePullPolicy.IfNotPresent));
    assertArrayEquals(V2, load("team/app:2.0", EBundlePullPolicy.IfNotPresent));
    assertArrayEquals(V2, repository.bundles.get("app.sab"));
    assertEquals(2, registry.manifestRequests.get());
  }

  @Test
  public void ifNotPresentPullsWhenTheRepositoryChanged() {
    registry.push("team/app", "1.0", V1, SAB_MEDIA_TYPE);
    assertArrayEquals(V1, load("team/app:1.0", EBundlePullPolicy.IfNotPresent));
    /* Someone stored another bundle under that name (redis-cli HSET). */
    repository.bundles.put("app.sab", V2);
    assertArrayEquals(V1, load("team/app:1.0", EBundlePullPolicy.IfNotPresent));
    assertArrayEquals(V1, repository.bundles.get("app.sab"));
    assertEquals(2, registry.blobRequests.get());
  }

  @Test
  public void ifNotPresentWithADigestMatchesTheManifest() {
    var manifest = registry.push("team/app", "1.0", V1, SAB_MEDIA_TYPE);
    assertArrayEquals(V1, load("team/app:1.0", EBundlePullPolicy.IfNotPresent));
    /* The digest of what the tag gave: no request. */
    assertArrayEquals(V1, load("team/app@" + manifest, EBundlePullPolicy.IfNotPresent));
    assertEquals(1, registry.manifestRequests.get());
  }

  @Test
  public void alwaysDownloadsOnlyChangedBundles() {
    registry.push("team/app", "1.0", V1, SAB_MEDIA_TYPE);
    assertArrayEquals(V1, load("team/app:1.0", EBundlePullPolicy.Always));
    assertArrayEquals(V1, load("team/app:1.0", EBundlePullPolicy.Always));
    assertEquals(2, registry.manifestRequests.get());
    assertEquals(1, registry.blobRequests.get());
    assertEquals(1, repository.puts.get());
  }

  @Test
  public void singleLayerOfAnyMediaType() {
    registry.push("team/app", "1.0", V1, "application/octet-stream");
    assertArrayEquals(V1, load("team/app:1.0", EBundlePullPolicy.Always));
  }

  @Test
  public void theBundleLayerAmongOthers() {
    var readme = "read me".getBytes(StandardCharsets.UTF_8);
    registry.putBlob(V1);
    registry.putBlob(readme);
    var json =
        FakeRegistry.manifestJson(
            List.of(
                FakeRegistry.layer("text/markdown", readme, "README.md"),
                FakeRegistry.layer(SAB_MEDIA_TYPE, V1, "app.sab")));
    registry.putManifest("team/app", "1.0", json, OciManifest.OCI_MANIFEST);
    assertArrayEquals(V1, load("team/app:1.0", EBundlePullPolicy.Always));
  }

  @Test
  public void ambiguousLayers() {
    registry.putBlob(V1);
    registry.putBlob(V2);
    var json =
        FakeRegistry.manifestJson(
            List.of(
                FakeRegistry.layer("application/zip", V1, "a.sab"),
                FakeRegistry.layer("application/zip", V2, "b.sab")));
    registry.putManifest("team/app", "1.0", json, OciManifest.OCI_MANIFEST);
    var e = loadFails("team/app:1.0", Optional.empty());
    assertContains("is not a bundle: it has 2 layers and none of media type", e.getMessage());
    json =
        FakeRegistry.manifestJson(
            List.of(
                FakeRegistry.layer(SAB_MEDIA_TYPE, V1, "a.sab"),
                FakeRegistry.layer(SAB_MEDIA_TYPE, V2, "b.sab")));
    registry.putManifest("team/app", "2.0", json, OciManifest.OCI_MANIFEST);
    e = loadFails("team/app:2.0", Optional.empty());
    assertContains("it has 2 layers of media type " + SAB_MEDIA_TYPE, e.getMessage());
    assertEquals(0, registry.blobRequests.get());
  }

  @Test
  public void imageIndexIsNotABundle() {
    var index =
        "{\"schemaVersion\":2,\"mediaType\":\"" + OciManifest.OCI_INDEX + "\",\"manifests\":[]}";
    registry.putManifest("team/app", "1.0", index, OciManifest.OCI_INDEX);
    assertContains("image index", loadFails("team/app:1.0", Optional.empty()).getMessage());
  }

  @Test
  public void artifactManifestOfOci11ReleaseCandidates() {
    registry.putBlob(V1);
    var json =
        "{\"mediaType\":\""
            + OciManifest.OCI_ARTIFACT_MANIFEST
            + "\",\"artifactType\":\"application/vnd.example\",\"blobs\":[{\"mediaType\":\""
            + SAB_MEDIA_TYPE
            + "\",\"digest\":\""
            + Digest.sha256(V1)
            + "\",\"size\":"
            + V1.length
            + "}]}";
    registry.putManifest("team/app", "1.0", json, OciManifest.OCI_ARTIFACT_MANIFEST);
    assertArrayEquals(V1, load("team/app:1.0", EBundlePullPolicy.Always));
  }

  @Test
  public void unreachableRegistry() {
    var port = registry.authority().substring(registry.authority().indexOf(':') + 1);
    registry.close();
    var e = loadFails("team/app:1.0", Optional.empty());
    assertContains("GET http://127.0.0.1:" + port + "/v2/team/app/manifests/1.0", e.getMessage());
    assertContains("failed", e.getMessage());
  }

  @Test
  public void insecureRegistriesFromTheEnvironment() {
    assertEquals(Set.of(), OciBundleLoader.parseRegistries(null));
    assertEquals(Set.of(), OciBundleLoader.parseRegistries(" , "));
    assertEquals(
        Set.of("kind-registry:5000", "localhost:5001", "10.0.0.1"),
        OciBundleLoader.parseRegistries("Kind-Registry:5000, http://localhost:5001/\n10.0.0.1"));
    assertFalse(OciBundleLoader.parseSource("{\"type\":\"github\"}").isPresent());
    assertFalse(OciBundleLoader.parseSource("not json").isPresent());
  }
}
