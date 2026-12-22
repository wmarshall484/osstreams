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

package com.ibm.streams.controller.instance.jobs;

import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_LAUNCH_COUNT_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceEvents.BUNDLE_NOT_PINNED;
import static com.ibm.streams.controller.crds.ICustomResourceEvents.BUNDLE_PIN_FAILURE;
import static com.ibm.streams.controller.crds.ICustomResourceEvents.JOB_SUBMISSION_FAILURE;
import static com.ibm.streams.controller.crds.ICustomResourceEvents.PE_API_TOKEN_RELAUNCH;
import static com.ibm.streams.controller.crds.ICustomResourceEvents.PE_DATA_TLS_RELAUNCH;
import static com.ibm.streams.controller.crds.ICustomResourceEvents.PE_TLS_RELAUNCH;
import static com.ibm.streams.controller.crds.jobs.EJobSubmissionStatus.Submitting;

import com.ibm.streams.controller.bundle.oci.PinResolution;
import com.ibm.streams.controller.crds.jobs.Job;
import com.ibm.streams.controller.crds.jobs.JobStore;
import com.ibm.streams.controller.crds.jobs.fsm.JobStateMachine;
import com.ibm.streams.controller.crds.pes.ProcessingElementStore;
import com.ibm.streams.controller.crds.pes.instance.IProcessingElementCoordinator;
import com.ibm.streams.controller.crds.prs.ParallelRegionReconciler;
import com.ibm.streams.controller.crds.prs.ParallelRegionStore;
import com.ibm.streams.controller.events.GenericEventQueueConsumer;
import com.ibm.streams.controller.k8s.pods.EPodPhase;
import com.ibm.streams.controller.k8s.pods.PodFactory;
import com.ibm.streams.controller.k8s.pods.PodStore;
import com.ibm.streams.controller.k8s.pods.pes.ProcessingElementRelauncher;
import com.ibm.streams.controller.k8s.pods.pes.fsm.PodStateMachine;
import com.ibm.streams.controller.k8s.utils.EventUtils;
import com.ibm.streams.controller.tls.DataPlaneTls;
import com.ibm.streams.controller.utils.CommonEnvironment;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/*
 * Resumes the jobs that a controller finds when it starts: a restart of the controller must neither
 * lose nor break them. The controller keeps the state of a submission in memory only, so the jobs
 * that have an ID (an earlier controller launched them) are resumed here, once every controller has
 * processed its first list of the resources:
 *
 *  - a job being deleted is left to its deletion, which completes without the controller;
 *  - the checkpoints of every job are recorded, to be deleted with the job (CheckpointCleanup), if
 *    the previous controller did not; the cleanups of deleted jobs start once the stores are
 *    complete;
 *  - a job being submitted (its first generation or a width change) is submitted again with the
 *    same generation: the launcher builds the generation's model again, keeps the resources of the
 *    generation that exist and creates those that are missing, then the job state machine starts
 *    over (JobLauncher.resume);
 *  - the pod state machine learns the job and creates the pods its PEs miss; running pods are left
 *    alone;
 *  - a running job whose bundle comes from an OCI registry and that an earlier controller did not
 *    pin is pinned first, given evidence that the bundle is the one its PEs run
 *    (JobLauncher.pinBundle): its PE pods pull that bundle by digest from then on;
 *  - a PE whose pod ended while no controller ran is launched again, as the pod controller would
 *    have done (at once, or after its backoff: ProcessingElementRelauncher); a PE that waited to be
 *    launched again is launched at the time the previous controller set;
 *  - widths asked for while no controller ran are applied once the job is submitted;
 *  - a PE of a running job whose pod's TLS is not the controller's (an upgrade turned TLS on or
 *    off), or whose pod has another token of the REST APIs than its job's (an upgrade to job
 *    tokens: it has the instance's; or the job got a new token), is launched again, whatever its
 *    restart policy and without counting a failure: its calls to the REST APIs and the repository
 *    would get no answer, or it would keep a token that reaches every job. (The consistent region
 *    operators of such jobs were replaced before: ConsistentRegionOperatorController.)
 */
public class JobRecovery {

