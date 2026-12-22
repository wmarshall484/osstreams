/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.instance.jobs;

import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_APP_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_APP_LABEL_VALUE;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_CRD_GROUP;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_CRD_VERSION;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_JOB_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_JOB_UID_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_SVC_LABEL_KEY;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ibm.streams.controller.crds.ICustomResourceEvents;
import com.ibm.streams.controller.crds.jobs.Job;
import com.ibm.streams.controller.crds.jobs.JobList;
import com.ibm.streams.controller.instance.rest.ApiToken;
import com.ibm.streams.controller.instance.rest.JobTokenRegistry;
import com.ibm.streams.controller.k8s.utils.EventUtils;
import com.ibm.streams.controller.k8s.utils.ProtectedSecrets;
import com.ibm.streams.controller.k8s.utils.SecretEnvVars;
import com.ibm.streams.controller.utils.CommonEnvironment;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.EnvVar;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.OwnerReferenceBuilder;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.base.PatchContext;
import io.fabric8.kubernetes.client.dsl.base.PatchType;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/*
 * The tokens of the jobs for the REST APIs. Each job gets a token of its own when it is submitted:
 * 32 random bytes (base64url, a bearer token), in a secret that the job owns, so that it goes with
 * the job. The secret's name cannot be guessed (<job>-api-token-<10 random letters and digits>, so
 * that no one can create it first to keep the job from its token), and is recorded in the job's
 * annotation TOKEN_SECRET_ANNOTATION, where a controller that starts finds it again (it may get
 * secrets by name, not list them). The secret has the type SECRET_TYPE, the labels app=streams,
 * svc=api-token, the job's name and UID, and the chart's part-of label; no job may name a secret of
 * that type or with a name of that form, <name>-api-token-<10 letters and digits> (ProtectedSecrets). Its PE pods get the token in STREAMS_API_TOKEN and its consistent
 * region operator in STREAMS_JOB_API_TOKEN, by secretKeyRef: no pod spec, resource, event or log has
 * the token. The controller keeps its SHA-256 digest only (JobTokenRegistry), and accepts it for the
 * job's own resources (JobScope).
 *
 * The annotation is a pointer, not a proof: the controller uses the secret it names only if it is a
 * token secret of this job (its type, its svc label, and a controller owner reference with the
 * job's UID), so a job annotated with the secret of another job (its owner), or the instance's (its
 * type), gets nothing from it: it gets a token of its own instead, and the annotation is replaced.
 *
 * A controller that starts reads the token of every job with an ID before it serves its API (it
 * creates no secret then: a slow API server or admission webhook never keeps it from serving), and
 * once it serves (issueMissing) issues one in the background to each running job that has none
 * (submitted without job tokens, its secret deleted, or an annotation that names no secret of its
 * own); meanwhile the job is as one whose token cannot be had yet (below), without the event. The PE pods and operator deployments are stamped
 * (STAMP_ANNOTATION) with the token they get: "job:<UID of the secret>/<fingerprint of the token>"
 * (a domain-separated SHA-256 of it, cut to 16 hex digits: it changes with the value, not with a
 * write that keeps it), or "instance" for the instance's. At start the controller launches again the
 * PEs, and replaces the operators, whose stamp is not the job's (JobRecovery, DeploymentFactory).
 * Until then the old PEs keep working with the token they have.
 *
 * No job's token keeps the API from serving, and no PE gets the instance's token in place of its
 * job's (fail closed): when a job's token cannot be had (the API server refuses or fails), the job is
 * reported (a Warning event ApiTokenFailed: at once when the API server refuses for good, after a
 * few attempts otherwise) and tried again in the background (after RETRY_FIRST, then twice as late,
 * at least every RETRY_MAX). Meanwhile the PEs it runs keep the token they have, its new PEs wait for
 * their pod (PodStateMachine holds them), and its consistent region operator, platform code, runs
 * with the instance's token only. Once the job has its token, the listener replaces the operator,
 * launches the other PEs again with it, and in any case creates the pods that waited; if a step
 * fails (the API server), the listener is called again in the same way until it succeeds or the job
 * is gone (each step compares stamps: what is done is not done again).
 *
 * Job tokens are on unless STREAMS_API_JOB_TOKENS is "false" (the chart's api.auth.jobTokens): the
 * PEs then get the instance's token, as before, and the controller issues no token. It still reads
 * the existing ones, so that the PEs that have them keep working until they are launched again.
 */
public class JobTokens {

  private static final Logger LOGGER = LoggerFactory.getLogger(JobTokens.class);
  private static final String COMPONENT_NAME = "streams-job-controller";
  private static final ObjectMapper MAPPER = new ObjectMapper();

