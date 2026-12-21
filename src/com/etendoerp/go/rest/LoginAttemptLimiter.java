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

import java.time.Clock;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.commons.lang3.StringUtils;

/**
 * Throttling and temporary lockout for the GO password sign-in ({@code POST /sws/go/session} and the
 * legacy {@code POST /sws/go/login}), so online password guessing is no longer limited only by the
 * attacker's request rate (pentest PR291026.1, finding M3).
 *
 * <p><b>Two independent limits.</b>
 * <ul>
 *   <li><b>Per account</b> (normalized email, whether or not it exists, so the answers never reveal
 *       an account): {@link #ACCOUNT_FREE_FAILURES} failures are free; the next one starts a lock of
 *       {@link #ACCOUNT_BASE_LOCK}, and every failure after a lock has expired doubles it up to
 *       {@link #ACCOUNT_MAX_LOCK}. While locked the caller is refused before any password check, so
 *       even the correct password gets no answer.</li>
 *   <li><b>Per client IP</b>: {@link #IP_MAX_FAILURES} failed or refused attempts across any
 *       accounts within {@link #IP_WINDOW} block that IP until the window ends.</li>
 * </ul>
 *
 * <p><b>Reserve, don't check-then-record.</b> {@link #tryAcquire} counts the attempt inside the same
 * atomic {@code compute} that decides whether to refuse it, and attempts still being verified count
 * too. A burst of parallel requests therefore gets at most the threshold of password checks per
 * account per lock cycle and at most {@link #IP_MAX_FAILURES} outstanding-or-failed attempts per IP.
 * A success gives the IP slot back ({@link #recordSuccess}), so the IP ceiling counts failures and
 * refusals only and many users signing in correctly behind one NAT are never blocked.
 *
 * <p><b>A refusal never extends a lock.</b> A request refused at the account step leaves the account
 * entry untouched (it cannot lengthen the lock or raise its level) but keeps its IP slot.
 *
 * <p><b>Single-node only, on the same basis as {@code PortalRateLimiter} and
 * {@code NeoImageUploadTickets}.</b> Counters live in this JVM's heap: production runs one
 * {@code etendo-core} task, a restart forgives everyone, and scaling out would make each task count
 * on its own. The client IP is {@code getRemoteAddr()}, which is the real client only because
 * production's {@code RemoteIpValve} trusts just the known proxies.
 *
 * <p>Bounded by construction: past {@link #MAX_TRACKED_KEYS} keys per map, expired entries are
 * purged and, if it is still full, the new key is simply not tracked. The map is never cleared
 * wholesale, because that would let an attacker reset every lock by flooding distinct emails.
 */
final class LoginAttemptLimiter {

  /** Failures an account may accumulate before its first lock. */
  static final int ACCOUNT_FREE_FAILURES = 5;
  /** First lock; it doubles on each failure after a lock expires. */
  static final Duration ACCOUNT_BASE_LOCK = Duration.ofSeconds(30);
  /** Longest an account lock can last. */
  static final Duration ACCOUNT_MAX_LOCK = Duration.ofMinutes(15);
  /** An account with no failure for this long, no lock and nothing in flight is forgotten. */
  static final Duration ACCOUNT_FAILURE_MEMORY = Duration.ofHours(1);
  /** Failed or refused attempts one IP may make per {@link #IP_WINDOW}. */
  static final int IP_MAX_FAILURES = 20;
  /** Fixed window of the per-IP count. */
  static final Duration IP_WINDOW = Duration.ofMinutes(15);
  /** Keys tracked per map before expired ones are purged and new ones are left untracked. */
  static final int MAX_TRACKED_KEYS = 100_000;

  private static final long PURGE_INTERVAL_MILLIS = 10_000L;

  static final String SCOPE_ACCOUNT = "account";
  static final String SCOPE_IP = "ip";
  private static final String UNKNOWN_KEY = "unknown";

  /** Per-IP counter of the current window. */
  private static final class IpEntry {
    final long windowStart;
    final int count;

    IpEntry(long windowStart, int count) {
      this.windowStart = windowStart;
      this.count = count;
    }
  }

  /** Per-account state. */
  private static final class AccountEntry {
    final int failures;
    final int inFlight;
    final long lockUntil;
    final int lockLevel;
    final long lastFailure;

    AccountEntry(int failures, int inFlight, long lockUntil, int lockLevel, long lastFailure) {
      this.failures = failures;
      this.inFlight = inFlight;
      this.lockUntil = lockUntil;
      this.lockLevel = lockLevel;
      this.lastFailure = lastFailure;
    }

    int threshold() {
      return lockLevel == 0 ? ACCOUNT_FREE_FAILURES : 1;
    }

