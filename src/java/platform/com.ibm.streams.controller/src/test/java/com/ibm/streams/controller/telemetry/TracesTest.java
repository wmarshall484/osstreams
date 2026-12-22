/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.telemetry;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.StatusCode;
import java.math.BigInteger;
import java.time.Duration;
import java.util.Set;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/*
 * The spans of the submissions of jobs, of the launches and relaunches of PEs and of the
 * transitions of consistent regions, without Kubernetes.
 */
public class TracesTest {

  private TestTelemetry telemetry;

  @Before
  public void on() {
    telemetry = new TestTelemetry();
  }

  @After
  public void off() {
    telemetry.close();
  }

  private static PeTraces.Pe pe(long launch) {
    return new PeTraces.Pe("j", "7", "ns", "2", "pe-uid", launch);
  }

  @Test
  public void submissionAndFirstLaunches() {
    var jobs = Telemetry.get().jobs();
    jobs.start(JobTraces.SUBMIT, "j", "job-uid", "ns", null, 0);
    jobs.jobId("j", BigInteger.valueOf(7));
    jobs.event("j", "WAIT_FOR_PODS");
    var pes = Telemetry.get().pes();
    var launch = pes.startLaunch(pe(1));
    var env = PeTraces.env(launch);
    pes.launched(launch, "j-2-abcde");
    /* Another job's (or an older one's) end does not end it. */
    jobs.submitted("j", "other-uid");
    assertTrue(jobs.isOpen("j"));
    jobs.submitted("j", "job-uid");
    assertFalse(jobs.isOpen("j"));

    var submit = telemetry.spans(JobTraces.SUBMIT).get(0);
    assertEquals("7", submit.getAttributes().get(AttributeKey.stringKey("streams.job.id")));
    assertEquals("j", submit.getAttributes().get(AttributeKey.stringKey("streams.job.name")));
    assertEquals(
        "submitted",
        submit.getAttributes().get(AttributeKey.stringKey("streams.job.submission.outcome")));
    assertEquals("WAIT_FOR_PODS", submit.getEvents().get(0).getName());
    var pe = telemetry.spans(PeTraces.LAUNCH).get(0);
    assertEquals(submit.getTraceId(), pe.getTraceId());
    assertEquals(submit.getSpanId(), pe.getParentSpanId());
    assertEquals(
        "initial", pe.getAttributes().get(AttributeKey.stringKey("streams.pe.launch.kind")));
    assertEquals("2", pe.getAttributes().get(AttributeKey.stringKey("streams.pe.id")));
    assertEquals("j-2-abcde", pe.getAttributes().get(AttributeKey.stringKey("k8s.pod.name")));
    /* The PE's environment carries the launch's context. */
    assertTrue(
        env.get("TRACEPARENT"),
        env.get("TRACEPARENT").matches("00-" + pe.getTraceId() + "-" + pe.getSpanId() + "-0[13]"));
    telemetry.collect();
    assertEquals(1, telemetry.points("streams.job.submission.duration").size());
    assertEquals(1, telemetry.points("streams.pe.launches").size());
  }

  @Test
  public void failedAndDeletedSubmissions() {
    var jobs = Telemetry.get().jobs();
    jobs.start(JobTraces.SUBMIT, "a", "a-uid", "ns", BigInteger.ONE, 0);
    jobs.failed("a", "a-uid", new IllegalArgumentException("secret detail of the spec"));
    jobs.start(JobTraces.WIDTH_CHANGE, "b", "b-uid", "ns", BigInteger.TWO, 3);
    jobs.deleted("b", "b-uid");
    var a = telemetry.spans(JobTraces.SUBMIT).get(0);
    assertEquals(StatusCode.ERROR, a.getStatus().getStatusCode());
    assertEquals(
        IllegalArgumentException.class.getName(),
        a.getAttributes().get(AttributeKey.stringKey("error.type")));
    var b = telemetry.spans(JobTraces.WIDTH_CHANGE).get(0);
    assertEquals(StatusCode.ERROR, b.getStatus().getStatusCode());
    assertEquals(
        Long.valueOf(3), b.getAttributes().get(AttributeKey.longKey("streams.job.generation")));
    /* The message of a failure is not recorded: it may quote the job. */
    assertFalse(telemetry.exported().contains("secret detail"));
  }

