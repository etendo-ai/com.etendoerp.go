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
 * All portions are Copyright (C) 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */

package com.etendoerp.go.rest;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.etendoerp.go.common.PublicUrlResolver;
import com.etendoerp.go.schemaforge.data.Account;
import com.etendoerp.go.supportaccess.SupportAccessGuard;

/**
 * Account rules shared by the app's {@code /sws/go/register} and the public signup API
 * ({@code /sws/go/signup/v1}, ETP-5847): whether an address is taken, reserved company names, the
 * email-verification mail, and the mailed one-time tokens.
 *
 * <p>ETP-6782: it also decides what an anonymous registration of an address that is already taken
 * mails ({@link #notifyExistingRegistration}), because the HTTP answer is the same for every
 * address and the owner's mailbox is the only place the difference shows.
 *
 * <p>Public because the signup API lives in its own package; the DAL helpers it wraps stay
 * package-private. Callers own the OBContext: every method here expects the SYSTEM admin context
 * both servlets set before touching accounts.
 */
public class AccountRegistrationService {

  private static final Logger log = LogManager.getLogger(AccountRegistrationService.class);

  // Not the 30 minutes a password reset gets: a reset is a deliberate act the user performs and
  // immediately waits on, while a registration mail is often opened days later. ETP-6081: 7 days,
  // the signup API's login link, because the link is now also how an account registered without a
  // password gets in from another browser.
  static final long EMAIL_VERIFICATION_TTL_SECONDS = SignupAccountService.LOGIN_LINK_TTL_SECONDS;
  /**
   * ETP-6782: how long an anonymous re-registration of an address that still owes its confirmation
   * leaves the link already mailed alone. A new link replaces the old one (only its hash is kept),
   * so without this an anonymous caller could keep re-posting the address and cycle the owner's
   * link. It is the {@code verify-email} throttle window. The authenticated
   * {@code /verify-email/resend} does not use it: its caller is the owner.
   */
  static final long ANONYMOUS_REISSUE_COOLDOWN_SECONDS = 900L;
  private static final String CONTRACT_NEW_ACCOUNT = "new-account";
  private static final String CONTRACT_ACCOUNT_EXISTS =
      TransactionalAuthEmailSender.CONTRACT_ACCOUNT_EXISTS;
  private static final String HASH_ALGORITHM = "SHA-256";

  /** What an email address already is, for a caller that has to tell the user. */
  public enum EmailStatus {
    /** No active account uses it. */
    AVAILABLE,
    /** An active account uses it and still owes the confirmation of its address. */
    PENDING_VERIFICATION,
    /** An active account uses it and nothing is pending: the owner can log in. */
    REGISTERED
  }

  private final TransactionalAuthEmailSender authEmailSender;

  /** Creates the service wired to the runtime transactional email sender. */
  public AccountRegistrationService() {
    this(new TransactionalAuthEmailSender());
  }

  AccountRegistrationService(TransactionalAuthEmailSender authEmailSender) {
    this.authEmailSender = authEmailSender;
  }

  /**
   * Tells whether the address is free, waiting for its confirmation, or taken.
   *
   * <p>Accounts that predate ETP-4798 have no verification token and read as
   * {@link EmailStatus#REGISTERED}: they were never gated, see
   * {@link EmailVerificationDalHelper#isEmailVerificationPending}.
   *
   * @param email the address, already trimmed and lower-cased
   * @return whether the address is free, waiting for its confirmation, or taken
   */
  public EmailStatus emailStatus(String email) {
    // the support account is hidden from the lookup below, but its address is still taken
    if (SupportAccessGuard.isSupportEmail(email)) {
      return EmailStatus.REGISTERED;
    }
    Account account = EtendoGoJwtDalHelper.findActiveAccountByEmail(email);
    if (account == null) {
      return EmailStatus.AVAILABLE;
    }
    return EmailVerificationDalHelper.isEmailVerificationPending(account)
        ? EmailStatus.PENDING_VERIFICATION
        : EmailStatus.REGISTERED;
  }

