/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.tls;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BiPredicate;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * What is made from files of a mounted secret (a key manager from a certificate and its key, a
 * trust manager from CA certificates), made again when their content changes: the kubelet updates
 * the files of a secret volume when the secret changes (a renewal), all at once. The files are read
 * again at most every {@code interval} nanoseconds, when the value is asked for; while their new
 * content is invalid (a certificate and a key that do not match yet, say), the last valid value
 * stays and a warning is logged once.
 *
 * <p>A new value can be held back: when {@code hold} says so of the current and the new value (a
 * certificate of another CA), the new one is taken only {@code holdNanos} after its files were
 * first seen, so that the clients learn the new CA first (see {@link ClusterTls}).
 *
 * <p>Each value has a generation, which a {@link Snapshot} carries: users that read the value in
 * several calls (a key manager: the alias, then the chain and the key) keep to one generation.
 *
 * @param <T> what the files make
 */
final class TlsFiles<T> {

  private static final Logger LOGGER = LoggerFactory.getLogger(TlsFiles.class);

  /** Makes the value from the files' contents, in the order of the files. */
  interface Maker<T> {
    T make(List<byte[]> contents) throws Exception;
  }

  /** A value and its generation. */
  static final class Snapshot<T> {
    final long generation;
    final T value;

    Snapshot(long generation, T value) {
      this.generation = generation;
      this.value = value;
    }
  }

  private final List<Path> files;
  private final Maker<T> maker;
  private final long interval;
  private final Function<T, String> describe;
  private final BiPredicate<T, T> hold;
  private final long holdNanos;

  private List<byte[]> contents;
  private Snapshot<T> current;
  private long checked;
  private String failure;
  /* New contents held back, and since when. */
  private List<byte[]> pending;
  private long pendingSince;

  /**
   * Reads the files and makes the value.
   *
   * @throws IllegalArgumentException if a file cannot be read, or the value cannot be made: the
   *     message says why, with the files' names
   */
  TlsFiles(List<Path> files, Maker<T> maker, long interval, Function<T, String> describe) {
    this(files, maker, interval, describe, (a, b) -> false, 0);
  }

  TlsFiles(
      List<Path> files,
      Maker<T> maker,
      long interval,
      Function<T, String> describe,
      BiPredicate<T, T> hold,
      long holdNanos) {
    this.files = List.copyOf(files);
    this.maker = maker;
    this.interval = interval;
    this.describe = describe;
    this.hold = hold;
    this.holdNanos = holdNanos;
    try {
      this.contents = read();
      this.current = new Snapshot<>(0, maker.make(contents));
    } catch (Exception e) {
      throw new IllegalArgumentException(files + ": " + message(e), e);
    }
    this.checked = System.nanoTime();
  }

  private static String message(Exception e) {
    return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
  }

  private List<byte[]> read() throws IOException {
    var result = new ArrayList<byte[]>(files.size());
    for (var file : files) {
      result.add(Files.readAllBytes(file));
    }
    return result;
  }

  private static boolean same(List<byte[]> a, List<byte[]> b) {
    if (a == null || b == null || a.size() != b.size()) {
      return false;
    }
    for (int i = 0; i < a.size(); i += 1) {
      if (!Arrays.equals(a.get(i), b.get(i))) {
        return false;
      }
    }
    return true;
  }

  /** The value, made again first if the files changed and it is time to look. */
  T get() {
    return snapshot().value;
  }

  /** The value and its generation, made again first if the files changed and it is time to look. */
  synchronized Snapshot<T> snapshot() {
    var now = System.nanoTime();
    if (now - checked >= interval) {
      checked = now;
      reload();
    }
    return current;
  }

  /**
   * Reads the files now, and makes the value again if they changed (and are not held back).
   *
   * @return true if the value changed
   */
  synchronized boolean reload() {
    List<byte[]> latest;
    try {
      latest = read();
    } catch (IOException e) {
      warnOnce("cannot read " + files + ": " + message(e));
      return false;
    }
    if (same(latest, contents)) {
      pending = null;
      return false;
    }
    T value;
    try {
      value = maker.make(latest);
    } catch (Exception e) {
      warnOnce(files + " changed, and are not valid: " + message(e) + "; the last valid ones stay");
      return false;
    }
    var now = System.nanoTime();
    if (hold.test(current.value, value)) {
      if (!same(latest, pending)) {
        pending = latest;
        pendingSince = now;
        LOGGER.info(
            "{} changed to {}, of another CA: taken in {} s, once the clients trust it",
            files,
            describe.apply(value),
            TimeUnit.NANOSECONDS.toSeconds(holdNanos));
      }
      if (now - pendingSince < holdNanos) {
        return false;
      }
    }
    contents = latest;
    pending = null;
    current = new Snapshot<>(current.generation + 1, value);
    failure = null;
    LOGGER.info("Reloaded {}: {}", files, describe.apply(value));
    return true;
  }

  private void warnOnce(String message) {
    if (!message.equals(failure)) {
      failure = message;
      LOGGER.warn("{}", message);
    }
  }
}