  /*
   * A relaunch at once: the next launch is its child. A launch whose pod cannot be created yet is
   * not counted, and the launch tried again is still the relaunch's child; once a pod is created,
   * the relaunch has no other child.
   */
  @Test
  public void relaunchAtOnce() {
    var pes = Telemetry.get().pes();
    pes.relaunch(pe(1), "deleted", 0, null, Duration.ZERO);
    var failed = pes.startLaunch(pe(2));
    pes.failed(failed, new IllegalStateException("no certificate yet"));
    telemetry.collect();
    assertTrue(telemetry.points("streams.pe.launches").isEmpty());
    var launch = pes.startLaunch(pe(2));
    pes.launched(launch, "p");
    var relaunch = telemetry.spans(PeTraces.RELAUNCH).get(0);
    var launches = telemetry.spans(PeTraces.LAUNCH);
    assertEquals(2, launches.size());
    assertEquals(StatusCode.ERROR, launches.get(0).getStatus().getStatusCode());
    for (var next : launches) {
      assertEquals(relaunch.getSpanId(), next.getParentSpanId());
      assertEquals(
          "relaunch", next.getAttributes().get(AttributeKey.stringKey("streams.pe.launch.kind")));
    }
    assertEquals(
        "deleted",
        relaunch.getAttributes().get(AttributeKey.stringKey("streams.pe.relaunch.reason")));
    telemetry.collect();
    var counted = telemetry.metric("streams.pe.launches").orElseThrow();
    var points = new java.util.ArrayList<>(counted.getLongSumData().getPoints());
    assertEquals(1, points.size());
    assertEquals(1, points.get(0).getValue());
    /* The kind of the launch, never the job's name: a job is not a dimension of a metric. */
    assertEquals(
        io.opentelemetry.api.common.Attributes.of(
            AttributeKey.stringKey("streams.pe.launch.kind"), "relaunch"),
        points.get(0).getAttributes());
    /* The relaunch's context is consumed: a later launch of the same count is not its child. */
    pes.launched(pes.startLaunch(pe(2)), "p");
    assertEquals(
        "other",
        telemetry
            .spans(PeTraces.LAUNCH)
            .get(2)
            .getAttributes()
            .get(AttributeKey.stringKey("streams.pe.launch.kind")));
  }

  /* With a backoff, the relaunch spans the wait. */
  @Test
  public void relaunchAfterBackoff() {
    var pes = Telemetry.get().pes();
    pes.relaunch(pe(3), "Failed", 2, Duration.ofSeconds(1), Duration.ofSeconds(20));
    assertTrue(telemetry.spans(PeTraces.RELAUNCH).isEmpty());
    assertEquals(1, pes.waitingCount());
    /* Still waiting: kept. */
    pes.retain(Set.of(PeTraces.waitingKey("pe-uid", 3)));
    assertEquals(1, pes.waitingCount());
    pes.relaunchDue(pe(3), "its backoff is over");
    var relaunch = telemetry.spans(PeTraces.RELAUNCH).get(0);
    assertEquals(
        Double.valueOf(20.0),
        relaunch.getAttributes().get(AttributeKey.doubleKey("streams.pe.relaunch.delay")));
    assertEquals(
        Long.valueOf(2),
        relaunch.getAttributes().get(AttributeKey.longKey("streams.pe.consecutive_failures")));
    assertEquals(2, relaunch.getEvents().size());
    var launch = pes.startLaunch(pe(4));
    pes.launched(launch, "p");
    assertEquals(relaunch.getSpanId(), telemetry.spans(PeTraces.LAUNCH).get(0).getParentSpanId());
    /* A relaunch whose PE no longer waits (deleted) ends. */
    pes.relaunch(pe(5), "Failed", 3, Duration.ofSeconds(1), Duration.ofSeconds(40));
    pes.retain(Set.of());
    assertEquals(0, pes.waitingCount());
    assertEquals(
        StatusCode.ERROR, telemetry.spans(PeTraces.RELAUNCH).get(1).getStatus().getStatusCode());
  }

