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
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.OwnerReference;
import io.fabric8.kubernetes.api.model.OwnerReferenceBuilder;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.fabric8.kubernetes.client.KubernetesClientException;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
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
   * Start the operator with the region and both PEs running: the region becomes PROCESSING.
   */
  private void start(ConsistentRegionSpec spec) {
    pe(PE1, 1, Connectivity.Full, "Running");
    pe(PE2, 1, Connectivity.Full, "Running");
    startWith(spec);
    health(ENotificationType.PodPhase);
    awaitState(EConsistentRegionState.PROCESSING);
  }

  private void startWith(ConsistentRegionSpec spec) {
    var cr = region(spec, 1);
    crStore.put(cr);
    controller =
        new ConsistentRegionController(
            false, client, api, crStore, peStore, podStore, board, null, NS, JOB, JOB_UID, 1);
    controller.onAddition(new Event<>(this, AbstractEvent.Type.ADDITION, null, cr));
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
    var end = System.currentTimeMillis() + WAIT_MS;
    while (!condition.getAsBoolean()) {
      if (System.currentTimeMillis() > end) {
        fail("timed out waiting for " + what);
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
        "state " + state + " (is " + region().getState() + ")", () -> region().getState() == state);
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
