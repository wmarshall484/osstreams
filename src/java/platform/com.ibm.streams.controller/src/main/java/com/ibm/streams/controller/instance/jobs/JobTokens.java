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

import com.ibm.streams.controller.crds.jobs.Job;
import com.ibm.streams.controller.crds.jobs.JobList;
import com.ibm.streams.controller.instance.rest.ApiToken;
import com.ibm.streams.controller.instance.rest.JobTokenRegistry;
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
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/*
 * The tokens of the jobs for the REST APIs. Each job gets a token of its own when it is submitted:
 * 32 random bytes (base64url, a bearer token), in a secret that the job owns, so that it goes with
 * the job (<job>-api-token-<the first 8 characters of its UID>, type SECRET_TYPE, labels app=streams,
 * svc=api-token, the job's name and UID, and the chart's part-of label: no job may name it,
 * ProtectedSecrets). Its PE pods get it in STREAMS_API_TOKEN and its consistent region operator in
 * STREAMS_JOB_API_TOKEN, by secretKeyRef: no pod spec, resource, event or log has the token. The
 * controller keeps its SHA-256 digest only (JobTokenRegistry), and accepts it for the job's own
 * resources (JobScope).
 *
 * The secret is the record: a controller that starts reads the secrets of the jobs it finds before
 * it serves its API, and issues a token to a running job that has none (submitted by a controller
 * without job tokens, or whose secret was deleted). The PE pods and operator deployments are stamped
 * (STAMP_ANNOTATION) with the token they get: "job:<UID of the secret>", or "instance" for the
 * instance's token. At start the controller launches again the PEs, and replaces the operators,
 * whose stamp is not the job's (JobRecovery, DeploymentFactory): an upgrade to job tokens, a job
 * given a new token. Until then the old PEs keep working with the token they have.
 *
 * Job tokens are on unless STREAMS_API_JOB_TOKENS is "false" (the chart's api.auth.jobTokens): the
 * PEs then get the instance's token, as before, and the controller issues no token. It still reads
 * the existing ones, so that the PEs that have them keep working until they are launched again.
 */
public class JobTokens {

  private static final Logger LOGGER = LoggerFactory.getLogger(JobTokens.class);

  /* The svc label of the secrets. */
  public static final String SVC_LABEL_VALUE = "api-token";
  /* The type of the secrets: no job may name a secret of this type (ProtectedSecrets). */
  public static final String SECRET_TYPE = "streams.ibm.com/api-token";
  /* What token a PE pod or a consistent region operator deployment gets. */
  public static final String STAMP_ANNOTATION = "streams.ibm.com/api-token";
  /* The stamp of the pods that get the instance's token. */
  public static final String INSTANCE_STAMP = "instance";
  private static final String JOB_STAMP_PREFIX = "job:";
  /* The stamp of a pod of an earlier controller that has no token at all. */
  private static final String NO_STAMP = "none";

  private static final String NAME_INFIX = "-api-token-";
  private static final int UID_PREFIX_LENGTH = 8;
  private static final int MAX_NAME_LENGTH = 253;
  private static final int TOKEN_BYTES = 32;
  private static final long DELETION_WAIT_MILLIS = 30_000;
  /*
   * How long the token of a deleted job stays known: its PEs stop meanwhile (SIGTERM, the pod's
   * grace period) and may still call the API. It reaches no later job of the same name
   * (JobScopeFilter checks the job's UID), and its own job is gone.
   */
  private static final Duration FORGET_DELAY = Duration.ofSeconds(90);

  private final KubernetesClient client;
  private final String ns;
  private final CommonEnvironment env;
  private final JobTokenRegistry registry;
  private final SecureRandom random;
  private final ScheduledExecutorService forgetter;
  private volatile Duration forgetDelay = FORGET_DELAY;
  private boolean loaded;

