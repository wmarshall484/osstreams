/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.bundle;

import com.ibm.streams.controller.tls.ClusterTls;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Optional;
import java.util.function.Function;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisShardInfo;
import redis.clients.jedis.exceptions.JedisConnectionException;
import redis.clients.jedis.exceptions.JedisDataException;

/**
 * The Redis bundle repository of a namespace, {@code streams-api.<namespace>:6379}: bundles in the
 * hash {@code apps} (what the processing elements read), and where the controller pulled them from
 * in the hash {@code apps:sources}.
 *
 * <p>Every connection authenticates with the repository's password, if there is one, over TLS when
 * there is a CA ({@link ClusterTls#CA_FILE_ENV}): the repository's certificate must chain to it and
 * name the host dialed, {@code streams-api.<namespace>}. The first operation waits for the
 * repository, quietly, for at most a minute: the controller starts before the repository container
 * of its pod answers through the service. After that, an operation retries for 30 seconds while
 * Redis cannot be reached (or is loading its data), and fails at once if Redis refuses the
 * password, or TLS refuses Redis.
 */
public class RedisBundleRepository implements IBundleRepository {

  private static final Logger LOGGER = LoggerFactory.getLogger(RedisBundleRepository.class);
  private static final byte[] APPS = "apps".getBytes(StandardCharsets.UTF_8);
  private static final String SOURCES = "apps:sources";

  public static final int PORT = 6379;
  private static final int ATTEMPTS = 30;
  private static final Duration RETRY_DELAY = Duration.ofSeconds(1);
  private static final Duration STARTUP_WAIT = Duration.ofSeconds(60);
  private static final Duration STARTUP_INTERVAL = Duration.ofMillis(500);

  /** Redis refuses the password, or wants one: trying again does not help. */
  static final class AuthenticationException extends BundleLoadException {

    private static final long serialVersionUID = 1L;

    AuthenticationException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /**
   * The repository's certificate is not trusted, or it does not speak TLS: trying again does not
   * help.
   */
  static final class TlsException extends BundleLoadException {

    private static final long serialVersionUID = 1L;

    TlsException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  private final String host;
  private final int port;
  private final String password;
  private final SSLSocketFactory tls;
  /*
   * The repository of the controller's own pod, over its loopback interface (the containers of a
   * pod share it, and no other pod reaches it), with TLS that trusts any certificate: to read the
   * certificate the repository serves and have it read its files again, whatever CA the clients
   * trust (a CA's rotation must never leave it serving a certificate that they no longer trust).
   */
  private final int loopbackPort;
  private final SSLSocketFactory loopbackTls;
  private final int attempts;
  private final Duration retryDelay;
  private final Duration startupWait;
  private final Duration startupInterval;
  private boolean started;

  /**
   * @param namespace the controller's namespace
   * @param password the repository's password; empty if it has none
   * @param tls the TLS context of the connections, which trusts the CA of the repository's
   *     certificate; empty: no TLS
   */
  public RedisBundleRepository(
      String namespace, Optional<String> password, Optional<SSLContext> tls) {
    this(
        "streams-api." + namespace,
        PORT,
        PORT,
        password,
        tls,
        ATTEMPTS,
        RETRY_DELAY,
        STARTUP_WAIT,
        STARTUP_INTERVAL);
  }

  RedisBundleRepository(
      String host,
      int port,
      Optional<String> password,
      Optional<SSLContext> tls,
      int attempts,
      Duration retryDelay,
      Duration startupWait,
      Duration startupInterval) {
    this(host, port, port, password, tls, attempts, retryDelay, startupWait, startupInterval);
  }

  RedisBundleRepository(
      String host,
      int port,
      int loopbackPort,
      Optional<String> password,
      Optional<SSLContext> tls,
      int attempts,
      Duration retryDelay,
      Duration startupWait,
      Duration startupInterval) {
    this.host = host;
    this.port = port;
    this.loopbackPort = loopbackPort;
    this.password = password.filter(p -> !p.isEmpty()).orElse(null);
    this.tls = tls.map(ClusterTls::socketFactory).orElse(null);
    this.loopbackTls = tls.isPresent() ? ClusterTls.loopbackSocketFactory() : null;
    this.attempts = attempts;
    this.retryDelay = retryDelay;
    this.startupWait = startupWait;
    this.startupInterval = startupInterval;
  }

