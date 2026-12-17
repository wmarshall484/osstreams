/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.telemetry;

import static org.junit.Assert.fail;

import io.opentelemetry.api.baggage.propagation.W3CBaggagePropagator;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.context.propagation.TextMapPropagator;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/*
 * The telemetry of the process, on, for a test: the spans in memory, the metrics read on demand.
 * Close it (try-with-resources, @After): the telemetry is off again.
 */
public final class TestTelemetry implements AutoCloseable {

  public final InMemorySpanExporter spans = InMemorySpanExporter.create();
  public final InMemoryMetricReader metrics = InMemoryMetricReader.create();
  private final OpenTelemetrySdk sdk;
  private List<MetricData> collected = new ArrayList<>();

  public TestTelemetry(Telemetry.K8sSpans k8sSpans) {
    sdk =
        OpenTelemetrySdk.builder()
            .setTracerProvider(
                SdkTracerProvider.builder()
                    .addSpanProcessor(SimpleSpanProcessor.create(spans))
                    .build())
            .setMeterProvider(SdkMeterProvider.builder().registerMetricReader(metrics).build())
            /* The SDK's default propagators: trace context and baggage. */
            .setPropagators(
                ContextPropagators.create(
                    TextMapPropagator.composite(
                        W3CTraceContextPropagator.getInstance(),
                        W3CBaggagePropagator.getInstance())))
            .build();
    Telemetry.setForTesting(sdk, k8sSpans);
  }

  public TestTelemetry() {
    this(Telemetry.K8sSpans.PARENTED);
  }

  /* The spans ended so far named name. */
  public List<SpanData> spans(String name) {
    return spans.getFinishedSpanItems().stream()
        .filter(s -> s.getName().equals(name))
        .collect(Collectors.toList());
  }

  public List<SpanData> spans(Predicate<SpanData> which) {
    return spans.getFinishedSpanItems().stream().filter(which).collect(Collectors.toList());
  }

  /* Waits until a span named name ends that matches, and returns it. */
  public SpanData awaitSpan(String name, Predicate<SpanData> which, long millis) {
    var end = System.currentTimeMillis() + millis;
    while (true) {
      var found = spans(name).stream().filter(which).findFirst();
      if (found.isPresent()) {
        return found.get();
      }
      if (System.currentTimeMillis() > end) {
        fail(
            "no span "
                + name
                + " in "
                + spans.getFinishedSpanItems().stream()
                    .map(s -> s.getName() + " " + s.getAttributes())
                    .collect(Collectors.toList()));
      }
      try {
        Thread.sleep(20);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        fail("interrupted");
      }
    }
  }

  /* Collects the metrics (cumulative): read them with metric(). */
  public void collect() {
    collected = new ArrayList<>(metrics.collectAllMetrics());
  }

  public Optional<MetricData> metric(String name) {
    return collected.stream().filter(m -> m.getName().equals(name)).findFirst();
  }

  /* The attributes of the points of a metric collected. */
  public List<Attributes> points(String name) {
    return metric(name)
        .map(
            m ->
                m.getData().getPoints().stream()
                    .map(p -> p.getAttributes())
                    .collect(Collectors.toList()))
        .orElse(List.of());
  }

  /*
   * Everything exported as text: the names, the attributes, the events and the statuses of the
   * spans, the names and attributes of the metrics' points, the resources. For the leak checks.
   */
  public String exported() {
    var out = new StringBuilder();
    for (var s : spans.getFinishedSpanItems()) {
      out.append(s.getName()).append(' ').append(s.getAttributes()).append(' ');
      s.getEvents().forEach(e -> out.append(e.getName()).append(e.getAttributes()).append(' '));
      out.append(s.getStatus()).append(' ').append(s.getResource()).append('\n');
    }
    collect();
    for (var m : collected) {
      out.append(m.getName()).append(' ').append(m.getResource()).append(' ');
      Collection<?> points = m.getData().getPoints();
      points.forEach(p -> out.append(p).append(' '));
      out.append('\n');
    }
    return out.toString();
  }

  @Override
  public void close() {
    Telemetry.reset();
    sdk.close();
  }
}
