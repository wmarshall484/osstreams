/*
 * Copyright 2021 IBM Corporation
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.ibm.streams.controller.instance;

import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_JOB_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_PE_LABEL_KEY;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.ibm.streams.controller.crds.crs.ConsistentRegion;
import com.ibm.streams.controller.crds.crs.ConsistentRegionFactory;
import com.ibm.streams.controller.crds.crs.ConsistentRegionList;
import com.ibm.streams.controller.crds.crs.EConsistentRegionState;
import com.ibm.streams.controller.crds.jobs.Job;
import com.ibm.streams.controller.instance.utils.JobUtils;
import com.ibm.streams.mock.MockEnvironment;
import com.ibm.streams.mock.MockResourceBase;
import com.ibm.streams.mock.instance.MockResource;
import com.ibm.streams.utils.Probe;
import io.fabric8.kubernetes.api.model.EnvVar;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.client.dsl.NonDeletingOperation;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.junit.Rule;
import org.junit.Test;

public class ConsistentRegionsTest {

  @Rule public MockResource mock = new MockResource();

  private static final String CLAIM = "cr-checkpoints";

  /*
   * A job of the application with a consistent region, whose PEs checkpoint to a claim.
   */
  private static Job consistentJob(String name) {
    return JobUtils.withCheckpointVolumeClaim(
        JobUtils.makeJob(name, "apps.consistent.ConsistentRegion.sab", 1), CLAIM);
  }

  private List<Pod> pods(String jobName) {
    return mock.getPodClient().list().getItems().stream()
        .filter(p -> jobName.equals(p.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY)))
        .collect(Collectors.toList());
  }

  private static Optional<String> env(Pod pod, String name) {
    return pod.getSpec().getContainers().get(0).getEnv().stream()
        .filter(e -> e.getName().equals(name))
        .map(EnvVar::getValue)
        .findFirst();
  }

  /*
   * The PEs of a job with a checkpoint claim mount it at /checkpoint and checkpoint to that
   * directory.
   */
  @Test
  public void pesCheckpointToTheClaim() {
    mock.getJobClient().resource(consistentJob("claim")).createOr(NonDeletingOperation::update);
    mock.assertJobSubmitted("claim", 600);
    Probe.watchUntil("Pods", 60, () -> pods("claim").size() > 0, true);
    for (var pod : pods("claim")) {
      var volume =
          pod.getSpec().getVolumes().stream()
              .filter(v -> v.getName().equals("checkpoint-volume"))
              .findFirst()
              .orElseThrow();
      assertEquals(CLAIM, volume.getPersistentVolumeClaim().getClaimName());
      assertTrue(
          pod.getSpec().getContainers().get(0).getVolumeMounts().stream()
              .anyMatch(
                  m ->
                      m.getName().equals("checkpoint-volume")
                          && m.getMountPath().equals("/checkpoint")));
      assertEquals(Optional.of("fileSystem"), env(pod, "STREAMS_CHECKPOINT_REPOSITORY"));
      assertEquals(
          Optional.of("{ \"Dir\" : \"/checkpoint\" }"),
          env(pod, "STREAMS_CHECKPOINT_REPOSITORY_CONFIGURATION"));
    }
  }

  /*
   * What a restarted consistent region operator writes to each region: STARTED and not healthy,
   * and nothing else, from a copy of the region that may be stale (it was listed before another
   * write): no conflict, and the other fields are not written back. Written again, it changes
   * nothing.
   */
  @Test
  public void restartOfARegionWritesItsStateOnly() {
    mock.getJobClient().resource(consistentJob("restart")).createOr(NonDeletingOperation::update);
    mock.assertJobSubmitted("restart", 600);
    var regions = mock.getClient().resources(ConsistentRegion.class, ConsistentRegionList.class);
    Probe.watchUntil(
        "Consistent regions",
        60,
        () -> !regions.inNamespace(MockResourceBase.KUBE_NAMESPACE).list().getItems().isEmpty(),
        true);
    var stale = regions.inNamespace(MockResourceBase.KUBE_NAMESPACE).list().getItems().get(0);
    var name = stale.getMetadata().getName();
    var running =
        regions
            .inNamespace(MockResourceBase.KUBE_NAMESPACE)
            .withName(name)
            .edit(
                cr -> {
                  cr.getSpec().setState(EConsistentRegionState.PROCESSING);
                  cr.getSpec().setRegionHealthy(true);
                  cr.getSpec().setLastCompletedSeqID(7);
                  return cr;
                });
    var factory = ConsistentRegionFactory.forOperator(mock.getClient());
    var written = factory.updateConsistentRegion(stale, EConsistentRegionState.STARTED, false);
    assertEquals(EConsistentRegionState.STARTED, written.getSpec().getState());
    assertFalse(written.getSpec().isRegionHealthy());
    assertEquals(7, written.getSpec().getLastCompletedSeqID());
    assertNotEquals(
        running.getMetadata().getResourceVersion(), written.getMetadata().getResourceVersion());
    var again = factory.updateConsistentRegion(running, EConsistentRegionState.STARTED, false);
    assertEquals(EConsistentRegionState.STARTED, again.getSpec().getState());
    assertEquals(7, again.getSpec().getLastCompletedSeqID());
  }

  /*
   * Without a checkpoint store, the PEs of a consistent region would fail as they start: the job
   * is refused, with an event that says why.
   */
  @Test
  public void jobWithoutCheckpointStoreIsRefused() {
    Job job = JobUtils.makeJob("nostore", "apps.consistent.ConsistentRegion.sab", 1);
    mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
    Probe.watchUntil(
        "SubmissionFailed",
        60,
        () ->
            mock.getEventClient().list().getItems().stream()
                .anyMatch(
                    e ->
                        "nostore".equals(e.getInvolvedObject().getName())
                            && "SubmissionFailed".equals(e.getReason())
                            && e.getMessage().contains("no checkpoint store")),
        true);
    assertNull(mock.getJobClient().withName("nostore").get().getSpec().getId());
    assertTrue(pods("nostore").isEmpty());
  }

  /*
   * A job that names no checkpoint store checkpoints to the controller's host path
   * (STREAMS_CHECKPOINT_PATH), if it has one.
   */
  @Test
  public void pesCheckpointToTheControllerPath() {
    mock.setCheckpointPath("/var/streams/checkpoints");
    Job job = JobUtils.makeJob("hostpath", "apps.consistent.ConsistentRegion.sab", 1);
    mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
    mock.assertJobSubmitted("hostpath", 600);
    Probe.watchUntil("Pods", 60, () -> pods("hostpath").size() > 0, true);
    for (var pod : pods("hostpath")) {
      var volume =
          pod.getSpec().getVolumes().stream()
              .filter(v -> v.getName().equals("checkpoint-volume"))
              .findFirst()
              .orElseThrow();
      assertEquals("/var/streams/checkpoints", volume.getHostPath().getPath());
      assertEquals(Optional.of("fileSystem"), env(pod, "STREAMS_CHECKPOINT_REPOSITORY"));
    }
  }

  @Test
  public void parseConsistentRegionApplication() {
    Job job = consistentJob("test");
    mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
    mock.assertJobSubmitted("test", 600);
    assertEquals(1, mock.getCRClient().list().getItems().size());
    assertEquals(1, mock.getCROClient().list().getItems().size());
    assertNotNull(mock.getDeployment("test-consistent-region-operator"));
  }

  /*
   * A controller that stopped after it created the consistent region operator of a job, before it
   * created its deployment and service: the next controller creates them.
   */
  @Test
  public void missingOperatorDeploymentIsCreatedAtStart() {
    mock.getJobClient().resource(consistentJob("lost")).createOr(NonDeletingOperation::update);
    mock.assertJobSubmitted("lost", 600);
    var deployment = "lost-consistent-region-operator";
    var service = "streams-lost-consistentregion-api";
    assertNotNull(mock.getDeployment(deployment));
    assertNotNull(mock.getServiceClient().withName(service).get());
    mock.stopController();
    mock.deleteDeployment(deployment);
    mock.getServiceClient().withName(service).delete();
    Probe.watchUntil("DeploymentDeleted", 60, () -> mock.getDeployment(deployment) == null, true);
    mock.restartController();
    Probe.watchUntil("Deployment", 60, () -> mock.getDeployment(deployment) != null, true);
    Probe.watchUntil(
        "Service", 60, () -> mock.getServiceClient().withName(service).get() != null, true);
    assertEquals(1, mock.getCROClient().list().getItems().size());
  }

  /*
   * The consistent region operator checks the tokens of the REST API: the instance's, from the
   * API's secret (STREAMS_API_TOKEN), and its job's, which the job's PEs send to it, from the job's
   * token secret (STREAMS_JOB_API_TOKEN). References to the secrets, never the values.
   */
  @Test
  public void operatorApiToken() {
    Job job = consistentJob("crtoken");
    mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
    mock.assertJobSubmitted("crtoken", 600);
    var secretName =
        mock.getJobClient()
            .withName("crtoken")
            .get()
            .getMetadata()
            .getAnnotations()
            .get("streams.ibm.com/api-token-secret");
    var deployment = mock.getDeployment("crtoken-consistent-region-operator");
    assertNotNull(deployment);
    var containers = deployment.getSpec().getTemplate().getSpec().getContainers();
    assertEquals(1, containers.size());
    for (var expected :
        java.util.Map.of(
                "STREAMS_API_TOKEN",
                MockEnvironment.API_SECRET,
                "STREAMS_JOB_API_TOKEN",
                secretName)
            .entrySet()) {
      var token =
          containers.get(0).getEnv().stream()
              .filter(e -> e.getName().equals(expected.getKey()))
              .collect(Collectors.toList());
      assertEquals(expected.getKey(), 1, token.size());
      assertNull(token.get(0).getValue());
      var ref = token.get(0).getValueFrom().getSecretKeyRef();
      assertEquals(expected.getValue(), ref.getName());
      assertEquals("token", ref.getKey());
    }
    var secret =
        mock.getClient()
            .secrets()
            .inNamespace(com.ibm.streams.mock.MockResourceBase.KUBE_NAMESPACE)
            .withName(secretName)
            .get();
    var token =
        new String(
            java.util.Base64.getDecoder().decode(secret.getData().get("token")),
            java.nio.charset.StandardCharsets.UTF_8);
    assertEquals(
        com.ibm.streams.controller.instance.jobs.JobTokens.stampFor(
            secret.getMetadata().getUid(), token),
        deployment.getMetadata().getAnnotations().get("streams.ibm.com/api-token"));
  }

  /*
   * With TLS, the consistent region operator serves its API with HTTPS: it mounts the certificate
   * and key of the TLS secret (those two keys only, readable by its group) and gets their paths.
   * Without TLS, nothing.
   */
  @Test
  public void operatorTls() {
    mock.setTlsSecret("osstreams-tls");
    try {
      Job job = consistentJob("crtls");
      mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
      mock.assertJobSubmitted("crtls", 600);
      var pod =
          mock.getDeployment("crtls-consistent-region-operator").getSpec().getTemplate().getSpec();
      assertEquals(1, pod.getVolumes().size());
      var volume = pod.getVolumes().get(0);
      assertEquals("tls", volume.getName());
      assertEquals("osstreams-tls", volume.getSecret().getSecretName());
      assertEquals(Integer.valueOf(0440), volume.getSecret().getDefaultMode());
      assertEquals(
          List.of("tls.crt", "tls.key"),
          volume.getSecret().getItems().stream().map(i -> i.getKey()).collect(Collectors.toList()));
      assertEquals(Long.valueOf(2015), pod.getSecurityContext().getFsGroup());
      /* Its own service account (no secrets), one operator at a time, and its TLS stamped. */
      assertEquals(MockEnvironment.OPERATOR_SERVICE_ACCOUNT, pod.getServiceAccountName());
      var deployment = mock.getDeployment("crtls-consistent-region-operator");
      assertEquals("Recreate", deployment.getSpec().getStrategy().getType());
      assertEquals(
          "on:osstreams-tls", deployment.getMetadata().getAnnotations().get("streams.ibm.com/tls"));
      var container = pod.getContainers().get(0);
      assertEquals(1, container.getVolumeMounts().size());
      assertEquals("/etc/streams/tls", container.getVolumeMounts().get(0).getMountPath());
      assertTrue(container.getVolumeMounts().get(0).getReadOnly());
      var env =
          container.getEnv().stream()
              .filter(e -> e.getName().startsWith("STREAMS_TLS_"))
              .collect(Collectors.toMap(e -> e.getName(), e -> e.getValue()));
      assertEquals(
          Map.of(
              "STREAMS_TLS_CERT_FILE", "/etc/streams/tls/tls.crt",
              "STREAMS_TLS_KEY_FILE", "/etc/streams/tls/tls.key"),
          env);
    } finally {
      mock.setTlsSecret(null);
    }
  }

  @Test
  public void operatorWithoutTls() {
    Job job = consistentJob("crnotls");
    mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
    mock.assertJobSubmitted("crnotls", 600);
    var pod =
        mock.getDeployment("crnotls-consistent-region-operator").getSpec().getTemplate().getSpec();
    assertTrue(pod.getVolumes() == null || pod.getVolumes().isEmpty());
    assertNull(pod.getSecurityContext().getFsGroup());
    assertTrue(
        pod.getContainers().get(0).getEnv().stream()
            .noneMatch(e -> e.getName().startsWith("STREAMS_TLS_")));
  }

  /*
   * An upgrade that turns TLS on (or off): the new controller replaces the operator's deployment of
   * a running job, whose TLS is not its own, so that the PEs launched again with its settings reach
   * the operator.
   */
  @Test
  public void operatorReplacedWhenTlsChanges() {
    Job job = consistentJob("crswitch");
    mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
    mock.assertJobSubmitted("crswitch", 600);
    var name = "crswitch-consistent-region-operator";
    assertEquals(
        "off", mock.getDeployment(name).getMetadata().getAnnotations().get("streams.ibm.com/tls"));
    mock.setTlsSecret("osstreams-tls");
    try {
      mock.restartController();
      Probe.watchUntil(
          "Replaced",
          60,
          () ->
              "on:osstreams-tls"
                  .equals(
                      mock.getDeployment(name)
                          .getMetadata()
                          .getAnnotations()
                          .get("streams.ibm.com/tls")),
          true);
      var pod = mock.getDeployment(name).getSpec().getTemplate().getSpec();
      assertEquals("osstreams-tls", pod.getVolumes().get(0).getSecret().getSecretName());
      assertTrue(
          pod.getContainers().get(0).getEnv().stream()
              .anyMatch(e -> e.getName().equals("STREAMS_TLS_CERT_FILE")));
    } finally {
      mock.setTlsSecret(null);
    }
    mock.restartController();
    Probe.watchUntil(
        "Replaced again",
        60,
        () ->
            "off"
                .equals(
                    mock.getDeployment(name)
                        .getMetadata()
                        .getAnnotations()
                        .get("streams.ibm.com/tls")),
        true);
    var pod = mock.getDeployment(name).getSpec().getTemplate().getSpec();
    assertTrue(pod.getVolumes() == null || pod.getVolumes().isEmpty());
  }

  /*
   * An upgrade that turns telemetry on (or off, or changes it): the new controller replaces the
   * operator's deployment, whose telemetry is not its own. Its references to the telemetry's
   * secrets and config maps are optional: the operator still starts once they are deleted.
   */
  @Test
  public void operatorReplacedWhenTelemetryChanges() {
    Job job = consistentJob("crotel");
    mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
    mock.assertJobSubmitted("crotel", 600);
    var name = "crotel-consistent-region-operator";
    assertEquals(
        "off",
        mock.getDeployment(name).getMetadata().getAnnotations().get("streams.ibm.com/telemetry"));
    var controllerPod =
        new io.fabric8.kubernetes.api.model.PodBuilder()
            .withNewSpec()
            .addNewContainer()
            .withName("controller")
            .addNewEnv()
            .withName("STREAMS_TELEMETRY")
            .withValue("true")
            .endEnv()
            .addNewEnv()
            .withName("OTEL_EXPORTER_OTLP_HEADERS")
            .withNewValueFrom()
            .withNewSecretKeyRef("headers", "otel-auth", false)
            .endValueFrom()
            .endEnv()
            .addNewVolumeMount()
            .withName("telemetry-ca")
            .withMountPath("/etc/streams/telemetry/ca")
            .endVolumeMount()
            .endContainer()
            .addNewVolume()
            .withName("telemetry-ca")
            .withNewConfigMap()
            .withName("otel-ca")
            .endConfigMap()
            .endVolume()
            .endSpec()
            .build();
    var config =
        com.ibm.streams.controller.telemetry.TelemetryPodConfig.of(controllerPod, "controller");
    mock.setTelemetry(config);
    try {
      mock.restartController();
      Probe.watchUntil(
          "Replaced",
          60,
          () ->
              config
                  .stamp()
                  .equals(
                      mock.getDeployment(name)
                          .getMetadata()
                          .getAnnotations()
                          .get("streams.ibm.com/telemetry")),
          true);
      var pod = mock.getDeployment(name).getSpec().getTemplate().getSpec();
      var headers =
          pod.getContainers().get(0).getEnv().stream()
              .filter(e -> e.getName().equals("OTEL_EXPORTER_OTLP_HEADERS"))
              .findFirst()
              .orElseThrow();
      assertEquals("otel-auth", headers.getValueFrom().getSecretKeyRef().getName());
      assertEquals(Boolean.TRUE, headers.getValueFrom().getSecretKeyRef().getOptional());
      var ca =
          pod.getVolumes().stream()
              .filter(v -> v.getName().equals("telemetry-ca"))
              .findFirst()
              .orElseThrow();
      assertEquals(Boolean.TRUE, ca.getConfigMap().getOptional());
      /* The same settings: a controller that starts again keeps the deployment. */
      var version = mock.getDeployment(name).getMetadata().getResourceVersion();
      mock.restartController();
      try {
        java.util.concurrent.TimeUnit.SECONDS.sleep(5);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      assertEquals(version, mock.getDeployment(name).getMetadata().getResourceVersion());
    } finally {
      mock.setTelemetry(com.ibm.streams.controller.telemetry.TelemetryPodConfig.none());
    }
    mock.restartController();
    Probe.watchUntil(
        "Replaced again",
        60,
        () ->
            "off"
                .equals(
                    mock.getDeployment(name)
                        .getMetadata()
                        .getAnnotations()
                        .get("streams.ibm.com/telemetry")),
        true);
    var pod = mock.getDeployment(name).getSpec().getTemplate().getSpec();
    assertTrue(
        pod.getContainers().get(0).getEnv().stream()
            .noneMatch(e -> e.getName().startsWith("OTEL_")));
  }

  /*
   * A controller that cannot read its own pod at once (the API server refuses the request) reads
   * it again: its operators keep their deployments. A failed read taken for "no telemetry" (stamp
   * "off") would replace every one of them, and each region would reset.
   */
  @Test
  public void failedPodReadReplacesNoOperator() throws Exception {
    var client = mock.getClient();
    var ns = MockResource.KUBE_NAMESPACE;
    client
        .pods()
        .inNamespace(ns)
        .resource(
            new io.fabric8.kubernetes.api.model.PodBuilder()
                .withNewMetadata()
                .withName("osstreams-ctl")
                .withNamespace(ns)
                .endMetadata()
                .withNewSpec()
                .addNewContainer()
                .withName("controller")
                .addNewEnv()
                .withName("STREAMS_TELEMETRY")
                .withValue("true")
                .endEnv()
                .addNewEnv()
                .withName("OTEL_EXPORTER_OTLP_ENDPOINT")
                .withValue("https://collector:4318")
                .endEnv()
                .endContainer()
                .endSpec()
                .build())
        .create();
    java.util.function.Supplier<Pod> read =
        () -> client.pods().inNamespace(ns).withName("osstreams-ctl").get();
    var config =
        com.ibm.streams.controller.telemetry.TelemetryPodConfig.read(
            read, "controller", s -> false, 1, java.time.Duration.ZERO);
    assertTrue(!config.stamp().equals(com.ibm.streams.controller.telemetry.TelemetryPodConfig.OFF));
    mock.setTelemetry(config);
    try {
      Job job = consistentJob("crread");
      mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
      mock.assertJobSubmitted("crread", 600);
      var name = "crread-consistent-region-operator";
      assertEquals(
          config.stamp(),
          mock.getDeployment(name).getMetadata().getAnnotations().get("streams.ibm.com/telemetry"));
      var version = mock.getDeployment(name).getMetadata().getResourceVersion();
      /* The next controller's first two reads of its pod are refused. */
      var refused = new java.util.concurrent.atomic.AtomicInteger();
      mock.setApiRefusal(
          (method, path) ->
              method.equals("GET")
                      && path.contains("/pods/osstreams-ctl")
                      && refused.incrementAndGet() <= 2
                  ? 403
                  : null);
      com.ibm.streams.controller.telemetry.TelemetryPodConfig again;
      try {
        again =
            com.ibm.streams.controller.telemetry.TelemetryPodConfig.read(
                read, "controller", s -> false, 6, java.time.Duration.ofMillis(50));
      } finally {
        mock.setApiRefusal(null);
      }
      assertEquals(3, refused.get());
      assertEquals(config.stamp(), again.stamp());
      mock.setTelemetry(again);
      mock.restartController();
      try {
        java.util.concurrent.TimeUnit.SECONDS.sleep(5);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      assertEquals(version, mock.getDeployment(name).getMetadata().getResourceVersion());
    } finally {
      mock.setTelemetry(com.ibm.streams.controller.telemetry.TelemetryPodConfig.none());
    }
  }

  private static String apiTokenStamp(io.fabric8.kubernetes.api.model.apps.Deployment d) {
    return d.getMetadata().getAnnotations().get("streams.ibm.com/api-token");
  }

  private static Optional<String> secretRef(
      io.fabric8.kubernetes.api.model.apps.Deployment d, String name) {
    return d.getSpec().getTemplate().getSpec().getContainers().get(0).getEnv().stream()
        .filter(e -> e.getName().equals(name))
        .map(e -> e.getValueFrom().getSecretKeyRef().getName())
        .findFirst();
  }

  /*
   * An upgrade to job tokens: the operator of a job submitted without them has the instance's token
   * only, and would refuse the job's PEs launched again with their job's token. The new controller
   * replaces its deployment by one that also gets the job's token (stamp job:<secret UID>); back
   * without job tokens, by one that does not.
   */
  @Test
  public void operatorReplacedForJobTokens() {
    mock.setJobApiTokens(false);
    var name = "crtokens-consistent-region-operator";
    try {
      Job job = consistentJob("crtokens");
      mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
      mock.assertJobSubmitted("crtokens", 600);
      var before = mock.getDeployment(name);
      assertEquals("instance", apiTokenStamp(before));
      assertTrue(secretRef(before, "STREAMS_JOB_API_TOKEN").isEmpty());
      assertEquals(Optional.of(MockEnvironment.API_SECRET), secretRef(before, "STREAMS_API_TOKEN"));
    } finally {
      mock.setJobApiTokens(true);
    }
    mock.restartController();
    Probe.watchUntil(
        "Replaced", 60, () -> apiTokenStamp(mock.getDeployment(name)).startsWith("job:"), true);
    var secret =
        mock.getJobClient()
            .withName("crtokens")
            .get()
            .getMetadata()
            .getAnnotations()
            .get("streams.ibm.com/api-token-secret");
    var after = mock.getDeployment(name);
    assertEquals(Optional.of(secret), secretRef(after, "STREAMS_JOB_API_TOKEN"));
    assertEquals(Optional.of(MockEnvironment.API_SECRET), secretRef(after, "STREAMS_API_TOKEN"));
    /* A controller with the same settings keeps it. */
    var version = after.getMetadata().getResourceVersion();
    mock.restartController();
    try {
      java.util.concurrent.TimeUnit.SECONDS.sleep(5);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    assertEquals(version, mock.getDeployment(name).getMetadata().getResourceVersion());
    mock.setJobApiTokens(false);
    try {
      mock.restartController();
      Probe.watchUntil(
          "Replaced again",
          60,
          () -> "instance".equals(apiTokenStamp(mock.getDeployment(name))),
          true);
      assertTrue(secretRef(mock.getDeployment(name), "STREAMS_JOB_API_TOKEN").isEmpty());
    } finally {
      mock.setJobApiTokens(true);
    }
  }

  /*
   * A job whose token is issued late (the API server refused its secret after an upgrade to job
   * tokens), when its operator's deployment cannot be replaced at once (refused once here): the PE
   * that waited for its pod meanwhile gets it all the same, with the job's token, and the operator
   * is replaced when JobTokens calls the listener again.
   */
  @Test
  public void waitingPesGetPodsWhenTheOperatorCannotBeReplaced() {
    var jobName = "crwait";
    var name = jobName + "-consistent-region-operator";
    mock.setJobApiTokens(false);
    try {
      mock.getJobClient().resource(consistentJob(jobName)).createOr(NonDeletingOperation::update);
      mock.assertJobSubmitted(jobName, 600);
      assertEquals("instance", apiTokenStamp(mock.getDeployment(name)));
    } finally {
      mock.setJobApiTokens(true);
    }
    var secretsRefused = new java.util.concurrent.atomic.AtomicBoolean(true);
    var deploymentWrites = new java.util.concurrent.atomic.AtomicInteger();
    mock.setApiRefusal(
        (method, path) -> {
          if (secretsRefused.get() && "POST".equals(method) && path.contains("/secrets")) {
            return 400;
          }
          if (!secretsRefused.get()
              && !"GET".equals(method)
              && path.contains("/deployments/" + name)
              && deploymentWrites.getAndIncrement() == 0) {
            return 403;
          }
          return null;
        });
    try {
      mock.restartController();
      /* The listener is called again after 1 s. */
      mock.getInstance().getJobTokens().setRetryDelay(java.time.Duration.ofSeconds(1));
      Probe.watchUntil(
          "ApiTokenFailed",
          60,
          () ->
              mock.getEventClient().list().getItems().stream()
                  .anyMatch(
                      e ->
                          jobName.equals(e.getInvolvedObject().getName())
                              && "ApiTokenFailed".equals(e.getReason())),
          true);
      /* A PE fails: it is launched again, and its pod waits for the job's token. */
      var pod = pods(jobName).get(0);
      var peName = jobName + "-" + pod.getMetadata().getLabels().get(STREAMS_PE_LABEL_KEY);
      var launch = mock.getPeClient().withName(peName).get().getSpec().getLaunchCount() + 1;
      pod.getStatus().setPhase("Failed");
      mock.getPodClient().resource(pod).updateStatus();
      mock.assertPeLaunchCount(peName, launch, 60);
      try {
        java.util.concurrent.TimeUnit.SECONDS.sleep(5);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      assertTrue(launchPod(jobName, peName, launch).isEmpty());
      assertEquals("instance", apiTokenStamp(mock.getDeployment(name)));
      /* The secret can be created: the token is issued, the operator refused once. */
      secretsRefused.set(false);
      Probe.watchUntil(
          "The pod that waited", 60, () -> launchPod(jobName, peName, launch).isPresent(), true);
      var secret =
          mock.getJobClient()
              .withName(jobName)
              .get()
              .getMetadata()
              .getAnnotations()
              .get("streams.ibm.com/api-token-secret");
      assertEquals(
          Optional.of(secret),
          launchPod(jobName, peName, launch).get().getSpec().getContainers().get(0).getEnv()
              .stream()
              .filter(e -> e.getName().equals("STREAMS_API_TOKEN"))
              .map(e -> e.getValueFrom().getSecretKeyRef().getName())
              .findFirst());
      Probe.watchUntil(
          "The operator replaced on the next attempt",
          60,
          () -> apiTokenStamp(mock.getDeployment(name)).startsWith("job:"),
          true);
      assertTrue(deploymentWrites.get() >= 2);
      assertEquals(
          Optional.of(secret), secretRef(mock.getDeployment(name), "STREAMS_JOB_API_TOKEN"));
    } finally {
      mock.setApiRefusal(null);
    }
  }

  /* The pod of that launch of the PE. */
  private Optional<Pod> launchPod(String jobName, String peName, int launch) {
    return pods(jobName).stream()
        .filter(
            p ->
                peName.equals(
                    jobName + "-" + p.getMetadata().getLabels().get(STREAMS_PE_LABEL_KEY)))
        .filter(
            p ->
                Integer.toString(launch)
                    .equals(p.getMetadata().getLabels().get("streams.ibm.com/launch-count")))
        .findFirst();
  }
}
