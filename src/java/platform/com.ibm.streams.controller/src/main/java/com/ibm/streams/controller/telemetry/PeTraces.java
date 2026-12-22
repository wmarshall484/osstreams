/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.telemetry;

import static com.ibm.streams.controller.telemetry.TelemetryAttributes.JOB_ID;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.JOB_NAME;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.K8S_NAMESPACE_NAME;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.K8S_POD_NAME;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.PE_CONSECUTIVE_FAILURES;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.PE_ID;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.PE_LAUNCH_COUNT;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.PE_LAUNCH_KIND;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.PE_RELAUNCH_DELAY;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.PE_RELAUNCH_REASON;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.PE_RUN_TIME;

import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/*
 * The launches of processing elements:
 *
 *  - "streams.pe.launch": the controller creates the pod of a launch of a PE (its first, or the
 *    next after a relaunch or a width change). The child of the job's submission while it is
 *    submitted, of the relaunch that asked for it, or a root. Its trace context goes to the PE
 *    (TRACEPARENT), whose requests to the controller's REST API then join the trace.
 *  - "streams.pe.relaunch": the pod of the PE's launch ended, and the PE is launched again, at
 *    once or once its backoff is over: the span covers the wait (streams.pe.relaunch.delay), and
 *    the next launch is its child.
 *
 * Kept in memory: a controller that starts does not know the relaunches its predecessor decided.
 */
public final class PeTraces {

  public static final String LAUNCH = "streams.pe.launch";
  public static final String RELAUNCH = "streams.pe.relaunch";
  /* The environment variables of the trace context of a PE (the environment carrier). */
  public static final String TRACEPARENT_ENV = "TRACEPARENT";
  public static final String TRACESTATE_ENV = "TRACESTATE";

  /* How long the context of a relaunch waits for the launch it asked for. */
  private static final long PARENT_TTL_NANOS = Duration.ofMinutes(15).toNanos();
  private static final int MAX_PARENTS = 10_000;

  private final Telemetry telemetry;
  /* "<PE UID>/<launch>" -> the context of the relaunch that asked for that launch, and when. */
  private final Map<String, Map.Entry<Context, Long>> parents;
  /* "<PE UID>/<launch>" -> the relaunch of the PE after that launch, while it waits its backoff. */
  private final Map<String, Span> waiting = new ConcurrentHashMap<>();

  PeTraces(Telemetry telemetry) {
    this.telemetry = telemetry;
    this.parents =
        java.util.Collections.synchronizedMap(
            new LinkedHashMap<>() {
              @Override
              protected boolean removeEldestEntry(Map.Entry<String, Map.Entry<Context, Long>> e) {
                return size() > MAX_PARENTS;
              }
            });
  }

  private static String key(String peUid, long launch) {
    return peUid + "/" + launch;
  }

  /* What a PE launch is about. */
  public static final class Pe {
    final String jobName;
    final String jobId;
    final String namespace;
    final String peId;
    final String peUid;
    final long launch;

    /** @param launch the PE's launch count: the launch that the pod is for, or that ended */
    public Pe(
        String jobName, String jobId, String namespace, String peId, String peUid, long launch) {
      this.jobName = jobName;
      this.jobId = jobId;
      this.namespace = namespace;
      this.peId = peId;
      this.peUid = peUid;
      this.launch = launch;
    }

    Attributes attributes() {
      var b =
          Attributes.builder().put(JOB_NAME, jobName).put(PE_ID, peId).put(PE_LAUNCH_COUNT, launch);
      if (jobId != null) {
        b.put(JOB_ID, jobId);
      }
      if (namespace != null) {
        b.put(K8S_NAMESPACE_NAME, namespace);
      }
      return b.build();
    }
  }

  /* A launch of a PE whose pod is being created: startLaunch(), then launched() or failed(). */
  public static final class Launch {
    private static final Launch NONE = new Launch(Span.getInvalid(), null, null, false);

    private final Span span;
    private final Pe pe;
    private final String kind;
    private final boolean relaunch;

    private Launch(Span span, Pe pe, String kind, boolean relaunch) {
      this.span = span;
      this.pe = pe;
      this.kind = kind;
      this.relaunch = relaunch;
    }

    /* The launch's span: invalid with telemetry off. */
    public Span span() {
      return span;
    }
  }

  /*
   * The launch of a PE starts: its pod is created next. The parent: the relaunch that asked for it,
   * or else the job's submission, or else none. The span's context goes to the pod (env()); end it
   * with launched() or failed(). The relaunch's context stays until the pod is created: a launch
   * that fails (its spec cannot be built yet) and is tried again at a later event is still its
   * child.
   */
  public Launch startLaunch(Pe pe) {
    if (!telemetry.enabled()) {
      return Launch.NONE;
    }
    Context parent = null;
    String kind;
    var key = key(pe.peUid, pe.launch);
    var relaunch = parents.get(key);
    if (relaunch != null && System.nanoTime() - relaunch.getValue() >= PARENT_TTL_NANOS) {
      parents.remove(key, relaunch);
      relaunch = null;
    }
    if (relaunch != null) {
      parent = relaunch.getKey();
      kind = "relaunch";
    } else {
      kind = pe.launch <= 1 ? "initial" : "other";
      parent = telemetry.jobs().context(pe.jobName).orElse(null);
    }
    var builder =
        telemetry
            .tracer()
            .spanBuilder(LAUNCH)
            .setSpanKind(SpanKind.INTERNAL)
            .setAllAttributes(pe.attributes())
            .setAttribute(PE_LAUNCH_KIND, kind);
    if (parent != null) {
      builder.setParent(parent);
    } else {
      builder.setNoParent();
    }
    return new Launch(builder.startSpan(), pe, kind, relaunch != null);
  }

