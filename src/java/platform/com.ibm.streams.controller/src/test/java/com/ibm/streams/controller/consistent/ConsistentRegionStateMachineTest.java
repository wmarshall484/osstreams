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

import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_GENERATION_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_JOB_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_LAUNCH_COUNT_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_PE_LABEL_KEY;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ibm.streams.controller.consistent.rest.ConsistentRegionNotification;
import com.ibm.streams.controller.consistent.rest.ConsistentRegionNotificationBoard;
import com.ibm.streams.controller.consistent.utils.ENotificationType;
import com.ibm.streams.controller.consistent.utils.EProgressType;
import com.ibm.streams.controller.consistent.utils.Notification;
import com.ibm.streams.controller.consistent.utils.Progress;
import com.ibm.streams.controller.crds.crs.ConsistentRegion;
import com.ibm.streams.controller.crds.crs.ConsistentRegionFactory;
import com.ibm.streams.controller.crds.crs.ConsistentRegionSpec;
import com.ibm.streams.controller.crds.crs.ConsistentRegionStore;
import com.ibm.streams.controller.crds.crs.EConsistentRegionState;
import com.ibm.streams.controller.crds.crs.EPeStatus;
import com.ibm.streams.controller.crds.crs.consistent.ConsistentRegionController;
import com.ibm.streams.controller.crds.pes.Connectivity;
import com.ibm.streams.controller.crds.pes.ProcessingElement;
import com.ibm.streams.controller.crds.pes.ProcessingElementSpec;
import com.ibm.streams.controller.crds.pes.ProcessingElementStore;
import com.ibm.streams.controller.k8s.pods.PodStore;
import com.ibm.streams.controller.telemetry.ConsistentRegionTraces;
import com.ibm.streams.controller.telemetry.TestTelemetry;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.OwnerReference;
import io.fabric8.kubernetes.api.model.OwnerReferenceBuilder;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.utils.KubernetesSerialization;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.StatusCode;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.junit.After;
import org.junit.Test;
import org.microbean.kubernetes.controller.AbstractEvent;
import org.microbean.kubernetes.controller.Event;

/*
 * The consistent region operator's state machine, without Kubernetes: the region's resource lives
 * in a store that a fake factory writes, as the API server would, and its modifications come back
 * to the controller from another thread, as the watch brings them. The PEs are the notifications
 * that their REST requests make (checkpoint and reset completions, drain and reset requests), and
 * the PE and pod resources that the operator reads for the health of the region.
 */
public class ConsistentRegionStateMachineTest {

  private static final String JOB = "crjob";
  private static final String JOB_UID = "crjob-uid";
  private static final String NS = "test";
  private static final String CR_NAME = JOB + "-cr0";
  private static final BigInteger PE1 = BigInteger.ONE;
  private static final BigInteger PE2 = BigInteger.TWO;
  private static final long WAIT_MS = 20000;

  private final KubernetesClient client =
      new KubernetesClientBuilder()
          .withConfig(new ConfigBuilder().withMasterUrl("http://127.0.0.1:1/").build())
          .build();
  private final ConsistentRegionStore crStore = new ConsistentRegionStore();
  private final ProcessingElementStore peStore = new ProcessingElementStore();
  private final PodStore podStore = new PodStore();
  private final List<String> sent = new CopyOnWriteArrayList<>();
  /*
   * The board that the PEs read their notifications from: it keeps the last of each PE; the test
   * keeps them all, "<pe> <type> <message>".
   */
  private final ConsistentRegionNotificationBoard board =
      new ConsistentRegionNotificationBoard() {
        @Override
        public void add(BigInteger pe, Integer region, ConsistentRegionNotification n) {
          sent.add(pe + " " + n.getType() + " " + n.getMessage());
          super.add(pe, region, n);
        }
      };
  private final FakeApiServer api = new FakeApiServer();
  private ConsistentRegionController controller;

  /*
   * What the API server does with the writes of the state machine: a write that changes the region
   * gets a new resource version, and its modification comes back from the watch; one that changes
   * nothing leaves the resource as it was, and nothing comes back. A write can also fail.
   */
  private class FakeApiServer extends ConsistentRegionFactory {
    private final ObjectMapper mapper = new ObjectMapper();
    private final ExecutorService watch = Executors.newSingleThreadExecutor();
    final List<ConsistentRegionSpec> writes = new CopyOnWriteArrayList<>();
    final AtomicInteger unchangedWrites = new AtomicInteger();
    final AtomicInteger failedWrites = new AtomicInteger();
    volatile boolean failing;

