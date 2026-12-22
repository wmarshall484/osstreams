/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.bundle;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** A bundle repository in memory, in place of Redis. */
public class MemoryBundleRepository implements IBundleRepository {

  public final Map<String, byte[]> bundles = new ConcurrentHashMap<>();
  public final Map<String, String> sources = new ConcurrentHashMap<>();
  public final AtomicInteger puts = new AtomicInteger();

  @Override
  public Optional<byte[]> get(String name) {
    return Optional.ofNullable(bundles.get(name));
  }

  @Override
  public void put(String name, byte[] content) {
    puts.incrementAndGet();
    bundles.put(name, content);
  }

  @Override
  public Optional<String> getSource(String name) {
    return Optional.ofNullable(sources.get(name));
  }

  @Override
  public void putSource(String name, String source) {
    sources.put(name, source);
  }
}