  public JobTokens(
      KubernetesClient client, String ns, CommonEnvironment env, JobTokenRegistry registry) {
    this.client = client;
    this.ns = ns;
    this.env = env;
    this.registry = registry;
    this.random = new SecureRandom();
    this.forgetter =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              var t = new Thread(r, "job-tokens");
              t.setDaemon(true);
              return t;
            });
  }

  /* Tests: how long the token of a deleted job stays known. */
  public void setForgetDelay(Duration delay) {
    this.forgetDelay = delay;
  }

  public void close() {
    forgetter.shutdownNow();
  }

  public JobTokenRegistry getRegistry() {
    return registry;
  }

  /* Whether jobs get tokens of their own (STREAMS_API_JOB_TOKENS). */
  public boolean enabled() {
    return env.jobApiTokens();
  }

  /*
   * The secret of the job's token: <job>-api-token-<the first 8 characters of its UID>, a valid
   * secret name (a DNS subdomain), one per job (a later job of the same name has another).
   */
  public static String secretName(String jobName, String jobUid) {
    var suffix = NAME_INFIX + jobUid.substring(0, UID_PREFIX_LENGTH).toLowerCase();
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

  public static String secretName(Job job) {
    return secretName(job.getMetadata().getName(), job.getMetadata().getUid());
  }

  /*
   * Read the tokens of the jobs that an earlier controller launched (they have an ID), and issue
   * one to each such job that runs without one: called when the controller starts, before it serves
   * its API and launches any job. A job being deleted gets none. Throws KubernetesClientException if
   * the API server cannot tell: the controller waits until it can (StreamsInstance).
   */
  public synchronized void load() {
    if (loaded) {
      return;
    }
    var jobs = client.resources(Job.class, JobList.class).inNamespace(ns).list().getItems();
    int read = 0;
    int issued = 0;
    for (var job : jobs) {
      if (job.getSpec() == null || job.getSpec().getId() == null) {
        continue;
      }
      var name = job.getMetadata().getName();
      var uid = job.getMetadata().getUid();
      var deleted = job.getMetadata().getDeletionTimestamp() != null;
      try {
        if (read(name, uid, !deleted).isPresent()) {
          read += 1;
        } else if (enabled() && !deleted) {
          issue(name, uid);
          issued += 1;
        }
      } catch (IllegalStateException e) {
        LOGGER.error("Job {}: {}; its PEs cannot use the REST API", name, e.getMessage());
      } catch (KubernetesClientException e) {
        /*
         * The API server refuses (the controller may not create secrets, an invalid secret): no
         * use waiting for it; the other jobs go on. Anything else (unreachable) is tried again.
         */
        if (e.getCode() != HttpURLConnection.HTTP_FORBIDDEN && e.getCode() != 422) {
          throw e;
        }
        LOGGER.error(
            "Job {}: cannot issue its token for the REST APIs ({}); its PEs cannot use the API."
                + " The controller's role must allow create on secrets, or api.auth.jobTokens be"
                + " false",
            name,
            e.getStatus() == null ? e.getMessage() : e.getStatus().getMessage());
      }
    }
    loaded = true;
    LOGGER.info(
        "Job tokens {}: {} read from their secrets, {} issued",
        enabled() ? "on" : "off (the PEs get the instance's token)",
        read,
        issued);
  }

  /*
   * The job's token, as the registry has it: read from its secret, or issued if it has none.
   *
   * @throws IllegalStateException if a secret of that name exists that is not the job's token
   * @throws KubernetesClientException if the API server fails
   */
  public synchronized JobTokenRegistry.Entry ensure(String jobName, String jobUid) {
    var entry = read(jobName, uidOf(jobUid), true);
    return entry.isPresent() ? entry.get() : issue(jobName, jobUid);
  }

  public JobTokenRegistry.Entry ensure(Job job) {
    return ensure(job.getMetadata().getName(), job.getMetadata().getUid());
  }

  private static String uidOf(String jobUid) {
    return Objects.requireNonNull(jobUid, "the job has no UID");
  }

  /*
   * The token of the job from the registry, or else from its secret (then registered). Empty if it
   * has no secret. A secret being deleted: for a job that runs (wait), it goes, and the job needs
   * another (awaitDeletion); for a job being deleted, its token is still the one of its PEs.
   */
  private synchronized Optional<JobTokenRegistry.Entry> read(
      String jobName, String jobUid, boolean wait) {
    var known = registry.get(jobName, jobUid);
    if (known.isPresent()) {
      return known;
    }
    var name = secretName(jobName, jobUid);
    var secret = client.secrets().inNamespace(ns).withName(name).get();
    if (wait && secret != null && secret.getMetadata().getDeletionTimestamp() != null) {
      secret = awaitDeletion(name);
    }
    if (secret == null) {
      return Optional.empty();
    }
    var why = notTheToken(secret, jobUid);
    if (why.isPresent()) {
      throw new IllegalStateException(
          "the secret " + name + " is not the token of the job (" + why.get() + ")");
    }
    var token = decode(secret);
    registry.register(jobName, jobUid, token, JOB_STAMP_PREFIX + secret.getMetadata().getUid());
    LOGGER.debug("Job {}: read its token from the secret {}", jobName, name);
    return registry.get(jobName, jobUid);
  }

  /* Why the secret is not the job's token, if it is not. */
  private static Optional<String> notTheToken(Secret secret, String jobUid) {
    var meta = secret.getMetadata();
    var labels = meta.getLabels() == null ? Map.<String, String>of() : meta.getLabels();
    if (!SVC_LABEL_VALUE.equals(labels.get(STREAMS_SVC_LABEL_KEY))
        || !jobUid.equals(labels.get(STREAMS_JOB_UID_LABEL_KEY))) {
      return Optional.of("labels");
    }
    var owned =
        meta.getOwnerReferences() != null
            && meta.getOwnerReferences().stream()
                .anyMatch(r -> "Job".equals(r.getKind()) && jobUid.equals(r.getUid()));
    if (!owned) {
      return Optional.of("owner");
    }
    if (!SECRET_TYPE.equals(secret.getType())) {
      return Optional.of("type");
    }
    if (secret.getData() == null || secret.getData().get(ApiToken.SECRET_KEY) == null) {
      return Optional.of("no " + ApiToken.SECRET_KEY);
    }
    return Optional.empty();
  }

  /*
   * A secret of a job that runs, being deleted (deleted by hand: the job's own deletion deletes it
   * with the job): wait until it is gone, so that the job gets a new token, for at most
   * DELETION_WAIT_MILLIS. Returns null once it is gone, the secret if it is there again.
   */
  private Secret awaitDeletion(String name) {
    LOGGER.info("The secret {} is being deleted: waiting for it to go", name);
    var end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DELETION_WAIT_MILLIS);
    while (System.nanoTime() < end) {
      try {
        TimeUnit.MILLISECONDS.sleep(200);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        break;
      }
      var secret = client.secrets().inNamespace(ns).withName(name).get();
      if (secret == null || secret.getMetadata().getDeletionTimestamp() == null) {
        return secret;
      }
    }
    throw new IllegalStateException("the secret " + name + " is being deleted");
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
   * Issue a token to the job: a new secret, owned by the job, then registered.
   */
  private synchronized JobTokenRegistry.Entry issue(String jobName, String jobUid) {
    var bytes = new byte[TOKEN_BYTES];
    random.nextBytes(bytes);
    var token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    var name = secretName(jobName, jobUid);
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
    Secret created;
    try {
      created = client.secrets().inNamespace(ns).resource(secret).create();
    } catch (KubernetesClientException e) {
      if (e.getCode() == HttpURLConnection.HTTP_CONFLICT) {
        /* Created meanwhile: it must be the job's. */
        return read(jobName, jobUid, true)
            .orElseThrow(() -> new IllegalStateException("the secret " + name + " went"));
      }
      throw e;
    }
    registry.register(jobName, jobUid, token, JOB_STAMP_PREFIX + created.getMetadata().getUid());
    LOGGER.info("Job {}: issued its token for the REST APIs, in the secret {}", jobName, name);
    return registry.get(jobName, jobUid).orElseThrow();
  }

  /*
   * Forget the token of a deleted job (its secret goes with it), once its PEs had the time to stop
   * (FORGET_DELAY): from then on the REST API refuses it (401).
   */
  public void forget(Job job) {
    var name = job.getMetadata().getName();
    var uid = job.getMetadata().getUid();
    try {
      forgetter.schedule(
          () -> registry.forget(name, uid), forgetDelay.toMillis(), TimeUnit.MILLISECONDS);
    } catch (java.util.concurrent.RejectedExecutionException e) {
      registry.forget(name, uid);
    }
  }

  /* The stamp of a job whose token cannot be had (a secret of its name that is not its token). */
  public static final String UNKNOWN_STAMP = JOB_STAMP_PREFIX + "unknown";

  /*
   * Whether the pods with the stamp `have` must be launched again to get the token of the stamp
   * `wanted`: not when the job's token cannot be had (they would get no better one).
   */
  public static boolean mismatch(String have, String wanted) {
    return !have.equals(wanted) && !UNKNOWN_STAMP.equals(wanted);
  }

  /*
   * The stamp that the PE pods and the consistent region operator of the job must have: its
   * token's, or the instance's with job tokens off. UNKNOWN_STAMP if the job's token cannot be had
   * (its pods are launched with a reference to its secret all the same).
   */
  public String stamp(String jobName, String jobUid) {
    if (!enabled()) {
      return INSTANCE_STAMP;
    }
    try {
      return ensure(jobName, jobUid).getStamp();
    } catch (RuntimeException e) {
      LOGGER.error("Job {}: no token for the REST APIs: {}", jobName, e.getMessage());
      return UNKNOWN_STAMP;
    }
  }

  public String stamp(Job job) {
    return stamp(job.getMetadata().getName(), job.getMetadata().getUid());
  }

  /*
   * The token of a PE container (STREAMS_API_TOKEN): a reference to the job's secret, or with job
   * tokens off to the instance's. Empty without the instance's secret (tests).
   */
  public static Optional<EnvVar> peEnv(CommonEnvironment env, String jobName, String jobUid) {
    if (env.jobApiTokens()) {
      return Optional.of(
          SecretEnvVars.of(ApiToken.ENV, secretName(jobName, uidOf(jobUid)), ApiToken.SECRET_KEY));
    }
    return env.getApiSecret().map(s -> SecretEnvVars.of(ApiToken.ENV, s, ApiToken.SECRET_KEY));
  }

  /*
   * The token of the job in its consistent region operator (STREAMS_JOB_API_TOKEN), with job
   * tokens on: a reference to the job's secret.
   */
  public static Optional<EnvVar> operatorEnv(CommonEnvironment env, String jobName, String jobUid) {
    if (!env.jobApiTokens()) {
      return Optional.empty();
    }
    return Optional.of(
        SecretEnvVars.of(
            ApiToken.JOB_ENV, secretName(jobName, uidOf(jobUid)), ApiToken.SECRET_KEY));
  }

  /*
   * The stamp of a pod spec of an earlier controller, which has no annotation: what its containers'
   * STREAMS_API_TOKEN refers to: the instance's secret, another one (a job's: "job:unknown"), or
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
