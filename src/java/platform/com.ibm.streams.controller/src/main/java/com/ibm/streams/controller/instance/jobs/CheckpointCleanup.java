/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.instance.jobs;

import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_APP_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_APP_LABEL_VALUE;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_JOB_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_SVC_CHECKPOINT_CLEANUP_LABEL_VALUE;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_SVC_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceEvents.CHECKPOINTS_DELETED;
import static com.ibm.streams.controller.crds.ICustomResourceEvents.CHECKPOINT_CLEANUP;
import static com.ibm.streams.controller.crds.ICustomResourceEvents.CHECKPOINT_CLEANUP_FAILURE;
import static java.net.HttpURLConnection.HTTP_CONFLICT;

import com.ibm.streams.controller.crds.jobs.Job;
import com.ibm.streams.controller.crds.jobs.JobList;
import com.ibm.streams.controller.crds.jobs.JobStore;
import com.ibm.streams.controller.crds.pes.ProcessingElementSpec;
import com.ibm.streams.controller.crds.pes.ProcessingElementStore;
import com.ibm.streams.controller.k8s.pods.EPodPhase;
import com.ibm.streams.controller.k8s.pods.PodStore;
import com.ibm.streams.controller.k8s.utils.EventUtils;
import com.ibm.streams.controller.utils.CommonEnvironment;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.batch.v1.JobCondition;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/*
 * Deletes the checkpoints of a deleted job from its checkpoint store, and only those of a deleted
 * job. A PE cannot tell its job's deletion from its pod's (both are a SIGTERM), so the controller
 * does it: once the job is gone and none of its pods runs, it creates a Kubernetes Job that mounts
 * the job's claim as the PEs do and deletes <mount path>/kubernetes/<namespace>/<job ID>
 * (CheckpointRecord).
 *
 * Only checkpoint stores on a persistent volume claim are cleaned up. A host path is on the nodes
 * the PEs ran on, which the controller does not know once they are gone, and the Redis store would
 * need the servers' passwords from the job's restricted properties: their checkpoints stay.
 *
 * A restart of the controller must not lose a cleanup, even when the job is deleted while no
 * controller runs, and a job's deletion must not wait for a controller (no finalizer: a job would
 * stay in Terminating, its PEs running, while the controller is down or uninstalled). So the
 * cleanup is recorded before the job can be deleted: when the job gets its ID, the controller
 * creates the record, a config map that the job does not own, named as the cleanup Job will be. A
 * controller that starts reads the records (before it launches any job: a new job must not get
 * the ID of a deleted job whose checkpoints are still there), and resumes them:
 *
 *  - a record whose job exists waits for the job's deletion;
 *  - a record whose job is gone (by UID), with no PE and no running pod left of it or of another
 *    deleted job with its ID (a pod that terminates may still write to the directory), no running
 *    job with its ID, and whose claim exists: the controller creates the cleanup Job (once: its name
 *    is the record's), with an event and a log line;
 *  - a record whose cleanup Job exists: the controller waits for it to finish, reports how it
 *    finished (an event and a log line), then deletes the record. A failed cleanup is reported and
 *    not tried again (the Job tried BACKOFF_LIMIT times): its checkpoints are deleted by hand.
 *
 * The controller checks the records every CHECK_SECONDS, against its stores (no request to the API
 * server while nothing is due) and, for a cleanup Job that runs, the Job's status.
 */
public class CheckpointCleanup {

  private static final Logger LOGGER = LoggerFactory.getLogger(CheckpointCleanup.class);
  private static final String COMPONENT_NAME = "streams-job-controller";
  /* How often the records are checked. */
  static final long CHECK_SECONDS = 2;
  /* How often a cleanup that waits for pods, or an error that repeats, is logged again. */
  private static final Duration REPORT_INTERVAL = Duration.ofMinutes(5);

  private enum State {
    /* The record exists: the job runs, or its cleanup waits for its pods. */
    RECORDED,
    /* The cleanup Job exists and has not finished. */
    RUNNING,
    /* The cleanup is over and reported: its record is deleted (again, if that failed). */
    FINISHED
  }

  private static final class Cleanup {
    final CheckpointRecord record;
    State state;
    /* False while the record could not be created: it is tried again. */
    boolean persisted;
    /* When the controller last logged that the cleanup waits, or that it failed. */
    Instant reported;
    String reportedReason;

    Cleanup(CheckpointRecord record, State state, boolean persisted) {
      this.record = record;
      this.state = state;
      this.persisted = persisted;
    }
  }

