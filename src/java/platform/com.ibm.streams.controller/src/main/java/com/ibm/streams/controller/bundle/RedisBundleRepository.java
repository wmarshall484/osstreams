/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.bundle;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.function.Function;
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
 * <p>Every connection authenticates with the repository's password, if there is one. The first
 * operation waits for the repository, quietly, for at most a minute: the controller starts before
 * the repository container of its pod answers through the service. After that, an operation retries
 * for 30 seconds while Redis cannot be reached (or is loading its data), and fails at once if Redis
 * refuses the password.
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

  private final String host;
  private final int port;
  private final String password;
  private final int attempts;
  private final Duration retryDelay;
  private final Duration startupWait;
  private final Duration startupInterval;
  private boolean started;

  /**
   * @param namespace the controller's namespace
   * @param password the repository's password; empty if it has none
   */
  public RedisBundleRepository(String namespace, Optional<String> password) {
    this(
        "streams-api." + namespace,
        PORT,
        password,
        ATTEMPTS,
        RETRY_DELAY,
        STARTUP_WAIT,
        STARTUP_INTERVAL);
  }

  RedisBundleRepository(
      String host,
      int port,
      Optional<String> password,
      int attempts,
      Duration retryDelay,
      Duration startupWait,
      Duration startupInterval) {
    this.host = host;
    this.port = port;
    this.password = password.filter(p -> !p.isEmpty()).orElse(null);
    this.attempts = attempts;
    this.retryDelay = retryDelay;
    this.startupWait = startupWait;
    this.startupInterval = startupInterval;
  }

  private String where() {
    return host + ":" + port;
  }

  /* A connection: it authenticates, if there is a password, when it connects. */
  private Jedis connect() {
    var info = new JedisShardInfo(host, port);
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
      } catch (AuthenticationException e) {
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
}
