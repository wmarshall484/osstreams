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

package com.ibm.streams.controller.consistent;

import static com.ibm.streams.controller.consistent.utils.ConsistentRegionCommons.REGION_DRAINED;
import static com.ibm.streams.controller.consistent.utils.ConsistentRegionCommons.RESET_FAILED;
import static com.ibm.streams.controller.consistent.utils.ConsistentRegionCommons.RESUME_SUBMISSION;
import static com.ibm.streams.controller.consistent.utils.ConsistentRegionCommons.TRIGGER_DRAIN;
import static com.ibm.streams.controller.consistent.utils.ConsistentRegionCommons.TRIGGER_RESET;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_PE_CONSISENT_REGION_PORT;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ibm.streams.controller.consistent.rest.ConsistentRegionNotification;
import com.ibm.streams.controller.consistent.rest.ConsistentRegionNotificationBoard;
import com.ibm.streams.controller.consistent.utils.ConsistentRegionTimerTask;
import com.ibm.streams.controller.consistent.utils.ETimerEvent;
import com.ibm.streams.controller.consistent.utils.Notification;
import com.ibm.streams.controller.consistent.utils.Progress;
import com.ibm.streams.controller.consistent.utils.RegionInfo;
import com.ibm.streams.controller.consistent.utils.Timeout;
import com.ibm.streams.controller.consistent.utils.Utils;
import com.ibm.streams.controller.crds.crs.ConsistentRegion;
import com.ibm.streams.controller.crds.crs.ConsistentRegionFactory;
import com.ibm.streams.controller.crds.crs.ConsistentRegionSpec;
import com.ibm.streams.controller.crds.crs.ConsistentRegionStore;
import com.ibm.streams.controller.crds.crs.EConsistentRegionState;
import com.ibm.streams.controller.crds.crs.EPeStatus;
import com.ibm.streams.controller.crds.crs.consistent.ConsistentRegionController;
import com.ibm.streams.controller.crds.pes.ProcessingElementStore;
import com.ibm.streams.controller.k8s.pods.PodStore;
import com.ibm.streams.controller.telemetry.ConsistentRegionTraces;
import com.ibm.streams.controller.telemetry.Telemetry;
import java.io.IOException;
import java.math.BigInteger;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketException;
import java.util.HashMap;
import java.util.Map;
import java.util.Timer;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ConsistentRegionStateMachine implements Runnable {
  private static final Logger logger = LoggerFactory.getLogger(ConsistentRegionStateMachine.class);

  private final ConsistentRegionController crController;
  private final AtomicBoolean fsmSignal;
  private final AtomicBoolean waitOnModification;
  private final ConsistentRegionNotificationBoard crNotificationBoard;
  private final ConcurrentLinkedDeque<Notification> notificationQueue;
  private final String jobName;
  private final String jobId;
  private final ConsistentRegionStore crStore;
  private final ConsistentRegionFactory crFactory;
  private final PodStore podStore;
  private final ProcessingElementStore peStore;
  private ConsistentRegion curCR;
  private ConsistentRegionSpec spec;
  private volatile boolean terminated;
  private Timer[] timers;
  private DatagramSocket socket;
  private Map<Integer, ConsistentRegionNotification> pendingNotifications;
  private String ns;

  public ConsistentRegionStateMachine(
      ConsistentRegionController crController,
      AtomicBoolean fsmSignal,
      AtomicBoolean waitOnModification,
      String jobName,
      String jobId,
      ConsistentRegionStore crStore,
      ConsistentRegionFactory crFactory,
      ProcessingElementStore peStore,
      PodStore podStore,
      ConsistentRegionNotificationBoard crNotificationBoard,
      ConcurrentLinkedDeque<Notification> notificationQueue,
      Integer numRegions,
      String ns) {
    this.crController = crController;
    this.fsmSignal = fsmSignal;
    this.waitOnModification = waitOnModification;
    this.jobName = jobName;
    this.jobId = jobId;
    this.crStore = crStore;
    this.crFactory = crFactory;
    this.peStore = peStore;
    this.podStore = podStore;
    this.crNotificationBoard = crNotificationBoard;
    this.notificationQueue = notificationQueue;
    this.terminated = false;
    this.ns = ns;
    /*
     * Create the one timer per region.
     */
    this.timers = new Timer[numRegions];

    for (Integer i = 0; i < numRegions; i++) {
      timers[i] = new Timer();
    }

    /*
     * pendingNotifications is used to store notification awaiting update of CRCRD
     */
    pendingNotifications = new HashMap<>();

    /*
     * Create the notification socket.
     */
    try {
      this.socket = new DatagramSocket();
    } catch (SocketException ex) {
      logger.error("Cannot create a UDP socket, subscription notifications will be disabled.");
      this.socket = null;
    }
  }

  public void run() {
    while (!terminated) {
      Notification n;
      synchronized (fsmSignal) {
        if (fsmSignal.get()) {
          if (notificationQueue.isEmpty()) {
            fsmSignal.set(false);
          }
        }
        while (!fsmSignal.get()) {
          try {
            fsmSignal.wait();
          } catch (InterruptedException e) {
            e.printStackTrace();
          }
        }
      }
      n = notificationQueue.poll();
      if (n == null) {
        break;
      }
      var cr = crStore.getWithJobNameAndRegionId(jobName, n.getRegionIndex());
      if (cr.isPresent()) {
        process(cr.get(), n);
      } else {
        logger.warn(
            "Job {}: no consistent region {}, {} notification ignored",
            jobName,
            n.getRegionIndex(),
            n.getType());
      }
    }
  }

  /*
   * Handle a notification for the region cr, and write the new state of the region, if any. The
   * notifications it calls for are sent to the region's PEs once the store has the new state (the
   * modification of the ConsistentRegion comes back to ConsistentRegionController); meanwhile, the
   * next notifications wait. A notification that the state machine refuses (an unexpected sequence
   * ID or completion) is logged and ignored, as the controller of Streams refused the request: it
   * must not stop the state machine, which handles every region of the job.
   */
  void process(ConsistentRegion cr, Notification n) {
    Integer regionIndex = n.getRegionIndex();
    curCR = cr;
    spec = null;
    try {
      handleNotification(n);
    } catch (RuntimeException e) {
      logger.error(
          "Job {} region {}: {} notification ignored: {}",
          jobName,
          regionIndex,
          n.getType(),
          e.toString());
      spec = null;
      pendingNotifications.remove(regionIndex);
      return;
    }
    if (spec == null) {
      return;
    }
    synchronized (fsmSignal) {
      waitOnModification.set(true);
      fsmSignal.set(false);
    }
    /*
     * The telemetry of the transition stays out of the write: a failure of its own is logged, and
     * changes neither the write nor what follows it.
     */
    var transition = trace(cr, n);
    ConsistentRegion written = null;
    var took = false;
    try {
      written = crFactory.addConsistentRegion(cr, spec);
      took = true;
    } catch (RuntimeException e) {
      /*
       * The new state is lost (the timers it set run, and resolve it): do not wait for it.
       */
      logger.error(
          "Job {} region {}: cannot write the state of the region: {}",
          jobName,
          regionIndex,
          e.toString());
      pendingNotifications.remove(regionIndex);
      resume();
      return;
    } finally {
      traced(transition, took, regionIndex);
    }
    /*
     * The API server does not change a resource that a write leaves as it was: no modification
     * comes back, and the notifications are sent now.
     */
    if (written != null
        && written.getMetadata() != null
        && cr.getMetadata().getResourceVersion() != null
        && cr.getMetadata()
            .getResourceVersion()
            .equals(written.getMetadata().getResourceVersion())) {
      logger.debug("Job {} region {}: state unchanged", jobName, regionIndex);
      sendPendingNotification(spec);
      resume();
    }
  }

  /*
   * The transition of the region that the new spec makes, if it makes one (another state, or
   * another attempt to reset): its span (telemetry on), whose child is the write.
   */
  private ConsistentRegionTraces.Transition trace(ConsistentRegion cr, Notification n) {
    try {
      return transition(cr, n);
    } catch (RuntimeException e) {
      logger.warn(
          "Job {} region {}: the transition is not traced: {}",
          jobName,
          n.getRegionIndex(),
          e.toString());
      return ConsistentRegionTraces.Transition.none();
    }
  }

  /* The transition's span ends: written, or not. */
  private void traced(
      ConsistentRegionTraces.Transition transition, boolean written, Integer regionIndex) {
    try {
      if (written) {
        transition.written();
      }
      transition.close();
    } catch (RuntimeException e) {
      logger.warn(
          "Job {} region {}: the transition is not traced: {}", jobName, regionIndex, e.toString());
    }
  }

  private ConsistentRegionTraces.Transition transition(ConsistentRegion cr, Notification n) {
    var telemetry = Telemetry.get();
    if (!telemetry.enabled()) {
      return ConsistentRegionTraces.Transition.none();
    }
    var before = cr.getSpec().getState();
    var after = spec.getState();
    var newAttempt = spec.getCurrentResetAttempt() != cr.getSpec().getCurrentResetAttempt();
    if (before == after && !(after == EConsistentRegionState.RESETTING && newAttempt)) {
      return ConsistentRegionTraces.Transition.none();
    }
    String notification = String.valueOf(n.getType());
    if (n.getProgress() != null && n.getProgress().getProgressType() != null) {
      notification += "/" + n.getProgress().getProgressType();
    } else if (n.getTimeout() != null && n.getTimeout().getEvent() != null) {
      notification += "/" + n.getTimeout().getEvent();
    }
    return telemetry
        .regions()
        .transition(
            new ConsistentRegionTraces.Region(jobName, jobId, n.getRegionIndex()),
            new ConsistentRegionTraces.Change(
                String.valueOf(before),
                String.valueOf(after),
                notification,
                spec.getCurrentSeqID(),
                spec.getCurrentResetAttempt(),
                newAttempt,
                spec.getTrigger()));
  }

  /*
   * Process the next notifications without waiting for a modification of the region.
   */
  private void resume() {
    synchronized (fsmSignal) {
      waitOnModification.set(false);
      fsmSignal.set(true);
      fsmSignal.notify();
    }
  }

  public void terminate() {
    terminated = true;
  }

  private void handleNotification(Notification notification) {
    switch (notification.getType()) {
      case PodPhase:
      case PeConnectivity:
        RegionInfo regionInfo = Utils.checkRegion(curCR, peStore, podStore, jobId);
        logger.info(
            "health "
                + regionInfo.isHealthUnknown()
                + " "
                + regionInfo.isRegionHealthy()
                + " "
                + regionInfo.isCleanStart());
        if (regionInfo.isHealthUnknown()) {
          return;
        }
        if (regionInfo.isRegionHealthy() != curCR.getSpec().isRegionHealthy()) {
          spec = new ConsistentRegionSpec(curCR.getSpec());
          spec.setRegionHealthy(regionInfo.isRegionHealthy());
          spec.setCleanStart(regionInfo.isCleanStart());
          handleHealthNotification(regionInfo.isRegionHealthy());
        }
        break;
      case Progress:
        Progress progress = notification.getProgress();
        handleProgressNotification(progress);
        break;
      case Timeout:
        Timeout timeout = notification.getTimeout();
        if (timeout.getTimerSeqId() < curCR.getSpec().getCurrentTimerSeqId()) {
          logger.info("Ignoring " + timeout.getEvent() + " notification");
        } else {
          handleTimeoutNotification(timeout.getEvent());
        }
        break;
    }
  }

  private void handleHealthNotification(boolean health) {
    EConsistentRegionState state = curCR.getSpec().getState();
    if (health) {
      switch (state) {
        case UNHEALTHY:
          resetConsistentRegion();
          break;
        case MAXIMUM_RESET_ATTEMPTS_REACHED:
          logger.error(
              "Job "
                  + jobName
                  + " Region "
                  + curCR.getSpec().getRegionIndex().toString()
                  + " is healthy, but "
                  + "maximum reset "
                  + "attempts "
                  + "reached: not "
                  + "resetting region.");
          break;
        case DRAINING:
        case CHECKPOINT_PENDING:
        case PROCESSING:
        case RESETTING:
          break;
        case STARTED:
          // First health after starting!
          logger.info(
              "Region " + curCR.getSpec().getRegionIndex() + " is healthy for the first time.");
          // If the region is not seen to have had a clean start
          // (all PEs reached Healthy with no issues) then force a reset.
          boolean isCleanStart = spec.isCleanStart();
          if (!isCleanStart) {
            logger.info(
                "Job "
                    + jobName
                    + " Region "
                    + curCR.getSpec().getRegionIndex().toString()
                    + " did not have a clean start.");
            spec.setMustReset(true);
          }
          if (crController.hasRestarted()) {
            logger.info("consistent region operator has been restarted, force a reset");
            spec.setMustReset(true);
          }
          spec.setHealthyFirstTime(true);
          moveToProcessingOrResetOnBootup();
          break;
      }
    } else {
      /*
       * clear the notification board
       */
      curCR
          .getSpec()
          .getPesInRegion()
          .forEach(
              p -> {
                logger.info("clear consistent region notification board");
                crNotificationBoard.clear(p, curCR.getSpec().getRegionIndex());
              });
      switch (state) {
        case MAXIMUM_RESET_ATTEMPTS_REACHED:
        case UNHEALTHY:
        case STARTED: // wait until the region becomes HEALTHY
          break;
        case DRAINING:
        case CHECKPOINT_PENDING:
        case PROCESSING:
        case RESETTING:
          logger.info(
              "Job "
                  + jobName
                  + " Region "
                  + curCR.getSpec().getRegionIndex()
                  + " is unhealthy. Waiting for region to become "
                  + "healthy.");
          spec.setState(EConsistentRegionState.UNHEALTHY);
          clearTimerNotifications(curCR.getSpec().getRegionIndex());
          break;
      }
    }
  }

  private void handleProgressNotification(Progress progress) {
    switch (progress.getProgressType()) {
      case CheckpointDone:
        spec = new ConsistentRegionSpec(curCR.getSpec());
        handleCheckpointDone(progress);
        break;
      case BlockingCheckpointDone:
        spec = new ConsistentRegionSpec(curCR.getSpec());
        handleBlockingCheckpointDone(progress);
        break;
      case ResetDone:
        spec = new ConsistentRegionSpec(curCR.getSpec());
        handleResetDone(progress);
        break;
      case Drain:
        drain(progress.getOpName(), progress.getSequenceId());
        break;
      case Reset:
        reset(progress.getForce());
        break;
    }
  }

  private void handleTimeoutNotification(ETimerEvent event) {
    switch (event) {
      case DrainTimeout:
        logger.trace(
            "Timeout expired for region " + curCR.getSpec().getRegionIndex() + " Drain event");
        if (curCR.getSpec().getState() != EConsistentRegionState.UNHEALTHY) {
          spec = new ConsistentRegionSpec(curCR.getSpec());
          resetConsistentRegion();
        }
        break;
      case ResetTimeout:
        logger.trace(
            "Timeout expired for region " + curCR.getSpec().getRegionIndex() + " Reset event");
        if (curCR.getSpec().getState() != EConsistentRegionState.UNHEALTHY) {
          spec = new ConsistentRegionSpec(curCR.getSpec());
          resetConsistentRegion();
        }
        break;
      case DrainPeriod:
        handleDrainPeriod();
        break;
    }
  }

  private void resetConsistentRegion() {
    Integer regionIndex = spec.getRegionIndex();
    logger.info("Job " + jobName + " Resetting a consistent region " + regionIndex.toString());
    // Cancel all timers
    clearTimerNotifications(regionIndex);
    // A drain held before the region was healthy is reset with it
    spec.setDrainHeld(false);

    long currentResetAttempt = spec.getCurrentResetAttempt();
    long currentMaxResetAttempts = spec.getCurrentMaxResetAttempts();
    long lastCompletedSeqID = spec.getLastCompletedSeqID();
    logger.info("reset attemps " + currentResetAttempt + " " + currentMaxResetAttempts);
    if (currentResetAttempt == currentMaxResetAttempts) {
      spec.setState(EConsistentRegionState.MAXIMUM_RESET_ATTEMPTS_REACHED);
      spec.resetPeToCompletion();
      logger.error(
          "Job "
              + jobName
              + " state set to MAXIMUM_RESET_ATTEMPTS_REACHED ("
              + currentMaxResetAttempts
              + ") for region "
              + regionIndex.toString());

      String failMessage = "seqId=" + lastCompletedSeqID;
      sendNotification(RESET_FAILED, failMessage);
      return;
    }
    spec.setState(EConsistentRegionState.RESETTING);
    spec.resetPeToCompletion();
    spec.setCurrentResetAttempt(spec.getCurrentResetAttempt() + 1);

    String restoreMessage = "seqId=" + lastCompletedSeqID + ";resetAttempt=" + currentResetAttempt;
    sendNotification(TRIGGER_RESET, restoreMessage);

    createTimerNotification(
        ETimerEvent.ResetTimeout,
        spec.getResetTimeout(),
        spec.getRegionIndex(),
        spec.getCurrentTimerSeqId());
    spec.setResetStartTimestamp(System.currentTimeMillis());
  }

  private void moveToProcessingOrResetOnBootup() {
    boolean mustReset = spec.isMustReset();
    boolean healthyFirstTime = spec.isHealthyFirstTime();
    String trigger = spec.getTrigger();
    if (healthyFirstTime) {
      if (mustReset) {
        // Honoring a request for a reset, or recovering from a start that was not clean, from a
        // restart of this operator or from a drain that could not be held. A held drain goes.
        spec.setMustReset(false);
        resetConsistentRegion();
      } else if (spec.isDrainHeld()) {
        resumeHeldDrain();
      } else {
        spec.setState(EConsistentRegionState.PROCESSING);
        if (trigger.equals("periodic")) {
          createTimerNotification(
              ETimerEvent.DrainPeriod,
              spec.getPeriod(),
              spec.getRegionIndex(),
              spec.getCurrentTimerSeqId());
        }
      }
    }
  }

  private void handleCheckpointDone(Progress progress) {
    BigInteger peId = progress.getPeId();
    long sequenceId = progress.getSequenceId();

    logger.debug("checkpointCompleted invoked. peId: " + peId + " seqId: " + sequenceId);

    // Error checks: a completion that the region does not wait for changes nothing
    if (!spec.getPesInRegion().contains(peId)) {
      spec = null;
      return;
    }

    EConsistentRegionState state = spec.getState();
    long currentSeqID = spec.getCurrentSeqID();
    long pendingSeqID = spec.getPendingSeqID();
    if (state == EConsistentRegionState.DRAINING) {
      if (sequenceId != currentSeqID) {
        throw new IllegalStateException("Unexpected seqId processed: " + sequenceId);
      }
    } else if (state == EConsistentRegionState.CHECKPOINT_PENDING) {
      if (sequenceId != pendingSeqID) {
        throw new IllegalStateException("Unexpected seqId processed: " + sequenceId);
      }
    } else if (!isHeldDrain(state, sequenceId)) {
      logger.debug("checkpointCompleted ignored in state " + state);
      spec = null;
      return;
    }

    Map<BigInteger, EPeStatus> peToCompletion = spec.getPeToCompletion();
    if (peToCompletion.get(peId) == EPeStatus.CheckpointDone) {
      throw new IllegalStateException("Duplicate completion notification from PE " + peId);
    }
    // Add PE to completed and remove from the set of PEs that have completed
    // only blocking checkpoint
    peToCompletion.put(peId, EPeStatus.CheckpointDone);

    // A held drain completes once the region is healthy for the first time
    if (state == EConsistentRegionState.STARTED) {
      return;
    }

    if (!isCheckpointComplete()) {
      if (isBlockingCheckpointComplete() && state == EConsistentRegionState.DRAINING) {
        finishBlockingCheckpoint(sequenceId);
      }
      return;
    }

    spec.resetPeToCompletion();
    finishCheckpoint();
  }

  /*
   * A completion of the drain that the region holds until it is healthy for the first time.
   */
  private boolean isHeldDrain(EConsistentRegionState state, long sequenceId) {
    return state == EConsistentRegionState.STARTED
        && spec.isDrainHeld()
        && sequenceId == spec.getCurrentSeqID();
  }

  /*
   * The region is healthy for the first time, and started clean: the drain that it held goes on,
   * with the completions the PEs reported meanwhile, and the drain timeout from now. Its drain time
   * (avgDrainTime) counts from when the trigger operator asked for it: the trigger waited that long.
   */
  private void resumeHeldDrain() {
    logger.info(
        "Job "
            + jobName
            + " Region "
            + spec.getRegionIndex()
            + ": healthy, the drain "
            + spec.getCurrentSeqID()
            + " held until now goes on");
    spec.setDrainHeld(false);
    spec.setState(EConsistentRegionState.DRAINING);
    if (isCheckpointComplete()) {
      spec.resetPeToCompletion();
      finishCheckpoint();
      return;
    }
    createTimerNotification(
        ETimerEvent.DrainTimeout,
        spec.getDrainTimeout(),
        spec.getRegionIndex(),
        spec.getCurrentTimerSeqId());
    if (isBlockingCheckpointComplete()) {
      finishBlockingCheckpoint(spec.getCurrentSeqID());
    }
  }

  private boolean isCheckpointComplete() {
    long numCompletedPEs =
        spec.getPeToCompletion().values().stream()
            .filter(v -> v.equals(EPeStatus.CheckpointDone))
            .count();

    if (numCompletedPEs == spec.getPesInRegion().size()) {
      return true;
    }
    return false;
  }

  private boolean isResetComplete() {
    long numCompletedPEs =
        spec.getPeToCompletion().values().stream()
            .filter(v -> v.equals(EPeStatus.ResetDone))
            .count();

    if (numCompletedPEs == spec.getPesInRegion().size()) {
      return true;
    }
    return false;
  }

  private boolean isBlockingCheckpointComplete() {
    long numCompletedPEs =
        spec.getPeToCompletion().values().stream()
            .filter(
                v ->
                    v.equals(EPeStatus.CheckpointDone)
                        || v.equals(EPeStatus.BlockingCheckpointDone))
            .count();

    if (numCompletedPEs == spec.getPesInRegion().size()) {
      return true;
    }
    return false;
  }

  private void finishBlockingCheckpoint(long sequenceId) {
    spec.setPendingSeqID(sequenceId);
    spec.setCurrentSeqID(spec.getCurrentSeqID() + 1);
    spec.setState(EConsistentRegionState.CHECKPOINT_PENDING);
    String resumeMessage =
        "seqId=" + spec.getCurrentSeqID() + ";retId=" + spec.getToRetireSeqID() + ";pendCkpt=1";
    sendNotification(RESUME_SUBMISSION, resumeMessage);
  }

  public void finishCheckpoint() {
    if (spec.getState() == EConsistentRegionState.DRAINING) {
      spec.setToRetireSeqID(spec.getLastCompletedSeqID());
      spec.setLastCompletedSeqID(spec.getCurrentSeqID());
      spec.setCurrentSeqID(spec.getCurrentSeqID() + 1);
    } else if (spec.getState() == EConsistentRegionState.CHECKPOINT_PENDING) {
      spec.setToRetireSeqID(spec.getLastCompletedSeqID());
      spec.setLastCompletedSeqID(spec.getPendingSeqID());
    }
    spec.setCurrentResetAttempt(0);
    spec.setCurrentMaxResetAttempts(spec.getMaxConsecutiveResetAttempts());

    if (spec.getState() == EConsistentRegionState.DRAINING) {
      // Send notifications
      String resumeMessage =
          "seqId=" + spec.getCurrentSeqID() + ";retId=" + spec.getToRetireSeqID() + ";pendCkpt=0";
      sendNotification(RESUME_SUBMISSION, resumeMessage);
    } else if (spec.getState() == EConsistentRegionState.CHECKPOINT_PENDING) {
      // Send notifications
      String drainedMessage = "seqId=" + spec.getPendingSeqID();
      sendNotification(REGION_DRAINED, drainedMessage);
    }

    spec.setState(EConsistentRegionState.PROCESSING);
    clearTimerNotifications(spec.getRegionIndex());

    spec.setPendingSeqID(spec.getCurrentSeqID());
    if (spec.getTrigger().equals("periodic")) {
      createTimerNotification(
          ETimerEvent.DrainPeriod,
          spec.getPeriod(),
          spec.getRegionIndex(),
          spec.getCurrentTimerSeqId());
    }

    // update all metrics
    final long now = System.currentTimeMillis();
    spec.setLastCompletedDrain(spec.getLastCompletedSeqID());
    spec.setLastConsistentStateTime(now);
    spec.getAvgDrainTime().addSample(now - spec.getDrainStartTimestamp());
    logger.debug("Updating drain avg time: " + spec.getAvgDrainTime().calcAverage());
    spec.setAvgDrainTimeMetric((long) spec.getAvgDrainTime().calcAverage());
  }

  private void handleResetDone(Progress progress) {
    BigInteger peId = progress.getPeId();
    long sequenceId = progress.getSequenceId();
    int resetAttempt = progress.getResetAttempt();
    logger.info("restoreCompleted invoked. PE ID: " + peId + " sequenceId: " + sequenceId);

    // Error checks: a reset that the region does not wait for (another reset attempt, one that
    // timed out) changes nothing
    if (!spec.getPesInRegion().contains(peId)
        || spec.getState() != EConsistentRegionState.RESETTING
        || sequenceId != spec.getLastCompletedSeqID()
        || resetAttempt != spec.getCurrentResetAttempt() - 1) {
      logger.debug(
          "resetCompleted ignored: state "
              + spec.getState()
              + ", lastCompletedSeqID "
              + spec.getLastCompletedSeqID()
              + ", reset attempt "
              + (spec.getCurrentResetAttempt() - 1));
      spec = null;
      return;
    }

    if (spec.getPeToCompletion().get(peId) == EPeStatus.ResetDone) {
      throw new IllegalStateException("Duplicate completion notification from PE " + peId);
    }
    spec.getPeToCompletion().put(peId, EPeStatus.ResetDone);

    if (!isResetComplete()) {
      return;
    }

    spec.resetPeToCompletion();
    finishReset();
  }

  private void finishReset() {
    spec.setCurrentSeqID(spec.getCurrentSeqID() + 1);
    clearTimerNotifications(spec.getRegionIndex());
    spec.setState(EConsistentRegionState.PROCESSING);
    String resumeMessage =
        "seqId=" + spec.getCurrentSeqID() + ";retId=" + spec.getToRetireSeqID() + ";pendCkpt=0";
    sendNotification(RESUME_SUBMISSION, resumeMessage);

    if (spec.getTrigger().equals("periodic")) {
      createTimerNotification(
          ETimerEvent.DrainPeriod,
          spec.getPeriod(),
          spec.getRegionIndex(),
          spec.getCurrentTimerSeqId());
    }
    final long now = System.currentTimeMillis();
    spec.setLastCompletedReset(spec.getLastCompletedSeqID());
    spec.setLastResetTime(now);
    spec.getAvgResetTime().addSample(now - spec.getResetStartTimestamp());
    logger.debug("Avg restore time: " + spec.getAvgResetTime().calcAverage());
    spec.setAvgResetTimeMetric((long) spec.getAvgResetTime().calcAverage());
  }

  private void handleBlockingCheckpointDone(Progress progress) {
    BigInteger peId = progress.getPeId();
    long sequenceId = progress.getSequenceId();
    EConsistentRegionState state = spec.getState();
    long currentSeqID = spec.getCurrentSeqID();
    long pendingSeqID = spec.getPendingSeqID();
    logger.debug("blockingCheckpointCompleted invoked. peId: " + peId + " seqId: " + sequenceId);

    if (!spec.getPesInRegion().contains(peId)) {
      spec = null;
      return;
    }
    if (state == EConsistentRegionState.DRAINING) {
      if (sequenceId != currentSeqID) {
        throw new IllegalStateException("Unexpected seqId processed: " + sequenceId);
      }
    } else if (state == EConsistentRegionState.CHECKPOINT_PENDING) {
      if (sequenceId != pendingSeqID) {
        throw new IllegalStateException("Unexpected seqId processed: " + sequenceId);
      }
    } else if (!isHeldDrain(state, sequenceId)) {
      logger.debug("blockingCheckpointCompleted ignored in state " + state);
      spec = null;
      return;
    }

    if (spec.getPeToCompletion().get(peId) == EPeStatus.BlockingCheckpointDone) {
      throw new IllegalStateException("Duplicate completion notification from PE " + peId);
    }

    spec.getPeToCompletion().put(peId, EPeStatus.BlockingCheckpointDone);

    if (state == EConsistentRegionState.STARTED || !isBlockingCheckpointComplete()) {
      return;
    }

    finishBlockingCheckpoint(sequenceId);
  }

  private void handleDrainPeriod() {
    if (curCR.getSpec().getState() == EConsistentRegionState.PROCESSING) {
      spec = new ConsistentRegionSpec(curCR.getSpec());
      logger.trace("Starting drain");
      String drainMessage = "seqId=" + spec.getCurrentSeqID();
      spec.setState(EConsistentRegionState.DRAINING);
      sendNotification(TRIGGER_DRAIN, drainMessage);
      createTimerNotification(
          ETimerEvent.DrainTimeout,
          spec.getDrainTimeout(),
          spec.getRegionIndex(),
          spec.getCurrentTimerSeqId());
      spec.setDrainStartTimestamp(System.currentTimeMillis());
    } else {
      logger.trace("Ignoring " + ETimerEvent.DrainPeriod + " notification");
    }
  }

  public void drain(String opInstanceName, long sequenceID) {
    logger.info("drain invoked. Operator name: " + opInstanceName + " sequenceId: " + sequenceID);

    // Error checks
    if (curCR.getSpec().getOperatorsToStartRegionMap().get(opInstanceName) == null) {
      return;
    }
    // If request is not coming from the trigger operator, ignore.
    if (!curCR.getSpec().getOperatorsToTriggerMap().get(opInstanceName)) {
      return;
    }
    if (!curCR.getSpec().getTrigger().equals("operator driven")) {
      return;
    }

    if (curCR.getSpec().getState() == EConsistentRegionState.STARTED) {
      /*
       * The region is not healthy yet for this operator, which may have started after the PEs, or
       * not have seen their pods yet: the trigger operator drains already. Hold the drain, and the
       * completions the PEs report for it, until the region is healthy for the first time; then
       * complete it, or reset if the region did not start clean (a PE launched again cannot
       * complete a drain before a reset). A trigger operator drains as soon as it asks
       * (ConsistentRegionContext::makeConsistent), and a region resets after a failure only: a
       * reset here would send the region back to its initial state, and the sources would replay
       * what the region processed. A drain of another sequence ID cannot be held: the region
       * resets once healthy, as it did for any drain before.
       */
      spec = new ConsistentRegionSpec(curCR.getSpec());
      if (sequenceID == spec.getCurrentSeqID()) {
        logger.info(
            "Job "
                + jobName
                + " Region "
                + spec.getRegionIndex()
                + ": drain "
                + sequenceID
                + " held until the region is healthy for the first time");
        if (!spec.isDrainHeld()) {
          spec.setDrainHeld(true);
          spec.setDrainStartTimestamp(System.currentTimeMillis());
        }
      } else {
        logger.info(
            "Job "
                + jobName
                + " Region "
                + spec.getRegionIndex()
                + ": unexpected drain "
                + sequenceID
                + " before the region is healthy (expected "
                + spec.getCurrentSeqID()
                + "): the region resets once healthy");
        spec.setMustReset(true);
      }
      return;
    }
    if (curCR.getSpec().getState() != EConsistentRegionState.PROCESSING) {
      return;
    }
    if (sequenceID != curCR.getSpec().getCurrentSeqID()) {
      logger.error("Unexpected sequenceId started by trigger operator: " + sequenceID);
      throw new IllegalStateException("Unexpected sequenceId started by trigger operator");
    }

    spec = new ConsistentRegionSpec(curCR.getSpec());
    spec.setState(EConsistentRegionState.DRAINING);
    spec.setDrainStartTimestamp(System.currentTimeMillis());
    createTimerNotification(
        ETimerEvent.DrainTimeout,
        spec.getDrainTimeout(),
        spec.getRegionIndex(),
        spec.getCurrentTimerSeqId());
  }

  public void reset(boolean force) {
    logger.info("Reset of a consistent region requested:force=" + force);

    if (force) {
      spec = new ConsistentRegionSpec(curCR.getSpec());
      spec.setCurrentMaxResetAttempts(
          spec.getCurrentResetAttempt() + spec.getMaxConsecutiveResetAttempts());
    }
    switch (curCR.getSpec().getState()) {
      case STARTED:
        if (!force) {
          spec = new ConsistentRegionSpec(curCR.getSpec());
        }
        spec.setMustReset(true);
        break;
      case UNHEALTHY:
        // Region will reset anyway once it becomes healthy.
        break;
      case MAXIMUM_RESET_ATTEMPTS_REACHED:
        if (!force) {
          break;
        }
        RegionInfo regionInfo = Utils.checkRegion(curCR, peStore, podStore, jobId);
        logger.info(
            "health "
                + regionInfo.isHealthUnknown()
                + " "
                + regionInfo.isRegionHealthy()
                + " "
                + regionInfo.isCleanStart());
        if (regionInfo.isHealthUnknown() || !regionInfo.isRegionHealthy()) {
          spec.setState(EConsistentRegionState.UNHEALTHY);
          break;
        }
        spec.setRegionHealthy(regionInfo.isRegionHealthy());
        // If region healthy, fall through
      case DRAINING:
      case CHECKPOINT_PENDING:
      case PROCESSING:
      case RESETTING:
        if (!force) {
          spec = new ConsistentRegionSpec(curCR.getSpec());
        }
        resetConsistentRegion();
        break;
    }
  }

  private void sendNotification(String type, String msg) {
    Integer regionIndex = curCR.getSpec().getRegionIndex();
    ConsistentRegionNotification n = new ConsistentRegionNotification(type, msg);
    pendingNotifications.put(regionIndex, n);
  }

  public void sendPendingNotification(ConsistentRegionSpec spec) {
    Integer regionIndex = spec.getRegionIndex();
    if (pendingNotifications.containsKey(regionIndex)) {
      ConsistentRegionNotification n = pendingNotifications.get(regionIndex);
      spec.getPesInRegion()
          .forEach(
              p -> {
                logger.info(
                    "send out notification for region "
                        + regionIndex
                        + " type "
                        + n.getType()
                        + " message "
                        + n.getMessage());
                crNotificationBoard.add(p, regionIndex, n);
                sendNotification(p, pendingNotifications);
              });
      pendingNotifications.remove(regionIndex);
    }
  }

  private void createTimerNotification(
      ETimerEvent event, Double delay, Integer regionIndex, Integer timerSeqId) {
    ConsistentRegionTimerTask task =
        new ConsistentRegionTimerTask(crController, event, regionIndex, timerSeqId);
    logger.info("create timeout notification " + event + " for region " + regionIndex);
    timers[regionIndex].schedule(task, (long) (delay * 1000));
  }

  public void clearTimerNotifications(Integer regionIndex) {
    logger.info("cancel timeout notification for region " + regionIndex);
    timers[regionIndex].cancel();
    timers[regionIndex] = new Timer();
    spec.setCurrentTimerSeqId(spec.getCurrentTimerSeqId() + 1);
  }

  public String getPeName(BigInteger peId) {
    return jobName + "-" + peId;
  }

  public void sendNotification(BigInteger peId, Map<Integer, ConsistentRegionNotification> n) {
    sendNotification(socket, getPeName(peId) + "." + ns, n);
  }

  public void sendNotification(
      DatagramSocket socket, String target, Map<Integer, ConsistentRegionNotification> n) {
    /*
     * Check if the socket is valid.
     */
    if (socket == null) {
      return;
    }
    /*
     * Send the datagram notification.
     */
    try {
      ObjectMapper mapper = new ObjectMapper();
      String json = mapper.writeValueAsString(n);

      byte[] serializedMessage = json.getBytes();
      InetAddress address = InetAddress.getByName(target);

      DatagramPacket packet =
          new DatagramPacket(
              serializedMessage,
              serializedMessage.length,
              address,
              STREAMS_PE_CONSISENT_REGION_PORT);
      socket.send(packet);
      logger.debug("Routing notification sent to " + target + "message " + serializedMessage);
    } catch (IOException ex) {
      logger.warn("Error sending a notification to " + target);
    }
  }
}