    @Override
    public ConsistentRegion addConsistentRegion(ConsistentRegion cr, ConsistentRegionSpec spec) {
      if (failing) {
        failedWrites.incrementAndGet();
        throw new KubernetesClientException("injected failure");
      }
      writes.add(spec);
      var prior = crStore.get(CR_NAME);
      if (mapper.valueToTree(spec).equals(mapper.valueToTree(prior.getSpec()))) {
        unchangedWrites.incrementAndGet();
        return prior;
      }
      var version = Integer.parseInt(prior.getMetadata().getResourceVersion()) + 1;
      var cur = region(new ConsistentRegionSpec(spec), version);
      crStore.put(cur);
      watch.execute(
          () ->
              controller.onModification(
                  new Event<>(this, AbstractEvent.Type.MODIFICATION, prior, cur)));
      return cur;
    }

    /*
     * What a restarted operator writes first: every region STARTED, not healthy. A patch that
     * changes nothing keeps the resource version, and the watch brings nothing.
     */
    final AtomicInteger unchangedRestarts = new AtomicInteger();
    final AtomicInteger restartFailures = new AtomicInteger();

    @Override
    public ConsistentRegion updateConsistentRegion(
        ConsistentRegion cr, EConsistentRegionState state, boolean healthy) {
      if (restartFailures.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
        failedWrites.incrementAndGet();
        throw new KubernetesClientException("injected failure");
      }
      var prior = crStore.get(CR_NAME);
      var spec = new ConsistentRegionSpec(prior.getSpec());
      spec.setState(state);
      spec.setRegionHealthy(healthy);
      if (mapper.valueToTree(spec).equals(mapper.valueToTree(prior.getSpec()))) {
        unchangedRestarts.incrementAndGet();
        return prior;
      }
      var version = Integer.parseInt(prior.getMetadata().getResourceVersion()) + 1;
      var cur = region(spec, version);
      crStore.put(cur);
      watch.execute(
          () ->
              controller.onModification(
                  new Event<>(this, AbstractEvent.Type.MODIFICATION, prior, cur)));
      return cur;
    }
  }

  @After
  public void stop() throws Exception {
    if (controller != null) {
      controller.close();
    }
    api.watch.shutdownNow();
    client.close();
  }

  private static OwnerReference owner(String uid) {
    return new OwnerReferenceBuilder().withName(JOB).withUid(uid).build();
  }

  private static ConsistentRegion region(ConsistentRegionSpec spec, int resourceVersion) {
    var cr = new ConsistentRegion();
    cr.setMetadata(
        new ObjectMetaBuilder()
            .withName(CR_NAME)
            .withNamespace(NS)
            .withResourceVersion(Integer.toString(resourceVersion))
            .withLabels(Map.of(STREAMS_JOB_LABEL_KEY, JOB, STREAMS_GENERATION_LABEL_KEY, "0"))
            .withOwnerReferences(owner(JOB_UID))
            .build());
    cr.setSpec(spec);
    return cr;
  }

  /*
   * A region of two PEs: PE 1 runs the start (and trigger) operator Numbers, PE 2 the sink.
   */
  private static ConsistentRegionSpec spec(
      String trigger, double period, double resetTimeout, long maxResetAttempts) {
    var spec = new ConsistentRegionSpec();
    spec.setRegionIndex(0);
    spec.setLogicalIndex(0);
    spec.setNumStartOperators(1);
    spec.setTrigger(trigger);
    spec.setPeriod(period);
    spec.setDrainTimeout(1000);
    spec.setResetTimeout(resetTimeout);
    spec.setMaxConsecutiveResetAttempts(maxResetAttempts);
    spec.setCurrentMaxResetAttempts(maxResetAttempts);
    spec.setPesInRegion(new HashSet<>(List.of(PE1, PE2)));
    spec.setOperatorsToStartRegionMap(new HashMap<>(Map.of("Numbers", true, "Sink", false)));
    spec.setOperatorsToTriggerMap(new HashMap<>(Map.of("Numbers", true, "Sink", false)));
    spec.getPesInRegion().forEach(p -> spec.getPeToCompletion().put(p, EPeStatus.None));
    return spec;
  }