  private static final Logger LOGGER = LoggerFactory.getLogger(JobRecovery.class);
  private static final String COMPONENT_NAME = "streams-job-controller";
  /*
   * How often to report a controller that has not processed its first list yet. Jobs are not
   * resumed before every controller has: from incomplete stores, the recovery would create PEs,
   * pods and services that exist.
   */
  private static final long FIRST_LIST_WARNING_SECONDS = 120;
  /*
   * A job that cannot be resumed (its bundle cannot be loaded, the API server fails) is tried
   * again, after this delay times the number of attempts, at most MAX_RETRY_DELAY_SECONDS.
   */
  private static final long RETRY_DELAY_SECONDS = 10;
  private static final long MAX_RETRY_DELAY_SECONDS = 60;
  /*
   * How long a pin may take to reach the job store before the job's pods are created.
   */
  private static final long PIN_WAIT_SECONDS = 10;

  private final KubernetesClient client;
  private final String ns;
  private final JobStore jobStore;
  private final JobLauncher jobLauncher;
  private final JobStateMachine jobStateMachine;
  private final PodStateMachine podStateMachine;
  private final ParallelRegionReconciler prReconciler;
  private final ParallelRegionStore prStore;
  private final ProcessingElementStore peStore;
  private final IProcessingElementCoordinator peCoordinator;
  private final PodStore podStore;
  private final ProcessingElementRelauncher relauncher;
  private final CheckpointCleanup checkpointCleanup;
  private final JobTokens jobTokens;
  private final DataPlaneTls dataPlaneTls;
  private final CommonEnvironment env;
  private final CountDownLatch ready;
  private final ScheduledExecutorService executor;

