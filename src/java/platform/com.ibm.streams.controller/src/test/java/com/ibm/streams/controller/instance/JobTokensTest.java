/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.instance;

import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_JOB_LABEL_KEY;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ibm.streams.controller.crds.jobs.Job;
import com.ibm.streams.controller.instance.jobs.JobTokens;
import com.ibm.streams.controller.instance.rest.ApiPrincipal;
import com.ibm.streams.controller.instance.utils.JobUtils;
import com.ibm.streams.controller.k8s.utils.ProtectedSecrets;
import com.ibm.streams.mock.MockEnvironment;
import com.ibm.streams.mock.MockResourceBase;
import com.ibm.streams.mock.instance.MockResource;
import com.ibm.streams.utils.LogCapture;
import com.ibm.streams.utils.Probe;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.client.dsl.NonDeletingOperation;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.RuleChain;
import org.junit.rules.TestRule;

/*
 * The tokens of the jobs (JobTokens): issued when a job is submitted, in a secret the job owns, and
 * given to its PE pods by reference; accepted by the REST API for that job only; gone with the job.
 * Controller restarts, the upgrade to job tokens and lost secrets: ControllerRestartTest.
 */
public class JobTokensTest {

  private static final int TIMEOUT = 120;
  private static final ObjectMapper MAPPER = new ObjectMapper();

  private final MockResource mock = new MockResource();
  private final LogCapture logs = new LogCapture();

  @Rule public TestRule rules = RuleChain.outerRule(logs).around(mock);

  private void submit(String name, int pes) {
    Job job = JobUtils.makeJob(name, JobUtils.parallelSab, pes);
    mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
    mock.assertJobSubmitted(name, TIMEOUT);
    Probe.watchUntil("Pods", TIMEOUT, () -> pods(name).size(), pes);
  }