    boolean forgettable(long now) {
      return inFlight == 0 && now >= lockUntil
          && now - lastFailure >= ACCOUNT_FAILURE_MEMORY.toMillis();
    }
  }

  /** Outcome of {@link #tryAcquire}; also the handle the record methods work from. */
  static final class Attempt {
    private final boolean allowed;
    private final String scope;
    private final long retryAfterSeconds;
    private final boolean ipCeilingReached;
    private final String accountKey;
    private final String ipKey;
    private final boolean ipSlotHeld;
    private final long ipWindowStart;
    private final boolean accountReserved;
    private volatile long lockSeconds;

    private Attempt(boolean allowed, String scope, long retryAfterSeconds,
        boolean ipCeilingReached, String accountKey, String ipKey, boolean ipSlotHeld,
        long ipWindowStart, boolean accountReserved) {
      this.allowed = allowed;
      this.scope = scope;
      this.retryAfterSeconds = retryAfterSeconds;
      this.ipCeilingReached = ipCeilingReached;
      this.accountKey = accountKey;
      this.ipKey = ipKey;
      this.ipSlotHeld = ipSlotHeld;
      this.ipWindowStart = ipWindowStart;
      this.accountReserved = accountReserved;
    }

    boolean isAllowed() {
      return allowed;
    }

    /** {@link #SCOPE_ACCOUNT} or {@link #SCOPE_IP}; {@code null} when allowed. */
    String getScope() {
      return scope;
    }

    /** Seconds the caller should wait, at least 1; 0 when allowed. */
    long getRetryAfterSeconds() {
      return retryAfterSeconds;
    }

    /** True when this reservation took the IP to its ceiling, i.e. the IP block starts now. */
    boolean isIpCeilingReached() {
      return ipCeilingReached;
    }

    /** Seconds of the lock {@link #recordFailure} started for this attempt, else 0. */
    long getLockSeconds() {
      return lockSeconds;
    }
  }

  private final Map<String, IpEntry> ips = new ConcurrentHashMap<>();
  private final Map<String, AccountEntry> accounts = new ConcurrentHashMap<>();
  private final Clock clock;
  private final AtomicLong lastIpPurge = new AtomicLong();
  private final AtomicLong lastAccountPurge = new AtomicLong();

  LoginAttemptLimiter() {
    this(Clock.systemUTC());
  }

  /** @param clock time source, injectable so a test can cross lock and window boundaries */
  LoginAttemptLimiter(Clock clock) {
    this.clock = clock;
  }

  /** Result of the IP step of {@link #tryAcquire}. */
  private static final class IpResult {
    boolean refused;
    boolean reached;
    boolean held;
    long windowStart;
    long retryAfterMillis;
  }

  /** Result of the account step of {@link #tryAcquire}. */
  private static final class AccountResult {
    boolean refused;
    boolean reserved;
    long retryAfterMillis;
  }

  /**
   * Reserves a sign-in attempt before the password is checked. IP first, then account; see the
   * class Javadoc for what each refusal leaves behind.
   *
   * @param accountKey the email, already normalized as the account lookup does; blank maps to a
   *     fixed key
   * @param ipKey the client address; blank maps to a fixed key
   */
  Attempt tryAcquire(String accountKey, String ipKey) {
    String account = normalize(accountKey);
    String ip = normalize(ipKey);
    long now = clock.millis();

    IpResult ipResult = reserveIpSlot(ip, now);
    if (ipResult.refused) {
      return new Attempt(false, SCOPE_IP, seconds(ipResult.retryAfterMillis), false, account, ip,
          false, ipResult.windowStart, false);
    }
    AccountResult accountResult = reserveAccount(account, now);
    if (accountResult.refused) {
      // The IP slot stays counted: refusals count toward the IP ceiling.
      return new Attempt(false, SCOPE_ACCOUNT, seconds(accountResult.retryAfterMillis),
          ipResult.reached, account, ip, ipResult.held, ipResult.windowStart, false);
    }
    return new Attempt(true, null, 0, ipResult.reached, account, ip, ipResult.held,
        ipResult.windowStart, accountResult.reserved);
  }

  private IpResult reserveIpSlot(String ip, long now) {
    IpResult result = new IpResult();
    makeRoom(ips, now, lastIpPurge);
    ips.compute(ip, (k, old) -> {
      if (old == null && ips.size() >= MAX_TRACKED_KEYS) {
        return null; // full: do not track a new key
      }
      IpEntry cur = old;
      if (cur == null || now - cur.windowStart >= IP_WINDOW.toMillis()) {
        cur = new IpEntry(now, 0);
      }
      result.windowStart = cur.windowStart;
      if (cur.count >= IP_MAX_FAILURES) {
        result.refused = true;
        result.retryAfterMillis = cur.windowStart + IP_WINDOW.toMillis() - now;
        return cur;
      }
      result.held = true;
      result.reached = cur.count + 1 == IP_MAX_FAILURES;
      return new IpEntry(cur.windowStart, cur.count + 1);
    });
    return result;
  }

