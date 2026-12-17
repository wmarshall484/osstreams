/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.telemetry;

import static com.ibm.streams.controller.telemetry.TelemetryAttributes.JOB_NAME;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.JOB_UID;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.REGION_INDEX;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.REGION_NOTIFICATION;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.REGION_RESET_ATTEMPT;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.REGION_SEQUENCE_ID;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.REGION_STATE_FROM;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.REGION_STATE_TO;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.REGION_TRIGGER;

import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/*
 * The transitions of the consistent regions, in their operator:
 *
 *  - "streams.consistent_region.transition": the operator moves a region from a state to another
 *    (it handles a notification: a drain, a checkpoint or reset done, a timeout, a change of
 *    health) and writes it; the write is its child.
 *  - "streams.consistent_region.checkpoint": from the drain (DRAINING) to processing again (its
 *    sequence ID), through CHECKPOINT_PENDING; "streams.consistent_region.reset": from RESETTING to
 *    processing (its attempt). Their transitions are their children; one that ends in another way
 *    (UNHEALTHY, a reset, the maximum of attempts) ends with an error.
 *
 * Counted: streams.consistent_region.transitions (by states), and the durations of checkpoints and
 * resets. The states are names (EConsistentRegionState), passed as strings.
 */
public final class ConsistentRegionTraces {

  public static final String TRANSITION = "streams.consistent_region.transition";
  public static final String CHECKPOINT = "streams.consistent_region.checkpoint";
  public static final String RESET = "streams.consistent_region.reset";

  private static final String PROCESSING = "PROCESSING";
  private static final String DRAINING = "DRAINING";
  private static final String CHECKPOINT_PENDING = "CHECKPOINT_PENDING";
  private static final String RESETTING = "RESETTING";

  private final Telemetry telemetry;
  /* "<job>/<region>" -> its checkpoint or reset under way. */
  private final Map<String, Cycle> cycles = new ConcurrentHashMap<>();

  private static final class Cycle {
    final String kind;
    final Span span;
    final long sequenceId;
    final long resetAttempt;
    final long start = System.nanoTime();

    Cycle(String kind, Span span, long sequenceId, long resetAttempt) {
      this.kind = kind;
      this.span = span;
      this.sequenceId = sequenceId;
      this.resetAttempt = resetAttempt;
    }
  }

  /*
   * What a PE's completion is about, as it says (RestApiTelemetry.SUBJECT_PROPERTY): the checkpoint
   * of a sequence ID, or the reset attempt (as the PE counts them) of a reset.
   */
  public static final class Completion {
    final boolean reset;
    final long sequenceId;
    final long resetAttempt;

    private Completion(boolean reset, long sequenceId, long resetAttempt) {
      this.reset = reset;
      this.sequenceId = sequenceId;
      this.resetAttempt = resetAttempt;
    }

    /* A checkpoint done (blocking or not) of the sequence ID. */
    public static Completion checkpoint(long sequenceId) {
      return new Completion(false, sequenceId, -1);
    }

    /* A reset done: resetAttempt as the PE has it, the region's attempt minus one. */
    public static Completion reset(long sequenceId, long resetAttempt) {
      return new Completion(true, sequenceId, resetAttempt);
    }
  }

  ConsistentRegionTraces(Telemetry telemetry) {
    this.telemetry = telemetry;
  }

  /* A region of a job, as the operator knows it. */
  public static final class Region {
    final String jobName;
    final String jobUid;
    final long index;

    /** @param jobUid the UID of the Job resource (the operator's STREAMS_JOB_ID) */
    public Region(String jobName, String jobUid, long index) {
      this.jobName = jobName;
      this.jobUid = jobUid;
      this.index = index;
    }

    String key() {
      return jobName + "/" + index;
    }

    Attributes attributes() {
      var b = Attributes.builder().put(JOB_NAME, jobName).put(REGION_INDEX, index);
      if (jobUid != null) {
        b.put(JOB_UID, jobUid);
      }
      return b.build();
    }
  }

  /* What a transition is: the states, the notification, the sequence ID and reset attempt. */
  public static final class Change {
    final String from;
    final String to;
    final String notification;
    final long sequenceId;
    final long resetAttempt;
    final boolean newResetAttempt;
    final String trigger;

    /** @param newResetAttempt the region starts another attempt to reset (RESETTING again) */
    public Change(
        String from,
        String to,
        String notification,
        long sequenceId,
        long resetAttempt,
        boolean newResetAttempt,
        String trigger) {
      this.from = from;
      this.to = to;
      this.notification = notification;
      this.sequenceId = sequenceId;
      this.resetAttempt = resetAttempt;
      this.newResetAttempt = newResetAttempt;
      this.trigger = trigger;
    }
  }

  /*
   * The context of the region's checkpoint or reset under way that a PE's completion is about, if
   * that one is under way: a checkpoint of the completion's sequence ID, or the reset attempt the
   * completion answers (the region counts its attempts from the next one: the PE's plus one). A
   * late completion (of a checkpoint or attempt that ended) gets none: it would be the child of
   * the next one.
   */
  public java.util.Optional<Context> context(String jobName, long index, Completion completion) {
    var cycle = cycles.get(jobName + "/" + index);
    if (cycle == null || completion == null) {
      return java.util.Optional.empty();
    }
    var matches =
        completion.reset
            ? RESET.equals(cycle.kind) && cycle.resetAttempt == completion.resetAttempt + 1
            : CHECKPOINT.equals(cycle.kind) && cycle.sequenceId == completion.sequenceId;
    return matches
        ? java.util.Optional.of(Context.root().with(cycle.span))
        : java.util.Optional.empty();
  }