  /*
   * PE id, at launch launchCount, with the connectivity it reported, and the pod of that launch in
   * phase (none if null).
   */
  private void pe(BigInteger id, int launchCount, Connectivity connectivity, String phase) {
    var name = JOB + "-" + id;
    var pe = new ProcessingElement();
    pe.setMetadata(
        new ObjectMetaBuilder()
            .withName(name)
            .withNamespace(NS)
            .withUid("pe-" + id)
            .withLabels(Map.of(STREAMS_JOB_LABEL_KEY, JOB))
            .withOwnerReferences(owner(JOB_UID))
            .build());
    var spec = new ProcessingElementSpec();
    spec.setId(id);
    spec.setLaunchCount(launchCount);
    spec.setConnectivity(connectivity);
    spec.setRegions(Set.of(0));
    pe.setSpec(spec);
    peStore.put(pe);
    podStore.values().removeIf(p -> p.getMetadata().getName().startsWith(name + "-"));
    if (phase != null) {
      var podName = name + "-" + launchCount;
      podStore.put(
          podName,
          new PodBuilder()
              .withNewMetadata()
              .withName(podName)
              .withNamespace(NS)
              .withLabels(
                  Map.of(
                      STREAMS_JOB_LABEL_KEY,
                      JOB,
                      STREAMS_PE_LABEL_KEY,
                      id.toString(),
                      STREAMS_LAUNCH_COUNT_LABEL_KEY,
                      Integer.toString(launchCount)))
              .withOwnerReferences(owner("pe-" + id))
              .endMetadata()
              .withNewStatus()
              .withPhase(phase)
              .endStatus()
              .build());
    }
  }

  /*
   * Start the operator with the region and both PEs running: the region becomes PROCESSING (and a
   * periodic region with a short period DRAINING soon after, which a poll of the state may see
   * first).
   */
  private void start(ConsistentRegionSpec spec) {
    pe(PE1, 1, Connectivity.Full, "Running");
    pe(PE2, 1, Connectivity.Full, "Running");
    startWith(spec);
    health(ENotificationType.PodPhase);
    await(
        () -> "the region to be healthy for the first time (is " + region().getState() + ")",
        () ->
            region().isHealthyFirstTime() && region().getState() != EConsistentRegionState.STARTED);
  }

  private void startWith(ConsistentRegionSpec spec) {
    startWith(spec, false);
  }

  /*
   * Start the operator (restarted: a restart of its pod) with the region as its resource has it.
   * The addition comes from the watch's thread, as the modifications: one after the other.
   */
  private void startWith(ConsistentRegionSpec spec, boolean restarted) {
    var cr = region(spec, 1);
    crStore.put(cr);
    controller =
        new ConsistentRegionController(
            restarted, client, api, crStore, peStore, podStore, board, null, NS, JOB, JOB_UID, 1);
    try {
      api.watch
          .submit(
              () -> controller.onAddition(new Event<>(this, AbstractEvent.Type.ADDITION, null, cr)))
          .get();
    } catch (InterruptedException | ExecutionException e) {
      throw new AssertionError(e);
    }
  }

  private void health(ENotificationType type) {
    var n = new Notification();
    n.setType(type);
    n.setRegionIndex(0);
    controller.addNotification(n);
  }

  private void progress(EProgressType type, BigInteger pe, long seqId, int resetAttempt) {
    var p = new Progress();
    p.setProgressType(type);
    p.setPeId(pe);
    p.setSequenceId(seqId);
    p.setResetAttempt(resetAttempt);
    p.setOpName("Numbers");
    p.setForce(false);
    var n = new Notification();
    n.setType(ENotificationType.Progress);
    n.setRegionIndex(0);
    n.setProgress(p);
    controller.addNotification(n);
  }

  private void reset(boolean force) {
    var p = new Progress();
    p.setProgressType(EProgressType.Reset);
    p.setForce(force);
    var n = new Notification();
    n.setType(ENotificationType.Progress);
    n.setRegionIndex(0);
    n.setProgress(p);
    controller.addNotification(n);
  }

  private ConsistentRegionSpec region() {
    return crStore.get(CR_NAME).getSpec();
  }

  private static void await(String what, BooleanSupplier condition) {
    await(() -> what, condition);
  }

  /*
   * What is waited for is described when the wait times out, as things are then.
   */
  private static void await(Supplier<String> what, BooleanSupplier condition) {
    var end = System.currentTimeMillis() + WAIT_MS;
    while (!condition.getAsBoolean()) {
      if (System.currentTimeMillis() > end) {
        fail("timed out waiting for " + what.get());
      }
      try {
        Thread.sleep(10);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        fail("interrupted");
      }
    }
  }

  private void awaitState(EConsistentRegionState state) {
    await(
        () -> "state " + state + " (is " + region().getState() + ")",
        () -> region().getState() == state);
  }

  /*
   * Both PEs were sent the notification type with the message.
   */
  private void awaitNotification(String type, String message) {
    await(
        type + " " + message + " for both PEs (sent: " + sent + ")",
        () ->
            sent.contains(PE1 + " " + type + " " + message)
                && sent.contains(PE2 + " " + type + " " + message));
  }

