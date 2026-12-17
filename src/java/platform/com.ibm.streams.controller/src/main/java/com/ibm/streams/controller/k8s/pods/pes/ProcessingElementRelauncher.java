/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.k8s.pods.pes;

import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_CONTENT_ID_ANNOTATION_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_JOB_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_LAUNCH_COUNT_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceEvents.PE_RELAUNCH_BACKOFF;

import com.ibm.streams.controller.crds.jobs.JobStore;
import com.ibm.streams.controller.crds.pes.ProcessingElement;
import com.ibm.streams.controller.crds.pes.ProcessingElementStore;
import com.ibm.streams.controller.crds.pes.instance.IProcessingElementCoordinator;
import com.ibm.streams.controller.k8s.pods.EPodPhase;
import com.ibm.streams.controller.k8s.pods.PodStore;
import com.ibm.streams.controller.k8s.utils.EventUtils;
import com.ibm.streams.controller.k8s.utils.TimeUtils;
import com.ibm.streams.controller.telemetry.PeTraces;
import com.ibm.streams.controller.telemetry.Telemetry;
import io.fabric8.kubernetes.api.model.ContainerStatus;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import lombok.Getter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/*
 * Launches a PE again when the pod of its current launch ends, at once or after a backoff
 * (RelaunchBackoff), as the kubelet restarts a container in CrashLoopBackOff: PE pods have the
 * restart policy Never, and the controller launches the PE again in a new pod.
 *
 *  - A pod that ends because it is deleted, or that is deleted, is launched again at once (if the
 *    PE's policy says so): a deletion is no failure.
 *  - A pod that fails (or completes, with restartCompletedPod) counts as a failure: the first after
 *    a launch that ran well is launched again at once, the next ones after the backoff's delay.
 *
 * The state lives in the PE's spec, so that a new controller goes on where the previous one
 * stopped: consecutiveFailures, the launches in a row that failed, and relaunchTime, when a PE that
 * waits is launched again (RFC 3339). A PE that waits keeps its failed pod until then (its logs can
 * be read, and its consistent regions see it unhealthy). Every second (RelaunchBackoff.getTick),
 * the relauncher launches the PEs whose time has come, from the stores, and forgets the failures of
 * a PE whose launch has run long enough. Whatever launches a PE again (a relaunch, a new content
 * after a width change) clears relaunchTime, so a PE waits only for the relaunch of its current
 * launch. Nothing is launched for a job, or a PE, that is being deleted.
 */
public class ProcessingElementRelauncher {

  private static final Logger LOGGER = LoggerFactory.getLogger(ProcessingElementRelauncher.class);
  private static final String COMPONENT_NAME = "streams-pe-controller";
  private static final String PE_CONTAINER = "pe";
  private static final long WARNING_INTERVAL_MILLIS = 60_000;
  /*
   * A request that the coordinator dropped (the PE's job was at another generation, say) is made
   * again after this time; it is idempotent (once per launch).
   */
  private static final long REQUEST_RETRY_MILLIS = 10_000;

  private final KubernetesClient client;
  private final String ns;
  private final JobStore jobStore;
  private final ProcessingElementStore peStore;
  private final PodStore podStore;
  private final IProcessingElementCoordinator coordinator;
  @Getter private final RelaunchBackoff backoff;
  private final Clock clock;
  private final ScheduledExecutorService executor;
  private final AtomicBoolean started;
  /*
   * PE name -> what the relauncher last asked for the PE (its UID, launch and the action), and
   * when.
   */
  private final Map<String, Map.Entry<String, Long>> requested;
  /*
   * PE name -> when an update of the PE last failed with a warning (one a minute at most).
   */
  private final Map<String, Long> warned;
  /*
   * When a pass last failed with a warning (one a minute at most).
   */
  private final AtomicLong passFailureWarned = new AtomicLong(Long.MIN_VALUE);

