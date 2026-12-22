/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.bundle;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.ibm.streams.controller.bundle.oci.Digest;
import com.ibm.streams.controller.bundle.oci.FakeRegistry;
import com.ibm.streams.controller.bundle.oci.OciBundleLoader;
import com.ibm.streams.controller.bundle.oci.OciManifest;
import com.ibm.streams.controller.bundle.oci.OciReference;
import com.ibm.streams.controller.crds.jobs.BundleSpec;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * The Kubernetes bundle loader: bundles in the repository; the OCI path: dispatch, bundle names,
 * registry secrets.
 */
public class KubernetesBundleLoaderTest {

  private static final byte[] SAB = "PK\u0003\u0004 a bundle".getBytes(StandardCharsets.UTF_8);

  private FakeRegistry registry;
  private MemoryBundleRepository repository;
  private KubernetesClient client;
  private KubernetesBundleLoader loader;

  @Before
  public void setUp() throws IOException {
    registry = new FakeRegistry();
    repository = new MemoryBundleRepository();
    /* Never contacted: these jobs name no secret. */
    client =
        new KubernetesClientBuilder()
            .withConfig(new ConfigBuilder().withMasterUrl("http://127.0.0.1:1").build())
            .build();
    var oci =
        new OciBundleLoader(
            HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(),
            Set.of(registry.authority()),
            Duration.ofSeconds(10),
            Duration.ofSeconds(10));
    loader = new KubernetesBundleLoader(client, oci, ns -> repository);
  }

  @After
  public void tearDown() {
    client.close();
    registry.close();
  }

  private static BundleSpec spec(String name, String url) {
    var spec = new BundleSpec();
    spec.setName(name);
    spec.setUrl(url);
    return spec;
  }

  @Test
  public void namedBundle() {
    registry.push("e2e/app", "1.0", SAB, OciManifest.SAB_MEDIA_TYPE);
    var bundle =
        loader
            .load(spec("e2e.Main.sab", registry.url("e2e/app:1.0")), "streams", Optional.empty())
            .get();
    assertEquals("e2e.Main.sab", bundle.getName());
    assertArrayEquals(SAB, bundle.getContent());
    assertArrayEquals(SAB, repository.bundles.get("e2e.Main.sab"));
  }

  /* A job that names its bundle and no URL: the bundle the repository holds under that name. */
  @Test
  public void bundleInRepository() {
    repository.bundles.put("e2e.Main.sab", SAB);
    var bundle = loader.load(spec("e2e.Main.sab", null), "streams", Optional.empty()).get();
    assertEquals("e2e.Main.sab", bundle.getName());
    assertArrayEquals(SAB, bundle.getContent());
    assertEquals(0, repository.puts.get());
    var e =
        assertThrows(
            BundleLoadException.class,
            () -> loader.load(spec("other.sab", null), "streams", Optional.empty()));
    assertEquals(
        "the bundle other.sab is not in the bundle repository (Redis hash apps)", e.getMessage());
  }

  @Test
  public void unnamedBundle() {
    registry.push("e2e/app", "1.0", SAB, OciManifest.SAB_MEDIA_TYPE);
    var spec = spec(null, registry.url("e2e/app:1.0"));
    var expected = OciReference.parse(spec.getUrl()).defaultBundleName();
    assertEquals(expected, spec.effectiveName());
    var bundle = loader.load(spec, "streams", Optional.empty()).get();
    assertEquals(expected, bundle.getName());
    assertEquals(Set.of(expected), repository.bundles.keySet());
  }