  /*
   * The first notification that the PE was sent, of one of the types: "<type> <message>".
   */
  private String awaitFirst(BigInteger pe, String... types) {
    var first = new String[1];
    await(
        "a notification of PE " + pe + " of " + List.of(types) + " (sent: " + sent + ")",
        () -> {
          for (var s : sent) {
            for (var type : types) {
              if (s.startsWith(pe + " " + type + " ")) {
                first[0] = s.substring(pe.toString().length() + 1);
                return true;
              }
            }
          }
          return false;
        });
    return first[0];
  }

  private ConsistentRegionNotification notification(BigInteger pe) {
    return Optional.ofNullable(board.get(pe)).map(n -> n.get(0)).orElse(null);
  }

  /*
   * A periodic region drains every period: the PEs get triggerDrain, report their checkpoints, and
   * get resumeSubmission once all have. Completions that the region does not wait for (another
   * sequence ID, one already reported, one in PROCESSING) are ignored, and the region goes on.
   */
  @Test
  public void periodicCheckpoints() {
    start(spec("periodic", 0.2, 1000, 5));
    awaitNotification("triggerDrain", "seqId=1");
    assertEquals(EConsistentRegionState.DRAINING, region().getState());
    progress(EProgressType.CheckpointDone, PE1, 7, 0);
    progress(EProgressType.CheckpointDone, PE1, 1, 0);
    progress(EProgressType.CheckpointDone, PE1, 1, 0);
    progress(EProgressType.CheckpointDone, PE2, 1, 0);
    awaitNotification("resumeSubmission", "seqId=2;retId=0;pendCkpt=0");
    assertTrue(region().getLastCompletedSeqID() >= 1);
    /*
     * A late completion writes nothing; the next period drains.
     */
    progress(EProgressType.CheckpointDone, PE2, 1, 0);
    awaitNotification("triggerDrain", "seqId=2");
    progress(EProgressType.CheckpointDone, PE1, 2, 0);
    progress(EProgressType.CheckpointDone, PE2, 2, 0);
    awaitNotification("resumeSubmission", "seqId=3;retId=1;pendCkpt=0");
    assertEquals(2, region().getLastCompletedSeqID());
    assertEquals(0, api.unchangedWrites.get());
  }

  /*
   * An operator-driven region drains when its trigger operator asks, with its sequence ID.
   */
  @Test
  public void operatorDrivenCheckpoints() {
    start(spec("operator driven", 1000, 1000, 5));
    progress(EProgressType.Drain, null, 3, 0);
    progress(EProgressType.Drain, null, 1, 0);
    awaitState(EConsistentRegionState.DRAINING);
    progress(EProgressType.CheckpointDone, PE1, 1, 0);
    progress(EProgressType.CheckpointDone, PE2, 1, 0);
    awaitNotification("resumeSubmission", "seqId=2;retId=0;pendCkpt=0");
    assertEquals(1, region().getLastCompletedSeqID());
    progress(EProgressType.Drain, null, 2, 0);
    awaitState(EConsistentRegionState.DRAINING);
    progress(EProgressType.CheckpointDone, PE2, 2, 0);
    progress(EProgressType.CheckpointDone, PE1, 2, 0);
    awaitNotification("resumeSubmission", "seqId=3;retId=1;pendCkpt=0");
    assertEquals(2, region().getLastCompletedSeqID());
  }

  /*
   * The start of a job races its operator: the PEs run and are connected, but the operator has not
   * seen their pods yet (it started after them, and lists them last), so the health of the region
   * is unknown and the region is STARTED. The trigger operator drains (sequence ID 1), and both PEs
   * report the checkpoint. The operator holds the drain until the region is healthy for the first
   * time, then completes it: the region is consistent at 1, and it does not reset (a reset at 0
   * would send the region back to its initial state, and the source would replay what the sink
   * has printed).
   */
  @Test
  public void drainBeforeTheRegionIsHealthyIsHeld() {
    pe(PE1, 1, Connectivity.Full, null);
    pe(PE2, 1, Connectivity.Full, null);
    startWith(spec("operator driven", 1000, 1000, 5));
    health(ENotificationType.PeConnectivity);
    progress(EProgressType.Drain, null, 1, 0);
    progress(EProgressType.CheckpointDone, PE1, 1, 0);
    progress(EProgressType.CheckpointDone, PE2, 1, 0);
    await(
        "the completions of the held drain",
        () -> region().getPeToCompletion().get(PE2) == EPeStatus.CheckpointDone);
    assertEquals(EConsistentRegionState.STARTED, region().getState());
    assertTrue(region().isDrainHeld());
    assertTrue("sent before the region was healthy: " + sent, sent.isEmpty());
    /*
     * The pods are listed: the region is healthy for the first time.
     */
    pe(PE1, 1, Connectivity.Full, "Running");
    pe(PE2, 1, Connectivity.Full, "Running");
    health(ENotificationType.PodPhase);
    assertEquals(
        "resumeSubmission seqId=2;retId=0;pendCkpt=0",
        awaitFirst(PE1, "resumeSubmission", "triggerReset"));
    assertEquals(
        "resumeSubmission seqId=2;retId=0;pendCkpt=0",
        awaitFirst(PE2, "resumeSubmission", "triggerReset"));
    awaitState(EConsistentRegionState.PROCESSING);
    assertEquals(1, region().getLastCompletedSeqID());
    assertEquals(0, region().getLastResetTime());
    assertFalse(region().isDrainHeld());
    /*
     * The next drain is an ordinary one.
     */
    progress(EProgressType.Drain, null, 2, 0);
    awaitState(EConsistentRegionState.DRAINING);
    progress(EProgressType.CheckpointDone, PE1, 2, 0);
    progress(EProgressType.CheckpointDone, PE2, 2, 0);
    awaitNotification("resumeSubmission", "seqId=3;retId=1;pendCkpt=0");
    assertEquals(2, region().getLastCompletedSeqID());
    assertFalse(
        "a reset was sent: " + sent, sent.stream().anyMatch(n -> n.contains("triggerReset")));
  }