  /* The svc label of the secrets. */
  public static final String SVC_LABEL_VALUE = "api-token";
  /* The type of the secrets: no job may name a secret of this type (ProtectedSecrets). */
  public static final String SECRET_TYPE = "streams.ibm.com/api-token";
  /* On a job: the name of the secret of its token. */
  public static final String TOKEN_SECRET_ANNOTATION = "streams.ibm.com/api-token-secret";
  /* What token a PE pod or a consistent region operator deployment gets. */
  public static final String STAMP_ANNOTATION = "streams.ibm.com/api-token";
  /* The stamp of the pods that get the instance's token. */
  public static final String INSTANCE_STAMP = "instance";
  private static final String JOB_STAMP_PREFIX = "job:";
  /* The stamp of a pod of an earlier controller that has no token at all. */
  private static final String NO_STAMP = "none";
  /* The stamp of a job whose token cannot be had yet. */
  public static final String UNKNOWN_STAMP = JOB_STAMP_PREFIX + "unknown";

  private static final String NAME_INFIX = "-api-token-";
  private static final int SUFFIX_LENGTH = 10;
  private static final String SUFFIX_ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789";
  private static final int MAX_NAME_LENGTH = 253;
  private static final int TOKEN_BYTES = 32;
  private static final int NAME_ATTEMPTS = 3;
  /*
   * The names no job may give a secret: those of the form of the jobs' tokens, whether they exist
   * or not (<name>-api-token-<10 letters and digits>); not other names with "-api-token-" in them
   * (github-api-token-ro), which the controller never gives.
   */
  private static final java.util.regex.Pattern TOKEN_SECRET_NAME =
      java.util.regex.Pattern.compile(".+" + NAME_INFIX + "[a-z0-9]{" + SUFFIX_LENGTH + "}");
  /* The names the controller gives the secrets of the tokens. */
  private static final java.util.regex.Pattern OWN_SECRET_NAME =
      java.util.regex.Pattern.compile(
          "[a-z0-9][a-z0-9.-]*" + NAME_INFIX + "[a-z0-9]{" + SUFFIX_LENGTH + "}");
  private static final String STAMP_DOMAIN = "streams-api-token-stamp\0";
  /*
   * How long the token of a deleted job stays known: its PEs stop meanwhile (SIGTERM, the pod's
   * grace period) and may still call the API. It reaches no later job of the same name
   * (JobScopeFilter checks the job's UID), and its own job is gone.
   */
  private static final Duration FORGET_DELAY = Duration.ofSeconds(90);
  /* When a job whose token cannot be had is tried again: then twice as late, up to RETRY_MAX. */
  private static final Duration RETRY_FIRST = Duration.ofSeconds(5);
  private static final Duration RETRY_MAX = Duration.ofMinutes(5);
  /* After how many failed attempts a failure that may pass is reported too. */
  private static final int REPORT_AFTER = 3;

  /* A job whose token cannot be had yet. */
  private static final class Pending {
    final String uid;
    Duration delay;
    int attempts;
    String reported;

    Pending(String uid, Duration delay) {
      this.uid = uid;
      this.delay = delay;
    }
  }

  private final KubernetesClient client;
  private final String ns;
  private final CommonEnvironment env;
  private final JobTokenRegistry registry;
  private final SecureRandom random;
  private final ScheduledExecutorService executor;
  /*
   * Guards pending and followUps, never held while waiting for the API server, nor while taking
   * this (the order is this, then pendingLock): whether a job waits for its token is answered at
   * once, even while a slow API server holds an attempt to issue another job's.
   */
  private final Object pendingLock = new Object();
  /* Job name -> a job whose token cannot be had yet. */
  private final Map<String, Pending> pending;
  /* Job name -> a job that has its token, whose listener failed: called again. */
  private final Map<String, Pending> followUps;
  /* Job name -> the UID of a job found without its token at start, issued once the API serves. */
  private final Map<String, String> missing;
  private volatile Duration forgetDelay = FORGET_DELAY;
  private volatile Duration retryFirst = RETRY_FIRST;
  /*
   * What to do when a job that waited gets its token (StreamsInstance: replace its operator, launch
   * its PEs again, create the pods that waited). It throws if a step failed: it is called again.
   */
  private volatile BiConsumer<String, String> onToken = (name, uid) -> {};
  private boolean loaded;

