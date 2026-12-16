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
import io.fabric8.kubernetes.api.model.ConfigMapBuilder;
import io.fabric8.kubernetes.api.model.EnvVar;
import io.fabric8.kubernetes.api.model.HasMetadata;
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
import io.fabric8.kubernetes.client.Watch;
import io.fabric8.kubernetes.client.Watcher;
import io.fabric8.kubernetes.client.WatcherException;
import io.fabric8.kubernetes.client.dsl.base.PatchContext;
import io.fabric8.kubernetes.client.dsl.base.PatchType;
import java.math.BigInteger;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.security.cert.X509CRL;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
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
 * ECDSA P-256, {@code caDuration}) when it starts with data-plane TLS on, and keeps it in the
 * secret that its settings name ({@link CommonEnvironment#getDataTlsCaSecret}, of type {@link
 * #CA_SECRET_TYPE}): no pod mounts it, the controller reads it through the API. Whoever may write
 * the namespace's secrets controls the data plane anyway (they may write the jobs' secrets too);
 * still, the controller trusts the CA's secret only as far as it can check it:
 *
 * <ul>
 *   <li>at start, it decides with the jobs' secrets as it reads them (if the CA's secret cannot be
 *       read then, it is read again, and decided later with the same secrets): a CA that the secret
 *       has is kept only if every job's secret trusts it already, and so are its previous CAs
 *       (those every job trusts, unexpired, within their overlap; the annotations count no further
 *       than they can be true). Otherwise it is replaced with a new one (a Warning event {@code
 *       DataTlsCaReplaced} on the secret), and the CAs that every job trusts stay trusted for the
 *       overlap. With no job's secret, nothing tells an earlier controller's CA from another one: a
 *       new one (a Normal event {@code DataTlsCaReplaced}). A secret of that name of another type
 *       is never used: data-plane TLS waits until it is deleted (fail closed). A CA and job secrets
 *       forged together while the controller is stopped are not told apart;
 *   <li>while it runs, it keeps its CA in memory: a secret that changed to another CA is written
 *       back with the controller's (a Warning event {@code DataTlsCaRefused}), never propagated to
 *       the jobs; a deleted secret is a rotation (below); previous CAs whose overlap ended leave
 *       the secret.
 * </ul>
 *
 * <p><b>The jobs' certificates.</b> Each job gets a certificate of its own, in a secret that the
 * job owns (deleted with it), of an unguessable name ({@code <job>-data-tls-<10 random letters and
 * digits>}, so that no one can create it first) recorded in the job's annotation {@link
 * #SECRET_ANNOTATION}, of type {@link #SECRET_TYPE}, with the labels app=streams, svc=data-tls, the
 * job's name and UID and the chart's part-of label. It holds {@code tls.crt} (the job's
 * certificate: the URI {@code urn:osstreams:<namespace>:job:<ID>:<name>:<UID>}), {@code tls.key}
 * and {@code ca.crt} (the CAs to trust). The controller uses a secret that the annotation names
 * only if it is of that type, with that label and owned by the job (a controller owner reference
 * with its UID), and only once its contents are checked: a certificate of the CA that names the job
 * and whose key the secret has, and the CAs to trust, no other; it writes good contents into a
 * secret that has others (a Warning event {@code DataTlsRepaired}). The controller watches the data
 * plane's secrets (two watches: by the jobs' secrets' type, and the CA's by its name): a job's
 * secret that changes, is deleted or replaced is checked at once (a new one, or the one there
 * checked and repaired; one check queued per job), and until then it is not given to a new pod; the
 * PEs whose pod mounts another secret are launched again. Without the watches (they ended, or are
 * not allowed), the rounds (30 s) do the same. Only the job's PE pods mount it (the PE container,
 * at {@link #DIRECTORY}); no key is in a variable, an argument, a resource other than the secret,
 * an event or a log.
 *
 * <p><b>Renewal and rotation, in place.</b> The controller updates a job's secret, never replaces
 * it: the kubelet updates the PEs' files, and the runtime reads them again for new connections
 * (connections already made keep their session), so no PE is launched again. A certificate is
 * issued again once it expires within {@code renewBefore}, or when it is not of the current CA, or
 * does not name the job. A new CA (its secret deleted, or it would expire before a certificate it
 * issues now) is in {@code ca.crt} of every job at once; the certificates of the jobs are issued by
 * it only once the switch delay has passed (by then the kubelet has updated every PE's files: until
 * then a certificate of the previous CA stays, even one due for renewal, and the previous CA's key
 * is never used again), and the previous CA leaves {@code ca.crt} once the overlap has passed too.
 * A rotation keeps as previous only CAs that have not expired and are within their overlap.
 *
 * <p><b>Revocation.</b> The controller keeps a CRL of its CA (DataPlaneCertificates.newCrl, valid
 * {@code crlDuration}, signed again when it changes and once a quarter of it has passed) and
 * publishes it in the config map {@link CommonEnvironment#getDataTlsCrlConfigMap}, which every PE
 * container mounts ({@link #CRL_DIRECTORY}): the runtime refuses a peer whose certificate it lists,
 * makes no connection without a valid CRL, and closes the connections whose peer a new CRL lists.
 * It lists a deleted job's certificates at once (also a job being deleted, whose secret goes
 * first), and every certificate a job held that the controller replaced (a renewal, a repair, a
 * secret deleted) once the switch delay has passed, until they expire (DataPlaneRevocations, kept
 * in the CA's secret: a job deleted while no controller ran is revoked by the next). A CRL is
 * published only once the CA's secret has what it lists and its number (a controller that starts
 * never goes back on it; it also takes what the CRLs published list). A previous CA's key is not
 * kept: at a rotation, the CA replaced signs its last CRL (valid while it stays trusted), published
 * with the new CA's; a previous CA without one is no longer trusted.
 *
 * <p><b>Rotations.</b> A new CA (its secret deleted, a new value of the chart's caRotation, the CA
 * expiring) is vouched for by the CA it replaces (DataPlaneCertificates.vouch, kept in the CA's
 * secret): a controller that starts while a rotation is not finished (a job's secret not given the
 * new CA yet) goes on with it instead of replacing the CA. A CA's secret held in its deletion by a
 * finalizer is reported (DataTlsCaDeletionHeld), and the controller renews with the CA it has.
 *
 * <p><b>Fail closed.</b> With data-plane TLS on, no PE pod is created without its job's secret: a
 * job whose secret cannot be had (the API server refuses or fails, a CA secret of another type) is
 * reported (a Warning event {@code DataTlsFailed}: at once when the API server refuses for good,
 * after a few attempts otherwise), its new PEs wait for their pod (PodStateMachine), and it is
 * tried again at the next rounds (after 5 s, then twice as late, at least every 5 min). Once it has
 * its secret ({@code DataTlsIssued}), the listener creates the pods that waited and launches again
 * the PEs of other settings. With data-plane TLS off, the PEs of a job that asked for the
 * transport's security (its {@code transportSecurityType}) get no pod (a Warning event {@code
 * DataTlsRequired}), rather than run in clear.
 *
 * <p><b>Stamps and the upgrade.</b> What a PE pod runs with is read from its spec (stampOf): "off",
 * "on:&lt;the name of the job's secret it mounts&gt;", or "legacy" (the transport security of
 * Streams). A controller whose setting differs (an upgrade that turned data-plane TLS on or off),
 * or a job whose secret is another, launches the PEs of another stamp again (JobRecovery). Until
 * then they keep running as they are; a PE with TLS and one without refuse each other's
 * connections, and the senders try again until both ends match.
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
  /** On a PE pod: its data-plane TLS, as stampOf reads it from its spec. */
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
  /** In the CA's secret: its key, and the previous CAs while they are trusted still. */
  public static final String CA_PRIVATE_KEY = "ca.key";

  public static final String PREVIOUS_KEY = "previous.crt";
  /* An earlier version kept the previous CA's key here: removed from the secret when it is seen. */
  public static final String PREVIOUS_PRIVATE_KEY = "previous.key";
  /**
   * On the CA's secret: since when its CA is (seconds), until when the previous ones are trusted.
   */
  public static final String CA_SINCE_ANNOTATION = "streams.ibm.com/data-tls-ca-since";

  public static final String PREVIOUS_UNTIL_ANNOTATION =
      "streams.ibm.com/data-tls-previous-ca-until";

  /**
   * In the CA's secret: the certificates of the current CA that the jobs hold, and those revoked
   * that have not expired (DataPlaneRevocations, gzipped JSON); the last CRL of each previous CA,
   * whose key is not kept; the statement by which the previous CA vouched for this one (a
   * rotation).
   */
  public static final String LEDGER_KEY = "ledger.json.gz";

  public static final String PREVIOUS_CRL_KEY = "previous.crl";
  public static final String ROTATION_KEY = "rotation.json";

  /** On the CA's secret: the chart's value (tls.dataPlane.caRotation) that made the CA. */
  public static final String ROTATION_ANNOTATION = "streams.ibm.com/data-tls-ca-rotation";

  /**
   * The CRLs of the data plane: in the config map that the controller publishes them in (a CRL is
   * public), which the PE container mounts at {@link #CRL_DIRECTORY}; {@link #CRL_ENV} names the
   * file.
   */
  public static final String CRL_KEY = "ca.crl";

  public static final String CRL_VOLUME = "data-tls-crl";
  public static final String CRL_DIRECTORY = "/etc/streams/data-tls-crl";
  public static final String CRL_ENV = "STREAMS_DATA_TLS_CRL";
  public static final String CRL_SVC_LABEL_VALUE = "data-tls-crl";
  /* The stamp of a pod with TLS whose PE container does not mount the CRLs (an earlier version). */
  private static final String NO_CRL_SUFFIX = ",no-crl";

  /** The PE container's files and settings. */
  public static final String VOLUME = "data-tls";

  public static final String DIRECTORY = "/etc/streams/data-tls";
  public static final String DIRECTORY_ENV = "STREAMS_DATA_TLS_DIR";
  public static final String SECURITY_TYPE_ENV = "STREAMS_TRANSPORT_SECURITY_TYPE";
  public static final String SECURITY_TYPE = "TLSv1.3";
  /* r--r--r--: the PE pods have no fsGroup; only the PE container mounts the volume. */
  private static final int READ_ONLY = 0444;

  /* The job config map's keys of the transport security of Streams (its key, in clear). */
  private static final List<String> LEGACY_CONFIG_MAP_KEYS =
      List.of("transport.key", "transport.cert");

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
  /* How often the controller reads the CA's secret at start before it decides later. */
  private static final int CA_READ_ATTEMPTS = 3;
  /** How often the controller checks the CA and the jobs' certificates. */
  private static final Duration MAINTAIN_PERIOD = Duration.ofSeconds(30);
  /* A certificate of the previous CA stays during the switch delay while it is valid this long. */
  private static final Duration MIN_REMAINING = Duration.ofMinutes(1);
  /* What an entry taken from a published CRL stays beyond certDuration and the switch delay. */
  private static final Duration ABSORBED_MARGIN = Duration.ofHours(1);
  /* The most a secret or a config map holds (etcd); warned of from half of it on. */
  static final int OBJECT_LIMIT = 1024 * 1024;

  /** What the controller knows of a job's secret. */
  public static final class Entry {
    private final String jobName;
    private final String jobUid;
    private final BigInteger jobId;
    private final String secretName;
    private volatile String secretUid;
    /* The job's certificate in the secret (null if it has none that can be read). */
    private volatile X509Certificate certificate;
    /* Whether its key is the certificate's. */
    private volatile boolean keyMatches;
    /* The SHA-256 fingerprints of ca.crt, and its certificates. */
    private volatile List<String> trusted = List.of();
    private volatile List<X509Certificate> trustedCertificates = List.of();
    /* The resource version of the secret as the controller last read or wrote it. */
    private volatile String resourceVersion;
    /*
     * Whether its contents were checked (and repaired) since that version: only a checked entry
     * is given to the pods (current()). The watch of the secrets clears it on a change.
     */
    private volatile boolean verified;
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

    /** The stamp of the pods that mount the secret. */
    public String getStamp() {
      return ON_STAMP_PREFIX + secretName;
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

  /* The statement by which the previous CA (its fingerprint) vouched for a CA: a rotation. */
  private static final class Rotation {
    final String signer;
    final byte[] statement;

    Rotation(String signer, byte[] statement) {
      this.signer = signer;
      this.statement = statement.clone();
    }
  }

  /* The CA, as its secret has it. */
  private static final class Ca {
    final DataPlaneCertificates.Issued issued;
    final Instant since;
    final List<X509Certificate> previous;
    final Instant previousUntil;
    final String resourceVersion;
    /* The last CRL of each previous CA, by its fingerprint: their keys are not kept. */
    final Map<String, X509CRL> previousCrls;
    /* How the previous CA vouched for this one, if it was made by a rotation. */
    final Rotation rotation;
    /* The chart's value of tls.dataPlane.caRotation that made it ("" if none). */
    final String rotationValue;

    Ca(
        DataPlaneCertificates.Issued issued,
        Instant since,
        List<X509Certificate> previous,
        Instant previousUntil,
        String resourceVersion,
        Map<String, X509CRL> previousCrls,
        Rotation rotation,
        String rotationValue) {
      this.issued = issued;
      this.since = since;
      this.previous = List.copyOf(previous);
      this.previousUntil = previousUntil;
      this.resourceVersion = resourceVersion;
      /* Only the CRLs of its previous CAs. */
      var crls = new LinkedHashMap<String, X509CRL>();
      for (var p : this.previous) {
        var crl = previousCrls.get(CaBundle.fingerprint(p));
        if (crl != null) {
          crls.put(CaBundle.fingerprint(p), crl);
        }
      }
      this.previousCrls = java.util.Collections.unmodifiableMap(crls);
      this.rotation = rotation;
      this.rotationValue = rotationValue == null ? "" : rotationValue;
    }

    X509Certificate certificate() {
      return issued.getCertificate();
    }

    Ca withResourceVersion(String version) {
      return new Ca(
          issued, since, previous, previousUntil, version, previousCrls, rotation, rotationValue);
    }

    Ca withPrevious(List<X509Certificate> kept) {
      return new Ca(
          issued, since, kept, previousUntil, null, previousCrls, rotation, rotationValue);
    }
  }

  private final KubernetesClient client;
  private final String ns;
  private final CommonEnvironment env;
  private final SecureRandom random = new SecureRandom();
  private final ScheduledExecutorService executor;
  /* Job name -> what the controller knows of its secret. */
  private final Map<String, Entry> entries = new ConcurrentHashMap<>();
  /*
   * Job name -> the lock of its secret: held while its secret is read, issued or written, never
   * while another job's is (a slow API server stalls that job's PEs only).
   */
  private final Map<String, Object> jobLocks = new ConcurrentHashMap<>();
  /* Guards pending and ready; never held while calling the API server. */
  private final Object pendingLock = new Object();
  private final Map<String, Pending> pending = new HashMap<>();
  /* Job name -> a job whose secret was issued or replaced: for the listener. */
  private final Map<String, Pending> ready = new HashMap<>();
  /* Guards the CA's secret: held while it is read or written. */
  private final Object caLock = new Object();
  /* Guards load(). */
  private final Object loadLock = new Object();
  private volatile Ca ca;
  /*
   * The jobs' secrets read at start, not checked yet because the CA could not be had then: what
   * a later start of the CA decides with (never as if no job had a secret).
   */
  private volatile List<Entry> unverifiedAtStart = List.of();
  /* The watch of the namespace's secrets: a change of a job's secret or the CA's is seen at once. */
  private volatile Watch watch;
  private volatile boolean closed;
  private final AtomicBoolean roundQueued = new AtomicBoolean();
  /* Tests: the next reads of the CA's secret fail as the API server's blips do. */
  private static final AtomicInteger FAIL_CA_READS = new AtomicInteger();
  private String caFailure;
  private String refusedCaVersion;
  /* Jobs reported as waiting for data-plane TLS (their UIDs). */
  private final Set<String> reportedRequired = ConcurrentHashMap.newKeySet();
  private boolean loaded;
  private volatile boolean started;
  private volatile Supplier<Instant> clock = Instant::now;
  private volatile Duration retryFirst = RETRY_FIRST;
  private volatile Duration maintainPeriod = MAINTAIN_PERIOD;
  private volatile BiConsumer<String, String> onReady = (name, uid) -> {};
  private volatile boolean renewBeforeWarned;
  private volatile boolean caDurationWarned;
  /*
   * Revocation: the certificates of the current CA that the jobs hold and those revoked (kept in
   * the CA's secret), the current CA's latest CRL, and what the config map of the CRLs had when
   * the controller last read or wrote it.
   */
  private final DataPlaneRevocations revocations = new DataPlaneRevocations();
  private volatile X509CRL crl;
  private volatile List<BigInteger> crlSerials = List.of();
  /*
   * The latest CRL whose revocations and number the CA's secret has (the ledger): the one
   * published. A CRL signed since is published once the ledger has it, never before (a controller
   * that starts must not go back on what the PEs read).
   */
  private volatile X509CRL durableCrl;
  /* Why the ledger could not be kept, as reported (a Warning, once per reason). */
  private volatile String ledgerFailure;
  /* The share of the size limit of the CA's secret and the CRLs' config map reported (quarters). */
  private volatile int reportedSize;
  private volatile String reportedSizeOf;
  private volatile String publishedCrls;
  /* Job names whose secret's check is queued (the watch): one at a time per job. */
  private final Set<String> checksQueued = ConcurrentHashMap.newKeySet();
  /* The watch of the CA's secret, by its name (the jobs' secrets: `watch`, by their type). */
  private volatile Watch caWatch;
  /* The CA's secret held in deletion (by a finalizer) that the controller reported: its UID. */
  private volatile String reportedHeld;
  /* Whether the CA's secret is held in its deletion: only its ledger is written meanwhile. */
  private volatile boolean caTerminating;
  private final AtomicBoolean revocationsQueued = new AtomicBoolean();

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

  /** Tests: the next `count` reads of the CA's secret fail (an API server that answers 503). */
  public static void failCaReads(int count) {
    FAIL_CA_READS.set(count);
  }

  private Secret readCaSecret(String name) {
    if (FAIL_CA_READS.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0) {
      throw new KubernetesClientException("the API server is not available (a test)", 503, null);
    }
    return client.secrets().inNamespace(ns).withName(name).get();
  }

  /* The jobs' secrets to decide on the CA with: the checked ones, and those read at start. */
  private List<Entry> startJobs() {
    var result = new LinkedHashMap<String, Entry>();
    for (var e : unverifiedAtStart) {
      result.put(e.jobName, e);
    }
    for (var e : entries.values()) {
      result.put(e.jobName, e);
    }
    return List.copyOf(result.values());
  }

  /**
   * Called with the name and UID of a job that has a secret now (it waited, or its secret was
   * replaced): create the pods that waited, launch again the PEs of other settings; called again
   * later if it throws.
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

  private Object lockFor(String jobName) {
    return jobLocks.computeIfAbsent(jobName, k -> new Object());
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

  /*
   * How long a new CA is valid: at least twice what a certificate needs (its validity, renewBefore
   * and the switch delay), as the chart requires. A CA valid less would be replaced too often (at
   * every round, below the sum).
   */
  private Duration caDuration() {
    var configured = env.getDataTlsCaDuration();
    var needed = env.getDataTlsCertDuration().plus(renewBefore()).plus(env.getDataTlsSwitchDelay());
    var least = needed.multipliedBy(2);
    if (configured.compareTo(least) < 0) {
      if (!caDurationWarned) {
        caDurationWarned = true;
        LOGGER.warn(
            "Data-plane TLS: caDuration ({}) is below twice certDuration + renewBefore + the"
                + " switch delay ({}): {} is used",
            configured,
            needed,
            least);
      }
      return least;
    }
    return configured;
  }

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

  /**
   * What a PE pod runs with, read from its spec (not its annotation, which anyone who may edit pods
   * could change): the transport security of its PE container ({@link #SECURITY_TYPE_ENV}) and the
   * secret its {@link #VOLUME} volume mounts: "off", "on:&lt;secret&gt;", "legacy" (the transport
   * security of Streams, its key in the job's config map). A pod with TLS that does not mount the
   * CRLs ({@link #CRL_VOLUME}, an earlier controller's) has "on:&lt;secret&gt;,no-crl": it is
   * launched again, so that every PE checks revocation.
   */
  public static String stampOf(Pod pod) {
    return stampOf(pod.getSpec());
  }

  public static String stampOf(PodSpec spec) {
    if (spec == null || spec.getContainers() == null) {
      return OFF_STAMP;
    }
    String type = null;
    for (var c : spec.getContainers()) {
      if (c.getEnv() == null) {
        continue;
      }
      for (var e : c.getEnv()) {
        if (SECURITY_TYPE_ENV.equals(e.getName())
            && e.getValue() != null
            && !e.getValue().isEmpty()
            && !"none".equals(e.getValue())) {
          type = e.getValue();
        }
      }
    }
    if (type == null) {
      return OFF_STAMP;
    }
    if (SECURITY_TYPE.equals(type) && spec.getVolumes() != null) {
      var crls =
          spec.getVolumes().stream()
              .anyMatch(v -> CRL_VOLUME.equals(v.getName()) && v.getConfigMap() != null);
      for (var v : spec.getVolumes()) {
        if (VOLUME.equals(v.getName())
            && v.getSecret() != null
            && v.getSecret().getSecretName() != null) {
          return ON_STAMP_PREFIX + v.getSecret().getSecretName() + (crls ? "" : NO_CRL_SUFFIX);
        }
      }
    }
    /* Security without the job's secret: the transport security of Streams, before. */
    return LEGACY_STAMP;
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

  /**
   * The volume of the data plane's CRLs, for the PE pods: the config map that the controller
   * publishes them in (no secret: a CRL is public). Not optional: a pod waits for it.
   */
  public static Volume crlVolume(String configMap) {
    return new VolumeBuilder()
        .withName(CRL_VOLUME)
        .withNewConfigMap()
        .withName(configMap)
        .withDefaultMode(READ_ONLY)
        .addNewItem()
        .withKey(CRL_KEY)
        .withPath(CRL_KEY)
        .endItem()
        .endConfigMap()
        .build();
  }

  public static VolumeMount crlMount() {
    return new VolumeMountBuilder()
        .withName(CRL_VOLUME)
        .withMountPath(CRL_DIRECTORY)
        .withReadOnly(true)
        .build();
  }

  /** The settings of the PE container: TLS, its directory and its CRLs, or none. */
  public static List<EnvVar> env(boolean on) {
    if (!on) {
      return List.of(new EnvVar(SECURITY_TYPE_ENV, "none", null));
    }
    return List.of(
        new EnvVar(SECURITY_TYPE_ENV, SECURITY_TYPE, null),
        new EnvVar(DIRECTORY_ENV, DIRECTORY, null),
        new EnvVar(CRL_ENV, CRL_DIRECTORY + "/" + CRL_KEY, null));
  }

  /*
   * Jobs that ask for the transport's security.
   */

  /**
   * Whether the job's PEs get no pod: it asks for the transport's security (Streams'
   * transportSecurityType), and the connections between PEs do not use TLS here. They would run in
   * clear.
   */
  public boolean heldForTransportSecurity(Job job) {
    var pe = job.getSpec() == null ? null : job.getSpec().getProcessingElement();
    return !enabled() && pe != null && pe.hasTransportSecurity();
  }

  /** Say on the job why its PEs get no pod (heldForTransportSecurity), once per job. */
  public void reportHeld(Job job) {
    var uid = job.getMetadata().getUid();
    if (uid == null || !reportedRequired.add(uid)) {
      return;
    }
    var type = job.getSpec().getProcessingElement().getTransportSecurityType();
    var message =
        "The job asks for the transport's security (spec.processingElement.transportSecurityType "
            + type
            + "), and the connections between PEs do not use TLS here (tls.dataPlane.enabled is"
            + " false): its PEs get no pod rather than run in clear. Turn tls.dataPlane.enabled on,"
            + " or submit the job again without transportSecurityType.";
    LOGGER.error("Job {}: {}", job.getMetadata().getName(), message);
    event(job, ICustomResourceEvents.JOB_DATA_TLS_REQUIRED, "Warning", message);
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

  /* A checked entry of the job. */
  private Optional<Entry> known(String name, String uid) {
    var e = entries.get(name);
    return e != null && e.verified && e.getJobUid().equals(uid) ? Optional.of(e) : Optional.empty();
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
    if (!enabled()
        || jobId == null
        || job.getMetadata().getUid() == null
        || job.getMetadata().getDeletionTimestamp() != null) {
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

  /**
   * The job's secret for a new pod: as {@link #current(Job)}, and checked against what the secret
   * holds now (a change that the watch has not reported yet is checked, and repaired, first). Empty
   * if it cannot be had now: the pod waits.
   */
  public Optional<Entry> forPod(Job job) {
    var known = current(job);
    if (known.isEmpty()) {
      return known;
    }
    var e = known.get();
    try {
      var secret = client.secrets().inNamespace(ns).withName(e.secretName).get();
      if (secret != null
          && e.secretUid.equals(secret.getMetadata().getUid())
          && Objects.equals(e.resourceVersion, secret.getMetadata().getResourceVersion())) {
        return known;
      }
    } catch (KubernetesClientException ex) {
      LOGGER.warn(
          "Job {}: cannot read its data-plane TLS secret {} ({}): its new PEs wait",
          e.jobName,
          e.secretName,
          ex.getMessage());
      return Optional.empty();
    }
    e.verified = false;
    renew(e);
    return current(job);
  }

  /** Whether the job's secret could not be had yet (it is tried again). */
  public boolean isPending(String name, String uid) {
    synchronized (pendingLock) {
      var p = pending.get(name);
      return p != null && p.uid.equals(uid);
    }
  }

  /**
   * The job's secret: read from the secret its annotation names, if it is one of this job's
   * (checked, repaired if its contents are not good), or issued.
   */
  public Entry ensure(Job job, BigInteger jobId) throws GeneralSecurityException {
    synchronized (lockFor(job.getMetadata().getName())) {
      var e = known(job);
      if (e.isPresent()) {
        return e.get();
      }
      var current = ca();
      var read = read(current, job, jobId, false);
      if (read.isPresent()) {
        return read.get();
      }
      return issue(current, job, jobId);
    }
  }

  /*
   * The entry of the secret that the job's annotation names, if it is a secret of this job (its
   * type, its svc label, and a controller owner reference with the job's UID), its contents
   * checked against the CA (repaired otherwise). Registered. The caller holds the job's lock.
   */
  private Optional<Entry> read(Ca current, Job job, BigInteger jobId, boolean deleted)
      throws GeneralSecurityException {
    var raw = readUnchecked(job, jobId, deleted);
    if (raw.isEmpty()) {
      return Optional.empty();
    }
    var entry = raw.get().getKey();
    var secret = raw.get().getValue();
    checkOrRepair(current, entry, secret);
    entries.put(entry.jobName, entry);
    return Optional.of(entry);
  }

  /* The secret the annotation names, if it is the job's: not yet checked against the CA. */
  private Optional<Map.Entry<Entry, Secret>> readUnchecked(
      Job job, BigInteger jobId, boolean deleted) {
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
    return Optional.of(Map.entry(entry, secret));
  }

  /*
   * Check what the job's secret holds, and write good contents if it is not as it should be: a
   * certificate of the CA (or of the previous one during the switch delay) that names the job,
   * its key, and exactly the CAs to trust. Contents that are not merely due (a certificate of no
   * CA of the controller's, of another job, a key that is not the certificate's, a CA to trust
   * that is not the controller's) are reported (DataTlsRepaired). The caller holds the job's lock.
   */
  private void checkOrRepair(Ca current, Entry entry, Secret secret)
      throws GeneralSecurityException {
    var now = now();
    if (upToDate(current, entry, now)) {
      entry.verified = true;
      hold(current, entry);
      return;
    }
    var foreign = foreign(current, entry);
    var renewing = !certificateIsGood(current, entry, now);
    var before = entry.certificate;
    secret.setData(contents(current, secret, entry.jobId, entry.jobName, entry.jobUid));
    var updated = client.secrets().inNamespace(ns).resource(secret).update();
    entry.secretUid = updated.getMetadata().getUid();
    parse(entry, updated);
    entry.verified = true;
    superseded(current, entry, serialOf(entry), before, now);
    hold(current, entry);
    if (foreign.isPresent()) {
      var message =
          "The job's data-plane TLS secret "
              + entry.secretName
              + " had contents the controller did not write ("
              + foreign.get()
              + "): it wrote a certificate of its CA and its CAs to trust in it";
      LOGGER.error("Job {}: {}", entry.jobName, message);
      event(entry.jobName, entry.jobUid, ICustomResourceEvents.JOB_DATA_TLS_REPAIRED, message);
    } else {
      LOGGER.info(
          "Job {}: {} in its data-plane TLS secret {}{}",
          entry.jobName,
          renewing ? "issued its certificate again" : "updated the CAs to trust",
          entry.secretName,
          entry.certificate == null
              ? ""
              : " (valid until " + entry.certificate.getNotAfter().toInstant() + ")");
    }
  }

  /*
   * Revocation of the jobs' certificates.
   */

  /*
   * Record the job's certificate, if it is the current CA's: revoked once the job is deleted (the
   * ledger kept in the CA's secret soon: a job deleted while no controller runs is revoked by the
   * next one).
   */
  private void hold(Ca current, Entry e) {
    var cert = e.certificate;
    if (cert == null
        || !e.keyMatches
        || revocations.isHeldOrRevoked(cert.getSerialNumber())
        || !namesJob(cert, e)
        || !DataPlaneCertificates.issuedBy(cert, current.certificate())) {
      return;
    }
    revocations.hold(cert, e.jobName, e.jobUid);
    queueRevocations();
  }

  /*
   * The job has a new certificate (of serial `keep`; none yet: null): the one its secret had
   * before, and every other one the job holds (the one the controller issued, if someone
   * overwrote it since; one of a secret deleted), revoked once the switch delay has passed (the
   * PEs present them until the kubelet gives them the new one), if they are of the current CA (a
   * previous CA's key is not kept: its certificates stay valid as long as it is trusted).
   */
  private void superseded(
      Ca current, Entry e, BigInteger keep, X509Certificate before, Instant now) {
    var since = now.plus(env.getDataTlsSwitchDelay());
    var serials = new ArrayList<BigInteger>(revocations.supersede(e.jobUid, keep, since));
    if (before != null
        && !before.getSerialNumber().equals(keep)
        && namesJob(before, e)
        && DataPlaneCertificates.issuedBy(before, current.certificate())
        && revocations.revoke(before, since, DataPlaneRevocations.SUPERSEDED, e.jobUid)) {
      serials.add(before.getSerialNumber());
    }
    if (!serials.isEmpty()) {
      LOGGER.info(
          "Job {}: its replaced data-plane TLS certificate(s) (serial {}) revoked from {}",
          e.jobName,
          serials.stream().map(b -> b.toString(16)).collect(Collectors.joining(", ")),
          since);
      queueRevocations();
    }
  }

  private static BigInteger serialOf(Entry e) {
    return e.certificate == null ? null : e.certificate.getSerialNumber();
  }

  /*
   * The certificates of a job that is gone or being deleted: those it holds, the one of its entry,
   * and those whose revocation is still to come, revoked now. Under caLock: a rotation signs the
   * last CRL of its CA with what is revoked then, and starts anew (the revocations of that CA are
   * lost after that).
   *
   * @return the serials revoked
   */
  private List<BigInteger> revokeJobNow(String uid, Entry e, Instant now) {
    synchronized (caLock) {
      var current = ca;
      var serials =
          new ArrayList<BigInteger>(
              revocations.revokeJob(uid, now, DataPlaneRevocations.CESSATION_OF_OPERATION));
      var cert = e == null || !e.getJobUid().equals(uid) ? null : e.certificate;
      if (cert != null
          && current != null
          && !serials.contains(cert.getSerialNumber())
          && namesJob(cert, e)
          && DataPlaneCertificates.issuedBy(cert, current.certificate())
          && revocations.revoke(cert, now, DataPlaneRevocations.CESSATION_OF_OPERATION, uid)) {
        serials.add(cert.getSerialNumber());
      }
      return serials;
    }
  }

  /* Why the secret's contents are not of the controller's, if they are not. */
  private Optional<String> foreign(Ca current, Entry e) {
    var known = new ArrayList<X509Certificate>();
    known.add(current.certificate());
    known.addAll(current.previous);
    var fingerprints = known.stream().map(CaBundle::fingerprint).collect(Collectors.toSet());
    for (var f : e.trusted) {
      if (!fingerprints.contains(f)) {
        return Optional.of("a CA to trust that is not the controller's");
      }
    }
    var cert = e.certificate;
    if (cert == null) {
      return Optional.empty();
    }
    if (known.stream().noneMatch(c -> DataPlaneCertificates.issuedBy(cert, c))) {
      return Optional.of("a certificate of another CA");
    }
    if (!namesJob(cert, e)) {
      return Optional.of("a certificate of another job");
    }
    if (!e.keyMatches) {
      return Optional.of("a key that is not the certificate's");
    }
    return Optional.empty();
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
    entry.resourceVersion = secret.getMetadata().getResourceVersion();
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
   * taken), owned by the job, registered, and recorded in the job's annotation. The caller holds
   * the job's lock.
   */
  private Entry issue(Ca current, Job job, BigInteger jobId) throws GeneralSecurityException {
    var jobName = job.getMetadata().getName();
    var jobUid = job.getMetadata().getUid();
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
    entry.verified = true;
    entries.put(jobName, entry);
    /* What the job held before (a secret deleted, or lost while no controller ran): replaced. */
    superseded(current, entry, serialOf(entry), null, now());
    hold(current, entry);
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
    if (data.isEmpty() || !certificateIsGood(current, existing, jobId, jobName, jobUid, now)) {
      var issued =
          DataPlaneCertificates.newJobCertificate(
              current.issued, ns, jobId, jobName, jobUid, env.getDataTlsCertDuration(), now);
      data.put(CERT_KEY, encode(DataPlaneCertificates.pem(List.of(issued.getCertificate()))));
      data.put(KEY_KEY, encode(DataPlaneCertificates.pem(issued.getKey())));
    }
    data.put(CA_KEY, encode(DataPlaneCertificates.pem(trusted(current, now))));
    return data;
  }

  private static String encode(String pem) {
    return Base64.getEncoder().encodeToString(pem.getBytes(StandardCharsets.US_ASCII));
  }

  /* The CAs to trust now: the current one, and the previous ones during the overlap. */
  private static List<X509Certificate> trusted(Ca current, Instant now) {
    var result = new ArrayList<X509Certificate>();
    result.add(current.certificate());
    result.addAll(stillTrusted(current, now));
    return result;
  }

  /*
   * The previous CAs that are trusted still: within the overlap, not expired, not the current, and
   * with a CRL valid still (the PEs refuse the certificates of a CA without one).
   */
  private static List<X509Certificate> stillTrusted(Ca current, Instant now) {
    var result = new ArrayList<X509Certificate>();
    if (!now.isBefore(current.previousUntil)) {
      return result;
    }
    var own = CaBundle.fingerprint(current.certificate());
    for (var p : current.previous) {
      var fingerprint = CaBundle.fingerprint(p);
      var crl = current.previousCrls.get(fingerprint);
      if (p.getNotAfter().toInstant().isAfter(now)
          && !fingerprint.equals(own)
          && crl != null
          && crl.getNextUpdate() != null
          && crl.getNextUpdate().toInstant().isAfter(now)) {
        result.add(p);
      }
    }
    return result;
  }

  private boolean certificateIsGood(
      Ca current, Secret secret, BigInteger jobId, String jobName, String jobUid, Instant now) {
    if (secret == null) {
      return false;
    }
    var probe = new Entry(jobName, jobUid, jobId, "", "");
    parse(probe, secret);
    return certificateIsGood(current, probe, now);
  }

  /*
   * Whether the certificate can stay: its key is its, it names the job, and it is of the current
   * CA and expires after renewBefore, or of a previous CA trusted still while the switch delay
   * runs (and valid a little longer: it is issued again once the delay has passed).
   */
  private boolean certificateIsGood(Ca current, Entry e, Instant now) {
    var cert = e.certificate;
    if (cert == null || !e.keyMatches || !namesJob(cert, e)) {
      return false;
    }
    if (DataPlaneCertificates.issuedBy(cert, current.certificate())) {
      return cert.getNotAfter().toInstant().isAfter(now.plus(renewBefore()))
          && !revocations.isRevoked(cert.getSerialNumber());
    }
    return switching(current, now)
        && cert.getNotAfter().toInstant().isAfter(now.plus(MIN_REMAINING))
        && stillTrusted(current, now).stream()
            .anyMatch(p -> DataPlaneCertificates.issuedBy(cert, p));
  }

  /*
   * Whether the switch delay of the current CA runs: the kubelet may not have given every PE the
   * CA to trust yet, so the jobs' certificates of the previous CA stay.
   */
  private boolean switching(Ca current, Instant now) {
    return now.isBefore(current.since.plus(env.getDataTlsSwitchDelay()));
  }

  /* Whether the certificate names the job, and only it: its URI (ID, name and UID). */
  private boolean namesJob(X509Certificate cert, Entry e) {
    return DataPlaneCertificates.urisOf(cert)
        .equals(List.of(DataPlaneCertificates.jobUri(ns, e.jobId, e.jobName, e.jobUid)));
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
   * The CA: as the controller has it, or else (it could not be had when the controller started)
   * read or made now, under the rules of a start.
   *
   * @throws IllegalStateException if the CA's secret is of another type, or cannot be made
   */
  private Ca ca() throws GeneralSecurityException {
    var current = ca;
    if (current != null) {
      return current;
    }
    synchronized (caLock) {
      if (ca == null) {
        ca = startCa(startJobs());
        unverifiedAtStart = List.of();
      }
      return ca;
    }
  }

  /*
   * The CA when the controller starts, decided with the jobs' secrets (those of the jobs that have
   * one, not checked yet: the controller cannot check them without a CA). The CA there is kept
   * only if every job's secret trusts it already, or if it comes from a rotation that a CA every
   * job's secret trusts vouched for (a controller stopped while it rotated: the rotation goes on);
   * and so are its previous CAs (unexpired, within their overlap, trusted by every job). The
   * controller then gives no job a CA that not every job trusted, or that such a CA did not sign.
   * Otherwise a new CA, whose previous CAs (trusted for the overlap) are those that every job's
   * secret trusts. With no job's secret, a new CA (no secret tells an earlier controller's CA from
   * another). The caller holds caLock.
   *
   * @throws KubernetesClientException if the secret cannot be read: nothing is decided
   * @throws IllegalStateException if the CA's secret is of another type
   */
  private Ca startCa(List<Entry> secrets) throws GeneralSecurityException {
    var name = env.getDataTlsCaSecret();
    var secret = readCaSecret(name);
    /* The secrets that trust some CA: one emptied or unreadable gains nothing, and loses nothing. */
    var jobs =
        secrets.stream().filter(e -> !e.trusted.isEmpty()).collect(Collectors.toUnmodifiableList());
    var now = now();
    var common = trustedByAll(jobs, now);
    var candidates = crlCandidates(secret);
    if (secret == null) {
      if (!jobs.isEmpty()) {
        LOGGER.warn(
            "The data-plane CA's secret {} is gone while {} jobs have a secret: a new CA; the CAs"
                + " that every job trusts ({}) stay trusted for the overlap",
            name,
            jobs.size(),
            common.size());
      }
      return createCa(name, common, crlsOf(common, candidates, now), null, null);
    }
    if (!CA_SECRET_TYPE.equals(secret.getType())) {
      throw new IllegalStateException(
          "the secret "
              + name
              + " is not a data-plane CA's (its type is "
              + secret.getType()
              + ", not "
              + CA_SECRET_TYPE
              + "): delete it, or name another one");
    }
    var commonFingerprints =
        common.stream().map(CaBundle::fingerprint).collect(Collectors.toUnmodifiableSet());
    String why;
    try {
      var parsed = parseCa(secret, candidates);
      if (jobs.isEmpty()) {
        /*
         * No job has a secret: nothing tells a CA of an earlier controller from one that someone
         * else made. A new one costs nothing then.
         */
        var message =
            "No job has a data-plane TLS secret: the CA of the secret "
                + name
                + " is replaced by a new one (the controller keeps a CA only if the jobs' secrets"
                + " trust it already)";
        LOGGER.info(message);
        event(secret, ICustomResourceEvents.DATA_TLS_CA_REPLACED, "Normal", message);
        return createCa(name, List.of(), Map.of(), secret, null);
      }
      var fingerprint = CaBundle.fingerprint(parsed.certificate());
      if (commonFingerprints.contains(fingerprint)) {
        LOGGER.info(
            "The data-plane CA ({}) is valid until {}, and every job's secret trusts it",
            parsed.certificate().getSubjectX500Principal().getName(),
            parsed.certificate().getNotAfter().toInstant());
        loadLedger(secret, parsed.certificate(), candidates);
        return kept(name, parsed, secret, commonFingerprints, now);
      }
      var signer = vouchedBy(parsed, jobs);
      if (signer.isPresent()) {
        var message =
            "The data-plane CA of the secret "
                + name
                + " is not trusted by every job's secret yet, but the CA "
                + ClusterTls.describe(signer.get())
                + ", which every other job's secret trusts, made it (a rotation that an earlier"
                + " controller did not finish): the rotation goes on";
        LOGGER.info(message);
        event(secret, ICustomResourceEvents.DATA_TLS_CA_RESUMED, "Normal", message);
        loadLedger(secret, parsed.certificate(), candidates);
        return kept(name, parsed, secret, commonFingerprints, now);
      }
      long trusting = jobs.stream().filter(e -> e.trusted.contains(fingerprint)).count();
      why = "not every job's secret trusts it: " + trusting + " of " + jobs.size() + " do";
    } catch (IllegalStateException | GeneralSecurityException e) {
      why = e.getMessage();
    }
    var message =
        "The data-plane CA's secret "
            + name
            + " was not made by this controller for these jobs ("
            + why
            + "): it is replaced by a new CA, and the jobs' certificates are issued again by it";
    LOGGER.warn(message);
    event(secret, ICustomResourceEvents.DATA_TLS_CA_REPLACED, "Warning", message);
    return createCa(name, common, crlsOf(common, candidates, now), secret, null);
  }

  /*
   * The previous CA that vouched for the secret's CA (DataPlaneCertificates.vouch: a rotation), if
   * its statement is good and every job's secret trusts either of them: an earlier controller
   * rotated the CA and did not give every job the new one (it stopped in the first round, or a
   * job's secret could not be written). Only a controller that had the previous CA's key could
   * have made the statement.
   */
  private Optional<X509Certificate> vouchedBy(Ca parsed, List<Entry> jobs) {
    var rotation = parsed.rotation;
    if (rotation == null) {
      return Optional.empty();
    }
    X509Certificate signer = null;
    var known = new ArrayList<X509Certificate>(parsed.previous);
    jobs.forEach(e -> known.addAll(e.trustedCertificates));
    for (var c : known) {
      if (CaBundle.fingerprint(c).equals(rotation.signer)) {
        signer = c;
        break;
      }
    }
    if (signer == null
        || !DataPlaneCertificates.vouches(signer, parsed.certificate(), rotation.statement)) {
      return Optional.empty();
    }
    var own = CaBundle.fingerprint(parsed.certificate());
    for (var e : jobs) {
      if (!e.trusted.contains(own) && !e.trusted.contains(rotation.signer)) {
        return Optional.empty();
      }
    }
    return Optional.of(signer);
  }

  /*
   * The CA kept at start: its previous CAs only those every job trusts, unexpired and within their
   * overlap, with a CRL; the secret written again without the others (and without an earlier
   * version's previous.key). The caller has loaded its ledger.
   */
  private Ca kept(
      String name, Ca parsed, Secret secret, Set<String> commonFingerprints, Instant now) {
    var previous =
        stillTrusted(parsed, now).stream()
            .filter(p -> commonFingerprints.contains(CaBundle.fingerprint(p)))
            .collect(Collectors.toUnmodifiableList());
    var data = secret.getData() == null ? Map.<String, String>of() : secret.getData();
    var stale =
        previous.size() != parsed.previous.size()
            || data.containsKey(PREVIOUS_PRIVATE_KEY)
            || (!previous.isEmpty() && !data.containsKey(PREVIOUS_CRL_KEY));
    var ca = parsed.withPrevious(previous);
    if (secret.getMetadata().getDeletionTimestamp() != null) {
      /* Held in its deletion: its finalizers are not the controller's to remove (maintainCa). */
      caTerminating = true;
      return ca.withResourceVersion(parsed.resourceVersion);
    }
    if (!stale) {
      return ca.withResourceVersion(parsed.resourceVersion);
    }
    try {
      var updated =
          client
              .secrets()
              .inNamespace(ns)
              .resource(caSecret(name, ca, revocations.toBytes(), parsed.resourceVersion))
              .update();
      LOGGER.info(
          "The data-plane CA's secret {} keeps {} previous CA(s) of {} (those every job trusts,"
              + " within their overlap, with a CRL), and no previous CA's key",
          name,
          previous.size(),
          parsed.previous.size());
      return ca.withResourceVersion(updated.getMetadata().getResourceVersion());
    } catch (KubernetesClientException e) {
      LOGGER.warn("Cannot write the data-plane CA's secret {} again: {}", name, e.getMessage());
      return ca.withResourceVersion(parsed.resourceVersion);
    }
  }

  /*
   * The ledger of the revocations of the CA kept: what its secret has (none: an earlier version),
   * and what the CA's CRLs published already list that it has not (an earlier controller could not
   * keep its ledger, or the secret was restored from an older copy), with their CRL number: a
   * controller that starts never goes back on what the PEs read.
   */
  private void loadLedger(Secret secret, X509Certificate caCert, List<X509CRL> candidates) {
    var name = secret.getMetadata().getName();
    var data = data(secret, LEDGER_KEY);
    if (data == null) {
      revocations.clear();
    } else {
      try {
        if (revocations.load(data)) {
          LOGGER.warn(
              "The ledger of revocations of the data-plane CA's secret {} has a CRL number out of"
                  + " range: the CRLs published give it",
              name);
        }
      } catch (IllegalArgumentException e) {
        LOGGER.warn(
            "The data-plane CA's secret {} has no valid ledger of revocations ({}): it starts with"
                + " what the CRLs published list",
            name,
            e.getMessage());
        revocations.clear();
      }
    }
    /*
     * A revoked certificate expired at most certDuration after its revocation date (it was issued
     * before; a replaced one, the switch delay before), whatever the CA's expiry. A margin for
     * the clocks, and for a certDuration made shorter since: an entry the ledger lost may leave
     * the CRL early only if certDuration was cut by more than an hour.
     */
    var now = now();
    var lifetime =
        env.getDataTlsCertDuration().plus(env.getDataTlsSwitchDelay()).plus(ABSORBED_MARGIN);
    var cap = caCert.getNotAfter().toInstant();
    for (var c : candidates) {
      if (!DataPlaneCertificates.crlOf(c, caCert)) {
        continue;
      }
      /* Its number, whether it expired or not: the PEs that read it refuse a lower one. */
      revocations.raiseCrlNumber(DataPlaneCertificates.crlNumber(c));
      if (c.getNextUpdate() == null || !c.getNextUpdate().toInstant().isAfter(now)) {
        /* Expired: what it lists is not taken (an old CRL put back would revive old entries). */
        continue;
      }
      var added = revocations.absorb(c, lifetime, cap, now);
      if (added > 0) {
        LOGGER.warn(
            "The CRL {} of the data-plane CA published lists {} certificate(s) that the ledger of"
                + " its secret {} has not: they stay revoked",
            DataPlaneCertificates.crlNumber(c),
            added,
            name);
      }
    }
  }

  /*
   * The CRLs that the CA's secret and the config map of the CRLs have: the last CRL of a previous
   * CA, whose key is not kept, is one of them. Each is used only for the CA that signed it.
   */
  private List<X509CRL> crlCandidates(Secret caSecret) {
    var result = new ArrayList<X509CRL>();
    var fromSecret = caSecret == null ? null : data(caSecret, PREVIOUS_CRL_KEY);
    if (fromSecret != null) {
      try {
        result.addAll(Pem.crls(fromSecret));
      } catch (GeneralSecurityException e) {
        LOGGER.warn("The data-plane CA's secret has no valid previous CRLs: {}", e.getMessage());
      }
    }
    try {
      var cm = client.configMaps().inNamespace(ns).withName(env.getDataTlsCrlConfigMap()).get();
      var pem = cm == null || cm.getData() == null ? null : cm.getData().get(CRL_KEY);
      if (pem != null) {
        result.addAll(Pem.crls(pem.getBytes(StandardCharsets.US_ASCII)));
      }
    } catch (KubernetesClientException | GeneralSecurityException e) {
      LOGGER.warn("Cannot read the published CRLs of the data plane: {}", e.getMessage());
    }
    return result;
  }

  /* The CRLs of the CAs among the candidates, by fingerprint. */
  private Map<String, X509CRL> crlsOf(
      List<X509Certificate> cas, List<X509CRL> candidates, Instant now) {
    var result = new LinkedHashMap<String, X509CRL>();
    for (var c : cas) {
      crlOf(c, candidates, now).ifPresent(crl -> result.put(CaBundle.fingerprint(c), crl));
    }
    return result;
  }

  /* The CRL of the CA among the candidates: signed by it, valid still, the latest. */
  private Optional<X509CRL> crlOf(X509Certificate ca, List<X509CRL> candidates, Instant now) {
    return candidates.stream()
        .filter(c -> c.getNextUpdate() != null && c.getNextUpdate().toInstant().isAfter(now))
        .filter(c -> DataPlaneCertificates.crlOf(c, ca))
        .max(Comparator.comparing(DataPlaneCertificates::crlNumber));
  }

  private Ca parseCa(Secret secret, List<X509CRL> candidates) throws GeneralSecurityException {
    var name = secret.getMetadata().getName();
    if (!CA_SECRET_TYPE.equals(secret.getType())) {
      throw new IllegalStateException(
          "the secret "
              + name
              + " is not a data-plane CA's (its type is "
              + secret.getType()
              + ")");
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
    /*
     * The annotations, as far as they can be true: a CA made no later than now, its previous CAs
     * trusted no longer than the switch delay and the overlap after it (a patch of an annotation
     * extends no trust).
     */
    var annotations = secret.getMetadata().getAnnotations();
    var now = now();
    var since = seconds(annotations, CA_SINCE_ANNOTATION).orElse(Instant.EPOCH);
    if (since.isAfter(now)) {
      since = now;
    }
    var until = seconds(annotations, PREVIOUS_UNTIL_ANNOTATION).orElse(Instant.EPOCH);
    var latest = since.plus(env.getDataTlsSwitchDelay()).plus(env.getDataTlsCaOverlap());
    if (until.isAfter(latest)) {
      until = latest;
    }
    var crls = crlsOf(previous, candidates, now);
    var rotationValue = annotations == null ? null : annotations.get(ROTATION_ANNOTATION);
    return new Ca(
        new DataPlaneCertificates.Issued(certificate, privateKey),
        since,
        previous,
        until,
        secret.getMetadata().getResourceVersion(),
        crls,
        rotationOf(secret),
        rotationValue);
  }

  /* The rotation statement of the CA's secret, if it has a well-formed one. */
  private static Rotation rotationOf(Secret secret) {
    var data = data(secret, ROTATION_KEY);
    if (data == null) {
      return null;
    }
    try {
      var node = MAPPER.readTree(data);
      var signer = node.path("signer").asText("");
      var statement = Base64.getDecoder().decode(node.path("statement").asText(""));
      return signer.isEmpty() || statement.length == 0 ? null : new Rotation(signer, statement);
    } catch (java.io.IOException | IllegalArgumentException e) {
      return null;
    }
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
   * The CA's secret for a CA: its certificate and key, its previous CAs and their last CRLs (not
   * their keys), the statement of the rotation that made it, and the ledger of its revocations.
   */
  private Secret caSecret(String name, Ca ca, byte[] ledger, String resourceVersion) {
    var data = new LinkedHashMap<String, String>();
    data.put(CA_KEY, encode(DataPlaneCertificates.pem(List.of(ca.certificate()))));
    data.put(CA_PRIVATE_KEY, encode(DataPlaneCertificates.pem(ca.issued.getKey())));
    if (!ca.previous.isEmpty()) {
      data.put(PREVIOUS_KEY, encode(DataPlaneCertificates.pem(ca.previous)));
      var crls =
          ca.previous.stream()
              .map(p -> ca.previousCrls.get(CaBundle.fingerprint(p)))
              .filter(Objects::nonNull)
              .collect(Collectors.toList());
      if (!crls.isEmpty()) {
        data.put(PREVIOUS_CRL_KEY, encode(DataPlaneCertificates.crlPem(crls)));
      }
    }
    if (ca.rotation != null) {
      var node = MAPPER.createObjectNode();
      node.put("signer", ca.rotation.signer);
      node.put("statement", Base64.getEncoder().encodeToString(ca.rotation.statement));
      data.put(ROTATION_KEY, encode(node.toString()));
    }
    data.put(LEDGER_KEY, Base64.getEncoder().encodeToString(ledger));
    var meta =
        new ObjectMetaBuilder()
            .withName(name)
            .withNamespace(ns)
            .addToLabels(STREAMS_APP_LABEL_KEY, STREAMS_APP_LABEL_VALUE)
            .addToLabels(STREAMS_SVC_LABEL_KEY, "data-tls-ca")
            .addToLabels(ProtectedSecrets.PART_OF_LABEL, ProtectedSecrets.PART_OF_VALUE)
            .addToAnnotations(CA_SINCE_ANNOTATION, Long.toString(ca.since.getEpochSecond()))
            .addToAnnotations(
                PREVIOUS_UNTIL_ANNOTATION, Long.toString(ca.previousUntil.getEpochSecond()));
    if (!ca.rotationValue.isEmpty()) {
      meta.addToAnnotations(ROTATION_ANNOTATION, ca.rotationValue);
    }
    if (resourceVersion != null) {
      meta.withResourceVersion(resourceVersion);
    }
    return new SecretBuilder()
        .withMetadata(meta.build())
        .withType(CA_SECRET_TYPE)
        .withData(data)
        .build();
  }

  /* Whether two CA secrets have the same contents: their data and the controller's annotations. */
  private static boolean sameContents(Secret a, Secret b) {
    if (!Objects.equals(a.getData(), b.getData())) {
      return false;
    }
    var aa =
        a.getMetadata().getAnnotations() == null
            ? Map.<String, String>of()
            : a.getMetadata().getAnnotations();
    var ba =
        b.getMetadata().getAnnotations() == null
            ? Map.<String, String>of()
            : b.getMetadata().getAnnotations();
    for (var key : List.of(CA_SINCE_ANNOTATION, PREVIOUS_UNTIL_ANNOTATION, ROTATION_ANNOTATION)) {
      if (!Objects.equals(aa.get(key), ba.get(key))) {
        return false;
      }
    }
    return true;
  }

  /*
   * A new CA, in a new secret (or in place of `replacing`): the previous CAs given (not expired,
   * and with a CRL: their last, from `crls`) trusted for the switch delay and the overlap; their
   * keys are not kept. In a rotation, `from` is the CA replaced, whose key the controller has
   * still: it signs its last CRL (what is revoked of it now, valid as long as it stays trusted)
   * and vouches for the new CA (a controller that starts in the middle of the rotation goes on
   * with it). The revocations start anew with the new CA.
   */
  private Ca createCa(
      String name,
      List<X509Certificate> previous,
      Map<String, X509CRL> previousCrls,
      Secret replacing,
      Ca from)
      throws GeneralSecurityException {
    var now = now();
    var until = now.plus(env.getDataTlsSwitchDelay()).plus(env.getDataTlsCaOverlap());
    var crls = new LinkedHashMap<String, X509CRL>(previousCrls);
    Rotation rotation = null;
    var issued = DataPlaneCertificates.newCa(ns, caDuration(), now);
    if (from != null) {
      var last = crl;
      var nextUpdate = now.plus(env.getDataTlsCrlDuration());
      if (nextUpdate.isBefore(until.plus(DataPlaneCertificates.BACKDATE))) {
        nextUpdate = until.plus(DataPlaneCertificates.BACKDATE);
      }
      var finalCrl =
          DataPlaneCertificates.newCrl(
              from.issued,
              revocations.effective(now),
              revocations.nextCrlNumber(
                  last == null ? BigInteger.ZERO : DataPlaneCertificates.crlNumber(last)),
              now,
              nextUpdate);
      crls.put(CaBundle.fingerprint(from.certificate()), finalCrl);
      rotation =
          new Rotation(
              CaBundle.fingerprint(from.certificate()),
              DataPlaneCertificates.vouch(from.issued, issued.getCertificate()));
    }
    var kept = new ArrayList<X509Certificate>();
    for (var p : previous) {
      if (!p.getNotAfter().toInstant().isAfter(now)) {
        continue;
      }
      var crlOfP = crls.get(CaBundle.fingerprint(p));
      if (crlOfP == null || !crlOfP.getNextUpdate().toInstant().isAfter(now)) {
        LOGGER.warn(
            "The previous data-plane CA {} has no valid CRL: no longer trusted (the PEs would"
                + " refuse its certificates); the jobs' certificates of it are issued again",
            ClusterTls.describe(p));
        continue;
      }
      kept.add(p);
    }
    var created =
        new Ca(
            issued, now, kept, until, null, crls, rotation, env.getDataTlsCaRotation().orElse(""));
    var secret =
        caSecret(
            name,
            created,
            new DataPlaneRevocations().toBytes(),
            replacing == null ? null : replacing.getMetadata().getResourceVersion());
    Secret written;
    try {
      written =
          replacing == null
              ? client.secrets().inNamespace(ns).resource(secret).create()
              : client.secrets().inNamespace(ns).resource(secret).update();
    } catch (KubernetesClientException e) {
      if (e.getCode() == HttpURLConnection.HTTP_CONFLICT) {
        /*
         * Someone else wrote the secret meanwhile: never take what they wrote (it is checked
         * again at the next round, as a change of the controller's CA).
         */
        throw new IllegalStateException(
            "the data-plane CA's secret " + name + " was written by someone else meanwhile", e);
      }
      throw e;
    }
    /* The revocations of the CA replaced are in its last CRL: they start anew. */
    revocations.clear();
    crl = null;
    durableCrl = null;
    crlSerials = List.of();
    LOGGER.info(
        "Made a new data-plane CA ({}), valid until {}, in the secret {}{}",
        issued.getCertificate().getSubjectX500Principal().getName(),
        issued.getCertificate().getNotAfter().toInstant(),
        name,
        kept.isEmpty()
            ? ""
            : "; "
                + kept.size()
                + " previous CA(s) stay trusted until "
                + until
                + ", the jobs' certificates are issued again by the new one after "
                + env.getDataTlsSwitchDelay().toSeconds()
                + " s");
    return created.withResourceVersion(written.getMetadata().getResourceVersion());
  }

  /*
   * The CAs that every job's secret trusts, not expired (none if no job has a secret): the only
   * ones a CA decided at start keeps trusted.
   */
  private static List<X509Certificate> trustedByAll(List<Entry> jobs, Instant now) {
    if (jobs.isEmpty()) {
      return List.of();
    }
    var result = new LinkedHashMap<String, X509Certificate>();
    for (var c : jobs.get(0).trustedCertificates) {
      if (c.getNotAfter().toInstant().isAfter(now)) {
        result.putIfAbsent(CaBundle.fingerprint(c), c);
      }
    }
    for (var e : jobs) {
      result.keySet().retainAll(e.trusted);
    }
    return List.copyOf(result.values());
  }

  /*
   * A rotation by the controller that runs: a new CA, which the current one vouches for, with the
   * current CA and the previous ones still within their overlap trusted for a while. The caller
   * holds caLock.
   */
  private Ca rotate(String name, Secret replacing, Instant now) throws GeneralSecurityException {
    var previous = new ArrayList<X509Certificate>();
    previous.add(ca.certificate());
    previous.addAll(stillTrusted(ca, now));
    return createCa(name, previous, ca.previousCrls, replacing, ca);
  }

  /*
   * Check the CA's secret while the controller runs: gone, a new CA (a rotation: the current CA
   * and the previous ones still within their overlap stay trusted); held in its deletion (a
   * finalizer), reported, and the jobs' certificates renewed meanwhile with the CA the controller
   * has; changed by someone else to another CA, written back with the controller's (never
   * propagated); a CA that would expire before a certificate it issues now, or a new value of the
   * chart's tls.dataPlane.caRotation, a new CA.
   */
  private void maintainCa() throws GeneralSecurityException {
    synchronized (caLock) {
      if (ca == null) {
        ca = startCa(startJobs());
        unverifiedAtStart = List.of();
        return;
      }
      var name = env.getDataTlsCaSecret();
      var secret = readCaSecret(name);
      var now = now();
      if (secret == null) {
        caTerminating = false;
        LOGGER.warn(
            "The data-plane CA's secret {} is gone: making a new CA (a rotation); the current CA"
                + " and the previous ones within their overlap stay trusted for a while",
            name);
        ca = rotate(name, null, now);
        return;
      }
      caTerminating = secret.getMetadata().getDeletionTimestamp() != null;
      if (caTerminating) {
        /*
         * Held in its deletion (a finalizer): a rotation once it is gone. Meanwhile the jobs'
         * certificates are renewed with the CA the controller has, and the secret is not written.
         */
        var uid = secret.getMetadata().getUid();
        if (!Objects.equals(uid, reportedHeld)) {
          reportedHeld = uid;
          var message =
              "The data-plane CA's secret "
                  + name
                  + " is being deleted, and held (finalizers "
                  + secret.getMetadata().getFinalizers()
                  + "): the controller renews the jobs' certificates with the CA it has, and makes"
                  + " a new CA once the secret is gone";
          LOGGER.warn(message);
          event(secret, ICustomResourceEvents.DATA_TLS_CA_HELD, "Warning", message);
        }
      } else {
        reportedHeld = null;
      }
      if (caTerminating
          && !Objects.equals(ca.resourceVersion, secret.getMetadata().getResourceVersion())
          && sameCa(secret)) {
        /* Its deletion (and finalizers) changed it: the ledger is written into it still. */
        ca = ca.withResourceVersion(secret.getMetadata().getResourceVersion());
      }
      if (!caTerminating
          && !Objects.equals(ca.resourceVersion, secret.getMetadata().getResourceVersion())) {
        if (!sameCa(secret)) {
          refuseCaChange(name, secret);
          return;
        }
        ca = ca.withResourceVersion(secret.getMetadata().getResourceVersion());
        /* The same CA, but other contents (its ledger, the previous CRLs): the controller's back. */
        var mine = caSecret(name, ca, revocations.toBytes(), ca.resourceVersion);
        if (!sameContents(mine, secret)) {
          LOGGER.warn(
              "The data-plane CA's secret {} was changed by someone else: the controller writes"
                  + " its contents back",
              name);
          ca =
              ca.withResourceVersion(
                  client
                      .secrets()
                      .inNamespace(ns)
                      .resource(mine)
                      .update()
                      .getMetadata()
                      .getResourceVersion());
        }
      }
      /* The previous CAs whose overlap ended (or that expired): out of the secret too. */
      var still = stillTrusted(ca, now);
      if (still.size() != ca.previous.size()) {
        var removed = ca.previous.size() - still.size();
        var pruned = ca.withPrevious(still);
        if (caTerminating) {
          ca = pruned.withResourceVersion(ca.resourceVersion);
        } else {
          var updated =
              client
                  .secrets()
                  .inNamespace(ns)
                  .resource(caSecret(name, pruned, revocations.toBytes(), ca.resourceVersion))
                  .update();
          ca = pruned.withResourceVersion(updated.getMetadata().getResourceVersion());
        }
        LOGGER.info(
            "The data-plane CA's secret {}: {} previous CA(s) no longer trusted, removed",
            name,
            removed);
      }
      if (caTerminating) {
        return;
      }
      var wanted = env.getDataTlsCaRotation();
      if (wanted.isPresent() && !wanted.get().equals(ca.rotationValue)) {
        LOGGER.warn(
            "The chart asks for a new data-plane CA (tls.dataPlane.caRotation {}, was {}): a"
                + " rotation",
            wanted.get(),
            ca.rotationValue.isEmpty() ? "none" : ca.rotationValue);
        ca = rotate(name, secret, now);
        return;
      }
      var latest =
          now.plus(env.getDataTlsCertDuration())
              .plus(env.getDataTlsSwitchDelay())
              .plus(renewBefore());
      if (ca.certificate().getNotAfter().toInstant().isBefore(latest)) {
        LOGGER.info(
            "The data-plane CA expires at {}, before a certificate it would issue now: making a"
                + " new CA",
            ca.certificate().getNotAfter().toInstant());
        ca = rotate(name, secret, now);
      }
    }
  }

  /* Whether the secret holds the controller's CA (its certificate and key, its previous CAs). */
  private boolean sameCa(Secret secret) {
    try {
      var other = parseCa(secret, List.of());
      var mine = ca;
      return CaBundle.fingerprint(other.certificate())
              .equals(CaBundle.fingerprint(mine.certificate()))
          && DataPlaneCertificates.matches(mine.certificate(), other.issued.getKey())
          && other.previous.stream()
              .map(CaBundle::fingerprint)
              .collect(Collectors.toList())
              .equals(
                  mine.previous.stream().map(CaBundle::fingerprint).collect(Collectors.toList()));
    } catch (IllegalStateException | GeneralSecurityException e) {
      return false;
    }
  }

  /*
   * The CA's secret changed to another CA while the controller runs (someone who may write
   * secrets): the controller keeps its own, writes it back, and says so. The caller holds caLock.
   */
  private void refuseCaChange(String name, Secret secret) {
    var version = secret.getMetadata().getResourceVersion();
    var message =
        "The data-plane CA's secret "
            + name
            + " was changed to another CA by someone else: the controller keeps its CA, never"
            + " gives the jobs that one, and writes its own back";
    if (!Objects.equals(version, refusedCaVersion)) {
      refusedCaVersion = version;
      LOGGER.error(message);
      event(secret, ICustomResourceEvents.DATA_TLS_CA_REFUSED, "Warning", message);
    }
    var mine = ca;
    try {
      var restored = caSecret(name, mine, revocations.toBytes(), version);
      if (!CA_SECRET_TYPE.equals(secret.getType())) {
        /*
         * The type of a secret cannot change, and the controller may not delete secrets: it
         * keeps its CA in memory until someone deletes that one (then it writes its own).
         */
        LOGGER.error(
            "The secret {} is of type {}: the controller keeps its data-plane CA in memory;"
                + " delete that secret",
            name,
            secret.getType());
      } else {
        ca =
            mine.withResourceVersion(
                client
                    .secrets()
                    .inNamespace(ns)
                    .resource(restored)
                    .update()
                    .getMetadata()
                    .getResourceVersion());
      }
    } catch (KubernetesClientException e) {
      LOGGER.warn("Cannot write the data-plane CA back into {}: {}", name, e.getMessage());
    }
  }

  /*
   * The CRLs.
   */

  /*
   * The current CA's CRL: signed again when what it lists changes (a certificate revoked, an entry
   * expired), once a quarter of its validity has passed (a PE makes no new connection with a CRL
   * past its nextUpdate: the controller may stop for three quarters of it), and for a new CA. The
   * caller holds caLock.
   */
  private boolean refreshCrl(Instant now) throws GeneralSecurityException {
    var current = ca;
    if (current == null) {
      return false;
    }
    revocations.expire(now);
    var effective = revocations.effective(now);
    var serials =
        effective.stream()
            .map(DataPlaneCertificates.Revocation::getSerial)
            .collect(Collectors.toUnmodifiableList());
    var last = crl;
    var duration = env.getDataTlsCrlDuration();
    if (last != null
        && DataPlaneCertificates.crlOf(last, current.certificate())
        && serials.equals(crlSerials)
        && now.isBefore(
            last.getThisUpdate()
                .toInstant()
                .plus(DataPlaneCertificates.BACKDATE)
                .plus(duration.dividedBy(4)))) {
      return false;
    }
    var number =
        revocations.nextCrlNumber(
            last == null ? BigInteger.ZERO : DataPlaneCertificates.crlNumber(last));
    crl = DataPlaneCertificates.newCrl(current.issued, effective, number, now, now.plus(duration));
    crlSerials = serials;
    LOGGER.info(
        "Data-plane TLS: signed the CA's CRL {}: {} certificate(s) revoked, valid until {}",
        number,
        serials.size(),
        now.plus(duration));
    return true;
  }

  /*
   * Keep the ledger of the revocations in the CA's secret, if it changed: the secret as it is
   * (also while it is held in its deletion: its finalizers stay), its ledger replaced, if no one
   * else wrote it since the controller did (a round checks it first). The caller holds caLock.
   *
   * @return whether the CA's secret has the ledger as it is now
   */
  private boolean persistLedger() {
    var current = ca;
    if (current == null) {
      return false;
    }
    if (!revocations.takeChanged()) {
      return true;
    }
    var name = env.getDataTlsCaSecret();
    Secret secret = null;
    try {
      secret = client.secrets().inNamespace(ns).withName(name).get();
      if (secret == null) {
        throw new IllegalStateException("the secret is gone");
      }
      if (!Objects.equals(secret.getMetadata().getResourceVersion(), current.resourceVersion)) {
        throw new IllegalStateException(
            "someone else wrote the secret since the controller did; it checks it first");
      }
      var data =
          new LinkedHashMap<String, String>(secret.getData() == null ? Map.of() : secret.getData());
      data.put(LEDGER_KEY, Base64.getEncoder().encodeToString(revocations.toBytes()));
      secret.setData(data);
      var updated = client.secrets().inNamespace(ns).resource(secret).update();
      ca = current.withResourceVersion(updated.getMetadata().getResourceVersion());
      if (ledgerFailure != null) {
        LOGGER.info("Data-plane TLS: the revocations are kept in the CA's secret {} again", name);
        ledgerFailure = null;
      }
      checkSize(updated, sizeOf(updated), "the data-plane CA's secret " + name);
      return true;
    } catch (KubernetesClientException | IllegalStateException e) {
      revocations.markChanged();
      var why = e.getMessage();
      if (!why.equals(ledgerFailure)) {
        ledgerFailure = why;
        var message =
            "Cannot keep the data plane's revocations in the CA's secret "
                + name
                + " ("
                + why
                + "): the CRLs published stay as they were until it can (tried again each"
                + " round); the PEs make no new connection once the CRL published expires";
        LOGGER.error(message);
        if (secret != null) {
          event(secret, ICustomResourceEvents.DATA_TLS_REVOCATIONS_NOT_KEPT, "Warning", message);
        }
      }
      return false;
    }
  }

  /* The bytes of a secret's data. */
  private static long sizeOf(Secret secret) {
    long size = 0;
    if (secret.getData() != null) {
      for (var v : secret.getData().values()) {
        size += v == null ? 0 : v.length() / 4 * 3;
      }
    }
    return size;
  }

  /*
   * The CA's secret or the CRLs' config map past half of what an object can hold: a Warning
   * (once per quarter more), before the controller can no longer keep the revocations.
   */
  private void checkSize(HasMetadata resource, long bytes, String what) {
    var quarter = (int) Math.min(4, bytes * 4 / OBJECT_LIMIT);
    synchronized (this) {
      if (quarter < 2 || quarter <= reportedSize) {
        if (quarter < 2 && what.equals(reportedSizeOf)) {
          reportedSize = 0;
        }
        return;
      }
      reportedSize = quarter;
      reportedSizeOf = what;
    }
    var message =
        "The data plane's revocations make "
            + what
            + " "
            + bytes / 1024
            + " KiB of the "
            + OBJECT_LIMIT / 1024
            + " KiB an object can hold ("
            + revocations.revokedCount()
            + " certificates revoked, until they expire): at the limit the controller can no"
            + " longer keep them, and publishes no newer CRL. Fewer jobs deleted or certificates"
            + " replaced within a certificate's validity (certDuration) keep it smaller";
    LOGGER.warn(message);
    event(resource, ICustomResourceEvents.DATA_TLS_REVOCATIONS_LARGE, "Warning", message);
  }

  /*
   * The certificates of the jobs that are gone (deleted while no controller ran, or whose deletion
   * the controller missed): revoked at once. A job counts as gone only if the API server has it
   * not, or as being deleted. The caller holds caLock.
   */
  private void revokeOrphans(Instant now) {
    var known = new java.util.HashSet<String>();
    entries.values().forEach(e -> known.add(e.jobUid));
    unverifiedAtStart.forEach(e -> known.add(e.jobUid));
    synchronized (pendingLock) {
      pending.values().forEach(p -> known.add(p.uid));
      ready.values().forEach(p -> known.add(p.uid));
    }
    var candidates = new java.util.HashSet<>(revocations.jobUids(now));
    candidates.removeAll(known);
    if (candidates.isEmpty()) {
      return;
    }
    var alive =
        client.resources(Job.class, JobList.class).inNamespace(ns).list().getItems().stream()
            .filter(j -> j.getMetadata().getDeletionTimestamp() == null)
            .map(j -> j.getMetadata().getUid())
            .collect(Collectors.toSet());
    for (var uid : candidates) {
      if (alive.contains(uid)) {
        continue;
      }
      var serials = revocations.revokeJob(uid, now, DataPlaneRevocations.CESSATION_OF_OPERATION);
      if (!serials.isEmpty()) {
        LOGGER.info(
            "Data-plane TLS: the job of UID {} is gone: its certificate(s) revoked ({})",
            uid,
            serials.stream().map(b -> b.toString(16)).collect(Collectors.joining(", ")));
      }
    }
  }

  /*
   * Publish the CRLs in their config map, which the PE pods mount: the current CA's, and the last
   * one of each previous CA trusted still. Written again if someone else changed it.
   */
  private void publishCrls(Instant now, X509CRL latest) {
    var current = ca;
    if (current == null || latest == null) {
      return;
    }
    var crls = new ArrayList<X509CRL>();
    crls.add(latest);
    for (var p : stillTrusted(current, now)) {
      crls.add(current.previousCrls.get(CaBundle.fingerprint(p)));
    }
    var pem = DataPlaneCertificates.crlPem(crls);
    var name = env.getDataTlsCrlConfigMap();
    var cm = client.configMaps().inNamespace(ns).withName(name).get();
    if (cm != null) {
      checkSize(cm, pem.length(), "the config map " + name + " of the CRLs");
    }
    var there = cm == null || cm.getData() == null ? null : cm.getData().get(CRL_KEY);
    if (pem.equals(there)) {
      publishedCrls = pem;
      return;
    }
    if (there != null && publishedCrls != null && !there.equals(publishedCrls)) {
      LOGGER.warn(
          "The config map {} of the data plane's CRLs was changed by someone else: written again",
          name);
    }
    if (cm == null) {
      client
          .configMaps()
          .inNamespace(ns)
          .resource(
              new ConfigMapBuilder()
                  .withMetadata(
                      new ObjectMetaBuilder()
                          .withName(name)
                          .withNamespace(ns)
                          .addToLabels(STREAMS_APP_LABEL_KEY, STREAMS_APP_LABEL_VALUE)
                          .addToLabels(STREAMS_SVC_LABEL_KEY, CRL_SVC_LABEL_VALUE)
                          .addToLabels(
                              ProtectedSecrets.PART_OF_LABEL, ProtectedSecrets.PART_OF_VALUE)
                          .build())
                  .withData(Map.of(CRL_KEY, pem))
                  .build())
          .create();
    } else {
      cm.setData(new LinkedHashMap<>(Map.of(CRL_KEY, pem)));
      client.configMaps().inNamespace(ns).resource(cm).update();
    }
    publishedCrls = pem;
    LOGGER.info(
        "Data-plane TLS: published {} CRL(s) in the config map {} (the CA's: {} certificate(s)"
            + " revoked)",
        crls.size(),
        name,
        latest.getRevokedCertificates() == null ? 0 : latest.getRevokedCertificates().size());
  }

  /*
   * Revocation, each round and after a job is deleted: the certificates of jobs that are gone
   * revoked, the CRL signed again if needed, the ledger kept in the CA's secret, then the CRLs
   * published: only a CRL that the ledger has (what a published CRL lists, and its number, a
   * controller that starts has).
   */
  private void maintainRevocations() {
    try {
      X509CRL latest;
      synchronized (caLock) {
        if (ca == null) {
          return;
        }
        var now = now();
        revokeOrphans(now);
        refreshCrl(now);
        if (persistLedger()) {
          durableCrl = crl;
        }
        latest = durableCrl;
      }
      publishCrls(now(), latest);
    } catch (KubernetesClientException | GeneralSecurityException | IllegalStateException e) {
      LOGGER.warn("Data-plane TLS: cannot update the CRLs: {}", e.getMessage());
    }
  }

  /* Revocation soon, on the maintenance thread (one at a time). */
  private void queueRevocations() {
    if (!revocationsQueued.compareAndSet(false, true)) {
      return;
    }
    try {
      executor.execute(
          () -> {
            revocationsQueued.set(false);
            maintainRevocations();
          });
    } catch (java.util.concurrent.RejectedExecutionException ignored) {
      revocationsQueued.set(false);
    }
  }

  /* The config map of the CRLs, with data-plane TLS off: deleted (no PE mounts it). */
  private void deleteCrls() {
    var name = env.getDataTlsCrlConfigMap();
    try {
      var cm = client.configMaps().inNamespace(ns).withName(name).get();
      if (cm == null
          || cm.getMetadata().getLabels() == null
          || !CRL_SVC_LABEL_VALUE.equals(cm.getMetadata().getLabels().get(STREAMS_SVC_LABEL_KEY))) {
        return;
      }
      client.configMaps().inNamespace(ns).withName(name).delete();
      LOGGER.info("Data-plane TLS off: deleted the config map {} of its CRLs", name);
    } catch (KubernetesClientException e) {
      LOGGER.warn(
          "Cannot delete the config map {} of the data plane's CRLs: {}", name, e.getMessage());
    }
  }

  /** The current CA's CRL, as last signed (tests). */
  public Optional<X509CRL> currentCrl() {
    return Optional.ofNullable(crl);
  }

  /** The current CA's CRL that the CA's secret has, the one published (tests). */
  public Optional<X509CRL> durableCrl() {
    return Optional.ofNullable(durableCrl);
  }

  /*
   * Maintenance: the CA, the secrets of the jobs that waited, renewals and the CAs of the jobs'
   * secrets, the listener of the jobs that waited.
   */

  /** Start maintaining: once the REST API serves. */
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
    if (enabled()) {
      watchSecrets();
    }
  }

  public void close() {
    closed = true;
    for (var w : new Watch[] {watch, caWatch}) {
      if (w != null) {
        w.close();
      }
    }
    executor.shutdownNow();
  }

  /*
   * Watch the data plane's secrets: those of the jobs (a field selector on their type) and the
   * CA's (on its name), not the namespace's others (Helm's releases...). A job's secret or the
   * CA's that changes, or goes, is checked (repaired, replaced) at once, on the maintenance
   * thread, not at the next round; until then the job's entry is not given to the pods. The
   * rounds stay, should a watch end.
   */
  private void watchSecrets() {
    if (closed) {
      return;
    }
    try {
      if (watch == null) {
        watch =
            client
                .secrets()
                .inNamespace(ns)
                .withField("type", SECRET_TYPE)
                .watch(watcher("the jobs' secrets", () -> watch = null));
      }
      if (caWatch == null) {
        caWatch =
            client
                .secrets()
                .inNamespace(ns)
                .withField("metadata.name", env.getDataTlsCaSecret())
                .watch(watcher("the CA's secret", () -> caWatch = null));
      }
    } catch (KubernetesClientException e) {
      LOGGER.warn(
          "Data-plane TLS: cannot watch the secrets ({}): their changes are seen at the rounds"
              + " (every {} s); trying again in a minute",
          e.getMessage(),
          maintainPeriod.toSeconds());
      schedule(this::watchSecrets, Duration.ofMinutes(1));
    }
  }

  private Watcher<Secret> watcher(String what, Runnable ended) {
    return new Watcher<Secret>() {
      @Override
      public void eventReceived(Action action, Secret secret) {
        onSecret(action, secret);
      }

      @Override
      public void onClose(WatcherException cause) {
        ended.run();
        if (closed) {
          return;
        }
        LOGGER.info(
            "Data-plane TLS: the watch of {} ended ({}): watching again", what, cause.getMessage());
        schedule(DataPlaneTls.this::watchSecrets, Duration.ofSeconds(1));
      }
    };
  }

  private void schedule(Runnable task, Duration delay) {
    try {
      executor.schedule(task, delay.toMillis(), TimeUnit.MILLISECONDS);
    } catch (java.util.concurrent.RejectedExecutionException ignored) {
      /* Closed. */
    }
  }

  private void onSecret(Watcher.Action action, Secret secret) {
    if (action != Watcher.Action.ADDED
        && action != Watcher.Action.MODIFIED
        && action != Watcher.Action.DELETED) {
      return;
    }
    var name = secret.getMetadata().getName();
    var version = secret.getMetadata().getResourceVersion();
    var gone = action == Watcher.Action.DELETED;
    if (name.equals(env.getDataTlsCaSecret())) {
      var current = ca;
      if (current == null || gone || !Objects.equals(current.resourceVersion, version)) {
        queueRound();
      }
      return;
    }
    /* What the watches select, checked again: a job's secret is of its type. */
    if (!SECRET_TYPE.equals(secret.getType())) {
      return;
    }
    for (var e : entries.values()) {
      if (!e.secretName.equals(name) || (!gone && Objects.equals(e.resourceVersion, version))) {
        continue;
      }
      e.verified = false;
      queueCheck(e.jobName, gone ? "is gone" : "changed");
    }
  }

  /*
   * Check a job's secret soon, on the maintenance thread: one check queued per job, however many
   * changes come meanwhile (the check reads the secret as it is then).
   */
  private void queueCheck(String jobName, String why) {
    if (!checksQueued.add(jobName)) {
      return;
    }
    LOGGER.info("Job {}: its data-plane TLS secret {}: checking it", jobName, why);
    try {
      executor.execute(
          () -> {
            checksQueued.remove(jobName);
            try {
              var e = entries.get(jobName);
              if (e != null) {
                renew(e);
              }
              deliverReady();
            } catch (RuntimeException ex) {
              LOGGER.warn(
                  "Job {}: cannot check its data-plane TLS secret: {}", jobName, ex.getMessage());
            }
          });
    } catch (java.util.concurrent.RejectedExecutionException ignored) {
      checksQueued.remove(jobName);
    }
  }

  /* A round of maintenance soon (one at a time). */
  private void queueRound() {
    if (!roundQueued.compareAndSet(false, true)) {
      return;
    }
    try {
      executor.execute(
          () -> {
            roundQueued.set(false);
            maintainSafely();
          });
    } catch (java.util.concurrent.RejectedExecutionException ignored) {
      roundQueued.set(false);
    }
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
    maintainRevocations();
    deliverReady();
  }

  /*
   * Bring a job's secret up to date: renewed, its CAs updated, repaired if someone changed it; a
   * new one at once if it was deleted, the one that replaced it checked and repaired.
   */
  private void renew(Entry e) {
    var current = ca;
    if (current == null) {
      return;
    }
    synchronized (lockFor(e.jobName)) {
      if (entries.get(e.jobName) != e) {
        return;
      }
      try {
        var secret = client.secrets().inNamespace(ns).withName(e.secretName).get();
        if (secret == null
            || !e.secretUid.equals(secret.getMetadata().getUid())
            || secret.getMetadata().getDeletionTimestamp() != null) {
          replaced(current, e, secret);
          return;
        }
        parse(e, secret);
        checkOrRepair(current, e, secret);
        e.failure = null;
        e.failures = 0;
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
   * The job's secret was deleted, or replaced by another of the same name (another UID): the job
   * gets a good secret at once (ensure: the one of that name checked and repaired, or a new one),
   * and the listener launches again the PEs whose pod mounts another. The caller holds the job's
   * lock.
   */
  private void replaced(Ca current, Entry e, Secret secret) {
    entries.remove(e.jobName, e);
    LOGGER.warn(
        "Job {}: its data-plane TLS secret {} was {}: it gets a good one at once",
        e.jobName,
        e.secretName,
        secret == null || secret.getMetadata().getDeletionTimestamp() != null
            ? "deleted"
            : "replaced by another of the same name");
    Job job;
    try {
      job = client.resources(Job.class, JobList.class).inNamespace(ns).withName(e.jobName).get();
    } catch (KubernetesClientException ex) {
      /* The job may be alive: its certificates revoked after the switch delay, as replaced. */
      superseded(current, e, null, e.certificate, now());
      failed(e.jobName, e.jobUid, null, ex);
      return;
    }
    if (job == null
        || !e.jobUid.equals(job.getMetadata().getUid())
        || job.getMetadata().getDeletionTimestamp() != null) {
      /*
       * The job is gone or being deleted (the garbage collector deletes its secret first in a
       * foreground deletion): its certificates revoked at once.
       */
      var serials = revokeJobNow(e.jobUid, e, now());
      if (!serials.isEmpty()) {
        LOGGER.info(
            "Job {} is gone or being deleted (its data-plane TLS secret went first): its"
                + " certificate(s) revoked at once ({})",
            e.jobName,
            serials.stream().map(b -> b.toString(16)).collect(Collectors.joining(", ")));
      }
      queueRevocations();
      return;
    }
    /* The certificates the job had: revoked once the switch delay has passed, as replaced ones. */
    superseded(current, e, null, e.certificate, now());
    try {
      ensure(job, e.jobId);
    } catch (IllegalStateException | KubernetesClientException | GeneralSecurityException ex) {
      failed(e.jobName, e.jobUid, job, ex);
      return;
    }
    synchronized (pendingLock) {
      ready.put(e.jobName, new Pending(e.jobUid, retryFirst, Instant.EPOCH));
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
    if (job != null) {
      event(job, ICustomResourceEvents.JOB_DATA_TLS_FAILURE, "Warning", message);
    } else {
      event(name, uid, ICustomResourceEvents.JOB_DATA_TLS_FAILURE, message);
    }
  }

  /* A Warning event on the job of that name and UID, if it is still there. */
  private void event(String name, String uid, String reason, String message) {
    try {
      var job = client.resources(Job.class, JobList.class).inNamespace(ns).withName(name).get();
      if (job == null || !uid.equals(job.getMetadata().getUid())) {
        return;
      }
      event(job, reason, "Warning", message);
    } catch (RuntimeException ex) {
      LOGGER.warn("Job {}: cannot report it: {}", name, ex.getMessage());
    }
  }

  private void event(HasMetadata resource, String reason, String type, String message) {
    try {
      EventUtils.sendEvent(client, COMPONENT_NAME, ns, resource, reason, type, message);
    } catch (RuntimeException ex) {
      LOGGER.warn(
          "{} {}: cannot report it: {}",
          resource.getKind(),
          resource.getMetadata().getName(),
          ex.getMessage());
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
    event(
        job,
        ICustomResourceEvents.JOB_DATA_TLS_ISSUED,
        "Normal",
        "The job has its data-plane TLS certificate: its PEs that waited get their pod, and the"
            + " others are launched again with it");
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
   * When the controller starts, before it serves its API: removes the transport key of Streams from
   * the jobs' config maps; with data-plane TLS on, reads the secrets of the jobs that an earlier
   * controller launched (they have an ID), reads or makes the CA (a CA that no job's secret trusts
   * is replaced), checks the jobs' secrets against it (repaired if not as they should be), and
   * registers them. A running job without a secret waits for it (its new PEs wait for their pod)
   * and gets it at the first round of maintenance. Throws KubernetesClientException if the API
   * server cannot list the jobs.
   */
  public void load() {
    /* Never caLock while a job's lock is taken (ensure() takes them the other way). */
    synchronized (loadLock) {
      if (loaded) {
        return;
      }
      var jobs = client.resources(Job.class, JobList.class).inNamespace(ns).list().getItems();
      for (var job : jobs) {
        stripLegacyKeys(job);
      }
      if (!enabled()) {
        loaded = true;
        LOGGER.info("Data-plane TLS off");
        deleteCrls();
        return;
      }
      List<Map.Entry<Entry, Secret>> found = new ArrayList<>();
      List<Job> missing = new ArrayList<>();
      for (var job : jobs) {
        if (job.getSpec() == null || job.getSpec().getId() == null) {
          continue;
        }
        var deleted = job.getMetadata().getDeletionTimestamp() != null;
        try {
          var raw = readUnchecked(job, job.getSpec().getId(), deleted);
          if (raw.isPresent() && deleted) {
            /* Deleted: its secret goes with it; known, not checked. */
            entries.put(raw.get().getKey().jobName, raw.get().getKey());
          } else if (raw.isPresent()) {
            found.add(raw.get());
          } else if (!deleted) {
            missing.add(job);
          }
        } catch (IllegalStateException | KubernetesClientException e) {
          if (!deleted) {
            missing.add(job);
          }
        }
      }
      var startEntries =
          found.stream().map(Map.Entry::getKey).collect(Collectors.toUnmodifiableList());
      /*
       * The CA, decided with these secrets; an API server that does not answer is asked again
       * before anything is decided, and if it still does not, the CA is decided later with the
       * same secrets (never as if no job had one).
       */
      for (int attempt = 1; ; attempt++) {
        try {
          synchronized (caLock) {
            if (ca == null) {
              ca = startCa(startEntries);
            }
          }
          break;
        } catch (KubernetesClientException e) {
          if (attempt >= CA_READ_ATTEMPTS || lasting(e)) {
            LOGGER.error(
                "Data-plane TLS: cannot read the CA's secret ({}): the jobs wait for it, tried"
                    + " again at the next rounds",
                e.getMessage());
            unverifiedAtStart = startEntries;
            break;
          }
          LOGGER.warn(
              "Data-plane TLS: cannot read the CA's secret ({}): trying again", e.getMessage());
          try {
            Thread.sleep(retryFirst.toMillis() * attempt / 5);
          } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            unverifiedAtStart = startEntries;
            break;
          }
        } catch (IllegalStateException | GeneralSecurityException e) {
          LOGGER.error("Data-plane TLS: no CA yet ({}): the jobs wait for it", e.getMessage());
          unverifiedAtStart = startEntries;
          break;
        }
      }
      int read = 0;
      int later = 0;
      for (var f : found) {
        var entry = f.getKey();
        synchronized (lockFor(entry.jobName)) {
          try {
            if (ca == null) {
              throw new IllegalStateException("the data-plane CA is not available");
            }
            checkOrRepair(ca, entry, f.getValue());
            entries.put(entry.jobName, entry);
            read += 1;
          } catch (IllegalStateException | KubernetesClientException | GeneralSecurityException e) {
            LOGGER.warn(
                "Job {}: its data-plane TLS secret cannot be checked now ({}): tried again",
                entry.jobName,
                e.getMessage());
            later += 1;
            synchronized (pendingLock) {
              pending.put(entry.jobName, new Pending(entry.jobUid, retryFirst, Instant.EPOCH));
            }
          }
        }
      }
      for (var job : missing) {
        synchronized (pendingLock) {
          pending.put(
              job.getMetadata().getName(),
              new Pending(job.getMetadata().getUid(), retryFirst, Instant.EPOCH));
        }
      }
      loaded = true;
      LOGGER.info(
          "Data-plane TLS on: {} jobs' secrets read and checked, {} to issue at the first round",
          read,
          missing.size() + later);
      /*
       * Revocation: the certificates the jobs hold (those of an earlier version, without a
       * ledger, too); those of the jobs deleted while no controller ran, revoked; the CRL signed
       * and published before any new PE needs it.
       */
      var current = ca;
      if (current != null) {
        for (var e : entries.values()) {
          if (e.verified) {
            hold(current, e);
          }
        }
        maintainRevocations();
      }
    }
  }

  /*
   * The transport key of Streams (transportSecurityType, before data-plane TLS) in the job's config
   * map: removed. The PEs that still run with it keep their connections; new ones of theirs fail.
   */
  private void stripLegacyKeys(Job job) {
    var name = job.getMetadata().getName();
    try {
      var cm = client.configMaps().inNamespace(ns).withName(name).get();
      if (cm == null || cm.getData() == null) {
        return;
      }
      if (LEGACY_CONFIG_MAP_KEYS.stream().noneMatch(cm.getData()::containsKey)) {
        return;
      }
      LEGACY_CONFIG_MAP_KEYS.forEach(cm.getData()::remove);
      client.configMaps().inNamespace(ns).resource(cm).update();
      LOGGER.warn(
          "Job {}: removed the transport key and certificate of Streams from its config map", name);
    } catch (KubernetesClientException e) {
      LOGGER.warn(
          "Job {}: cannot remove the transport key of Streams from its config map: {}",
          name,
          e.getMessage());
    }
  }

  /**
   * A deleted job: its secret goes with it (garbage collector), and its certificate is revoked at
   * once (the CRL published soon): the import ports of the other jobs refuse its key from then on.
   */
  public void forget(Job job) {
    var name = job.getMetadata().getName();
    var uid = job.getMetadata().getUid();
    var e = entries.get(name);
    if (e != null && e.getJobUid().equals(uid)) {
      entries.remove(name, e);
    }
    if (enabled() && uid != null) {
      var serials = revokeJobNow(uid, e, now());
      if (!serials.isEmpty()) {
        LOGGER.info(
            "Job {} deleted: its data-plane TLS certificate(s) revoked ({})",
            name,
            serials.stream().map(b -> b.toString(16)).collect(Collectors.joining(", ")));
      }
      queueRevocations();
    }
    removePending(name, uid);
    synchronized (pendingLock) {
      var r = ready.get(name);
      if (r != null && r.uid.equals(uid)) {
        ready.remove(name);
      }
    }
    if (uid != null) {
      reportedRequired.remove(uid);
    }
  }

  /** Forget everything (tests: between controllers). */
  public void clear() {
    entries.clear();
    revocations.clear();
    crl = null;
    durableCrl = null;
    crlSerials = List.of();
    publishedCrls = null;
    synchronized (pendingLock) {
      pending.clear();
      ready.clear();
    }
    synchronized (caLock) {
      ca = null;
    }
  }
}
