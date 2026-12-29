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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

/**
 * Window, key-independence and bounded-table behaviour of the shared limiter.
 *
 * @covers com.etendoerp.go.security.FixedWindowRateLimiter
 */
class FixedWindowRateLimiterTest {

  private static final long WINDOW_MS = 60_000L;
  private final AtomicLong clock = new AtomicLong(1_000_000L);

  private FixedWindowRateLimiter limiter(int limit, int maxKeys) {
    return new FixedWindowRateLimiter(limit, WINDOW_MS,
        maxKeys, clock::get);
  }

  @Test
  void theLimitPassesThenTheNextIsDroppedUntilTheWindowResets() {
    FixedWindowRateLimiter limiter = limiter(
        600, 100);
    for (int i = 0; i < 600; i++) {
      assertTrue(limiter.tryAcquire("k"), "event " + (i + 1));
    }
    assertFalse(limiter.tryAcquire("k"), "601st inside the window");

    clock.addAndGet(WINDOW_MS - 1);
    assertFalse(limiter.tryAcquire("k"), "still the same window");
    clock.addAndGet(1);
    assertTrue(limiter.tryAcquire("k"), "a new window starts");
  }

  @Test
  void keysAreIndependent() {
    FixedWindowRateLimiter limiter = limiter(1, 100);
    assertTrue(limiter.tryAcquire("a"));
    assertFalse(limiter.tryAcquire("a"));
    assertTrue(limiter.tryAcquire("b"));
  }

  @Test
  void atTheKeyCapExpiredWindowsAreEvictedAndLiveOnesKept() {
    FixedWindowRateLimiter limiter = limiter(2, 2);
    assertTrue(limiter.tryAcquire("old"));
    clock.addAndGet(30_000L);
    assertTrue(limiter.tryAcquire("live")); // live: count 1
    clock.addAndGet(30_000L); // "old" has expired, "live" has not

    assertTrue(limiter.tryAcquire("new"));

    assertEquals(2, limiter.size(), "only the expired window was evicted");
    assertTrue(limiter.tryAcquire("live")); // count 2: its window survived
    assertFalse(limiter.tryAcquire("live"), "the live window kept its count");
  }

  @Test
  void atTheKeyCapWithEveryWindowLiveTheMapIsCleared() {
    FixedWindowRateLimiter limiter = limiter(1, 2);
    assertTrue(limiter.tryAcquire("a"));
    assertTrue(limiter.tryAcquire("b"));
    assertFalse(limiter.tryAcquire("a"));

    assertTrue(limiter.tryAcquire("c"));

    assertEquals(1, limiter.size(), "cleared, then only the new key");
    assertTrue(limiter.tryAcquire("a"), "a starts over after the clear");
  }

  @Test
  void anExistingKeyAtTheCapDoesNotEvict() {
    FixedWindowRateLimiter limiter = limiter(5, 2);
    limiter.tryAcquire("a");
    limiter.tryAcquire("b");
    clock.addAndGet(WINDOW_MS);
    assertTrue(limiter.tryAcquire("a"));
    assertEquals(2, limiter.size());
  }

  @Test
  void windowSecondsIsTheWindowInWholeSecondsAndAtLeastOne() {
    assertEquals(60L, limiter(1, 1).windowSeconds());
    assertEquals(1L, new FixedWindowRateLimiter(1, 10L, 1, clock::get).windowSeconds());
  }
}
