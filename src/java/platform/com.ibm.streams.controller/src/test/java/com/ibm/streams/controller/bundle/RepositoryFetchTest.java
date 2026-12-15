/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.bundle;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.ibm.streams.controller.tls.ClusterTls;
import com.ibm.streams.controller.tls.TestCertificates;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * streams-k8s-bundle-fetch, the PE bootstrap's client of the bundle repository when TLS is on,
 * against a fake Redis with TLS and a CA made by the test: it fetches the bundle with the password
 * of REDISCLI_AUTH if the repository's certificate chains to the CA of its file and names the host
 * it dials, and fails at once, saying why, otherwise; it never sends a command in clear.
 */
public class RepositoryFetchTest {

  private static final String PASSWORD = "s3cret-Pa55";
  private static final byte[] SAB =
      "PK\u0003\u0004 a bundle\r\n with CRLF".getBytes(StandardCharsets.UTF_8);

  @Rule public TemporaryFolder folder = new TemporaryFolder();

  private FakeRedis redis;
  private TestCertificates.Ca ca;
  private final ByteArrayOutputStream out = new ByteArrayOutputStream();
  private final ByteArrayOutputStream err = new ByteArrayOutputStream();

  @After
  public void tearDown() throws IOException {
    if (redis != null) {
      redis.close();
    }
  }

  private SSLContext server(String... names) throws Exception {
    ca = TestCertificates.ca("test CA");
    var cert = folder.getRoot().toPath().resolve("tls.crt");
    var key = folder.getRoot().toPath().resolve("tls.key");
    TestCertificates.server(ca, names).write(cert, key);
    return ClusterTls.server(cert, key, Duration.ZERO);
  }

  private SSLSocketFactory client(TestCertificates.Ca trusted) throws Exception {
    var file = trusted.write(folder.newFile().toPath());
    return ClusterTls.socketFactory(ClusterTls.client(file, Duration.ZERO));
  }

  private Path output() {
    return folder.getRoot().toPath().resolve("bundle.sab");
  }

  private int fetch(String host, int port, String password, SSLSocketFactory tls, int attempts) {
    return RepositoryFetch.run(
        new String[] {
          "--host",
          host,
          "--port",
          Integer.toString(port),
          "--name",
          "e2e.Main.sab",
          "--output",
          output().toString()
        },
        password,
        tls,
        attempts,
        Duration.ofMillis(10),
        Duration.ofSeconds(2),
        new PrintStream(out, true, StandardCharsets.UTF_8),
        new PrintStream(err, true, StandardCharsets.UTF_8));
  }

  private String err() {
    return err.toString(StandardCharsets.UTF_8);
  }

  private void assertNoOutput() throws IOException {
    assertFalse(Files.exists(output()));
    try (var files = Files.list(folder.getRoot().toPath())) {
      assertTrue(files.noneMatch(f -> f.getFileName().toString().endsWith(".part")));
    }
  }

  private void assertPasswordNotPrinted() {
    assertFalse(err(), err().contains(PASSWORD));
    assertFalse(out.toString(StandardCharsets.UTF_8).contains(PASSWORD));
  }

  @Test
  public void fetches() throws Exception {
    redis = new FakeRedis(PASSWORD, server("localhost"));
    redis.hset("apps", "e2e.Main.sab", SAB);
    assertEquals(0, fetch("localhost", redis.port(), PASSWORD, client(ca), 3));
    assertArrayEquals(SAB, Files.readAllBytes(output()));
    assertEquals(List.of("AUTH", "HGET"), redis.commands);
    var printed = out.toString(StandardCharsets.UTF_8);
    assertTrue(
        printed, printed.contains("fetched e2e.Main.sab from the bundle repository localhost:"));
    assertTrue(
        printed, printed.contains("over TLS (certificate verified): " + SAB.length + " bytes"));
    try (var files = Files.list(folder.getRoot().toPath())) {
      assertTrue(files.noneMatch(f -> f.getFileName().toString().endsWith(".part")));
    }
    assertPasswordNotPrinted();
  }

