/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.instance.rest;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.ibm.streams.controller.consistent.rest.ConsistentRegionNotification;
import com.ibm.streams.controller.consistent.rest.ConsistentRegionNotificationBoard;
import com.ibm.streams.controller.consistent.rest.ConsistentRegionResourceConfig;
import com.ibm.streams.controller.crds.crs.ConsistentRegionStore;
import com.ibm.streams.controller.crds.crs.consistent.ConsistentRegionController;
import com.ibm.streams.controller.crds.pes.ProcessingElementStore;
import com.ibm.streams.controller.instance.utils.JobUtils;
import com.ibm.streams.controller.k8s.pods.PodStore;
import com.ibm.streams.mock.instance.MockStreamsInstance;
import com.sun.net.httpserver.HttpServer;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import java.io.IOException;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.glassfish.jersey.jdkhttp.JdkHttpServerFactory;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

/*
 * Every request to the REST APIs, the controller's and the consistent region operator's, wants
 * "Authorization: Bearer <token>": without it, with another scheme or with a wrong token the
 * answer is 401 with a Bearer challenge, whatever the path, and the resource is not reached.
 */
public class ApiAuthenticationTest {

  private static final String TOKEN = TestApiToken.VALUE;
  private static final HttpClient HTTP = HttpClient.newHttpClient();

  private static MockStreamsInstance mockInstance;
  private static HttpServer server;
  private static HttpServer crServer;
  private static KubernetesClient crClient;
  private static ConsistentRegionNotificationBoard crBoard;

  @BeforeClass
  public static void startServers() {
    mockInstance = new MockStreamsInstance();
    server =
        JdkHttpServerFactory.createHttpServer(
            URI.create("http://127.0.0.1:0/"),
            new StreamsResourceConfig(mockInstance, "test", TestApiToken.TOKEN));
    /*
     * The consistent region operator's API, with a controller that never reaches a Kubernetes API
     * server (and has no factory of consistent regions): the requests below need neither.
     */
    crClient =
        new KubernetesClientBuilder()
            .withConfig(new ConfigBuilder().withMasterUrl("http://127.0.0.1:1/").build())
            .build();
    crBoard = new ConsistentRegionNotificationBoard();
    var crStore = new ConsistentRegionStore();
    var crController =
        new ConsistentRegionController(
            false,
            crClient,
            null,
            crStore,
            new ProcessingElementStore(),
            new PodStore(),
            crBoard,
            null,
            "test",
            "crjob",
            "0",
            1);
    crServer =
        JdkHttpServerFactory.createHttpServer(
            URI.create("http://127.0.0.1:0/"),
            new ConsistentRegionResourceConfig(
                crController, crBoard, "crjob", crStore, 1, TestApiToken.TOKEN));
  }

  @AfterClass
  public static void stopServers() {
    server.stop(0);
    crServer.stop(0);
    crClient.close();
  }

  @Before
  public void clear() {
    mockInstance.clear();
    crBoard.clear();
  }

  private static URI uri(HttpServer s, String path) {
    return URI.create("http://127.0.0.1:" + s.getAddress().getPort() + path);
  }

