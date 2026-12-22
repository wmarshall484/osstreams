/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.telemetry;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.resources.Resource;
import java.util.Map;
import java.util.Optional;
import org.junit.After;
import org.junit.Test;

/*
 * Telemetry is off unless STREAMS_TELEMETRY is true, and then configured by the OTEL_* variables
 * (autoconfigure): a configuration that the SDK refuses turns it off, and the controller goes on.
 */
public class TelemetryTest {

  @After
  public void off() {
    Telemetry.reset();
  }

  private static final Map<String, String> NO_EXPORT =
      Map.of(
          "OTEL_TRACES_EXPORTER", "none",
          "OTEL_METRICS_EXPORTER", "none",
          "OTEL_LOGS_EXPORTER", "none");

  private static Map<String, String> with(Map<String, String> base, String... kv) {
    var m = new java.util.HashMap<>(base);
    for (int i = 0; i < kv.length; i += 2) {
      m.put(kv[i], kv[i + 1]);
    }
    return m;
  }

  @Test
  public void offByDefault() {
    assertFalse(Telemetry.init(Telemetry.CONTROLLER_SERVICE, Map.of()).enabled());
    assertFalse(Telemetry.init(Telemetry.CONTROLLER_SERVICE, NO_EXPORT).enabled());
    assertFalse(
        Telemetry.init(Telemetry.CONTROLLER_SERVICE, with(NO_EXPORT, "STREAMS_TELEMETRY", "no"))
            .enabled());
    /*
     * Off, nothing is instrumented: the Kubernetes client gets fabric8's own HTTP client factory,
     * the REST APIs no listener for their requests, a PE no trace context.
     */
    var span =
        Telemetry.get().pes().startLaunch(new PeTraces.Pe("j", "1", "ns", "0", "u", 1)).span();
    assertFalse(span.getSpanContext().isValid());
    assertTrue(PeTraces.env(span).isEmpty());
  }

  @Test
  public void onWithTheOtelVariables() {
    var t =
        Telemetry.init(
            Telemetry.CONTROLLER_SERVICE,
            with(NO_EXPORT, "STREAMS_TELEMETRY", "true", "STREAMS_TELEMETRY_K8S_SPANS", "all"));
    assertTrue(t.enabled());
    assertEquals(Telemetry.K8sSpans.ALL, t.k8sSpans());
  }

  @Test
  public void sdkDisabled() {
    assertFalse(
        Telemetry.init(
                Telemetry.CONTROLLER_SERVICE,
                with(NO_EXPORT, "STREAMS_TELEMETRY", "true", "OTEL_SDK_DISABLED", "true"))
            .enabled());
  }

  /* A configuration the SDK refuses: off, with an error that quotes no value. */
  @Test
  public void refusedConfiguration() {
    var t =
        Telemetry.init(
            Telemetry.CONTROLLER_SERVICE,
            with(
                NO_EXPORT,
                "STREAMS_TELEMETRY",
                "true",
                "OTEL_TRACES_EXPORTER",
                "no-such-exporter"));
    assertFalse(t.enabled());
    t =
        Telemetry.init(
            Telemetry.CONTROLLER_SERVICE,
            with(
                NO_EXPORT,
                "STREAMS_TELEMETRY",
                "true",
                "OTEL_TRACES_EXPORTER",
                "otlp",
                "OTEL_EXPORTER_OTLP_PROTOCOL",
                "grpc"));
    assertFalse("OTLP over gRPC needs OkHttp, which the controller does not have", t.enabled());
  }

  @Test
  public void unknownK8sSpans() {
    var t =
        Telemetry.init(
            Telemetry.CONTROLLER_SERVICE,
            with(NO_EXPORT, "STREAMS_TELEMETRY", "true", "STREAMS_TELEMETRY_K8S_SPANS", "some"));
    assertEquals(Telemetry.K8sSpans.PARENTED, t.k8sSpans());
  }

