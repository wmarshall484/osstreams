/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.instance.rest;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.ibm.streams.controller.instance.utils.JobUtils;
import com.ibm.streams.controller.instance.utils.ProcessingElementUtils;
import com.ibm.streams.controller.telemetry.RestApiTelemetry;
import com.ibm.streams.controller.telemetry.Telemetry;
import com.ibm.streams.controller.telemetry.TestTelemetry;
import com.ibm.streams.controller.telemetry.TracedOnlyWithContext;
import com.ibm.streams.mock.instance.MockStreamsInstance;
import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.metrics.data.HistogramPointData;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Optional;
import java.util.function.Predicate;
import javax.ws.rs.PUT;
import javax.ws.rs.Path;
import javax.ws.rs.PathParam;
import javax.ws.rs.container.ContainerRequestContext;
import org.glassfish.jersey.jdkhttp.JdkHttpServerFactory;
import org.glassfish.jersey.server.ResourceConfig;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/*
 * The requests to the controller's REST API: a SERVER span per authenticated request, named by its
 * route, the child of the trace context that the request carries (a PE's launch), and their
 * durations. A request without a valid token gets no span. The methods of TracedOnlyWithContext (the
 * PEs' polls and lookups) get a span only with a trace context, the request's or the API's. No
 * token is recorded.
 */
public class RestApiTelemetryTest {

  private static final HttpClient HTTP = HttpClient.newHttpClient();
  private static final String TRACE_ID = "0af7651916cd43dd8448eb211c80319c";
  private static final String PARENT_ID = "b7ad6b7169203331";
  private static final String DURATION = "http.server.request.duration";
  private static final AttributeKey<String> ROUTE = AttributeKey.stringKey("http.route");

  private TestTelemetry telemetry;
  private MockStreamsInstance instance;
  private HttpServer server;

  @Before
  public void start() {
    telemetry = new TestTelemetry();
    instance = new MockStreamsInstance();
    instance.getJobStore().put(JobUtils.makeJob("srcjob"));
    instance
        .getProcessingElementStore()
        .put(ProcessingElementUtils.makeProcessingElement("srcjob", BigInteger.ZERO));
    server =
        JdkHttpServerFactory.createHttpServer(
            URI.create("http://127.0.0.1:0/"),
            new StreamsResourceConfig(instance, "test", TestApiToken.TOKEN));
  }

  @After
  public void stop() {
    server.stop(0);
    telemetry.close();
  }

