/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.tls;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * The TLS of the REST APIs and the bundle repository, with a CA made by the test: a client trusts
 * the CA of its file and no other, and the server's certificate must name the host dialed (a
 * wildcard covers one label); plain HTTP is refused both ways; servers and clients read renewed
 * files without restarting; keys in the forms of Kubernetes TLS secrets.
 */
public class ClusterTlsTest {

  @Rule public TemporaryFolder folder = new TemporaryFolder();

  private TestCertificates.Ca ca;
  private Path caFile;
  private Path certFile;
  private Path keyFile;
  private HttpServer server;

  @Before
  public void setUp() throws Exception {
    ca = TestCertificates.ca("test CA");
    caFile = ca.write(folder.getRoot().toPath().resolve("ca.crt"));
    certFile = folder.getRoot().toPath().resolve("tls.crt");
    keyFile = folder.getRoot().toPath().resolve("tls.key");
  }

  @After
  public void tearDown() {
    if (server != null) {
      server.stop(0);
    }
  }

  /* An HTTPS server of the files on 127.0.0.1 that answers "ok"; it reads them at each handshake. */
  private int https() throws IOException {
    var s = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    s.setHttpsConfigurator(
        new HttpsConfigurator(ClusterTls.server(certFile, keyFile, Duration.ZERO)));
    return start(s);
  }

