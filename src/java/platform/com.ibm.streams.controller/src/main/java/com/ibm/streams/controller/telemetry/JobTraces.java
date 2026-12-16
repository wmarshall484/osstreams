/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.telemetry;

import static com.ibm.streams.controller.telemetry.TelemetryAttributes.JOB_GENERATION;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.JOB_ID;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.JOB_NAME;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.JOB_OUTCOME;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.JOB_SUBMISSION_KIND;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.K8S_NAMESPACE_NAME;

import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import java.math.BigInteger;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/*
 * The submissions of jobs: a span "streams.job.submit" from the job's creation (the controller sees
 * it, gives it an ID, loads its bundle and makes its models) to its status Submitted, once its
 * resources and the pods of its PEs exist; "streams.job.width_change" for the resubmission of a
 * width change. The steps of the job state machine are events of the span; the creation of the
 * resources and the PEs' first launches (PeTraces) its children. A job deleted or failed while it
 * is submitted ends it with an error.
 *
 * Kept in memory, by job name: the submission of a job that a controller found when it started
 * (resumed) has no span.
 */
public final class JobTraces {

  public static final String SUBMIT = "streams.job.submit";
  public static final String WIDTH_CHANGE = "streams.job.width_change";

  private final Telemetry telemetry;
  private final Map<String, Submission> open = new ConcurrentHashMap<>();

  private static final class Submission {
    final String uid;
    final Span span;
    final long start;
    final String kind;

    Submission(String uid, Span span, String kind) {
      this.uid = uid;
      this.span = span;
      this.start = System.nanoTime();
      this.kind = kind;
    }
  }

  JobTraces(Telemetry telemetry) {
    this.telemetry = telemetry;
  }

  /*
   * A submission of the job starts (kind SUBMIT or WIDTH_CHANGE), the child of the current context
   * (a request to the REST API that changes a width, say): a previous one still open ends.
   */
  public void start(
      String kind,
      String jobName,
      String jobUid,
      String namespace,
      BigInteger jobId,
      long generation) {
    if (!telemetry.enabled()) {
      return;
    }
    var builder =
        telemetry
            .tracer()
            .spanBuilder(kind)
            .setSpanKind(SpanKind.INTERNAL)
            .setAttribute(JOB_NAME, jobName)
            .setAttribute(JOB_GENERATION, generation);
    if (jobId != null) {
      builder.setAttribute(JOB_ID, jobId.toString());
    }
    if (namespace != null) {
      builder.setAttribute(K8S_NAMESPACE_NAME, namespace);
    }
    var previous = open.put(jobName, new Submission(jobUid, builder.startSpan(), kind));
    if (previous != null) {
      end(jobName, previous, StatusCode.ERROR, "superseded");
    }
  }

  private Optional<Submission> of(String jobName, String jobUid) {
    var s = open.get(jobName);
    if (s == null || (jobUid != null && s.uid != null && !s.uid.equals(jobUid))) {
      return Optional.empty();
    }
    return Optional.of(s);
  }

  /* The context of the job's submission, if one is open: what it does is its child. */
  public Optional<Context> context(String jobName) {
    var s = open.get(jobName);
    return s == null ? Optional.empty() : Optional.of(Context.root().with(s.span));
  }

  /* Makes the job's submission current, if one is open (try-with-resources). */
  public Scope makeCurrent(String jobName) {
    var s = open.get(jobName);
    return s == null ? Scope.noop() : s.span.makeCurrent();
  }

  /* The job got its ID (after the span started). */
  public void jobId(String jobName, BigInteger jobId) {
    var s = open.get(jobName);
    if (s != null && jobId != null) {
      s.span.setAttribute(JOB_ID, jobId.toString());
    }
  }

  /* A step of the submission (the job state machine's states). */
  public void event(String jobName, String name) {
    var s = open.get(jobName);
    if (s != null) {
      s.span.addEvent(name);
    }
  }

  /* The job is submitted: its status is Submitted. */
  public void submitted(String jobName, String jobUid) {
    of(jobName, jobUid).ifPresent(s -> end(jobName, s, StatusCode.UNSET, "submitted"));
  }

  /*
   * The submission failed: the class of the failure is recorded, never its message (it may quote
   * the job's spec).
   */
  public void failed(String jobName, String jobUid, Throwable failure) {
    of(jobName, jobUid)
        .ifPresent(
            s -> {
              s.span.setAttribute(
                  TelemetryAttributes.ERROR_TYPE,
                  failure == null ? "failed" : failure.getClass().getName());
              end(jobName, s, StatusCode.ERROR, "failed");
            });
  }

  /* The job is deleted: a submission still open ends. */
  public void deleted(String jobName, String jobUid) {
    of(jobName, jobUid).ifPresent(s -> end(jobName, s, StatusCode.ERROR, "deleted"));
  }

  private void end(String jobName, Submission s, StatusCode status, String outcome) {
    open.remove(jobName, s);
    s.span.setAttribute(JOB_OUTCOME, outcome);
    if (status != StatusCode.UNSET) {
      s.span.setStatus(status, outcome);
    }
    s.span.end();
    var metric = Attributes.builder().put(JOB_OUTCOME, outcome).put(JOB_SUBMISSION_KIND, s.kind);
    if (status == StatusCode.ERROR) {
      metric.put(TelemetryAttributes.ERROR_TYPE, outcome);
    }
    telemetry.jobSubmissionDuration.record((System.nanoTime() - s.start) / 1e9, metric.build());
  }

  /* Whether a submission of the job is open (for tests). */
  public boolean isOpen(String jobName) {
    return open.containsKey(jobName);
  }
}
