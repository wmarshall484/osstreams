/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.instance;

import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_JOB_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_LAUNCH_COUNT_LABEL_KEY;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.ibm.streams.controller.crds.jobs.Job;
import com.ibm.streams.controller.crds.pes.ProcessingElement;
import com.ibm.streams.controller.instance.utils.JobUtils;
import com.ibm.streams.controller.k8s.pods.pes.RelaunchBackoff;
import com.ibm.streams.mock.instance.MockResource;
import com.ibm.streams.utils.LogCapture;
import com.ibm.streams.utils.Probe;
import io.fabric8.kubernetes.api.model.ContainerStatusBuilder;
import io.fabric8.kubernetes.api.model.DeletionPropagation;
import io.fabric8.kubernetes.api.model.Event;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.client.dsl.NonDeletingOperation;
import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.RuleChain;
import org.junit.rules.TestRule;

/*
 * A PE whose launches fail is launched again after a backoff that grows (RelaunchBackoff), as the
 * kubelet restarts a container in CrashLoopBackOff. The controller runs with short delays here: at
 * once, then 1 s, 2 s, 4 s at most, reset after a launch that ran 5 s; or with 2 minutes where a
 * test acts while PEs wait.
 *
 * The mock server runs every pod it creates; the tests fail a pod by setting its status, with the
 * start and end of its PE container as the kubelet reports them.
 */
public class RelaunchBackoffTest {

  private static final int TIMEOUT = 120;
  private static final RelaunchBackoff BACKOFF =
      new RelaunchBackoff(Duration.ofSeconds(1), Duration.ofSeconds(4), Duration.ofSeconds(5));
  /*
   * How much later than its delay a PE may be set to be launched again: the time is rounded up to
   * the second, and the controller sees the failure a little after the test made it.
   */
  private static final Duration SLACK = Duration.ofSeconds(3);

  private final MockResource mock = new MockResource(BACKOFF);
  private final LogCapture logs = new LogCapture();

  @Rule public TestRule rules = RuleChain.outerRule(logs).around(mock);

  private void submit(String jobName) {
    Job job = JobUtils.makeJob(jobName, JobUtils.parallelSab, 1);
    mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
    mock.assertJobSubmitted(jobName, TIMEOUT);
    awaitLaunch(jobName + "-0", 1);
  }

  private ProcessingElement pe(String name) {
    return mock.getPeClient().withName(name).get();
  }

