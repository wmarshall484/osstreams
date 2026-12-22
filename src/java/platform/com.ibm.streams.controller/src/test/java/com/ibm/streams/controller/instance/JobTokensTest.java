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

  /* The secret of the job's token, as its annotation names it. */
  private static String secretNameOf(Job job) {
    var annotations = job.getMetadata().getAnnotations();
    return annotations == null ? null : annotations.get(JobTokens.TOKEN_SECRET_ANNOTATION);
  }

  private Secret secret(String name) {
    if (name == null) {
      return null;
    }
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
    var name = secretNameOf(job);
    assertTrue(name, name.matches("tokens-api-token-[a-z0-9]{10}"));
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
    var stamp = JobTokens.stampFor(secret.getMetadata().getUid(), token(secret));
    assertTrue(stamp, stamp.matches("job:[0-9a-f-]+/[0-9a-f]{16}"));
    assertFalse(stamp.contains(token(secret)));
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
    var a = token(secret(secretNameOf(job("first"))));
    var b = token(secret(secretNameOf(job("second"))));
    assertNotEquals(a, b);
    var registry = mock.getInstance().getJobTokenRegistry();
    assertEquals(Optional.of("first"), registry.authenticate(a).flatMap(ApiPrincipal::getJobName));
    assertEquals(Optional.of("second"), registry.authenticate(b).flatMap(ApiPrincipal::getJobName));
    assertEquals(Optional.of(secretNameOf(job("first"))), tokenRef(pods("first").get(0)));
    assertEquals(Optional.of(secretNameOf(job("second"))), tokenRef(pods("second").get(0)));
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
    var name = secretNameOf(job("gone"));
    var token = token(secret(name));
    var registry = mock.getInstance().getJobTokenRegistry();
    assertTrue(registry.authenticate(token).isPresent());
    mock.getJobClient().withName("gone").delete();
    mock.assertJobSize(0);
    Probe.watchUntil("Secret deleted", TIMEOUT, () -> secret(name) == null, true);
    Probe.watchUntil(
        "Token forgotten", TIMEOUT, () -> registry.authenticate(token).isEmpty(), true);
    submit("gone", 1);
    var again = secretNameOf(job("gone"));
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
      assertNull(secret(secretNameOf(job("off"))));
      assertEquals(0, mock.getInstance().getJobTokenRegistry().size());
    } finally {
      mock.setJobApiTokens(true);
    }
  }

  private JobTokens jobTokens() {
    return mock.getInstance().getJobTokens();
  }

  private void createJob(String name, java.util.Map<String, String> annotations) {
    Job job = JobUtils.makeJob(name, JobUtils.parallelSab, 1);
    if (annotations != null) {
      var all = new java.util.HashMap<String, String>();
      if (job.getMetadata().getAnnotations() != null) {
        all.putAll(job.getMetadata().getAnnotations());
      }
      all.putAll(annotations);
      job.getMetadata().setAnnotations(all);
    }
    mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
    mock.assertJobSubmitted(name, TIMEOUT);
    Probe.watchUntil("Pods", TIMEOUT, () -> pods(name).size(), 1);
  }

  /*
   * The annotation that names the secret of a job's token is a pointer, not a proof: a job whose
   * annotation names another job's token secret (its owner is that job), or the instance's secret
   * (not a token secret), gets nothing from it but a token of its own, and the annotation is
   * replaced. Also at a restart, with the annotation changed while no controller ran.
   */
  @Test
  public void annotationNamingAnotherSecret() {
    submit("victim", 1);
    var victimSecret = secretNameOf(job("victim"));
    var victimToken = token(secret(victimSecret));
    var registry = mock.getInstance().getJobTokenRegistry();
    createJob("thief", java.util.Map.of(JobTokens.TOKEN_SECRET_ANNOTATION, victimSecret));
    createJob(
        "thief2", java.util.Map.of(JobTokens.TOKEN_SECRET_ANNOTATION, MockEnvironment.API_SECRET));
    for (var name : List.of("thief", "thief2")) {
      var own = secretNameOf(job(name));
      assertNotEquals(victimSecret, own);
      assertTrue(own, own.matches(name + "-api-token-[a-z0-9]{10}"));
      assertEquals(Optional.of(own), tokenRef(pods(name).get(0)));
      assertNotEquals(victimToken, token(secret(own)));
      assertEquals(
          Optional.of(name),
          registry.authenticate(token(secret(own))).flatMap(ApiPrincipal::getJobName));
    }
    assertEquals(
        Optional.of("victim"),
        registry.authenticate(victimToken).flatMap(ApiPrincipal::getJobName));
    /* While no controller runs, the thief's annotation is pointed at the victim's secret. */
    var thiefSecret = secretNameOf(job("thief"));
    mock.stopController();
    mock.getJobClient()
        .withName("thief")
        .edit(
            j -> {
              j.getMetadata().getAnnotations().put(JobTokens.TOKEN_SECRET_ANNOTATION, victimSecret);
              return j;
            });
    mock.startController(new com.ibm.streams.controller.executor.DefaultExecutor());
    var registry2 = mock.getInstance().getJobTokenRegistry();
    Probe.watchUntil(
        "A token of its own",
        TIMEOUT,
        () -> {
          var name = secretNameOf(job("thief"));
          return name != null && !name.equals(victimSecret) && !name.equals(thiefSecret);
        },
        true);
    var own = secretNameOf(job("thief"));
    Probe.watchUntil(
        "The thief's PE with its own token",
        TIMEOUT,
        () -> pods("thief").size() == 1 && Optional.of(own).equals(tokenRef(pods("thief").get(0))),
        true);
    assertEquals(
        Optional.of("victim"),
        registry2.authenticate(victimToken).flatMap(ApiPrincipal::getJobName));
    assertEquals(
        Optional.of("thief"),
        registry2.authenticate(token(secret(own))).flatMap(ApiPrincipal::getJobName));
  }

  /*
   * The names of the token secrets cannot be guessed, and one that is taken (created first by
   * someone else) only makes the controller take another.
   */
  @Test
  public void secretNameTaken() {
    var refused = new java.util.concurrent.atomic.AtomicInteger();
    mock.setApiRefusal(
        (method, path) ->
            "POST".equals(method) && path.contains("/secrets") && refused.getAndIncrement() == 0
                ? 409
                : null);
    try {
      submit("taken", 1);
    } finally {
      mock.setApiRefusal(null);
    }
    assertEquals(2, refused.get());
    var name = secretNameOf(job("taken"));
    assertNotNull(secret(name));
    assertEquals(Optional.of(name), tokenRef(pods("taken").get(0)));
    submit("other", 1);
    var a = secretNameOf(job("taken")).substring("taken".length());
    var b = secretNameOf(job("other")).substring("other".length());
    assertNotEquals(a, b);
  }

  /*
   * A late attempt for a job that was deleted and submitted again (another UID) never touches the
   * token of the later job: the registry keeps both apart, and ensure refuses another UID.
   */
  @Test
  public void lateAttemptForAnEarlierJob() {
    jobTokens().setForgetDelay(java.time.Duration.ofMillis(100));
    submit("again", 1);
    var uid1 = job("again").getMetadata().getUid();
    mock.getJobClient().withName("again").delete();
    mock.assertJobSize(0);
    Probe.watchUntil(
        "Forgotten",
        TIMEOUT,
        () -> mock.getInstance().getJobTokenRegistry().get("again", uid1).isEmpty(),
        true);
    submit("again", 1);
    var uid2 = job("again").getMetadata().getUid();
    assertNotEquals(uid1, uid2);
    var token2 = token(secret(secretNameOf(job("again"))));
    var registry = mock.getInstance().getJobTokenRegistry();
    org.junit.Assert.assertThrows(
        IllegalStateException.class, () -> jobTokens().ensure("again", uid1));
    registry.register("again", uid1, "a-late-token-for-the-earlier-job", "job:late");
    assertEquals(Optional.of(ApiPrincipal.job("again", uid2)), registry.authenticate(token2));
    assertTrue(registry.get("again", uid2).isPresent());
  }

  /*
   * Every failure leaves the job to be tried again, the read of the job included: once the API
   * server answers, the job gets its token without a restart of the controller.
   */
  @Test
  public void triedAgainWhenTheJobCannotBeRead() {
    mock.setJobApiTokens(false);
    submit("unread", 1);
    var uid = job("unread").getMetadata().getUid();
    var registry = mock.getInstance().getJobTokenRegistry();
    assertTrue(registry.get("unread", uid).isEmpty());
    jobTokens().setRetryDelay(java.time.Duration.ofMillis(500));
    mock.setJobApiTokens(true);
    mock.setApiRefusal(
        (method, path) ->
            "GET".equals(method) && path.contains("/streamsjobs/unread") ? 503 : null);
    try {
      assertTrue(jobTokens().current("unread", uid).isEmpty());
      assertTrue(jobTokens().isPending("unread", uid));
    } finally {
      mock.setApiRefusal(null);
    }
    Probe.watchUntil("Token", TIMEOUT, () -> registry.get("unread", uid).isPresent(), true);
    assertFalse(jobTokens().isPending("unread", uid));
    assertNotNull(secret(secretNameOf(job("unread"))));
  }
}
