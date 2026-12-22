/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.bundle;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.ibm.streams.controller.tls.ClusterTls;
import com.ibm.streams.controller.tls.TestCertificates;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import javax.net.ssl.SSLContext;
import org.apache.log4j.AppenderSkeleton;
import org.apache.log4j.Level;
import org.apache.log4j.Logger;
import org.apache.log4j.spi.LoggingEvent;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * The Redis bundle repository against a fake Redis: authentication with the repository's password,
 * the quiet wait for the repository before the first operation, retries.
 */
public class RedisBundleRepositoryTest {

  private static final String PASSWORD = "s3cret-Pa55";
  private static final byte[] SAB = "PK\u0003\u0004 a bundle".getBytes(StandardCharsets.UTF_8);

  /* The log events of RedisBundleRepository. */
  private static class Events extends AppenderSkeleton {

    final List<LoggingEvent> events = new CopyOnWriteArrayList<>();

    @Override
    protected void append(LoggingEvent event) {
      events.add(event);
    }

    List<String> at(Level level) {
      return events.stream()
          .filter(e -> e.getLevel().equals(level))
          .map(LoggingEvent::getRenderedMessage)
          .collect(Collectors.toList());
    }

    @Override
    public void close() {}

    @Override
    public boolean requiresLayout() {
      return false;
    }
  }

  @Rule public TemporaryFolder folder = new TemporaryFolder();

  private final Logger logger = Logger.getLogger(RedisBundleRepository.class);
  private Level level;
  private Events log;
  private FakeRedis redis;

  @Before
  public void setUp() {
    level = logger.getLevel();
    logger.setLevel(Level.DEBUG);
    log = new Events();
    logger.addAppender(log);
  }

  @After
  public void tearDown() throws IOException {
    logger.removeAppender(log);
    logger.setLevel(level);
    if (redis != null) {
      redis.close();
    }
  }

  private RedisBundleRepository repository(
      Optional<String> password, int attempts, Duration startupWait) {
    return new RedisBundleRepository(
        "127.0.0.1",
        redis.port(),
        password,
        Optional.empty(),
        attempts,
        Duration.ofMillis(10),
        startupWait,
        Duration.ofMillis(10));
  }

  private RedisBundleRepository repository(Optional<String> password) {
    return repository(password, 3, Duration.ofSeconds(10));
  }

  /* No log event has the password in it. */
  private void assertPasswordNotLogged() {
    for (var e : log.events) {
      assertFalse(e.getRenderedMessage(), e.getRenderedMessage().contains(PASSWORD));
      if (e.getThrowableInformation() != null) {
        for (var line : e.getThrowableStrRep()) {
          assertFalse(line, line.contains(PASSWORD));
        }
      }
    }
  }

  /* Every connection authenticates first; the bundles and their sources go to their hashes. */
  @Test
  public void authenticates() throws IOException {
    redis = new FakeRedis(PASSWORD);
    var repository = repository(Optional.of(PASSWORD));
    assertEquals(Optional.empty(), repository.get("e2e.Main.sab"));
    repository.put("e2e.Main.sab", SAB);
    repository.putSource("e2e.Main.sab", "{\"reference\":\"r\"}");
    assertArrayEquals(SAB, repository.get("e2e.Main.sab").get());
    assertArrayEquals(SAB, redis.hget("apps", "e2e.Main.sab"));
    assertEquals(Optional.of("{\"reference\":\"r\"}"), repository.getSource("e2e.Main.sab"));
    assertEquals(0, redis.refused.get());
    /* The wait at start (PING), then one connection per operation. */
    assertEquals(6, redis.connections.get());
    assertEquals(
        List.of(
            "AUTH", "PING", "AUTH", "HGET", "AUTH", "HSET", "AUTH", "HSET", "AUTH", "HGET", "AUTH",
            "HGET"),
        redis.commands);
    assertTrue(log.at(Level.WARN).isEmpty());
    assertTrue(log.at(Level.ERROR).isEmpty());
    assertPasswordNotLogged();
  }

  /* A repository without a password: no AUTH. */
  @Test
  public void noPassword() throws IOException {
    redis = new FakeRedis(null);
    var repository = repository(Optional.empty());
    repository.put("e2e.Main.sab", SAB);
    assertArrayEquals(SAB, repository.get("e2e.Main.sab").get());
    assertEquals(List.of("PING", "HSET", "HGET"), redis.commands);
  }

  /* Redis wants a password and the controller has none: fails at once, and says why. */
  @Test
  public void passwordMissing() throws IOException {
    redis = new FakeRedis(PASSWORD);
    var repository = repository(Optional.empty());
    var e = assertThrows(BundleLoadException.class, () -> repository.get("e2e.Main.sab"));
    assertTrue(e.getMessage(), e.getMessage().contains("wants a password"));
    assertTrue(e.getMessage(), e.getMessage().contains("NOAUTH"));
    /* No retries: the wait at start, then the operation. */
    assertEquals(2, redis.connections.get());
    assertEquals(2, redis.refused.get());
    assertEquals(List.of(), redis.commands);
    assertEquals(1, log.at(Level.ERROR).size());
  }

