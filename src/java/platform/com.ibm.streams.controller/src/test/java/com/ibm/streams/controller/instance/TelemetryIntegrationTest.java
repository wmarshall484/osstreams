/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.instance;

import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_LAUNCH_COUNT_LABEL_KEY;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.ibm.streams.controller.crds.jobs.Job;
import com.ibm.streams.controller.crds.pes.ProcessingElement;
import com.ibm.streams.controller.instance.utils.JobUtils;
import com.ibm.streams.controller.k8s.pods.pes.RelaunchBackoff;
import com.ibm.streams.controller.telemetry.JobTraces;
import com.ibm.streams.controller.telemetry.PeTraces;
import com.ibm.streams.controller.telemetry.Telemetry;
import com.ibm.streams.controller.telemetry.TestTelemetry;
import com.ibm.streams.mock.instance.MockResource;
import com.ibm.streams.utils.Probe;
import io.fabric8.kubernetes.api.model.ContainerStatusBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.client.dsl.NonDeletingOperation;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;

/*
 * The controller with telemetry on, over the mock API server: the submission of a job is a trace
 * (its ID, its steps), whose children are the first launches of its PEs (their pods' creation the
 * children of these), and each PE's pod carries the trace context of its launch (TRACEPARENT). A PE
 * whose pod fails is launched again: the relaunch (with its backoff) is the parent of the next
 * launch. Nothing exported has a submission-time value.
 */
public class TelemetryIntegrationTest {

  private static final int TIMEOUT = 120;
  private static final RelaunchBackoff BACKOFF =
      new RelaunchBackoff(Duration.ofSeconds(1), Duration.ofSeconds(4), Duration.ofSeconds(60));
  private static final String MARKER = "subvalue-0xdeadbeef-never-exported";

  @Rule public MockResource mock = new MockResource(BACKOFF);
  private TestTelemetry telemetry;

  @Before
  public void on() {
    telemetry = new TestTelemetry();
    /* A controller whose client is built with telemetry on. */
    mock.restartController();
  }

  @After
  public void off() {
    telemetry.close();
  }

  private static String attr(SpanData s, String key) {
    return s.getAttributes().get(AttributeKey.stringKey(key));
  }

  private ProcessingElement pe(String name) {
    return mock.getPeClient().withName(name).get();
  }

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

  private static void await(String what, BooleanSupplier condition) {
    var end = Instant.now().plusSeconds(TIMEOUT);
    while (!condition.getAsBoolean()) {
      if (Instant.now().isAfter(end)) {
        fail("Timed out waiting for " + what);
      }
      try {
        TimeUnit.MILLISECONDS.sleep(50);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        fail("interrupted");
      }
    }
  }

  private Pod awaitLaunch(String name, int launch) {
    await(
        "launch " + launch + " of PE " + name,
        () -> {
          var pe = pe(name);
          return pe != null
              && pe.getSpec().getLaunchCount() == launch
              && pod(pe, launch).isPresent();
        });
    return pod(pe(name), launch).orElseThrow();
  }

  private static String time(Instant instant) {
    return instant.truncatedTo(ChronoUnit.SECONDS).toString();
  }

