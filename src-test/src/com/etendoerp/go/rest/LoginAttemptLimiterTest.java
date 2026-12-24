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
package com.etendoerp.go.rest;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.Test;

import com.etendoerp.go.rest.LoginAttemptLimiter.Attempt;

/**
 * Behavior of the password sign-in throttling: per-account progressive locks, the per-IP ceiling,
 * atomic reservation under parallel requests and bounded memory.
 *
 * @covers com.etendoerp.go.rest.LoginAttemptLimiter
 */
public class LoginAttemptLimiterTest {

  private static final String ACCOUNT = "user@example.test";
  private static final String IP = "203.0.113.7";

  private final AtomicLong now = new AtomicLong(36_000_000L);
  private final LoginAttemptLimiter limiter = new LoginAttemptLimiter(new Clock() {
    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return Instant.ofEpochMilli(now.get());
    }
  });

  private Attempt fail(String account, String ip) {
    Attempt attempt = limiter.tryAcquire(account, ip);
    assertTrue("attempt must be allowed", attempt.isAllowed());
    limiter.recordFailure(attempt);
    return attempt;
  }

  private void failTimes(int times) {
    for (int i = 0; i < times; i++) {
      fail(ACCOUNT, IP + i); // distinct IPs: only the account limit is exercised
    }
  }

  private void advance(Duration d) {
    now.addAndGet(d.toMillis());
  }

  @Test
  public void fourFailuresLeaveTheAccountOpenAndTheFifthLocksItFor30Seconds() {
    failTimes(LoginAttemptLimiter.ACCOUNT_FREE_FAILURES - 1);
    Attempt fifth = limiter.tryAcquire(ACCOUNT, "198.51.100.1");
    assertTrue(fifth.isAllowed());
    assertTrue("the 5th failure starts the lock", limiter.recordFailure(fifth));
    assertEquals(30, fifth.getLockSeconds());

    Attempt locked = limiter.tryAcquire(ACCOUNT, "198.51.100.2");
    assertFalse(locked.isAllowed());
    assertEquals(LoginAttemptLimiter.SCOPE_ACCOUNT, locked.getScope());
    assertEquals(30, locked.getRetryAfterSeconds());
  }

  @Test
  public void aFailureAfterALockExpiresDoublesItUpToTheCap() {
    failTimes(LoginAttemptLimiter.ACCOUNT_FREE_FAILURES);
    long expected = 30;
    for (int level = 0; level < 8; level++) {
      advance(Duration.ofSeconds(expected).plusMillis(1));
      Attempt attempt = limiter.tryAcquire(ACCOUNT, "198.51.100." + level);
      assertTrue(attempt.isAllowed());
      assertTrue(limiter.recordFailure(attempt));
      expected = Math.min(expected * 2, LoginAttemptLimiter.ACCOUNT_MAX_LOCK.getSeconds());
      assertEquals(expected, attempt.getLockSeconds());
    }
    assertEquals(900, expected);
  }

  @Test
  public void successResetsTheAccountAndGivesTheIpSlotBack() {
    for (int i = 0; i < 100; i++) {
      Attempt attempt = limiter.tryAcquire("user" + i + "@example.test", IP);
      assertTrue("successes behind one NAT never block the IP", attempt.isAllowed());
      limiter.recordSuccess(attempt);
    }
    failTimes(LoginAttemptLimiter.ACCOUNT_FREE_FAILURES - 1);
    Attempt ok = limiter.tryAcquire(ACCOUNT, IP);
    limiter.recordSuccess(ok);
    for (int i = 0; i < LoginAttemptLimiter.ACCOUNT_FREE_FAILURES - 1; i++) {
      assertTrue("the counter restarted after the success", fail(ACCOUNT, "192.0.2." + i)
          .isAllowed());
    }
  }

  @Test
  public void twentyFailuresFromOneIpBlockItUntilTheWindowEnds() {
    for (int i = 0; i < LoginAttemptLimiter.IP_MAX_FAILURES; i++) {
      Attempt attempt = limiter.tryAcquire("victim" + i + "@example.test", IP);
      assertTrue(attempt.isAllowed());
      assertEquals(i == LoginAttemptLimiter.IP_MAX_FAILURES - 1, attempt.isIpCeilingReached());
      limiter.recordFailure(attempt);
    }
    Attempt blocked = limiter.tryAcquire("fresh@example.test", IP);
    assertFalse(blocked.isAllowed());
    assertEquals(LoginAttemptLimiter.SCOPE_IP, blocked.getScope());
    assertEquals(900, blocked.getRetryAfterSeconds());

    advance(LoginAttemptLimiter.IP_WINDOW);
    assertTrue(limiter.tryAcquire("fresh@example.test", IP).isAllowed());
  }

  @Test
  public void parallelAttemptsOnOneAccountOrOneIpStayWithinTheBounds() throws Exception {
    assertEquals(LoginAttemptLimiter.ACCOUNT_FREE_FAILURES,
        burst(i -> ACCOUNT, i -> "10.0.0." + i));
    assertEquals(LoginAttemptLimiter.IP_MAX_FAILURES,
        burst(i -> "acct" + i + "@example.test", i -> IP));
  }

  @Test
  public void anInFlightRefusalNeverCountsAsAFailureNorTouchesTheLock() {
    List<Attempt> inFlight = new ArrayList<>();
    for (int i = 0; i < LoginAttemptLimiter.ACCOUNT_FREE_FAILURES; i++) {
      inFlight.add(limiter.tryAcquire(ACCOUNT, "10.1.0." + i));
    }
    Attempt refused = limiter.tryAcquire(ACCOUNT, "10.1.1.1");
    assertFalse(refused.isAllowed());
    assertEquals(1, refused.getRetryAfterSeconds());
    // Every in-flight attempt then succeeds: the refusal left nothing behind.
    inFlight.forEach(limiter::recordSuccess);
    assertTrue(limiter.tryAcquire(ACCOUNT, "10.1.1.2").isAllowed());
  }

  @Test
  public void aRefusalDuringALockNeverExtendsItButStillCountsTowardTheIp() {
    failTimes(LoginAttemptLimiter.ACCOUNT_FREE_FAILURES);
    advance(Duration.ofSeconds(10));
    for (int i = 0; i < LoginAttemptLimiter.IP_MAX_FAILURES; i++) {
      Attempt refused = limiter.tryAcquire(ACCOUNT, IP);
      if (refused.getScope().equals(LoginAttemptLimiter.SCOPE_IP)) {
        assertTrue("the IP ceiling is reached through refusals", i > 0);
        break;
      }
      assertEquals(LoginAttemptLimiter.SCOPE_ACCOUNT, refused.getScope());
      assertEquals("the lock did not move", 20, refused.getRetryAfterSeconds());
    }
    assertEquals(LoginAttemptLimiter.SCOPE_IP, limiter.tryAcquire("other@example.test", IP)
        .getScope());
    advance(Duration.ofSeconds(20).plusMillis(1));
    // The lock ended at its original time and was still level 1 (doubles to 60 s, not 120 s).
    Attempt after = limiter.tryAcquire(ACCOUNT, "198.51.100.9");
    assertTrue(after.isAllowed());
    assertTrue(limiter.recordFailure(after));
    assertEquals(60, after.getLockSeconds());
  }

  @Test
  public void releaseCountsNoFailureAndGivesTheIpSlotBack() {
    for (int i = 0; i < 3 * LoginAttemptLimiter.IP_MAX_FAILURES; i++) {
      Attempt attempt = limiter.tryAcquire(ACCOUNT, IP);
      assertTrue("a released attempt leaves nothing behind", attempt.isAllowed());
      limiter.release(attempt);
    }
  }

  @Test
  public void recordFailureReportsALockStartExactlyOncePerLock() {
    int starts = 0;
    for (int i = 0; i < LoginAttemptLimiter.ACCOUNT_FREE_FAILURES; i++) {
      Attempt attempt = limiter.tryAcquire(ACCOUNT, "10.2.0." + i);
      if (limiter.recordFailure(attempt)) {
        starts++;
      }
    }
    assertEquals(1, starts);
  }

  @Test
  public void retryAfterRoundsUpAndIsNeverZero() {
    failTimes(LoginAttemptLimiter.ACCOUNT_FREE_FAILURES);
    advance(Duration.ofMillis(29_999));
    assertEquals(1, limiter.tryAcquire(ACCOUNT, "198.51.100.3").getRetryAfterSeconds());
  }

  @Test
  public void aFullMapPurgesExpiredEntriesAndNeverResetsLiveLocks() {
    failTimes(LoginAttemptLimiter.ACCOUNT_FREE_FAILURES); // ACCOUNT is locked
    for (int i = 0; i < LoginAttemptLimiter.MAX_TRACKED_KEYS + 10; i++) {
      limiter.release(limiter.tryAcquire("flood" + i + "@example.test", "172.16.0.1"));
    }
    Attempt locked = limiter.tryAcquire(ACCOUNT, "198.51.100.4");
    assertFalse("a flood of distinct emails does not reset an existing lock", locked.isAllowed());
  }

  @Test
  public void anUntrackedNewKeyIsStillLimitedByItsIp() {
    // Fill the account map with live (not forgettable) entries, 20 failures per IP.
    for (int i = 0; i < LoginAttemptLimiter.MAX_TRACKED_KEYS; i++) {
      fail("fill" + i + "@example.test", "ip-fill-" + i / LoginAttemptLimiter.IP_MAX_FAILURES);
    }
    for (int i = 0; i < LoginAttemptLimiter.IP_MAX_FAILURES; i++) {
      Attempt attempt = limiter.tryAcquire("fresh" + i + "@example.test", IP);
      assertTrue("untracked account, IP not yet at its ceiling", attempt.isAllowed());
      limiter.recordFailure(attempt);
    }
    Attempt blocked = limiter.tryAcquire("fresh-again@example.test", IP);
    assertFalse(blocked.isAllowed());
    assertEquals(LoginAttemptLimiter.SCOPE_IP, blocked.getScope());
  }

  @Test
  public void blankAndNullKeysShareOneKeyWithoutFailing() {
    Attempt first = limiter.tryAcquire(null, null);
    assertTrue(first.isAllowed());
    limiter.recordFailure(first);
    for (int i = 0; i < LoginAttemptLimiter.ACCOUNT_FREE_FAILURES - 1; i++) {
      limiter.recordFailure(limiter.tryAcquire("  ", ""));
    }
    assertFalse(limiter.tryAcquire(null, "").isAllowed());
  }

  @Test
  public void keysAreCaseInsensitive() {
    for (int i = 0; i < LoginAttemptLimiter.ACCOUNT_FREE_FAILURES; i++) {
      fail(i % 2 == 0 ? "User@Example.Test" : ACCOUNT, "10.3.0." + i);
    }
    assertFalse(limiter.tryAcquire(" USER@example.test ", "10.3.1.1").isAllowed());
  }

  @Test
  public void aVeryLongEmailIsThrottledLikeAnyOtherAndKeptApartFromItsPrefix() {
    String longEmail = "a".repeat(100_000) + "@example.test";
    for (int i = 0; i < LoginAttemptLimiter.ACCOUNT_FREE_FAILURES; i++) {
      fail(longEmail, "10.4.0." + i);
    }
    assertFalse(limiter.tryAcquire(longEmail, "10.4.1.1").isAllowed());
    assertTrue(limiter.tryAcquire(longEmail + "x", "10.4.1.2").isAllowed());
  }

  @Test
  public void expiredEntriesArePurgedByLaterSignInsWellBelowCapacity() {
    for (int i = 0; i < 10; i++) {
      fail("old" + i + "@example.test", "10.5.0." + i);
    }
    advance(LoginAttemptLimiter.ACCOUNT_FAILURE_MEMORY);
    limiter.tryAcquire(ACCOUNT, IP);
    assertEquals("only the new account and IP remain", 2, limiter.trackedKeys());
  }

  @Test
  public void clearingAnAccountLiftsItsLock() {
    failTimes(LoginAttemptLimiter.ACCOUNT_FREE_FAILURES);
    limiter.clearAccount("User@Example.Test");
    assertTrue(limiter.tryAcquire(ACCOUNT, "198.51.100.5").isAllowed());
  }

  /** Fires 50 simultaneous attempts, all of which then fail; returns how many were allowed. */
  private int burst(java.util.function.IntFunction<String> account,
      java.util.function.IntFunction<String> ip) throws Exception {
    int threads = 50;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch gate = new CountDownLatch(1);
    List<Future<Attempt>> futures = new ArrayList<>();
    for (int i = 0; i < threads; i++) {
      final int n = i;
      futures.add(pool.submit(() -> {
        gate.await();
        return limiter.tryAcquire(account.apply(n), ip.apply(n));
      }));
    }
    gate.countDown();
    int allowed = 0;
    for (Future<Attempt> f : futures) {
      Attempt attempt = f.get();
      if (attempt.isAllowed()) {
        allowed++;
        limiter.recordFailure(attempt);
      }
    }
    pool.shutdown();
    return allowed;
  }
}