  private int http() throws IOException {
    return start(HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0));
  }

  private int start(HttpServer s) {
    s.createContext(
        "/",
        exchange -> {
          var body = "ok".getBytes(StandardCharsets.US_ASCII);
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    s.start();
    server = s;
    return s.getAddress().getPort();
  }

  private static HttpResponse<String> get(SSLContext client, String url) throws Exception {
    var http = HttpClient.newBuilder().sslContext(client).build();
    return http.send(
        HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).build(),
        HttpResponse.BodyHandlers.ofString());
  }

  /*
   * A TLS connection to 127.0.0.1:port, for the host name given (the name that the certificate must
   * have), with the client sockets of ClusterTls; returns the server's certificate.
   */
  private static X509Certificate connect(SSLContext client, int port, String host)
      throws IOException {
    var raw = new Socket(InetAddress.getLoopbackAddress(), port);
    raw.setSoTimeout(10_000);
    try (var socket =
        (SSLSocket) ClusterTls.socketFactory(client).createSocket(raw, host, port, true)) {
      return (X509Certificate) socket.getSession().getPeerCertificates()[0];
    }
  }

  private static void assertVerificationFailure(Exception e) {
    assertTrue(String.valueOf(e), ClusterTls.isVerificationFailure(e));
  }

  @Test
  public void trustedServer() throws Exception {
    TestCertificates.server(ca, "localhost", "streams-api.test").write(certFile, keyFile);
    var port = https();
    var response = get(ClusterTls.client(caFile, Duration.ZERO), "https://localhost:" + port + "/");
    assertEquals(200, response.statusCode());
    assertEquals("ok", response.body());
    assertEquals(
        "CN=localhost",
        connect(ClusterTls.client(caFile, Duration.ZERO), port, "streams-api.test")
            .getSubjectX500Principal()
            .getName());
  }

  /* A certificate of another CA: refused, by both clients, and trying again does not help. */
  @Test
  public void otherCa() throws Exception {
    TestCertificates.server(ca, "localhost").write(certFile, keyFile);
    var port = https();
    var other = TestCertificates.ca("other CA").write(folder.newFile("other.crt").toPath());
    var client = ClusterTls.client(other, Duration.ZERO);
    assertVerificationFailure(
        assertThrows(IOException.class, () -> get(client, "https://localhost:" + port + "/")));
    var e = assertThrows(IOException.class, () -> connect(client, port, "localhost"));
    assertVerificationFailure(e);
    assertTrue(
        ClusterTls.verificationFailure(e), ClusterTls.verificationFailure(e).contains("PKIX"));
  }

  /* A name that the certificate does not have: refused, by both clients. */
  @Test
  public void nameOutsideTheCertificate() throws Exception {
    TestCertificates.server(ca, "streams-api.test").write(certFile, keyFile);
    var port = https();
    var client = ClusterTls.client(caFile, Duration.ZERO);
    assertVerificationFailure(
        assertThrows(IOException.class, () -> get(client, "https://localhost:" + port + "/")));
    assertVerificationFailure(
        assertThrows(IOException.class, () -> get(client, "https://127.0.0.1:" + port + "/")));
    assertVerificationFailure(
        assertThrows(IOException.class, () -> connect(client, port, "streams-api.other")));
    connect(client, port, "streams-api.test");
  }

  /* *.<namespace>.svc covers the consistent region operators' services, one label only. */
  @Test
  public void wildcard() throws Exception {
    TestCertificates.server(ca, "streams-api.test", "*.test.svc").write(certFile, keyFile);
    var port = https();
    var client = ClusterTls.client(caFile, Duration.ZERO);
    connect(client, port, "streams-job-consistentregion-api.test.svc");
    connect(client, port, "streams-api.test.svc");
    for (var host : List.of("a.b.test.svc", "test.svc", "streams-api.test.svc.cluster.local")) {
      assertVerificationFailure(
          assertThrows(host, IOException.class, () -> connect(client, port, host)));
    }
  }

  /* An expired certificate: refused. */
  @Test
  public void expired() throws Exception {
    TestCertificates.server(ca, List.of("localhost"), true).write(certFile, keyFile);
    var port = https();
    assertVerificationFailure(
        assertThrows(
            IOException.class,
            () -> connect(ClusterTls.client(caFile, Duration.ZERO), port, "localhost")));
  }

  /* A plain HTTP request to the HTTPS server gets no HTTP answer. */
  @Test
  public void plainRequestRefused() throws Exception {
    TestCertificates.server(ca, "localhost").write(certFile, keyFile);
    var port = https();
    try (var socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
      socket.setSoTimeout(10_000);
      socket
          .getOutputStream()
          .write(
              "GET / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
                  .getBytes(StandardCharsets.US_ASCII));
      var answer = readAll(socket.getInputStream());
      assertFalse(answer, answer.contains("HTTP/1.1"));
      assertFalse(answer, answer.contains("ok"));
    }
    var http = HttpClient.newHttpClient();
    assertThrows(
        IOException.class,
        () ->
            http.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/")).build(),
                HttpResponse.BodyHandlers.ofString()));
  }

  /* A TLS client of a plain HTTP server: fails at once, and says the server does not speak TLS. */
  @Test
  public void plainServerRefused() throws Exception {
    var port = http();
    var e =
        assertThrows(
            IOException.class,
            () -> connect(ClusterTls.client(caFile, Duration.ZERO), port, "localhost"));
    assertVerificationFailure(e);
    assertTrue(
        ClusterTls.verificationFailure(e),
        ClusterTls.verificationFailure(e).contains("does not speak TLS"));
  }

  private static String readAll(InputStream in) {
    var out = new StringBuilder();
    try {
      for (int c = in.read(); c >= 0; c = in.read()) {
        out.append((char) c);
      }
    } catch (IOException e) {
      /* a reset: no answer */
    }
    return out.toString();
  }

  /*
   * A renewal: the server serves the new certificate at the next handshake, without restarting;
   * new files that are not valid (a key of another certificate) leave it the last valid ones.
   */
  @Test
  public void serverReadsRenewedFiles() throws Exception {
    var first = TestCertificates.server(ca, "localhost");
    first.write(certFile, keyFile);
    var port = https();
    /* A new client each time: no session to resume, a full handshake. */
    assertEquals(
        first.certificate, connect(ClusterTls.client(caFile, Duration.ZERO), port, "localhost"));
    var renewed = TestCertificates.server(ca, "localhost");
    renewed.write(certFile, keyFile, true);
    assertEquals(
        renewed.certificate, connect(ClusterTls.client(caFile, Duration.ZERO), port, "localhost"));
    /* Half an update: the certificate of a third, with the key of the second. */
    Files.writeString(
        certFile, TestCertificates.pem(TestCertificates.server(ca, "localhost").certificate));
    assertEquals(
        renewed.certificate, connect(ClusterTls.client(caFile, Duration.ZERO), port, "localhost"));
  }

  /* A new CA reaches a client without restarting it: the file is read again. */
  @Test
  public void clientReadsNewCa() throws Exception {
    var other = TestCertificates.ca("new CA");
    TestCertificates.server(other, "localhost").write(certFile, keyFile);
    var port = https();
    var client = ClusterTls.client(caFile, Duration.ZERO);
    assertThrows(IOException.class, () -> connect(client, port, "localhost"));
    Files.writeString(
        caFile, TestCertificates.pem(ca.certificate) + TestCertificates.pem(other.certificate));
    connect(client, port, "localhost");
  }

  @Test
  public void keysOfSecrets() throws Exception {
    var server = TestCertificates.server(ca, "localhost");
    server.write(certFile, keyFile, false);
    assertTrue(Files.readString(keyFile).startsWith("-----BEGIN RSA PRIVATE KEY-----"));
    assertEquals("RSA", Pem.privateKey(Files.readAllBytes(keyFile)).getAlgorithm());
    server.write(certFile, keyFile, true);
    assertTrue(Files.readString(keyFile).startsWith("-----BEGIN PRIVATE KEY-----"));
    assertEquals("RSA", Pem.privateKey(Files.readAllBytes(keyFile)).getAlgorithm());
    /* A certificate before the key, as some tools write them. */
    var both = Files.readString(certFile) + Files.readString(keyFile);
    assertEquals("RSA", Pem.privateKey(TestCertificates.bytes(both)).getAlgorithm());
    assertThrows(
        GeneralSecurityException.class, () -> Pem.privateKey(Files.readAllBytes(certFile)));
    assertThrows(
        GeneralSecurityException.class, () -> Pem.certificates(Files.readAllBytes(keyFile)));
  }

  /* A key that is not the certificate's: refused when the server starts, without the key. */
  @Test
  public void mismatchedKey() throws Exception {
    TestCertificates.server(ca, "localhost").write(certFile, keyFile);
    var key = Files.readString(keyFile);
    Files.writeString(
        certFile, TestCertificates.pem(TestCertificates.server(ca, "localhost").certificate));
    var e =
        assertThrows(
            IllegalArgumentException.class,
            () -> ClusterTls.server(certFile, keyFile, Duration.ZERO));
    assertTrue(e.getMessage(), e.getMessage().contains("not the certificate's"));
    var body = key.lines().filter(l -> !l.startsWith("-----")).findFirst().orElseThrow();
    assertFalse(e.getMessage().contains(body));
  }

  @Test
  public void environment() throws Exception {
    TestCertificates.server(ca, "localhost").write(certFile, keyFile);
    assertFalse(ClusterTls.enabled(Map.of()));
    assertTrue(ClusterTls.server(Map.of()).isEmpty());
    assertTrue(ClusterTls.client(Map.of()).isEmpty());
    assertThrows(
        IllegalArgumentException.class,
        () -> ClusterTls.server(Map.of(ClusterTls.CERT_FILE_ENV, certFile.toString())));
    var env =
        Map.of(
            ClusterTls.CERT_FILE_ENV, certFile.toString(),
            ClusterTls.KEY_FILE_ENV, keyFile.toString(),
            ClusterTls.CA_FILE_ENV, caFile.toString());
    assertTrue(ClusterTls.enabled(env));
    assertTrue(ClusterTls.server(env).isPresent());
    assertTrue(ClusterTls.client(env).isPresent());
    var missing = Map.of(ClusterTls.CA_FILE_ENV, folder.getRoot() + "/missing.crt");
    var e = assertThrows(IllegalArgumentException.class, () -> ClusterTls.client(missing));
    assertTrue(e.getMessage(), e.getMessage().contains("missing.crt"));
  }

  /* The names that clients dial, against the names of a certificate (as the controller warns). */
  @Test
  public void missingNames() throws Exception {
    var server =
        TestCertificates.server(
            ca, "streams-api", "streams-api.ns", "STREAMS-API.ns.svc", "*.ns.svc");
    assertEquals(
        List.of(),
        ClusterTls.missingNames(
            server.certificate,
            List.of(
                "streams-api.ns", "streams-x-consistentregion-api.ns.svc", "streams-api.NS.svc")));
    assertEquals(
        List.of("streams-x-consistentregion-api.ns", "a.b.ns.svc", "ns.svc", "streams-api.other"),
        ClusterTls.missingNames(
            server.certificate,
            List.of(
                "streams-x-consistentregion-api.ns", "a.b.ns.svc", "ns.svc", "streams-api.other")));
  }
}
