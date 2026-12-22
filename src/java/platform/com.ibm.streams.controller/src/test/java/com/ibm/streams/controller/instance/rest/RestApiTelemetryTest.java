/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.instance.rest;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.ibm.streams.controller.instance.utils.JobUtils;
import com.ibm.streams.controller.instance.utils.ProcessingElementUtils;
import com.ibm.streams.controller.telemetry.Telemetry;
import com.ibm.streams.controller.telemetry.TestTelemetry;
import com.ibm.streams.mock.instance.MockStreamsInstance;
import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.glassfish.jersey.jdkhttp.JdkHttpServerFactory;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/*
 * The requests to the controller's REST API: a SERVER span per request, named by its route, the
 * child of the trace context that the request carries (a PE's launch), and their durations. The
 * polls of the PEs get a span only with a trace context. No token is recorded.
 */
public class RestApiTelemetryTest {

  private static final HttpClient HTTP = HttpClient.newHttpClient();
  private static final String TRACE_ID = "0af7651916cd43dd8448eb211c80319c";
  private static final String PARENT_ID = "b7ad6b7169203331";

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
      String method, String path, String body, boolean token, boolean traced) throws Exception {
    var request =
        HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path))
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

  private static String attr(SpanData s, String key) {
    return s.getAttributes().get(AttributeKey.stringKey(key));
  }

  private static Long longAttr(SpanData s, String key) {
    return s.getAttributes().get(AttributeKey.longKey(key));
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

  @Test
  public void refusedRequestsHaveNoRoute() throws Exception {
    assertEquals(
        401,
        send("GET", "/api/state/job/srcjob/pe/0/connectivity", null, false, true).statusCode());
    var refused = telemetry.awaitSpan("GET", s -> true, 5000);
    assertNull(attr(refused, "http.route"));
    assertEquals(Long.valueOf(401), longAttr(refused, "http.response.status_code"));
    /* A 4xx is the client's error, not the server's. */
    assertEquals(StatusCode.UNSET, refused.getStatus().getStatusCode());
    assertNull(attr(refused, "streams.api.caller"));
  }

  /*
   * Every PE polls its subscriptions every minute: no span without a trace context, the duration
   * all the same.
   */
  @Test
  public void pollsAreNotTracedUnlessTheyCarryATrace() throws Exception {
    var path = "/api/subscriptions/job/srcjob/pe/0";
    send("GET", path, null, true, false);
    send("GET", path, null, true, false);
    telemetry.collect();
    var route = "/api/subscriptions/job/{jobName}/pe/{peId}";
    assertTrue(
        telemetry.points("http.server.request.duration").stream()
            .anyMatch(a -> route.equals(a.get(AttributeKey.stringKey("http.route")))));
    assertTrue(telemetry.spans("GET " + route).isEmpty());
    send("GET", path, null, true, true);
    var traced = telemetry.awaitSpan("GET " + route, s -> true, 5000);
    assertEquals(TRACE_ID, traced.getTraceId());
  }

  @Test
  public void noTokenIsRecorded() throws Exception {
    send("PUT", "/api/state/job/srcjob/pe/0/connectivity", "\"Full\"", true, true);
    send("GET", "/api/state/job/srcjob/pe/0/connectivity", null, false, false);
    send("GET", "/api/subscriptions/job/srcjob/pe/0", null, true, true);
    var exported = telemetry.exported();
    assertTrue(exported, exported.contains("connectivity"));
    assertFalse(exported, exported.contains(TestApiToken.VALUE));
    assertFalse(exported, exported.contains("Bearer"));
    assertFalse(exported, exported.toLowerCase().contains("authorization"));
  }

  @Test
  public void offMeansNoListener() throws Exception {
    telemetry.close();
    assertFalse(Telemetry.get().enabled());
    send("PUT", "/api/state/job/srcjob/pe/0/connectivity", "\"Full\"", true, true);
    assertTrue(telemetry.spans.getFinishedSpanItems().isEmpty());
  }
}