  /**
   * ETP-6782: what registering an address that already has an account mails to its owner. The
   * HTTP answer is the same as for a new address, so this is the only place the case shows, and
   * only in the owner's mailbox.
   *
   * <ul>
   *   <li>support address: nothing, and no lookup at all;
   *   <li>still owing its confirmation: a fresh confirmation and login link, unless the link
   *       already mailed is younger than {@link #ANONYMOUS_REISSUE_COOLDOWN_SECONDS}
   *       (see {@link #anonymousReissueAllowed});
   *   <li>confirmed, or predating ETP-4798: the {@code account-exists} notice. It carries no
   *       token: an anonymous caller must never be able to make the server mint a credential.
   * </ul>
   *
   * <p>Never throws and never reports what it did: a throttled, misconfigured or failing send must
   * not change the answer either.
   *
   * @param email the address, trimmed and lower-cased
   * @param language the language the caller sent (used only for the confirmation mail)
   */
  void notifyExistingRegistration(String email, String language) {
    try {
      // First, and before any log line: the support account is hidden from the lookup below.
      if (SupportAccessGuard.isSupportEmail(email)) {
        return;
      }
      Account account = EtendoGoJwtDalHelper.findActiveAccountByEmail(email);
      if (account == null) {
        return;
      }
      if (EmailVerificationDalHelper.isEmailVerificationPending(account)) {
        if (anonymousReissueAllowed(account)) {
          issueEmailVerification(account, language, false);
        }
        return;
      }
      sendAuthEmailBestEffort(CONTRACT_ACCOUNT_EXISTS,
          () -> authEmailSender.sendAccountExists(account));
    } catch (RuntimeException e) {
      log.warn("Existing-address registration notice failed for {} without changing the answer",
          EtendoGoJwtServlet.maskEmail(email), e);
    }
  }

  /**
   * ETP-6782: whether an anonymous registration may replace the confirmation link of an account.
   * True when the account holds no link expiry, when the link has expired, or when it was issued
   * at least {@link #ANONYMOUS_REISSUE_COOLDOWN_SECONDS} ago. The issue time is the stored expiry
   * minus {@link #EMAIL_VERIFICATION_TTL_SECONDS}: {@link #issueEmailVerification} is the only
   * writer of that expiry and always stores it with that TTL.
   */
  boolean anonymousReissueAllowed(Account account) {
    return anonymousReissueAllowed(account, Instant.now());
  }

  boolean anonymousReissueAllowed(Account account, Instant now) {
    Date expiresAt = (Date) account.get(EtendoGoJwtDalHelper.PROPERTY_VERIFY_TOKEN_EXPIRES);
    if (expiresAt == null || !expiresAt.toInstant().isAfter(now)) {
      return true;
    }
    Instant issuedAt = expiresAt.toInstant().minusSeconds(EMAIL_VERIFICATION_TTL_SECONDS);
    return !issuedAt.isAfter(now.minusSeconds(ANONYMOUS_REISSUE_COOLDOWN_SECONDS));
  }

  /**
   * Whether a company name is reserved for a client that is still being provisioned
   * (ETP-5548), so a signup cannot claim it.
   *
   * @param companyName the name the signup asks for
   * @return {@code true} when the name has the shape of a provisional client name
   */
  public boolean isReservedCompanyName(String companyName) {
    return ProvisioningClientName.matches(companyName);
  }