  private static String jobOf(ProcessingElement pe) {
    return pe.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY);
  }

  /*
   * The pod of a launch of the PE that is not being deleted.
   */
  private Optional<Pod> pod(ProcessingElement pe, int launch) {
    return mock.getPodClient().list().getItems().stream()
        .filter(p -> p.getMetadata().getDeletionTimestamp() == null)
        .filter(
            p ->
                pe.getMetadata()
                    .getUid()
                    .equals(p.getMetadata().getOwnerReferences().get(0).getUid()))
        .filter(
            p ->
                Integer.toString(launch)
                    .equals(p.getMetadata().getLabels().get(STREAMS_LAUNCH_COUNT_LABEL_KEY)))
        .findFirst();
  }

  /*
   * Poll every 50 ms until the condition holds; when it did.
   */
  private static Instant await(String what, Duration timeout, BooleanSupplier condition) {
    var end = Instant.now().plus(timeout);
    while (Instant.now().isBefore(end)) {
      if (condition.getAsBoolean()) {
        return Instant.now();
      }
      try {
        TimeUnit.MILLISECONDS.sleep(50);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        break;
      }
    }
    fail("Timed out waiting for " + what);
    return null;
  }

  /*
   * The PE has the launch and its pod; when the test saw it.
   */
  private Instant awaitLaunch(String name, int launch) {
    return await(
        "launch " + launch + " of PE " + name,
        Duration.ofSeconds(TIMEOUT),
        () -> {
          var pe = pe(name);
          return pe != null
              && pe.getSpec().getLaunchCount() == launch
              && pod(pe, launch).isPresent();
        });
  }

  /*
   * The PE waits to be launched again: when.
   */
  private Instant awaitRelaunchTime(String name) {
    await(
        "PE " + name + " to wait",
        Duration.ofSeconds(TIMEOUT),
        () -> pe(name).getSpec().getRelaunchTime() != null);
    return Instant.parse(pe(name).getSpec().getRelaunchTime());
  }

  private static String time(Instant instant) {
    return instant.truncatedTo(ChronoUnit.SECONDS).toString();
  }

  /*
   * The pod of the PE's current launch fails: its PE container ran for the given time and exited
   * with 1. When it failed.
   */
  private Instant failPod(String name, Duration ran) {
    var pe = pe(name);
    var pod = pod(pe, pe.getSpec().getLaunchCount()).orElseThrow();
    var now = Instant.now();
    pod.getStatus().setPhase("Failed");
    pod.getStatus()
        .setContainerStatuses(
            List.of(
                new ContainerStatusBuilder()
                    .withName("pe")
                    .withNewState()
                    .withNewTerminated()
                    .withExitCode(1)
                    .withReason("Error")
                    .withStartedAt(time(now.minus(ran)))
                    .withFinishedAt(time(now))
                    .endTerminated()
                    .endState()
                    .build()));
    mock.getPodClient().resource(pod).updateStatus();
    return now;
  }

  /*
   * The pod of the PE's current launch runs, and its PE container started the given time ago.
   */
  private void run(String name, Duration ago) {
    var pe = pe(name);
    var pod = pod(pe, pe.getSpec().getLaunchCount()).orElseThrow();
    var start = time(Instant.now().minus(ago));
    pod.getStatus().setPhase("Running");
    pod.getStatus().setStartTime(start);
    pod.getStatus()
        .setContainerStatuses(
            List.of(
                new ContainerStatusBuilder()
                    .withName("pe")
                    .withNewState()
                    .withNewRunning()
                    .withStartedAt(start)
                    .endRunning()
                    .endState()
                    .build()));
    mock.getPodClient().resource(pod).updateStatus();
  }

  /*
   * Until shortly before the time, the PE keeps its launch and its failed pod.
   */
  private void assertWaits(String name, int launch, Instant until) {
    var end = until.minusMillis(300);
    while (Instant.now().isBefore(end)) {
      var pe = pe(name);
      assertEquals(
          "launch of PE " + name + " before " + until, launch, pe.getSpec().getLaunchCount());
      var pod = pod(pe, launch);
      assertTrue("the failed pod of PE " + name, pod.isPresent());
      assertEquals("Failed", pod.get().getStatus().getPhase());
      try {
        TimeUnit.MILLISECONDS.sleep(100);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  /*
   * The pod of the PE's launch fails after a short run: the PE waits the backoff's delay for this
   * many failures in a row, then is launched again. Its new launch.
   */
  private int failAndAwaitRelaunch(String name, int launch, int failures) {
    var delay = BACKOFF.delay(failures);
    var failedAt = failPod(name, Duration.ofSeconds(1));
    if (delay.isZero()) {
      awaitLaunch(name, launch + 1);
    } else {
      var time = awaitRelaunchTime(name);
      var waits = Duration.between(failedAt, time);
      assertTrue(
          "PE "
              + name
              + " waits "
              + waits
              + " after "
              + failures
              + " failures in a row, the delay is "
              + delay,
          waits.compareTo(delay) >= 0 && waits.compareTo(delay.plus(SLACK)) < 0);
      assertEquals(failures, pe(name).getSpec().getConsecutiveFailures());
      assertWaits(name, launch, time);
      var launchedAt = awaitLaunch(name, launch + 1);
      assertFalse("PE " + name + " launched before " + time, launchedAt.isBefore(time));
    }
    var pe = pe(name);
    assertNull(pe.getSpec().getRelaunchTime());
    assertEquals(failures, pe.getSpec().getConsecutiveFailures());
    return launch + 1;
  }

  private List<Event> backoffEvents(String name) {
    return mock.getEventClient().list().getItems().stream()
        .filter(e -> name.equals(e.getInvolvedObject().getName()))
        .filter(e -> "BackOff".equals(e.getReason()))
        .collect(Collectors.toList());
  }

  /*
   * A controller with delays long enough for what a test checks to happen before the PEs that wait
   * are launched again.
   */
  private void restartWithLongDelays() {
    mock.setRelaunchBackoff(
        new RelaunchBackoff(
            Duration.ofSeconds(120), Duration.ofSeconds(120), Duration.ofMinutes(10)));
    mock.restartController();
  }

  /*
   * Set the PE's failures in a row, as if its launches had failed so many times.
   */
  private void setFailures(String name, int failures) {
    mock.getPeClient()
        .withName(name)
        .edit(
            pe -> {
              pe.getSpec().setConsecutiveFailures(failures);
              return pe;
            });
    Probe.watchUntil(
        "Failures",
        TIMEOUT,
        () ->
            mock.getProcessingElementStore()
                .getPeWithName(name)
                .map(pe -> pe.getSpec().getConsecutiveFailures())
                .orElse(-1),
        failures);
  }

  /*
   * No error logged, but the one fabric8 logs when a watch of a controller that a test stopped
   * reconnects after its client's executor shut down (LogCapture.watchReconnectRejected): these
   * tests restart controllers, as BundlePinningTest and ControllerRestartTest do, where it failed
   * BundlePinningTest once (build 49534422771).
   */
  private void assertNoErrorLogged() {
    logs.assertNoNullPointerException();
    logs.assertNoError(LogCapture.watchReconnectRejected());
  }

  /*
   * Every failure in a row doubles the delay before the next launch, up to the maximum: at once,
   * then 1 s, 2 s, 4 s, 4 s. The PE keeps its failed pod while it waits, and each delayed launch is
   * reported by one event.
   */
  @Test
  public void repeatedFailuresWaitLongerUpToTheMaximum() {
    submit("crash");
    var name = "crash-0";
    var expected = List.of(0L, 1L, 2L, 4L, 4L);
    int launch = 1;
    for (int failures = 1; failures <= expected.size(); failures++) {
      assertEquals(Duration.ofSeconds(expected.get(failures - 1)), BACKOFF.delay(failures));
      launch = failAndAwaitRelaunch(name, launch, failures);
    }
    assertEquals(6, launch);
    var events = backoffEvents(name);
    assertEquals(4, events.size());
    assertTrue(
        events.get(0).getMessage(),
        events.stream().allMatch(e -> e.getMessage().contains("launching the PE again in")));
    assertNoErrorLogged();
  }

  /*
   * A launch that runs for the reset time ends the series: the controller forgets the failures
   * while it runs, and a launch that fails after running that long is launched again at once, as
   * the first failure.
   */
  @Test
  public void aLaunchThatRanLongEnoughResetsTheBackoff() {
    submit("reset");
    var name = "reset-0";
    int launch = 1;
    for (int failures = 1; failures <= 3; failures++) {
      launch = failAndAwaitRelaunch(name, launch, failures);
    }
    /*
     * The launch runs for the reset time: its failures are forgotten.
     */
    run(name, BACKOFF.getResetAfter().plusSeconds(1));
    Probe.watchUntil("Failures", 30, () -> pe(name).getSpec().getConsecutiveFailures(), 0);
    launch = failAndAwaitRelaunch(name, launch, 1);
    launch = failAndAwaitRelaunch(name, launch, 2);
    /*
     * A launch that fails after the reset time is the first failure, even if the controller did not
     * see it run.
     */
    failPod(name, BACKOFF.getResetAfter().plusSeconds(1));
    awaitLaunch(name, launch + 1);
    assertEquals(1, pe(name).getSpec().getConsecutiveFailures());
    assertNull(pe(name).getSpec().getRelaunchTime());
    assertNoErrorLogged();
  }

  /*
   * A job deleted while its PE waits: the PE is never launched again.
   */
  @Test
  public void aJobDeletedDuringTheBackoffIsNotLaunchedAgain() {
    submit("gone");
    var name = "gone-0";
    int launch = failAndAwaitRelaunch(name, 1, 1);
    launch = failAndAwaitRelaunch(name, launch, 2);
    failPod(name, Duration.ofSeconds(1));
    var time = awaitRelaunchTime(name);
    var uid = pe(name).getMetadata().getUid();
    mock.getJobClient()
        .withName("gone")
        .withPropagationPolicy(DeletionPropagation.FOREGROUND)
        .delete();
    /*
     * Until well after the time it waited for, and until the job is gone, no new launch.
     */
    var next = Integer.toString(launch + 1);
    var end = time.plus(SLACK);
    while (Instant.now().isBefore(end) || mock.getJobClient().withName("gone").get() != null) {
      var pe = pe(name);
      if (pe != null && pe.getMetadata().getUid().equals(uid)) {
        assertEquals(launch, pe.getSpec().getLaunchCount());
      }
      assertTrue(
          "a pod of launch " + next,
          mock.getPodClient().list().getItems().stream()
              .filter(p -> "gone".equals(p.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY)))
              .noneMatch(
                  p ->
                      next.equals(
                          p.getMetadata().getLabels().get(STREAMS_LAUNCH_COUNT_LABEL_KEY))));
      try {
        TimeUnit.MILLISECONDS.sleep(50);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
      assertTrue("the job is deleted", Instant.now().isBefore(end.plusSeconds(TIMEOUT)));
    }
    mock.assertJobSize(0);
    Probe.watchUntil(
        "PEs",
        TIMEOUT,
        () ->
            mock.getPeClient().list().getItems().stream()
                .filter(p -> "gone".equals(jobOf(p)))
                .count(),
        0L);
    Probe.watchUntil(
        "Pods",
        TIMEOUT,
        () ->
            mock.getPodClient().list().getItems().stream()
                .filter(p -> "gone".equals(p.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY)))
                .count(),
        0L);
    assertNoErrorLogged();
  }

  /*
   * The failed pod of a PE that waits is deleted: the PE is launched again at once (whatever
   * restartDeletedPod says), and keeps its failures in a row: a deletion is no failure.
   */
  @Test
  public void aFailedPodDeletedDuringTheBackoffIsLaunchedAgainAtOnce() {
    restartWithLongDelays();
    submit("deleted");
    var name = "deleted-0";
    assertFalse(pe(name).getSpec().isRestartDeletedPod());
    setFailures(name, 3);
    var failedAt = failPod(name, Duration.ofSeconds(1));
    var time = awaitRelaunchTime(name);
    assertTrue(Duration.between(failedAt, time).compareTo(Duration.ofSeconds(120)) >= 0);
    assertEquals(4, pe(name).getSpec().getConsecutiveFailures());
    var pod = pod(pe(name), 1).orElseThrow();
    mock.getPodClient().withName(pod.getMetadata().getName()).delete();
    var launchedAt = awaitLaunch(name, 2);
    assertTrue("PE " + name + " launched at " + launchedAt, launchedAt.isBefore(time));
    assertNull(pe(name).getSpec().getRelaunchTime());
    assertEquals(4, pe(name).getSpec().getConsecutiveFailures());
    assertNoErrorLogged();
  }

  /*
   * A new controller goes on with the backoff of the previous one: a PE that waits is launched at
   * the time set before the restart, with the same failures; a pod that fails while no controller
   * runs counts one more failure.
   */
  @Test
  public void theBackoffGoesOnAcrossControllerRestarts() throws InterruptedException {
    submit("restart");
    var name = "restart-0";
    setFailures(name, 3);
    failPod(name, Duration.ofSeconds(1));
    var time = awaitRelaunchTime(name);
    mock.restartController();
    var launchedAt = awaitLaunch(name, 2);
    assertFalse("PE " + name + " launched before " + time, launchedAt.isBefore(time));
    assertEquals(4, pe(name).getSpec().getConsecutiveFailures());
    assertNull(pe(name).getSpec().getRelaunchTime());
    /*
     * Launched again once.
     */
    TimeUnit.SECONDS.sleep(2);
    assertEquals(2, pe(name).getSpec().getLaunchCount());
    /*
     * The pod fails while no controller runs: the next one sees it, and waits.
     */
    mock.stopController();
    var failedAt = failPod(name, Duration.ofSeconds(1));
    mock.restartController();
    time = awaitRelaunchTime(name);
    assertEquals(5, pe(name).getSpec().getConsecutiveFailures());
    assertTrue(Duration.between(failedAt, time).compareTo(BACKOFF.delay(5)) >= 0);
    launchedAt = awaitLaunch(name, 3);
    assertFalse("PE " + name + " launched before " + time, launchedAt.isBefore(time));
    assertEquals(
        1, backoffEvents(name).stream().filter(e -> e.getMessage().contains("5 launches")).count());
    assertNoErrorLogged();
  }

  /*
   * A width change launches at once the PEs whose content changes, waiting or not; those whose
   * content does not change keep waiting.
   */
  @Test
  public void aWidthChangeLaunchesWaitingPesAtOnce() {
    restartWithLongDelays();
    final String jobName = "width";
    var widths = new HashMap<String, BigInteger>();
    widths.put("Result.Region1", BigInteger.valueOf(2));
    widths.put("Result.Region2", BigInteger.ONE);
    widths.put("Result.Region3", BigInteger.ONE);
    Job job = JobUtils.makeJobLegacy(jobName, JobUtils.parallelSab, widths);
    mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
    mock.assertJobSubmitted(jobName, BigInteger.ZERO, TIMEOUT);
    var names =
        mock.getPeClient().list().getItems().stream()
            .filter(pe -> jobName.equals(jobOf(pe)))
            .map(pe -> pe.getMetadata().getName())
            .sorted()
            .collect(Collectors.toList());
    assertEquals(6, names.size());
    /*
     * Every PE fails twice in a row: it waits two minutes.
     */
    Map<String, ProcessingElement> before = new TreeMap<>();
    for (var name : names) {
      awaitLaunch(name, 1);
      failPod(name, Duration.ofSeconds(1));
      awaitLaunch(name, 2);
      failPod(name, Duration.ofSeconds(1));
      awaitRelaunchTime(name);
      before.put(name, pe(name));
    }
    var region =
        mock.getParallelRegionClient().list().getItems().stream()
            .filter(pr -> "Result.Region1".equals(pr.getSpec().getAlias()))
            .filter(pr -> jobName.equals(pr.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY)))
            .findFirst()
            .orElseThrow();
    mock.getParallelRegionClient()
        .withName(region.getMetadata().getName())
        .edit(
            pr -> {
              pr.getSpec().setWidth(BigInteger.valueOf(3));
              return pr;
            });
    mock.assertJobSubmitted(jobName, BigInteger.ONE, TIMEOUT);
    int changed = 0;
    int waiting = 0;
    for (var e : before.entrySet()) {
      var pre = e.getValue();
      var cur = pe(e.getKey());
      assertNotNull(cur);
      if (cur.getSpec().getContentId().equals(pre.getSpec().getContentId())) {
        assertEquals(2, cur.getSpec().getLaunchCount());
        assertEquals(pre.getSpec().getRelaunchTime(), cur.getSpec().getRelaunchTime());
        assertEquals(2, cur.getSpec().getConsecutiveFailures());
        assertTrue(pod(cur, 2).isPresent());
        waiting += 1;
      } else {
        awaitLaunch(e.getKey(), 3);
        cur = pe(e.getKey());
        assertNull(cur.getSpec().getRelaunchTime());
        assertEquals(0, cur.getSpec().getConsecutiveFailures());
        changed += 1;
      }
    }
    assertTrue("no PE changed", changed > 0);
    assertTrue("every PE changed", waiting > 0);
    var added =
        mock.getPeClient().list().getItems().stream()
            .filter(pe -> jobName.equals(jobOf(pe)))
            .filter(pe -> !before.containsKey(pe.getMetadata().getName()))
            .collect(Collectors.toList());
    assertEquals(1, added.size());
    awaitLaunch(added.get(0).getMetadata().getName(), 1);
    assertNoErrorLogged();
  }
}