  /* Redis refuses the password: fails at once, without the password in the message or the log. */
  @Test
  public void wrongPassword() throws IOException {
    redis = new FakeRedis("another-" + PASSWORD);
    var repository = repository(Optional.of(PASSWORD));
    var e = assertThrows(BundleLoadException.class, () -> repository.put("e2e.Main.sab", SAB));
    assertTrue(e.getMessage(), e.getMessage().contains("refuses the controller's password"));
    assertTrue(e.getMessage(), e.getMessage().contains("WRONGPASS"));
    assertFalse(e.getMessage(), e.getMessage().contains(PASSWORD));
    assertEquals(2, redis.connections.get());
    assertEquals(null, redis.hget("apps", "e2e.Main.sab"));
    assertPasswordNotLogged();
  }

  /*
   * At start, the repository does not answer for a while (connections closed, then LOADING): the
   * first operation waits for it, logging at debug level only.
   */
  @Test
  public void waitsQuietlyAtStart() throws IOException {
    redis = new FakeRedis(PASSWORD);
    redis.dropConnections.set(5);
    redis.loadingReplies.set(3);
    var repository = repository(Optional.of(PASSWORD));
    repository.put("e2e.Main.sab", SAB);
    assertArrayEquals(SAB, redis.hget("apps", "e2e.Main.sab"));
    assertEquals(8, log.at(Level.DEBUG).size());
    assertTrue(log.at(Level.WARN).isEmpty());
    assertTrue(log.at(Level.ERROR).isEmpty());
    var info = log.at(Level.INFO);
    assertTrue(info.toString(), info.get(0).startsWith("The bundle repository 127.0.0.1:"));
    assertTrue(info.toString(), info.get(0).contains(" answers (after "));
    assertPasswordNotLogged();
  }

  /*
   * The repository does not answer within the wait at start: one warning, then the operation
   * retries as usual (and logs each failure), and fails. The next operation does not wait again.
   */
  @Test
  public void warnsAfterStartupWait() throws IOException {
    redis = new FakeRedis(PASSWORD);
    redis.dropConnections.set(Integer.MAX_VALUE);
    var repository = repository(Optional.of(PASSWORD), 3, Duration.ofMillis(200));
    var start = System.nanoTime();
    var e = assertThrows(BundleLoadException.class, () -> repository.get("e2e.Main.sab"));
    assertTrue(Duration.ofNanos(System.nanoTime() - start).toMillis() >= 200);
    assertTrue(e.getMessage(), e.getMessage().startsWith("cannot read the bundle repository"));
    var warnings = log.at(Level.WARN);
    assertEquals(1, warnings.size());
    assertTrue(warnings.get(0), warnings.get(0).contains(" does not answer after "));
    assertEquals(3, log.at(Level.ERROR).size());
    assertTrue(
        log.at(Level.ERROR).stream().allMatch(m -> m.startsWith("Jedis connection exception: ")));
    var connections = redis.connections.get();
    assertThrows(BundleLoadException.class, () -> repository.get("e2e.Main.sab"));
    assertEquals(connections + 3, redis.connections.get());
    assertEquals(1, log.at(Level.WARN).size());
    assertEquals(6, log.at(Level.ERROR).size());
  }

  /* After the start, a repository that loads its data (it restarted) is waited for too. */
  @Test
  public void retriesWhileLoading() throws IOException {
    redis = new FakeRedis(PASSWORD);
    var repository = repository(Optional.of(PASSWORD));
    repository.put("e2e.Main.sab", SAB);
    redis.loadingReplies.set(2);
    assertArrayEquals(SAB, repository.get("e2e.Main.sab").get());
    assertEquals(2, log.at(Level.WARN).size());
    assertTrue(log.at(Level.ERROR).isEmpty());
  }

  /*
   * TLS, as the chart sets it up: a CA, a server certificate for the names given, Redis on its TLS
   * port only. The repository's client trusts the CA of its file.
   */
  private TestCertificates.Ca ca;
  private TestCertificates.Server served;

  private SSLContext tlsServer(String... names) throws Exception {
    ca = TestCertificates.ca("test CA");
    served = TestCertificates.server(ca, names);
    var cert = folder.getRoot().toPath().resolve("tls.crt");
    var key = folder.getRoot().toPath().resolve("tls.key");
    served.write(cert, key);
    return ClusterTls.server(cert, key, Duration.ZERO);
  }

  private Path caFile(TestCertificates.Ca ca) throws Exception {
    return ca.write(folder.newFile().toPath());
  }

  private RedisBundleRepository tlsRepository(String host, Path ca) {
    return new RedisBundleRepository(
        host,
        redis.port(),
        Optional.of(PASSWORD),
        Optional.of(ClusterTls.client(ca, Duration.ZERO)),
        3,
        Duration.ofMillis(10),
        Duration.ofSeconds(10),
        Duration.ofMillis(10));
  }

