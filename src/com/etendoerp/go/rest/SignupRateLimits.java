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

import java.util.Locale;
import java.util.function.LongSupplier;

import org.apache.commons.lang3.StringUtils;

import com.etendoerp.go.security.FixedWindowRateLimiter;

/**
 * Per-IP and per-target budgets of the anonymous sign-up endpoints (ETP-6780, pentest PR291026.1
 * M2): account registration and the verification-mail resend. In memory and per node, keyed on
 * {@code HttpServletRequest#getRemoteAddr} (the real client IP behind Tomcat's RemoteIpValve), the
 * same model as the portal's limiter.
 *
 * <p>follow-up: Add a CAPTCHA to the register form after a threshold
 */
final class SignupRateLimits {

  static final int REGISTER_PER_IP_LIMIT = 5;
  static final long REGISTER_PER_IP_WINDOW_SECONDS = 900L;
  static final int REGISTER_PER_MAILBOX_LIMIT = 3;
  static final long REGISTER_PER_MAILBOX_WINDOW_SECONDS = 3600L;
  static final int RESEND_PER_ACCOUNT_LIMIT = 3;
  static final long RESEND_PER_ACCOUNT_WINDOW_SECONDS = 900L;
  static final int RESEND_PER_IP_LIMIT = 10;
  static final long RESEND_PER_IP_WINDOW_SECONDS = 900L;
  static final int MAX_TRACKED_KEYS = 10_000;

  private static final String UNKNOWN_ADDRESS = "unknown";

  private final FixedWindowRateLimiter registerPerIp;
  private final FixedWindowRateLimiter registerPerMailbox;
  private final FixedWindowRateLimiter resendPerAccount;
  private final FixedWindowRateLimiter resendPerIp;

  SignupRateLimits() {
    this(System::currentTimeMillis);
  }

  SignupRateLimits(LongSupplier clock) {
    this.registerPerIp = limiter(REGISTER_PER_IP_LIMIT, REGISTER_PER_IP_WINDOW_SECONDS, clock);
    this.registerPerMailbox = limiter(REGISTER_PER_MAILBOX_LIMIT,
        REGISTER_PER_MAILBOX_WINDOW_SECONDS, clock);
    this.resendPerAccount = limiter(RESEND_PER_ACCOUNT_LIMIT, RESEND_PER_ACCOUNT_WINDOW_SECONDS,
        clock);
    this.resendPerIp = limiter(RESEND_PER_IP_LIMIT, RESEND_PER_IP_WINDOW_SECONDS, clock);
  }

  private static FixedWindowRateLimiter limiter(int limit, long windowSeconds, LongSupplier clock) {
    return new FixedWindowRateLimiter(limit, windowSeconds * 1000L, MAX_TRACKED_KEYS, clock);
  }

  /** The outcome of a budget check: allowed, or refused with the seconds to wait. */
  static final class Decision {
    private final boolean allowed;
    private final long retryAfterSeconds;

    private Decision(boolean allowed, long retryAfterSeconds) {
      this.allowed = allowed;
      this.retryAfterSeconds = retryAfterSeconds;
    }

    boolean allowed() {
      return allowed;
    }

    long retryAfterSeconds() {
      return retryAfterSeconds;
    }
  }

  /**
   * Charges the IP budget and, only when the IP is within it, the canonical mailbox budget. A call
   * refused by its IP must not spend the mailbox: one blocked IP could otherwise keep any address
   * from signing up, or flood the mailbox table until it is cleared.
   */
  Decision allowRegister(String remoteAddr, String email) {
    if (!registerPerIp.tryAcquire(addressKey(remoteAddr))) {
      return new Decision(false, registerPerIp.windowSeconds());
    }
    boolean mailboxOk = registerPerMailbox.tryAcquire(canonicalMailbox(email));
    return new Decision(mailboxOk, mailboxOk ? 0L : registerPerMailbox.windowSeconds());
  }

  /** Charges both the account and the IP resend budgets. */
  Decision allowResend(String remoteAddr, String accountId) {
    boolean accountOk = resendPerAccount.tryAcquire(StringUtils.defaultString(accountId));
    boolean ipOk = resendPerIp.tryAcquire(addressKey(remoteAddr));
    return decide(accountOk, resendPerAccount, ipOk, resendPerIp);
  }

  private static Decision decide(boolean firstOk, FixedWindowRateLimiter first, boolean secondOk,
      FixedWindowRateLimiter second) {
    if (firstOk && secondOk) {
      return new Decision(true, 0L);
    }
    long retry = 0L;
    if (!firstOk) {
      retry = Math.max(retry, first.windowSeconds());
    }
    if (!secondOk) {
      retry = Math.max(retry, second.windowSeconds());
    }
    return new Decision(false, retry);
  }

  private static String addressKey(String remoteAddr) {
    return StringUtils.defaultIfBlank(remoteAddr, UNKNOWN_ADDRESS);
  }

  /**
   * Lower-cases the address and drops a {@code +tag} from the local part, so aliases of one mailbox
   * share a budget. Gmail dots are deliberately not folded.
   *
   * <p>follow-up: Decide trial eligibility for plus-alias email addresses
   */
  static String canonicalMailbox(String email) {
    String lower = StringUtils.defaultString(email).trim().toLowerCase(Locale.ROOT);
    int at = lower.lastIndexOf('@');
    if (at < 0) {
      return lower;
    }
    String local = lower.substring(0, at);
    int plus = local.indexOf('+');
    if (plus > 0) {
      local = local.substring(0, plus);
    }
    return local + lower.substring(at);
  }
}
