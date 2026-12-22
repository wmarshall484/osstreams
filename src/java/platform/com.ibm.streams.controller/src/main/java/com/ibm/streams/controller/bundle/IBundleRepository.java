/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.bundle;

import java.util.Optional;

/**
 * The bundle repository the processing elements fetch bundles from (the Redis hash {@code apps} of
 * the controller's pod), and where each bundle came from.
 */
public interface IBundleRepository {

  /** The bundle stored under that name. */
  Optional<byte[]> get(String name);

  /** Stores the bundle under that name; throws BundleLoadException if that fails. */
  void put(String name, byte[] content);

  /** What the controller recorded about where the bundle of that name came from. */
  Optional<String> getSource(String name);

  /** Records where the bundle of that name came from; throws BundleLoadException on failure. */
  void putSource(String name, String source);
}
