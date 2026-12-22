/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.k8s.pods.pes;

import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_BUNDLE_ANNOTATION_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_JOB_LABEL_KEY;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.ibm.streams.controller.bundle.oci.BundlePin;
import com.ibm.streams.controller.bundle.oci.Digest;
import com.ibm.streams.controller.bundle.oci.OciReference;
import com.ibm.streams.controller.crds.jobs.Job;
import com.ibm.streams.controller.crds.jobs.JobSpec;
import com.ibm.streams.controller.crds.pes.ProcessingElement;
import com.ibm.streams.controller.crds.pes.ProcessingElementSpec;
import com.ibm.streams.mock.MockEnvironment;
import io.fabric8.kubernetes.api.model.ConfigMapBuilder;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.EnvVar;
import io.fabric8.kubernetes.api.model.KeyToPath;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.PodSpec;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.Test;

/**
 * With TLS, the PE pods trust the CA of the REST APIs and of the bundle repository: they mount the
 * CA bundle that the controller publishes in a config map, never a secret (no node that runs a PE
 * can read a TLS key through it), and get its path. Without TLS, nothing.
 */
public class PodSpecBuilderTlsTest {

  private static final String TLS_SECRET = "osstreams-tls";
  private static final BundlePin PIN =
      new BundlePin(
          OciReference.parse("oci://registry.example.com/team/app:1.0"),
          Digest.sha256("manifest".getBytes(StandardCharsets.UTF_8)),
          Digest.sha256("bundle".getBytes(StandardCharsets.UTF_8)),
          6);

  private static Job job(BundlePin pin) {
    var job = new Job();
    var annotations = new HashMap<String, String>();
    var spec = new JobSpec();
    if (pin != null) {
      annotations.put(STREAMS_BUNDLE_ANNOTATION_KEY, pin.toJson());
      spec.getBundle().setUrl("oci://registry.example.com/team/app:1.0");
    } else {
      spec.getBundle().setName("app.sab");
    }
    job.setMetadata(
        new ObjectMetaBuilder()
            .withName("app")
            .withNamespace("streams")
            .withUid("6c0f9a8e-1b2d-4e3f-8a9b-0c1d2e3f4a5b")
            .withAnnotations(annotations)
            .build());
    job.setSpec(spec);
    return job;
  }

  private static PodSpec build(Job job, MockEnvironment env) {
    return build(job, env, spec -> {});
  }

  private static PodSpec build(
      Job job, MockEnvironment env, java.util.function.Consumer<ProcessingElementSpec> edit) {
    return builder(job, env, edit).build();
  }

  private static PodSpecBuilder builder(
      Job job, MockEnvironment env, java.util.function.Consumer<ProcessingElementSpec> edit) {
    var pe = new ProcessingElement();
    pe.setMetadata(
        new ObjectMetaBuilder()
            .withName("app-0")
            .withNamespace("streams")
            .withLabels(new HashMap<>(Map.of(STREAMS_JOB_LABEL_KEY, "app")))
            .build());
    var spec = new ProcessingElementSpec();
    spec.setId(BigInteger.ZERO);
    spec.setLaunchCount(1);
    spec.setBundleName("app.sab");
    edit.accept(spec);
    pe.setSpec(spec);
    var cm = new ConfigMapBuilder().withNewMetadata().withName("app-0").endMetadata().build();
    return new PodSpecBuilder(null, job, pe, cm, null, env);
  }

  private static MockEnvironment env(String tlsSecret) {
    var env = new MockEnvironment("/tmp/");
    env.setTlsSecret(tlsSecret);
    return env;
  }

  private static Map<String, String> tlsEnv(Container c) {
    return c.getEnv().stream()
        .filter(e -> e.getName().startsWith("STREAMS_TLS_"))
        .collect(Collectors.toMap(EnvVar::getName, EnvVar::getValue));
  }