  private String where() {
    return host + ":" + port;
  }

  /*
   * A connection: TLS, if there is a CA, with a handshake that checks the repository's certificate
   * as the connection opens; then it authenticates, if there is a password.
   */
  private Jedis connect() {
    var info =
        tls == null
            ? new JedisShardInfo(host, port)
            : new JedisShardInfo(host, port, true, tls, null, null);
    info.setPassword(password);
    return new Jedis(info);
  }

  /*
   * Error replies that mean the password is missing or wrong: NOAUTH (none sent), WRONGPASS and
   * "invalid password" (wrong), and the reply of a Redis without a password to AUTH.
   */
  private static boolean isAuthenticationError(JedisDataException e) {
    var m = e.getMessage() == null ? "" : e.getMessage();
    return m.startsWith("NOAUTH")
        || m.startsWith("WRONGPASS")
        || m.startsWith("ERR invalid password")
        || m.startsWith("ERR AUTH")
        || m.startsWith("ERR Client sent AUTH");
  }

  /* Redis is loading its data (the append-only file of a persistent repository) and answers so. */
  private static boolean isLoading(JedisDataException e) {
    return e.getMessage() != null && e.getMessage().startsWith("LOADING");
  }

  private AuthenticationException authenticationFailure(JedisDataException e) {
    return new AuthenticationException(
        "the bundle repository "
            + where()
            + (password == null
                ? " wants a password, and the controller has none"
                : " refuses the controller's password")
            + " ("
            + e.getMessage()
            + "): STREAMS_REPOSITORY_PASSWORD must be the password of the repository's secret",
        e);
  }

  private TlsException tlsFailure(JedisConnectionException e) {
    return new TlsException(
        "the bundle repository "
            + where()
            + " fails TLS ("
            + ClusterTls.verificationFailure(e)
            + "): its certificate must chain to the CA of "
            + ClusterTls.CA_FILE_ENV
            + " and name "
            + host,
        e);
  }

  /*
   * Runs the action on an authenticated connection; a failure to connect, or to authenticate, or a
   * LOADING reply, throws. Other error replies too.
   */
  private <T> T once(Function<Jedis, T> action) {
    try (var jedis = connect()) {
      return action.apply(jedis);
    } catch (JedisDataException e) {
      if (isAuthenticationError(e)) {
        throw authenticationFailure(e);
      }
      throw e;
    } catch (JedisConnectionException e) {
      if (tls != null && ClusterTls.isVerificationFailure(e)) {
        throw tlsFailure(e);
      }
      throw e;
    }
  }

