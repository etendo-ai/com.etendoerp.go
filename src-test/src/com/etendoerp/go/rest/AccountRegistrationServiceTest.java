/*
 *************************************************************************
 * The contents of this file are subject to the Etendo License
 * (the "License"), you may not use this file except in compliance
 * with the License.
 * You may obtain a copy of the License at
 * https://github.com/etendosoftware/etendo_core/blob/main/legal/Etendo_license.txt
 * Software distributed under the License is distributed on an
 * "AS IS" basis, WITHOUT WARRANTY OF ANY KIND, either express or
 * implied. See the License for the specific language governing rights
 * and limitations under the License.
 * All portions are Copyright (C) 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 *************************************************************************
 */
package com.etendoerp.go.rest;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Date;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import com.etendoerp.go.schemaforge.data.Account;
import com.etendoerp.go.supportaccess.SupportAccessGuard;

/**
 * The account rules shared by {@code /register} and the signup API (ETP-5847): the address states
 * the signup API reports and the mailed-token helpers. ETP-6782: and what registering an address
 * that is already taken mails to its owner. The verification issue/revert logic itself
 * is covered through {@code EtendoGoJwtServletTest}, which drives it via {@code /register}.
 *
 * @covers com.etendoerp.go.rest.AccountRegistrationService
 */
class AccountRegistrationServiceTest {

  private static final String EMAIL = "ana@empresa.es";
  private static final String VERIFY_LINK = "https://app.example.test/onboarding?loginToken=t";

  private final TransactionalAuthEmailSender emailSender = mock(TransactionalAuthEmailSender.class);
  private final AccountRegistrationService service = new AccountRegistrationService(emailSender);
  private final Account account = mock(Account.class);

  private MockedStatic<EtendoGoJwtDalHelper> dal;
  private MockedStatic<EmailVerificationDalHelper> verification;
  private MockedStatic<EtendoGoAuthLinkBuilder> links;

  @BeforeEach
  void mockStatics() {
    dal = mockStatic(EtendoGoJwtDalHelper.class);
    verification = mockStatic(EmailVerificationDalHelper.class);
    links = mockStatic(EtendoGoAuthLinkBuilder.class);
    links.when(() -> EtendoGoAuthLinkBuilder.loginLink(anyString())).thenReturn(VERIFY_LINK);
  }

  @AfterEach
  void closeStatics() {
    links.close();
    verification.close();
    dal.close();
  }

  @Test
  void anUnusedAddressIsAvailable() {
    assertEquals(AccountRegistrationService.EmailStatus.AVAILABLE, service.emailStatus(EMAIL));
  }

  @Test
  void anAccountOwingItsConfirmationIsPending() {
    dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountByEmail(EMAIL)).thenReturn(account);
    verification.when(() -> EmailVerificationDalHelper.isEmailVerificationPending(account))
        .thenReturn(true);