  public JobRecovery(
      KubernetesClient client,
      String ns,
      JobStore jobStore,
      JobLauncher jobLauncher,
      JobStateMachine jobStateMachine,
      PodStateMachine podStateMachine,
      ParallelRegionReconciler prReconciler,
      ParallelRegionStore prStore,
      ProcessingElementStore peStore,
      IProcessingElementCoordinator peCoordinator,
      PodStore podStore,
      ProcessingElementRelauncher relauncher,
      CheckpointCleanup checkpointCleanup,
      JobTokens jobTokens,
      DataPlaneTls dataPlaneTls,
      CommonEnvironment env) {
    this.client = client;
    this.ns = ns;
    this.jobStore = jobStore;
    this.jobLauncher = jobLauncher;
    this.jobStateMachine = jobStateMachine;
    this.podStateMachine = podStateMachine;
    this.prReconciler = prReconciler;
    this.prStore = prStore;
    this.peStore = peStore;
    this.peCoordinator = peCoordinator;
    this.podStore = podStore;
    this.relauncher = relauncher;
    this.checkpointCleanup = checkpointCleanup;
    this.jobTokens = jobTokens;
    this.dataPlaneTls = dataPlaneTls;
    this.env = env;
    this.ready = new CountDownLatch(1);
    this.executor =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              var t = new Thread(r, "job-recovery");
              t.setDaemon(true);
              return t;
            });
  }

  /*
   * Wait, in the background, for the first list of the controllers: jobs are resumed after that.
   */
  public void start(Collection<? extends GenericEventQueueConsumer<?>> consumers) {
    var pending = new ArrayList<>(consumers);
    executor.execute(
        () -> {
          try {
            for (var consumer : pending) {
              while (!consumer.awaitInitialList(FIRST_LIST_WARNING_SECONDS, TimeUnit.SECONDS)) {
                LOGGER.warn(
                    "{} has not processed its first list yet: the jobs found at start wait",
                    consumer.getName());
              }
            }
            LOGGER.info("The controllers have their first list of the resources");
            ready.countDown();
            /*
             * The PEs that wait to be launched again are launched from the stores, now complete;
             * the checkpoints of the jobs deleted are deleted once the stores say they are gone.
             */
            relauncher.start();
            checkpointCleanup.start();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        });
  }

  /*
   * True once the jobs found at start can be resumed, false if the time elapsed first.
   */
  public boolean awaitReady(long timeout, TimeUnit unit) throws InterruptedException {
    return ready.await(timeout, unit);
  }

  /*
   * Resume a job launched by an earlier controller. Called by the job controller when it finds it.
   * Until then, the job's width changes wait.
   */
  public void recover(String jobName) {
    jobLauncher.setResuming(jobName, true);
    executor.execute(() -> recover(jobName, 1));
  }

  private void recover(String jobName, int attempt) {
    try {
      ready.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return;
    }
    var job = jobStore.getJobWithName(jobName);
    if (!job.isPresent()) {
      LOGGER.debug("Job {} is gone", jobName);
      jobLauncher.setResuming(jobName, false);
      return;
    }
    try {
      resume(job.get());
    } catch (Exception e) {
      if (executor.isShutdown()) {
        LOGGER.debug("Resuming job {} stopped with the controller", jobName);
        return;
      }
      var delay = Math.min(RETRY_DELAY_SECONDS * attempt, MAX_RETRY_DELAY_SECONDS);
      LOGGER.error("Cannot resume job {}, trying again in {} s", jobName, delay, e);
      EventUtils.sendEvent(
          client,
          COMPONENT_NAME,
          ns,
          job.get(),
          JOB_SUBMISSION_FAILURE,
          "Warning",
          "Cannot resume the job after a restart of the controller: " + e.getMessage());
      executor.schedule(() -> recover(jobName, attempt + 1), delay, TimeUnit.SECONDS);
    }
  }

  private void resume(Job job) throws Exception {
    var jobName = job.getMetadata().getName();
    var generationId = job.getSpec().getGenerationId();
    checkpointCleanup.record(job);
    if (job.getMetadata().getDeletionTimestamp() != null) {
      LOGGER.info("Job {} is being deleted", jobName);
      jobLauncher.setResuming(jobName, false);
      return;
    }
    /*
     * A running job that has no pin is pinned first, if it can be: the pods of the PEs launched
     * below then pull the pinned bundle. (A job being submitted is pinned by its resumed
     * submission.) While the job is resuming, no width change loads its bundle.
     */
    if (job.getSpec().getStatus() != Submitting) {
      pinBundle(job, 1);
    }
    /*
     * Before the submission is resumed: only PEs of the first list (their coordinator queues exist)
     * are launched here, those that the resumed submission creates are launched by the PE
     * controller.
     */
    launchPesNotLaunched(job);
    if (job.getSpec().getStatus() == Submitting) {
      LOGGER.info("Resuming the submission of job {}, generation {}", jobName, generationId);
      var generations = new ArrayList<String>();
      if (generationId.signum() > 0) {
        generations.add(generationId.subtract(BigInteger.ONE).toString());
      }
      generations.add(generationId.toString());
      /*
       * From here on, the job is being submitted (JobLauncher.isSubmitting).
       */
      jobLauncher.resume(job, prReconciler.getPeIdToOperatorNames(jobName, generations));
      jobLauncher.setResuming(jobName, false);
      podStateMachine.recover(jobName);
      relaunchEndedPes(job);
      jobStateMachine.resume(job);
      return;
    }
    LOGGER.info("Job {} runs, generation {}", jobName, generationId);
    podStateMachine.recover(jobName);
    relaunchEndedPes(job);
    relaunchPesOfOtherSettings(job);
    jobLauncher.restoreAppliedWidths(job);
    /*
     * The status of the parallel regions: the previous controller may have stopped before it
     * reported the widths of the generation.
     */
    var widths = JobLauncher.getGenerationWidths(job);
    var reported =
        widths
            .map(
                w ->
                    prStore.getParallelRegionsWithJobName(jobName).stream()
                        .allMatch(
                            pr ->
                                pr.getStatus() != null
                                    && Objects.equals(
                                        pr.getStatus().getWidth(), w.get(pr.getSpec().getAlias()))))
            .orElse(true);
    Optional<JobModelContext> context = Optional.empty();
    if (!reported) {
      try {
        context =
            Optional.of(
                jobLauncher.rebuild(
                    job,
                    prReconciler.getPeIdToOperatorNames(
                        jobName, List.of(generationId.toString()))));
      } catch (Exception e) {
        LOGGER.warn("Cannot report the widths of the parallel regions of job {}", jobName, e);
      }
    }
    jobLauncher.setResuming(jobName, false);
    prReconciler.jobSubmitted(job, context);
  }

  /*
   * Pin the bundle of a running job that has no pin (an earlier controller submitted it), if there
   * is positive evidence that it is the bundle its PEs run (JobLauncher.pinBundle); wait until the
   * stores have the pin, so that the pods created next pull it. Without evidence the job runs on
   * unpinned, its PEs fetch the bundle from the bundle repository as before, and a warning event
   * says what to do. If the registry cannot be asked, the recovery goes on (unpinned meanwhile) and
   * the pin is tried again later, after 10 seconds, then less and less often, at least once a
   * minute, as resumed submissions are.
   */
  private void pinBundle(Job job, int attempt) {
    var jobName = job.getMetadata().getName();
    Optional<PinResolution> resolution;
    try {
      resolution = jobLauncher.pinBundle(job);
    } catch (RuntimeException e) {
      if (executor.isShutdown()) {
        return;
      }
      var delay = Math.min(RETRY_DELAY_SECONDS * attempt, MAX_RETRY_DELAY_SECONDS);
      LOGGER.warn(
          "Job {}: cannot pin its bundle ({}), trying again in {} s; its PEs fetch it from the"
              + " bundle repository meanwhile",
          jobName,
          e.getMessage(),
          delay);
      EventUtils.sendEvent(
          client,
          COMPONENT_NAME,
          ns,
          job,
          BUNDLE_PIN_FAILURE,
          "Warning",
          "Cannot pin the bundle of the job yet: "
              + e.getMessage()
              + "; its PEs fetch it from the bundle repository meanwhile. Trying again in "
              + delay
              + " s.");
      executor.schedule(() -> retryPin(jobName, attempt + 1), delay, TimeUnit.SECONDS);
      return;
    }
    if (resolution.isEmpty()) {
      return;
    }
    if (resolution.get().pin().isPresent()) {
      awaitPin(jobName);
      return;
    }
    var message = JobLauncher.notPinnedMessage(resolution.get().reason());
    LOGGER.warn("Job {}: {}", jobName, message);
    EventUtils.sendEvent(client, COMPONENT_NAME, ns, job, BUNDLE_NOT_PINNED, "Warning", message);
  }

  private void retryPin(String jobName, int attempt) {
    var job = jobStore.getJobWithName(jobName);
    if (job.isEmpty() || job.get().getMetadata().getDeletionTimestamp() != null) {
      return;
    }
    pinBundle(job.get(), attempt);
  }

  /*
   * Wait (at most PIN_WAIT_SECONDS) until the job store has the job's pin: the pod state machine
   * builds the PE pods from the job of the store.
   */
  private void awaitPin(String jobName) {
    var end = System.nanoTime() + TimeUnit.SECONDS.toNanos(PIN_WAIT_SECONDS);
    while (System.nanoTime() < end) {
      var job = jobStore.getJobWithName(jobName);
      if (job.isEmpty() || JobLauncher.getBundlePin(job.get()).isPresent()) {
        return;
      }
      try {
        TimeUnit.MILLISECONDS.sleep(100);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
    LOGGER.warn("Job {}: the job store does not have its bundle pin yet", jobName);
  }

  /*
   * The PEs of the job that the previous controller created but did not launch (launch count 0):
   * launch them, as the PE controller does with a new PE.
   */
  private void launchPesNotLaunched(Job job) {
    peStore.getPesWithJob(job).values().stream()
        .filter(pe -> pe.getSpec().getLaunchCount() == 0)
        .forEach(
            pe -> {
              LOGGER.info("Launching PE {}", pe.getMetadata().getName());
              peCoordinator.relaunchPe(pe, 0);
            });
  }

  /*
   * The PEs of the job whose running pod's TLS is not the controller's (PodFactory.tlsStamp), whose
   * token of the REST APIs is not the job's (JobTokens.stampOf), or whose data-plane TLS is not the
   * job's (DataPlaneTls.stampOf: on or off, the job's secret): launch them again, as a
   * change of their spec (a new launch: the pod state machine deletes the pod and creates one with
   * the controller's settings), whatever their restart policy, and without a failure (no relaunch
   * backoff). One launch for both. Their bundle must be at hand: a pinned one is pulled from its
   * registry; one of the repository must still be there (repository.persistence, or stored
   * again). Until then, they keep working with the token they have. Also called when a job becomes
   * Submitted (JobController): a job that was being submitted when the controller started keeps
   * the PEs an earlier controller launched, which are launched again once its submission is done.
   */
  public void relaunchPesOfOtherSettings(Job job) {
    var jobName = job.getMetadata().getName();
    /*
     * A job that asks for the transport's security while data-plane TLS is off (an upgrade with
     * tls.dataPlane.enabled false): its PEs are not launched again, they would run in clear. The
     * pods they have keep running as they are; a PE whose pod ends gets no other
     * (PodStateMachine). The job says why.
     */
    if (dataPlaneTls.heldForTransportSecurity(job)) {
      dataPlaneTls.reportHeld(job);
      return;
    }
    var wanted = env.getPeTlsStamp();
    var wantedToken = jobTokens.stamp(job);
    var wantedDataTls = dataPlaneTls.stamp(job);
    for (var pe : peStore.getPesWithJob(job).values()) {
      var launchCount = pe.getSpec().getLaunchCount();
      if (launchCount == 0 || ProcessingElementRelauncher.isWaiting(pe)) {
        continue;
      }
      for (var pod : podStore.getPodsWithJobNameAndPeId(jobName, pe.getSpec().getId().toString())) {
        var refs = pod.getMetadata().getOwnerReferences();
        if (refs == null
            || refs.isEmpty()
            || !pe.getMetadata().getUid().equals(refs.get(0).getUid())
            || !Integer.toString(launchCount)
                .equals(pod.getMetadata().getLabels().get(STREAMS_LAUNCH_COUNT_LABEL_KEY))
            || pod.getMetadata().getDeletionTimestamp() != null) {
          continue;
        }
        var stamp = PodFactory.tlsStamp(pod);
        var token =
            JobTokens.stampOf(
                pod.getMetadata().getAnnotations(), pod.getSpec(), env.getApiSecret());
        var otherTls = !stamp.equals(wanted);
        var otherToken = JobTokens.mismatch(token, wantedToken);
        var dataTls = DataPlaneTls.stampOf(pod);
        var otherDataTls = DataPlaneTls.mismatch(dataTls, wantedDataTls);
        if (!otherTls && !otherToken && !otherDataTls) {
          continue;
        }
        var why = new ArrayList<String>();
        if (otherTls) {
          why.add(
              String.format(
                  "the TLS of pod %s is %s, the controller's %s", podName(pod), stamp, wanted));
        }
        if (otherToken) {
          why.add(
              String.format(
                  "the token of pod %s for the REST APIs is %s, its job's %s",
                  podName(pod), tokenName(token), tokenName(wantedToken)));
        }
        if (otherDataTls) {
          why.add(
              String.format(
                  "the data-plane TLS of pod %s is %s, its job's %s",
                  podName(pod), dataTls, wantedDataTls));
        }
        var message =
            String.join("; ", why) + ": launching the PE again with the controller's settings";
        message = Character.toUpperCase(message.charAt(0)) + message.substring(1);
        LOGGER.info("PE {}: {}", pe.getMetadata().getName(), message);
        EventUtils.sendEvent(
            client,
            COMPONENT_NAME,
            ns,
            pe,
            otherTls ? PE_TLS_RELAUNCH : otherToken ? PE_API_TOKEN_RELAUNCH : PE_DATA_TLS_RELAUNCH,
            "Normal",
            message);
        peCoordinator.relaunchPe(pe, launchCount);
      }
    }
  }

  private static String podName(io.fabric8.kubernetes.api.model.Pod pod) {
    return pod.getMetadata().getName();
  }

  /* A token stamp as the events say it: "the instance's", "its job's token (job:<secret UID>)". */
  private static String tokenName(String stamp) {
    if (JobTokens.INSTANCE_STAMP.equals(stamp)) {
      return "the instance's";
    }
    return stamp.startsWith("job:") ? "a job's (" + stamp + ")" : stamp;
  }

  /*
   * The PEs of the job whose pod ended while no controller ran: launch them again if their policy
   * says so, as the pod controller does when it sees the pod end.
   */
  private void relaunchEndedPes(Job job) {
    var jobName = job.getMetadata().getName();
    for (var pe : peStore.getPesWithJob(job).values()) {
      var launchCount = Integer.toString(pe.getSpec().getLaunchCount());
      for (var pod : podStore.getPodsWithJobNameAndPeId(jobName, pe.getSpec().getId().toString())) {
        var refs = pod.getMetadata().getOwnerReferences();
        if (refs == null
            || refs.isEmpty()
            || !pe.getMetadata().getUid().equals(refs.get(0).getUid())
            || !launchCount.equals(
                pod.getMetadata().getLabels().get(STREAMS_LAUNCH_COUNT_LABEL_KEY))
            || pod.getStatus() == null
            || pod.getStatus().getPhase() == null) {
          continue;
        }
        var phase = EPodPhase.valueOf(pod.getStatus().getPhase());
        var restartFailed =
            phase == EPodPhase.Failed && Boolean.TRUE.equals(pe.getSpec().getRestartFailedPod());
        var restartCompleted = phase == EPodPhase.Succeeded && pe.getSpec().isRestartCompletedPod();
        if ((restartFailed || restartCompleted) && ProcessingElementRelauncher.isWaiting(pe)) {
          LOGGER.info(
              "PE {} waits to be launched again at {}",
              pe.getMetadata().getName(),
              pe.getSpec().getRelaunchTime());
        } else if (restartFailed || restartCompleted) {
          LOGGER.info(
              "Pod {} of PE {} ended ({}) while no controller ran",
              pod.getMetadata().getName(),
              pe.getMetadata().getName(),
              phase);
          relauncher.podEnded(pe, pod);
        }
      }
    }
  }

  public void close() {
    executor.shutdownNow();
  }
}