  @Test
  public void resource() {
    var name = AttributeKey.stringKey("service.name");
    var version = AttributeKey.stringKey("service.version");
    var r =
        Telemetry.resource(
            Resource.create(
                io.opentelemetry.api.common.Attributes.of(name, "unknown_service:java")),
            Telemetry.OPERATOR_SERVICE,
            Optional.of("6.0.0.0"));
    assertEquals(Telemetry.OPERATOR_SERVICE, r.getAttribute(name));
    assertEquals("6.0.0.0", r.getAttribute(version));
    r =
        Telemetry.resource(
            Resource.create(io.opentelemetry.api.common.Attributes.of(name, "mine")),
            Telemetry.OPERATOR_SERVICE,
            Optional.empty());
    assertEquals("mine", r.getAttribute(name));
  }

  /* The log names the endpoint without credentials. */
  @Test
  public void endpointInTheLog() {
    assertEquals(
        "https://c.example.com:4318/otlp",
        Telemetry.endpoint("https://user:secret@c.example.com:4318/otlp?key=secret#x"));
    assertEquals("the default", Telemetry.endpoint(null));
    assertEquals("(not a URL)", Telemetry.endpoint("http://a b"));
  }

  @Test
  public void properties() {
    var p =
        Telemetry.properties(
            Map.of(
                "OTEL_EXPORTER_OTLP_ENDPOINT", "https://collector:4318",
                "STREAMS_TELEMETRY", "true",
                "PATH", "/bin"));
    assertEquals(Map.of("otel.exporter.otlp.endpoint", "https://collector:4318"), p);
  }

  /*
   * The parent of a REST request: the span context of its headers alone, never their baggage (it
   * would reach the spans' children and the Kubernetes API calls); none without a trace context.
   * The method of a request: one of HTTP's, else _OTHER.
   */
  @Test
  public void restRequests() {
    var propagator =
        io.opentelemetry.context.propagation.TextMapPropagator.composite(
            io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator.getInstance(),
            io.opentelemetry.api.baggage.propagation.W3CBaggagePropagator.getInstance());
    var getter =
        new io.opentelemetry.context.propagation.TextMapGetter<Map<String, String>>() {
          @Override
          public Iterable<String> keys(Map<String, String> carrier) {
            return carrier.keySet();
          }

          @Override
          public String get(Map<String, String> carrier, String key) {
            return carrier.get(key);
          }
        };
    var extracted =
        propagator.extract(
            io.opentelemetry.context.Context.root(),
            Map.of(
                "traceparent", "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01",
                "baggage", "tenant=t1,user=someone"),
            getter);
    assertFalse(io.opentelemetry.api.baggage.Baggage.fromContext(extracted).isEmpty());
    var parent = RestApiTelemetry.parentOf(extracted);
    assertTrue(io.opentelemetry.api.baggage.Baggage.fromContext(parent).isEmpty());
    assertEquals(
        "b7ad6b7169203331",
        io.opentelemetry.api.trace.Span.fromContext(parent).getSpanContext().getSpanId());
    var injected = new java.util.HashMap<String, String>();
    propagator.inject(parent, injected, Map::put);
    assertEquals(java.util.Set.of("traceparent"), injected.keySet());
    assertFalse(
        io.opentelemetry.api.trace.Span.fromContext(
                RestApiTelemetry.parentOf(
                    propagator.extract(
                        io.opentelemetry.context.Context.root(),
                        Map.of("baggage", "tenant=t1"),
                        getter)))
            .getSpanContext()
            .isValid());
    assertEquals("GET", RestApiTelemetry.method("GET"));
    assertEquals("_OTHER", RestApiTelemetry.method("get"));
    assertEquals("_OTHER", RestApiTelemetry.method("FROBNICATE"));
    assertEquals("_OTHER", RestApiTelemetry.method(null));
    assertEquals("HTTP /a/{b}", RestApiTelemetry.spanName("_OTHER", "/a/{b}"));
    assertEquals("PUT", RestApiTelemetry.spanName("PUT", null));
    assertEquals(256, RestApiTelemetry.capped("x".repeat(1000)).length());
    assertEquals("short", RestApiTelemetry.capped("short"));
  }
}