  private static void assertTrustsTheCa(PodSpec pod) {
    /* No volume of a secret of the installation: the nodes of PEs never read a TLS secret. */
    assertTrue(
        pod.getVolumes().stream()
            .noneMatch(
                v -> v.getSecret() != null && TLS_SECRET.equals(v.getSecret().getSecretName())));
    var volumes =
        pod.getVolumes().stream()
            .filter(v -> v.getName().equals("tls-ca"))
            .collect(Collectors.toList());
    assertEquals(1, volumes.size());
    var volume = volumes.get(0);
    assertEquals("streams-tls-ca-bundle", volume.getConfigMap().getName());
    assertEquals(
        List.of("ca.crt"),
        volume.getConfigMap().getItems().stream()
            .map(KeyToPath::getKey)
            .collect(Collectors.toList()));
    var pe = pod.getContainers().get(0);
    var mounts =
        pe.getVolumeMounts().stream()
            .filter(m -> m.getName().equals("tls-ca"))
            .collect(Collectors.toList());
    assertEquals(1, mounts.size());
    assertEquals("/etc/streams/tls-ca", mounts.get(0).getMountPath());
    assertTrue(mounts.get(0).getReadOnly());
    assertNull(mounts.get(0).getSubPath());
    assertEquals(Map.of("STREAMS_TLS_CA_FILE", "/etc/streams/tls-ca/ca.crt"), tlsEnv(pe));
    assertEquals("on", com.ibm.streams.controller.k8s.pods.PodFactory.tlsStamp(pod));
  }

  /* A PE of a bundle of the repository: its bootstrap fetches it over TLS, and the PE calls HTTPS. */
  @Test
  public void repositoryBundle() {
    var pod = build(job(null), env(TLS_SECRET));
    assertTrustsTheCa(pod);
    assertTrue(pod.getInitContainers() == null || pod.getInitContainers().isEmpty());
  }

  /*
   * A PE of a pinned bundle: the init container pulls from the registry (its own CA, not this one);
   * the PE calls the APIs with HTTPS.
   */
  @Test
  public void pinnedBundle() {
    var pod = build(job(PIN), env(TLS_SECRET));
    assertTrustsTheCa(pod);
    var init = pod.getInitContainers().get(0);
    assertTrue(init.getVolumeMounts().stream().noneMatch(m -> m.getName().equals("tls-ca")));
    assertTrue(tlsEnv(init).isEmpty());
  }

  /* Without TLS: no volume of the secret, no variable; the PE calls plain HTTP. */
  @Test
  public void withoutTls() {
    for (var job : List.of(job(null), job(PIN))) {
      var pod = build(job, env(null));
      assertTrue(pod.getVolumes().stream().noneMatch(v -> v.getName().startsWith("tls")));
      assertTrue(tlsEnv(pod.getContainers().get(0)).isEmpty());
      assertFalse(
          pod.getContainers().get(0).getVolumeMounts().stream()
              .anyMatch(m -> m.getName().startsWith("tls")));
      assertEquals("off", com.ibm.streams.controller.k8s.pods.PodFactory.tlsStamp(pod));
    }
  }

  /*
   * A secret of the installation (the repository's password, the API's token, a TLS secret), or
   * one named as a job's token (existing or not), is never mounted into a PE, even for a job that
   * an earlier controller accepted, and the builder says why (the pod state machine then creates
   * no pod); another is, one with "-api-token-" in its name included.
   */
  @Test
  public void noSecretOfTheInstallation() {
    var env = env(TLS_SECRET);
    for (var secret :
        List.of(
            MockEnvironment.REPOSITORY_SECRET,
            MockEnvironment.API_SECRET,
            TLS_SECRET,
            "other-api-token-0123abcdef")) {
      var builder =
          builder(
              job(null),
              env,
              spec -> {
                spec.setAppPropertiesSecret(secret);
                spec.setRestrictedPropertiesSecret(secret);
              });
      assertEquals(secret, 2, builder.getRefusals().size());
      assertTrue(
          builder.getRefusals().get(0),
          builder
              .getRefusals()
              .get(0)
              .startsWith("appPropertiesSecret names the secret " + secret + ", which a job"));
      var pod = builder.build();
      assertTrue(
          secret,
          pod.getVolumes().stream()
              .noneMatch(
                  v -> v.getSecret() != null && secret.equals(v.getSecret().getSecretName())));
    }
    for (var secret : List.of("app-properties", "github-api-token-ro", "x-api-token-012345678")) {
      var builder = builder(job(null), env, spec -> spec.setAppPropertiesSecret(secret));
      assertTrue(builder.getRefusals().isEmpty());
      assertTrue(
          secret,
          builder.build().getVolumes().stream()
              .anyMatch(
                  v -> v.getSecret() != null && secret.equals(v.getSecret().getSecretName())));
    }
  }