  /*
   * A held drain whose completions are not all in when the region becomes healthy goes on as a
   * drain, with the drain timeout from then: the last completion completes it.
   */
  @Test
  public void heldDrainCompletesAfterTheRegionIsHealthy() {
    pe(PE1, 1, Connectivity.Full, "Running");
    pe(PE2, 1, Connectivity.None, "Running");
    startWith(spec("operator driven", 1000, 1000, 5));
    health(ENotificationType.PodPhase);
    progress(EProgressType.Drain, null, 1, 0);
    progress(EProgressType.CheckpointDone, PE1, 1, 0);
    await(
        "the completion of the held drain",
        () -> region().getPeToCompletion().get(PE1) == EPeStatus.CheckpointDone);
    pe(PE2, 1, Connectivity.Full, "Running");
    health(ENotificationType.PeConnectivity);
    awaitState(EConsistentRegionState.DRAINING);
    assertTrue("sent before the drain completed: " + sent, sent.isEmpty());
    progress(EProgressType.CheckpointDone, PE2, 1, 0);
    awaitNotification("resumeSubmission", "seqId=2;retId=0;pendCkpt=0");
    awaitState(EConsistentRegionState.PROCESSING);
    assertEquals(1, region().getLastCompletedSeqID());
    assertEquals(0, region().getLastResetTime());
  }

  /*
   * What may still reset a region before its first checkpoint, to its initial state (sequence ID
   * 0), and so make the sources replay from their start: a failure before the region was healthy
   * for the first time. Here a PE launched again (not a clean start): the held drain goes with the
   * reset, and a late completion of it changes nothing.
   */
  @Test
  public void heldDrainGoesWhenTheStartIsNotClean() {
    pe(PE1, 1, Connectivity.Full, "Running");
    pe(PE2, 1, Connectivity.Full, null);
    startWith(spec("operator driven", 1000, 1000, 5));
    health(ENotificationType.PeConnectivity);
    progress(EProgressType.Drain, null, 1, 0);
    progress(EProgressType.CheckpointDone, PE1, 1, 0);
    await("the held drain", () -> region().isDrainHeld());
    pe(PE2, 2, Connectivity.Full, "Running");
    health(ENotificationType.PodPhase);
    assertEquals(
        "triggerReset seqId=0;resetAttempt=0", awaitFirst(PE1, "resumeSubmission", "triggerReset"));
    assertEquals(EConsistentRegionState.RESETTING, region().getState());
    assertFalse(region().isDrainHeld());
    progress(EProgressType.CheckpointDone, PE2, 1, 0);
    progress(EProgressType.ResetDone, PE1, 0, 0);
    progress(EProgressType.ResetDone, PE2, 0, 0);
    awaitNotification("resumeSubmission", "seqId=2;retId=0;pendCkpt=0");
    assertEquals(EConsistentRegionState.PROCESSING, region().getState());
    assertEquals(0, region().getLastCompletedSeqID());
  }