  private HttpResponse<String> send(
      HttpServer to, String method, String path, String body, boolean token, boolean traced)
      throws Exception {
    var request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + to.getAddress().getPort() + path))
            .method(
                method,
                body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body))
            .header("Content-Type", "application/json");
    if (token) {
      request.header("Authorization", "Bearer " + TestApiToken.VALUE);
    }
    if (traced) {
      request.header("traceparent", "00-" + TRACE_ID + "-" + PARENT_ID + "-01");
    }
    return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

  private HttpResponse<String> send(
      String method, String path, String body, boolean token, boolean traced) throws Exception {
    return send(server, method, path, body, token, traced);
  }

  private static String attr(SpanData s, String key) {
    return s.getAttributes().get(AttributeKey.stringKey(key));
  }

  private static Long longAttr(SpanData s, String key) {
    return s.getAttributes().get(AttributeKey.longKey(key));
  }

  /* The requests measured so far whose attributes match. */
  private long measured(Predicate<Attributes> which) {
    telemetry.collect();
    return telemetry
        .metric(DURATION)
        .map(
            m ->
                m.getHistogramData().getPoints().stream()
                    .filter(p -> which.test(p.getAttributes()))
                    .mapToLong(HistogramPointData::getCount)
                    .sum())
        .orElse(0L);
  }

  /*
   * Waits until count requests that match are measured: a request's span, if it gets one, has
   * ended by then (the listener ends it first). The response comes before both.
   */
  private void awaitMeasured(Predicate<Attributes> which, long count) throws Exception {
    var end = System.currentTimeMillis() + 5000;
    while (measured(which) < count) {
      if (System.currentTimeMillis() > end) {
        fail(count + " requests not measured: " + telemetry.points(DURATION));
      }
      Thread.sleep(20);
    }
  }

  private static Predicate<Attributes> route(String route) {
    return a -> route.equals(a.get(ROUTE));
  }

  @Test
  public void requestsJoinTheTraceTheyCarry() throws Exception {
    assertEquals(
        204,
        send("PUT", "/api/state/job/srcjob/pe/0/connectivity", "\"Full\"", true, true)
            .statusCode());
    var route = "/api/state/job/{jobName}/pe/{peId}/connectivity";
    var put = telemetry.awaitSpan("PUT " + route, s -> true, 5000);
    assertEquals(SpanKind.SERVER, put.getKind());
    assertEquals(TRACE_ID, put.getTraceId());
    assertEquals(PARENT_ID, put.getParentSpanId());
    assertEquals(route, attr(put, "http.route"));
    assertEquals("/api/state/job/srcjob/pe/0/connectivity", attr(put, "url.path"));
    assertEquals("srcjob", attr(put, "streams.job.name"));
    assertEquals("0", attr(put, "streams.pe.id"));
    assertEquals("instance", attr(put, "streams.api.caller"));
    assertEquals(Long.valueOf(204), longAttr(put, "http.response.status_code"));
    assertEquals(StatusCode.UNSET, put.getStatus().getStatusCode());
    /*
     * Without a trace context: a trace of its own.
     */
    assertEquals(
        200,
        send("GET", "/api/state/job/srcjob/pe/0/connectivity", null, true, false).statusCode());
    var get = telemetry.awaitSpan("GET " + route, s -> true, 5000);
    assertFalse(get.getParentSpanContext().isValid());
  }

  /*
   * A request without a valid token gets no span, whatever trace context it carries: it is
   * measured (401, no route), and joins no trace.
   */
  @Test
  public void refusedRequestsGetNoSpan() throws Exception {
    assertEquals(
        401,
        send("GET", "/api/state/job/srcjob/pe/0/connectivity", null, false, true).statusCode());
    assertEquals(
        401,
        send("PUT", "/api/state/job/srcjob/pe/0/connectivity", "\"Full\"", false, false)
            .statusCode());
    Predicate<Attributes> refused =
        a -> Long.valueOf(401).equals(a.get(AttributeKey.longKey("http.response.status_code")));
    awaitMeasured(refused, 2);
    assertTrue(
        telemetry.points(DURATION).stream()
            .filter(refused)
            .allMatch(
                a -> a.get(ROUTE) == null && a.get(AttributeKey.stringKey("error.type")) == null));
    assertTrue(
        telemetry.spans.getFinishedSpanItems().toString(),
        telemetry.spans.getFinishedSpanItems().isEmpty());
  }

  /* A method HTTP does not define is recorded as _OTHER, its span named HTTP. */
  @Test
  public void unknownMethodsAreOther() throws Exception {
    send("FROBNICATE", "/api/state/job/srcjob/pe/0/connectivity", null, true, true);
    Predicate<Attributes> other =
        a -> "_OTHER".equals(a.get(AttributeKey.stringKey("http.request.method")));
    awaitMeasured(other, 1);
    var spans = telemetry.spans(s -> s.getName().startsWith("HTTP"));
    assertEquals(spans.toString(), 1, spans.size());
    assertEquals("_OTHER", attr(spans.get(0), "http.request.method"));
    assertFalse(telemetry.exported().contains("FROBNICATE"));
  }

  /*
   * The path of a matched request and its parameters are recorded, cut at 256 characters; the path
   * of a request that matches no route is not.
   */
  @Test
  public void pathsAreCappedAndOnlyForRoutes() throws Exception {
    var job = "j".repeat(300);
    send("GET", "/api/state/job/" + job + "/pe/0/connectivity", null, true, false);
    var route = "/api/state/job/{jobName}/pe/{peId}/connectivity";
    var matched = telemetry.awaitSpan("GET " + route, s -> true, 5000);
    assertEquals(256, attr(matched, "url.path").length());
    assertTrue(attr(matched, "url.path").startsWith("/api/state/job/jjj"));
    assertEquals("j".repeat(256), attr(matched, "streams.job.name"));
    assertEquals(
        404, send("GET", "/api/nothing/" + "x".repeat(300), null, true, false).statusCode());
    var unmatched = telemetry.awaitSpan("GET", s -> true, 5000);
    assertNull(attr(unmatched, "http.route"));
    assertNull(attr(unmatched, "url.path"));
    assertFalse(telemetry.exported().contains("xxxxxxxx"));
  }

  /*
   * Every PE polls its subscriptions every minute: no span without a trace context, the duration
   * all the same.
   */
  @Test
  public void pollsAreNotTracedUnlessTheyCarryATrace() throws Exception {
    var path = "/api/subscriptions/job/srcjob/pe/0";
    var route = "/api/subscriptions/job/{jobName}/pe/{peId}";
    send("GET", path, null, true, false);
    send("GET", path, null, true, false);
    awaitMeasured(route(route), 2);
    assertTrue(telemetry.spans("GET " + route).isEmpty());
    send("GET", path, null, true, true);
    var traced = telemetry.awaitSpan("GET " + route, s -> true, 5000);
    assertEquals(TRACE_ID, traced.getTraceId());
  }

  /*
   * A PE looks names up in loops until they are registered: no span without a trace context (the
   * PE sends none with its lookups).
   */
  @Test
  public void lookupsAreNotTracedUnlessTheyCarryATrace() throws Exception {
    var route = "/api/endpoints/job/{jobName}/endpoint/{epName}";
    send("GET", "/api/endpoints/job/srcjob/endpoint/ep", null, true, false);
    send("GET", "/api/state/job/by-id/0/name", null, true, false);
    awaitMeasured(route(route).or(route("/api/state/job/by-id/{jobId}/name")), 2);
    assertTrue(
        telemetry.spans.getFinishedSpanItems().toString(),
        telemetry.spans.getFinishedSpanItems().isEmpty());
    send("GET", "/api/endpoints/job/srcjob/endpoint/ep", null, true, true);
    assertEquals(TRACE_ID, telemetry.awaitSpan("GET " + route, s -> true, 5000).getTraceId());
  }

  /*
   * A resource of a consistent region operator, as the PEs' completions reach it: the body is the
   * sequence ID of the checkpoint, which the method gives as the request's subject.
   */
  @Path("/api/consistentregion")
  public static class CompletionResource {
    @TracedOnlyWithContext
    @PUT
    @Path("/region/{regionId}/pe/{peId}/checkpoint")
    public void checkpoint(
        @javax.ws.rs.core.Context ContainerRequestContext context,
        @PathParam("regionId") String regionId,
        @PathParam("peId") String peId,
        String sequenceId) {
      context.setProperty(RestApiTelemetry.SUBJECT_PROPERTY, Long.parseLong(sequenceId));
    }
  }

  /*
   * The requests of a TracedOnlyWithContext method without a trace context are children of the
   * context the API gives them for what the method says they are about (a region's checkpoint under
   * way, of the completion's sequence ID), and get no span without one (another region, a late
   * completion of an earlier checkpoint).
   */
  @Test
  public void theApiGivesAParent() throws Exception {
    var checkpoint =
        Span.wrap(
            SpanContext.create(
                "4bf92f3577b34da6a3ce929d0e0e4736",
                "00f067aa0ba902b7",
                TraceFlags.getSampled(),
                TraceState.getDefault()));
    var config = new ResourceConfig();
    config.register(new ApiTokenFilter(TestApiToken.TOKEN));
    config.register(CompletionResource.class);
    config.register(
        new RestApiTelemetry(
            ApiPrincipal.PROPERTY,
            p -> "job",
            (params, subject) ->
                "1".equals(params.getFirst("regionId")) && Long.valueOf(7).equals(subject)
                    ? Optional.of(Context.root().with(checkpoint))
                    : Optional.empty()));
    var operator = JdkHttpServerFactory.createHttpServer(URI.create("http://127.0.0.1:0/"), config);
    try {
      var route = "/api/consistentregion/region/{regionId}/pe/{peId}/checkpoint";
      assertEquals(
          204,
          send(operator, "PUT", "/api/consistentregion/region/1/pe/3/checkpoint", "7", true, false)
              .statusCode());
      var child = telemetry.awaitSpan("PUT " + route, s -> true, 5000);
      assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", child.getTraceId());
      assertEquals("00f067aa0ba902b7", child.getParentSpanId());
      assertEquals(Long.valueOf(1), longAttr(child, "streams.consistent_region.index"));
      assertEquals(Long.valueOf(204), longAttr(child, "http.response.status_code"));
      /* No checkpoint under way in region 2, a late completion (6) in region 1: no span. */
      send(operator, "PUT", "/api/consistentregion/region/2/pe/3/checkpoint", "7", true, false);
      send(operator, "PUT", "/api/consistentregion/region/1/pe/3/checkpoint", "6", true, false);
      awaitMeasured(route(route), 3);
      assertEquals(1, telemetry.spans("PUT " + route).size());
      /* A trace context of the request's own comes first. */
      send(operator, "PUT", "/api/consistentregion/region/1/pe/3/checkpoint", "6", true, true);
      assertEquals(
          TRACE_ID,
          telemetry
              .awaitSpan("PUT " + route, s -> s.getTraceId().equals(TRACE_ID), 5000)
              .getTraceId());
    } finally {
      operator.stop(0);
    }
  }

  /*
   * A job's token on another job's path is refused by the job's scope (403) before the resource
   * method: no span, whose path would name a job that the caller may not see; measured all the
   * same. On its own job's path: a span.
   */
  @Test
  public void refusedByTheJobScopeGetsNoSpan() throws Exception {
    var other = JobUtils.makeJob("otherjob");
    other.getMetadata().setUid("uid-other");
    instance.getJobStore().put(other);
    var token = "Other-job-token_0123456789abcdefghijklmnopq";
    instance.getJobTokenRegistry().register("otherjob", "uid-other", token, "job:secret-other");
    var request =
        HttpRequest.newBuilder(
                URI.create(
                    "http://127.0.0.1:"
                        + server.getAddress().getPort()
                        + "/api/state/job/srcjob/pe/0/connectivity"))
            .header("Authorization", "Bearer " + token)
            .header("traceparent", "00-" + TRACE_ID + "-" + PARENT_ID + "-01")
            .GET()
            .build();
    assertEquals(403, HTTP.send(request, HttpResponse.BodyHandlers.ofString()).statusCode());
    Predicate<Attributes> forbidden =
        a -> Long.valueOf(403).equals(a.get(AttributeKey.longKey("http.response.status_code")));
    awaitMeasured(forbidden, 1);
    assertTrue(
        telemetry.spans.getFinishedSpanItems().toString(),
        telemetry.spans.getFinishedSpanItems().isEmpty());
    assertFalse(telemetry.exported().contains("srcjob"));
  }

  @Test
  public void noTokenIsRecorded() throws Exception {
    send("PUT", "/api/state/job/srcjob/pe/0/connectivity", "\"Full\"", true, true);
    send("GET", "/api/state/job/srcjob/pe/0/connectivity", null, false, false);
    send("GET", "/api/subscriptions/job/srcjob/pe/0", null, true, true);
    awaitMeasured(a -> true, 3);
    var exported = telemetry.exported();
    assertTrue(exported, exported.contains("connectivity"));
    assertFalse(exported, exported.contains(TestApiToken.VALUE));
    assertFalse(exported, exported.contains("Bearer"));
    assertFalse(exported, exported.toLowerCase().contains("authorization"));
  }

  /*
   * Off, the listener records nothing: the SDK of the test stays open, so that a span or a point
   * recorded all the same would be exported.
   */
  @Test
  public void offMeansNoListener() throws Exception {
    Telemetry.reset();
    assertFalse(Telemetry.get().enabled());
    assertNull(StreamsResourceConfig.restApiTelemetry().onRequest(null));
    assertEquals(
        204,
        send("PUT", "/api/state/job/srcjob/pe/0/connectivity", "\"Full\"", true, true)
            .statusCode());
    send("GET", "/api/subscriptions/job/srcjob/pe/0", null, true, true);
    Thread.sleep(500);
    assertTrue(telemetry.spans.getFinishedSpanItems().isEmpty());
    telemetry.collect();
    assertTrue(telemetry.points(DURATION).isEmpty());
  }
}
