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
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.ResourceRequirements;
import io.fabric8.kubernetes.api.model.Volume;
import io.fabric8.kubernetes.api.model.VolumeMount;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.Test;

/**
 * The PE pods of a job pinned to a bundle of a registry: an init container pulls the bundle by
 * digest, with the registry credentials in a volume that it alone mounts; the PE container reads
 * the bundle from the shared volume and has neither the credentials nor the bundle repository's
 * password.
 */
public class PodSpecBuilderBundleTest {

  private static final String SECRET = "registry-pull";
  private static final BundlePin PIN =
      new BundlePin(
          OciReference.parse("oci://registry.example.com:5000/team/app:1.0"),
          Digest.sha256("manifest".getBytes(StandardCharsets.UTF_8)),
          Digest.sha256("bundle".getBytes(StandardCharsets.UTF_8)),
          6);

  private static Job job(BundlePin pin, String secret) {
    var job = new Job();
    var annotations = new HashMap<String, String>();
    if (pin != null) {
      annotations.put(STREAMS_BUNDLE_ANNOTATION_KEY, pin.toJson());
    }
    job.setMetadata(
        new ObjectMetaBuilder()
            .withName("app")
            .withNamespace("streams")
            .withUid("6c0f9a8e-1b2d-4e3f-8a9b-0c1d2e3f4a5b")
            .withAnnotations(annotations)
            .build());
    var spec = new JobSpec();
    spec.getBundle().setUrl("oci://registry.example.com:5000/team/app:1.0");
    spec.getBundle().setSecret(secret);
    job.setSpec(spec);
    return job;
  }

  private static PodSpec build(Job job, MockEnvironment env) {
    return build(job, env, null);
  }

  private static PodSpec build(Job job, MockEnvironment env, String peImage) {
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
    spec.setBundleName("app-1.0-12345678.sab");
    spec.setImage(peImage);
    spec.setResources(
        new ResourceRequirements(
            List.of(), Map.of("memory", new Quantity("1Gi")), Map.of("cpu", new Quantity("1"))));
    pe.setSpec(spec);
    var cm = new ConfigMapBuilder().withNewMetadata().withName("app-0").endMetadata().build();
    return new PodSpecBuilder(null, job, pe, cm, null, env)
        .withApiTokenSecret(java.util.Optional.of("app-api-token-0123456789"))
        .build();
  }

  private static MockEnvironment env() {
    return new MockEnvironment("/tmp/");
  }

  private static Map<String, EnvVar> env(Container c) {
    return c.getEnv() == null
        ? Map.of()
        : c.getEnv().stream().collect(Collectors.toMap(EnvVar::getName, e -> e));
  }

  private static Map<String, VolumeMount> mounts(Container c) {
    return c.getVolumeMounts().stream().collect(Collectors.toMap(VolumeMount::getName, m -> m));
  }

  private static Map<String, Volume> volumes(PodSpec pod) {
    return pod.getVolumes().stream().collect(Collectors.toMap(Volume::getName, v -> v));
  }

  @Test
  public void initContainerPullsThePinnedBundle() {
    var env = env();
    env.setInsecureRegistries("registry.example.com:5000");
    var pod = build(job(PIN, SECRET), env);
    assertEquals(1, pod.getInitContainers().size());
    var init = pod.getInitContainers().get(0);
    var pe = pod.getContainers().get(0);
    assertEquals(PodSpecBuilder.BUNDLE_INIT_CONTAINER, init.getName());
    /* The controller's image (its bundle puller), the instance's pull policy. */
    assertEquals(env.getControllerImage(), init.getImage());
    assertEquals("IfNotPresent", init.getImagePullPolicy());
    assertTrue(init.getCommand() == null || init.getCommand().isEmpty());
    assertEquals(
        List.of(
            "/usr/local/streams/system/impl/bin/streams-k8s-bundle-pull",
            "--reference",
            "oci://registry.example.com:5000/team/app@" + PIN.manifest(),
            "--blob",
            PIN.blob().toString(),
            "--size",
            "6",
            "--output",
            "/bundle/bundle.sab",
            "--docker-config",
            "/etc/streams/registry/config.json"),
        init.getArgs());
    /* The insecure registries of the controller; nothing else in its environment. */
    assertEquals(
        List.of(new EnvVar("STREAMS_INSECURE_REGISTRIES", "registry.example.com:5000", null)),
        init.getEnv());
    assertEquals("FallbackToLogsOnError", init.getTerminationMessagePolicy());
    assertEquals(pe.getResources(), init.getResources());
    /* The restricted security context, and a read-only root file system. */
    var sc = init.getSecurityContext();
    assertEquals(Boolean.FALSE, sc.getAllowPrivilegeEscalation());
    assertEquals(List.of("ALL"), sc.getCapabilities().getDrop());
    assertTrue(sc.getCapabilities().getAdd() == null || sc.getCapabilities().getAdd().isEmpty());
    assertEquals(Boolean.TRUE, sc.getReadOnlyRootFilesystem());
    assertNull(sc.getPrivileged());
    assertEquals(Boolean.TRUE, pod.getSecurityContext().getRunAsNonRoot());
    assertEquals("RuntimeDefault", pod.getSecurityContext().getSeccompProfile().getType());
    assertEquals(Boolean.FALSE, pod.getAutomountServiceAccountToken());
    /* Its mounts: the bundle volume, and the credentials, read-only. */
    var initMounts = mounts(init);
    assertEquals(2, initMounts.size());
    assertEquals("/bundle", initMounts.get(PodSpecBuilder.BUNDLE_VOLUME).getMountPath());
    assertNull(initMounts.get(PodSpecBuilder.BUNDLE_VOLUME).getReadOnly());
    var credentials = initMounts.get(PodSpecBuilder.REGISTRY_CREDENTIALS_VOLUME);
    assertEquals("/etc/streams/registry", credentials.getMountPath());
    assertEquals(Boolean.TRUE, credentials.getReadOnly());
    /* The volumes: an emptyDir, and the secret's .dockerconfigjson alone, optional. */
    var volumes = volumes(pod);
    assertTrue(volumes.get(PodSpecBuilder.BUNDLE_VOLUME).getEmptyDir() != null);
    var secret = volumes.get(PodSpecBuilder.REGISTRY_CREDENTIALS_VOLUME).getSecret();
    assertEquals(SECRET, secret.getSecretName());
    assertEquals(Boolean.TRUE, secret.getOptional());
    assertEquals(1, secret.getItems().size());
    assertEquals(".dockerconfigjson", secret.getItems().get(0).getKey());
    assertEquals("config.json", secret.getItems().get(0).getPath());
  }