  /*
   * An operator that restarts resets its regions once they are healthy: a drain that the trigger
   * operator asked for meanwhile is held, and goes with the reset.
   */
  @Test
  public void heldDrainGoesWhenTheOperatorRestarted() {
    var spec = spec("operator driven", 1000, 1000, 5);
    spec.setState(EConsistentRegionState.PROCESSING);
    spec.setRegionHealthy(true);
    spec.setHealthyFirstTime(true);
    spec.setCurrentSeqID(5);
    spec.setLastCompletedSeqID(4);
    spec.setToRetireSeqID(3);
    pe(PE1, 1, Connectivity.Full, null);
    pe(PE2, 1, Connectivity.Full, null);
    startWith(spec, true);
    awaitState(EConsistentRegionState.STARTED);
    progress(EProgressType.Drain, null, 5, 0);
    progress(EProgressType.CheckpointDone, PE1, 5, 0);
    progress(EProgressType.CheckpointDone, PE2, 5, 0);
    await(
        "the completions of the held drain",
        () -> region().getPeToCompletion().get(PE2) == EPeStatus.CheckpointDone);
    pe(PE1, 1, Connectivity.Full, "Running");
    pe(PE2, 1, Connectivity.Full, "Running");
    health(ENotificationType.PodPhase);
    assertEquals(
        "triggerReset seqId=4;resetAttempt=0", awaitFirst(PE1, "resumeSubmission", "triggerReset"));
    assertEquals(4, region().getLastCompletedSeqID());
    assertFalse(region().isDrainHeld());
  }

  /*
   * The operator restarts before it saw the region healthy: the region is STARTED and not healthy
   * already, so the restart's write changes nothing, keeps the resource version, and no
   * modification comes back. The state machine must start all the same, and reset the region once
   * it is healthy (the operator restarted): before, it waited for that modification for good, and
   * the region stayed STARTED.
   */
  @Test
  public void operatorRestartedBeforeTheRegionWasHealthy() {
    pe(PE1, 1, Connectivity.Full, "Running");
    pe(PE2, 1, Connectivity.Full, "Running");
    startWith(spec("operator driven", 1000, 1000, 5), true);
    assertEquals(1, api.unchangedRestarts.get());
    health(ENotificationType.PodPhase);
    assertEquals(
        "triggerReset seqId=0;resetAttempt=0", awaitFirst(PE1, "resumeSubmission", "triggerReset"));
    progress(EProgressType.ResetDone, PE1, 0, 0);
    progress(EProgressType.ResetDone, PE2, 0, 0);
    awaitNotification("resumeSubmission", "seqId=2;retId=0;pendCkpt=0");
    assertEquals(EConsistentRegionState.PROCESSING, region().getState());
  }

  /*
   * The same with a drain held when the operator restarted: the region resets once healthy, the
   * held drain with it, and the region goes on (the trigger operator is not left in
   * makeConsistent).
   */
  @Test
  public void operatorRestartedWhileADrainWasHeld() {
    var spec = spec("operator driven", 1000, 1000, 5);
    spec.setDrainHeld(true);
    spec.getPeToCompletion().put(PE1, EPeStatus.CheckpointDone);
    pe(PE1, 1, Connectivity.Full, null);
    pe(PE2, 1, Connectivity.Full, null);
    startWith(spec, true);
    assertEquals(1, api.unchangedRestarts.get());
    progress(EProgressType.CheckpointDone, PE2, 1, 0);
    pe(PE1, 1, Connectivity.Full, "Running");
    pe(PE2, 1, Connectivity.Full, "Running");
    health(ENotificationType.PodPhase);
    assertEquals(
        "triggerReset seqId=0;resetAttempt=0", awaitFirst(PE1, "resumeSubmission", "triggerReset"));
    assertFalse(region().isDrainHeld());
    progress(EProgressType.ResetDone, PE1, 0, 0);
    progress(EProgressType.ResetDone, PE2, 0, 0);
    awaitNotification("resumeSubmission", "seqId=2;retId=0;pendCkpt=0");
    progress(EProgressType.Drain, null, 2, 0);
    awaitState(EConsistentRegionState.DRAINING);
    progress(EProgressType.CheckpointDone, PE1, 2, 0);
    progress(EProgressType.CheckpointDone, PE2, 2, 0);
    awaitNotification("resumeSubmission", "seqId=3;retId=0;pendCkpt=0");
    assertEquals(2, region().getLastCompletedSeqID());
  }

  /*
   * A restart's write that fails is tried again (the state machine waits for it), and the region
   * resets once healthy.
   */
  @Test
  public void restartWriteThatFailsIsTriedAgain() {
    var spec = spec("operator driven", 1000, 1000, 5);
    spec.setState(EConsistentRegionState.PROCESSING);
    spec.setRegionHealthy(true);
    spec.setHealthyFirstTime(true);
    pe(PE1, 1, Connectivity.Full, "Running");
    pe(PE2, 1, Connectivity.Full, "Running");
    api.restartFailures.set(1);
    startWith(spec, true);
    assertEquals(1, api.failedWrites.get());
    awaitState(EConsistentRegionState.STARTED);
    health(ENotificationType.PodPhase);
    assertEquals(
        "triggerReset seqId=0;resetAttempt=0", awaitFirst(PE1, "resumeSubmission", "triggerReset"));
  }

