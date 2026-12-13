/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.bundle.oci;

import static com.ibm.streams.controller.bundle.oci.OciManifest.SAB_MEDIA_TYPE;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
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
    assertArrayEquals(V1, loader.loadPinned("app.sab", pin, Optional.empty(), repository));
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
    assertArrayEquals(V1, loader.loadPinned("app.sab", pin, Optional.empty(), repository));
    assertEquals("no manifest", manifests, registry.manifestRequests.get());
    assertEquals(blobs + 1, registry.blobRequests.get());
    assertEquals(puts, repository.puts.get());
    assertArrayEquals(V2, repository.bundles.get("app.sab"));
    /* An empty repository (a new controller pod without persistence): the same. */
    repository.bundles.clear();
    assertArrayEquals(V1, loader.loadPinned("app.sab", pin, Optional.empty(), repository));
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
            () -> loader.loadPinned("app.sab", pin, Optional.empty(), repository));
    assertTrue(e.getMessage(), e.getMessage().contains("does not match its digest " + pin.blob()));
  }

  /* A job of an earlier controller: the repository's bundle if it came from the reference. */
  @Test
  public void resolvePinFromTheRepository() {
    var manifest = registry.push("team/app", "1.0", V1, SAB_MEDIA_TYPE);
    load("team/app:1.0", EBundlePullPolicy.IfNotPresent);
    registry.push("team/app", "1.0", V2, SAB_MEDIA_TYPE);
    var manifests = registry.manifestRequests.get();
    var pin = loader.resolvePin("app.sab", ref("team/app:1.0"), Optional.empty(), repository);
    assertEquals(manifests, registry.manifestRequests.get());
    assertEquals(manifest, pin.manifest().toString());
    assertEquals(Digest.sha256(V1), pin.blob());
  }

  /* Else what the reference names in the registry now: its manifest only. */
  @Test
  public void resolvePinFromTheRegistry() {
    registry.push("team/app", "1.0", V1, SAB_MEDIA_TYPE);
    var manifest = registry.push("team/app", "1.0", V2, SAB_MEDIA_TYPE);
    /* What the repository holds came from another reference. */
    loader.load(
        "app.sab",
        ref("team/app:1.0@" + manifest),
        EBundlePullPolicy.Always,
        Optional.empty(),
        repository);
    repository.bundles.put("app.sab", V1);
    var blobs = registry.blobRequests.get();
    var pin = loader.resolvePin("app.sab", ref("team/app:1.0"), Optional.empty(), repository);
    assertEquals(manifest, pin.manifest().toString());
    assertEquals(Digest.sha256(V2), pin.blob());
    assertEquals(V2.length, pin.size());
    assertEquals("no blob", blobs, registry.blobRequests.get());
    registry.down = true;
    repository.bundles.clear();
    var e =
        assertThrows(
            BundleLoadException.class,
            () -> loader.resolvePin("app.sab", ref("team/app:1.0"), Optional.empty(), repository));
    assertTrue(e.getMessage(), e.getMessage().contains("HTTP 503"));
  }
}
