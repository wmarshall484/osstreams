/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.bundle;

/**
 * A job's bundle cannot be loaded. The message says why, for the job's submission failure event.
 */
public class BundleLoadException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  public BundleLoadException(String message) {
    super(message);
  }

  public BundleLoadException(String message, Throwable cause) {
    super(message, cause);
  }
}