  @Test
  public void peContainerReadsTheBundleWithoutCredentials() {
    var pod = build(job(PIN, SECRET), env());
    var pe = pod.getContainers().get(0);
    var env = env(pe);
    assertEquals("/bundle/bundle.sab", env.get("STREAMS_SAB_FILE").getValue());
    assertEquals("app-1.0-12345678.sab", env.get("STREAMS_SAB_NAME").getValue());
    /* Not the bundle repository's password: it does not use the repository. */
    assertFalse(env.containsKey("REDISCLI_AUTH"));
    /* Its job's token of the REST API, as every PE. */
    assertEquals(
        "app-api-token-0123456789",
        env.get("STREAMS_API_TOKEN").getValueFrom().getSecretKeyRef().getName());
    /* The bundle, read-only; not the credentials. */
    var mounts = mounts(pe);
    assertEquals(Boolean.TRUE, mounts.get(PodSpecBuilder.BUNDLE_VOLUME).getReadOnly());
    assertFalse(mounts.containsKey(PodSpecBuilder.REGISTRY_CREDENTIALS_VOLUME));
    /* Nothing of the secret in its arguments or environment, by value or by reference. */
    assertEquals(List.of("/usr/local/streams/system/impl/bin/streams-k8s-bootstrap"), pe.getArgs());
    for (var e : pe.getEnv()) {
      assertFalse(e.getName(), String.valueOf(e.getValue()).contains(SECRET));
      if (e.getValueFrom() != null && e.getValueFrom().getSecretKeyRef() != null) {
        assertFalse(e.getName(), SECRET.equals(e.getValueFrom().getSecretKeyRef().getName()));
      }
    }
    assertTrue(pe.getEnvFrom() == null || pe.getEnvFrom().isEmpty());
  }

  /*
   * A job with its own PE image (an older runtime, say): the init container still runs the
   * controller's image, whose bundle puller is the controller's version.
   */
  @Test
  public void initContainerRunsTheControllersImage() {
    var env = env();
    env.setControllerImage("registry.example.com/osstreams/streams-runtime:7.new");
    var pod = build(job(PIN, SECRET), env, "registry.example.com/team/old-runtime:6");
    assertEquals("registry.example.com/team/old-runtime:6", pod.getContainers().get(0).getImage());
    assertEquals(
        "registry.example.com/osstreams/streams-runtime:7.new",
        pod.getInitContainers().get(0).getImage());
  }

  /*
   * The registries' CA certificates and proxy of the controller: the CA's volume (the config map's
   * key alone, optional) mounted into the init container only, the variables in its environment.
   */
  @Test
  public void registryCaAndProxy() {
    var env = env();
    env.setRegistryCa("registry-ca", null);
    env.setRegistryProxy("http://proxy.example.com:3128", ".cluster.local,10.0.0.1");
    var pod = build(job(PIN, SECRET), env);
    var init = pod.getInitContainers().get(0);
    var vars = env(init);
    assertEquals(
        "/etc/streams/registry-ca/ca.crt", vars.get("STREAMS_REGISTRY_CA_FILE").getValue());
    assertEquals(
        "http://proxy.example.com:3128", vars.get("STREAMS_REGISTRY_HTTPS_PROXY").getValue());
    assertEquals(".cluster.local,10.0.0.1", vars.get("STREAMS_REGISTRY_NO_PROXY").getValue());
    var ca = mounts(init).get(PodSpecBuilder.REGISTRY_CA_VOLUME);
    assertEquals("/etc/streams/registry-ca", ca.getMountPath());
    assertEquals(Boolean.TRUE, ca.getReadOnly());
    var volume = volumes(pod).get(PodSpecBuilder.REGISTRY_CA_VOLUME).getConfigMap();
    assertEquals("registry-ca", volume.getName());
    assertEquals(Boolean.TRUE, volume.getOptional());
    assertEquals("ca.crt", volume.getItems().get(0).getKey());
    assertEquals("ca.crt", volume.getItems().get(0).getPath());
    assertFalse(mounts(pod.getContainers().get(0)).containsKey(PodSpecBuilder.REGISTRY_CA_VOLUME));
    assertFalse(env(pod.getContainers().get(0)).containsKey("STREAMS_REGISTRY_CA_FILE"));
    /* A secret instead of a config map. */
    env.setRegistryCa(null, "registry-ca-secret");
    pod = build(job(PIN, SECRET), env);
    assertEquals(
        "registry-ca-secret",
        volumes(pod).get(PodSpecBuilder.REGISTRY_CA_VOLUME).getSecret().getSecretName());
  }