  /**
   * ETP-4798: issues a fresh email-verification token and mails the link out, used both at
   * registration ({@code welcome} true, the link rides inside the welcome mail) and on an explicit
   * re-send ({@code welcome} false, its own {@code verify-email} message).
   *
   * <p>ETP-6081: the link mailed is the one-time login link ({@code /onboarding?loginToken=}), not
   * the confirmation-only one. Following it confirms the address and opens a session, so an account
   * registered without a password can get in from any browser. The token is stored as both (see
   * {@link EmailVerificationDalHelper#storeEmailVerifyToken}).
   *
   * <p><strong>Fails open only when there was nothing to fall back to.</strong> Issuing a token
   * overwrites whatever was pending, so the previous state is captured first and put back when the
   * mail does not go out. That distinction is the whole point: on a first issue at registration
   * there is no previous token, so a failed send leaves the account reading as "nothing pending"
   * and the onboarding gate lets it through — a misconfigured provider or an unset
   * {@code etendo.go.app.baseUrl} must not silently lock every new signup out of creating an
   * environment. On a re-send there IS a previous token, and restoring it keeps the account gated
   * and keeps the link already sitting in the user's inbox working. Clearing it there instead
   * would hand anyone a way to switch the gate off simply by pressing "resend" until the
   * per-recipient throttle refuses the send.
   *
   * @param welcome true to fold the link into the {@code new-account} welcome mail, false to send
   *     the standalone {@code verify-email} reminder
   */
  void issueEmailVerification(Account account, String language, boolean welcome) {
    EmailVerificationDalHelper.EmailVerifyTokenState previousTokenState =
        EmailVerificationDalHelper.captureEmailVerifyToken(account);
    boolean tokenStored = false;
    try {
      String verifyToken = generateSecureUrlToken();
      String verifyTokenHash = hashAuthToken(verifyToken);
      String verifyLink = EtendoGoAuthLinkBuilder.loginLink(verifyToken);
      if (verifyLink == null) {
        if (welcome) {
          // ETP-6782: registering opens no session, so this mail is the only way in.
          log.error("Email verification skipped because the public app base URL ({}) is not "
              + "configured: the new account {} has no session and no mailed link",
              PublicUrlResolver.APP_BASE_URL_PROPERTY,
              EtendoGoJwtServlet.maskEmail(account.getEmail()));
        } else {
          log.warn("Email verification skipped because the public app base URL "
              + "({}) is not configured", PublicUrlResolver.APP_BASE_URL_PROPERTY);
        }
        if (welcome) {
          sendAuthEmailBestEffort(CONTRACT_NEW_ACCOUNT,
              () -> authEmailSender.sendNewAccount(account, language));
        }
        return;
      }

      // ETP-5003 — the same expiry the token is stored with is handed to the email, so the copy
      // states the window the server actually grants instead of repeating a constant.
      Date verifyExpiresAt = Date.from(Instant.now().plusSeconds(EMAIL_VERIFICATION_TTL_SECONDS));
      EmailVerificationDalHelper.storeEmailVerifyToken(account, verifyTokenHash, verifyExpiresAt);
      tokenStored = true;

      boolean emailSent = welcome
          ? authEmailSender.sendNewAccount(account, language, verifyLink, verifyExpiresAt)
          : authEmailSender.sendVerifyEmail(account, verifyTokenHash, verifyLink, language,
              verifyExpiresAt);
      if (emailSent) {
        return;
      }
    } catch (RuntimeException e) {
      // Swallowed on purpose, and this is the whole reason the method owns its own try: it runs
      // AFTER the account transaction has already committed. Letting the exception escape would
      // answer "registration failed" for an account that exists — leaving the user unable to
      // retry (the address is now taken) and unable to log in to the account they just created.
      log.warn("Email verification could not be issued", e);
    }
    if (tokenStored) {
      revertUnusableEmailVerifyToken(account, previousTokenState, welcome);
    }
  }

  /**
   * Undoes a token re-issue whose mail never went out, putting back whatever the account held
   * before it.
   *
   * <p>When a confirmation was already pending, the previous token comes back: the account stays
   * gated and the link already in the user's inbox keeps working. When nothing was pending this
   * restores to "no token", leaving the account ungated rather than blocked behind a link nobody
   * can click.
   */
  private void revertUnusableEmailVerifyToken(Account account,
      EmailVerificationDalHelper.EmailVerifyTokenState previousTokenState, boolean welcome) {
    boolean hadPendingToken = previousTokenState != null && previousTokenState.hasToken();
    try {
      EmailVerificationDalHelper.restoreEmailVerifyToken(account, previousTokenState);
    } catch (RuntimeException e) {
      log.error("Could not revert the unusable email verification token; this account may be gated "
          + "out of creating an environment with no deliverable confirmation link", e);
      return;
    }
    if (hadPendingToken) {
      log.warn("Email verification re-send could not be delivered; the previously issued token was "
          + "restored, so the account stays gated and its earlier link still works");
    } else if (welcome) {
      // ETP-6782: registering opens no session, so a lost welcome mail leaves the user no way in.
      log.error("Email verification token dropped because its mail could not be sent — the new "
          + "account {} has no session and no mailed link",
          EtendoGoJwtServlet.maskEmail(account.getEmail()));
    } else {
      log.warn("Email verification token dropped because its mail could not be sent — "
          + "the account is left ungated rather than locked out");
    }
  }

  private void sendAuthEmailBestEffort(String contractName, Runnable sendAction) {
    try {
      sendAction.run();
    } catch (RuntimeException e) {
      log.warn("Transactional auth email {} failed without blocking account flow",
          contractName, e);
    }
  }

  /** Cryptographically random, URL-safe token for a mailed one-shot link (reset, verification). */
  static String generateSecureUrlToken() {
    byte[] token = new byte[32];
    new SecureRandom().nextBytes(token);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(token);
  }

  /** SHA-256 of a mailed token. Only the digest is ever persisted. */
  static String hashAuthToken(String token) {
    try {
      MessageDigest md = MessageDigest.getInstance(HASH_ALGORITHM);
      byte[] digest = md.digest(token.getBytes(StandardCharsets.UTF_8));
      return Base64.getEncoder().encodeToString(digest);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 not available", e);
    }
  }
}
