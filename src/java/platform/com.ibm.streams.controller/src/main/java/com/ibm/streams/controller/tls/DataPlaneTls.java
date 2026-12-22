/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.tls;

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
import com.ibm.streams.controller.k8s.utils.EventUtils;
import com.ibm.streams.controller.k8s.utils.ProtectedSecrets;
import com.ibm.streams.controller.utils.CommonEnvironment;
import io.fabric8.kubernetes.api.model.EnvVar;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.OwnerReferenceBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.api.model.Volume;
import io.fabric8.kubernetes.api.model.VolumeBuilder;
import io.fabric8.kubernetes.api.model.VolumeMount;
import io.fabric8.kubernetes.api.model.VolumeMountBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.base.PatchContext;
import io.fabric8.kubernetes.client.dsl.base.PatchType;
import java.math.BigInteger;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The TLS of the data plane: the connections between PEs, within a job and between the jobs of the
 * installation (imports and exports), are mutual TLS 1.3 (the runtime's TlsContext).
 *
 * <p><b>The CA.</b> The controller makes the installation's data-plane CA (DataPlaneCertificates:
 * ECDSA P-256, {@code caDuration}) when it first needs it, and keeps it in the secret that its
 * settings name ({@link CommonEnvironment#getDataTlsCaSecret}, of type {@link #CA_SECRET_TYPE}): no
 * pod mounts it, the controller reads it through the API. A secret of that name but of another type
 * is never used (fail closed). The CA is replaced when it would expire before a certificate it
 * issues now, or when its secret is gone: the previous CA stays trusted for the switch delay and
 * the overlap.
 *
 * <p><b>The jobs' certificates.</b> Each job gets a certificate of its own, in a secret that the
 * job owns (deleted with it), of an unguessable name ({@code <job>-data-tls-<10 random letters and
 * digits>}, so that no one can create it first) recorded in the job's annotation {@link
 * #SECRET_ANNOTATION}, of type {@link #SECRET_TYPE}, with the labels app=streams, svc=data-tls, the
 * job's name and UID and the chart's part-of label. It holds {@code tls.crt} (the job's
 * certificate: the URI {@code urn:osstreams:<namespace>:job:<ID>:<name>:<UID>}), {@code tls.key}
 * and {@code ca.crt} (the CAs to trust). The controller uses a secret that the annotation names
 * only if it is of that type, with that label and owned by the job (a controller owner reference
 * with its UID); otherwise the job gets a new one. Only the job's PE pods mount it (the PE
 * container, at {@link #DIRECTORY}); no key is in a variable, an argument, a resource other than
 * the secret, an event or a log.
 *
 * <p><b>Renewal and rotation, in place.</b> The controller updates a job's secret, never replaces
 * it: the kubelet updates the PEs' files, and the runtime reads them again for new connections
 * (connections already made keep their session), so no PE is launched again. A certificate is
 * issued again once it expires within {@code renewBefore}, or when it is not of the current CA, or
 * does not name the job. A new CA is in {@code ca.crt} of every job at once; the certificates of
 * the jobs are issued by it only once the switch delay has passed (by then the kubelet has updated
 * every PE's files), and the previous CA leaves {@code ca.crt} once the overlap has passed too.
 *
 * <p><b>Fail closed.</b> With data-plane TLS on, no PE pod is created without its job's secret: a
 * job whose secret cannot be had (the API server refuses or fails, a CA secret of another type) is
 * reported (a Warning event {@code DataTlsFailed}: at once when the API server refuses for good,
 * after a few attempts otherwise), its new PEs wait for their pod (PodStateMachine), and it is
 * tried again in the background (after 5 s, then twice as late, at least every 5 min). Once it has
 * its secret ({@code DataTlsIssued}), the listener creates the pods that waited and launches again
 * the PEs of other settings.
 *
 * <p><b>Stamps and the upgrade.</b> The PE pods are stamped ({@link #STAMP_ANNOTATION}) with "off",
 * or "on:&lt;UID of the job's secret&gt;": a controller whose setting differs (an upgrade that
 * turned data-plane TLS on or off), or a job whose secret was replaced, launches the PEs of another
 * stamp again (JobRecovery). Until then they keep running as they are; a PE with TLS and one
 * without refuse each other's connections, and the senders try again until both ends match.
 *
 * <p>The controller starts maintaining (issuing the secrets of the jobs found without one,
 * renewals, the CA) once its REST API serves: it creates no secret before.
 */
public class DataPlaneTls {

  private static final Logger LOGGER = LoggerFactory.getLogger(DataPlaneTls.class);
  private static final String COMPONENT_NAME = "streams-job-controller";
  private static final ObjectMapper MAPPER = new ObjectMapper();

  /** The type of the jobs' secrets: no job may name a secret of this type (ProtectedSecrets). */
  public static final String SECRET_TYPE = "streams.ibm.com/data-tls";
  /** The type of the CA's secret. */
  public static final String CA_SECRET_TYPE = "streams.ibm.com/data-tls-ca";
  /** On a job: the name of its secret. */
  public static final String SECRET_ANNOTATION = "streams.ibm.com/data-tls-secret";
  /** On a PE pod: its data-plane TLS, "off" or "on:<UID of the job's secret>". */
  public static final String STAMP_ANNOTATION = "streams.ibm.com/data-tls";

  public static final String OFF_STAMP = "off";
  private static final String ON_STAMP_PREFIX = "on:";
  /** The stamp of a job whose secret cannot be had yet. */
  public static final String UNKNOWN_STAMP = ON_STAMP_PREFIX + "unknown";
  /** The stamp of a pod of an earlier controller with the transport security of Streams. */
  public static final String LEGACY_STAMP = "legacy";

  public static final String SVC_LABEL_VALUE = "data-tls";
  public static final String CERT_KEY = "tls.crt";
  public static final String KEY_KEY = "tls.key";
  public static final String CA_KEY = "ca.crt";
  /** In the CA's secret: its key, and the previous CA while it is trusted still. */
  public static final String CA_PRIVATE_KEY = "ca.key";

  public static final String PREVIOUS_KEY = "previous.crt";
  /*
   * And the previous CA's key, while the switch delay runs: the certificates issued meanwhile
   * (new jobs, renewals) are of the previous CA, which every PE trusts already.
   */
  public static final String PREVIOUS_PRIVATE_KEY = "previous.key";
  /** On the CA's secret: since when its CA is (seconds), until when the previous one is trusted. */
  public static final String CA_SINCE_ANNOTATION = "streams.ibm.com/data-tls-ca-since";

  public static final String PREVIOUS_UNTIL_ANNOTATION =
      "streams.ibm.com/data-tls-previous-ca-until";

  /** The PE container's files and settings. */
  public static final String VOLUME = "data-tls";

  public static final String DIRECTORY = "/etc/streams/data-tls";
  public static final String DIRECTORY_ENV = "STREAMS_DATA_TLS_DIR";
  public static final String SECURITY_TYPE_ENV = "STREAMS_TRANSPORT_SECURITY_TYPE";
  public static final String SECURITY_TYPE = "TLSv1.3";
  /* r--r--r--: the PE pods have no fsGroup; only the PE container mounts the volume. */
  private static final int READ_ONLY = 0444;

  private static final String NAME_INFIX = "-data-tls-";
  private static final int SUFFIX_LENGTH = 10;
  private static final String SUFFIX_ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789";
  private static final int MAX_NAME_LENGTH = 253;
  private static final int NAME_ATTEMPTS = 3;
  private static final Pattern SECRET_NAME =
      Pattern.compile(".+" + NAME_INFIX + "[a-z0-9]{" + SUFFIX_LENGTH + "}");
  private static final Pattern OWN_SECRET_NAME =
      Pattern.compile("[a-z0-9][a-z0-9.-]*" + NAME_INFIX + "[a-z0-9]{" + SUFFIX_LENGTH + "}");

  private static final Duration RETRY_FIRST = Duration.ofSeconds(5);
  private static final Duration RETRY_MAX = Duration.ofMinutes(5);
  private static final int REPORT_AFTER = 3;
  /** How often the controller checks the CA and the jobs' certificates. */
  private static final Duration MAINTAIN_PERIOD = Duration.ofSeconds(30);

  /** What the controller knows of a job's secret. */
  public static final class Entry {
    private final String jobName;
    private final String jobUid;
    private final BigInteger jobId;
    private final String secretName;
    private final String secretUid;
    /* The job's certificate in the secret (null if it has none that can be read). */
    private volatile X509Certificate certificate;
    /* Whether its key is the certificate's. */
    private volatile boolean keyMatches;
    /* The SHA-256 fingerprints of ca.crt, and its certificates. */
    private volatile List<String> trusted = List.of();
    private volatile List<X509Certificate> trustedCertificates = List.of();
    private volatile String failure;
    private volatile int failures;

    Entry(String jobName, String jobUid, BigInteger jobId, String secretName, String secretUid) {
      this.jobName = jobName;
      this.jobUid = jobUid;
      this.jobId = jobId;
      this.secretName = secretName;
      this.secretUid = secretUid;
    }

    public String getJobName() {
      return jobName;
    }

    public String getJobUid() {
      return jobUid;
    }

    public BigInteger getJobId() {
      return jobId;
    }

    public String getSecretName() {
      return secretName;
    }

    public String getSecretUid() {
      return secretUid;
    }

    public String getStamp() {
      return ON_STAMP_PREFIX + secretUid;
    }

    public X509Certificate getCertificate() {
      return certificate;
    }
  }

  /* A job whose secret cannot be had yet. */
  private static final class Pending {
    final String uid;
    Duration delay;
    Instant next;
    int attempts;
    String reported;

    Pending(String uid, Duration delay, Instant next) {
      this.uid = uid;
      this.delay = delay;
      this.next = next;
    }
  }

  /* The CA, as its secret has it. */
  private static final class Ca {
    final DataPlaneCertificates.Issued issued;
    final Instant since;
    final List<X509Certificate> previous;
    final Instant previousUntil;
    /* The previous CA with its key, during the switch delay only (null otherwise). */
    final DataPlaneCertificates.Issued previousIssuer;
    final String resourceVersion;

    Ca(
        DataPlaneCertificates.Issued issued,
        Instant since,
        List<X509Certificate> previous,
        Instant previousUntil,
        DataPlaneCertificates.Issued previousIssuer,
        String resourceVersion) {
      this.issued = issued;
      this.since = since;
      this.previous = List.copyOf(previous);
      this.previousUntil = previousUntil;
      this.previousIssuer = previousIssuer;
      this.resourceVersion = resourceVersion;
    }

    X509Certificate certificate() {
      return issued.getCertificate();
    }
  }

  private final KubernetesClient client;
  private final String ns;
  private final CommonEnvironment env;
  private final SecureRandom random = new SecureRandom();
  private final ScheduledExecutorService executor;
  /* Job name -> what the controller knows of its secret. */
  private final Map<String, Entry> entries = new ConcurrentHashMap<>();
  /* Guards pending and ready; never held while calling the API server. */
  private final Object pendingLock = new Object();
  private final Map<String, Pending> pending = new HashMap<>();
  /* Job name -> UID: jobs that waited and have their secret now, for the listener. */
  private final Map<String, Pending> ready = new HashMap<>();
  private Ca ca;
  private String caFailure;
  private boolean loaded;
  private volatile boolean started;
  private volatile Supplier<Instant> clock = Instant::now;
  private volatile Duration retryFirst = RETRY_FIRST;
  private volatile Duration maintainPeriod = MAINTAIN_PERIOD;
  private volatile BiConsumer<String, String> onReady = (name, uid) -> {};

  public DataPlaneTls(KubernetesClient client, String ns, CommonEnvironment env) {
    this.client = client;
    this.ns = ns;
    this.env = env;
    this.executor =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              var t = new Thread(r, "data-plane-tls");
              t.setDaemon(true);
              return t;
            });
  }

  /* Tests. */
  public void setClock(Supplier<Instant> clock) {
    this.clock = clock;
  }

  public void setRetryDelay(Duration delay) {
    this.retryFirst = delay;
  }

  public void setMaintainPeriod(Duration period) {
    this.maintainPeriod = period;
  }

  /**
   * Called with the name and UID of a job that waited for its secret once it has it (create the
   * pods that waited, launch again the PEs of other settings); called again later if it throws.
   */
  public void setOnReady(BiConsumer<String, String> onReady) {
    this.onReady = onReady;
  }

  /** Whether the connections between PEs use TLS (the chart's tls.dataPlane.enabled). */
  public boolean enabled() {
    return env.dataPlaneTls();
  }

  private Instant now() {
    return clock.get();
  }

  /*
   * How long before it expires a certificate is issued again: a third of its validity if the
   * setting is not below the validity (every certificate would be issued again at once, forever).
   */
  private Duration renewBefore() {
    var validity = env.getDataTlsCertDuration();
    var before = env.getDataTlsRenewBefore();
    if (before.compareTo(validity) >= 0) {
      if (!renewBeforeWarned) {
        renewBeforeWarned = true;
        LOGGER.warn(
            "Data-plane TLS: renewBefore ({}) is not below certDuration ({}): a third of it is used",
            before,
            validity);
      }
      return validity.dividedBy(3);
    }
    return before;
  }

  private volatile boolean renewBeforeWarned;

  /*
   * Names, stamps, pods.
   */

  /** Whether a secret's name has the form of the jobs' secrets: no job may name one. */
  public static boolean isSecretName(String name) {
    return name != null && SECRET_NAME.matcher(name.trim()).matches();
  }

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

  /** The stamp of a PE pod: its annotation, or else (a pod of an earlier controller) its spec's. */
  public static String stampOf(Pod pod) {
    var annotations = pod.getMetadata().getAnnotations();
    var stamp = annotations == null ? null : annotations.get(STAMP_ANNOTATION);
    return stamp != null ? stamp : stampOf(pod.getSpec());
  }

  /*
   * A pod spec of an earlier controller: the transport security of Streams (the job's
   * transportSecurityType, its key in the job's config map) or none.
   */
  static String stampOf(PodSpec spec) {
    if (spec == null || spec.getContainers() == null) {
      return OFF_STAMP;
    }
    for (var c : spec.getContainers()) {
      if (c.getEnv() == null) {
        continue;
      }
      for (var e : c.getEnv()) {
        if (SECURITY_TYPE_ENV.equals(e.getName())
            && e.getValue() != null
            && !e.getValue().isEmpty()
            && !"none".equals(e.getValue())) {
          return LEGACY_STAMP;
        }
      }
    }
    return OFF_STAMP;
  }

  /**
   * Whether the pods with the stamp {@code have} must be launched again to have {@code wanted}: not
   * while the job's secret cannot be had (they would get none).
   */
  public static boolean mismatch(String have, String wanted) {
    return !have.equals(wanted) && !UNKNOWN_STAMP.equals(wanted);
  }

  /** The volume of a job's secret, for its PE pods: the three files, read-only. */
  public static Volume volume(String secret) {
    return new VolumeBuilder()
        .withName(VOLUME)
        .withNewSecret()
        .withSecretName(secret)
        .withDefaultMode(READ_ONLY)
        .addNewItem()
        .withKey(CERT_KEY)
        .withPath(CERT_KEY)
        .endItem()
        .addNewItem()
        .withKey(KEY_KEY)
        .withPath(KEY_KEY)
        .endItem()
        .addNewItem()
        .withKey(CA_KEY)
        .withPath(CA_KEY)
        .endItem()
        .endSecret()
        .build();
  }

  public static VolumeMount mount() {
    return new VolumeMountBuilder()
        .withName(VOLUME)
        .withMountPath(DIRECTORY)
        .withReadOnly(true)
        .build();
  }

  /** The settings of the PE container: TLS and its directory, or none. */
  public static List<EnvVar> env(boolean on) {
    if (!on) {
      return List.of(new EnvVar(SECURITY_TYPE_ENV, "none", null));
    }
    return List.of(
        new EnvVar(SECURITY_TYPE_ENV, SECURITY_TYPE, null),
        new EnvVar(DIRECTORY_ENV, DIRECTORY, null));
  }

  /*
   * The jobs.
   */

  /** The annotation of the job's secret, for the launcher's updates of the job. */
  public Map<String, String> annotations(Job job) {
    var e = known(job);
    return e.map(x -> Map.of(SECRET_ANNOTATION, x.getSecretName())).orElse(Map.of());
  }

  private Optional<Entry> known(Job job) {
    return known(job.getMetadata().getName(), job.getMetadata().getUid());
  }

  private Optional<Entry> known(String name, String uid) {
    var e = entries.get(name);
    return e != null && e.getJobUid().equals(uid) ? Optional.of(e) : Optional.empty();
  }

  /** The stamp the job's PE pods must have: "off", its secret's, or UNKNOWN_STAMP. */
  public String stamp(Job job) {
    if (!enabled()) {
      return OFF_STAMP;
    }
    return current(job).map(Entry::getStamp).orElse(UNKNOWN_STAMP);
  }

  /** The job's secret, with data-plane TLS on: known, read or issued now; empty if it cannot be. */
  public Optional<Entry> current(Job job) {
    return current(job, job.getSpec() == null ? null : job.getSpec().getId());
  }

  public Optional<Entry> current(Job job, BigInteger jobId) {
    if (!enabled() || jobId == null || job.getMetadata().getUid() == null) {
      return Optional.empty();
    }
    var name = job.getMetadata().getName();
    var uid = job.getMetadata().getUid();
    var e = known(name, uid);
    if (e.isPresent()) {
      return e;
    }
    if (isPending(name, uid)) {
      return Optional.empty();
    }
    try {
      return Optional.of(ensure(job, jobId));
    } catch (IllegalStateException | KubernetesClientException | GeneralSecurityException ex) {
      failed(name, uid, job, ex);
      return Optional.empty();
    }
  }

  /** Whether the job's secret could not be had yet (it is tried again). */
  public boolean isPending(String name, String uid) {
    synchronized (pendingLock) {
      var p = pending.get(name);
      return p != null && p.uid.equals(uid);
    }
  }

  /**
   * The job's secret: read from the secret its annotation names, if it is one of this job's, or
   * issued.
   */
  public synchronized Entry ensure(Job job, BigInteger jobId) throws GeneralSecurityException {
    var e = known(job);
    if (e.isPresent()) {
      return e.get();
    }
    var read = read(job, jobId, false);
    if (read.isPresent()) {
      return read.get();
    }
    return issue(job, jobId);
  }

  /*
   * The entry of the secret that the job's annotation names, if it is a secret of this job: its
   * type, its svc label, and a controller owner reference with the job's UID. Registered.
   */
  private Optional<Entry> read(Job job, BigInteger jobId, boolean deleted) {
    var jobName = job.getMetadata().getName();
    var jobUid = Objects.requireNonNull(job.getMetadata().getUid(), "the job has no UID");
    var annotations = job.getMetadata().getAnnotations();
    var name = annotations == null ? null : annotations.get(SECRET_ANNOTATION);
    if (name == null) {
      return Optional.empty();
    }
    if (!OWN_SECRET_NAME.matcher(name).matches()) {
      LOGGER.warn(
          "Job {}: its annotation {} names no data-plane TLS secret: ignored",
          jobName,
          SECRET_ANNOTATION);
      return Optional.empty();
    }
    var secret = client.secrets().inNamespace(ns).withName(name).get();
    if (secret == null) {
      LOGGER.info("Job {}: its data-plane TLS secret {} is gone", jobName, name);
      return Optional.empty();
    }
    if (!deleted && secret.getMetadata().getDeletionTimestamp() != null) {
      LOGGER.info("Job {}: its data-plane TLS secret {} is being deleted", jobName, name);
      return Optional.empty();
    }
    var why = notTheJobs(secret, jobUid);
    if (why.isPresent()) {
      LOGGER.warn(
          "Job {}: the secret {} that its annotation names is not its data-plane TLS secret ({}):"
              + " ignored",
          jobName,
          name,
          why.get());
      return Optional.empty();
    }
    var entry = new Entry(jobName, jobUid, jobId, name, secret.getMetadata().getUid());
    parse(entry, secret);
    entries.put(jobName, entry);
    LOGGER.debug("Job {}: read its data-plane TLS secret {}", jobName, name);
    return Optional.of(entry);
  }

  private static Optional<String> notTheJobs(Secret secret, String jobUid) {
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
    return owned ? Optional.empty() : Optional.of("owner");
  }

  private static byte[] data(Secret secret, String key) {
    var data = secret.getData();
    var value = data == null ? null : data.get(key);
    return value == null ? null : Base64.getDecoder().decode(value.strip());
  }

  /* What the secret has: the certificate, whether the key is its, the CAs. */
  private static void parse(Entry entry, Secret secret) {
    entry.certificate = null;
    entry.keyMatches = false;
    entry.trusted = List.of();
    entry.trustedCertificates = List.of();
    try {
      var cert = data(secret, CERT_KEY);
      var key = data(secret, KEY_KEY);
      var cas = data(secret, CA_KEY);
      if (cert != null) {
        entry.certificate = Pem.certificates(cert).get(0);
      }
      if (cert != null && key != null) {
        entry.keyMatches = DataPlaneCertificates.matches(entry.certificate, Pem.privateKey(key));
      }
      if (cas != null) {
        entry.trustedCertificates = List.copyOf(Pem.certificates(cas));
        entry.trusted =
            entry.trustedCertificates.stream()
                .map(CaBundle::fingerprint)
                .collect(Collectors.toUnmodifiableList());
      }
    } catch (GeneralSecurityException | IllegalArgumentException e) {
      LOGGER.warn(
          "Job {}: its data-plane TLS secret {} cannot be read ({}): it is issued again",
          entry.jobName,
          entry.secretName,
          e.getMessage());
    }
  }

  /*
   * Issue the job's secret: a new secret of a name no one could guess (another one if it is
   * taken), owned by the job, registered, and recorded in the job's annotation.
   */
  private Entry issue(Job job, BigInteger jobId) throws GeneralSecurityException {
    var jobName = job.getMetadata().getName();
    var jobUid = job.getMetadata().getUid();
    var current = ca(true);
    var data = contents(current, null, jobId, jobName, jobUid);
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
              .withData(data)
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
    var entry = new Entry(jobName, jobUid, jobId, name, created.getMetadata().getUid());
    parse(entry, created);
    entries.put(jobName, entry);
    LOGGER.info(
        "Job {}: issued its data-plane TLS certificate ({}, valid until {}), in the secret {}",
        jobName,
        DataPlaneCertificates.jobUri(ns, jobId, jobName, jobUid),
        entry.certificate == null ? "?" : entry.certificate.getNotAfter().toInstant(),
        name);
    annotate(job, name);
    return entry;
  }

  /*
   * The data of a job's secret: its certificate and key (those it has if they are good still,
   * otherwise new ones of the current CA), and the CAs to trust.
   */
  private Map<String, String> contents(
      Ca current, Secret existing, BigInteger jobId, String jobName, String jobUid)
      throws GeneralSecurityException {
    var now = now();
    var data = new LinkedHashMap<String, String>();
    if (existing != null && existing.getData() != null) {
      var cert = existing.getData().get(CERT_KEY);
      var key = existing.getData().get(KEY_KEY);
      if (cert != null && key != null) {
        data.put(CERT_KEY, cert);
        data.put(KEY_KEY, key);
      }
    }
    if (data.isEmpty() || !certificateIsGood(current, existing, jobId, now)) {
      var issued =
          DataPlaneCertificates.newJobCertificate(
              issuer(current, now), ns, jobId, jobName, jobUid, env.getDataTlsCertDuration(), now);
      data.put(CERT_KEY, encode(DataPlaneCertificates.pem(List.of(issued.getCertificate()))));
      data.put(KEY_KEY, encode(DataPlaneCertificates.pem(issued.getKey())));
    }
    data.put(CA_KEY, encode(DataPlaneCertificates.pem(trusted(current, now))));
    return data;
  }

  private static String encode(String pem) {
    return Base64.getEncoder().encodeToString(pem.getBytes(StandardCharsets.US_ASCII));
  }

  /* The CAs to trust now: the current one, and the previous one during the overlap. */
  private static List<X509Certificate> trusted(Ca current, Instant now) {
    var result = new ArrayList<X509Certificate>();
    result.add(current.certificate());
    if (now.isBefore(current.previousUntil)) {
      for (var p : current.previous) {
        if (p.getNotAfter().toInstant().isAfter(now)
            && !CaBundle.fingerprint(p).equals(CaBundle.fingerprint(current.certificate()))) {
          result.add(p);
        }
      }
    }
    return result;
  }

  /*
   * Whether the certificate of the secret can stay: its key is its, it names the job, it expires
   * after renewBefore, and it is of the current CA, or of the previous one while the switch delay
   * runs.
   */
  private boolean certificateIsGood(Ca current, Secret secret, BigInteger jobId, Instant now) {
    if (secret == null) {
      return false;
    }
    var probe = new Entry("", "", jobId, "", "");
    parse(probe, secret);
    return certificateIsGood(current, probe, now);
  }

  private boolean certificateIsGood(Ca current, Entry e, Instant now) {
    var cert = e.certificate;
    if (cert == null || !e.keyMatches) {
      return false;
    }
    if (!DataPlaneCertificates.jobIdOf(cert, ns).map(e.jobId::equals).orElse(false)) {
      return false;
    }
    if (!cert.getNotAfter().toInstant().isAfter(now.plus(renewBefore()))) {
      return false;
    }
    if (DataPlaneCertificates.issuedBy(cert, current.certificate())) {
      return true;
    }
    return switching(current, now)
        && current.previous.stream().anyMatch(p -> DataPlaneCertificates.issuedBy(cert, p));
  }

  /* Whether the job's secret is as it should be now. */
  private boolean upToDate(Ca current, Entry e, Instant now) {
    if (!certificateIsGood(current, e, now)) {
      return false;
    }
    var wanted =
        trusted(current, now).stream()
            .map(CaBundle::fingerprint)
            .collect(Collectors.toUnmodifiableList());
    return wanted.equals(e.trusted);
  }

  /*
   * Record the name of the secret in the job's annotation: a JSON patch of that key only, the
   * job's UID tested (as JobTokens). Best effort: without it, a controller that starts gives the
   * job another secret (and launches its PEs again); the launcher's updates of the job write it
   * too.
   */
  private void annotate(Job job, String name) {
    var key = SECRET_ANNOTATION.replace("~", "~0").replace("/", "~1");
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
                  Map.of(SECRET_ANNOTATION, name)));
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
          "Job {}: cannot record its data-plane TLS secret in its annotation {}: {}",
          job.getMetadata().getName(),
          SECRET_ANNOTATION,
          e.getMessage());
    }
  }

  /*
   * The CA.
   */

  /*
   * The CA, from its secret (read again if it changed), made if it has none and `create`.
   *
   * @throws IllegalStateException if the secret is not a CA's, or create and it cannot be made
   */
  private synchronized Ca ca(boolean create) throws GeneralSecurityException {
    if (ca != null) {
      return ca;
    }
    var name = env.getDataTlsCaSecret();
    var secret = client.secrets().inNamespace(ns).withName(name).get();
    if (secret != null) {
      ca = parseCa(secret);
      LOGGER.info(
          "The data-plane CA ({}) is valid until {}",
          ca.certificate().getSubjectX500Principal().getName(),
          ca.certificate().getNotAfter().toInstant());
      return ca;
    }
    if (!create) {
      throw new IllegalStateException("the data-plane CA's secret " + name + " does not exist");
    }
    ca = createCa(name, trustedByJobs(), null, null);
    return ca;
  }

  private Ca parseCa(Secret secret) throws GeneralSecurityException {
    var name = secret.getMetadata().getName();
    if (!CA_SECRET_TYPE.equals(secret.getType())) {
      throw new IllegalStateException(
          "the secret "
              + name
              + " is not a data-plane CA's (its type is "
              + secret.getType()
              + ", not "
              + CA_SECRET_TYPE
              + "): delete it or name another one");
    }
    var cert = data(secret, CA_KEY);
    var key = data(secret, CA_PRIVATE_KEY);
    if (cert == null || key == null) {
      throw new IllegalStateException("the data-plane CA's secret " + name + " is incomplete");
    }
    var certificate = Pem.certificates(cert).get(0);
    var privateKey = Pem.privateKey(key);
    if (!DataPlaneCertificates.matches(certificate, privateKey)) {
      throw new IllegalStateException(
          "the key of the data-plane CA's secret " + name + " is not its certificate's");
    }
    var previousPem = data(secret, PREVIOUS_KEY);
    List<X509Certificate> previous =
        previousPem == null ? List.of() : Pem.certificates(previousPem);
    var annotations = secret.getMetadata().getAnnotations();
    var since = seconds(annotations, CA_SINCE_ANNOTATION).orElse(Instant.EPOCH);
    var until = seconds(annotations, PREVIOUS_UNTIL_ANNOTATION).orElse(Instant.EPOCH);
    DataPlaneCertificates.Issued previousIssuer = null;
    var previousKey = data(secret, PREVIOUS_PRIVATE_KEY);
    if (previousKey != null && !previous.isEmpty()) {
      var k = Pem.privateKey(previousKey);
      for (var p : previous) {
        if (DataPlaneCertificates.matches(p, k)) {
          previousIssuer = new DataPlaneCertificates.Issued(p, k);
          break;
        }
      }
    }
    return new Ca(
        new DataPlaneCertificates.Issued(certificate, privateKey),
        since,
        previous,
        until,
        previousIssuer,
        secret.getMetadata().getResourceVersion());
  }

  private static Optional<Instant> seconds(Map<String, String> annotations, String key) {
    if (annotations == null || annotations.get(key) == null) {
      return Optional.empty();
    }
    try {
      return Optional.of(Instant.ofEpochSecond(Long.parseLong(annotations.get(key).trim())));
    } catch (NumberFormatException e) {
      return Optional.empty();
    }
  }

  /*
   * A new CA, in a new secret (or in place of the one of resourceVersion `replacing`): the
   * previous CAs trusted for the switch delay and the overlap.
   */
  private Ca createCa(
      String name,
      List<X509Certificate> previous,
      DataPlaneCertificates.Issued previousIssuer,
      Secret replacing)
      throws GeneralSecurityException {
    var now = now();
    var issued = DataPlaneCertificates.newCa(ns, env.getDataTlsCaDuration(), now);
    var until = now.plus(env.getDataTlsSwitchDelay()).plus(env.getDataTlsCaOverlap());
    var data = new LinkedHashMap<String, String>();
    data.put(CA_KEY, encode(DataPlaneCertificates.pem(List.of(issued.getCertificate()))));
    data.put(CA_PRIVATE_KEY, encode(DataPlaneCertificates.pem(issued.getKey())));
    if (!previous.isEmpty()) {
      data.put(PREVIOUS_KEY, encode(DataPlaneCertificates.pem(previous)));
    }
    if (previousIssuer != null && env.getDataTlsSwitchDelay().compareTo(Duration.ZERO) > 0) {
      data.put(PREVIOUS_PRIVATE_KEY, encode(DataPlaneCertificates.pem(previousIssuer.getKey())));
    } else {
      previousIssuer = null;
    }
    var meta =
        new ObjectMetaBuilder()
            .withName(name)
            .withNamespace(ns)
            .addToLabels(STREAMS_APP_LABEL_KEY, STREAMS_APP_LABEL_VALUE)
            .addToLabels(STREAMS_SVC_LABEL_KEY, "data-tls-ca")
            .addToLabels(ProtectedSecrets.PART_OF_LABEL, ProtectedSecrets.PART_OF_VALUE)
            .addToAnnotations(CA_SINCE_ANNOTATION, Long.toString(now.getEpochSecond()))
            .addToAnnotations(PREVIOUS_UNTIL_ANNOTATION, Long.toString(until.getEpochSecond()));
    if (replacing != null) {
      meta.withResourceVersion(replacing.getMetadata().getResourceVersion());
    }
    var secret =
        new SecretBuilder()
            .withMetadata(meta.build())
            .withType(CA_SECRET_TYPE)
            .withData(data)
            .build();
    Secret written;
    try {
      written =
          replacing == null
              ? client.secrets().inNamespace(ns).resource(secret).create()
              : client.secrets().inNamespace(ns).resource(secret).update();
    } catch (KubernetesClientException e) {
      if (e.getCode() == HttpURLConnection.HTTP_CONFLICT) {
        /* Another writer was first: take what it wrote. */
        var current = client.secrets().inNamespace(ns).withName(name).get();
        if (current != null) {
          return parseCa(current);
        }
      }
      throw e;
    }
    LOGGER.info(
        "Made a new data-plane CA ({}), valid until {}, in the secret {}{}",
        issued.getCertificate().getSubjectX500Principal().getName(),
        issued.getCertificate().getNotAfter().toInstant(),
        name,
        previous.isEmpty()
            ? ""
            : "; the previous CA stays trusted until "
                + until
                + ", the jobs' certificates are"
                + " issued again by the new one after "
                + env.getDataTlsSwitchDelay().toSeconds()
                + " s");
    return new Ca(
        issued, now, previous, until, previousIssuer, written.getMetadata().getResourceVersion());
  }

  /*
   * The CAs that the jobs' secrets trust, not expired: kept trusted for a while when the CA's
   * secret is gone and no controller knows the CA it had.
   */
  private List<X509Certificate> trustedByJobs() {
    var now = now();
    var result = new LinkedHashMap<String, X509Certificate>();
    for (var e : entries.values()) {
      for (var c : e.trustedCertificates) {
        if (c.getNotAfter().toInstant().isAfter(now)) {
          result.putIfAbsent(CaBundle.fingerprint(c), c);
        }
      }
    }
    return List.copyOf(result.values());
  }

  /*
   * Check the CA: read again if its secret changed, made again (the previous one trusted for a
   * while) if its secret is gone or it would expire before a certificate it issues now.
   */
  private synchronized void maintainCa() throws GeneralSecurityException {
    var name = env.getDataTlsCaSecret();
    var secret = client.secrets().inNamespace(ns).withName(name).get();
    var now = now();
    if (secret == null) {
      var previous = new ArrayList<X509Certificate>();
      DataPlaneCertificates.Issued previousIssuer = null;
      if (ca != null) {
        previous.add(ca.certificate());
        previous.addAll(ca.previous);
        previousIssuer = ca.issued;
        LOGGER.warn("The data-plane CA's secret {} is gone: making a new CA", name);
      } else if (entries.isEmpty()) {
        return;
      } else {
        previous.addAll(trustedByJobs());
        LOGGER.warn(
            "The data-plane CA's secret {} is gone: making a new CA; the jobs' CAs stay trusted"
                + " for a while",
            name);
      }
      ca = createCa(name, previous, previousIssuer, null);
      return;
    }
    if (ca == null
        || !Objects.equals(ca.resourceVersion, secret.getMetadata().getResourceVersion())) {
      ca = parseCa(secret);
    }
    var latest =
        now.plus(env.getDataTlsCertDuration())
            .plus(env.getDataTlsSwitchDelay())
            .plus(renewBefore());
    if (ca.certificate().getNotAfter().toInstant().isBefore(latest)) {
      LOGGER.info(
          "The data-plane CA expires at {}, before a certificate it would issue now: making a new"
              + " CA",
          ca.certificate().getNotAfter().toInstant());
      var previous = new ArrayList<X509Certificate>();
      previous.add(ca.certificate());
      ca = createCa(name, previous, ca.issued, secret);
      return;
    }
    /* The switch delay has passed: the previous CA's key leaves the secret. */
    if (ca.previousIssuer != null && !switching(ca, now)) {
      secret.getData().remove(PREVIOUS_PRIVATE_KEY);
      var updated = client.secrets().inNamespace(ns).resource(secret).update();
      ca = parseCa(updated);
      LOGGER.info("The data-plane CA's secret {} no longer has the previous CA's key", name);
    }
  }

  /* Whether the switch delay of the CA runs: the jobs' certificates are of the previous CA. */
  private boolean switching(Ca current, Instant now) {
    return now.isBefore(current.since.plus(env.getDataTlsSwitchDelay()))
        && now.isBefore(current.previousUntil);
  }

  /* Who issues a job's certificate now: the previous CA during the switch delay, if it can. */
  private DataPlaneCertificates.Issued issuer(Ca current, Instant now) {
    var p = current.previousIssuer;
    if (p != null
        && switching(current, now)
        && p.getCertificate().getNotAfter().toInstant().isAfter(now.plus(renewBefore()))) {
      return p;
    }
    return current.issued;
  }

  /*
   * Maintenance: the CA, the secrets of the jobs that waited, renewals and the CAs of the jobs'
   * secrets, the listener of the jobs that waited.
   */

  /** Start maintaining: once the REST API serves (no secret is created before). */
  public void start() {
    if (started) {
      return;
    }
    started = true;
    try {
      executor.scheduleWithFixedDelay(
          this::maintainSafely, 0, maintainPeriod.toMillis(), TimeUnit.MILLISECONDS);
    } catch (java.util.concurrent.RejectedExecutionException ignored) {
      /* Closed. */
    }
  }

  public void close() {
    executor.shutdownNow();
  }

  private void maintainSafely() {
    try {
      maintain();
    } catch (RuntimeException e) {
      LOGGER.warn("Data-plane TLS: maintenance failed: {}", e.getMessage());
    }
  }

  /** One round of maintenance (also called by the tests). */
  public void maintain() {
    if (!enabled()) {
      return;
    }
    try {
      maintainCa();
      if (caFailure != null) {
        LOGGER.info("Data-plane TLS: the CA is available again");
      }
      caFailure = null;
    } catch (IllegalStateException | KubernetesClientException | GeneralSecurityException e) {
      var why = e.getMessage();
      if (!why.equals(caFailure)) {
        LOGGER.error("Data-plane TLS: cannot have the CA: {}", why);
      }
      caFailure = why;
    }
    retryPending();
    for (var e : List.copyOf(entries.values())) {
      renew(e);
    }
    deliverReady();
  }

  /* Bring a job's secret up to date, if it is not. */
  private void renew(Entry e) {
    Ca current;
    synchronized (this) {
      current = ca;
    }
    if (current == null) {
      return;
    }
    var now = now();
    if (upToDate(current, e, now)) {
      return;
    }
    synchronized (this) {
      if (entries.get(e.jobName) != e) {
        return;
      }
      try {
        var secret = client.secrets().inNamespace(ns).withName(e.secretName).get();
        if (secret == null
            || !e.secretUid.equals(secret.getMetadata().getUid())
            || secret.getMetadata().getDeletionTimestamp() != null) {
          /* Gone (the job is deleted, or someone deleted it): the job gets another one. */
          entries.remove(e.jobName, e);
          LOGGER.info("Job {}: its data-plane TLS secret {} is gone", e.jobName, e.secretName);
          return;
        }
        parse(e, secret);
        if (upToDate(current, e, now)) {
          return;
        }
        var renewing = !certificateIsGood(current, e, now);
        secret.setData(contents(current, secret, e.jobId, e.jobName, e.jobUid));
        var updated = client.secrets().inNamespace(ns).resource(secret).update();
        parse(e, updated);
        e.failure = null;
        e.failures = 0;
        LOGGER.info(
            "Job {}: {} in its data-plane TLS secret {}{}",
            e.jobName,
            renewing ? "issued its certificate again" : "updated the CAs to trust",
            e.secretName,
            e.certificate == null
                ? ""
                : " (valid until " + e.certificate.getNotAfter().toInstant() + ")");
      } catch (KubernetesClientException | GeneralSecurityException | IllegalStateException ex) {
        e.failures += 1;
        var why = ex.getMessage();
        LOGGER.warn("Job {}: cannot update its data-plane TLS secret: {}", e.jobName, why);
        if (e.failures >= REPORT_AFTER && !why.equals(e.failure)) {
          e.failure = why;
          report(
              e.jobName,
              e.jobUid,
              null,
              "Cannot renew the job's data-plane TLS certificate: "
                  + why
                  + ". Its PEs keep the certificate they have; trying again.");
        }
      }
    }
  }

  /*
   * A job whose secret cannot be had: report it (a Warning event, at once when the API server
   * refused for good, after REPORT_AFTER attempts otherwise), and try again later.
   */
  private void failed(String name, String uid, Job job, Exception e) {
    var reason = reasonOf(e);
    boolean report;
    Duration delay;
    synchronized (pendingLock) {
      var p = pending.get(name);
      if (p == null || !p.uid.equals(uid)) {
        p = new Pending(uid, retryFirst, now());
        pending.put(name, p);
      }
      p.attempts += 1;
      report = (lasting(e) || p.attempts >= REPORT_AFTER) && !reason.equals(p.reported);
      if (report) {
        p.reported = reason;
      }
      delay = p.delay;
      p.next = now().plus(delay);
      p.delay = min(p.delay.multipliedBy(2), RETRY_MAX);
    }
    var message =
        "Cannot have the job's data-plane TLS certificate: "
            + reason
            + ". Its new PEs wait for it; trying again in "
            + delay.toSeconds()
            + " s.";
    if (lasting(e)) {
      LOGGER.error("Job {}: {}", name, message);
    } else {
      LOGGER.warn("Job {}: {}", name, message);
    }
    if (report) {
      report(name, uid, job, message);
    }
  }

  private void report(String name, String uid, Job job, String message) {
    try {
      var target = job;
      if (target == null) {
        target = client.resources(Job.class, JobList.class).inNamespace(ns).withName(name).get();
      }
      if (target == null || !uid.equals(target.getMetadata().getUid())) {
        return;
      }
      EventUtils.sendEvent(
          client,
          COMPONENT_NAME,
          ns,
          target,
          ICustomResourceEvents.JOB_DATA_TLS_FAILURE,
          "Warning",
          message);
    } catch (RuntimeException ex) {
      LOGGER.warn("Job {}: cannot report it: {}", name, ex.getMessage());
    }
  }

  private static Duration min(Duration a, Duration b) {
    return a.compareTo(b) <= 0 ? a : b;
  }

  /* Whether the API server refused for good (4xx but 409 and 429), or the CA is not usable. */
  private static boolean lasting(Exception e) {
    if (e instanceof KubernetesClientException) {
      var code = ((KubernetesClientException) e).getCode();
      return code >= 400 && code < 500 && code != 409 && code != 429;
    }
    return e instanceof IllegalStateException;
  }

  private static String reasonOf(Exception e) {
    if (e instanceof KubernetesClientException) {
      var k = (KubernetesClientException) e;
      var status = k.getStatus();
      var what =
          status != null && status.getMessage() != null ? status.getMessage() : k.getMessage();
      return "the API server answered " + k.getCode() + " (" + what + ")";
    }
    return e.getMessage();
  }

  /* Try again the jobs whose secret could not be had, whose time has come. */
  private void retryPending() {
    Map<String, String> due = new HashMap<>();
    var now = now();
    synchronized (pendingLock) {
      pending.forEach(
          (name, p) -> {
            if (!p.next.isAfter(now)) {
              due.put(name, p.uid);
            }
          });
    }
    due.forEach(this::retry);
  }

  private void retry(String name, String uid) {
    Job job;
    try {
      job = client.resources(Job.class, JobList.class).inNamespace(ns).withName(name).get();
    } catch (KubernetesClientException e) {
      failed(name, uid, null, e);
      return;
    }
    if (job == null
        || !uid.equals(job.getMetadata().getUid())
        || job.getMetadata().getDeletionTimestamp() != null
        || job.getSpec() == null
        || job.getSpec().getId() == null) {
      removePending(name, uid);
      return;
    }
    try {
      ensure(job, job.getSpec().getId());
    } catch (IllegalStateException | KubernetesClientException | GeneralSecurityException e) {
      failed(name, uid, job, e);
      return;
    }
    removePending(name, uid);
    LOGGER.info("Job {}: it has its data-plane TLS certificate now", name);
    try {
      EventUtils.sendEvent(
          client,
          COMPONENT_NAME,
          ns,
          job,
          ICustomResourceEvents.JOB_DATA_TLS_ISSUED,
          "Normal",
          "The job has its data-plane TLS certificate: its PEs that waited get their pod, and the"
              + " others are launched again with it");
    } catch (RuntimeException ex) {
      LOGGER.warn("Job {}: cannot report it: {}", name, ex.getMessage());
    }
    synchronized (pendingLock) {
      ready.put(name, new Pending(uid, retryFirst, now()));
    }
  }

  private void removePending(String name, String uid) {
    synchronized (pendingLock) {
      var p = pending.get(name);
      if (p != null && p.uid.equals(uid)) {
        pending.remove(name);
      }
    }
  }

  /* Call the listener for the jobs that have their secret now; again later if it fails. */
  private void deliverReady() {
    Map<String, Pending> due = new HashMap<>();
    var now = now();
    synchronized (pendingLock) {
      ready.forEach(
          (name, p) -> {
            if (!p.next.isAfter(now)) {
              due.put(name, p);
            }
          });
    }
    due.forEach(
        (name, p) -> {
          try {
            onReady.accept(name, p.uid);
            synchronized (pendingLock) {
              ready.remove(name, p);
            }
          } catch (RuntimeException e) {
            LOGGER.warn(
                "Job {}: it has its data-plane TLS certificate, but its PEs cannot all get it yet:"
                    + " {}",
                name,
                e.getMessage());
            synchronized (pendingLock) {
              p.attempts += 1;
              p.next = now().plus(p.delay);
              p.delay = min(p.delay.multipliedBy(2), RETRY_MAX);
            }
          }
        });
  }

  /*
   * Start and deletion.
   */

  /**
   * Read the secrets of the jobs that an earlier controller launched (they have an ID), and the CA:
   * when the controller starts, before it serves its API. It creates no secret: a running job
   * without one waits for it (its new PEs wait for their pod) and gets it once the API serves
   * (start()). Throws KubernetesClientException if the API server cannot list the jobs.
   */
  public synchronized void load() {
    if (loaded) {
      return;
    }
    var jobs = client.resources(Job.class, JobList.class).inNamespace(ns).list().getItems();
    int read = 0;
    int missing = 0;
    for (var job : jobs) {
      if (job.getSpec() == null || job.getSpec().getId() == null) {
        continue;
      }
      var name = job.getMetadata().getName();
      var uid = job.getMetadata().getUid();
      var deleted = job.getMetadata().getDeletionTimestamp() != null;
      try {
        if (read(job, job.getSpec().getId(), deleted).isPresent()) {
          read += 1;
        } else if (enabled() && !deleted) {
          synchronized (pendingLock) {
            pending.put(name, new Pending(uid, retryFirst, Instant.EPOCH));
          }
          missing += 1;
        }
      } catch (IllegalStateException | KubernetesClientException e) {
        if (!deleted && enabled()) {
          synchronized (pendingLock) {
            pending.put(name, new Pending(uid, retryFirst, Instant.EPOCH));
          }
          missing += 1;
        }
      }
    }
    if (enabled()) {
      try {
        ca(false);
      } catch (IllegalStateException | KubernetesClientException | GeneralSecurityException e) {
        LOGGER.info("Data-plane TLS: no CA yet ({})", e.getMessage());
      }
    }
    loaded = true;
    LOGGER.info(
        "Data-plane TLS {}: {} jobs' secrets read, {} to issue once the API serves",
        enabled() ? "on" : "off",
        read,
        missing);
  }

  /** A deleted job: its secret goes with it (garbage collector). */
  public void forget(Job job) {
    var name = job.getMetadata().getName();
    var uid = job.getMetadata().getUid();
    var e = entries.get(name);
    if (e != null && e.getJobUid().equals(uid)) {
      entries.remove(name, e);
    }
    removePending(name, uid);
    synchronized (pendingLock) {
      var r = ready.get(name);
      if (r != null && r.uid.equals(uid)) {
        ready.remove(name);
      }
    }
  }

  /** Forget everything (tests: between controllers). */
  public synchronized void clear() {
    entries.clear();
    synchronized (pendingLock) {
      pending.clear();
      ready.clear();
    }
    ca = null;
  }
}
