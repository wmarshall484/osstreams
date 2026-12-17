/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.k8s.pods.pes;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;

import io.fabric8.kubernetes.api.model.ContainerStatusBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.Test;

/*
 * The delays of the relaunch backoff, and the run time of a launch from its pod.
 */
public class RelaunchBackoffPolicyTest {

  private static final Instant NOW = Instant.parse("2026-12-13T12:00:00Z");

  /*
   * The kubelet's: at once after the first failure, then 10 s, doubled for each failure in a row, at
   * most 5 minutes.
   */
  @Test
  public void defaultDelaysAreTheKubelets() {
    var backoff = RelaunchBackoff.DEFAULT;
    var expected = List.of(0L, 0L, 10L, 20L, 40L, 80L, 160L, 300L, 300L, 300L);
    for (int failures = 0; failures < expected.size(); failures++) {
      assertEquals(
          "delay after " + failures + " failures",
          Duration.ofSeconds(expected.get(failures)),
          backoff.delay(failures));
    }
    assertEquals(Duration.ofMinutes(5), backoff.delay(64));
    assertEquals(Duration.ofMinutes(5), backoff.delay(Integer.MAX_VALUE));
    assertEquals(Duration.ofMinutes(10), backoff.getResetAfter());
    assertEquals(Duration.ofSeconds(1), backoff.getTick());
  }

  @Test
  public void delaysGrowUpToTheMaximum() {
    var backoff =
        new RelaunchBackoff(Duration.ofSeconds(1), Duration.ofSeconds(5), Duration.ofSeconds(9));
    var expected = List.of(0L, 0L, 1L, 2L, 4L, 5L, 5L);
    for (int failures = 0; failures < expected.size(); failures++) {
      assertEquals(Duration.ofSeconds(expected.get(failures)), backoff.delay(failures));
    }
    assertEquals(Duration.ofMillis(100), backoff.getTick());
  }

  /*
   * A launch that fails counts one more failure in a row, unless it ran for the reset time: it is
   * then the first again.
   */
  @Test
  public void aLongRunResetsTheFailures() {
    var backoff = RelaunchBackoff.DEFAULT;
    assertEquals(1, backoff.failures(0, Duration.ZERO));
    assertEquals(4, backoff.failures(3, Duration.ofSeconds(5)));
    assertEquals(4, backoff.failures(3, Duration.ofMinutes(10).minusMillis(1)));
    assertEquals(1, backoff.failures(3, Duration.ofMinutes(10)));
    assertEquals(1, backoff.failures(3, Duration.ofHours(5)));
    assertEquals(Integer.MAX_VALUE, backoff.failures(Integer.MAX_VALUE, Duration.ZERO));
  }

  @Test
  public void invalidBackoffsAreRefused() {
    var second = Duration.ofSeconds(1);
    assertThrows(
        IllegalArgumentException.class, () -> new RelaunchBackoff(Duration.ZERO, second, second));
    assertThrows(
        IllegalArgumentException.class,
        () -> new RelaunchBackoff(second.multipliedBy(2), second, second));
    assertThrows(
        IllegalArgumentException.class, () -> new RelaunchBackoff(second, second, Duration.ZERO));
  }

  private static Pod pod(String phase, String startTime) {
    return new PodBuilder()
        .withNewMetadata()
        .withName("pod")
        .endMetadata()
        .withNewStatus()
        .withPhase(phase)
        .withStartTime(startTime)
        .endStatus()
        .build();
  }

