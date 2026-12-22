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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.ibm.streams.controller.crds.jobs.Job;
import com.ibm.streams.controller.instance.utils.JobUtils;
import com.ibm.streams.mock.MockEnvironment;
import com.ibm.streams.mock.instance.MockResource;
import com.ibm.streams.utils.Probe;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.ResourceRequirements;
import io.fabric8.kubernetes.client.dsl.NonDeletingOperation;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ForkJoinPool;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.Rule;
import org.junit.Test;

public class JobControllerTest {

  private static final int DELAY_IN_SEC = 60;

  @Rule public MockResource mock = new MockResource();

  private void invokeBasicParallel(String name, int timeout) {
    Job job = JobUtils.makeJob("basicParallel_" + name, JobUtils.parallelSab, 1);
    mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
    mock.assertJobSubmitted("basicParallel_" + name, timeout);
  }

  @Test
  public void basicParallel() {
    invokeBasicParallel("plain", DELAY_IN_SEC);
    mock.assertPeSize(1);
    mock.assertPodSize(1);
  }

  @Test
  public void simultaneousBasicParallel() throws ExecutionException, InterruptedException {
    final int tests = 16;
    ForkJoinPool pool = new ForkJoinPool(2);
    pool.submit(
            () -> {
              IntStream.range(0, tests)
                  .parallel()
                  .forEach(i -> invokeBasicParallel(String.valueOf(i), DELAY_IN_SEC));
            })
        .get();
  }

  @Test
  public void severalPEParallel() {
    Job job = JobUtils.makeJob("severalPEParallel", JobUtils.parallelSab, 3);
    mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
    mock.assertJobSubmitted("severalPEParallel", DELAY_IN_SEC);
    mock.assertPeSize(3);
    mock.assertPodSize(3);
  }

  @Test
  public void manyPEParallel() {
    final Properties props =
        new Properties() {
          {
            put("width1", "5");
            put("width2", "6");
            put("width3", "7");
          }
        };
    Job job = JobUtils.makeJob("manyPEParallel", JobUtils.parallelSab, 20, props);
    mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
    mock.assertJobSubmitted("manyPEParallel", DELAY_IN_SEC);
    mock.assertPeSize(20);
    mock.assertPodSize(20);
  }

  @Test
  public void hostPlacementNodeName() {
    // Note that we are requesting 1 PE, but we expect more based on the host constraints
    // as represented in the sab.
    Job job = JobUtils.makeJob("hostPlacement", JobUtils.hostPlacementNodeSab, 1);
    mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
    mock.assertJobSubmitted("hostPlacement", DELAY_IN_SEC);
    mock.assertPeSize(2);
    mock.assertPodSize(2);
  }

  /*
   * FIXME: would like to be able to unit test IP address based host placement. We currently can't
   * because the mocked node list is empty. Yes, we could make that part of our Environment object,
   * but that avoids the client calls which is what we want to test.
   */

  @Test
  public void resourceConstraints() {
    String jobName = "resources";
    Job job = JobUtils.makeJob(jobName, JobUtils.parallelSab, 4);
    final Map<String, Quantity> limits =
        new HashMap<String, Quantity>() {
          {
            put("cpu", new Quantity("16.0"));
            put("memory", new Quantity("64Gi"));
          }
        };
    final Map<String, Quantity> requests =
        new HashMap<String, Quantity>() {
          {
            put("cpu", new Quantity("0.1"));
            put("memory", new Quantity("100Mi"));
          }
        };
    var resources = new ResourceRequirements(new ArrayList<>(), limits, requests);
    job.getSpec().setResources(resources);
    mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
    mock.assertJobSubmitted(jobName, DELAY_IN_SEC);
    mock.assertPeSize(4);
    mock.assertPodSize(4);
    job = mock.getJobStore().getJobWithName(jobName).get();
    var pes = mock.getProcessingElementStore().getPesWithJob(job);
    /*
     * We have 5 PEs, so we divide the originals by 4. We don't need a new map
     * for requests since they should remain the same.
     */
    final Map<String, Quantity> perPeLimits =
        new HashMap<String, Quantity>() {
          {
            put("cpu", new Quantity("4"));
            put("memory", new Quantity("16Gi"));
          }
        };
    /*
     * Assert that the PEs have the correct resources. Pods should inherit the
     * same requests as their PE.
     */
    pes.values().stream()
        .forEach(
            pe -> {
              var peResources = pe.getSpec().getResources();
              assertEquals(perPeLimits, peResources.getLimits());
              assertEquals(requests, peResources.getRequests());

              var podResources =
                  mock.getPodStore()
                      .getPodForProcessingElement(pe)
                      .get()
                      .getSpec()
                      .getContainers()
                      .get(0)
                      .getResources();
              assertEquals(perPeLimits, podResources.getLimits());
              assertEquals(requests, podResources.getRequests());
            });
  }