  /* Over TLS, with the CA of the repository's certificate and its name: as without TLS. */
  @Test
  public void tls() throws Exception {
    redis = new FakeRedis(PASSWORD, tlsServer("localhost", "streams-api.test"));
    var repository = tlsRepository("localhost", caFile(ca));
    repository.put("e2e.Main.sab", SAB);
    assertArrayEquals(SAB, repository.get("e2e.Main.sab").get());
    assertEquals(List.of("AUTH", "PING", "AUTH", "HSET", "AUTH", "HGET"), redis.commands);
    assertTrue(log.at(Level.ERROR).isEmpty());
    assertTrue(log.at(Level.WARN).isEmpty());
    assertPasswordNotLogged();
  }

  /*
   * A certificate of another CA, or one without the name dialed: the repository is not trusted.
   * No password is sent, no command; the first operation fails at once, with an error that says
   * why (no retries, no Jedis connection exception).
   */
  private void assertNotTrusted(RedisBundleRepository repository) {
    var e = assertThrows(BundleLoadException.class, () -> repository.get("e2e.Main.sab"));
    assertTrue(e.getMessage(), e.getMessage().contains(" fails TLS ("));
    assertTrue(e.getMessage(), e.getMessage().contains(ClusterTls.CA_FILE_ENV));
    assertTrue(redis.commands.isEmpty());
    /* The wait at start, then the operation: once each. */
    assertEquals(2, redis.connections.get());
    assertEquals(1, log.at(Level.ERROR).size());
    assertTrue(log.at(Level.ERROR).get(0).contains(" fails TLS ("));
    assertTrue(log.at(Level.WARN).isEmpty());
    assertPasswordNotLogged();
  }

  @Test
  public void tlsOtherCa() throws Exception {
    redis = new FakeRedis(PASSWORD, tlsServer("localhost"));
    assertNotTrusted(tlsRepository("localhost", caFile(TestCertificates.ca("other CA"))));
  }

  @Test
  public void tlsNameOutsideTheCertificate() throws Exception {
    redis = new FakeRedis(PASSWORD, tlsServer("streams-api.test"));
    assertNotTrusted(tlsRepository("localhost", caFile(ca)));
  }

  /* A client without TLS gets nothing from the repository: no command is run. */
  @Test
  public void tlsRefusesPlainClients() throws Exception {
    redis = new FakeRedis(PASSWORD, tlsServer("localhost"));
    var repository =
        new RedisBundleRepository(
            "localhost",
            redis.port(),
            Optional.of(PASSWORD),
            Optional.empty(),
            2,
            Duration.ofMillis(10),
            Duration.ofMillis(100),
            Duration.ofMillis(10));
    assertThrows(BundleLoadException.class, () -> repository.put("intruder.sab", SAB));
    assertTrue(redis.commands.isEmpty());
    assertEquals(null, redis.hget("apps", "intruder.sab"));
  }

  /* A repository without TLS: the client does not fall back to plain Redis. */
  @Test
  public void tlsClientRefusesPlainRepository() throws Exception {
    redis = new FakeRedis(PASSWORD);
    tlsServer("localhost");
    var repository =
        new RedisBundleRepository(
            "localhost",
            redis.port(),
            Optional.of(PASSWORD),
            Optional.of(ClusterTls.client(caFile(ca), Duration.ZERO)),
            2,
            Duration.ofMillis(10),
            Duration.ofMillis(100),
            Duration.ofMillis(10));
    assertThrows(BundleLoadException.class, () -> repository.put("e2e.Main.sab", SAB));
    assertTrue(redis.commands.isEmpty());
    assertPasswordNotLogged();
  }

  /*
   * A renewal: the controller sees whether the repository serves the certificate of the files, and
   * has it read its files again (CONFIG SET of its own tls-cert-file).
   */
  @Test
  public void reloadTls() throws Exception {
    redis = new FakeRedis(PASSWORD, tlsServer("localhost"));
    redis.tlsCertFile = "/etc/streams/tls/tls.crt";
    var repository = tlsRepository("localhost", caFile(ca));
    assertTrue(repository.serves(served.certificate));
    assertFalse(repository.serves(TestCertificates.server(ca, "localhost").certificate));
    repository.reloadTls();
    assertEquals(List.of("/etc/streams/tls/tls.crt"), redis.configSets);
  }

  /*
   * A CA's rotation: the clients trust the new CA only while the repository still serves the
   * certificate of the old one. The controller still reads that certificate, and has the
   * repository read its files again, over the loopback interface of the pod, whatever CA it trusts
   * (else the repository would serve a certificate that no client trusts until a restart).
   */
  @Test
  public void reloadOverLoopbackWhateverTheCa() throws Exception {
    redis = new FakeRedis(PASSWORD, tlsServer("localhost"));
    redis.tlsCertFile = "/etc/streams/tls/tls.crt";
    var repository = tlsRepository("localhost", caFile(TestCertificates.ca("new CA")));
    assertEquals(served.certificate, repository.served());
    repository.reloadTls();
    assertEquals(List.of("/etc/streams/tls/tls.crt"), redis.configSets);
    /* The operations, through the service's name, trust the clients' CA only. */
    assertThrows(BundleLoadException.class, () -> repository.get("e2e.Main.sab"));
  }
}
