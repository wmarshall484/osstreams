/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.bundle.oci;

import java.util.Optional;

/**
 * What a job that has no pin (an earlier controller submitted it) is pinned to: a pin, given
 * positive evidence that it is the bundle the job's PEs run, or else why the job is not pinned.
 */
public final class PinResolution {

  /**
   * Whether the content of a bundle is the one the job's PEs run: empty if it is, else why not
   * (e.g. its build ID is not the one of the PEs' AADLs).
   */
  @FunctionalInterface
  public interface Evidence {
    Optional<String> mismatch(byte[] content);
  }

  private final BundlePin pin;
  private final String reason;

  private PinResolution(BundlePin pin, String reason) {
    this.pin = pin;
    this.reason = reason;
  }

  public static PinResolution pinned(BundlePin pin) {
    return new PinResolution(pin, null);
  }

  public static PinResolution notPinned(String reason) {
    return new PinResolution(null, reason);
  }

  public Optional<BundlePin> pin() {
    return Optional.ofNullable(pin);
  }

  /** Why the job is not pinned, if it is not. */
  public String reason() {
    return reason;
  }
}