  private void failPod(String name) {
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
                    .withStartedAt(time(now.minusSeconds(1)))
                    .withFinishedAt(time(now))
                    .endTerminated()
                    .endState()
                    .build()));
    mock.getPodClient().resource(pod).updateStatus();
  }

  private static String traceparent(Pod pod) {
    return pod.getSpec().getContainers().get(0).getEnv().stream()
        .filter(e -> e.getName().equals(PeTraces.TRACEPARENT_ENV))
        .map(e -> e.getValue())
        .findFirst()
        .orElse(null);
  }

  /* The trace context of the span, as the W3C propagator writes it (sampled, random). */
  private static String context(SpanData span) {
    return "00-"
        + span.getTraceId()
        + "-"
        + span.getSpanId()
        + "-"
        + span.getSpanContext().getTraceFlags().asHex();
  }

  private SpanData launch(String peId, long launch) {
    return telemetry.awaitSpan(
        PeTraces.LAUNCH,
        s ->
            peId.equals(attr(s, "streams.pe.id"))
                && Long.valueOf(launch)
                    .equals(s.getAttributes().get(AttributeKey.longKey("streams.pe.launch_count"))),
        TIMEOUT * 1000L);
  }

  @Test
  public void submissionLaunchesAndRelaunches() {
    var props = new Properties();
    props.put("otelMarker", MARKER);
    Job job = JobUtils.makeJob("traced", JobUtils.parallelSab, 1, props);
    mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
    mock.assertJobSubmitted("traced", TIMEOUT);
    var jobId = mock.getJobClient().withName("traced").get().getSpec().getId().toString();
    /*
     * The submission: the job's ID, its steps, ended once Submitted.
     */
    var submit =
        telemetry.awaitSpan(
            JobTraces.SUBMIT, s -> "traced".equals(attr(s, "streams.job.name")), TIMEOUT * 1000L);
    assertEquals(jobId, attr(submit, "streams.job.id"));
    assertEquals("submitted", attr(submit, "streams.job.submission.outcome"));
    var steps = submit.getEvents().stream().map(e -> e.getName()).collect(Collectors.toList());
    assertTrue(steps.toString(), steps.contains("WAIT_FOR_PODS"));
    assertTrue(steps.toString(), steps.contains("SUBMITTED"));
    /*
     * The first launch of its PE: a child of the submission, whose child creates the pod, which
     * carries the launch's trace context.
     */
    var first = launch("0", 1);
    assertEquals(submit.getSpanId(), first.getParentSpanId());
    assertEquals(jobId, attr(first, "streams.job.id"));
    var created =
        telemetry.spans(
            s ->
                s.getKind() == SpanKind.CLIENT
                    && s.getName().equals("create pods")
                    && s.getParentSpanId().equals(first.getSpanId()));
    assertEquals(1, created.size());
    var pod = awaitLaunch("traced-0", 1);
    assertEquals(context(first), traceparent(pod));
    assertEquals(pod.getMetadata().getName(), attr(first, "k8s.pod.name"));
    /*
     * The submission's other work: the job's resources, created by the Kubernetes API.
     */
    assertFalse(
        telemetry
            .spans(
                s -> s.getKind() == SpanKind.CLIENT && s.getTraceId().equals(submit.getTraceId()))
            .isEmpty());
    /*
     * The pod fails: launched again at once (the first failure), the relaunch the parent.
     */
    failPod("traced-0");
    var second = launch("0", 2);
    var relaunch =
        telemetry.awaitSpan(
            PeTraces.RELAUNCH, s -> s.getSpanId().equals(second.getParentSpanId()), 5000);
    assertEquals("Failed", attr(relaunch, "streams.pe.relaunch.reason"));
    assertEquals("relaunch", attr(second, "streams.pe.launch.kind"));
    assertEquals(context(second), traceparent(awaitLaunch("traced-0", 2)));
    /*
     * Again: after the backoff (1 s), which the relaunch spans.
     */
    failPod("traced-0");
    var third = launch("0", 3);
    var delayed =
        telemetry.awaitSpan(
            PeTraces.RELAUNCH, s -> s.getSpanId().equals(third.getParentSpanId()), 5000);
    assertEquals(
        Double.valueOf(1.0),
        delayed.getAttributes().get(AttributeKey.doubleKey("streams.pe.relaunch.delay")));
    assertTrue(
        "the relaunch covers its backoff",
        delayed.getEndEpochNanos() - delayed.getStartEpochNanos()
            >= TimeUnit.MILLISECONDS.toNanos(900));
    /*
     * The job's deletion: once the controller forgot the job, no submission of it is open; nothing
     * exported has the submission-time value.
     */
    mock.getJobClient().withName("traced").delete();
    Probe.watchUntil(
        "Job forgotten", 60, () -> mock.getJobStore().getJobWithName("traced").isPresent(), false);
    assertFalse(Telemetry.get().jobs().isOpen("traced"));
    var exported = telemetry.exported();
    assertFalse(exported.contains(MARKER));
    telemetry.collect();
    assertTrue(telemetry.metric("streams.job.submission.duration").isPresent());
    assertTrue(telemetry.metric("streams.pe.launches").isPresent());
    assertTrue(telemetry.metric("streams.pe.relaunch.delay").isPresent());
    assertTrue(telemetry.metric("http.client.request.duration").isPresent());
  }
}
