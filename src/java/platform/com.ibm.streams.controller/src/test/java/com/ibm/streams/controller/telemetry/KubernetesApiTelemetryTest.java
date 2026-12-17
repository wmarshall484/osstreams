/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.telemetry;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.sun.net.httpserver.HttpServer;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.opentelemetry.api.baggage.Baggage;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/*
 * The requests of the Kubernetes client to the API server: measured always, a CLIENT span for those
 * made within a span (or all), with the trace context in the request. Neither the service
 * account's token nor a secret's data is recorded.
 */
public class KubernetesApiTelemetryTest {

  private static final String TOKEN = "k8s-sa-token-0123456789";
  private static final String SECRET_DATA = "c2VjcmV0LXZhbHVlLW5ldmVyLWV4cG9ydGVk";

  private HttpServer server;
  private final List<Map<String, List<String>>> requests = new CopyOnWriteArrayList<>();
  private final List<String> paths = new CopyOnWriteArrayList<>();
  private TestTelemetry telemetry;
  private KubernetesClient client;

  @Before
  public void start() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        ex -> {
          requests.add(Map.copyOf(ex.getRequestHeaders()));
          paths.add(ex.getRequestMethod() + " " + ex.getRequestURI());
          String body;
          int status;
          var path = ex.getRequestURI().getPath();
          if (path.contains("/secrets/")) {
            status = 200;
            body =
                "{\"apiVersion\":\"v1\",\"kind\":\"Secret\",\"metadata\":{\"name\":\"s\","
                    + "\"namespace\":\"ns\"},\"data\":{\"token\":\""
                    + SECRET_DATA
                    + "\"}}";
          } else if (path.contains("/missing")) {
            status = 404;
            body =
                "{\"kind\":\"Status\",\"apiVersion\":\"v1\",\"status\":\"Failure\",\"code\":404}";
          } else {
            status = ex.getRequestMethod().equals("POST") ? 201 : 200;
            body =
                "{\"apiVersion\":\"v1\",\"kind\":\"Pod\",\"metadata\":{\"name\":\"p\","
                    + "\"namespace\":\"ns\"}}";
          }
          var bytes = body.getBytes(StandardCharsets.UTF_8);
          ex.getResponseHeaders().set("Content-Type", "application/json");
          ex.sendResponseHeaders(status, bytes.length);
          try (var os = ex.getResponseBody()) {
            os.write(bytes);
          }
        });
    server.start();
  }

  private KubernetesClient client() {
    return KubernetesApiTelemetry.clientBuilder()
        .withConfig(
            new ConfigBuilder()
                .withMasterUrl("http://127.0.0.1:" + server.getAddress().getPort())
                .withOauthToken(TOKEN)
                .withNamespace("ns")
                .withRequestRetryBackoffLimit(0)
                .build())
        .build();
  }

  @After
  public void stop() {
    if (client != null) {
      client.close();
    }
    server.stop(0);
    if (telemetry != null) {
      telemetry.close();
    }
  }

  private static String attr(SpanData s, String key) {
    return s.getAttributes().get(AttributeKey.stringKey(key));
  }

  @Test
  public void parentedRequestsAreTraced() {
    telemetry = new TestTelemetry(Telemetry.K8sSpans.PARENTED);
    client = client();
    var parent = Telemetry.get().tracer().spanBuilder("parent").startSpan();
    try (var scope = parent.makeCurrent()) {
      client
          .pods()
          .inNamespace("ns")
          .resource(new PodBuilder().withNewMetadata().withName("p").endMetadata().build())
          .create();
    } finally {
      parent.end();
    }
    var create = telemetry.awaitSpan("create pods", s -> true, 5000);
    assertEquals(SpanKind.CLIENT, create.getKind());
    assertEquals(parent.getSpanContext().getTraceId(), create.getTraceId());
    assertEquals(parent.getSpanContext().getSpanId(), create.getParentSpanId());
    assertEquals("POST", attr(create, "http.request.method"));
    assertEquals("ns", attr(create, "k8s.namespace.name"));
    assertEquals("pods", attr(create, "streams.k8s.resource"));
    assertEquals("create", attr(create, "streams.k8s.verb"));
    assertEquals(
        "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1/namespaces/ns/pods",
        attr(create, "url.full"));
    assertEquals(
        Long.valueOf(201),
        create.getAttributes().get(AttributeKey.longKey("http.response.status_code")));
    /*
     * The request carried the span's trace context.
     */
    var traceparent =
        requests.stream()
            .map(h -> h.getOrDefault("Traceparent", List.of()))
            .filter(v -> !v.isEmpty())
            .map(v -> v.get(0))
            .findFirst()
            .orElse(null);
    assertTrue(
        traceparent,
        traceparent.matches("00-" + create.getTraceId() + "-" + create.getSpanId() + "-0[13]"));
    /*
     * Without a span, a request is measured, not traced; nor does it carry a trace context.
     */
    var before = telemetry.spans.getFinishedSpanItems().size();
    var secret = client.secrets().inNamespace("ns").withName("s").get();
    assertEquals(SECRET_DATA, secret.getData().get("token"));
    assertNull(client.pods().inNamespace("ns").withName("missing").get());
    assertEquals(before, telemetry.spans.getFinishedSpanItems().size());
    assertFalse(requests.get(requests.size() - 1).containsKey("Traceparent"));
    telemetry.collect();
    var points = telemetry.points("http.client.request.duration");
    assertTrue(
        points.toString(),
        points.stream()
            .anyMatch(
                a ->
                    "get".equals(a.get(AttributeKey.stringKey("streams.k8s.verb")))
                        && "secrets".equals(a.get(AttributeKey.stringKey("streams.k8s.resource")))
                        && Long.valueOf(200)
                            .equals(a.get(AttributeKey.longKey("http.response.status_code")))));
    assertTrue(
        points.toString(),
        points.stream().anyMatch(a -> "404".equals(a.get(AttributeKey.stringKey("error.type")))));
    /*
     * The token went with every request, and is nowhere in what is exported; nor is the secret.
     */
    assertTrue(requests.stream().allMatch(h -> h.containsKey("Authorization")));
    var exported = telemetry.exported();
    assertFalse(exported, exported.contains(TOKEN));
    assertFalse(exported, exported.contains("Bearer"));
    assertFalse(exported, exported.contains(SECRET_DATA));
  }

  /* A request carries the trace context of its span alone: never the baggage of the caller's. */
  @Test
  public void noBaggageReachesTheApiServer() {
    telemetry = new TestTelemetry(Telemetry.K8sSpans.PARENTED);
    client = client();
    var parent = Telemetry.get().tracer().spanBuilder("parent").startSpan();
    var context =
        Context.current()
            .with(parent)
            .with(Baggage.builder().put("tenant", "baggage-of-a-request").build());
    try (var scope = context.makeCurrent()) {
      client.secrets().inNamespace("ns").withName("s").get();
    } finally {
      parent.end();
    }
    telemetry.awaitSpan("get secrets", s -> true, 5000);
    var headers = requests.get(requests.size() - 1);
    assertTrue(headers.toString(), headers.containsKey("Traceparent"));
    assertFalse(headers.toString(), headers.containsKey("Baggage"));
    assertFalse(headers.toString(), headers.toString().contains("baggage-of-a-request"));
  }

  @Test
  public void everyRequestIsTracedWithAll() {
    telemetry = new TestTelemetry(Telemetry.K8sSpans.ALL);
    client = client();
    client.secrets().inNamespace("ns").withName("s").get();
    var get = telemetry.awaitSpan("get secrets", s -> true, 5000);
    assertEquals("s", attr(get, "streams.k8s.name"));
    assertFalse(get.getParentSpanContext().isValid());
  }

  @Test
  public void noSpansWithNone() {
    telemetry = new TestTelemetry(Telemetry.K8sSpans.NONE);
    client = client();
    var parent = Telemetry.get().tracer().spanBuilder("parent").startSpan();
    try (var scope = parent.makeCurrent()) {
      client.secrets().inNamespace("ns").withName("s").get();
    } finally {
      parent.end();
    }
    assertEquals(
        List.of("parent"),
        telemetry.spans(s -> true).stream()
            .map(SpanData::getName)
            .collect(java.util.stream.Collectors.toList()));
    telemetry.collect();
    assertFalse(telemetry.points("http.client.request.duration").isEmpty());
  }

  @Test
  public void targets() {
    var t =
        KubernetesApiTelemetry.Target.of(
            "PATCH",
            URI.create("https://h:6443/apis/streams.ibm.com/v1/namespaces/s/streamsjobs/j/status"));
    assertEquals("patch streamsjobs/status", t.spanName());
    assertEquals("s", t.namespace);
    assertEquals("j", t.name);
    t = KubernetesApiTelemetry.Target.of("GET", URI.create("https://h/api/v1/nodes"));
    assertEquals("list nodes", t.spanName());
    t =
        KubernetesApiTelemetry.Target.of(
            "GET", URI.create("https://h/api/v1/namespaces/s/pods?labelSelector=a%3Db&watch=true"));
    assertEquals("watch pods", t.spanName());
    t = KubernetesApiTelemetry.Target.of("GET", URI.create("https://h/api/v1/namespaces/s"));
    assertEquals("get namespaces", t.spanName());
    assertEquals("s", t.name);
    t =
        KubernetesApiTelemetry.Target.of(
            "DELETE", URI.create("https://h/api/v1/namespaces/s/pods?labelSelector=x"));
    assertEquals("deletecollection pods", t.spanName());
    t = KubernetesApiTelemetry.Target.of("GET", URI.create("https://h/version"));
    assertEquals("get", t.spanName());
    assertEquals(
        "https://h:6443/api/v1/namespaces/s/pods",
        KubernetesApiTelemetry.urlOf(
            URI.create("https://user:pw@h:6443/api/v1/namespaces/s/pods?labelSelector=x#f")));
  }
}