  /*
   * The pod of the launch is created: the launch counts (streams.pe.launches), and the relaunch
   * that asked for it has no other child.
   */
  public void launched(Launch launch, String podName) {
    if (launch.pe == null) {
      return;
    }
    if (launch.relaunch) {
      parents.remove(key(launch.pe.peUid, launch.pe.launch));
    }
    telemetry.peLaunches.add(1, Attributes.of(PE_LAUNCH_KIND, launch.kind));
    if (podName != null) {
      launch.span.setAttribute(K8S_POD_NAME, podName);
    }
    launch.span.end();
  }

  /*
   * The pod of the launch could not be created: the class of the failure, never its message. Not
   * counted as a launch.
   */
  public void failed(Launch launch, Throwable failure) {
    if (launch.pe == null) {
      return;
    }
    launch.span.setAttribute(TelemetryAttributes.ERROR_TYPE, failure.getClass().getName());
    launch.span.setStatus(StatusCode.ERROR);
    launch.span.end();
  }

  /* The environment variables of a launch's trace context: env(Span). */
  public static Map<String, String> env(Launch launch) {
    return env(launch.span);
  }

  /*
   * The environment variables of a PE's container that carry the launch's trace context, W3C
   * (TRACEPARENT, TRACESTATE): the PE sends it with its requests to the controller. None for an
   * invalid span (telemetry off).
   */
  public static Map<String, String> env(Span span) {
    var env = new LinkedHashMap<String, String>();
    if (!span.getSpanContext().isValid()) {
      return env;
    }
    W3CTraceContextPropagator.getInstance()
        .inject(
            Context.root().with(span),
            env,
            (carrier, k, v) -> carrier.put(k.toUpperCase(Locale.ROOT), v));
    return env;
  }

  /*
   * The pod of a PE's launch ended, and the PE is launched again after delay (zero: at once).
   * reason: deleted, Failed, Succeeded... failures: the launches in a row that failed. With a
   * delay, the span stays open until relaunchDue().
   */
  public void relaunch(Pe pe, String reason, long failures, Duration ran, Duration delay) {
    if (!telemetry.enabled()) {
      return;
    }
    var span =
        telemetry
            .tracer()
            .spanBuilder(RELAUNCH)
            .setSpanKind(SpanKind.INTERNAL)
            .setNoParent()
            .setAllAttributes(pe.attributes())
            .setAttribute(PE_RELAUNCH_REASON, reason)
            .setAttribute(PE_CONSECUTIVE_FAILURES, failures)
            .setAttribute(PE_RELAUNCH_DELAY, delay.toMillis() / 1000.0)
            .startSpan();
    if (ran != null) {
      span.setAttribute(PE_RUN_TIME, ran.toMillis() / 1000.0);
    }
    telemetry.peRelaunchDelay.record(
        delay.toMillis() / 1000.0, Attributes.of(PE_RELAUNCH_REASON, reason));
    if (delay.isZero() || delay.isNegative()) {
      launchNext(pe, span);
      return;
    }
    span.addEvent("backoff");
    var previous = waiting.put(key(pe.peUid, pe.launch), span);
    if (previous != null) {
      previous.setStatus(StatusCode.ERROR, "superseded");
      previous.end();
    }
  }

  /*
   * The backoff of the PE after the launch is over: it is launched again. Without a relaunch
   * waiting (decided by a previous controller), a span of the relaunch alone.
   */
  public void relaunchDue(Pe pe, String why) {
    if (!telemetry.enabled()) {
      return;
    }
    var span = waiting.remove(key(pe.peUid, pe.launch));
    if (span == null) {
      span =
          telemetry
              .tracer()
              .spanBuilder(RELAUNCH)
              .setSpanKind(SpanKind.INTERNAL)
              .setNoParent()
              .setAllAttributes(pe.attributes())
              .setAttribute(PE_RELAUNCH_REASON, "backoff")
              .startSpan();
    }
    span.addEvent(why);
    launchNext(pe, span);
  }

  /* The next launch of the PE is the child of the relaunch, which ends. */
  private void launchNext(Pe pe, Span span) {
    parents.put(
        key(pe.peUid, pe.launch + 1), Map.entry(Context.root().with(span), System.nanoTime()));
    span.end();
  }

  /*
   * The relaunches of PEs that are gone, or whose launch moved on (launched by other means): they
   * end. current: "<PE UID>/<launch count>" of every PE (waitingKey).
   */
  public void retain(java.util.Set<String> current) {
    waiting
        .entrySet()
        .removeIf(
            e -> {
              if (current.contains(e.getKey())) {
                return false;
              }
              e.getValue().setStatus(StatusCode.ERROR, "abandoned");
              e.getValue().end();
              return true;
            });
  }

  /* The key of a PE's launch, for retain(). */
  public static String waitingKey(String peUid, long launch) {
    return key(peUid, launch);
  }

  /* For tests: the relaunches that wait. */
  int waitingCount() {
    return waiting.size();
  }
}