  private static ConsistentRegionTraces.Region region() {
    return new ConsistentRegionTraces.Region("crjob", "3", 0);
  }

  private static ConsistentRegionTraces.Change change(
      String from, String to, long seq, long attempt, boolean newAttempt) {
    return new ConsistentRegionTraces.Change(
        from, to, "Progress/Drain", seq, attempt, newAttempt, "periodic");
  }

  private static void move(ConsistentRegionTraces.Change change) {
    try (var t = Telemetry.get().regions().transition(region(), change)) {
      t.written();
    }
  }

  @Test
  public void checkpointsAndResets() {
    move(change("PROCESSING", "DRAINING", 1, 0, false));
    move(change("DRAINING", "CHECKPOINT_PENDING", 1, 0, false));
    move(change("CHECKPOINT_PENDING", "PROCESSING", 2, 0, false));
    var checkpoint = telemetry.spans(ConsistentRegionTraces.CHECKPOINT).get(0);
    assertEquals(StatusCode.UNSET, checkpoint.getStatus().getStatusCode());
    assertEquals(
        Long.valueOf(1),
        checkpoint
            .getAttributes()
            .get(AttributeKey.longKey("streams.consistent_region.sequence_id")));
    var transitions = telemetry.spans(ConsistentRegionTraces.TRANSITION);
    assertEquals(3, transitions.size());
    transitions.forEach(t -> assertEquals(checkpoint.getSpanId(), t.getParentSpanId()));
    assertEquals(
        "DRAINING",
        transitions
            .get(0)
            .getAttributes()
            .get(AttributeKey.stringKey("streams.consistent_region.state.to")));
    /* A drain that a reset interrupts fails; the reset retries, then succeeds. */
    move(change("PROCESSING", "DRAINING", 2, 0, false));
    move(change("DRAINING", "RESETTING", 2, 1, true));
    move(change("RESETTING", "RESETTING", 2, 2, true));
    move(change("RESETTING", "PROCESSING", 2, 2, false));
    var checkpoints = telemetry.spans(ConsistentRegionTraces.CHECKPOINT);
    assertEquals(StatusCode.ERROR, checkpoints.get(1).getStatus().getStatusCode());
    var resets = telemetry.spans(ConsistentRegionTraces.RESET);
    assertEquals(2, resets.size());
    assertEquals(StatusCode.ERROR, resets.get(0).getStatus().getStatusCode());
    assertEquals(StatusCode.UNSET, resets.get(1).getStatus().getStatusCode());
    assertEquals(
        Long.valueOf(2),
        resets
            .get(1)
            .getAttributes()
            .get(AttributeKey.longKey("streams.consistent_region.reset_attempt")));
    /* A region that becomes unhealthy ends its cycle with an error. */
    move(change("PROCESSING", "DRAINING", 3, 0, false));
    move(change("DRAINING", "UNHEALTHY", 3, 0, false));
    assertEquals(
        StatusCode.ERROR,
        telemetry.spans(ConsistentRegionTraces.CHECKPOINT).get(2).getStatus().getStatusCode());
    telemetry.collect();
    assertTrue(telemetry.metric("streams.consistent_region.transitions").isPresent());
    assertTrue(telemetry.metric("streams.consistent_region.checkpoint.duration").isPresent());
    assertTrue(telemetry.metric("streams.consistent_region.reset.duration").isPresent());
  }

