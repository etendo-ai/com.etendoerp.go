/*
 * *************************************************************************
 * The contents of this file are subject to the Etendo License
 * (the "License"), you may not use this file except in compliance with
 * the License.
 * You may obtain a copy of the License at
 * https://github.com/etendosoftware/etendo_core/blob/main/legal/Etendo_license.txt
 * Software distributed under the License is distributed on an
 * "AS IS" basis, WITHOUT WARRANTY OF ANY KIND, either express or
 * implied. See the License for the specific language governing rights
 * and limitations under the License.
 * All portions are Copyright (C) 2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */

package com.etendoerp.go.security;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Fixed-window counter per key, in memory and per instance. Deliberately simple: it only has to
 * stop one runaway client from flooding a table or an endpoint, not to be exact across a cluster.
 *
 * <p>follow-up: Move auth endpoint rate limits to shared state if Etendo GO runs multi-node
 */
public final class FixedWindowRateLimiter {
  private final int limit;
  private final long windowMs;
  private final int maxKeys;
  private final LongSupplier clock;
  private final Map<String, Window> windows = new ConcurrentHashMap<>();

  /**
   * Creates a limiter that allows {@code limit} calls per key in each fixed window.
   *
   * @param limit calls allowed per key and window
   * @param windowMs window length in milliseconds
   * @param maxKeys keys tracked before the table is evicted
   * @param clock millisecond time source
   */
  public FixedWindowRateLimiter(int limit, long windowMs, int maxKeys, LongSupplier clock) {
    this.limit = limit;
    this.windowMs = windowMs;
    this.maxKeys = maxKeys;
    this.clock = clock;
  }

  /**
   * Registers one call for the key.
   *
   * @param key the bucket to charge
   * @return true when the call is within the limit for the current window
   */
  public boolean tryAcquire(String key) {
    long now = clock.getAsLong();
    if (windows.size() >= maxKeys && !windows.containsKey(key)) {
      evict(now);
    }
    Window window = windows.compute(key, (k, current) ->
        current == null || now - current.start >= windowMs ? new Window(now) : current);
    return window.count.incrementAndGet() <= limit;
  }

  /**
   * The window length, for a {@code Retry-After} header.
   *
   * @return the window length in whole seconds, at least 1
   */
  public long windowSeconds() {
    return Math.max(1L, windowMs / 1000L);
  }

  /**
   * Drop the expired windows; when every key is still live, start over. Clearing lets the burst
   * through for one window — the cheaper failure than growing without bound.
   */
  private void evict(long now) {
    windows.values().removeIf(w -> now - w.start >= windowMs);
    if (windows.size() >= maxKeys) {
      windows.clear();
    }
  }

  /**
   * Number of keys currently tracked.
   *
   * @return the number of keys currently tracked
   */
  public int size() {
    return windows.size();
  }

  private static final class Window {
    private final long start;
    private final AtomicLong count = new AtomicLong();

    private Window(long start) {
      this.start = start;
    }
  }
}