  /*
   * The operator moves the region: a span, current until the returned Transition closes, which the
   * caller does once the write is done (written()) or failed (close() alone).
   */
  public Transition transition(Region region, Change change) {
    if (!telemetry.enabled()) {
      return Transition.NOOP;
    }
    var key = region.key();
    /*
     * A drain or a reset that starts opens its cycle (an earlier one that did not end ends, with an
     * error): the transition is its first child.
     */
    var startsCheckpoint =
        DRAINING.equals(change.to)
            && !DRAINING.equals(change.from)
            && !CHECKPOINT_PENDING.equals(change.from);
    var startsReset =
        RESETTING.equals(change.to) && (!RESETTING.equals(change.from) || change.newResetAttempt);
    Cycle cycle = cycles.get(key);
    Cycle opened = null;
    if (startsCheckpoint || startsReset) {
      var kind = startsCheckpoint ? CHECKPOINT : RESET;
      var builder =
          telemetry
              .tracer()
              .spanBuilder(kind)
              .setSpanKind(SpanKind.INTERNAL)
              .setNoParent()
              .setAllAttributes(region.attributes());
      if (startsCheckpoint) {
        builder.setAttribute(REGION_SEQUENCE_ID, change.sequenceId);
        if (change.trigger != null) {
          builder.setAttribute(REGION_TRIGGER, change.trigger);
        }
      } else {
        builder.setAttribute(REGION_RESET_ATTEMPT, change.resetAttempt);
        builder.setAttribute(REGION_SEQUENCE_ID, change.sequenceId);
      }
      opened = new Cycle(kind, builder.startSpan(), change.sequenceId, change.resetAttempt);
    }
    var parent = opened != null ? opened : cycle;
    var span =
        telemetry
            .tracer()
            .spanBuilder(TRANSITION)
            .setSpanKind(SpanKind.INTERNAL)
            .setParent(parent == null ? Context.root() : Context.root().with(parent.span))
            .setAllAttributes(region.attributes())
            .setAttribute(REGION_STATE_FROM, change.from)
            .setAttribute(REGION_STATE_TO, change.to)
            .setAttribute(REGION_NOTIFICATION, change.notification)
            .setAttribute(REGION_SEQUENCE_ID, change.sequenceId)
            .setAttribute(REGION_RESET_ATTEMPT, change.resetAttempt)
            .startSpan();
    return new Transition(this, region, change, span, span.makeCurrent(), cycle, opened);
  }

  /* A transition under way. */
  public static final class Transition implements AutoCloseable {
    static final Transition NOOP = new Transition(null, null, null, null, null, null, null);

    private final ConsistentRegionTraces traces;
    private final Region region;
    private final Change change;
    private final Span span;
    private final Scope scope;
    private final Cycle cycle;
    private final Cycle opened;
    private boolean written;

    Transition(
        ConsistentRegionTraces traces,
        Region region,
        Change change,
        Span span,
        Scope scope,
        Cycle cycle,
        Cycle opened) {
      this.traces = traces;
      this.region = region;
      this.change = change;
      this.span = span;
      this.scope = scope;
      this.cycle = cycle;
      this.opened = opened;
    }

    /* No transition (telemetry off, or the region keeps its state). */
    public static Transition none() {
      return NOOP;
    }

    /* The region's new state is written: the transition took place. */
    public void written() {
      written = true;
    }

    @Override
    public void close() {
      if (traces == null) {
        return;
      }
      scope.close();
      if (!written) {
        span.setStatus(StatusCode.ERROR, "not written");
        span.end();
        if (opened != null) {
          opened.span.setStatus(StatusCode.ERROR, "not written");
          opened.span.end();
        }
        return;
      }
      span.end();
      traces.took(region, change, cycle, opened);
    }
  }

  /* The region moved: count it, and end or open its cycle. */
  private void took(Region region, Change change, Cycle cycle, Cycle opened) {
    telemetry.regionTransitions.add(
        1, Attributes.of(REGION_STATE_FROM, change.from, REGION_STATE_TO, change.to));
    var key = region.key();
    if (opened != null) {
      var previous = cycles.put(key, opened);
      if (previous != null) {
        end(previous, StatusCode.ERROR, "interrupted by " + opened.kind);
      }
      return;
    }
    if (cycle == null) {
      return;
    }
    if (PROCESSING.equals(change.to)) {
      cycles.remove(key, cycle);
      end(cycle, StatusCode.UNSET, null);
    } else if (!DRAINING.equals(change.to)
        && !CHECKPOINT_PENDING.equals(change.to)
        && !RESETTING.equals(change.to)) {
      cycles.remove(key, cycle);
      end(cycle, StatusCode.ERROR, change.to);
    }
  }

  private void end(Cycle cycle, StatusCode status, String why) {
    if (status == StatusCode.ERROR) {
      cycle.span.setStatus(status, why);
    }
    cycle.span.end();
    if (status != StatusCode.ERROR) {
      var seconds = (System.nanoTime() - cycle.start) / 1e9;
      var histogram =
          CHECKPOINT.equals(cycle.kind)
              ? telemetry.regionCheckpointDuration
              : telemetry.regionResetDuration;
      histogram.record(seconds);
    }
  }
}