    assertEquals(AccountRegistrationService.EmailStatus.PENDING_VERIFICATION,
        service.emailStatus(EMAIL));
  }

  @Test
  void anAccountOwingNothingIsRegistered() {
    dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountByEmail(EMAIL)).thenReturn(account);

    assertEquals(AccountRegistrationService.EmailStatus.REGISTERED, service.emailStatus(EMAIL));
  }

  @Test
  void theSupportAddressIsRegisteredEvenThoughItsAccountIsHidden() {
    assertEquals(AccountRegistrationService.EmailStatus.REGISTERED,
        service.emailStatus(SupportAccessGuard.SUPPORT_ACCOUNT_EMAIL));
  }

  @Test
  void aMailedTokenIsUrlSafeAndHashesTheSameEveryTime() {
    String token = AccountRegistrationService.generateSecureUrlToken();

    // 32 random bytes, base64url without padding: nothing a URL would have to escape.
    assertEquals(43, token.length());
    assertEquals(true, token.matches("[A-Za-z0-9_-]+"));
    assertEquals(AccountRegistrationService.hashAuthToken(token),
        AccountRegistrationService.hashAuthToken(token));
  }

  // ----- ETP-6782: what registering a taken address mails to its owner

  private static Date expiryIssuedSecondsAgo(long secondsAgo) {
    return Date.from(Instant.now().plusSeconds(
        AccountRegistrationService.EMAIL_VERIFICATION_TTL_SECONDS - secondsAgo));
  }

  private void pendingAccountWithLinkIssuedSecondsAgo(long secondsAgo) {
    dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountByEmail(EMAIL)).thenReturn(account);
    verification.when(() -> EmailVerificationDalHelper.isEmailVerificationPending(account))
        .thenReturn(true);
    when(account.get(EtendoGoJwtDalHelper.PROPERTY_VERIFY_TOKEN_EXPIRES))
        .thenReturn(expiryIssuedSecondsAgo(secondsAgo));
    when(account.getEmail()).thenReturn(EMAIL);
  }

  @Test
  void aConfirmedAccountIsToldItAlreadyExistsOnce() {
    dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountByEmail(EMAIL)).thenReturn(account);

    service.notifyExistingRegistration(EMAIL, "es_ES");

    verify(emailSender, times(1)).sendAccountExists(account);
    verify(emailSender, never()).sendVerifyEmail(any(), anyString(), anyString(), any(), any());
  }

  @Test
  void anAccountThatPredatesTheConfirmationGateIsToldItAlreadyExists() {
    // No token and no verified date: it reads as REGISTERED, never as pending.
    dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountByEmail(EMAIL)).thenReturn(account);
    verification.when(() -> EmailVerificationDalHelper.isEmailVerificationPending(account))
        .thenReturn(false);

    service.notifyExistingRegistration(EMAIL, null);

    verify(emailSender).sendAccountExists(account);
    verification.verify(() -> EmailVerificationDalHelper.storeEmailVerifyToken(any(), any(), any()),
        never());
  }

  @Test
  void theSupportAddressIsNotLookedUpAndNothingIsSent() {
    service.notifyExistingRegistration(SupportAccessGuard.SUPPORT_ACCOUNT_EMAIL, "en_US");

    verifyNoInteractions(emailSender);
    dal.verify(() -> EtendoGoJwtDalHelper.findActiveAccountByEmail(anyString()), never());
  }

  @Test
  void anAddressThatIsFreeAfterAllSendsNothing() {
    // A race between the existence check and the notice: harmless.
    service.notifyExistingRegistration(EMAIL, null);

    verifyNoInteractions(emailSender);
  }

  @Test
  void aSenderThatFailsOrThrowsNeverChangesTheAnswer() {
    dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountByEmail(EMAIL)).thenReturn(account);
    when(emailSender.sendAccountExists(account)).thenReturn(false);
    assertDoesNotThrow(() -> service.notifyExistingRegistration(EMAIL, null));

    when(emailSender.sendAccountExists(account)).thenThrow(new IllegalStateException("provider"));
    assertDoesNotThrow(() -> service.notifyExistingRegistration(EMAIL, null));

    dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountByEmail(EMAIL))
        .thenThrow(new IllegalStateException("db"));
    assertDoesNotThrow(() -> service.notifyExistingRegistration(EMAIL, null));
  }

  @Test
  void repeatedAnonymousCallsLeaveALinkIssuedMinutesAgoAlone() {
    pendingAccountWithLinkIssuedSecondsAgo(60);

    for (int i = 0; i < 5; i++) {
      service.notifyExistingRegistration(EMAIL, "es_ES");
    }

    verification.verify(() -> EmailVerificationDalHelper.storeEmailVerifyToken(any(), any(), any()),
        never());
    verification.verify(() -> EmailVerificationDalHelper.restoreEmailVerifyToken(any(), any()),
        never());
    verifyNoInteractions(emailSender);
  }

  @Test
  void aThrottledSendAfterTheCooldownPutsTheEarlierLinkBack() {
    pendingAccountWithLinkIssuedSecondsAgo(20 * 60);
    EmailVerificationDalHelper.EmailVerifyTokenState earlier =
        mock(EmailVerificationDalHelper.EmailVerifyTokenState.class);
    when(earlier.hasToken()).thenReturn(true);
    verification.when(() -> EmailVerificationDalHelper.captureEmailVerifyToken(account))
        .thenReturn(earlier);
    // the contract's throttle answers 429, which the sender reports as "not accepted"
    when(emailSender.sendVerifyEmail(eq(account), anyString(), eq(VERIFY_LINK), any(), any(Date.class)))
        .thenReturn(false);

    service.notifyExistingRegistration(EMAIL, "es_ES");

    verification.verify(
        () -> EmailVerificationDalHelper.restoreEmailVerifyToken(account, earlier));
  }

  @Test
  void aFailingSendAfterTheCooldownPutsTheEarlierLinkBackAndThrowsNothing() {
    pendingAccountWithLinkIssuedSecondsAgo(20 * 60);
    EmailVerificationDalHelper.EmailVerifyTokenState earlier =
        mock(EmailVerificationDalHelper.EmailVerifyTokenState.class);
    when(earlier.hasToken()).thenReturn(true);
    verification.when(() -> EmailVerificationDalHelper.captureEmailVerifyToken(account))
        .thenReturn(earlier);
    when(emailSender.sendVerifyEmail(eq(account), anyString(), anyString(), any(), any(Date.class)))
        .thenThrow(new IllegalStateException("provider down"));

    assertDoesNotThrow(() -> service.notifyExistingRegistration(EMAIL, null));

    verification.verify(
        () -> EmailVerificationDalHelper.restoreEmailVerifyToken(account, earlier));
  }

  @Test
  void anAcceptedSendAfterTheCooldownKeepsTheReplacementLinkItMailed() {
    pendingAccountWithLinkIssuedSecondsAgo(20 * 60);
    when(emailSender.sendVerifyEmail(eq(account), anyString(), eq(VERIFY_LINK), eq("es_ES"),
        any(Date.class))).thenReturn(true);

    service.notifyExistingRegistration(EMAIL, "es_ES");

    ArgumentCaptor<String> mailedHash = ArgumentCaptor.forClass(String.class);
    verify(emailSender, times(1)).sendVerifyEmail(eq(account), mailedHash.capture(),
        eq(VERIFY_LINK), eq("es_ES"), any(Date.class));
    verification.verify(() -> EmailVerificationDalHelper.storeEmailVerifyToken(
        eq(account), eq(mailedHash.getValue()), any(Date.class)));
    verification.verify(() -> EmailVerificationDalHelper.restoreEmailVerifyToken(any(), any()),
        never());
    verify(emailSender, never()).sendAccountExists(any());
  }

  @Test
  void anExpiredLinkIsReplacedOnAnAnonymousRegistration() {
    dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountByEmail(EMAIL)).thenReturn(account);
    verification.when(() -> EmailVerificationDalHelper.isEmailVerificationPending(account))
        .thenReturn(true);
    when(account.get(EtendoGoJwtDalHelper.PROPERTY_VERIFY_TOKEN_EXPIRES))
        .thenReturn(Date.from(Instant.now().minusSeconds(3600)));
    when(emailSender.sendVerifyEmail(eq(account), anyString(), anyString(), isNull(),
        any(Date.class))).thenReturn(true);

    service.notifyExistingRegistration(EMAIL, null);

    verify(emailSender, times(1)).sendVerifyEmail(eq(account), anyString(), anyString(), isNull(),
        any(Date.class));
  }

  @Test
  void theCooldownIsDecidedFromTheStoredExpiryAndTheTokenTtl() {
    Instant now = Instant.parse("2026-12-21T12:00:00Z");
    long ttl = AccountRegistrationService.EMAIL_VERIFICATION_TTL_SECONDS;
    long cooldown = AccountRegistrationService.ANONYMOUS_REISSUE_COOLDOWN_SECONDS;

    // no expiry on record: nothing to protect
    when(account.get(EtendoGoJwtDalHelper.PROPERTY_VERIFY_TOKEN_EXPIRES)).thenReturn(null);
    assertTrue(service.anonymousReissueAllowed(account, now));

    // already expired (and exactly now): nothing to protect
    when(account.get(EtendoGoJwtDalHelper.PROPERTY_VERIFY_TOKEN_EXPIRES))
        .thenReturn(Date.from(now.minusSeconds(1)));
    assertTrue(service.anonymousReissueAllowed(account, now));
    when(account.get(EtendoGoJwtDalHelper.PROPERTY_VERIFY_TOKEN_EXPIRES)).thenReturn(Date.from(now));
    assertTrue(service.anonymousReissueAllowed(account, now));

    // issued one second inside the cooldown: left alone
    when(account.get(EtendoGoJwtDalHelper.PROPERTY_VERIFY_TOKEN_EXPIRES))
        .thenReturn(Date.from(now.plusSeconds(ttl - cooldown + 1)));
    assertFalse(service.anonymousReissueAllowed(account, now));

    // issued exactly one cooldown ago: may be replaced
    when(account.get(EtendoGoJwtDalHelper.PROPERTY_VERIFY_TOKEN_EXPIRES))
        .thenReturn(Date.from(now.plusSeconds(ttl - cooldown)));
    assertTrue(service.anonymousReissueAllowed(account, now));

    // the cooldown is the verify-email throttle window
    assertEquals(900L, cooldown);
  }
}
