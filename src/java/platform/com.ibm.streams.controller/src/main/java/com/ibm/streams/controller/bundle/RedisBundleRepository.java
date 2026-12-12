/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.bundle;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.exceptions.JedisConnectionException;

/**
 * The Redis bundle repository of a namespace, {@code streams-api.<namespace>:6379}: bundles in the
 * hash {@code apps} (what the processing elements read), and where the controller pulled them from
 * in the hash {@code apps:sources}. Retries for 30 seconds while Redis cannot be reached.
 */
public class RedisBundleRepository implements IBundleRepository {

  private static final Logger LOGGER = LoggerFactory.getLogger(RedisBundleRepository.class);
  private static final byte[] APPS = "apps".getBytes(StandardCharsets.UTF_8);
  private static final String SOURCES = "apps:sources";
  private static final int ATTEMPTS = 30;

  private final String host;

  public RedisBundleRepository(String namespace) {
    this.host = "streams-api." + namespace;
  }

  private <T> T withRedis(String what, Function<Jedis, T> action) {
    JedisConnectionException last = null;
    for (int i = 0; i < ATTEMPTS; i += 1) {
      try (var jedis = new Jedis(host)) {
        return action.apply(jedis);
      } catch (JedisConnectionException e) {
        LOGGER.error("Jedis connection exception: {}", e.getMessage());
        last = e;
      }
      try {
        Thread.sleep(1000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        break;
      }
    }
    throw new BundleLoadException(
        "cannot " + what + " the bundle repository " + host + ":6379", last);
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