  private AccountResult reserveAccount(String account, long now) {
    AccountResult result = new AccountResult();
    makeRoom(accounts, now, lastAccountPurge);
    accounts.compute(account, (k, old) -> {
      if (old == null && accounts.size() >= MAX_TRACKED_KEYS) {
        return null; // full: do not track; the IP limit still applies
      }
      AccountEntry cur = old == null || old.forgettable(now) ? new AccountEntry(0, 0, 0, 0, 0)
          : old;
      boolean locked = now < cur.lockUntil;
      if (locked || cur.failures + cur.inFlight >= cur.threshold()) {
        result.refused = true;
        result.retryAfterMillis = locked ? cur.lockUntil - now : 1000;
        return cur;
      }
      result.reserved = true;
      return new AccountEntry(cur.failures, cur.inFlight + 1, cur.lockUntil, cur.lockLevel,
          cur.lastFailure);
    });
    return result;
  }

  /**
   * Counts a wrong password for an attempt {@link #tryAcquire} allowed. The reserved IP slot stays
   * counted.
   *
   * @return true only when this call started an account lock
   */
  boolean recordFailure(Attempt attempt) {
    if (!attempt.accountReserved) {
      return false;
    }
    long now = clock.millis();
    long[] lock = new long[1];
    accounts.compute(attempt.accountKey, (k, old) -> {
      AccountEntry cur = old == null ? new AccountEntry(0, 1, 0, 0, 0) : old;
      int failures = cur.failures + 1;
      int inFlight = Math.max(0, cur.inFlight - 1);
      if (failures >= cur.threshold()) {
        long millis = Math.min(ACCOUNT_BASE_LOCK.toMillis() << Math.min(cur.lockLevel, 20),
            ACCOUNT_MAX_LOCK.toMillis());
        lock[0] = millis;
        return new AccountEntry(0, inFlight, now + millis, cur.lockLevel + 1, now);
      }
      return new AccountEntry(failures, inFlight, cur.lockUntil, cur.lockLevel, now);
    });
    attempt.lockSeconds = lock[0] > 0 ? seconds(lock[0]) : 0;
    return lock[0] > 0;
  }

  /** A correct password: forgets the account's failures and gives the IP slot back. */
  void recordSuccess(Attempt attempt) {
    settleAccount(attempt, true);
    giveBackIpSlot(attempt);
  }

  /** A server error after an allowed acquire: nothing counts as a failure and the slot returns. */
  void release(Attempt attempt) {
    settleAccount(attempt, false);
    giveBackIpSlot(attempt);
  }

  private void settleAccount(Attempt attempt, boolean success) {
    if (!attempt.accountReserved) {
      return;
    }
    accounts.computeIfPresent(attempt.accountKey, (k, cur) -> {
      int inFlight = Math.max(0, cur.inFlight - 1);
      if (success) {
        return inFlight == 0 ? null : new AccountEntry(0, inFlight, 0, 0, 0);
      }
      return new AccountEntry(cur.failures, inFlight, cur.lockUntil, cur.lockLevel,
          cur.lastFailure);
    });
  }

  private void giveBackIpSlot(Attempt attempt) {
    if (!attempt.ipSlotHeld) {
      return;
    }
    ips.computeIfPresent(attempt.ipKey, (k, cur) -> cur.windowStart != attempt.ipWindowStart
        ? cur : new IpEntry(cur.windowStart, Math.max(0, cur.count - 1)));
  }

  /**
   * When a map is at capacity, drops the entries that no longer carry any state. Throttled to one
   * scan per {@link #PURGE_INTERVAL_MILLIS}, so a map full of live entries does not cost an O(n)
   * scan on every sign-in.
   */
  private void makeRoom(Map<String, ?> map, long now, AtomicLong lastPurge) {
    long last = lastPurge.get();
    if (map.size() < MAX_TRACKED_KEYS || now - last < PURGE_INTERVAL_MILLIS
        || !lastPurge.compareAndSet(last, now)) {
      return;
    }
    if (map == ips) {
      ips.values().removeIf(e -> now - e.windowStart >= IP_WINDOW.toMillis());
    } else {
      accounts.values().removeIf(e -> e.forgettable(now));
    }
  }

  private static String normalize(String key) {
    String trimmed = StringUtils.trimToNull(key);
    return trimmed == null ? UNKNOWN_KEY : trimmed.toLowerCase(Locale.ROOT);
  }

  private static long seconds(long millis) {
    return Math.max(1, (millis + 999) / 1000);
  }
}
