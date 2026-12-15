/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.instance.rest;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.ibm.streams.controller.consistent.rest.ConsistentRegionNotification;
import com.ibm.streams.controller.consistent.rest.ConsistentRegionNotificationBoard;
import com.ibm.streams.controller.consistent.rest.ConsistentRegionResourceConfig;
import com.ibm.streams.controller.crds.crs.ConsistentRegionStore;
import com.ibm.streams.controller.crds.crs.consistent.ConsistentRegionController;
import com.ibm.streams.controller.crds.pes.ProcessingElementStore;
import com.ibm.streams.controller.k8s.pods.PodStore;
import com.ibm.streams.controller.tls.ClusterTls;
import com.ibm.streams.controller.tls.TestCertificates;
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
import java.nio.file.Path;
import java.time.Duration;
import javax.net.ssl.SSLContext;
import org.glassfish.jersey.jdkhttp.JdkHttpServerFactory;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/*
 * With TLS, the REST APIs of the controller and of the consistent region operator serve HTTPS, as
 * their Main starts them, with a certificate of a CA made by the test: a client that trusts the CA
 * reaches them, with the token; a client of another CA, one that dials a name the certificate does
 * not have, and plain HTTP get nothing, not even a 401.
 */
public class ApiTlsTest {

  private static final String TOKEN = TestApiToken.VALUE;

  @ClassRule public static TemporaryFolder folder = new TemporaryFolder();

  private static TestCertificates.Ca ca;
  private static Path caFile;
  private static MockStreamsInstance mockInstance;
  private static HttpServer server;
  private static HttpServer crServer;
  private static KubernetesClient crClient;
  private static ConsistentRegionNotificationBoard crBoard;

  @BeforeClass
  public static void startServers() throws Exception {
    ca = TestCertificates.ca("test CA");
    caFile = ca.write(folder.newFile("ca.crt").toPath());
    var cert = folder.newFile("tls.crt").toPath();
    var key = folder.newFile("tls.key").toPath();
    /* The names of the chart's certificate in the namespace "test", and localhost to dial. */
    TestCertificates.server(
            ca,
            "localhost",
            "streams-api",
            "streams-api.test",
            "streams-api.test.svc",
            "*.test.svc")
        .write(cert, key);
    var tls = ClusterTls.server(cert, key, Duration.ZERO);
    mockInstance = new MockStreamsInstance();
    server =
        JdkHttpServerFactory.createHttpServer(
            URI.create("https://127.0.0.1:0/"),
            new StreamsResourceConfig(mockInstance, "test", TestApiToken.TOKEN),
            tls,
            true);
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
            URI.create("https://127.0.0.1:0/"),
            new ConsistentRegionResourceConfig(
                crController, crBoard, "crjob", crStore, 1, TestApiToken.TOKEN),
            tls,
            true);
  }

  @AfterClass
  public static void stopServers() {
    server.stop(0);
    crServer.stop(0);
    crClient.close();
  }

  private static HttpResponse<String> get(
      SSLContext tls, String scheme, String host, HttpServer s, String path, String token)
      throws IOException, InterruptedException {
    var http = HttpClient.newBuilder().sslContext(tls).build();
    var request =
        HttpRequest.newBuilder(
                URI.create(scheme + "://" + host + ":" + s.getAddress().getPort() + path))
            .timeout(Duration.ofSeconds(10))
            .GET();
    if (token != null) {
      request.header("Authorization", "Bearer " + token);
    }
    return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static SSLContext trusted() {
    return ClusterTls.client(caFile, Duration.ZERO);
  }

  @Test
  public void controller() throws Exception {
    assertEquals(
        200, get(trusted(), "https", "localhost", server, "/api/state", TOKEN).statusCode());
    assertEquals(
        401, get(trusted(), "https", "localhost", server, "/api/state", null).statusCode());
  }

  @Test
  public void consistentRegionOperator() throws Exception {
    var path = "/api/consistentregion/pe/1";
    crBoard.add(BigInteger.ONE, 0, new ConsistentRegionNotification("Checkpoint", "1"));
    var response = get(trusted(), "https", "localhost", crServer, path, TOKEN);
    assertEquals(200, response.statusCode());
    assertTrue(response.body(), response.body().contains("Checkpoint"));
    assertEquals(401, get(trusted(), "https", "localhost", crServer, path, null).statusCode());
  }

  /* Plain HTTP, with the token: no answer, the token was sent to a server that does not read it. */
  @Test
  public void plainHttpRefused() throws Exception {
    for (var s : new HttpServer[] {server, crServer}) {
      assertThrows(
          IOException.class, () -> get(trusted(), "http", "localhost", s, "/api/state", TOKEN));
    }
  }

  @Test
  public void otherCaRefused() throws Exception {
    var other = TestCertificates.ca("other CA").write(folder.newFile().toPath());
    for (var s : new HttpServer[] {server, crServer}) {
      var e =
          assertThrows(
              IOException.class,
              () ->
                  get(
                      ClusterTls.client(other, Duration.ZERO),
                      "https",
                      "localhost",
                      s,
                      "/api/state",
                      TOKEN));
      assertTrue(String.valueOf(e), ClusterTls.isVerificationFailure(e));
    }
  }

  /* 127.0.0.1 is not a name of the certificate. */
  @Test
  public void nameOutsideTheCertificateRefused() throws Exception {
    for (var s : new HttpServer[] {server, crServer}) {
      var e =
          assertThrows(
              IOException.class,
              () -> get(trusted(), "https", "127.0.0.1", s, "/api/state", TOKEN));
      assertTrue(String.valueOf(e), ClusterTls.isVerificationFailure(e));
      assertFalse(String.valueOf(e).contains(TOKEN));
    }
  }
}