  /*
   * Data-plane TLS: with it on, never a PE pod without its job's secret (it would talk in clear);
   * the pod's stamp is read from its spec: the secret it mounts.
   */
  @Test
  public void dataPlaneTlsNeedsTheJobsSecret() {
    var env = env(null);
    env.setDataPlaneTls(true);
    try {
      build(job(null), env);
      org.junit.Assert.fail("a PE pod without its job's data-plane TLS secret");
    } catch (IllegalStateException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("data-plane TLS"));
    }
    var pod =
        builder(job(null), env, spec -> {})
            .withDataTlsSecret(java.util.Optional.of("app-data-tls-0123456789"))
            .build();
    assertEquals(
        "on:app-data-tls-0123456789", com.ibm.streams.controller.tls.DataPlaneTls.stampOf(pod));
    /*
     * The CRLs: the config map, read-only, mounted by the PE container alone, whose variable names
     * the file.
     */
    var crl =
        pod.getVolumes().stream()
            .filter(v -> v.getName().equals("data-tls-crl"))
            .findFirst()
            .orElseThrow();
    assertEquals("streams-data-plane-crl", crl.getConfigMap().getName());
    assertEquals(Integer.valueOf(0444), crl.getConfigMap().getDefaultMode());
    assertEquals("ca.crl", crl.getConfigMap().getItems().get(0).getKey());
    var pe = pod.getContainers().get(0);
    assertTrue(
        pe.getVolumeMounts().stream()
            .anyMatch(
                m ->
                    m.getName().equals("data-tls-crl")
                        && m.getMountPath().equals("/etc/streams/data-tls-crl")
                        && Boolean.TRUE.equals(m.getReadOnly())));
    assertTrue(
        pe.getEnv().stream()
            .anyMatch(
                e ->
                    e.getName().equals("STREAMS_DATA_TLS_CRL")
                        && e.getValue().equals("/etc/streams/data-tls-crl/ca.crl")));
    for (var init :
        pod.getInitContainers() == null
            ? java.util.List.<io.fabric8.kubernetes.api.model.Container>of()
            : pod.getInitContainers()) {
      assertTrue(
          init.getVolumeMounts() == null
              || init.getVolumeMounts().stream()
                  .noneMatch(m -> m.getName().startsWith("data-tls")));
    }
    /* A pod of an earlier controller, without the CRLs: another stamp, launched again. */
    pod.getVolumes().removeIf(v -> v.getName().equals("data-tls-crl"));
    assertEquals(
        "on:app-data-tls-0123456789,no-crl",
        com.ibm.streams.controller.tls.DataPlaneTls.stampOf(pod));
    assertTrue(
        com.ibm.streams.controller.tls.DataPlaneTls.mismatch(
            com.ibm.streams.controller.tls.DataPlaneTls.stampOf(pod),
            "on:app-data-tls-0123456789"));
    env.setDataPlaneTls(false);
    assertEquals("off", com.ibm.streams.controller.tls.DataPlaneTls.stampOf(build(job(null), env)));
    /* The transport security of Streams (an earlier controller): no job's secret. */
    var legacy = build(job(null), env);
    for (var c : legacy.getContainers()) {
      c.getEnv().removeIf(e -> e.getName().equals("STREAMS_TRANSPORT_SECURITY_TYPE"));
      c.getEnv().add(new EnvVar("STREAMS_TRANSPORT_SECURITY_TYPE", "TLSv1.3", null));
    }
    assertEquals("legacy", com.ibm.streams.controller.tls.DataPlaneTls.stampOf(legacy));
  }
}