  /*
   * Before the first operation: wait until the repository answers PING, for at most startupWait,
   * logging the failed attempts at debug level only, and warn if it does not. A refused password
   * ends the wait, which then fails at once. Once only: later operations retry, and log, as usual.
   */
  private synchronized void awaitStartup() {
    if (started) {
      return;
    }
    started = true;
    var start = System.nanoTime();
    var deadline = start + startupWait.toNanos();
    String last = null;
    for (int attempt = 1; ; attempt += 1) {
      try {
        once(Jedis::ping);
        var ms = Duration.ofNanos(System.nanoTime() - start).toMillis();
        LOGGER.info("The bundle repository {} answers (after {} ms)", where(), ms);
        return;
      } catch (AuthenticationException | TlsException e) {
        LOGGER.error("{}", e.getMessage());
        return;
      } catch (JedisConnectionException | JedisDataException e) {
        last = e.getMessage();
        LOGGER.debug("The bundle repository {} does not answer yet: {}", where(), last);
      }
      if (System.nanoTime() - deadline >= 0) {
        LOGGER.warn(
            "The bundle repository {} does not answer after {} s ({} attempts; the last: {})",
            where(),
            startupWait.toSeconds(),
            attempt,
            last);
        return;
      }
      try {
        Thread.sleep(startupInterval.toMillis());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  private <T> T withRedis(String what, Function<Jedis, T> action) {
    awaitStartup();
    RuntimeException last = null;
    for (int i = 0; i < attempts; i += 1) {
      try {
        return once(action);
      } catch (JedisConnectionException e) {
        LOGGER.error("Jedis connection exception: {}", e.getMessage());
        last = e;
      } catch (JedisDataException e) {
        if (!isLoading(e)) {
          throw e;
        }
        LOGGER.warn("The bundle repository {} is loading its data", where());
        last = e;
      }
      try {
        Thread.sleep(retryDelay.toMillis());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        break;
      }
    }
    throw new BundleLoadException("cannot " + what + " the bundle repository " + where(), last);
  }

  private static byte[] bytes(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }

  @Override
  public Optional<byte[]> get(String name) {
    return withRedis("read", jedis -> Optional.ofNullable(jedis.hget(APPS, bytes(name))));
  }

  @Override
  public void put(String name, byte[] content) {
    var status = withRedis("write to", jedis -> jedis.hset(APPS, bytes(name), content));
    LOGGER.info(
        "Bundle {} has been {} in the repository", name, status == 0 ? "updated" : "stored");
  }

  @Override
  public Optional<String> getSource(String name) {
    return withRedis("read", jedis -> Optional.ofNullable(jedis.hget(SOURCES, name)));
  }

  @Override
  public void putSource(String name, String source) {
    withRedis("write to", jedis -> jedis.hset(SOURCES, name, source));
  }

  /* The repository of the controller's pod, over the loopback interface. */
  private Jedis connectLoopback() {
    if (loopbackTls == null) {
      throw new IllegalStateException("the bundle repository has no TLS");
    }
    var info = new JedisShardInfo(LOOPBACK, loopbackPort, true, loopbackTls, null, null);
    info.setPassword(password);
    return new Jedis(info);
  }

  private static final String LOOPBACK = "127.0.0.1";

  private <T> T onceLoopback(Function<Jedis, T> action) {
    try (var jedis = connectLoopback()) {
      return action.apply(jedis);
    } catch (JedisDataException e) {
      if (isAuthenticationError(e)) {
        throw authenticationFailure(e);
      }
      throw e;
    }
  }

  /**
   * The certificate that the repository of the controller's pod serves (the first of its chain),
   * read over the loopback interface: whatever its CA.
   *
   * @throws RuntimeException if the repository cannot be reached, or the connection is not TLS
   */
  public X509Certificate served() {
    return onceLoopback(
        jedis -> {
          jedis.ping();
          try {
            var session = ((SSLSocket) jedis.getClient().getSocket()).getSession();
            var served = session.getPeerCertificates();
            /*
             * A resumed session shows the certificate of its first handshake: the next check
             * shakes hands in full.
             */
            session.invalidate();
            if (served.length == 0 || !(served[0] instanceof X509Certificate)) {
              throw new IllegalStateException("no certificate");
            }
            return (X509Certificate) served[0];
          } catch (SSLPeerUnverifiedException | ClassCastException e) {
            throw new IllegalStateException("not a TLS connection: " + e.getMessage(), e);
          }
        });
  }

  /** True if the repository of the controller's pod serves this certificate. */
  public boolean serves(X509Certificate certificate) {
    return served().equals(certificate);
  }

  /**
   * Has the repository of the controller's pod read its certificate and key files again (they
   * changed: a renewal, a new CA), over the loopback interface. Redis reads them when it starts,
   * and again when their configuration is set, to the same files. If the new files are not valid (a
   * certificate and a key that do not match), Redis keeps the ones it has and refuses: this throws,
   * and the caller tries again later.
   *
   * @throws RuntimeException if the repository cannot be reached or refuses
   */
  public void reloadTls() {
    onceLoopback(
        jedis -> {
          var file = jedis.configGet("tls-cert-file");
          if (file.size() < 2 || file.get(1).isEmpty()) {
            throw new IllegalStateException("the bundle repository has no TLS certificate file");
          }
          return jedis.configSet("tls-cert-file", file.get(1));
        });
    LOGGER.info("The bundle repository {} read its TLS certificate again", where());
  }
}