  private static HttpResponse<String> send(HttpRequest.Builder request)
      throws IOException, InterruptedException {
    return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static HttpResponse<String> get(HttpServer s, String path, String authorization)
      throws IOException, InterruptedException {
    var request = HttpRequest.newBuilder(uri(s, path)).GET();
    if (authorization != null) {
      request.header("Authorization", authorization);
    }
    return send(request);
  }

  private static HttpResponse<String> put(
      HttpServer s, String path, String type, String body, String authorization)
      throws IOException, InterruptedException {
    var request =
        HttpRequest.newBuilder(uri(s, path))
            .header("Content-Type", type)
            .PUT(HttpRequest.BodyPublishers.ofString(body));
    if (authorization != null) {
      request.header("Authorization", authorization);
    }
    return send(request);
  }

  /* A refusal: 401, a Bearer challenge, and nothing of the token. */
  private static void assertRefused(HttpResponse<String> response, boolean invalidToken) {
    assertEquals(401, response.statusCode());
    var challenge = response.headers().firstValue("WWW-Authenticate").orElse("");
    assertTrue(challenge, challenge.startsWith("Bearer realm="));
    assertEquals(invalidToken, challenge.contains("error=\"invalid_token\""));
    assertFalse(response.body().contains(TOKEN));
    response.headers().map().values().forEach(v -> assertFalse(v.toString().contains(TOKEN)));
  }

  @Test
  public void noToken() throws Exception {
    assertRefused(get(server, "/api/state", null), false);
    assertRefused(get(server, "/api/state/job/by-id/1/name", null), false);
    assertRefused(get(server, "/api/subscriptions/job/j/pe/0", null), false);
    assertRefused(get(server, "/api/endpoints/job/j/pe/0", null), false);
  }

  @Test
  public void wrongToken() throws Exception {
    assertRefused(get(server, "/api/state", "Bearer wrong"), true);
    assertRefused(get(server, "/api/state", "Bearer " + TOKEN + "x"), true);
    assertRefused(get(server, "/api/state", "Bearer " + TOKEN.substring(1)), true);
    assertRefused(get(server, "/api/state", "Bearer"), false);
  }

  @Test
  public void otherScheme() throws Exception {
    var basic =
        Base64.getEncoder().encodeToString(("user:" + TOKEN).getBytes(StandardCharsets.UTF_8));
    assertRefused(get(server, "/api/state", "Basic " + basic), false);
    assertRefused(get(server, "/api/state", "Token " + TOKEN), false);
    assertRefused(get(server, "/api/state", TOKEN), false);
  }

  @Test
  public void rightToken() throws Exception {
    assertEquals(200, get(server, "/api/state", "Bearer " + TOKEN).statusCode());
    /*
     * The scheme is case-insensitive.
     */
    assertEquals(200, get(server, "/api/state", "bearer " + TOKEN).statusCode());
    assertEquals(200, get(server, "/api/state", "BEARER  " + TOKEN).statusCode());
    mockInstance.getJobStore().put(JobUtils.makeJob("srcjob"));
    var response = get(server, "/api/state/job/by-id/1/name", "Bearer " + TOKEN);
    assertEquals(200, response.statusCode());
    assertEquals("srcjob", response.body());
  }

  /*
   * Before matching: without the token, a path that does not exist is refused as well, and a
   * width change does not reach the resource.
   */
  @Test
  public void everyPath() throws Exception {
    assertRefused(get(server, "/", null), false);
    assertRefused(get(server, "/api/nothing", null), false);
    assertEquals(404, get(server, "/api/nothing", "Bearer " + TOKEN).statusCode());
    var width = "/api/state/job/nojob/pr/region/width";
    assertRefused(put(server, width, "application/json", "4", null), false);
    assertRefused(put(server, width, "application/json", "4", "Bearer wrong"), true);
    /*
     * With the token, the resource answers: there is no such job.
     */
    assertEquals(400, put(server, width, "application/json", "4", "Bearer " + TOKEN).statusCode());
  }

  @Test
  public void consistentRegionOperator() throws Exception {
    var path = "/api/consistentregion/pe/1";
    assertRefused(get(crServer, path, null), false);
    assertRefused(get(crServer, path, "Bearer wrong"), true);
    assertEquals(404, get(crServer, path, "Bearer " + TOKEN).statusCode());
    crBoard.add(BigInteger.ONE, 0, new ConsistentRegionNotification("Checkpoint", "1"));
    assertRefused(get(crServer, path, null), false);
    var response = get(crServer, path, "Bearer " + TOKEN);
    assertEquals(200, response.statusCode());
    assertTrue(response.body(), response.body().contains("Checkpoint"));
    /*
     * The operator's test endpoint exits the process: without the token it is refused (with it,
     * this test would end).
     */
    assertRefused(
        put(crServer, "/api/consistentregion/internal/kill", "text/plain", "", null), false);
    assertRefused(
        put(crServer, "/api/consistentregion/region/0/pe/1/checkpoint", "text/plain", "1", null),
        false);
  }
}