  /*
   * The context of a region's checkpoint or reset under way, the parent of the PEs' completions;
   * none between them, nor for another region.
   */
  @Test
  public void contextOfTheCycleUnderWay() {
    var regions = Telemetry.get().regions();
    var done1 = ConsistentRegionTraces.Completion.checkpoint(1);
    assertTrue(regions.context("crjob", 0, done1).isEmpty());
    move(change("PROCESSING", "DRAINING", 1, 0, false));
    var context = regions.context("crjob", 0, done1).orElseThrow();
    assertTrue(regions.context("crjob", 1, done1).isEmpty());
    assertTrue(regions.context("other", 0, done1).isEmpty());
    assertTrue(regions.context("crjob", 0, null).isEmpty());
    /* A completion of another checkpoint (a late one), or of a reset: not this one's child. */
    assertTrue(
        regions.context("crjob", 0, ConsistentRegionTraces.Completion.checkpoint(0)).isEmpty());
    assertTrue(
        regions.context("crjob", 0, ConsistentRegionTraces.Completion.reset(1, 0)).isEmpty());
    move(change("DRAINING", "CHECKPOINT_PENDING", 1, 0, false));
    assertTrue(regions.context("crjob", 0, done1).isPresent());
    move(change("CHECKPOINT_PENDING", "PROCESSING", 2, 0, false));
    var checkpoint = telemetry.spans(ConsistentRegionTraces.CHECKPOINT).get(0);
    assertEquals(
        checkpoint.getSpanId(),
        io.opentelemetry.api.trace.Span.fromContext(context).getSpanContext().getSpanId());
    assertTrue(regions.context("crjob", 0, done1).isEmpty());
    /* The next checkpoint: the late completion of the first one is not its child. */
    move(change("PROCESSING", "DRAINING", 2, 0, false));
    assertTrue(regions.context("crjob", 0, done1).isEmpty());
    assertTrue(
        regions.context("crjob", 0, ConsistentRegionTraces.Completion.checkpoint(2)).isPresent());
    /*
     * A reset: the region counts its attempts from the next one (1 once the PEs are told to make
     * attempt 0), and the PEs answer with theirs.
     */
    move(change("DRAINING", "RESETTING", 2, 1, true));
    var reset =
        regions.context("crjob", 0, ConsistentRegionTraces.Completion.reset(1, 0)).orElseThrow();
    assertTrue(
        regions.context("crjob", 0, ConsistentRegionTraces.Completion.checkpoint(2)).isEmpty());
    move(change("RESETTING", "RESETTING", 2, 2, true));
    assertTrue(
        regions.context("crjob", 0, ConsistentRegionTraces.Completion.reset(1, 0)).isEmpty());
    assertTrue(
        regions.context("crjob", 0, ConsistentRegionTraces.Completion.reset(1, 1)).isPresent());
    move(change("RESETTING", "PROCESSING", 2, 2, false));
    assertEquals(
        telemetry.spans(ConsistentRegionTraces.RESET).get(0).getSpanId(),
        io.opentelemetry.api.trace.Span.fromContext(reset).getSpanContext().getSpanId());
    /* The transitions are counted by states, not by job. */
    telemetry.collect();
    assertTrue(
        telemetry.points("streams.consistent_region.transitions").stream()
            .allMatch(a -> a.get(AttributeKey.stringKey("streams.job.name")) == null));
  }

  /* A transition whose write fails did not take place. */
  @Test
  public void unwrittenTransition() {
    try (var t =
        Telemetry.get()
            .regions()
            .transition(region(), change("PROCESSING", "DRAINING", 1, 0, false))) {
      /* the write fails */
    }
    assertEquals(
        StatusCode.ERROR,
        telemetry.spans(ConsistentRegionTraces.TRANSITION).get(0).getStatus().getStatusCode());
    assertEquals(
        StatusCode.ERROR,
        telemetry.spans(ConsistentRegionTraces.CHECKPOINT).get(0).getStatus().getStatusCode());
    /* No cycle stays open: the next transition to processing ends none. */
    move(change("DRAINING", "PROCESSING", 1, 0, false));
    assertEquals(1, telemetry.spans(ConsistentRegionTraces.CHECKPOINT).size());
  }
}