  /*
   * How long a launch ran: from the start to the end of its PE container, or else from the start of
   * its pod until now.
   */
  @Test
  public void runTimeOfALaunch() {
    var pod = pod("Failed", "2026-12-13T11:00:00Z");
    pod.getStatus()
        .setContainerStatuses(
            List.of(
                new ContainerStatusBuilder()
                    .withName("pe")
                    .withNewState()
                    .withNewTerminated()
                    .withExitCode(1)
                    .withStartedAt("2026-12-13T11:58:00Z")
                    .withFinishedAt("2026-12-13T11:58:03Z")
                    .endTerminated()
                    .endState()
                    .build()));
    assertEquals(Duration.ofSeconds(3), ProcessingElementRelauncher.runTime(pod, NOW));
    assertEquals(
        Duration.ofHours(1),
        ProcessingElementRelauncher.runTime(pod("Failed", "2026-12-13T11:00:00Z"), NOW));
    assertEquals(Duration.ZERO, ProcessingElementRelauncher.runTime(pod("Failed", null), NOW));
    assertEquals(
        Duration.ZERO,
        ProcessingElementRelauncher.runTime(pod("Failed", "2026-12-13T12:00:05Z"), NOW));
    assertEquals(Duration.ZERO, ProcessingElementRelauncher.runTime(new PodBuilder().build(), NOW));
  }

  /*
   * A pod whose init container (the pull of a pinned bundle) failed, after up to its timeout: the
   * PE did not run, whatever the time the pod took. Its run time counts from the PE container's
   * start.
   */
  @Test
  public void runTimeOfALaunchWhoseInitContainerFailed() {
    var pod = pod("Failed", "2026-12-13T11:00:00Z");
    pod.getStatus()
        .setInitContainerStatuses(
            List.of(
                new ContainerStatusBuilder()
                    .withName("bundle")
                    .withNewState()
                    .withNewTerminated()
                    .withExitCode(1)
                    .withStartedAt("2026-12-13T11:00:01Z")
                    .withFinishedAt("2026-12-13T11:10:01Z")
                    .endTerminated()
                    .endState()
                    .build()));
    pod.getStatus()
        .setContainerStatuses(
            List.of(
                new ContainerStatusBuilder()
                    .withName("pe")
                    .withNewState()
                    .withNewWaiting()
                    .withReason("PodInitializing")
                    .endWaiting()
                    .endState()
                    .build()));
    assertEquals(Duration.ZERO, ProcessingElementRelauncher.runTime(pod, NOW));
    assertNull(ProcessingElementRelauncher.startTime(pod));
    /* Without container statuses, the same: the pod has an init container. */
    pod.getStatus().setContainerStatuses(List.of());
    assertEquals(Duration.ZERO, ProcessingElementRelauncher.runTime(pod, NOW));
    pod = pod("Running", "2026-12-13T11:00:00Z");
    pod.setSpec(
        new io.fabric8.kubernetes.api.model.PodSpecBuilder()
            .addNewInitContainer()
            .withName("bundle")
            .endInitContainer()
            .build());
    assertEquals(Duration.ZERO, ProcessingElementRelauncher.runTime(pod, NOW));
    assertNull(ProcessingElementRelauncher.startTime(pod));
    /* Once its PE container runs, from its start. */
    pod.getStatus()
        .setContainerStatuses(
            List.of(
                new ContainerStatusBuilder()
                    .withName("pe")
                    .withNewState()
                    .withNewRunning()
                    .withStartedAt("2026-12-13T11:50:00Z")
                    .endRunning()
                    .endState()
                    .build()));
    assertEquals(Duration.ofMinutes(10), ProcessingElementRelauncher.runTime(pod, NOW));
    assertEquals(Instant.parse("2026-12-13T11:50:00Z"), ProcessingElementRelauncher.startTime(pod));
  }

  @Test
  public void startTimeOfARunningPod() {
    var pod = pod("Running", "2026-12-13T11:00:00Z");
    assertEquals(Instant.parse("2026-12-13T11:00:00Z"), ProcessingElementRelauncher.startTime(pod));
    pod.getStatus()
        .setContainerStatuses(
            List.of(
                new ContainerStatusBuilder()
                    .withName("pe")
                    .withNewState()
                    .withNewRunning()
                    .withStartedAt("2026-12-13T11:00:07Z")
                    .endRunning()
                    .endState()
                    .build()));
    assertEquals(Instant.parse("2026-12-13T11:00:07Z"), ProcessingElementRelauncher.startTime(pod));
    assertNull(ProcessingElementRelauncher.startTime(pod("Pending", null)));
  }
}