  public JobTokens(
      KubernetesClient client, String ns, CommonEnvironment env, JobTokenRegistry registry) {
    this.client = client;
    this.ns = ns;
    this.env = env;
    this.registry = registry;
    this.random = new SecureRandom();
    this.pending = new HashMap<>();
    this.followUps = new HashMap<>();
    this.missing = new HashMap<>();
    this.executor =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              var t = new Thread(r, "job-tokens");
              t.setDaemon(true);
              return t;
            });
  }

  /* Tests: how long the token of a deleted job stays known, when a failed job is tried again. */
  public void setForgetDelay(Duration delay) {
    this.forgetDelay = delay;
  }

  public void setRetryDelay(Duration delay) {
    this.retryFirst = delay;
  }

  /*
   * Called with the name and UID of a job that waited, once it has its token, and again later if it
   * throws (a step failed), until it returns or the job is gone.
   */
  public void setOnToken(BiConsumer<String, String> onToken) {
    this.onToken = onToken;
  }

  public void close() {
    executor.shutdownNow();
  }

  public JobTokenRegistry getRegistry() {
    return registry;
  }

  /* Whether jobs get tokens of their own (STREAMS_API_JOB_TOKENS). */
  public boolean enabled() {
    return env.jobApiTokens();
  }

  /*
   * A new name for the secret of the job's token: <job>-api-token-<10 random letters and digits>,
   * a valid secret name (a DNS subdomain) that no one can guess.
   */
  String newSecretName(String jobName) {
    var suffix = new StringBuilder(NAME_INFIX);
    for (int i = 0; i < SUFFIX_LENGTH; i++) {
      suffix.append(SUFFIX_ALPHABET.charAt(random.nextInt(SUFFIX_ALPHABET.length())));
    }
    var prefix = jobName.toLowerCase().replaceAll("[^a-z0-9.-]", "-");
    if (prefix.length() > MAX_NAME_LENGTH - suffix.length()) {
      prefix = prefix.substring(0, MAX_NAME_LENGTH - suffix.length());
    }
    prefix = prefix.replaceAll("^[.-]+|[.-]+$", "");
    if (prefix.isEmpty()) {
      prefix = "job";
    }
    return prefix + suffix;
  }

  /*
   * Whether a secret's name has the form of those of the jobs' tokens (ProtectedSecrets): no job
   * may name such a secret, whether it exists or not.
   */
  public static boolean isTokenSecretName(String name) {
    return name != null && TOKEN_SECRET_NAME.matcher(name.trim()).matches();
  }

  /*
   * The stamp of the pods that get the token of a secret: the secret's UID and a fingerprint of the
   * token, a SHA-256 of it in a domain of its own, cut to 16 hex digits: no token, and none can be
   * made from it.
   */
  public static String stampFor(String secretUid, String token) {
    try {
      var digest =
          MessageDigest.getInstance("SHA-256")
              .digest((STAMP_DOMAIN + token).getBytes(StandardCharsets.UTF_8));
      return JOB_STAMP_PREFIX + secretUid + "/" + HexFormat.of().formatHex(digest).substring(0, 16);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is not available", e);
    }
  }

  /* The name of the secret of the job's token, as the controller registered it. */
  public Optional<String> secretName(Job job) {
    return registry
        .get(job.getMetadata().getName(), job.getMetadata().getUid())
        .map(JobTokenRegistry.Entry::getSecretName);
  }

  /*
   * Read the tokens of the jobs that an earlier controller launched (they have an ID): called when
   * the controller starts, before it serves its API and launches any job. It creates no secret: a
   * running job without a token of its own waits for it as a job whose token cannot be had yet (its
   * new PEs wait for their pod), and gets it in the background once the API serves (issueMissing).
   * Throws KubernetesClientException if the API server cannot list the jobs: the controller waits
   * until it can (StreamsInstance). A job whose token cannot be read is reported and tried again
   * later: it never keeps the API closed.
   */
  public synchronized void load() {
    if (loaded) {
      return;
    }
    var jobs = client.resources(Job.class, JobList.class).inNamespace(ns).list().getItems();
    int read = 0;
    int failed = 0;
    for (var job : jobs) {
      if (job.getSpec() == null || job.getSpec().getId() == null) {
        continue;
      }
      var name = job.getMetadata().getName();
      var uid = job.getMetadata().getUid();
      var deleted = job.getMetadata().getDeletionTimestamp() != null;
      try {
        if (read(job, deleted).isPresent()) {
          read += 1;
        } else if (enabled() && !deleted) {
          synchronized (pendingLock) {
            pending.put(name, new Pending(uid, retryFirst));
            missing.put(name, uid);
          }
        }
      } catch (IllegalStateException | KubernetesClientException e) {
        if (!deleted) {
          failed(name, uid, job, e);
          failed += 1;
        }
      }
    }
    loaded = true;
    LOGGER.info(
        "Job tokens {}: {} read from their secrets, {} to issue once the API serves, {} to try"
            + " again",
        enabled() ? "on" : "off (the PEs get the instance's token)",
        read,
        missing.size(),
        failed);
  }

  /*
   * Issue, in the background, the tokens of the running jobs that load() found without one: called
   * once the REST API serves (Main), so that no secret is created before.
   */
  public void issueMissing() {
    Map<String, String> jobs;
    synchronized (pendingLock) {
      jobs = new HashMap<>(missing);
      missing.clear();
    }
    jobs.forEach((name, uid) -> schedule(() -> retry(name, uid), Duration.ZERO));
  }

  private void schedule(Runnable task, Duration delay) {
    try {
      executor.schedule(task, delay.toMillis(), TimeUnit.MILLISECONDS);
    } catch (java.util.concurrent.RejectedExecutionException ignored) {
      /* The controller stops. */
    }
  }

  /*
   * The job's token, as the registry has it: read from the secret its annotation names, or issued
   * if it has none of its own.
   *
   * @throws IllegalStateException if the job is gone or has another UID
   * @throws KubernetesClientException if the API server fails or refuses
   */
  public synchronized JobTokenRegistry.Entry ensure(Job job) {
    var entry = read(job, false);
    return entry.isPresent() ? entry.get() : issue(job);
  }

  /*
   * The same for the job of that name and UID: the job is read from the API server unless the
   * registry has its token. Never for another UID (a later job of the same name).
   */
  public synchronized JobTokenRegistry.Entry ensure(String jobName, String jobUid) {
    Objects.requireNonNull(jobUid, "the job has no UID");
    var known = registry.get(jobName, jobUid);
    if (known.isPresent()) {
      return known.get();
    }
    var job = client.resources(Job.class, JobList.class).inNamespace(ns).withName(jobName).get();
    if (job == null || !jobUid.equals(job.getMetadata().getUid())) {
      throw new IllegalStateException("job " + jobName + " with UID " + jobUid + " is gone");
    }
    return ensure(job);
  }

  /*
   * The token of the job from the registry, or else from the secret that its annotation names, if
   * that is a token secret of this job (then registered). Empty otherwise (it gets a new one). A
   * secret being deleted is the job's no more, unless the job is being deleted too (deleted): its
   * PEs have that token until they stop.
   */
  private synchronized Optional<JobTokenRegistry.Entry> read(Job job, boolean deleted) {
    var jobName = job.getMetadata().getName();
    var jobUid = Objects.requireNonNull(job.getMetadata().getUid(), "the job has no UID");
    var known = registry.get(jobName, jobUid);
    if (known.isPresent()) {
      return known;
    }
    var annotations = job.getMetadata().getAnnotations();
    var name = annotations == null ? null : annotations.get(TOKEN_SECRET_ANNOTATION);
    if (name == null) {
      return Optional.empty();
    }
    if (!OWN_SECRET_NAME.matcher(name).matches()) {
      LOGGER.warn(
          "Job {}: its annotation {} names no secret of a job's token: ignored",
          jobName,
          TOKEN_SECRET_ANNOTATION);
      return Optional.empty();
    }
    var secret = client.secrets().inNamespace(ns).withName(name).get();
    if (secret == null) {
      LOGGER.info("Job {}: the secret {} of its token is gone", jobName, name);
      return Optional.empty();
    }
    if (!deleted && secret.getMetadata().getDeletionTimestamp() != null) {
      LOGGER.info("Job {}: the secret {} of its token is being deleted", jobName, name);
      return Optional.empty();
    }
    var why = notTheToken(secret, jobUid);
    if (why.isPresent()) {
      LOGGER.warn(
          "Job {}: the secret {} that its annotation names is not its token ({}): ignored",
          jobName,
          name,
          why.get());
      return Optional.empty();
    }
    String token;
    try {
      token = decode(secret);
    } catch (IllegalStateException e) {
      LOGGER.warn("Job {}: {}: ignored", jobName, e.getMessage());
      return Optional.empty();
    }
    registry.register(jobName, jobUid, token, stampFor(secret.getMetadata().getUid(), token), name);
    LOGGER.debug("Job {}: read its token from the secret {}", jobName, name);
    return registry.get(jobName, jobUid);
  }

  /*
   * Why the secret is not a token secret of the job, if it is not: its type, its svc label, and a
   * controller owner reference to the job (its UID).
   */
  private static Optional<String> notTheToken(Secret secret, String jobUid) {
    if (!SECRET_TYPE.equals(secret.getType())) {
      return Optional.of("type " + secret.getType());
    }
    var meta = secret.getMetadata();
    var labels = meta.getLabels() == null ? Map.<String, String>of() : meta.getLabels();
    if (!SVC_LABEL_VALUE.equals(labels.get(STREAMS_SVC_LABEL_KEY))) {
      return Optional.of("labels");
    }
    var owned =
        meta.getOwnerReferences() != null
            && meta.getOwnerReferences().stream()
                .anyMatch(
                    r ->
                        "Job".equals(r.getKind())
                            && Boolean.TRUE.equals(r.getController())
                            && jobUid.equals(r.getUid()));
    if (!owned) {
      return Optional.of("owner");
    }
    if (secret.getData() == null || secret.getData().get(ApiToken.SECRET_KEY) == null) {
      return Optional.of("no " + ApiToken.SECRET_KEY);
    }
    return Optional.empty();
  }

  private static String decode(Secret secret) {
    String token;
    try {
      token =
          new String(
              Base64.getDecoder().decode(secret.getData().get(ApiToken.SECRET_KEY).strip()),
              StandardCharsets.UTF_8);
      ApiToken.of(token);
    } catch (IllegalArgumentException e) {
      throw new IllegalStateException(
          "the secret " + secret.getMetadata().getName() + " has no valid token");
    }
    return token.strip();
  }

  /*
   * Issue a token to the job: a new secret, of a name no one could guess (another one if it is
   * taken), owned by the job, then registered and recorded in the job's annotation.
   */
  private synchronized JobTokenRegistry.Entry issue(Job job) {
    var jobName = job.getMetadata().getName();
    var jobUid = job.getMetadata().getUid();
    var bytes = new byte[TOKEN_BYTES];
    random.nextBytes(bytes);
    var token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    Secret created = null;
    String name = null;
    for (int attempt = 1; created == null; attempt++) {
      name = newSecretName(jobName);
      var secret =
          new SecretBuilder()
              .withMetadata(
                  new ObjectMetaBuilder()
                      .withName(name)
                      .withNamespace(ns)
                      .addToLabels(STREAMS_APP_LABEL_KEY, STREAMS_APP_LABEL_VALUE)
                      .addToLabels(STREAMS_SVC_LABEL_KEY, SVC_LABEL_VALUE)
                      .addToLabels(STREAMS_JOB_LABEL_KEY, jobName)
                      .addToLabels(STREAMS_JOB_UID_LABEL_KEY, jobUid)
                      .addToLabels(ProtectedSecrets.PART_OF_LABEL, ProtectedSecrets.PART_OF_VALUE)
                      .withOwnerReferences(
                          new OwnerReferenceBuilder()
                              .withApiVersion(STREAMS_CRD_GROUP + '/' + STREAMS_CRD_VERSION)
                              .withKind("Job")
                              .withName(jobName)
                              .withUid(jobUid)
                              .withController(true)
                              .withBlockOwnerDeletion(true)
                              .build())
                      .build())
              .withType(SECRET_TYPE)
              .addToData(
                  ApiToken.SECRET_KEY,
                  Base64.getEncoder().encodeToString(token.getBytes(StandardCharsets.UTF_8)))
              .build();
      try {
        created = client.secrets().inNamespace(ns).resource(secret).create();
      } catch (KubernetesClientException e) {
        if (e.getCode() != HttpURLConnection.HTTP_CONFLICT || attempt >= NAME_ATTEMPTS) {
          throw e;
        }
        LOGGER.warn("Job {}: the secret {} exists: another name", jobName, name);
      }
    }
    registry.register(
        jobName, jobUid, token, stampFor(created.getMetadata().getUid(), token), name);
    LOGGER.info("Job {}: issued its token for the REST APIs, in the secret {}", jobName, name);
    annotate(job, name);
    return registry.get(jobName, jobUid).orElseThrow();
  }

  /*
   * Record the name of the secret in the job's annotation: a JSON patch of that key only, the
   * job's UID tested. Best effort: without it, a controller that starts gives the job another token
   * (and launches its PEs again); the job's updates of the launcher write it too (annotation).
   */
  private void annotate(Job job, String name) {
    var key = TOKEN_SECRET_ANNOTATION.replace("~", "~0").replace("/", "~1");
    var resource =
        client
            .resources(Job.class, JobList.class)
            .inNamespace(ns)
            .withName(job.getMetadata().getName());
    try {
      for (int attempt = 1; ; attempt++) {
        var current = resource.get();
        if (current == null || !job.getMetadata().getUid().equals(current.getMetadata().getUid())) {
          return;
        }
        List<Map<String, Object>> ops = new ArrayList<>();
        ops.add(Map.of("op", "test", "path", "/metadata/uid", "value", job.getMetadata().getUid()));
        if (current.getMetadata().getAnnotations() == null
            || current.getMetadata().getAnnotations().isEmpty()) {
          ops.add(
              Map.of(
                  "op",
                  "test",
                  "path",
                  "/metadata/resourceVersion",
                  "value",
                  current.getMetadata().getResourceVersion()));
          ops.add(
              Map.of(
                  "op",
                  "add",
                  "path",
                  "/metadata/annotations",
                  "value",
                  Map.of(TOKEN_SECRET_ANNOTATION, name)));
        } else {
          ops.add(Map.of("op", "add", "path", "/metadata/annotations/" + key, "value", name));
        }
        try {
          resource.patch(PatchContext.of(PatchType.JSON), MAPPER.writeValueAsString(ops));
          return;
        } catch (KubernetesClientException e) {
          if (e.getCode() != 422 || attempt >= NAME_ATTEMPTS) {
            throw e;
          }
        }
      }
    } catch (KubernetesClientException | JsonProcessingException e) {
      LOGGER.warn(
          "Job {}: cannot record the secret of its token in its annotation {}: {}",
          job.getMetadata().getName(),
          TOKEN_SECRET_ANNOTATION,
          e.getMessage());
    }
  }

  /*
   * The annotation of the job's token secret, for the launcher's updates of the job (which replace
   * its annotations): empty if the job has no token yet.
   */
  public Map<String, String> annotations(Job job) {
    return secretName(job).map(n -> Map.of(TOKEN_SECRET_ANNOTATION, n)).orElse(Map.of());
  }

  /*
   * The job's token cannot be had: report it (a Warning event on the job, at once when the API
   * server refused for good, after REPORT_AFTER attempts otherwise), and try again later. The job
   * is read again then, if not given.
   */
  private void failed(String name, String uid, Job job, RuntimeException e) {
    var reason = reasonOf(e);
    boolean report;
    Duration delay;
    synchronized (pendingLock) {
      var p = pending.get(name);
      if (p == null || !p.uid.equals(uid)) {
        p = new Pending(uid, retryFirst);
        pending.put(name, p);
      }
      p.attempts += 1;
      report =
          job != null && (lasting(e) || p.attempts >= REPORT_AFTER) && !reason.equals(p.reported);
      if (report) {
        p.reported = reason;
      }
      delay = p.delay;
      p.delay = min(p.delay.multipliedBy(2), RETRY_MAX);
    }
    var message =
        "Cannot have the token of the job for the REST APIs: "
            + reason
            + ". Its new PEs wait for it (its running PEs keep the token they have, its consistent"
            + " region operator the instance's); trying again in "
            + delay.toSeconds()
            + " s.";
    if (lasting(e)) {
      LOGGER.error("Job {}: {}", name, message);
    } else {
      LOGGER.warn("Job {}: {}", name, message);
    }
    if (report) {
      try {
        EventUtils.sendEvent(
            client,
            COMPONENT_NAME,
            ns,
            job,
            ICustomResourceEvents.JOB_API_TOKEN_FAILURE,
            "Warning",
            message);
      } catch (RuntimeException ex) {
        LOGGER.warn("Job {}: cannot report it: {}", name, ex.getMessage());
      }
    }
    schedule(() -> retry(name, uid), delay);
  }

  private static Duration min(Duration a, Duration b) {
    return a.compareTo(b) <= 0 ? a : b;
  }

  /* Whether the API server refused for good: 4xx but 409 and 429. */
  private static boolean lasting(RuntimeException e) {
    if (e instanceof KubernetesClientException) {
      var code = ((KubernetesClientException) e).getCode();
      return code >= 400 && code < 500 && code != 409 && code != 429;
    }
    return false;
  }

  private static String reasonOf(RuntimeException e) {
    if (e instanceof KubernetesClientException) {
      var k = (KubernetesClientException) e;
      var status = k.getStatus();
      var what =
          status != null && status.getMessage() != null ? status.getMessage() : k.getMessage();
      return "the API server answered " + k.getCode() + " (" + what + ")";
    }
    return e.getMessage();
  }

  /*
   * Try a job whose token could not be had again, if it still runs and is still the job of that
   * UID: under the lock, so that a late attempt for a job deleted meanwhile never touches the token
   * of a later job of the same name (the registry keeps both apart anyway).
   */
  private void retry(String name, String uid) {
    if (!isPending(name, uid)) {
      return;
    }
    Job job;
    try {
      job = client.resources(Job.class, JobList.class).inNamespace(ns).withName(name).get();
    } catch (KubernetesClientException e) {
      failed(name, uid, null, e);
      return;
    }
    synchronized (this) {
      if (!isPending(name, uid)) {
        return;
      }
      if (job == null
          || !uid.equals(job.getMetadata().getUid())
          || job.getMetadata().getDeletionTimestamp() != null
          || !enabled()) {
        removePending(name, uid);
        return;
      }
      try {
        ensure(job);
      } catch (IllegalStateException | KubernetesClientException e) {
        failed(name, uid, job, e);
        return;
      }
      removePending(name, uid);
    }
    LOGGER.info("Job {}: it has its token for the REST APIs now", name);
    try {
      EventUtils.sendEvent(
          client,
          COMPONENT_NAME,
          ns,
          job,
          ICustomResourceEvents.JOB_API_TOKEN_ISSUED,
          "Normal",
          "The job has its token for the REST APIs: its consistent region operator gets it, its"
              + " PEs that waited get their pod, and the others are launched again with it");
    } catch (RuntimeException ex) {
      LOGGER.warn("Job {}: cannot report it: {}", name, ex.getMessage());
    }
    deliver(name, uid, job);
  }

  /*
   * Call the listener for the job that has its token now. If it fails (the API server failed or
   * refused a step: the operator's deployment, a PE launched again), call it again later, after
   * RETRY_FIRST, then twice as late, at least every RETRY_MAX, until it succeeds or the job is gone
   * or another; reported on the job (ApiTokenFailed) after REPORT_AFTER attempts.
   */
  private void deliver(String name, String uid, Job job) {
    try {
      onToken.accept(name, uid);
    } catch (RuntimeException e) {
      followUpLater(name, uid, job, e);
      return;
    }
    synchronized (pendingLock) {
      var f = followUps.get(name);
      if (f != null && f.uid.equals(uid)) {
        followUps.remove(name);
      }
    }
  }

  /*
   * The listener failed for the job (or the job could not be read to call it again): call it again
   * later, and report it after REPORT_AFTER attempts.
   */
  private void followUpLater(String name, String uid, Job job, RuntimeException e) {
    var reason = reasonOf(e);
    boolean report;
    Duration delay;
    synchronized (pendingLock) {
      var f = followUps.get(name);
      if (f == null || !f.uid.equals(uid)) {
        f = new Pending(uid, retryFirst);
        followUps.put(name, f);
      }
      f.attempts += 1;
      report = f.attempts >= REPORT_AFTER && !reason.equals(f.reported);
      if (report) {
        f.reported = reason;
      }
      delay = f.delay;
      f.delay = min(f.delay.multipliedBy(2), RETRY_MAX);
    }
    var message =
        "The job has its token for the REST APIs, but its consistent region operator or its PEs"
            + " cannot all get it yet: "
            + reason
            + "; trying again in "
            + delay.toSeconds()
            + " s.";
    LOGGER.warn("Job {}: {}", name, message);
    if (report) {
      try {
        EventUtils.sendEvent(
            client,
            COMPONENT_NAME,
            ns,
            job,
            ICustomResourceEvents.JOB_API_TOKEN_FAILURE,
            "Warning",
            message);
      } catch (RuntimeException ex) {
        LOGGER.warn("Job {}: cannot report it: {}", name, ex.getMessage());
      }
    }
    schedule(() -> followUp(name, uid, job), delay);
  }

  /* Call the listener again for the job, if it still runs and has its token. */
  private void followUp(String name, String uid, Job known) {
    synchronized (pendingLock) {
      var f = followUps.get(name);
      if (f == null || !f.uid.equals(uid)) {
        return;
      }
    }
    Job job;
    try {
      job = client.resources(Job.class, JobList.class).inNamespace(ns).withName(name).get();
    } catch (KubernetesClientException e) {
      followUpLater(name, uid, known, e);
      return;
    }
    if (job == null
        || !uid.equals(job.getMetadata().getUid())
        || job.getMetadata().getDeletionTimestamp() != null
        || !enabled()
        || registry.get(name, uid).isEmpty()) {
      synchronized (pendingLock) {
        var f = followUps.get(name);
        if (f != null && f.uid.equals(uid)) {
          followUps.remove(name);
        }
      }
      return;
    }
    deliver(name, uid, job);
  }

  /* Whether the token of the job could not be had yet (it is tried again). */
  public boolean isPending(String jobName, String jobUid) {
    synchronized (pendingLock) {
      var p = pending.get(jobName);
      return p != null && p.uid.equals(jobUid);
    }
  }

  private void removePending(String jobName, String jobUid) {
    synchronized (pendingLock) {
      var p = pending.get(jobName);
      if (p != null && p.uid.equals(jobUid)) {
        pending.remove(jobName);
      }
    }
  }

  /*
   * Forget the token of a deleted job (its secret goes with it), once its PEs had the time to stop
   * (FORGET_DELAY): from then on the REST API refuses it (401).
   */
  public void forget(Job job) {
    var name = job.getMetadata().getName();
    var uid = job.getMetadata().getUid();
    removePending(name, uid);
    synchronized (pendingLock) {
      var f = followUps.get(name);
      if (f != null && f.uid.equals(uid)) {
        followUps.remove(name);
      }
      if (uid.equals(missing.get(name))) {
        missing.remove(name);
      }
    }
    try {
      executor.schedule(
          () -> registry.forget(name, uid), forgetDelay.toMillis(), TimeUnit.MILLISECONDS);
    } catch (java.util.concurrent.RejectedExecutionException e) {
      registry.forget(name, uid);
    }
  }

  /*
   * Whether the pods with the stamp `have` must be launched again to get the token of the stamp
   * `wanted`: not when the job's token cannot be had yet (UNKNOWN_STAMP: they would get none; they
   * are once it can).
   */
  public static boolean mismatch(String have, String wanted) {
    return !have.equals(wanted) && !UNKNOWN_STAMP.equals(wanted);
  }

  /*
   * The job's token, with job tokens on: from the registry, or read or issued now. Empty if it
   * cannot be had: the job is then reported and tried again (failed), whatever failed, the lookup of
   * the job included.
   */
  public Optional<JobTokenRegistry.Entry> current(String jobName, String jobUid) {
    if (!enabled() || jobUid == null) {
      return Optional.empty();
    }
    var known = registry.get(jobName, jobUid);
    if (known.isPresent()) {
      return known;
    }
    if (isPending(jobName, jobUid)) {
      return Optional.empty();
    }
    try {
      return Optional.of(ensure(jobName, jobUid));
    } catch (IllegalStateException | KubernetesClientException e) {
      failed(jobName, jobUid, null, e);
      return Optional.empty();
    }
  }

  public Optional<JobTokenRegistry.Entry> current(Job job) {
    return current(job.getMetadata().getName(), job.getMetadata().getUid());
  }

  /*
   * The stamp that the PE pods and the consistent region operator of the job must have: its
   * token's, or the instance's with job tokens off; UNKNOWN_STAMP if the job's token cannot be had
   * yet.
   */
  public String stamp(String jobName, String jobUid) {
    if (!enabled()) {
      return INSTANCE_STAMP;
    }
    return current(jobName, jobUid).map(JobTokenRegistry.Entry::getStamp).orElse(UNKNOWN_STAMP);
  }

  public String stamp(Job job) {
    return stamp(job.getMetadata().getName(), job.getMetadata().getUid());
  }

  /*
   * The token of a PE container (STREAMS_API_TOKEN): with job tokens, a reference to the job's
   * secret, and nothing without one (the PE is refused: fail closed; the pod state machine holds
   * the PE until the job has its token); without job tokens, a reference to the instance's.
   */
  public static Optional<EnvVar> peEnv(CommonEnvironment env, Optional<String> jobSecret) {
    if (env.jobApiTokens()) {
      return jobSecret.map(s -> SecretEnvVars.of(ApiToken.ENV, s, ApiToken.SECRET_KEY));
    }
    return env.getApiSecret().map(s -> SecretEnvVars.of(ApiToken.ENV, s, ApiToken.SECRET_KEY));
  }

  /*
   * The token of the job in its consistent region operator (STREAMS_JOB_API_TOKEN), with job
   * tokens on and the job's token at hand: a reference to the job's secret.
   */
  public static Optional<EnvVar> operatorEnv(CommonEnvironment env, Optional<String> jobSecret) {
    if (!env.jobApiTokens()) {
      return Optional.empty();
    }
    return jobSecret.map(s -> SecretEnvVars.of(ApiToken.JOB_ENV, s, ApiToken.SECRET_KEY));
  }

  /*
   * The stamp of a pod spec of an earlier controller, which has no annotation: what its containers'
   * STREAMS_API_TOKEN refers to: the instance's secret, another one (a job's: UNKNOWN_STAMP), or
   * none.
   */
  public static String stampOf(PodSpec spec, Optional<String> instanceSecret) {
    var containers = spec == null ? null : spec.getContainers();
    if (containers == null) {
      return NO_STAMP;
    }
    for (Container c : containers) {
      if (c.getEnv() == null) {
        continue;
      }
      for (var e : c.getEnv()) {
        if (!ApiToken.ENV.equals(e.getName())) {
          continue;
        }
        var ref =
            e.getValueFrom() == null || e.getValueFrom().getSecretKeyRef() == null
                ? null
                : e.getValueFrom().getSecretKeyRef().getName();
        if (ref != null && instanceSecret.isPresent() && ref.equals(instanceSecret.get())) {
          return INSTANCE_STAMP;
        }
        return UNKNOWN_STAMP;
      }
    }
    return NO_STAMP;
  }

  /* The stamp of a pod or deployment: its annotation, or else its spec's. */
  public static String stampOf(
      Map<String, String> annotations, PodSpec spec, Optional<String> instanceSecret) {
    var stamp = annotations == null ? null : annotations.get(STAMP_ANNOTATION);
    return stamp != null ? stamp : stampOf(spec, instanceSecret);
  }
}