  /*
   * A pinned job: the pinned bundle, by digest, whatever its URL names now (another bundle, another
   * repository); the pin of a job that has none.
   */
  @Test
  public void pinnedBundle() {
    registry.push("e2e/app", "1.0", SAB, OciManifest.SAB_MEDIA_TYPE);
    var spec = spec(null, registry.url("e2e/app:1.0"));
    var pin = loader.load(spec, "streams", Optional.empty()).get().getPin().orElseThrow();
    assertEquals(Digest.sha256(SAB), pin.blob());
    assertEquals(
        Optional.of(pin), loader.resolvePin(spec, "streams", content -> Optional.empty()).pin());
    var other = "PK\u0003\u0004 another bundle".getBytes(StandardCharsets.UTF_8);
    registry.push("e2e/app", "1.0", other, OciManifest.SAB_MEDIA_TYPE);
    repository.bundles.clear();
    var bundle = loader.load(spec, "streams", Optional.of(pin)).get();
    assertArrayEquals(SAB, bundle.getContent());
    assertEquals(Optional.of(pin), bundle.getPin());
    assertEquals(spec.effectiveName(), bundle.getName());
    spec.setUrl(registry.url("e2e/other:2.0"));
    assertArrayEquals(SAB, loader.load(spec, "streams", Optional.of(pin)).get().getContent());
    assertTrue(repository.bundles.isEmpty());
    /* No pin but for registries. */
    assertEquals(
        Optional.empty(),
        loader.resolvePin(spec("a.sab", null), "streams", content -> Optional.empty()).pin());
    assertEquals(
        Optional.empty(),
        loader
            .resolvePin(spec("a.sab", "https://api.github.com/x"), "streams", c -> Optional.empty())
            .pin());
  }

  @Test
  public void effectiveNames() {
    assertEquals("a.sab", spec("a.sab", null).effectiveName());
    assertEquals("a.sab", spec("a.sab", "https://api.github.com/x/a.sab").effectiveName());
    assertEquals(null, spec(null, "oci://not a reference").effectiveName());
    assertTrue(spec("", "oci://r.example.com/a:1").effectiveName().startsWith("a-1-"));
  }

  @Test
  public void invalidReference() {
    var e =
        assertThrows(
            BundleLoadException.class,
            () ->
                loader.load(
                    spec("a.sab", "oci://registry.example.com/app"), "streams", Optional.empty()));
    assertTrue(e.getMessage(), e.getMessage().startsWith("spec.bundle.url: no tag or digest"));
  }

  private static String dockerConfig(String registry) {
    var auth = Base64.getEncoder().encodeToString("robot:s3cret".getBytes(StandardCharsets.UTF_8));
    var json = "{\"auths\":{\"" + registry + "\":{\"auth\":\"" + auth + "\"}}}";
    return Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8));
  }

  @Test
  public void dockerConfigSecret() {
    var ref = OciReference.parse("oci://registry.example.com/team/app:1");
    var secret =
        new SecretBuilder()
            .withNewMetadata()
            .withName("pull")
            .endMetadata()
            .withType("kubernetes.io/dockerconfigjson")
            .withData(Map.of(".dockerconfigjson", dockerConfig("registry.example.com")))
            .build();
    var credentials = KubernetesBundleLoader.registryCredentials(secret, "pull", ref);
    assertEquals("robot", credentials.get().username());
    /* No entry for the registry: anonymous. */
    var other = OciReference.parse("oci://other.example.com/team/app:1");
    assertFalse(KubernetesBundleLoader.registryCredentials(secret, "pull", other).isPresent());
  }

  @Test
  public void unusableSecrets() {
    var ref = OciReference.parse("oci://registry.example.com/team/app:1");
    var e =
        assertThrows(
            BundleLoadException.class,
            () -> KubernetesBundleLoader.registryCredentials(null, "pull", ref));
    assertTrue(e.getMessage(), e.getMessage().contains("cannot find the secret pull"));
    var token =
        new SecretBuilder()
            .withData(
                Map.of(
                    "token",
                    Base64.getEncoder().encodeToString("t".getBytes(StandardCharsets.UTF_8))))
            .build();
    e =
        assertThrows(
            BundleLoadException.class,
            () -> KubernetesBundleLoader.registryCredentials(token, "github", ref));
    assertTrue(e.getMessage(), e.getMessage().contains("kubernetes.io/dockerconfigjson"));
    var broken =
        new SecretBuilder()
            .withData(
                Map.of(
                    ".dockerconfigjson",
                    Base64.getEncoder().encodeToString("{".getBytes(StandardCharsets.UTF_8))))
            .build();
    e =
        assertThrows(
            BundleLoadException.class,
            () -> KubernetesBundleLoader.registryCredentials(broken, "broken", ref));
    assertTrue(e.getMessage(), e.getMessage().contains("invalid Docker configuration"));
  }
}