  /*
   * A drain before the region is healthy that is not of the region's sequence ID cannot be held:
   * the region resets once healthy, as for any drain before.
   */
  @Test
  public void unexpectedDrainBeforeTheRegionIsHealthyResets() {
    pe(PE1, 1, Connectivity.Full, null);
    pe(PE2, 1, Connectivity.Full, null);
    startWith(spec("operator driven", 1000, 1000, 5));
    progress(EProgressType.Drain, null, 3, 0);
    await("the reset asked for", () -> region().isMustReset());
    assertFalse(region().isDrainHeld());
    pe(PE1, 1, Connectivity.Full, "Running");
    pe(PE2, 1, Connectivity.Full, "Running");
    health(ENotificationType.PodPhase);
    assertEquals(
        "triggerReset seqId=0;resetAttempt=0", awaitFirst(PE1, "resumeSubmission", "triggerReset"));
  }

  /*
   * The held drain is in the region's resource only while it is held, so that an operator or a
   * controller of the version before, which refuses fields it does not know, reads the region; and
   * this version ignores the fields of a later one.
   */
  @Test
  public void drainHeldIsWrittenOnlyWhileHeld() {
    var serialization = new KubernetesSerialization();
    var spec = spec("operator driven", 1000, 1000, 5);
    assertFalse(serialization.asJson(region(spec, 1)).contains("drainHeld"));
    spec.setDrainHeld(true);
    var json = serialization.asJson(region(spec, 1));
    assertTrue(json, json.contains("\"drainHeld\":true"));
    var read =
        serialization.unmarshal(
            json.replace("\"drainHeld\"", "\"aLaterField\":{\"a\":1},\"drainHeld\""),
            ConsistentRegion.class);
    assertTrue(read.getSpec().isDrainHeld());
    assertEquals(EConsistentRegionState.STARTED, read.getSpec().getState());
  }

  /*
   * A PE launched again: the controller increments its launch count and resets its connectivity,
   * then creates its pod. The region is unhealthy until the PE runs and reports full connectivity,
   * then resets to its last consistent state.
   */
  @Test
  public void relaunchedPeResetsTheRegion() {
    start(spec("periodic", 1000, 1000, 5));
    pe(PE1, 2, Connectivity.None, null);
    health(ENotificationType.PeConnectivity);
    pe(PE1, 2, Connectivity.None, "Pending");
    health(ENotificationType.PodPhase);
    awaitState(EConsistentRegionState.UNHEALTHY);
    assertNull(notification(PE1));
    pe(PE1, 2, Connectivity.None, "Running");
    health(ENotificationType.PodPhase);
    pe(PE1, 2, Connectivity.Full, "Running");
    health(ENotificationType.PeConnectivity);
    awaitNotification("triggerReset", "seqId=0;resetAttempt=0");
    assertEquals(EConsistentRegionState.RESETTING, region().getState());
    progress(EProgressType.ResetDone, PE1, 0, 0);
    progress(EProgressType.ResetDone, PE2, 0, 0);
    awaitNotification("resumeSubmission", "seqId=2;retId=0;pendCkpt=0");
    assertEquals(EConsistentRegionState.PROCESSING, region().getState());
    assertTrue(region().getLastResetTime() > 0);
  }

