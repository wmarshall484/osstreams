/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.instance.rest;

import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;

/**
 * The log of the requests a filter of the REST APIs refuses: each at debug level ({@code Refused
 * <method> <path>: <why>}), and at most one warning a minute that sums them up. Neither shows a
 * presented token: the reasons never quote one, and the raw path is percent-encoded (no line
 * breaks) and cut at {@link #MAX_PATH_LENGTH} characters.
 */
final class Refusals {

  private static final long WARNING_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1);
  static final int MAX_PATH_LENGTH = 200;

  private final Logger logger;
  private final String what;

  /* Refusals since the last warning, and when that was; guarded by this. */
  private long refused;
  private long lastWarning;
  private boolean warned;

  /**
   * @param logger the filter's logger
   * @param what what the warning says of the refused requests, e.g. "without the API token"
   */
  Refusals(Logger logger, String what) {
    this.logger = logger;
    this.what = what;
  }

  static String path(String rawPath) {
    if (rawPath == null) {
      return "";
    }
    return rawPath.length() > MAX_PATH_LENGTH
        ? rawPath.substring(0, MAX_PATH_LENGTH) + "..."
        : rawPath;
  }

  void record(String method, String rawPath, String reason) {
    var path = path(rawPath);
    logger.debug("Refused {} {}: {}", method, path, reason);
    long count;
    synchronized (this) {
      refused += 1;
      var now = System.nanoTime();
      if (warned && now - lastWarning < WARNING_INTERVAL_NANOS) {
        return;
      }
      count = refused;
      refused = 0;
      lastWarning = now;
      warned = true;
    }
    logger.warn(
        "Refused {} request(s) {} (the last: {} {}, {}); at most one such warning a minute, each"
            + " refusal at debug level",
        count,
        what,
        method,
        path,
        reason);
  }
}
