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
import java.util.Optional;
import java.util.Set;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * The pins of bundles from registries: what a load pins, loads of a pinned bundle (from the
 * repository or the registry by digest, whatever the tag names now), and the pin of a job an
 * earlier controller did not pin.
 */
public class BundlePinTest {

  private static final byte[] V1 = "PK\u0003\u0004 bundle v1".getBytes(StandardCharsets.UTF_8);
  private static final byte[] V2 = "PK\u0003\u0004 bundle v2!".getBytes(StandardCharsets.UTF_8);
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
    loader =
        new OciBundleLoader(
            HTTP, Set.of(registry.authority()), Duration.ofSeconds(10), Duration.ofSeconds(10));
  }

  @After
  public void tearDown() {
    registry.close();
  }

  private OciReference ref(String repositoryAndReference) {
    return OciReference.parse(registry.url(repositoryAndReference));
  }

  private OciBundleLoader.Loaded load(String reference, EBundlePullPolicy policy) {
    return loader.load("app.sab", ref(reference), policy, Optional.empty(), repository);
  }

  @Test
  public void json() {
    var pin =
        new BundlePin(
            OciReference.parse("oci://registry.example.com:5000/team/app:1.0"),
            Digest.sha256(V2),
            Digest.sha256(V1),
            V1.length);
    var json = pin.toJson();
    assertEquals(
        "{\"reference\":\"oci://registry.example.com:5000/team/app:1.0\",\"manifest\":\""
            + Digest.sha256(V2)
            + "\",\"blob\":\""
            + Digest.sha256(V1)
            + "\",\"size\":"
            + V1.length
            + "}",
        json);
    assertEquals(pin, BundlePin.parse(json));
    assertEquals(
        "registry.example.com:5000/team/app@" + Digest.sha256(V2),
        pin.pinnedReference().toString());
    assertTrue(pin.matches(V1));
    assertTrue(!pin.matches(V2));
    for (var invalid :
        new String[] {
          "not json",
          "[]",
          "{}",
          json.replace("\"size\":" + V1.length, "\"size\":\"x\""),
          json.replace("\"size\":" + V1.length, "\"size\":-1"),
          json.replace("oci://", "https://"),
          json.replace("sha256:", "md5:")
        }) {
      assertThrows(invalid, IllegalArgumentException.class, () -> BundlePin.parse(invalid));
    }
  }

  @Test
  public void loadPinsWhatTheTagNames() {
    var manifest = registry.push("team/app", "1.0", V1, SAB_MEDIA_TYPE);
    var loaded = load("team/app:1.0", EBundlePullPolicy.IfNotPresent);
    assertArrayEquals(V1, loaded.content());
    var pin = loaded.pin();
    assertEquals(ref("team/app:1.0"), pin.reference());
    assertEquals(manifest, pin.manifest().toString());
    assertEquals(Digest.sha256(V1), pin.blob());
    assertEquals(V1.length, pin.size());
    /* From the repository: the same pin, without the registry. */
    registry.push("team/app", "1.0", V2, SAB_MEDIA_TYPE);
    var requests = registry.manifestRequests.get();
    assertEquals(pin, load("team/app:1.0", EBundlePullPolicy.IfNotPresent).pin());
    assertEquals(requests, registry.manifestRequests.get());
    /* Always: what the tag names now. */
    var moved = load("team/app:1.0", EBundlePullPolicy.Always).pin();
    assertEquals(Digest.sha256(V2), moved.blob());
    assertEquals(V2.length, moved.size());
  }

  @Test
  public void pinnedBundleFromTheRepository() {
    registry.push("team/app", "1.0", V1, SAB_MEDIA_TYPE);
    var pin = load("team/app:1.0", EBundlePullPolicy.IfNotPresent).pin();
    var manifests = registry.manifestRequests.get();
    var blobs = registry.blobRequests.get();
    assertArrayEquals(V1, loader.loadPinned("app.sab", pin, Optional.empty(), repository, true));
    assertEquals(manifests, registry.manifestRequests.get());
    assertEquals(blobs, registry.blobRequests.get());
  }

  /*
   * The tag moved, and another job pulled what it names now into the repository under the same
   * name: the pinned bundle comes from the registry, by digest, and does not replace that.
   */
  @Test
  public void pinnedBundleFromTheRegistryAfterTheTagMoved() {
    registry.push("team/app", "1.0", V1, SAB_MEDIA_TYPE);
    var pin = load("team/app:1.0", EBundlePullPolicy.IfNotPresent).pin();
    registry.push("team/app", "1.0", V2, SAB_MEDIA_TYPE);
    load("team/app:1.0", EBundlePullPolicy.Always);
    assertArrayEquals(V2, repository.bundles.get("app.sab"));
    var manifests = registry.manifestRequests.get();
    var blobs = registry.blobRequests.get();
    var puts = repository.puts.get();
    assertArrayEquals(V1, loader.loadPinned("app.sab", pin, Optional.empty(), repository, true));
    assertEquals("no manifest", manifests, registry.manifestRequests.get());
    assertEquals(blobs + 1, registry.blobRequests.get());
    assertEquals(puts, repository.puts.get());
    assertArrayEquals(V2, repository.bundles.get("app.sab"));
    /* An empty repository (a new controller pod without persistence): the same. */
    repository.bundles.clear();
    assertArrayEquals(V1, loader.loadPinned("app.sab", pin, Optional.empty(), repository, true));
    assertTrue(repository.bundles.isEmpty());
  }

  @Test
  public void pinnedBundleMustMatchItsDigest() {
    registry.push("team/app", "1.0", V1, SAB_MEDIA_TYPE);
    var pin = load("team/app:1.0", EBundlePullPolicy.IfNotPresent).pin();
    repository.bundles.clear();
    var corrupted = V1.clone();
    corrupted[corrupted.length - 1] ^= 1;
    registry.corrupt(pin.blob().toString(), corrupted);
    var e =
        assertThrows(
            BundleLoadException.class,
            () -> loader.loadPinned("app.sab", pin, Optional.empty(), repository, true));
    assertTrue(e.getMessage(), e.getMessage().contains("does not match its digest " + pin.blob()));
  }

  /*
   * With IfNotPresent, the repository's bundle pins a new job only if the registry still has it: a
   * registry may garbage-collect a manifest that no tag names any more. Otherwise the reference is
   * pulled again.
   */
  @Test
  public void cachedBundleOnlyIfTheRegistryHasIt() {
    var manifest1 = registry.push("team/app", "1.0", V1, SAB_MEDIA_TYPE);
    load("team/app:1.0", EBundlePullPolicy.IfNotPresent);
    var heads = registry.headRequests.get();
    assertEquals(
        manifest1,
        load("team/app:1.0", EBundlePullPolicy.IfNotPresent).pin().manifest().toString());
    assertEquals("HEAD of the manifest and of the blob", heads + 2, registry.headRequests.get());
    /* The tag moves, and the registry collects the old manifest and blob. */
    var manifest2 = registry.push("team/app", "1.0", V2, SAB_MEDIA_TYPE);
    registry.deleteManifest("team/app", manifest1);
    registry.deleteBlob(Digest.sha256(V1).toString());
    var loaded = load("team/app:1.0", EBundlePullPolicy.IfNotPresent);
    assertArrayEquals(V2, loaded.content());
    assertEquals(manifest2, loaded.pin().manifest().toString());
    assertArrayEquals(V2, repository.bundles.get("app.sab"));
  }

  /*
   * A width change of a pinned job whose PEs pull from the registry: the repository's copy is used
   * only if the registry still has the bundle (else its new PE pods could not pull it).
   */
  @Test
  public void pinnedBundleOfTheRepositoryOnlyIfTheRegistryHasIt() {
    registry.push("team/app", "1.0", V1, SAB_MEDIA_TYPE);
    var pin = load("team/app:1.0", EBundlePullPolicy.IfNotPresent).pin();
    registry.deleteBlob(pin.blob().toString());
    var e =
        assertThrows(
            BundleLoadException.class,
            () -> loader.loadPinned("app.sab", pin, Optional.empty(), repository, true));
    assertTrue(e.getMessage(), e.getMessage().contains("the registry no longer has the bundle"));
    assertTrue(e.getMessage(), e.getMessage().contains("submit the job again"));
    /* PEs that read the repository (PE pulls off): the repository's copy. */
    assertArrayEquals(V1, loader.loadPinned("app.sab", pin, Optional.empty(), repository, false));
  }

  private static final PinResolution.Evidence ANY = content -> Optional.empty();

  /* The evidence that the job runs this content: V1 only. */
  private static final PinResolution.Evidence RUNS_V1 =
      content -> java.util.Arrays.equals(content, V1) ? Optional.empty() : Optional.of("is not V1");

  /*
   * A job of an earlier controller: the repository's bundle if it came from the reference, the
   * registry still has it, and the job runs it.
   */
  @Test
  public void resolvePinFromTheRepository() {
    var manifest = registry.push("team/app", "1.0", V1, SAB_MEDIA_TYPE);
    load("team/app:1.0", EBundlePullPolicy.IfNotPresent);
    registry.push("team/app", "1.0", V2, SAB_MEDIA_TYPE);
    var manifests = registry.manifestRequests.get();
    var blobs = registry.blobRequests.get();
    var pin =
        loader
            .resolvePin("app.sab", ref("team/app:1.0"), Optional.empty(), repository, RUNS_V1)
            .pin()
            .orElseThrow();
    assertEquals(manifests, registry.manifestRequests.get());
    assertEquals(blobs, registry.blobRequests.get());
    assertEquals(manifest, pin.manifest().toString());
    assertEquals(Digest.sha256(V1), pin.blob());
    /* The registry collected it: not pinned to it, nor to what the tag names now (not V1). */
    registry.deleteBlob(Digest.sha256(V1).toString());
    var resolution =
        loader.resolvePin("app.sab", ref("team/app:1.0"), Optional.empty(), repository, RUNS_V1);
    assertFalse(resolution.pin().isPresent());
    assertTrue(resolution.reason(), resolution.reason().contains("is no longer in the registry"));
    assertTrue(resolution.reason(), resolution.reason().contains("is not V1"));
  }

  /*
   * The repository has nothing (a new controller pod without persistence): what the reference names
   * now, its bundle pulled to check it, only if the job runs it. The tag moved: not pinned.
   */
  @Test
  public void resolvePinFromTheRegistry() {
    var manifest1 = registry.push("team/app", "1.0", V1, SAB_MEDIA_TYPE);
    var pin =
        loader
            .resolvePin("app.sab", ref("team/app:1.0"), Optional.empty(), repository, RUNS_V1)
            .pin()
            .orElseThrow();
    assertEquals(manifest1, pin.manifest().toString());
    assertEquals(Digest.sha256(V1), pin.blob());
    assertEquals(V1.length, pin.size());
    assertTrue("nothing stored", repository.bundles.isEmpty());
    registry.push("team/app", "1.0", V2, SAB_MEDIA_TYPE);
    var resolution =
        loader.resolvePin("app.sab", ref("team/app:1.0"), Optional.empty(), repository, RUNS_V1);
    assertFalse(resolution.pin().isPresent());
    assertTrue(
        resolution.reason(), resolution.reason().contains("the bundle repository has no app.sab"));
    assertTrue(
        resolution.reason(), resolution.reason().contains(Digest.sha256(V2) + ", is not V1"));
    /* What the repository holds came from another reference: not evidence. */
    loader.load(
        "app.sab",
        ref("team/app@" + manifest1),
        EBundlePullPolicy.Always,
        Optional.empty(),
        repository);
    resolution =
        loader.resolvePin("app.sab", ref("team/app:1.0"), Optional.empty(), repository, RUNS_V1);
    assertFalse(resolution.pin().isPresent());
    assertTrue(resolution.reason(), resolution.reason().contains("was not pulled from"));
    assertTrue(
        loader
            .resolvePin("app.sab", ref("team/app:1.0"), Optional.empty(), repository, ANY)
            .pin()
            .isPresent());
    /* The registry cannot be asked: an error, to try again later. */
    registry.down = true;
    var e =
        assertThrows(
            BundleLoadException.class,
            () ->
                loader.resolvePin(
                    "app.sab", ref("team/app:1.0"), Optional.empty(), repository, RUNS_V1));
    assertTrue(e.getMessage(), e.getMessage().contains("HTTP 503"));
  }
}