  /*
   * With telemetry on: a checkpoint, from the drain to processing again, is a span; so is a reset,
   * from a failure to processing again; each transition is a child of its cycle, and the write of
   * the region is the transition's child (no write here: the factory is fake).
   */
  @Test
  public void transitionsAreTraced() {
    try (var telemetry = new TestTelemetry()) {
      start(spec("operator driven", 1000, 1000, 5));
      progress(EProgressType.Drain, null, 1, 0);
      awaitState(EConsistentRegionState.DRAINING);
      progress(EProgressType.CheckpointDone, PE1, 1, 0);
      progress(EProgressType.CheckpointDone, PE2, 1, 0);
      awaitNotification("resumeSubmission", "seqId=2;retId=0;pendCkpt=0");
      var checkpoint = telemetry.awaitSpan(ConsistentRegionTraces.CHECKPOINT, s -> true, WAIT_MS);
      assertEquals(
          Long.valueOf(1),
          checkpoint
              .getAttributes()
              .get(AttributeKey.longKey("streams.consistent_region.sequence_id")));
      assertEquals(JOB, checkpoint.getAttributes().get(AttributeKey.stringKey("streams.job.name")));
      var inCheckpoint =
          telemetry.spans(
              s ->
                  s.getName().equals(ConsistentRegionTraces.TRANSITION)
                      && s.getParentSpanId().equals(checkpoint.getSpanId()));
      assertEquals(
          List.of("PROCESSING>DRAINING", "DRAINING>PROCESSING"),
          inCheckpoint.stream()
              .map(
                  t ->
                      t.getAttributes()
                              .get(AttributeKey.stringKey("streams.consistent_region.state.from"))
                          + ">"
                          + t.getAttributes()
                              .get(AttributeKey.stringKey("streams.consistent_region.state.to")))
              .collect(Collectors.toList()));
      /*
       * A PE fails: the region is unhealthy, then resets once it is healthy again.
       */
      pe(PE1, 2, Connectivity.None, null);
      health(ENotificationType.PeConnectivity);
      pe(PE1, 2, Connectivity.None, "Pending");
      health(ENotificationType.PodPhase);
      awaitState(EConsistentRegionState.UNHEALTHY);
      pe(PE1, 2, Connectivity.Full, "Running");
      health(ENotificationType.PeConnectivity);
      awaitNotification("triggerReset", "seqId=1;resetAttempt=0");
      progress(EProgressType.ResetDone, PE1, 1, 0);
      progress(EProgressType.ResetDone, PE2, 1, 0);
      var reset = telemetry.awaitSpan(ConsistentRegionTraces.RESET, s -> true, WAIT_MS);
      awaitState(EConsistentRegionState.PROCESSING);
      assertEquals(StatusCode.UNSET, reset.getStatus().getStatusCode());
      telemetry.collect();
      assertTrue(telemetry.metric("streams.consistent_region.transitions").isPresent());
      assertTrue(telemetry.metric("streams.consistent_region.checkpoint.duration").isPresent());
      assertTrue(telemetry.metric("streams.consistent_region.reset.duration").isPresent());
    }
  }

  /*
   * Resets that do not complete within the reset timeout are attempted again, up to
   * maxConsecutiveResetAttempts; then the region stops (MAXIMUM_RESET_ATTEMPTS_REACHED, the PEs get
   * resetFailed) until a forced reset, which allows as many attempts again.
   */
  @Test
  public void maxConsecutiveResetAttempts() {
    start(spec("periodic", 1000, 1, 2));
    reset(false);
    awaitNotification("triggerReset", "seqId=0;resetAttempt=0");
    awaitNotification("triggerReset", "seqId=0;resetAttempt=1");
    awaitNotification("resetFailed", "seqId=0");
    assertEquals(EConsistentRegionState.MAXIMUM_RESET_ATTEMPTS_REACHED, region().getState());
    /*
     * A reset done for an attempt that timed out changes nothing.
     */
    progress(EProgressType.ResetDone, PE1, 0, 1);
    reset(true);
    awaitNotification("triggerReset", "seqId=0;resetAttempt=2");
    progress(EProgressType.ResetDone, PE1, 0, 2);
    progress(EProgressType.ResetDone, PE2, 0, 2);
    awaitNotification("resumeSubmission", "seqId=2;retId=0;pendCkpt=0");
    assertEquals(EConsistentRegionState.PROCESSING, region().getState());
  }

  /*
   * A write that leaves the region as it was (a second reset asked before the region is healthy)
   * brings no modification back: the state machine must not wait for one.
   */
  @Test
  public void unchangedWriteDoesNotStall() {
    pe(PE1, 1, Connectivity.Full, "Pending");
    pe(PE2, 1, Connectivity.Full, "Running");
    startWith(spec("periodic", 1000, 1000, 5));
    reset(false);
    await("the first reset request", () -> region().isMustReset());
    reset(false);
    await("the second reset request", () -> api.unchangedWrites.get() == 1);
    pe(PE1, 1, Connectivity.Full, "Running");
    health(ENotificationType.PodPhase);
    awaitNotification("triggerReset", "seqId=0;resetAttempt=0");
    assertEquals(EConsistentRegionState.RESETTING, region().getState());
  }

  /*
   * A write that fails is lost, and the state machine goes on with the next notifications.
   */
  @Test
  public void failedWriteDoesNotStall() {
    start(spec("periodic", 1000, 1000, 5));
    api.failing = true;
    reset(false);
    await("the failed write", () -> api.failedWrites.get() == 1);
    api.failing = false;
    reset(false);
    awaitNotification("triggerReset", "seqId=0;resetAttempt=0");
    assertEquals(EConsistentRegionState.RESETTING, region().getState());
  }
}