  private final KubernetesClient client;
  private final String ns;
  private final CommonEnvironment env;
  private final JobStore jobStore;
  private final ProcessingElementStore peStore;
  private final PodStore podStore;
  private final ScheduledExecutorService executor;
  /* Record name -> cleanup. Guarded by this. */
  private final Map<String, Cleanup> cleanups;
  /*
   * The highest job ID of the records read at start or created since. Written under this, read by
   * the job controller without it.
   */
  private volatile BigInteger maxJobId;
  private boolean loaded;
  private volatile boolean started;
  /* When an error of all the cleanups (reading the records or the Jobs) was last logged. */
  private Instant errorReported;

  public CheckpointCleanup(
      KubernetesClient client,
      String ns,
      CommonEnvironment env,
      JobStore jobStore,
      ProcessingElementStore peStore,
      PodStore podStore) {
    this.client = client;
    this.ns = ns;
    this.env = env;
    this.jobStore = jobStore;
    this.peStore = peStore;
    this.podStore = podStore;
    this.cleanups = new TreeMap<>();
    this.maxJobId = BigInteger.ONE.negate();
    this.executor =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              var t = new Thread(r, "checkpoint-cleanup");
              t.setDaemon(true);
              return t;
            });
  }

  /*
   * Read the records and cleanup Jobs: called when the controller starts, before the job
   * controller launches any job. If it fails, the checks try again, and until then no cleanup runs.
   */
  public synchronized void load() {
    if (loaded) {
      return;
    }
    try {
      var jobs =
          client.batch().v1().jobs().inNamespace(ns)
              .withLabel(STREAMS_APP_LABEL_KEY, STREAMS_APP_LABEL_VALUE)
              .withLabel(STREAMS_SVC_LABEL_KEY, STREAMS_SVC_CHECKPOINT_CLEANUP_LABEL_VALUE).list()
              .getItems().stream()
              .map(j -> j.getMetadata().getName())
              .collect(Collectors.toSet());
      var records =
          client
              .configMaps()
              .inNamespace(ns)
              .withLabel(STREAMS_APP_LABEL_KEY, STREAMS_APP_LABEL_VALUE)
              .withLabel(STREAMS_SVC_LABEL_KEY, STREAMS_SVC_CHECKPOINT_CLEANUP_LABEL_VALUE)
              .list()
              .getItems();
      for (var cm : records) {
        if (cm.getMetadata().getDeletionTimestamp() != null) {
          continue;
        }
        CheckpointRecord record;
        try {
          record = CheckpointRecord.fromConfigMap(cm, ns);
        } catch (IllegalArgumentException e) {
          LOGGER.error(
              "The checkpoint record {} is not valid, it is ignored: {}",
              cm.getMetadata().getName(),
              e.getMessage());
          continue;
        }
        var state = jobs.contains(record.getName()) ? State.RUNNING : State.RECORDED;
        cleanups.putIfAbsent(record.getName(), new Cleanup(record, state, true));
        maxJobId = maxJobId.max(record.getJobId());
      }
      loaded = true;
      LOGGER.info(
          "{} checkpoint record(s), {} with a cleanup Job",
          cleanups.size(),
          cleanups.values().stream().filter(c -> c.state == State.RUNNING).count());
    } catch (KubernetesClientException e) {
      reportError(
          "Cannot read the checkpoint records and cleanup Jobs: the checkpoints of deleted jobs"
              + " are not deleted until it can",
          e);
    }
  }

  /*
   * Log an error of all the cleanups, at most every REPORT_INTERVAL.
   */
  private void reportError(String what, Exception e) {
    var now = Instant.now();
    if (errorReported == null
        || Duration.between(errorReported, now).compareTo(REPORT_INTERVAL) >= 0) {
      LOGGER.error("{}: {}", what, e.getMessage());
      errorReported = now;
    }
  }

  /*
   * The lowest ID a new job may get: past the IDs of the records, whose checkpoints may still be in
   * a store. Two jobs with the same ID would share their checkpoint directory.
   */
  public BigInteger nextJobId() {
    return maxJobId.add(BigInteger.ONE);
  }

  /*
   * Start the checks, once the stores hold the first lists of the resources (JobRecovery): a job
   * missing from an incomplete store is not a deleted job.
   */
  public synchronized void start() {
    if (started) {
      return;
    }
    started = true;
    executor.scheduleWithFixedDelay(this::check, 0, CHECK_SECONDS, TimeUnit.SECONDS);
  }

  /*
   * Record the checkpoints of a job that has an ID, if they are on a claim: the job launcher calls
   * it when the job gets its ID, the recovery for the jobs found at start.
   */
  public void record(Job job) {
    executor.execute(() -> ensureRecord(job));
  }

  /*
   * The job is deleted: record its checkpoints if that was not done (a job deleted as it got its
   * ID), and check at once.
   */
  public void jobDeleted(Job job) {
    executor.execute(
        () -> {
          if (!ensureRecord(job) && job.getSpec().getId() != null) {
            describeStore(job)
                .ifPresent(
                    store ->
                        LOGGER.info(
                            "The checkpoints of job {} (ID {}), if any, stay in {}: only those"
                                + " on a persistent volume claim are deleted with their job",
                            job.getMetadata().getName(),
                            job.getSpec().getId(),
                            store));
          }
          if (started) {
            check();
          }
        });
  }

  /*
   * The checkpoint store of a job that is not a claim, for the log.
   */
  private Optional<String> describeStore(Job job) {
    var store =
        Optional.ofNullable(job.getSpec().getProcessingElement())
            .map(ProcessingElementSpec::getCheckpointDataStore);
    if (store.map(s -> s.getRedis() != null).orElse(false)) {
      return Optional.of("the Redis service " + store.get().getRedis().getService());
    }
    if (store.map(s -> s.getFileSystem() != null).orElse(false)) {
      var path =
          Optional.ofNullable(store.get().getFileSystem().getPath()).or(env::getCheckpointPath);
      return path.map(p -> "the host path " + p + " of the nodes its PEs ran on");
    }
    return env.getCheckpointPath().map(p -> "the host path " + p + " of the nodes its PEs ran on");
  }

  /*
   * True if the job's checkpoints are recorded (now or before).
   */
  private synchronized boolean ensureRecord(Job job) {
    Optional<CheckpointRecord> record;
    try {
      record = CheckpointRecord.of(job, ns);
    } catch (IllegalArgumentException e) {
      LOGGER.error(
          "The checkpoints of job {} cannot be deleted with it: {}",
          job.getMetadata().getName(),
          e.getMessage());
      return false;
    }
    if (record.isEmpty()) {
      return false;
    }
    var name = record.get().getName();
    if (cleanups.containsKey(name)) {
      return true;
    }
    var cleanup = new Cleanup(record.get(), State.RECORDED, false);
    cleanups.put(name, cleanup);
    maxJobId = maxJobId.max(record.get().getJobId());
    persist(cleanup);
    return true;
  }

  private void persist(Cleanup cleanup) {
    var record = cleanup.record;
    try {
      client.configMaps().inNamespace(ns).resource(record.toConfigMap()).create();
      LOGGER.info(
          "Job {} (ID {}) checkpoints to {}: they are deleted once the job is deleted (record {})",
          record.getJobName(),
          record.getJobId(),
          record.describe(),
          record.getName());
    } catch (KubernetesClientException e) {
      if (e.getCode() != HTTP_CONFLICT) {
        reportError(cleanup, "Cannot record the checkpoints of job " + record.getJobName(), e);
        return;
      }
    }
    cleanup.persisted = true;
  }

  /*
   * Check every cleanup: create the Jobs that are due, report those that finished.
   */
  private synchronized void check() {
    try {
      load();
      if (!loaded) {
        return;
      }
      for (var cleanup : List.copyOf(cleanups.values())) {
        if (cleanup.state == State.FINISHED) {
          forget(cleanup);
          continue;
        }
        if (!cleanup.persisted) {
          persist(cleanup);
        }
        if (cleanup.state == State.RECORDED) {
          checkRecorded(cleanup);
        }
      }
      if (cleanups.values().stream().anyMatch(c -> c.state == State.RUNNING)) {
        checkRunning();
      }
    } catch (RuntimeException e) {
      LOGGER.error("Cannot check the checkpoint cleanups", e);
    }
  }

  private static String uidOf(HasMetadata resource) {
    return resource.getMetadata().getUid();
  }

  private static String ownerUidOf(HasMetadata resource) {
    var refs = resource.getMetadata().getOwnerReferences();
    return refs == null || refs.isEmpty() ? null : refs.get(0).getUid();
  }

  private boolean jobExists(String uid) {
    return jobStore.values().stream().anyMatch(j -> uid.equals(uidOf(j)));
  }

  /*
   * A pod that may still write to the directory of the jobs named jobNames, of ID jobId: it has one
   * of their names and has not ended, and its PE does not belong to a job that runs with another ID
   * (a job of that name created since).
   */
  private boolean mayWrite(Pod pod, Set<String> jobNames, BigInteger jobId) {
    var labels = pod.getMetadata().getLabels();
    if (labels == null || !jobNames.contains(labels.get(STREAMS_JOB_LABEL_KEY))) {
      return false;
    }
    var phase = pod.getStatus() == null ? null : pod.getStatus().getPhase();
    if (EPodPhase.Succeeded.name().equals(phase) || EPodPhase.Failed.name().equals(phase)) {
      return false;
    }
    var refs = pod.getMetadata().getOwnerReferences();
    if (refs == null || refs.isEmpty()) {
      return true;
    }
    var pe = peStore.getPeWithNameAndUid(refs.get(0).getName(), refs.get(0).getUid());
    if (pe.isEmpty()) {
      return true;
    }
    var jobUid = ownerUidOf(pe.get());
    var job =
        jobUid == null
            ? Optional.<Job>empty()
            : jobStore.values().stream().filter(j -> jobUid.equals(uidOf(j))).findAny();
    return job.map(j -> jobId.equals(j.getSpec().getId())).orElse(true);
  }

  /*
   * Log that the cleanup waits, once for each reason and then every REPORT_INTERVAL.
   */
  private void reportWait(Cleanup cleanup, String reason) {
    var now = Instant.now();
    if (!reason.equals(cleanup.reportedReason)
        || cleanup.reported == null
        || Duration.between(cleanup.reported, now).compareTo(REPORT_INTERVAL) >= 0) {
      LOGGER.info(
          "Job {} (ID {}) is deleted: its checkpoints are deleted once {}",
          cleanup.record.getJobName(),
          cleanup.record.getJobId(),
          reason);
      cleanup.reported = now;
      cleanup.reportedReason = reason;
    }
  }

  private void reportError(Cleanup cleanup, String what, Exception e) {
    var now = Instant.now();
    if (cleanup.reported == null
        || !what.equals(cleanup.reportedReason)
        || Duration.between(cleanup.reported, now).compareTo(REPORT_INTERVAL) >= 0) {
      LOGGER.error("{}: {}", what, e.getMessage());
      cleanup.reported = now;
      cleanup.reportedReason = what;
    }
  }

  private void sendEvent(CheckpointRecord record, String reason, String type, String message) {
    try {
      EventUtils.sendEvent(
          client, COMPONENT_NAME, ns, record.toJobReference(), reason, type, message);
    } catch (KubernetesClientException e) {
      LOGGER.warn("Cannot report {} for job {}: {}", reason, record.getJobName(), e.getMessage());
    }
  }

  private void checkRecorded(Cleanup cleanup) {
    var record = cleanup.record;
    if (jobExists(record.getJobUid())) {
      cleanup.reportedReason = null;
      return;
    }
    var sameId =
        jobStore.values().stream()
            .filter(j -> record.getJobId().equals(j.getSpec().getId()))
            .map(j -> j.getMetadata().getName())
            .findAny();
    if (sameId.isPresent()) {
      reportWait(
          cleanup,
          "job " + sameId.get() + ", which has its ID and so its directory, is deleted too");
      return;
    }
    /*
     * The PEs and the pods that may still write to the directory: those of the job, and of any
     * other deleted job with the same ID (the directory is theirs too).
     */
    var sharing =
        cleanups.values().stream()
            .map(c -> c.record)
            .filter(r -> r.getJobId().equals(record.getJobId()))
            .collect(Collectors.toList());
    var uids = sharing.stream().map(CheckpointRecord::getJobUid).collect(Collectors.toSet());
    var names = sharing.stream().map(CheckpointRecord::getJobName).collect(Collectors.toSet());
    var pes = peStore.values().stream().filter(pe -> uids.contains(ownerUidOf(pe))).count();
    var pods =
        podStore.values().stream().filter(p -> mayWrite(p, names, record.getJobId())).count();
    if (pes > 0 || pods > 0) {
      reportWait(
          cleanup,
          pes + " PE(s) and " + pods + " running pod(s) that may write to its directory are gone");
      return;
    }
    try {
      /*
       * The stores lag behind the API server: ask it before anything is deleted.
       */
      var job =
          client.resources(Job.class, JobList.class).inNamespace(ns).withName(record.getJobName());
      var live = job.get();
      if (live != null && record.getJobUid().equals(uidOf(live))) {
        return;
      }
      var claim = client.persistentVolumeClaims().inNamespace(ns).withName(record.getClaim()).get();
      if (claim == null || claim.getMetadata().getDeletionTimestamp() != null) {
        var message =
            "No checkpoint to delete: the claim "
                + record.getClaim()
                + " of "
                + record.getDirectory()
                + " is "
                + (claim == null ? "gone" : "being deleted");
        LOGGER.info("Job {} (ID {}): {}", record.getJobName(), record.getJobId(), message);
        sendEvent(record, CHECKPOINT_CLEANUP, "Normal", message);
        forget(cleanup);
        return;
      }
      try {
        client.batch().v1().jobs().inNamespace(ns).resource(record.toJob(env)).create();
      } catch (KubernetesClientException e) {
        if (e.getCode() != HTTP_CONFLICT) {
          throw e;
        }
      }
      cleanup.state = State.RUNNING;
      cleanup.reportedReason = null;
      var message =
          "Job deleted: deleting its checkpoints, "
              + record.describe()
              + ", Job "
              + record.getName();
      LOGGER.info("Job {} (ID {}): {}", record.getJobName(), record.getJobId(), message);
      sendEvent(record, CHECKPOINT_CLEANUP, "Normal", message);
    } catch (KubernetesClientException e) {
      reportError(
          cleanup, "Cannot start the deletion of the checkpoints of job " + record.getJobName(), e);
    }
  }

  private static Optional<JobCondition> condition(
      io.fabric8.kubernetes.api.model.batch.v1.Job job, String type) {
    if (job.getStatus() == null || job.getStatus().getConditions() == null) {
      return Optional.empty();
    }
    return job.getStatus().getConditions().stream()
        .filter(c -> type.equals(c.getType()) && "True".equals(c.getStatus()))
        .findFirst();
  }

  private void checkRunning() {
    Map<String, io.fabric8.kubernetes.api.model.batch.v1.Job> jobs;
    try {
      jobs =
          client.batch().v1().jobs().inNamespace(ns)
              .withLabel(STREAMS_APP_LABEL_KEY, STREAMS_APP_LABEL_VALUE)
              .withLabel(STREAMS_SVC_LABEL_KEY, STREAMS_SVC_CHECKPOINT_CLEANUP_LABEL_VALUE).list()
              .getItems().stream()
              .collect(
                  Collectors.toMap(
                      j -> j.getMetadata().getName(), Function.identity(), (a, b) -> a));
    } catch (KubernetesClientException e) {
      reportError("Cannot read the checkpoint cleanup Jobs", e);
      return;
    }
    for (var cleanup : List.copyOf(cleanups.values())) {
      if (cleanup.state != State.RUNNING) {
        continue;
      }
      var record = cleanup.record;
      var job = jobs.get(record.getName());
      if (job == null) {
        LOGGER.warn(
            "The cleanup Job {} of the checkpoints of job {} is gone before it finished",
            record.getName(),
            record.getJobName());
        forget(cleanup);
      } else if (condition(job, "Complete").isPresent()) {
        var message = "Deleted the checkpoints of the job, " + record.describe();
        LOGGER.info(
            "Job {} (ID {}): {} (Job {})",
            record.getJobName(),
            record.getJobId(),
            message,
            record.getName());
        sendEvent(record, CHECKPOINTS_DELETED, "Normal", message);
        forget(cleanup);
      } else {
        var failed = condition(job, "Failed");
        if (failed.isPresent()) {
          var message =
              "Cannot delete the checkpoints of the job, "
                  + record.describe()
                  + ": Job "
                  + record.getName()
                  + " failed ("
                  + Objects.toString(failed.get().getReason(), "")
                  + ": "
                  + Objects.toString(failed.get().getMessage(), "")
                  + "); delete them by hand";
          LOGGER.error("Job {} (ID {}): {}", record.getJobName(), record.getJobId(), message);
          sendEvent(record, CHECKPOINT_CLEANUP_FAILURE, "Warning", message);
          forget(cleanup);
        }
      }
    }
  }

  /*
   * The cleanup is over and reported: delete its record, or try again at the next check.
   */
  private void forget(Cleanup cleanup) {
    cleanup.state = State.FINISHED;
    try {
      client.configMaps().inNamespace(ns).withName(cleanup.record.getName()).delete();
      cleanups.remove(cleanup.record.getName());
    } catch (KubernetesClientException e) {
      reportError(cleanup, "Cannot delete the checkpoint record " + cleanup.record.getName(), e);
    }
  }

  public void close() {
    executor.shutdownNow();
  }
}