  private Collection<Container> submitAndGetPeContainers(Job job, int pes) {
    var name = job.getMetadata().getName();
    mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
    mock.assertJobSubmitted(name, DELAY_IN_SEC);
    mock.assertPodSize(pes);
    var submitted = mock.getJobStore().getJobWithName(name).get();
    return mock.getProcessingElementStore().getPesWithJob(submitted).values().stream()
        .map(pe -> mock.getPodStore().getPodForProcessingElement(pe).get())
        .peek(pod -> assertFalse(pod.getSpec().getAutomountServiceAccountToken()))
        .peek(pod -> assertTrue(pod.getSpec().getSecurityContext().getRunAsNonRoot()))
        .map(pod -> pod.getSpec().getContainers().get(0))
        .collect(Collectors.toList());
  }

  /*
   * PE pods run the instance's runtime image with its pull policy unless the job names its own.
   * They do not mount a service account token, run as non-root without privilege escalation or
   * capabilities, and use the runtime's default seccomp profile.
   */
  @Test
  public void peImageDefaults() {
    var env = new MockEnvironment("");
    var job = JobUtils.makeJob("peImage", JobUtils.parallelSab, 2);
    var containers = submitAndGetPeContainers(job, 2);
    containers.forEach(
        c -> {
          assertEquals(env.getRuntimeImage(env.getBuildType()), c.getImage());
          assertEquals(env.getImagePullPolicy(), c.getImagePullPolicy());
          assertFalse(c.getSecurityContext().getAllowPrivilegeEscalation());
          assertEquals(List.of("ALL"), c.getSecurityContext().getCapabilities().getDrop());
        });
    var submitted = mock.getJobStore().getJobWithName("peImage").get();
    mock.getProcessingElementStore().getPesWithJob(submitted).values().stream()
        .map(pe -> mock.getPodStore().getPodForProcessingElement(pe).get().getSpec())
        .forEach(
            spec ->
                assertEquals(
                    "RuntimeDefault", spec.getSecurityContext().getSeccompProfile().getType()));
  }

  /*
   * PE pods get the password of the bundle repository, for the redis-cli of their bootstrap
   * (REDISCLI_AUTH), from the repository's secret: a reference to the secret, never the value.
   */
  @Test
  public void peRepositoryPassword() {
    var job = JobUtils.makeJob("peRepositoryPassword", JobUtils.parallelSab, 2);
    var containers = submitAndGetPeContainers(job, 2);
    containers.forEach(
        c -> {
          var auth =
              c.getEnv().stream()
                  .filter(e -> e.getName().equals("REDISCLI_AUTH"))
                  .collect(Collectors.toList());
          assertEquals(1, auth.size());
          assertNull(auth.get(0).getValue());
          var ref = auth.get(0).getValueFrom().getSecretKeyRef();
          assertEquals(MockEnvironment.REPOSITORY_SECRET, ref.getName());
          assertEquals("password", ref.getKey());
        });
  }

  /*
   * PE pods get the token of the REST API (STREAMS_API_TOKEN), which they send with every request
   * to the controller and the consistent region operator, from their job's token secret: a
   * reference to the secret, never the value. Not the instance's.
   */
  @Test
  public void peApiToken() {
    var job = JobUtils.makeJob("peApiToken", JobUtils.parallelSab, 2);
    var containers = submitAndGetPeContainers(job, 2);
    var secretName =
        mock.getJobClient()
            .withName("peApiToken")
            .get()
            .getMetadata()
            .getAnnotations()
            .get("streams.ibm.com/api-token-secret");
    assertTrue(secretName, secretName.matches("peapitoken-api-token-[a-z0-9]{10}"));
    containers.forEach(
        c -> {
          var token =
              c.getEnv().stream()
                  .filter(e -> e.getName().equals("STREAMS_API_TOKEN"))
                  .collect(Collectors.toList());
          assertEquals(1, token.size());
          assertNull(token.get(0).getValue());
          var ref = token.get(0).getValueFrom().getSecretKeyRef();
          assertEquals(secretName, ref.getName());
          assertFalse(MockEnvironment.API_SECRET.equals(ref.getName()));
          assertEquals("token", ref.getKey());
        });
  }

  @Test
  public void peImageFromJob() {
    var job = JobUtils.makeJob("peImageJob", JobUtils.parallelSab, 1);
    job.getSpec().setImagePullPolicy("Never");
    job.getSpec().getProcessingElement().setImage("registry.example/streams-runtime:test");
    var containers = submitAndGetPeContainers(job, 1);
    containers.forEach(
        c -> {
          assertEquals("registry.example/streams-runtime:test", c.getImage());
          assertEquals("Never", c.getImagePullPolicy());
        });
  }