  public ProcessingElementRelauncher(
      KubernetesClient client,
      String ns,
      JobStore jobStore,
      ProcessingElementStore peStore,
      PodStore podStore,
      IProcessingElementCoordinator coordinator,
      RelaunchBackoff backoff,
      Clock clock) {
    this.client = client;
    this.ns = ns;
    this.jobStore = jobStore;
    this.peStore = peStore;
    this.podStore = podStore;
    this.coordinator = coordinator;
    this.backoff = backoff;
    this.clock = clock;
    this.executor =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              var t = new Thread(r, "pe-relauncher");
              t.setDaemon(true);
              return t;
            });
    this.started = new AtomicBoolean(false);
    this.requested = new ConcurrentHashMap<>();
    this.warned = new ConcurrentHashMap<>();
  }

  /*
   * Launch the PEs whose time has come, from now on. Called once the stores hold the first list of
   * every resource: a PE that waits and whose pod is not in the store is launched at once.
   */
  public void start() {
    if (started.compareAndSet(false, true)) {
      LOGGER.info("Relaunch backoff: {}", backoff);
      var tick = backoff.getTick().toMillis();
      executor.scheduleWithFixedDelay(this::reconcileGuarded, tick, tick, TimeUnit.MILLISECONDS);
    }
  }

  public void close() {
    executor.shutdownNow();
  }

  /*
   * True if the PE waits to be launched again.
   */
  public static boolean isWaiting(ProcessingElement pe) {
    return pe.getSpec().getRelaunchTime() != null;
  }

  private static Integer launchOf(Pod pod) {
    var labels = pod.getMetadata().getLabels();
    var launch = labels == null ? null : labels.get(STREAMS_LAUNCH_COUNT_LABEL_KEY);
    if (launch == null) {
      return null;
    }
    try {
      return Integer.valueOf(launch);
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private static String phaseOf(Pod pod) {
    return pod.getStatus() == null ? null : pod.getStatus().getPhase();
  }

  private static boolean hasEnded(Pod pod) {
    var phase = phaseOf(pod);
    return pod.getMetadata().getDeletionTimestamp() != null
        || EPodPhase.Failed.name().equals(phase)
        || EPodPhase.Succeeded.name().equals(phase);
  }

  private static Instant parseTime(String time) {
    if (time == null) {
      return null;
    }
    try {
      return Instant.parse(time);
    } catch (DateTimeParseException e) {
      return null;
    }
  }

  private static Duration nonNegative(Duration d) {
    return d.isNegative() ? Duration.ZERO : d;
  }

  /*
   * How long the launch of a pod ran: from the start to the end of its PE container (or to now, if
   * it still runs), as the kubelet reports them. A pod with init containers (the pull of a pinned
   * bundle) whose PE container never started did not run: its init time, up to the pull's timeout,
   * is not run time. Else (no container status) from the start of the pod until now.
   */
  static Duration runTime(Pod pod, Instant now) {
    var status = pod.getStatus();
    if (status == null) {
      return Duration.ZERO;
    }
    var container = peContainerStatus(pod);
    if (container.isPresent() && container.get().getState() != null) {
      var state = container.get().getState();
      if (state.getTerminated() != null) {
        var start = parseTime(state.getTerminated().getStartedAt());
        var end = parseTime(state.getTerminated().getFinishedAt());
        if (start != null && end != null) {
          return nonNegative(Duration.between(start, end));
        }
      }
      if (state.getRunning() != null) {
        var start = parseTime(state.getRunning().getStartedAt());
        if (start != null) {
          return nonNegative(Duration.between(start, now));
        }
      }
    }
    if (hasInitContainers(pod)) {
      return Duration.ZERO;
    }
    var start = parseTime(status.getStartTime());
    return start == null ? Duration.ZERO : nonNegative(Duration.between(start, now));
  }

  private static Optional<ContainerStatus> peContainerStatus(Pod pod) {
    var statuses = pod.getStatus() == null ? null : pod.getStatus().getContainerStatuses();
    return statuses == null
        ? Optional.empty()
        : statuses.stream().filter(cs -> PE_CONTAINER.equals(cs.getName())).findFirst();
  }

  private static boolean hasInitContainers(Pod pod) {
    var spec = pod.getSpec();
    var status = pod.getStatus();
    return (spec != null && spec.getInitContainers() != null && !spec.getInitContainers().isEmpty())
        || (status != null
            && status.getInitContainerStatuses() != null
            && !status.getInitContainerStatuses().isEmpty());
  }

  /*
   * When the PE container of a running pod started, or else the pod, unless the pod has init
   * containers: its PE container has not started yet.
   */
  static Instant startTime(Pod pod) {
    var status = pod.getStatus();
    if (status == null) {
      return null;
    }
    var container = peContainerStatus(pod);
    if (container.isPresent()
        && container.get().getState() != null
        && container.get().getState().getRunning() != null) {
      var start = parseTime(container.get().getState().getRunning().getStartedAt());
      if (start != null) {
        return start;
      }
    }
    return hasInitContainers(pod) ? null : parseTime(status.getStartTime());
  }

  /*
   * RFC 3339, in whole seconds: the time rounded up to the next second.
   */
  private static String format(Instant time) {
    var seconds = time.truncatedTo(ChronoUnit.SECONDS);
    return TimeUtils.getInstance()
        .toString(seconds.equals(time) ? seconds : seconds.plusSeconds(1));
  }

  /*
   * The pod of a launch of the PE ended, and the PE's policy says to launch it again
   * (restartFailedPod for a failed pod, restartCompletedPod for one that completed).
   */
  public void podEnded(ProcessingElement pe, Pod pod) {
    var launch = launchOf(pod);
    if (launch == null) {
      coordinator.incrementPeLaunchCount(pe);
      return;
    }
    var name = pe.getMetadata().getName();
    var podName = pod.getMetadata().getName();
    if (launch != pe.getSpec().getLaunchCount()) {
      LOGGER.debug(
          "Pod {} is of launch {} of PE {}, not of its current launch", podName, launch, name);
      return;
    }
    if (!jobRuns(pe)) {
      LOGGER.debug("The job of PE {} is being deleted: no new launch", name);
      return;
    }
    var now = clock.instant();
    if (pod.getMetadata().getDeletionTimestamp() != null) {
      if (request(pe, "deleted", now)) {
        LOGGER.info(
            "Pod {} of PE {} ended as it is deleted: launching the PE again", podName, name);
        traceRelaunch(
            pe, launch, "deleted", pe.getSpec().getConsecutiveFailures(), null, Duration.ZERO);
        coordinator.relaunchPe(pe, launch);
      }
      return;
    }
    if (isWaiting(pe) || !request(pe, "ended", now)) {
      LOGGER.debug("PE {} waits to be launched again already", name);
      return;
    }
    var ran = runTime(pod, now);
    var failures = backoff.failures(pe.getSpec().getConsecutiveFailures(), ran);
    var delay = backoff.delay(failures);
    if (delay.isZero()) {
      LOGGER.info(
          "Pod {} of PE {} ended ({}) after {} s: launching the PE again",
          podName,
          name,
          phaseOf(pod),
          ran.toSeconds());
      traceRelaunch(pe, launch, phaseOf(pod), failures, ran, Duration.ZERO);
      coordinator.relaunchPe(pe, launch, failures);
      return;
    }
    var time = format(now.plus(delay));
    var message =
        String.format(
            "%d launches in a row failed, the last one (launch %d, pod %s, %s) after %d s:"
                + " launching the PE again in %d s, at %s",
            failures, launch, podName, phaseOf(pod), ran.toSeconds(), delay.toSeconds(), time);
    LOGGER.info("PE {}: {}", name, message);
    try {
      EventUtils.sendEvent(client, COMPONENT_NAME, ns, pe, PE_RELAUNCH_BACKOFF, "Warning", message);
    } catch (RuntimeException e) {
      LOGGER.warn("Cannot report the relaunch backoff of PE {}: {}", name, e.toString());
    }
    traceRelaunch(pe, launch, phaseOf(pod), failures, ran, delay);
    coordinator.delayPeRelaunch(pe, launch, failures, time);
  }

  /*
   * The span of the PE's relaunch (telemetry on): its next launch is the child. With a delay, it
   * covers the wait.
   */
  private void traceRelaunch(
      ProcessingElement pe,
      int launch,
      String reason,
      long failures,
      Duration ran,
      Duration delay) {
    var telemetry = Telemetry.get();
    if (telemetry.enabled()) {
      telemetry
          .pes()
          .relaunch(traced(pe, launch), reason == null ? "unknown" : reason, failures, ran, delay);
    }
  }

  /* What the telemetry says of a PE's launch. */
  private PeTraces.Pe traced(ProcessingElement pe, int launch) {
    var jobName = pe.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY);
    var jobId =
        jobStore
            .getJobWithName(jobName)
            .map(j -> j.getSpec().getId())
            .map(Object::toString)
            .orElse(null);
    return new PeTraces.Pe(
        jobName,
        jobId,
        pe.getMetadata().getNamespace(),
        String.valueOf(pe.getSpec().getId()),
        pe.getMetadata().getUid(),
        launch);
  }

  /*
   * The pod of a launch of the PE is deleted, and the PE is to be launched again: at once.
   */
  public void podDeleted(ProcessingElement pe, Pod pod, String why) {
    var launch = launchOf(pod);
    if (launch == null) {
      coordinator.incrementPeLaunchCount(pe);
      return;
    }
    var name = pe.getMetadata().getName();
    if (launch != pe.getSpec().getLaunchCount()) {
      LOGGER.debug(
          "Pod {} is of launch {} of PE {}, not of its current launch",
          pod.getMetadata().getName(),
          launch,
          name);
      return;
    }
    if (!jobRuns(pe)) {
      LOGGER.debug("The job of PE {} is being deleted: no new launch", name);
      return;
    }
    if (request(pe, "deleted", clock.instant())) {
      LOGGER.info(
          "Pod {} of PE {} is deleted ({}): launching the PE again",
          pod.getMetadata().getName(),
          name,
          why);
      traceRelaunch(
          pe, launch, "deleted", pe.getSpec().getConsecutiveFailures(), null, Duration.ZERO);
      coordinator.relaunchPe(pe, launch);
    }
  }

  private static String podKey(String peUid, Object launch) {
    return peUid + "/" + launch;
  }

  /*
   * A pass that throws must not end the passes: the executor runs no task again after it throws,
   * and the PEs that wait would wait forever.
   */
  private void reconcileGuarded() {
    try {
      reconcile();
    } catch (RuntimeException e) {
      if (executor.isShutdown()) {
        return;
      }
      var now = clock.instant().toEpochMilli();
      var last = passFailureWarned.get();
      if ((last == Long.MIN_VALUE || now - last >= WARNING_INTERVAL_MILLIS)
          && passFailureWarned.compareAndSet(last, now)) {
        LOGGER.warn("Relaunch pass failed, trying again: {}", e.toString(), e);
      }
    }
  }

  /*
   * One pass over the PEs: launch those whose time has come, and those whose pod ended without a
   * decision (a request that the coordinator dropped); forget the failures of those whose launch
   * ran long enough.
   */
  void reconcile() {
    var now = clock.instant();
    /*
     * PE UID/launch -> its pod.
     */
    var pods = new HashMap<String, Pod>();
    for (var pod : podStore.values()) {
      var refs = pod.getMetadata().getOwnerReferences();
      var launch = launchOf(pod);
      if (refs != null && !refs.isEmpty() && launch != null) {
        pods.put(podKey(refs.get(0).getUid(), launch), pod);
      }
    }
    var known = new HashSet<String>();
    for (var pe : peStore.values()) {
      var name = pe.getMetadata().getName();
      known.add(name);
      var pod =
          Optional.ofNullable(
              pods.get(podKey(pe.getMetadata().getUid(), pe.getSpec().getLaunchCount())));
      try {
        if (isWaiting(pe)) {
          relaunchIfDue(pe, pod, now);
        } else {
          relaunchIfEnded(pe, pod);
          if (pe.getSpec().getConsecutiveFailures() > 0) {
            forgetFailuresIfRunning(pe, pod, now);
          }
        }
      } catch (RuntimeException e) {
        if (executor.isShutdown()) {
          return;
        }
        requested.remove(name);
        var last = warned.get(name);
        if (last == null || now.toEpochMilli() - last >= WARNING_INTERVAL_MILLIS) {
          warned.put(name, now.toEpochMilli());
          LOGGER.warn("Cannot update the relaunch of PE {}: {}", name, e.getMessage());
        }
      }
    }
    requested.keySet().retainAll(known);
    warned.keySet().retainAll(known);
    /*
     * The relaunches traced whose PE is gone, or launched by other means since (its launch moved
     * on), end. Not those of PEs whose wait the store does not show yet (the coordinator updates
     * the PE after the relaunch is decided).
     */
    if (Telemetry.get().enabled()) {
      var current = new HashSet<String>();
      for (var pe : peStore.values()) {
        current.add(PeTraces.waitingKey(pe.getMetadata().getUid(), pe.getSpec().getLaunchCount()));
      }
      Telemetry.get().pes().retain(current);
    }
  }

  /*
   * True if the relauncher did not ask for this yet (for this launch of the PE), or not for a while:
   * the pod controller, the recovery of a job and the relauncher's passes see the same pod end.
   */
  private boolean request(ProcessingElement pe, String action, Instant now) {
    var key = podKey(pe.getMetadata().getUid(), pe.getSpec().getLaunchCount()) + "/" + action;
    var granted = new AtomicBoolean(false);
    requested.compute(
        pe.getMetadata().getName(),
        (name, last) -> {
          if (last != null
              && last.getKey().equals(key)
              && now.toEpochMilli() - last.getValue() < REQUEST_RETRY_MILLIS) {
            return last;
          }
          granted.set(true);
          return Map.entry(key, now.toEpochMilli());
        });
    return granted.get();
  }

  /*
   * The job of the PE runs: it exists, is the PE's owner, and is not being deleted. A PE whose job
   * was deleted during its backoff is never launched again.
   */
  private boolean jobRuns(ProcessingElement pe) {
    if (pe.getMetadata().getDeletionTimestamp() != null) {
      return false;
    }
    var jobName = pe.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY);
    var job = jobStore.getJobWithName(jobName);
    if (!job.isPresent() || job.get().getMetadata().getDeletionTimestamp() != null) {
      return false;
    }
    var refs = pe.getMetadata().getOwnerReferences();
    return refs == null
        || refs.isEmpty()
        || refs.get(0).getUid() == null
        || refs.get(0).getUid().equals(job.get().getMetadata().getUid());
  }

  private void relaunchIfDue(ProcessingElement pe, Optional<Pod> pod, Instant now) {
    if (!jobRuns(pe)) {
      return;
    }
    var name = pe.getMetadata().getName();
    var launch = pe.getSpec().getLaunchCount();
    String why;
    if (pod.isEmpty()) {
      why = "the pod of launch " + launch + " is gone";
    } else if (!hasEnded(pod.get())) {
      if (request(pe, "running", now)) {
        LOGGER.debug("PE {} waits, but the pod of its launch {} runs", name, launch);
      }
      return;
    } else {
      var time = parseTime(pe.getSpec().getRelaunchTime());
      if (time != null && now.isBefore(time)) {
        return;
      }
      why = "its backoff is over";
    }
    if (!request(pe, "relaunch", now)) {
      return;
    }
    LOGGER.info("Launching PE {} again ({}): launch {}", name, why, launch + 1);
    if (Telemetry.get().enabled()) {
      Telemetry.get().pes().relaunchDue(traced(pe, launch), why);
    }
    coordinator.relaunchPe(pe, launch);
  }

  /*
   * The pod of the PE's launch ended, and the PE's policy says to launch it again, but it was not
   * (the pod controller saw it end, but the coordinator dropped what it asked for): decide again.
   */
  private void relaunchIfEnded(ProcessingElement pe, Optional<Pod> pod) {
    if (pod.isEmpty() || pod.get().getMetadata().getDeletionTimestamp() != null) {
      return;
    }
    var phase = phaseOf(pod.get());
    var restart =
        (EPodPhase.Failed.name().equals(phase)
                && Boolean.TRUE.equals(pe.getSpec().getRestartFailedPod()))
            || (EPodPhase.Succeeded.name().equals(phase) && pe.getSpec().isRestartCompletedPod());
    var annotations = pod.get().getMetadata().getAnnotations();
    if (restart
        && annotations != null
        && pe.getSpec().getContentId() != null
        && pe.getSpec().getContentId().equals(annotations.get(STREAMS_CONTENT_ID_ANNOTATION_KEY))) {
      podEnded(pe, pod.get());
    }
  }

  private void forgetFailuresIfRunning(ProcessingElement pe, Optional<Pod> pod, Instant now) {
    if (pod.isEmpty()
        || pod.get().getMetadata().getDeletionTimestamp() != null
        || !EPodPhase.Running.name().equals(phaseOf(pod.get()))) {
      return;
    }
    var start = startTime(pod.get());
    if (start == null || Duration.between(start, now).compareTo(backoff.getResetAfter()) < 0) {
      return;
    }
    if (!request(pe, "reset", now)) {
      return;
    }
    LOGGER.info(
        "PE {} has run for {} s since launch {}: {} failures in a row forgotten",
        pe.getMetadata().getName(),
        Duration.between(start, now).toSeconds(),
        pe.getSpec().getLaunchCount(),
        pe.getSpec().getConsecutiveFailures());
    coordinator.resetPeFailures(pe, pe.getSpec().getLaunchCount());
  }
}