  private List<Pod> pods(String name) {
    return mock.getPodClient().list().getItems().stream()
        .filter(p -> name.equals(p.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY)))
        .collect(Collectors.toList());
  }

  private Job job(String name) {
    var job = mock.getJobClient().withName(name).get();
    assertNotNull(name, job);
    return job;
  }

  private Secret secret(String name) {
    return mock.getClient()
        .secrets()
        .inNamespace(MockResourceBase.KUBE_NAMESPACE)
        .withName(name)
        .get();
  }

  private static String token(Secret secret) {
    return new String(
        Base64.getDecoder().decode(secret.getData().get("token")), StandardCharsets.UTF_8);
  }

  private static Optional<String> tokenRef(Pod pod) {
    return pod.getSpec().getContainers().get(0).getEnv().stream()
        .filter(e -> e.getName().equals("STREAMS_API_TOKEN"))
        .map(e -> e.getValueFrom().getSecretKeyRef().getName())
        .findFirst();
  }

  /* Everything of the namespace but the secrets, as JSON. */
  private String resources() throws Exception {
    var client = mock.getClient();
    var ns = MockResourceBase.KUBE_NAMESPACE;
    return MAPPER.writeValueAsString(
        List.of(
            mock.getJobClient().list(),
            mock.getPeClient().list(),
            mock.getPodClient().list(),
            mock.getConfigMapClient().list(),
            mock.getServiceClient().list(),
            mock.getEventClient().list(),
            mock.getParallelRegionClient().list(),
            mock.getHostPoolClient().list(),
            client.apps().deployments().inNamespace(ns).list()));
  }

  /*
   * A job gets its token when it is submitted: 32 random bytes in a secret of its own, which the
   * job owns, which no job may name, and which its PE pods get by reference. The REST API accepts
   * it as the job's. The token is in no other resource and no log.
   */
  @Test
  public void tokenIssuedAtSubmission() throws Exception {
    submit("tokens", 2);
    var job = job("tokens");
    var uid = job.getMetadata().getUid();
    var name = JobTokens.secretName(job);
    assertEquals("tokens-api-token-" + uid.substring(0, 8), name);
    var secret = secret(name);
    assertNotNull(secret);
    assertEquals(JobTokens.SECRET_TYPE, secret.getType());
    var labels = secret.getMetadata().getLabels();
    assertEquals("streams", labels.get("app"));
    assertEquals("api-token", labels.get("svc"));
    assertEquals("tokens", labels.get(STREAMS_JOB_LABEL_KEY));
    assertEquals(uid, labels.get("streams.ibm.com/job-uid"));
    assertEquals("osstreams", labels.get(ProtectedSecrets.PART_OF_LABEL));
    var owner = secret.getMetadata().getOwnerReferences();
    assertEquals(1, owner.size());
    assertEquals("Job", owner.get(0).getKind());
    assertEquals(uid, owner.get(0).getUid());
    assertEquals(Boolean.TRUE, owner.get(0).getController());
    var token = token(secret);
    assertTrue(token, token.matches("[A-Za-z0-9_-]{43}"));
    /* The REST API knows it as the job's. */
    var registry = mock.getInstance().getJobTokenRegistry();
    assertEquals(Optional.of(ApiPrincipal.job("tokens", uid)), registry.authenticate(token));
    /* The PE pods get it by reference, and are stamped with the secret. */
    var stamp =
        "job:" + secret.getMetadata().getUid() + "/" + secret.getMetadata().getResourceVersion();
    for (var pod : pods("tokens")) {
      assertEquals(Optional.of(name), tokenRef(pod));
      assertEquals(stamp, pod.getMetadata().getAnnotations().get(JobTokens.STAMP_ANNOTATION));
    }
    /* Nowhere else: no resource, no log. */
    var encoded = secret.getData().get("token");
    var all = resources();
    assertFalse("a resource has the token", all.contains(token));
    assertFalse("a resource has the token in base64", all.contains(encoded));
    logs.assertNotLogged("the token", token);
    logs.assertNotLogged("the token in base64", encoded);
    /* No job may name it (its PEs would act for this job). */
    var refusal =
        ProtectedSecrets.refusal(mock.getClient(), MockResourceBase.KUBE_NAMESPACE, Set.of(), name);
    assertTrue(refusal.isPresent());
    assertTrue(ProtectedSecrets.PROTECTED_TYPES.contains(JobTokens.SECRET_TYPE));
  }

  /* Two jobs, two tokens: each is its own job's. */
  @Test
  public void eachJobItsToken() {
    submit("first", 1);
    submit("second", 1);
    var a = token(secret(JobTokens.secretName(job("first"))));
    var b = token(secret(JobTokens.secretName(job("second"))));
    assertNotEquals(a, b);
    var registry = mock.getInstance().getJobTokenRegistry();
    assertEquals(Optional.of("first"), registry.authenticate(a).flatMap(ApiPrincipal::getJobName));
    assertEquals(Optional.of("second"), registry.authenticate(b).flatMap(ApiPrincipal::getJobName));
    assertEquals(Optional.of(JobTokens.secretName(job("first"))), tokenRef(pods("first").get(0)));
    assertEquals(Optional.of(JobTokens.secretName(job("second"))), tokenRef(pods("second").get(0)));
  }

  /*
   * The token goes with its job: its secret is garbage-collected (the job owns it), and the REST
   * API refuses it once the job's PEs had the time to stop. A new job of the same name gets another
   * token.
   */
  @Test
  public void tokenGoesWithTheJob() {
    /* Its PEs had the time to stop: here at once. */
    mock.getInstance().getJobTokens().setForgetDelay(java.time.Duration.ofSeconds(1));
    submit("gone", 1);
    var name = JobTokens.secretName(job("gone"));
    var token = token(secret(name));
    var registry = mock.getInstance().getJobTokenRegistry();
    assertTrue(registry.authenticate(token).isPresent());
    mock.getJobClient().withName("gone").delete();
    mock.assertJobSize(0);
    Probe.watchUntil("Secret deleted", TIMEOUT, () -> secret(name) == null, true);
    Probe.watchUntil(
        "Token forgotten", TIMEOUT, () -> registry.authenticate(token).isEmpty(), true);
    submit("gone", 1);
    var again = JobTokens.secretName(job("gone"));
    assertNotEquals(name, again);
    var other = token(secret(again));
    assertNotEquals(token, other);
    assertTrue(registry.authenticate(token).isEmpty());
    assertTrue(registry.authenticate(other).isPresent());
  }

  /*
   * With job tokens off (api.auth.jobTokens: false), the PEs get the instance's token, as before
   * job tokens, and no job gets a secret.
   */
  @Test
  public void jobTokensOff() {
    mock.setJobApiTokens(false);
    try {
      submit("off", 1);
      var pod = pods("off").get(0);
      assertEquals(Optional.of(MockEnvironment.API_SECRET), tokenRef(pod));
      assertEquals(
          JobTokens.INSTANCE_STAMP,
          pod.getMetadata().getAnnotations().get(JobTokens.STAMP_ANNOTATION));
      assertNull(secret(JobTokens.secretName(job("off"))));
      assertEquals(0, mock.getInstance().getJobTokenRegistry().size());
    } finally {
      mock.setJobApiTokens(true);
    }
  }
}