  @Test
  public void pePullPolicyFromProcessingElementSpec() {
    var job = JobUtils.makeJob("pePullPolicy", JobUtils.parallelSab, 1);
    job.getSpec().setImagePullPolicy("Never");
    job.getSpec().getProcessingElement().setImagePullPolicy("Always");
    var containers = submitAndGetPeContainers(job, 1);
    containers.forEach(c -> assertEquals("Always", c.getImagePullPolicy()));
  }

  private boolean refused(String job, String text) {
    return mock.getEventClient().list().getItems().stream()
        .anyMatch(
            e ->
                job.equals(e.getInvolvedObject().getName())
                    && "SubmissionFailed".equals(e.getReason())
                    && e.getMessage().contains(text));
  }

  /*
   * A job may not name a secret of the installation: its PEs would mount it, or its bundle's
   * download would send it to the job's URL. The submission fails, says why, and creates nothing.
   */
  @Test
  public void jobNamingASecretOfTheInstallationIsRefused() {
    var cases =
        Map.<String, java.util.function.Consumer<Job>>of(
            "secret-app",
            j ->
                j.getSpec()
                    .getProcessingElement()
                    .setAppPropertiesSecret(MockEnvironment.API_SECRET),
            "secret-restricted",
            j ->
                j.getSpec()
                    .getProcessingElement()
                    .setRestrictedPropertiesSecret(MockEnvironment.REPOSITORY_SECRET),
            "secret-bundle",
            j -> j.getSpec().getBundle().setSecret(MockEnvironment.API_SECRET));
    cases.forEach(
        (name, edit) -> {
          var job = JobUtils.makeJob(name, JobUtils.parallelSab, 1);
          edit.accept(job);
          mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
        });
    for (var name : cases.keySet()) {
      Probe.watchUntil(
          "SubmissionFailed of " + name,
          DELAY_IN_SEC,
          () -> refused(name, "which a job may not use: it is a secret of the installation"),
          true);
      assertNull(mock.getJobClient().withName(name).get().getSpec().getId());
    }
    mock.assertPodSize(0);
  }

  /*
   * A job may not name a secret of the form of the jobs' tokens (<name>-api-token-<10 letters and
   * digits>), whether it exists or not: a PE waiting for a missing secret would mount a job's token
   * if the controller ever gave it that name. The submission fails, says why, and creates nothing.
   * Other names with "-api-token-" in them are the users' own: a job may name them.
   */
  @Test
  public void jobNamingATokenSecretIsRefused() {
    var victim = JobUtils.makeJob("victim", JobUtils.parallelSab, 1);
    mock.getJobClient().resource(victim).createOr(NonDeletingOperation::update);
    mock.assertJobSubmitted("victim", DELAY_IN_SEC);
    var existing =
        mock.getJobClient()
            .withName("victim")
            .get()
            .getMetadata()
            .getAnnotations()
            .get("streams.ibm.com/api-token-secret");
    var missing = "gone-api-token-0123456789";
    var cases =
        Map.<String, java.util.function.Consumer<Job>>of(
            "token-app",
            j -> j.getSpec().getProcessingElement().setAppPropertiesSecret(existing),
            "token-restricted",
            j -> j.getSpec().getProcessingElement().setRestrictedPropertiesSecret(missing),
            "token-bundle",
            j -> j.getSpec().getBundle().setSecret(missing));
    cases.forEach(
        (name, edit) -> {
          var job = JobUtils.makeJob(name, JobUtils.parallelSab, 1);
          edit.accept(job);
          mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
        });
    for (var name : cases.keySet()) {
      Probe.watchUntil(
          "SubmissionFailed of " + name,
          DELAY_IN_SEC,
          () -> refused(name, "which a job may not use: it is named as the token of a job"),
          true);
      assertNull(mock.getJobClient().withName(name).get().getSpec().getId());
    }
    mock.assertPodSize(1);
    /* A user's secret whose name has "-api-token-" in it, not of that form. */
    var own = JobUtils.makeJob("own-token", JobUtils.parallelSab, 1);
    own.getSpec().getProcessingElement().setAppPropertiesSecret("github-api-token-ro");
    mock.getJobClient().resource(own).createOr(NonDeletingOperation::update);
    mock.assertJobSubmitted("own-token", DELAY_IN_SEC);
    Probe.watchUntil(
        "The pod of own-token mounts github-api-token-ro",
        DELAY_IN_SEC,
        () ->
            mock.getPodClient().list().getItems().stream()
                .filter(
                    p -> "own-token".equals(p.getMetadata().getLabels().get("streams.ibm.com/job")))
                .anyMatch(
                    p ->
                        p.getSpec().getVolumes().stream()
                            .anyMatch(
                                v ->
                                    v.getSecret() != null
                                        && "github-api-token-ro"
                                            .equals(v.getSecret().getSecretName()))),
        true);
  }

