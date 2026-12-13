/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.k8s.pods.pes;

import java.time.Duration;
import lombok.Getter;

/*
 * When a PE whose launches keep failing is launched again: the kubelet's CrashLoopBackOff for a
 * container. The first failure after a launch that ran well is launched again at once; each failure
 * in a row after it doubles the delay, from INITIAL_DELAY up to MAX_DELAY; a launch that ran for
 * RESET_AFTER (or longer) ends the series, and its failure counts as the first again.
 *
 * The defaults are the kubelet's: launched again at once, then after 10 s, 20 s, 40 s... at most 5
 * minutes, reset after 10 minutes of running. A launch costs more than a container restart (a new
 * pod, the bundle fetched and unpacked, a reset of its consistent regions), so retrying more often
 * would gain little: the delays bound the load on the API server and the reset attempts of a
 * consistent region (5 attempts without a checkpoint take about 3 minutes instead of seconds).
 */
public final class RelaunchBackoff {

  public static final Duration INITIAL_DELAY = Duration.ofSeconds(10);
  public static final Duration MAX_DELAY = Duration.ofMinutes(5);
  public static final Duration RESET_AFTER = Duration.ofMinutes(10);

  public static final RelaunchBackoff DEFAULT =
      new RelaunchBackoff(INITIAL_DELAY, MAX_DELAY, RESET_AFTER);

  /*
   * How often the relauncher looks for PEs to launch again: a tenth of the initial delay, between
   * 100 ms and 1 s.
   */
  private static final Duration MIN_TICK = Duration.ofMillis(100);
  private static final Duration MAX_TICK = Duration.ofSeconds(1);

  @Getter private final Duration initialDelay;
  @Getter private final Duration maxDelay;
  @Getter private final Duration resetAfter;

  public RelaunchBackoff(Duration initialDelay, Duration maxDelay, Duration resetAfter) {
    if (initialDelay.isNegative()
        || initialDelay.isZero()
        || maxDelay.compareTo(initialDelay) < 0
        || resetAfter.isNegative()
        || resetAfter.isZero()) {
      throw new IllegalArgumentException(
          "Invalid relaunch backoff: initial delay "
              + initialDelay
              + ", maximum "
              + maxDelay
              + ", reset after "
              + resetAfter);
    }
    this.initialDelay = initialDelay;
    this.maxDelay = maxDelay;
    this.resetAfter = resetAfter;
  }

  /*
   * The failures in a row once a launch that ran for the given time fails, after the given number
   * of failures in a row before it.
   */
  public int failures(int previous, Duration ran) {
    if (ran.compareTo(resetAfter) >= 0 || previous < 0) {
      return 1;
    }
    return previous == Integer.MAX_VALUE ? previous : previous + 1;
  }

  /*
   * How long to wait before the PE is launched again after this many failures in a row: none after
   * the first, then the initial delay, doubled for each failure after the second, at most the
   * maximum.
   */
  public Duration delay(int failures) {
    if (failures <= 1) {
      return Duration.ZERO;
    }
    var delay = initialDelay;
    for (int i = 2; i < failures && delay.compareTo(maxDelay) < 0; i++) {
      delay = delay.multipliedBy(2);
    }
    return delay.compareTo(maxDelay) < 0 ? delay : maxDelay;
  }

  public Duration getTick() {
    var tick = initialDelay.dividedBy(10);
    if (tick.compareTo(MIN_TICK) < 0) {
      return MIN_TICK;
    }
    return tick.compareTo(MAX_TICK) > 0 ? MAX_TICK : tick;
  }

  private static String seconds(Duration d) {
    return d.toMillis() % 1000 == 0 ? d.toSeconds() + " s" : d.toMillis() + " ms";
  }

  @Override
  public String toString() {
    return "at once after a failure, then after "
        + seconds(initialDelay)
        + ", doubled for each failure in a row up to "
        + seconds(maxDelay)
        + "; reset after "
        + seconds(resetAfter)
        + " of running";
  }
}