  /*
   * PE pulls turned off (processingElements.pullBundles=false): the PEs of a pinned job fetch the
   * bundle from the repository.
   */
  @Test
  public void pesPullTurnedOff() {
    var env = env();
    env.setPesPullBundles(false);
    var pod = build(job(PIN, SECRET), env);
    assertTrue(pod.getInitContainers().isEmpty());
    assertEquals(
        MockEnvironment.REPOSITORY_SECRET,
        env(pod.getContainers().get(0))
            .get("REDISCLI_AUTH")
            .getValueFrom()
            .getSecretKeyRef()
            .getName());
    assertFalse(volumes(pod).containsKey(PodSpecBuilder.REGISTRY_CREDENTIALS_VOLUME));
  }

  /*
   * A pin that does not belong to the job's spec.bundle (another repository, another tag, another
   * digest, not an oci:// URL) is never used.
   */
  @Test
  public void pinOfAnotherReferenceIsIgnored() {
    for (var url :
        List.of(
            "oci://registry.example.com:5000/team/other:1.0",
            "oci://other.example.com:5000/team/app:1.0",
            "oci://registry.example.com:5000/team/app:2.0",
            "oci://registry.example.com:5000/team/app:1.0@" + PIN.blob(),
            "https://api.github.com/repos/team/app/contents/app.sab")) {
      var job = job(PIN, SECRET);
      job.getSpec().getBundle().setUrl(url);
      assertTrue(url, build(job, env()).getInitContainers().isEmpty());
    }
    var job = job(PIN, SECRET);
    job.getSpec().getBundle().setUrl(null);
    assertTrue(build(job, env()).getInitContainers().isEmpty());
    /* The pin's own digest in the URL: used. */
    job = job(PIN, SECRET);
    job.getSpec()
        .getBundle()
        .setUrl("oci://registry.example.com:5000/team/app:1.0@" + PIN.manifest());
    var pin =
        new BundlePin(
            OciReference.parse(job.getSpec().getBundle().getUrl()),
            PIN.manifest(),
            PIN.blob(),
            PIN.size());
    job.getMetadata().getAnnotations().put(STREAMS_BUNDLE_ANNOTATION_KEY, pin.toJson());
    assertEquals(1, build(job, env()).getInitContainers().size());
  }

  @Test
  public void pinnedJobWithoutSecret() {
    var pod = build(job(PIN, null), env());
    var init = pod.getInitContainers().get(0);
    assertFalse(init.getArgs().contains("--docker-config"));
    assertEquals(1, init.getVolumeMounts().size());
    assertTrue(init.getEnv() == null || init.getEnv().isEmpty());
    assertFalse(volumes(pod).containsKey(PodSpecBuilder.REGISTRY_CREDENTIALS_VOLUME));
  }

  /* A job not pinned (a bundle of the repository or of GitHub, or a job not pinned yet). */
  @Test
  public void unpinnedJobFetchesFromTheRepository() {
    var pod = build(job(null, SECRET), env());
    assertTrue(pod.getInitContainers() == null || pod.getInitContainers().isEmpty());
    var pe = pod.getContainers().get(0);
    var env = env(pe);
    assertFalse(env.containsKey("STREAMS_SAB_FILE"));
    assertEquals(
        MockEnvironment.REPOSITORY_SECRET,
        env.get("REDISCLI_AUTH").getValueFrom().getSecretKeyRef().getName());
    assertFalse(mounts(pe).containsKey(PodSpecBuilder.BUNDLE_VOLUME));
    assertFalse(volumes(pod).containsKey(PodSpecBuilder.BUNDLE_VOLUME));
    assertFalse(volumes(pod).containsKey(PodSpecBuilder.REGISTRY_CREDENTIALS_VOLUME));
    /* An annotation that is not a pin is ignored. */
    var job = job(null, SECRET);
    job.getMetadata().getAnnotations().put(STREAMS_BUNDLE_ANNOTATION_KEY, "{\"reference\":1}");
    assertTrue(build(job, env()).getInitContainers().isEmpty());
  }
}