  /* Another CA, or a certificate without the name dialed: no password sent, one attempt. */
  @Test
  public void otherCa() throws Exception {
    redis = new FakeRedis(PASSWORD, server("localhost"));
    redis.hset("apps", "e2e.Main.sab", SAB);
    assertEquals(
        1, fetch("localhost", redis.port(), PASSWORD, client(TestCertificates.ca("other")), 3));
    assertTrue(err(), err().contains("fails TLS ("));
    assertTrue(err(), err().contains(ClusterTls.CA_FILE_ENV));
    assertEquals(1, redis.connections.get());
    assertTrue(redis.commands.isEmpty());
    assertNoOutput();
    assertPasswordNotPrinted();
  }

  @Test
  public void nameOutsideTheCertificate() throws Exception {
    redis = new FakeRedis(PASSWORD, server("streams-api.test"));
    redis.hset("apps", "e2e.Main.sab", SAB);
    assertEquals(1, fetch("localhost", redis.port(), PASSWORD, client(ca), 3));
    assertTrue(err(), err().contains("fails TLS ("));
    assertTrue(err(), err().contains("and name localhost"));
    assertEquals(1, redis.connections.get());
    assertTrue(redis.commands.isEmpty());
    assertNoOutput();
  }

  /* A repository that does not speak TLS gets no command, and no password. */
  @Test
  public void plainRepository() throws Exception {
    redis = new FakeRedis(PASSWORD);
    server("localhost");
    redis.hset("apps", "e2e.Main.sab", SAB);
    assertEquals(1, fetch("localhost", redis.port(), PASSWORD, client(ca), 2));
    assertTrue(redis.commands.isEmpty());
    assertEquals(0, redis.refused.get());
    assertNoOutput();
    assertPasswordNotPrinted();
  }

  @Test
  public void wrongPassword() throws Exception {
    redis = new FakeRedis(PASSWORD, server("localhost"));
    redis.hset("apps", "e2e.Main.sab", SAB);
    assertEquals(1, fetch("localhost", redis.port(), "not-" + PASSWORD, client(ca), 3));
    assertTrue(err(), err().contains("refuses the password of REDISCLI_AUTH (WRONGPASS"));
    assertEquals(1, redis.connections.get());
    assertNoOutput();
    assertFalse(err(), err().contains("not-" + PASSWORD));
  }

  @Test
  public void noPassword() throws Exception {
    redis = new FakeRedis(PASSWORD, server("localhost"));
    redis.hset("apps", "e2e.Main.sab", SAB);
    assertEquals(1, fetch("localhost", redis.port(), null, client(ca), 3));
    assertTrue(err(), err().contains("NOAUTH"));
    assertNoOutput();
  }

  @Test
  public void notInTheRepository() throws Exception {
    redis = new FakeRedis(PASSWORD, server("localhost"));
    assertEquals(1, fetch("localhost", redis.port(), PASSWORD, client(ca), 3));
    assertTrue(err(), err().contains("the bundle e2e.Main.sab is not in the repository"));
    assertEquals(1, redis.connections.get());
    assertNoOutput();
  }

  /* While the repository cannot be reached: again, up to the attempts. */
  @Test
  public void unreachable() throws Exception {
    server("localhost");
    int port;
    try (var s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      port = s.getLocalPort();
    }
    assertEquals(1, fetch("localhost", port, PASSWORD, client(ca), 3));
    assertEquals(3, err().split("does not answer yet", -1).length - 1);
    assertTrue(err(), err().contains("cannot reach the bundle repository localhost:" + port));
    assertNoOutput();
  }

  @Test
  public void usage() throws Exception {
    var status =
        RepositoryFetch.run(
            new String[] {"--host", "localhost", "--name", "x.sab"},
            PASSWORD,
            client(TestCertificates.ca("any")),
            1,
            Duration.ZERO,
            Duration.ofSeconds(2),
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8));
    assertEquals(2, status);
    assertTrue(err(), err().contains("--output is required"));
  }
}
