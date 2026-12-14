/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.tls;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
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
 * @param <T> what the files make
 */
final class TlsFiles<T> {

  private static final Logger LOGGER = LoggerFactory.getLogger(TlsFiles.class);

  /** Makes the value from the files' contents, in the order of the files. */
  interface Maker<T> {
    T make(List<byte[]> contents) throws Exception;
  }

  private final List<Path> files;
  private final Maker<T> maker;
  private final long interval;
  private final Function<T, String> describe;

  private List<byte[]> contents;
  private T value;
  private long checked;
  private String failure;

  /**
   * Reads the files and makes the value.
   *
   * @throws IllegalArgumentException if a file cannot be read, or the value cannot be made: the
   *     message says why, with the files' names
   */
  TlsFiles(List<Path> files, Maker<T> maker, long interval, Function<T, String> describe) {
    this.files = List.copyOf(files);
    this.maker = maker;
    this.interval = interval;
    this.describe = describe;
    try {
      this.contents = read();
      this.value = maker.make(contents);
    } catch (Exception e) {
      throw new IllegalArgumentException(files + ": " + message(e), e);
    }
    this.checked = System.nanoTime();
  }

  private static String message(Exception e) {
    return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
  }

  private List<byte[]> read() throws IOException {
    var result = new java.util.ArrayList<byte[]>(files.size());
    for (var file : files) {
      result.add(Files.readAllBytes(file));
    }
    return result;
  }

  private static boolean same(List<byte[]> a, List<byte[]> b) {
    if (a.size() != b.size()) {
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
  synchronized T get() {
    var now = System.nanoTime();
    if (now - checked >= interval) {
      checked = now;
      reload();
    }
    return value;
  }

  /**
   * Reads the files now, and makes the value again if they changed.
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
      return false;
    }
    try {
      value = maker.make(latest);
    } catch (Exception e) {
      warnOnce(files + " changed, and are not valid: " + message(e) + "; the last valid ones stay");
      return false;
    }
    contents = latest;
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