  /*
   * A job accepted earlier whose secret has become one that a job may not use (here: named by the
   * controller's settings since): the pod of its PE launched next is not created rather than run
   * without the secret, and a Warning event on the job says why (SecretRefused).
   */
  @Test
  public void peOfAJobNamingAProtectedSecretWaits() {
    var job = JobUtils.makeJob("late", JobUtils.parallelSab, 1);
    job.getSpec().getProcessingElement().setAppPropertiesSecret("late-props");
    mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
    mock.assertJobSubmitted("late", DELAY_IN_SEC);
    mock.setProtectedSecrets(java.util.Set.of("late-props"));
    var pe = mock.getPeClient().withName("late-0").get();
    var pod =
        mock.getPodClient().list().getItems().stream()
            .filter(p -> "late".equals(p.getMetadata().getLabels().get("streams.ibm.com/job")))
            .filter(p -> "0".equals(p.getMetadata().getLabels().get("streams.ibm.com/pe")))
            .findFirst()
            .orElseThrow();
    pod.getStatus().setPhase("Failed");
    mock.getPodClient().resource(pod).updateStatus();
    mock.assertPeLaunchCount("late-0", pe.getSpec().getLaunchCount() + 1, DELAY_IN_SEC);
    Probe.watchUntil(
        "SecretRefused",
        DELAY_IN_SEC,
        () ->
            mock.getEventClient().list().getItems().stream()
                .anyMatch(
                    e ->
                        "late".equals(e.getInvolvedObject().getName())
                            && "SecretRefused".equals(e.getReason())
                            && e.getMessage()
                                .contains(
                                    "names the secret late-props, which a job may not use: it is"
                                        + " a secret of the installation")),
        true);
    var launch = Integer.toString(pe.getSpec().getLaunchCount() + 1);
    assertTrue(
        mock.getPodClient().list().getItems().stream()
            .filter(p -> "late".equals(p.getMetadata().getLabels().get("streams.ibm.com/job")))
            .noneMatch(
                p ->
                    launch.equals(
                        p.getMetadata().getLabels().get("streams.ibm.com/launch-count"))));
  }

  /* A secret with the chart's label is one of the installation (cert-manager's, the CA's). */
  @Test
  public void secretsWithTheChartsLabelAreProtected() {
    var client = mock.getClient();
    client
        .secrets()
        .resource(
            new io.fabric8.kubernetes.api.model.SecretBuilder()
                .withNewMetadata()
                .withName("osstreams-tls-ca")
                .withNamespace(client.getNamespace())
                .withLabels(Map.of("app.kubernetes.io/part-of", "osstreams"))
                .endMetadata()
                .build())
        .create();
    client
        .secrets()
        .resource(
            new io.fabric8.kubernetes.api.model.SecretBuilder()
                .withNewMetadata()
                .withName("app-properties")
                .withNamespace(client.getNamespace())
                .endMetadata()
                .build())
        .create();
    var ns = client.getNamespace();
    assertTrue(
        com.ibm.streams.controller.k8s.utils.ProtectedSecrets.refusal(
                client, ns, java.util.Set.of(), "osstreams-tls-ca")
            .isPresent());
    assertTrue(
        com.ibm.streams.controller.k8s.utils.ProtectedSecrets.refusal(
                client, ns, java.util.Set.of(), "app-properties")
            .isEmpty());
    assertTrue(
        com.ibm.streams.controller.k8s.utils.ProtectedSecrets.refusal(
                client, ns, java.util.Set.of("app-properties"), "app-properties")
            .isPresent());
  }

  @Test
  public void helmReleasesAndServiceAccountTokensAreProtected() {
    var client = mock.getClient();
    var ns = client.getNamespace();
    for (var type :
        List.of("helm.sh/release.v1", "kubernetes.io/service-account-token", "Opaque")) {
      client
          .secrets()
          .resource(
              new io.fabric8.kubernetes.api.model.SecretBuilder()
                  .withNewMetadata()
                  .withName("secret-" + type.toLowerCase().replaceAll("[^a-z0-9]", "-"))
                  .withNamespace(ns)
                  .endMetadata()
                  .withType(type)
                  .build())
          .create();
    }
    assertTrue(
        com.ibm.streams.controller.k8s.utils.ProtectedSecrets.refusal(
                client, ns, java.util.Set.of(), "secret-helm-sh-release-v1")
            .isPresent());
    assertTrue(
        com.ibm.streams.controller.k8s.utils.ProtectedSecrets.refusal(
                client, ns, java.util.Set.of(), "secret-kubernetes-io-service-account-token")
            .isPresent());
    assertTrue(
        com.ibm.streams.controller.k8s.utils.ProtectedSecrets.refusal(
                client, ns, java.util.Set.of(), "secret-opaque")
            .isEmpty());
  }
}
