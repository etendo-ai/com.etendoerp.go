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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.BufferedReader;
import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicLong;

import javax.servlet.http.Cookie;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.codehaus.jettison.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.mockito.InOrder;
import org.mockito.MockedStatic;
import org.openbravo.dal.core.OBContext;

import com.etendoerp.go.featureflags.GoFeatureFlags;
import com.etendoerp.go.hubspot.HubSpotOutbox;
import com.etendoerp.go.schemaforge.data.Account;
import com.etendoerp.go.session.GoSessionRecord;
import com.etendoerp.go.session.GoSessionRoleReconciler;
import com.etendoerp.go.session.GoSessionSecurity;
import com.etendoerp.go.session.InMemoryGoSessionStore;
import com.etendoerp.go.session.GoSessionService;
import com.etendoerp.go.session.IssuedGoSession;
import com.etendoerp.go.session.SessionRoleRevokedException;
import org.codehaus.jettison.json.JSONArray;
import org.mockito.ArgumentCaptor;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.access.Role;
import org.openbravo.model.ad.access.User;
import com.auth0.jwt.interfaces.Claim;
import com.auth0.jwt.interfaces.DecodedJWT;
import com.smf.securewebservices.utils.SecureWebServicesUtils;

/**
 * Unit tests for the {@code /sws/go/session} endpoints (ETP-4575, slice 4a.i). {@link GoSessionService}
 * is mocked and {@code OBContext}/{@code EtendoGoJwtDalHelper} are statically stubbed, so these run
 * fast with no database — the servlet wiring (routing → service → cookie/CSRF/response envelope) is
 * what's under test. DB-level store behavior is covered by {@code JdbcGoSessionStoreIntegrationTest}.
 *
 * @covers com.etendoerp.go.rest.EtendoGoJwtServlet
 */
public class GoSessionEndpointsTest {

  private static final String ORIGIN = "https://app.example.test";
  private static final String EMAIL = "user@example.test";
  private static final String PASSWORD = "Str0ng!Passw0rd";
  private static final String CSRF = "csrf-token-value-123456";
  private static final String LOGIN_LINK = "https://app.example.test/onboarding?loginToken=tok";

  private final GoSessionService goSessionService = mock(GoSessionService.class);
  private final EtendoGoSsoProviderRegistry ssoRegistry = mock(EtendoGoSsoProviderRegistry.class);
  private final EtendoGoJwtServlet servlet = new EtendoGoJwtServlet(
      mock(TransactionalAuthEmailSender.class), ssoRegistry, goSessionService);
  // ETP-5395 — the restore reconciles the session role against the database; these tests have
  // none, so by default the reconciler reports the role as still valid (a no-op).
  private final GoSessionRoleReconciler roleReconciler = mock(GoSessionRoleReconciler.class);

  @Before
  public void injectRoleReconciler() {
    servlet.sessionRoleReconciler = roleReconciler;
  }

  @Test
  public void createSetsHostCookieAndDoesNotLeakTokenInBody() throws Exception {
    Account account = mock(Account.class);
    when(account.getId()).thenReturn("ACC1");
    when(account.getEmail()).thenReturn(EMAIL);
    when(account.getName()).thenReturn("User");
    when(account.getPasswordHash()).thenReturn(storedHash(PASSWORD));

    IssuedGoSession issued = new IssuedGoSession(
        "sess-token-xyz", "refresh-abc", "csrf-xyz", new GoSessionRecord());
    when(goSessionService.create(eq("ACC1"), eq("password"), any(), any())).thenReturn(issued);

    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EtendoGoJwtDalHelper> dal = mockStatic(EtendoGoJwtDalHelper.class)) {
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountByEmail(EMAIL)).thenReturn(account);
      dal.when(() -> EtendoGoJwtDalHelper.hasLocalPassword(account)).thenReturn(true);

      servlet.doPost(jsonPost("/session", new JSONObject().put("email", EMAIL).put("password", PASSWORD)),
          resp.response);
    }

    assertEquals(200, resp.status);
    String setCookie = resp.cookie(GoSessionSecurity.COOKIE_NAME);
    assertNotNull(setCookie);
    assertNotNull("refresh cookie must be set too", resp.cookie(GoSessionSecurity.REFRESH_COOKIE_NAME));
    assertTrue(setCookie.startsWith(GoSessionSecurity.COOKIE_NAME + "=sess-token-xyz"));
    assertTrue(setCookie.contains("HttpOnly"));
    assertTrue(setCookie.contains("Secure"));
    assertEquals("no-store", resp.headers.get("Cache-Control"));

    JSONObject body = new JSONObject(resp.body.toString());
    assertFalse("session token must NOT be in the body", body.has("token"));
    assertEquals("csrf-xyz", body.getString("csrfToken"));
    assertTrue(body.has("account"));
  }

  @Test
  public void createWithInvalidCredentialsReturns401() throws Exception {
    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EtendoGoJwtDalHelper> dal = mockStatic(EtendoGoJwtDalHelper.class)) {
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountByEmail(EMAIL)).thenReturn(null);

      servlet.doPost(jsonPost("/session", new JSONObject().put("email", EMAIL).put("password", PASSWORD)),
          resp.response);
    }

    assertEquals(401, resp.status);
    assertEquals("INVALID_CREDENTIALS",
        new JSONObject(resp.body.toString()).getJSONObject("error").getString("code"));
    verify(goSessionService, never()).create(anyString(), anyString(), any(), any());
  }

  @Test
  public void createWithWrongPasswordReturns401WithCode() throws Exception {
    Account account = mock(Account.class);
    when(account.getPasswordHash()).thenReturn(storedHash(PASSWORD));

    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EtendoGoJwtDalHelper> dal = mockStatic(EtendoGoJwtDalHelper.class)) {
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountByEmail(EMAIL)).thenReturn(account);
      dal.when(() -> EtendoGoJwtDalHelper.hasLocalPassword(account)).thenReturn(true);

      servlet.doPost(jsonPost("/session",
          new JSONObject().put("email", EMAIL).put("password", PASSWORD + "-wrong")), resp.response);
    }

    assertEquals(401, resp.status);
    assertEquals("INVALID_CREDENTIALS",
        new JSONObject(resp.body.toString()).getJSONObject("error").getString("code"));
    verify(goSessionService, never()).create(anyString(), anyString(), any(), any());
  }

  // ETP-6781 — the pentest's manual check: wrong passwords, then the correct one.

  @Test
  public void createIsRefusedWith429AfterRepeatedWrongPasswordsEvenForTheCorrectOne()
      throws Exception {
    servlet.loginAttemptLimiter = new LoginAttemptLimiter(
        Clock.fixed(Instant.parse("2026-12-21T10:00:00Z"),
            ZoneOffset.UTC));
    Account account = mock(Account.class);
    when(account.getId()).thenReturn("ACC1");
    when(account.getPasswordHash()).thenReturn(storedHash(PASSWORD));

    List<CapturedResponse> answers = new ArrayList<>();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EtendoGoJwtDalHelper> dal = mockStatic(EtendoGoJwtDalHelper.class)) {
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountByEmail(EMAIL)).thenReturn(account);
      dal.when(() -> EtendoGoJwtDalHelper.hasLocalPassword(account)).thenReturn(true);

      for (int i = 0; i < LoginAttemptLimiter.ACCOUNT_FREE_FAILURES; i++) {
        CapturedResponse wrong = new CapturedResponse();
        servlet.doPost(jsonPost("/session",
            new JSONObject().put("email", EMAIL).put("password", PASSWORD + "-wrong")),
            wrong.response);
        answers.add(wrong);
      }
      CapturedResponse correct = new CapturedResponse();
      servlet.doPost(jsonPost("/session",
          new JSONObject().put("email", EMAIL).put("password", PASSWORD)), correct.response);
      answers.add(correct);
    }

    for (int i = 0; i < LoginAttemptLimiter.ACCOUNT_FREE_FAILURES; i++) {
      assertEquals(401, answers.get(i).status);
    }
    CapturedResponse last = answers.get(answers.size() - 1);
    assertEquals(429, last.status);
    assertEquals("LOGIN_RATE_LIMITED",
        new JSONObject(last.body.toString()).getJSONObject("error").getString("code"));
    assertEquals("30", last.headers.get("Retry-After"));
    verify(goSessionService, never()).create(anyString(), anyString(), any(), any());
  }

  @Test
  public void createWithCorrectPasswordAfterTheLockExpiresReturns200() throws Exception {
    AtomicLong millis =
        new AtomicLong(1_000_000L);
    servlet.loginAttemptLimiter = new LoginAttemptLimiter(new Clock() {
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
        return Instant.ofEpochMilli(millis.get());
      }
    });
    Account account = mock(Account.class);
    when(account.getId()).thenReturn("ACC1");
    when(account.getEmail()).thenReturn(EMAIL);
    when(account.getName()).thenReturn("User");
    when(account.getPasswordHash()).thenReturn(storedHash(PASSWORD));
    when(goSessionService.create(eq("ACC1"), eq("password"), any(), any())).thenReturn(
        new IssuedGoSession("sess", "refresh", "csrf", new GoSessionRecord()));

    CapturedResponse afterLock = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EtendoGoJwtDalHelper> dal = mockStatic(EtendoGoJwtDalHelper.class)) {
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountByEmail(EMAIL)).thenReturn(account);
      dal.when(() -> EtendoGoJwtDalHelper.hasLocalPassword(account)).thenReturn(true);
      for (int i = 0; i < LoginAttemptLimiter.ACCOUNT_FREE_FAILURES; i++) {
        servlet.doPost(jsonPost("/session",
            new JSONObject().put("email", EMAIL).put("password", "bad")),
            new CapturedResponse().response);
      }
      millis.addAndGet(LoginAttemptLimiter.ACCOUNT_BASE_LOCK.toMillis() + 1);
      servlet.doPost(jsonPost("/session",
          new JSONObject().put("email", EMAIL).put("password", PASSWORD)), afterLock.response);
    }

    assertEquals(200, afterLock.status);
  }

  @Test
  public void aPasswordResetLiftsTheAccountLock() throws Exception {
    servlet.loginAttemptLimiter = new LoginAttemptLimiter(
        Clock.fixed(Instant.parse("2026-12-21T10:00:00Z"), ZoneOffset.UTC));
    Account account = mock(Account.class);
    when(account.getId()).thenReturn("ACC1");
    when(account.getEmail()).thenReturn("User@Example.Test");
    when(account.getPasswordHash()).thenReturn(storedHash(PASSWORD));
    when(goSessionService.create(eq("ACC1"), eq("password"), any(), any())).thenReturn(
        new IssuedGoSession("sess", "refresh", "csrf", new GoSessionRecord()));

    CapturedResponse reset = new CapturedResponse();
    CapturedResponse after = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EtendoGoJwtDalHelper> dal = mockStatic(EtendoGoJwtDalHelper.class)) {
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountByEmail(EMAIL)).thenReturn(account);
      dal.when(() -> EtendoGoJwtDalHelper.hasLocalPassword(account)).thenReturn(true);
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountByResetTokenHash(anyString(), any()))
          .thenReturn(account);
      for (int i = 0; i < LoginAttemptLimiter.ACCOUNT_FREE_FAILURES; i++) {
        servlet.doPost(jsonPost("/session",
            new JSONObject().put("email", EMAIL).put("password", "bad")),
            new CapturedResponse().response);
      }
      servlet.doPost(jsonPost("/password-reset/confirm",
          new JSONObject().put("token", "reset-token").put("password", PASSWORD)),
          reset.response);
      servlet.doPost(jsonPost("/session",
          new JSONObject().put("email", EMAIL).put("password", PASSWORD)), after.response);
    }

    assertEquals(200, reset.status);
    assertEquals(200, after.status);
  }

  @Test
  public void unknownEmailIsLockedLikeARealOneAndLoginSharesTheLimiter() throws Exception {
    servlet.loginAttemptLimiter = new LoginAttemptLimiter();
    int[] statuses = new int[LoginAttemptLimiter.ACCOUNT_FREE_FAILURES + 1];
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EtendoGoJwtDalHelper> dal = mockStatic(EtendoGoJwtDalHelper.class)) {
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountByEmail(anyString())).thenReturn(null);
      for (int i = 0; i < statuses.length; i++) {
        CapturedResponse resp = new CapturedResponse();
        // Alternate the endpoints and the email's case/whitespace: one counter for all.
        servlet.doPost(jsonPost(i % 2 == 0 ? "/session" : "/login",
            new JSONObject().put("email", i % 2 == 0 ? " User@Example.Test " : EMAIL)
                .put("password", "bad")), resp.response);
        statuses[i] = resp.status;
      }
    }
    for (int i = 0; i < LoginAttemptLimiter.ACCOUNT_FREE_FAILURES; i++) {
      assertEquals(401, statuses[i]);
    }
    assertEquals(429, statuses[LoginAttemptLimiter.ACCOUNT_FREE_FAILURES]);
  }

  @Test
  public void aBlockedIpRefusesAnAccountThatNeverFailed() throws Exception {
    servlet.loginAttemptLimiter = new LoginAttemptLimiter();
    int status;
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EtendoGoJwtDalHelper> dal = mockStatic(EtendoGoJwtDalHelper.class)) {
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountByEmail(anyString())).thenReturn(null);
      for (int i = 0; i < LoginAttemptLimiter.IP_MAX_FAILURES; i++) {
        HttpServletRequest req = jsonPost("/session",
            new JSONObject().put("email", "victim" + i + "@example.test").put("password", "bad"));
        when(req.getRemoteAddr()).thenReturn("203.0.113.9");
        servlet.doPost(req, new CapturedResponse().response);
      }
      HttpServletRequest fresh = jsonPost("/session",
          new JSONObject().put("email", "fresh@example.test").put("password", "bad"));
      when(fresh.getRemoteAddr()).thenReturn("203.0.113.9");
      CapturedResponse resp = new CapturedResponse();
      servlet.doPost(fresh, resp.response);
      status = resp.status;
    }
    assertEquals(429, status);
  }

  @Test
  public void aLookupFailureLeavesNoAttemptInFlight() throws Exception {
    servlet.loginAttemptLimiter = new LoginAttemptLimiter();
    int[] statuses = new int[LoginAttemptLimiter.ACCOUNT_FREE_FAILURES + 1];
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EtendoGoJwtDalHelper> dal = mockStatic(EtendoGoJwtDalHelper.class)) {
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountByEmail(EMAIL))
          .thenThrow(new IllegalStateException("db down"));
      CapturedResponse boom = new CapturedResponse();
      servlet.doPost(jsonPost("/session",
          new JSONObject().put("email", EMAIL).put("password", "bad")), boom.response);
      assertEquals(500, boom.status);

      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountByEmail(EMAIL)).thenReturn(null);
      for (int i = 0; i < statuses.length; i++) {
        CapturedResponse resp = new CapturedResponse();
        servlet.doPost(jsonPost("/session",
            new JSONObject().put("email", EMAIL).put("password", "bad")), resp.response);
        statuses[i] = resp.status;
      }
    }
    for (int i = 0; i < LoginAttemptLimiter.ACCOUNT_FREE_FAILURES; i++) {
      assertEquals("the server error must not count as a failure", 401, statuses[i]);
    }
    assertEquals(429, statuses[LoginAttemptLimiter.ACCOUNT_FREE_FAILURES]);
  }

  @Test
  public void createWithMissingFieldsReturns400WithCode() throws Exception {
    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class)) {
      servlet.doPost(jsonPost("/session", new JSONObject().put("email", EMAIL)), resp.response);
    }

    assertEquals(400, resp.status);
    assertEquals("LOGIN_MISSING_FIELDS",
        new JSONObject(resp.body.toString()).getJSONObject("error").getString("code"));
    verify(goSessionService, never()).create(anyString(), anyString(), any(), any());
  }

  // ETP-5847 — POST /session/link: the signup API's one-time login link.

  @Test
  public void loginLinkSpendsTheLinkAndOpensALinkSession() throws Exception {
    Account account = mock(Account.class);
    when(account.getId()).thenReturn("ACC1");
    when(account.getEmail()).thenReturn(EMAIL);
    IssuedGoSession issued = new IssuedGoSession(
        "sess-token-xyz", "refresh-abc", "csrf-xyz", new GoSessionRecord());
    when(goSessionService.create(eq("ACC1"), eq("link"), any(), any())).thenReturn(issued);

    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EtendoGoJwtDalHelper> dal = mockStatic(EtendoGoJwtDalHelper.class);
        MockedStatic<SignupAccountDalHelper> signup = mockStatic(SignupAccountDalHelper.class)) {
      signup.when(() -> SignupAccountDalHelper.findAccountByLoginLinkHash(
          eq(AccountRegistrationService.hashAuthToken("link-token")), any())).thenReturn(account);
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountById("ACC1")).thenReturn(account);
      signup.when(() -> SignupAccountDalHelper.environmentUserId(account)).thenReturn("USER1");

      servlet.doPost(jsonPost("/session/link", new JSONObject().put("token", "link-token")),
          resp.response);

      signup.verify(() -> SignupAccountDalHelper.consumeLoginLink(eq(account), any()));
    }

    assertEquals(200, resp.status);
    assertNotNull(resp.cookie(GoSessionSecurity.COOKIE_NAME));
    JSONObject body = new JSONObject(resp.body.toString());
    assertEquals("csrf-xyz", body.getString("csrfToken"));
    assertEquals("USER1", body.getJSONObject("environment").getString("userId"));
    assertFalse("session token must NOT be in the body", body.has("token"));
  }

  @Test
  public void aLoginLinkThatConfirmsTheAddressReportsTheAccountToHubSpot() throws Exception {
    // ETP-6082: since ETP-6081 the welcome mail carries this link, so following it is how most
    // sign-ups confirm their address, and so become a HubSpot lead.
    Account account = mock(Account.class);
    when(account.getId()).thenReturn("ACC1");
    when(goSessionService.create(eq("ACC1"), eq("link"), any(), any())).thenReturn(
        new IssuedGoSession("sess", "refresh", "csrf", new GoSessionRecord()));

    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EtendoGoJwtDalHelper> dal = mockStatic(EtendoGoJwtDalHelper.class);
        MockedStatic<SignupAccountDalHelper> signup = mockStatic(SignupAccountDalHelper.class);
        MockedStatic<EmailVerificationDalHelper> verify =
            mockStatic(EmailVerificationDalHelper.class);
        MockedStatic<EtendoGoDalHelper> commit = mockStatic(EtendoGoDalHelper.class);
        MockedStatic<HubSpotOutbox> hubSpot = mockStatic(HubSpotOutbox.class)) {
      signup.when(() -> SignupAccountDalHelper.findAccountByLoginLinkHash(anyString(), any()))
          .thenReturn(account);
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountById("ACC1")).thenReturn(account);
      verify.when(() -> EmailVerificationDalHelper.isEmailVerificationPending(account))
          .thenReturn(true);

      servlet.doPost(jsonPost("/session/link", new JSONObject().put("token", "link-token")),
          new CapturedResponse().response);

      hubSpot.verify(() -> HubSpotOutbox.accountCreated(account));
    }
  }

  @Test
  public void aLoginLinkOfAnAlreadyConfirmedAccountReportsNothing() throws Exception {
    Account account = mock(Account.class);
    when(account.getId()).thenReturn("ACC1");
    when(goSessionService.create(eq("ACC1"), eq("link"), any(), any())).thenReturn(
        new IssuedGoSession("sess", "refresh", "csrf", new GoSessionRecord()));

    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EtendoGoJwtDalHelper> dal = mockStatic(EtendoGoJwtDalHelper.class);
        MockedStatic<SignupAccountDalHelper> signup = mockStatic(SignupAccountDalHelper.class);
        MockedStatic<EmailVerificationDalHelper> verify =
            mockStatic(EmailVerificationDalHelper.class);
        MockedStatic<HubSpotOutbox> hubSpot = mockStatic(HubSpotOutbox.class)) {
      signup.when(() -> SignupAccountDalHelper.findAccountByLoginLinkHash(anyString(), any()))
          .thenReturn(account);
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountById("ACC1")).thenReturn(account);

      servlet.doPost(jsonPost("/session/link", new JSONObject().put("token", "link-token")),
          new CapturedResponse().response);

      hubSpot.verify(() -> HubSpotOutbox.accountCreated(any()), never());
    }
  }

  // ===================== ETP-6778: confirming the address ends the sign-up sessions =====================
  // These run the REAL GoSessionService over an in-memory store (no mock of the service), so they
  // prove the attacker's session stops resolving, not just that a method was called.

  private static final String ATTACKER_ACCOUNT = "ACC-PENDING";

  private Account pendingAccount() {
    Account account = mock(Account.class);
    when(account.getId()).thenReturn(ATTACKER_ACCOUNT);
    when(account.getEmail()).thenReturn(EMAIL);
    when(account.getName()).thenReturn("Owner");
    return account;
  }

  private static void recordOrder(List<String> events, String event,
      MockedStatic<EmailVerificationDalHelper> verify) {
    verify.when(() -> EmailVerificationDalHelper.dropUnprovenCredentials(any(), any()))
        .thenAnswer(inv -> {
          events.add(event);
          return null;
        });
  }

  private static EtendoGoJwtServlet servletOver(GoSessionService sessions,
      EtendoGoSsoProviderRegistry registry) {
    return new EtendoGoJwtServlet(mock(TransactionalAuthEmailSender.class), registry, sessions);
  }

  @Test
  public void aSignUpSessionDiesWhenTheOwnerFollowsTheLoginLink() throws Exception {
    GoSessionService sessions = new GoSessionService(new InMemoryGoSessionStore());
    IssuedGoSession attacker = sessions.create(ATTACKER_ACCOUNT, "register", "attacker-ua", null);
    IssuedGoSession bystander = sessions.create("ACC-OTHER", "password", null, null);
    EtendoGoJwtServlet linkServlet = servletOver(sessions, ssoRegistry);
    Account account = pendingAccount();
    CapturedResponse resp = new CapturedResponse();
    List<String> events = new ArrayList<>();

    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EtendoGoJwtDalHelper> dal = mockStatic(EtendoGoJwtDalHelper.class);
        MockedStatic<SignupAccountDalHelper> signup = mockStatic(SignupAccountDalHelper.class);
        MockedStatic<EmailVerificationDalHelper> verify =
            mockStatic(EmailVerificationDalHelper.class);
        MockedStatic<EtendoGoDalHelper> commit = mockStatic(EtendoGoDalHelper.class);
        MockedStatic<HubSpotOutbox> hubSpot = mockStatic(HubSpotOutbox.class)) {
      signup.when(() -> SignupAccountDalHelper.findAccountByLoginLinkHash(anyString(), any()))
          .thenReturn(account);
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountById(ATTACKER_ACCOUNT))
          .thenReturn(account);
      verify.when(() -> EmailVerificationDalHelper.isEmailVerificationPending(account))
          .thenReturn(true);
      recordOrder(events, "drop", verify);
      signup.when(() -> SignupAccountDalHelper.consumeLoginLink(any(), any())).thenAnswer(inv -> {
        events.add("consume");
        return null;
      });

      linkServlet.doPost(jsonPost("/session/link", new JSONObject().put("token", "link-token")),
          resp.response);

      // The password and legacy token go first, then the link is consumed (same transaction).
      assertEquals(java.util.List.of("drop", "consume"), events);
    }

    assertEquals(200, resp.status);
    assertNull("the attacker's registration session must be dead", sessions.resolve(
        attacker.getSessionToken()));
    assertNull("and so must its refresh token", sessions.refresh(attacker.getRefreshToken()));
    assertNotNull("another account is untouched", sessions.resolve(bystander.getSessionToken()));
    String newSessionCookie = resp.cookie(GoSessionSecurity.COOKIE_NAME);
    assertNotNull("the owner who clicked is signed in", newSessionCookie);
    String newToken = newSessionCookie.substring((GoSessionSecurity.COOKIE_NAME + "=").length(),
        newSessionCookie.indexOf(';'));
    assertNotNull(sessions.resolve(newToken));
  }

  @Test
  public void aSignUpSessionDiesWhenTheAddressIsConfirmedByMail() throws Exception {
    GoSessionService sessions = new GoSessionService(new InMemoryGoSessionStore());
    IssuedGoSession attacker = sessions.create(ATTACKER_ACCOUNT, "register", null, null);
    EtendoGoJwtServlet verifyServlet = servletOver(sessions, ssoRegistry);
    Account account = pendingAccount();
    CapturedResponse resp = new CapturedResponse();
    List<String> events = new ArrayList<>();

    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EmailVerificationDalHelper> verify =
            mockStatic(EmailVerificationDalHelper.class);
        MockedStatic<EtendoGoDalHelper> commit = mockStatic(EtendoGoDalHelper.class);
        MockedStatic<HubSpotOutbox> hubSpot = mockStatic(HubSpotOutbox.class)) {
      verify.when(() -> EmailVerificationDalHelper.findAccountByVerifyTokenHash(anyString(),
          any())).thenReturn(account);
      verify.when(() -> EmailVerificationDalHelper.isEmailVerified(account)).thenReturn(false);
      recordOrder(events, "drop", verify);
      verify.when(() -> EmailVerificationDalHelper.consumeEmailVerification(any(), any(), any()))
          .thenAnswer(inv -> {
            events.add("consume");
            return null;
          });

      verifyServlet.doPost(jsonPost("/verify-email", new JSONObject().put("token", "tok")),
          resp.response);

      assertEquals(java.util.List.of("drop", "consume"), events);
    }

    assertEquals(200, resp.status);
    assertNull(sessions.resolve(attacker.getSessionToken()));
  }

  @Test
  public void aSignUpSessionDiesWhenTheAddressIsConfirmedBySso() throws Exception {
    GoSessionService sessions = new GoSessionService(new InMemoryGoSessionStore());
    IssuedGoSession attacker = sessions.create(ATTACKER_ACCOUNT, "register", null, null);
    EtendoGoSsoProviderRegistry registry = mock(EtendoGoSsoProviderRegistry.class);
    EtendoGoSsoAssertion assertion = mock(EtendoGoSsoAssertion.class);
    when(assertion.getProvider()).thenReturn("google");
    when(assertion.getSubject()).thenReturn("sub-1");
    when(assertion.getEmail()).thenReturn(EMAIL);
    when(assertion.getName()).thenReturn("Owner");
    when(registry.verify(eq("google"), any(), anyString())).thenReturn(assertion);
    EtendoGoJwtServlet ssoServlet = servletOver(sessions, registry);
    Account account = pendingAccount();
    CapturedResponse resp = new CapturedResponse();
    List<String> events = new ArrayList<>();

    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EtendoGoJwtDalHelper> dal = mockStatic(EtendoGoJwtDalHelper.class);
        MockedStatic<EmailVerificationDalHelper> verify =
            mockStatic(EmailVerificationDalHelper.class);
        MockedStatic<EtendoGoDalHelper> commit = mockStatic(EtendoGoDalHelper.class);
        MockedStatic<HubSpotOutbox> hubSpot = mockStatic(HubSpotOutbox.class)) {
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountBySsoIdentity("google", "sub-1"))
          .thenReturn(account);
      verify.when(() -> EmailVerificationDalHelper.isEmailVerificationPending(account))
          .thenReturn(true);

      recordOrder(events, "drop", verify);
      dal.when(() -> EtendoGoJwtDalHelper.updateSsoSession(any(), any(), any(), any()))
          .thenAnswer(inv -> {
            events.add("update");
            return null;
          });

      ssoServlet.doPost(jsonPost("/session/sso/google",
          new JSONObject().put("credential", "google-id-token")), resp.response);

      assertEquals(java.util.List.of("drop", "update"), events);
    }

    assertEquals(200, resp.status);
    assertNull(sessions.resolve(attacker.getSessionToken()));
    String cookie = resp.cookie(GoSessionSecurity.COOKIE_NAME);
    assertNotNull("the SSO user is signed in", cookie);
    assertNotNull(sessions.resolve(cookie.substring((GoSessionSecurity.COOKIE_NAME + "=").length(),
        cookie.indexOf(';'))));
  }

  @Test
  public void aLoginLinkOfAnAlreadyConfirmedAccountKeepsTheOtherSessions() throws Exception {
    // Edge case: a signup-API link of a confirmed account is not a confirmation.
    GoSessionService sessions = new GoSessionService(new InMemoryGoSessionStore());
    IssuedGoSession existing = sessions.create(ATTACKER_ACCOUNT, "password", null, null);
    EtendoGoJwtServlet linkServlet = servletOver(sessions, ssoRegistry);
    Account account = pendingAccount();

    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EtendoGoJwtDalHelper> dal = mockStatic(EtendoGoJwtDalHelper.class);
        MockedStatic<SignupAccountDalHelper> signup = mockStatic(SignupAccountDalHelper.class);
        MockedStatic<EmailVerificationDalHelper> verify =
            mockStatic(EmailVerificationDalHelper.class);
        MockedStatic<HubSpotOutbox> hubSpot = mockStatic(HubSpotOutbox.class)) {
      signup.when(() -> SignupAccountDalHelper.findAccountByLoginLinkHash(anyString(), any()))
          .thenReturn(account);
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountById(ATTACKER_ACCOUNT))
          .thenReturn(account);

      linkServlet.doPost(jsonPost("/session/link", new JSONObject().put("token", "link-token")),
          new CapturedResponse().response);

      verify.verify(() -> EmailVerificationDalHelper.dropUnprovenCredentials(any(), any()),
          never());
    }

    assertNotNull(sessions.resolve(existing.getSessionToken()));
  }

  @Test
  public void reClickingAConfirmationLinkKeepsTheSessionsOpenedAfterIt() throws Exception {
    // Edge case: /verify-email on an address that is already proven revokes and drops nothing.
    GoSessionService sessions = new GoSessionService(new InMemoryGoSessionStore());
    IssuedGoSession laterSession = sessions.create(ATTACKER_ACCOUNT, "password", null, null);
    EtendoGoJwtServlet verifyServlet = servletOver(sessions, ssoRegistry);
    Account account = pendingAccount();
    CapturedResponse resp = new CapturedResponse();

    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EmailVerificationDalHelper> verify =
            mockStatic(EmailVerificationDalHelper.class)) {
      verify.when(() -> EmailVerificationDalHelper.findAccountByVerifyTokenHash(anyString(),
          any())).thenReturn(account);
      verify.when(() -> EmailVerificationDalHelper.isEmailVerified(account)).thenReturn(true);

      verifyServlet.doPost(jsonPost("/verify-email", new JSONObject().put("token", "tok")),
          resp.response);

      verify.verify(() -> EmailVerificationDalHelper.dropUnprovenCredentials(any(), any()),
          never());
    }

    assertEquals(200, resp.status);
    assertNotNull(sessions.resolve(laterSession.getSessionToken()));
  }

  @Test
  public void anInvalidConfirmationTokenRevokesNothing() throws Exception {
    // The endpoints are public: a wrong token must never become a remote sign-out.
    GoSessionService sessions = new GoSessionService(new InMemoryGoSessionStore());
    IssuedGoSession existing = sessions.create(ATTACKER_ACCOUNT, "password", null, null);
    EtendoGoJwtServlet servletUnderTest = servletOver(sessions, ssoRegistry);

    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EmailVerificationDalHelper> verify =
            mockStatic(EmailVerificationDalHelper.class);
        MockedStatic<SignupAccountDalHelper> signup = mockStatic(SignupAccountDalHelper.class)) {
      verify.when(() -> EmailVerificationDalHelper.findAccountByVerifyTokenHash(anyString(),
          any())).thenReturn(null);
      signup.when(() -> SignupAccountDalHelper.findAccountByLoginLinkHash(anyString(), any()))
          .thenReturn(null);

      servletUnderTest.doPost(jsonPost("/verify-email", new JSONObject().put("token", "bad")),
          new CapturedResponse().response);
      servletUnderTest.doPost(jsonPost("/session/link", new JSONObject().put("token", "bad")),
          new CapturedResponse().response);

      verify.verify(() -> EmailVerificationDalHelper.dropUnprovenCredentials(any(), any()),
          never());
    }

    assertNotNull(sessions.resolve(existing.getSessionToken()));
  }

  @Test
  public void anUnknownOrSpentLoginLinkOpensNoSession() throws Exception {
    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<SignupAccountDalHelper> signup = mockStatic(SignupAccountDalHelper.class)) {
      servlet.doPost(jsonPost("/session/link", new JSONObject().put("token", "spent")),
          resp.response);

      signup.verify(() -> SignupAccountDalHelper.consumeLoginLink(any(), any()), never());
    }

    assertEquals(400, resp.status);
    assertEquals("LOGIN_LINK_INVALID",
        new JSONObject(resp.body.toString()).getJSONObject("error").getString("code"));
    verify(goSessionService, never()).create(anyString(), anyString(), any(), any());
  }

  @Test
  public void aLoginLinkCallWithoutATokenIsABadRequest() throws Exception {
    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class)) {
      servlet.doPost(jsonPost("/session/link", new JSONObject()), resp.response);
    }

    assertEquals(400, resp.status);
    verify(goSessionService, never()).create(anyString(), anyString(), any(), any());
  }

  @Test
  public void createWithMissingFieldsReturns400() throws Exception {
    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class)) {
      servlet.doPost(jsonPost("/session", new JSONObject().put("email", EMAIL)), resp.response);
    }
    assertEquals(400, resp.status);
  }

  /** Posts one {@code /session/register} for {@code email} from {@code remoteAddr}. */
  private CapturedResponse registerFrom(String remoteAddr, String email) throws Exception {
    Account account = mock(Account.class);
    when(account.getId()).thenReturn("ACC-" + email);
    when(account.getEmail()).thenReturn(email);
    when(account.getName()).thenReturn("User");
    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EtendoGoJwtDalHelper> dal = mockStatic(EtendoGoJwtDalHelper.class)) {
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountByEmail(anyString())).thenReturn(null);
      dal.when(() -> EtendoGoJwtDalHelper.createAccount(anyString(), any(), anyString(),
          anyString())).thenReturn(account);
      HttpServletRequest req = jsonPost("/session/register", new JSONObject()
          .put("email", email)
          .put("name", "User"));
      when(req.getRemoteAddr()).thenReturn(remoteAddr);
      servlet.doPost(req, resp.response);
    }
    return resp;
  }

  @Test
  public void registrationsBeyondTheIpBudgetAreRefusedWith429() throws Exception {
    // ETP-6780 (pentest PR291026.1 M2): 8 registrations in a row were all accepted.
    for (int i = 1; i <= SignupRateLimits.REGISTER_PER_IP_LIMIT; i++) {
      assertEquals(202, registerFrom("10.0.0.1", "user" + i + "@example.com").status);
    }
    CapturedResponse refused = registerFrom("10.0.0.1", "user6@example.com");

    assertEquals(429, refused.status);
    assertEquals("RATE_LIMITED",
        new JSONObject(refused.body.toString()).getJSONObject("error").getString("code"));
    assertEquals("900", refused.headers.get("Retry-After"));
    verify(goSessionService, never()).create(any(), any(), any(), any());
  }

  @Test
  public void plusAliasesOfOneMailboxShareOneBudget() throws Exception {
    assertEquals(202, registerFrom("10.0.0.1", "victim+1@example.com").status);
    assertEquals(202, registerFrom("10.0.0.2", "Victim+2@example.com").status);
    assertEquals(202, registerFrom("10.0.0.3", "victim+3@example.com").status);

    assertEquals(429, registerFrom("10.0.0.4", "victim+4@example.com").status);
    assertEquals(202, registerFrom("10.0.0.5", "other@example.com").status);
  }

  @Test
  public void aRefusedRegistrationAnswersTheSameWhetherOrNotTheAddressExists() throws Exception {
    for (int i = 1; i <= SignupRateLimits.REGISTER_PER_IP_LIMIT; i++) {
      registerFrom("10.0.0.1", "user" + i + "@example.com");
    }
    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EtendoGoJwtDalHelper> dal = mockStatic(EtendoGoJwtDalHelper.class)) {
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountByEmail(anyString()))
          .thenReturn(mock(Account.class));
      HttpServletRequest req = jsonPost("/session/register", new JSONObject()
          .put("email", "taken@example.com").put("name", "User"));
      when(req.getRemoteAddr()).thenReturn("10.0.0.1");
      servlet.doPost(req, resp.response);
      dal.verify(() -> EtendoGoJwtDalHelper.findActiveAccountByEmail(anyString()), never());
    }

    assertEquals(429, resp.status);
    assertEquals("RATE_LIMITED",
        new JSONObject(resp.body.toString()).getJSONObject("error").getString("code"));
  }

  @Test
  public void sessionRegisterOpensNoSessionAndSetsNoCookie() throws Exception {
    // ETP-6782: registering opens no session. The session comes from the link in the welcome mail
    // (POST /session/link), so the answer carries no cookie, no csrfToken and no account.
    Account account = mock(Account.class);
    when(account.getId()).thenReturn("ACC1");
    when(account.getEmail()).thenReturn(EMAIL);
    when(account.getName()).thenReturn("User");

    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EtendoGoAuthLinkBuilder> links = mockStatic(EtendoGoAuthLinkBuilder.class);
        MockedStatic<EmailVerificationDalHelper> verify =
            mockStatic(EmailVerificationDalHelper.class);
        MockedStatic<EtendoGoJwtDalHelper> dal = mockStatic(EtendoGoJwtDalHelper.class)) {
      links.when(() -> EtendoGoAuthLinkBuilder.loginLink(anyString())).thenReturn(LOGIN_LINK);
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountByEmail(EMAIL)).thenReturn(null);
      dal.when(() -> EtendoGoJwtDalHelper.createAccount(eq(EMAIL), isNull(), eq("User"),
          anyString())).thenReturn(account);

      servlet.doPost(jsonPost("/session/register", new JSONObject()
          .put("email", EMAIL)
          .put("password", PASSWORD)
          .put("name", "User")), resp.response);
    }

    assertEquals(202, resp.status);
    assertNull(resp.cookie(GoSessionSecurity.COOKIE_NAME));
    assertNull(resp.cookie(GoSessionSecurity.REFRESH_COOKIE_NAME));
    JSONObject body = new JSONObject(resp.body.toString());
    assertEquals("check_email", body.getString("status"));
    assertFalse(body.has("token"));
    assertFalse(body.has("csrfToken"));
    assertFalse(body.has("account"));
    verify(goSessionService, never()).create(anyString(), anyString(), any(), any());
  }

  /**
   * ETP-6782 (pentest PR291026.1 M4): registering an address that already has an account must be
   * indistinguishable from registering a new one. The upper-case variant of the report is part of
   * it. It compares status, body and the whole header set, so a stray {@code Set-Cookie} or
   * {@code Location} cannot bring the leak back. On origin/develop this answered
   * {@code 400 EMAIL_ALREADY_REGISTERED}.
   */
  @Test
  public void registeringATakenAddressAnswersLikeANewOne() throws Exception {
    Account existing = mock(Account.class);
    when(existing.getId()).thenReturn("ACC-EXISTING");
    when(existing.getEmail()).thenReturn("taken@example.test");
    Account created = mock(Account.class);
    when(created.getId()).thenReturn("ACC-NEW");
    when(created.getEmail()).thenReturn("fresh@example.test");

    CapturedResponse takenResp = new CapturedResponse();
    CapturedResponse takenUpperResp = new CapturedResponse();
    CapturedResponse newResp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EtendoGoAuthLinkBuilder> links = mockStatic(EtendoGoAuthLinkBuilder.class);
        MockedStatic<EmailVerificationDalHelper> verify =
            mockStatic(EmailVerificationDalHelper.class);
        MockedStatic<EtendoGoJwtDalHelper> dal = mockStatic(EtendoGoJwtDalHelper.class)) {
      links.when(() -> EtendoGoAuthLinkBuilder.loginLink(anyString())).thenReturn(LOGIN_LINK);
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountByEmail("taken@example.test"))
          .thenReturn(existing);
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountByEmail("fresh@example.test"))
          .thenReturn(null);
      dal.when(() -> EtendoGoJwtDalHelper.createAccount(eq("fresh@example.test"), any(),
          anyString(), anyString())).thenReturn(created);

      servlet.doPost(jsonPost("/session/register", new JSONObject()
          .put("email", "taken@example.test").put("name", "M4 check")), takenResp.response);
      servlet.doPost(jsonPost("/session/register", new JSONObject()
          .put("email", "TAKEN@EXAMPLE.TEST").put("name", "M4 check")), takenUpperResp.response);
      servlet.doPost(jsonPost("/session/register", new JSONObject()
          .put("email", "fresh@example.test").put("name", "M4 check")), newResp.response);

      dal.verify(() -> EtendoGoJwtDalHelper.createAccount(eq("taken@example.test"), any(),
          anyString(), anyString()), never());
    }

    assertEquals(202, newResp.status);
    assertEquals(newResp.status, takenResp.status);
    assertEquals(newResp.status, takenUpperResp.status);
    assertEquals(newResp.body.toString(), takenResp.body.toString());
    assertEquals(newResp.body.toString(), takenUpperResp.body.toString());
    assertFalse(takenResp.body.toString().contains("EMAIL_ALREADY_REGISTERED"));
    assertEquals(newResp.headers, takenResp.headers);
    assertEquals(newResp.headers, takenUpperResp.headers);
    assertEquals(newResp.setCookies, takenResp.setCookies);
    assertTrue("no cookie of any kind: " + takenResp.setCookies, takenResp.setCookies.isEmpty());
    verify(goSessionService, never()).create(anyString(), anyString(), any(), any());
  }

  /**
   * ETP-6782 (pentest PR291026.1 M4): registering with a password and then signing in with it must
   * answer the same for a new address and for a taken one. The new account keeps whatever hash
   * {@code createAccount} received, so a stored password would make its sign-in succeed.
   */
  @Test
  public void signingInAfterRegisteringAnswersTheSameForANewAndATakenAddress() throws Exception {
    Account existing = mock(Account.class);
    when(existing.getId()).thenReturn("ACC-EXISTING");
    when(existing.getEmail()).thenReturn("taken@example.test");
    when(existing.getPasswordHash()).thenReturn(PasswordHasher.hash("Another-Passw0rd!"));
    AtomicReference<String> newHash = new AtomicReference<>();
    AtomicReference<Account> stored = new AtomicReference<>();
    Account created = mock(Account.class);
    when(created.getId()).thenReturn("ACC-NEW");
    when(created.getEmail()).thenReturn("fresh@example.test");
    when(created.getPasswordHash()).thenAnswer(call -> newHash.get());

    CapturedResponse takenRegister = new CapturedResponse();
    CapturedResponse newRegister = new CapturedResponse();
    CapturedResponse takenLogin = new CapturedResponse();
    CapturedResponse newLogin = new CapturedResponse();
    CapturedResponse takenSession = new CapturedResponse();
    CapturedResponse newSession = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EtendoGoAuthLinkBuilder> links = mockStatic(EtendoGoAuthLinkBuilder.class);
        MockedStatic<EmailVerificationDalHelper> verify =
            mockStatic(EmailVerificationDalHelper.class);
        MockedStatic<EtendoGoJwtDalHelper> dal = mockStatic(EtendoGoJwtDalHelper.class)) {
      links.when(() -> EtendoGoAuthLinkBuilder.loginLink(anyString())).thenReturn(LOGIN_LINK);
      dal.when(() -> EtendoGoJwtDalHelper.hasLocalPassword(any())).thenAnswer(
          call -> ((Account) call.getArgument(0)).getPasswordHash() != null);
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountByEmail("taken@example.test"))
          .thenReturn(existing);
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountByEmail("fresh@example.test"))
          .thenAnswer(call -> stored.get());
      dal.when(() -> EtendoGoJwtDalHelper.createAccount(eq("fresh@example.test"), any(),
          anyString(), anyString())).thenAnswer(call -> {
            newHash.set(call.getArgument(1));
            stored.set(created);
            return created;
          });

      servlet.doPost(jsonPost("/session/register", new JSONObject()
          .put("email", "taken@example.test").put("name", "M4 check")
          .put("password", PASSWORD)), takenRegister.response);
      servlet.doPost(jsonPost("/session/register", new JSONObject()
          .put("email", "fresh@example.test").put("name", "M4 check")
          .put("password", PASSWORD)), newRegister.response);
      servlet.doPost(jsonPost("/login", new JSONObject()
          .put("email", "taken@example.test").put("password", PASSWORD)), takenLogin.response);
      servlet.doPost(jsonPost("/login", new JSONObject()
          .put("email", "fresh@example.test").put("password", PASSWORD)), newLogin.response);
      servlet.doPost(jsonPost("/session", new JSONObject()
          .put("email", "taken@example.test").put("password", PASSWORD)), takenSession.response);
      servlet.doPost(jsonPost("/session", new JSONObject()
          .put("email", "fresh@example.test").put("password", PASSWORD)), newSession.response);
    }

    assertEquals(202, newRegister.status);
    assertEquals(newRegister.status, takenRegister.status);
    assertEquals(newRegister.body.toString(), takenRegister.body.toString());
    assertEquals(401, newLogin.status);
    assertEquals(newLogin.status, takenLogin.status);
    assertEquals(newLogin.body.toString(), takenLogin.body.toString());
    assertEquals(newLogin.headers, takenLogin.headers);
    assertEquals(401, newSession.status);
    assertEquals(newSession.status, takenSession.status);
    assertEquals(newSession.body.toString(), takenSession.body.toString());
    assertEquals(newSession.headers, takenSession.headers);
    assertTrue(newSession.setCookies.isEmpty());
    verify(goSessionService, never()).create(anyString(), anyString(), any(), any());
  }

  @Test
  public void logoutWithValidCsrfRevokesAndClearsCookie() throws Exception {
    GoSessionRecord sessionRecord = new GoSessionRecord();
    sessionRecord.setCsrfToken(CSRF);
    when(goSessionService.resolve("tok")).thenReturn(sessionRecord);

    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class)) {
      servlet.doDelete(deleteRequest("tok", CSRF), resp.response);
    }

    assertEquals(204, resp.status);
    assertTrue(resp.cookie(GoSessionSecurity.COOKIE_NAME).contains("Max-Age=0"));
    verify(goSessionService).revoke(sessionRecord);
  }

  @Test
  public void logoutWithoutCsrfIsForbiddenAndDoesNotRevoke() throws Exception {
    GoSessionRecord sessionRecord = new GoSessionRecord();
    sessionRecord.setCsrfToken(CSRF);
    when(goSessionService.resolve("tok")).thenReturn(sessionRecord);

    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class)) {
      servlet.doDelete(deleteRequest("tok", null), resp.response);
    }

    assertEquals(403, resp.status);
    assertEquals("CSRF validation failed", errorMessage(resp));
    verify(goSessionService, never()).revoke(any());
  }

  @Test
  public void environmentFromAForeignOriginIsForbiddenForItsOrigin() throws Exception {
    GoSessionRecord sessionRecord = new GoSessionRecord();
    sessionRecord.setAccountId("ACC1");
    sessionRecord.setCsrfToken(CSRF);
    when(goSessionService.resolve("tok")).thenReturn(sessionRecord);
    HttpServletRequest req = postEnv(new JSONObject().put("userId", "U1").toString(), "tok", CSRF);
    when(req.getHeader("Origin")).thenReturn("https://evil.example.test");

    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class)) {
      servlet.doPost(req, resp.response);
    }

    assertEquals(403, resp.status);
    assertEquals("Origin not allowed", errorMessage(resp));
    verify(goSessionService, never()).rotate(any());
  }

  @Test
  public void restoreReturnsAccountAndCsrf() throws Exception {
    GoSessionRecord sessionRecord = new GoSessionRecord();
    sessionRecord.setAccountId("ACC1");
    sessionRecord.setCsrfToken(CSRF);
    when(goSessionService.resolve("tok")).thenReturn(sessionRecord);

    Account account = mock(Account.class);
    when(account.getId()).thenReturn("ACC1");
    when(account.getEmail()).thenReturn(EMAIL);
    when(account.getName()).thenReturn("User");

    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EtendoGoJwtDalHelper> dal = mockStatic(EtendoGoJwtDalHelper.class)) {
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountById("ACC1")).thenReturn(account);
      servlet.doGet(getRequest("/session", "tok"), resp.response);
    }

    assertEquals(200, resp.status);
    JSONObject body = new JSONObject(resp.body.toString());
    assertEquals(CSRF, body.getString("csrfToken"));
    assertTrue(body.has("account"));
    assertTrue("no environment selected yet", body.isNull("environment"));
  }

  @Test
  public void restoreWithoutCookieReturns401() throws Exception {
    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class)) {
      servlet.doGet(getRequest("/session", null), resp.response);
    }
    assertEquals(401, resp.status);
  }

  @Test
  public void meAcceptsCookieSessionWithoutBearer() throws Exception {
    GoSessionRecord sessionRecord = new GoSessionRecord();
    sessionRecord.setAccountId("ACC1");
    sessionRecord.setCsrfToken(CSRF);
    when(goSessionService.resolve("tok")).thenReturn(sessionRecord);
    Account account = mock(Account.class);
    when(account.getId()).thenReturn("ACC1");
    when(account.getEmail()).thenReturn(EMAIL);
    when(account.getName()).thenReturn("User");

    CapturedResponse resp = new CapturedResponse();
    // ETP-5115 enriched GET /me with an authMethods block, so the handler now also reaches
    // AccountIdentityDalHelper and EmailVerificationDalHelper. Left unstubbed they hit the real
    // DAL and the handler answers 500, which reads as a broken cookie session rather than a
    // missing stub.
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EtendoGoJwtDalHelper> dal = mockStatic(EtendoGoJwtDalHelper.class);
        MockedStatic<EmailVerificationDalHelper> verify =
            mockStatic(EmailVerificationDalHelper.class);
        MockedStatic<AccountIdentityDalHelper> identities =
            mockStatic(AccountIdentityDalHelper.class)) {
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountById("ACC1")).thenReturn(account);
      identities.when(() -> AccountIdentityDalHelper.identitiesFor(account))
          .thenReturn(new ArrayList<>());
      servlet.doGet(getRequest("/me", "tok"), resp.response);
    }

    assertEquals(200, resp.status);
    assertEquals(EMAIL, new JSONObject(resp.body.toString()).getString("email"));
  }

  @Test
  public void meRejectsLegacyBearerWhenMigrationFlagIsOff() throws Exception {
    System.setProperty("etgo.legacy.bearer.enabled", "false");
    HttpServletRequest req = getRequest("/me", null);
    when(req.getHeader("Authorization")).thenReturn("Bearer legacy-platform-token");
    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class)) {
      servlet.doGet(req, resp.response);
    } finally {
      System.clearProperty("etgo.legacy.bearer.enabled");
    }
    assertEquals(401, resp.status);
  }

  @Test
  public void restoreIncludesSelectedEnvironment() throws Exception {
    GoSessionRecord sessionRecord = new GoSessionRecord();
    sessionRecord.setAccountId("ACC1");
    sessionRecord.setCsrfToken(CSRF);
    sessionRecord.setUserId("U1");
    sessionRecord.setRoleId("R1");
    sessionRecord.setCtxClientId("C1");
    sessionRecord.setCtxOrgId("O1");
    sessionRecord.setWarehouseId("W1");
    when(goSessionService.resolve("tok")).thenReturn(sessionRecord);

    Account account = mock(Account.class);
    when(account.getId()).thenReturn("ACC1");
    when(account.getEmail()).thenReturn(EMAIL);
    when(account.getName()).thenReturn("User");

    CapturedResponse resp = new CapturedResponse();
    EtendoGoJwtSupport.RoleListData roleListData = new EtendoGoJwtSupport.RoleListData(
        null, new JSONArray().put(new JSONObject().put("id", "R1")));

    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EtendoGoJwtDalHelper> dal = mockStatic(EtendoGoJwtDalHelper.class);
        MockedStatic<EtendoGoJwtSupport> support = mockStatic(EtendoGoJwtSupport.class)) {
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountById("ACC1")).thenReturn(account);
      support.when(() -> EtendoGoJwtSupport.loadRoleListData("U1")).thenReturn(roleListData);
      servlet.doGet(getRequest("/session", "tok"), resp.response);
    }

    assertEquals(200, resp.status);
    JSONObject body = new JSONObject(resp.body.toString());
    JSONObject env = body.getJSONObject("environment");
    assertEquals("U1", env.getString("userId"));
    assertEquals("R1", env.getString("roleId"));
    assertEquals("O1", env.getString("orgId"));
    assertEquals("R1", body.getJSONArray("roleList").getJSONObject(0).getString("id"));
  }

  private GoSessionRecord environmentSession() {
    GoSessionRecord sessionRecord = new GoSessionRecord();
    sessionRecord.setAccountId("ACC1");
    sessionRecord.setCsrfToken(CSRF);
    sessionRecord.setUserId("U1");
    sessionRecord.setRoleId("R1");
    sessionRecord.setCtxClientId("C1");
    sessionRecord.setCtxOrgId("O1");
    sessionRecord.setWarehouseId("W1");
    return sessionRecord;
  }

  private CapturedResponse restore(GoSessionRecord sessionRecord) throws Exception {
    when(goSessionService.resolve("tok")).thenReturn(sessionRecord);
    Account account = mock(Account.class);
    when(account.getId()).thenReturn("ACC1");
    when(account.getEmail()).thenReturn(EMAIL);
    when(account.getName()).thenReturn("User");
    EtendoGoJwtSupport.RoleListData roleListData = new EtendoGoJwtSupport.RoleListData(
        null, new JSONArray().put(new JSONObject().put("id", "R2")));
    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EtendoGoJwtDalHelper> dal = mockStatic(EtendoGoJwtDalHelper.class);
        MockedStatic<EtendoGoJwtSupport> support = mockStatic(EtendoGoJwtSupport.class)) {
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountById("ACC1")).thenReturn(account);
      support.when(() -> EtendoGoJwtSupport.loadRoleListData("U1")).thenReturn(roleListData);
      servlet.doGet(getRequest("/session", "tok"), resp.response);
    }
    return resp;
  }

  /**
   * ETP-5395 — a user promoted/demoted since entering the environment must get back the role
   * they hold now; before, the restore returned the revoked role and the app landed on
   * "no access".
   */
  @Test
  public void restoreReportsTheRoleTheSessionWasReboundTo() throws Exception {
    GoSessionRecord sessionRecord = environmentSession();
    doAnswer(invocation -> {
      invocation.<GoSessionRecord>getArgument(0).setRoleId("R2");
      return true;
    }).when(roleReconciler).reconcile(sessionRecord);

    CapturedResponse resp = restore(sessionRecord);

    assertEquals(200, resp.status);
    JSONObject env = new JSONObject(resp.body.toString()).getJSONObject("environment");
    assertEquals("R2", env.getString("roleId"));
    verify(roleReconciler).reconcile(sessionRecord);
  }

  @Test
  public void restoreRejectsASessionWhoseUserHoldsNoRoleAnyMore() throws Exception {
    GoSessionRecord sessionRecord = environmentSession();
    when(roleReconciler.reconcile(sessionRecord))
        .thenThrow(new SessionRoleRevokedException("no role left"));

    CapturedResponse resp = restore(sessionRecord);

    assertEquals(401, resp.status);
  }

  private static HttpServletRequest getRequest(String path, String cookieValue) {
    HttpServletRequest req = mock(HttpServletRequest.class);
    when(req.getMethod()).thenReturn("GET");
    when(req.getPathInfo()).thenReturn(path);
    if (cookieValue != null) {
      when(req.getCookies()).thenReturn(
          new Cookie[] { new Cookie(GoSessionSecurity.COOKIE_NAME, cookieValue) });
    } else {
      when(req.getCookies()).thenReturn(null);
    }
    return req;
  }

  @Test
  public void environmentMissingUserIdReturns400() throws Exception {
    CapturedResponse resp = new CapturedResponse();
    servlet.doPost(postEnv("{}", "tok", CSRF), resp.response);
    assertEquals(400, resp.status);
  }

  @Test
  public void environmentWithoutCsrfIsForbidden() throws Exception {
    GoSessionRecord sessionRecord = new GoSessionRecord();
    sessionRecord.setAccountId("ACC1");
    sessionRecord.setCsrfToken(CSRF);
    when(goSessionService.resolve("tok")).thenReturn(sessionRecord);

    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class)) {
      servlet.doPost(postEnv(new JSONObject().put("userId", "U1").toString(), "tok", null),
          resp.response);
    }
    assertEquals(403, resp.status);
  }

  @Test
  public void environmentWithUnownedUserIsForbidden() throws Exception {
    GoSessionRecord sessionRecord = new GoSessionRecord();
    sessionRecord.setAccountId("ACC1");
    sessionRecord.setCsrfToken(CSRF);
    when(goSessionService.resolve("tok")).thenReturn(sessionRecord);

    Account account = mock(Account.class);
    when(account.getEmail()).thenReturn(EMAIL);

    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EtendoGoJwtDalHelper> dal = mockStatic(EtendoGoJwtDalHelper.class);
        MockedStatic<EtendoGoJwtSupport> supp = mockStatic(EtendoGoJwtSupport.class)) {
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountById("ACC1")).thenReturn(account);
      supp.when(() -> EtendoGoJwtSupport.isEnvironmentUserOwnedByAccount(any(), eq("U1")))
          .thenReturn(false);
      servlet.doPost(postEnv(new JSONObject().put("userId", "U1").toString(), "tok", CSRF),
          resp.response);
    }
    assertEquals(403, resp.status);
  }

  @Test
  public void environmentRotatesSessionAndStoresContext() throws Exception {
    GoSessionRecord sessionRecord = new GoSessionRecord();
    sessionRecord.setAccountId("ACC1");
    sessionRecord.setCsrfToken(CSRF);

    GoSessionRecord rotatedRecord = new GoSessionRecord();
    rotatedRecord.setUserId("U1");
    rotatedRecord.setRoleId("R1");
    rotatedRecord.setCtxClientId("C1");
    rotatedRecord.setCtxOrgId("O1");
    rotatedRecord.setWarehouseId("W1");
    IssuedGoSession rotated = new IssuedGoSession("newtok", "newref", "newcsrf", rotatedRecord);
    when(goSessionService.rotate(any())).thenReturn(rotated);

    CapturedResponse resp = enterEnvironment(sessionRecord);

    assertEquals(200, resp.status);
    assertTrue(resp.cookie(GoSessionSecurity.COOKIE_NAME).startsWith(GoSessionSecurity.COOKIE_NAME + "=newtok"));
    JSONObject body = new JSONObject(resp.body.toString());
    assertEquals("newcsrf", body.getString("csrfToken"));
    assertTrue(body.has("roleList"));
    assertEquals("U1", body.getJSONObject("environment").getString("userId"));
    assertEquals("O1", body.getJSONObject("environment").getString("orgId"));

    ArgumentCaptor<GoSessionRecord> captor = ArgumentCaptor.forClass(GoSessionRecord.class);
    verify(goSessionService).rotate(captor.capture());
    assertEquals("U1", captor.getValue().getUserId());
    assertEquals("C1", captor.getValue().getCtxClientId());
  }

  /**
   * ETP-5550 — re-entering the environment the session already holds is not a privilege change,
   * so it must not rotate: rotating revokes the CSRF token every other open tab still holds, and
   * the onboarding re-enters on its own whenever it mounts with a live session.
   */
  @Test
  public void environmentReentryWithSameContextKeepsSessionAndCsrf() throws Exception {
    GoSessionRecord sessionRecord = sessionInEnvironment("O1");

    CapturedResponse resp = enterEnvironment(sessionRecord);

    assertEquals(200, resp.status);
    verify(goSessionService, never()).rotate(any());
    assertNull("the session cookie must stay as it is", resp.cookie(GoSessionSecurity.COOKIE_NAME));
    assertNull("the refresh cookie must stay as it is",
        resp.cookie(GoSessionSecurity.REFRESH_COOKIE_NAME));
    JSONObject body = new JSONObject(resp.body.toString());
    assertEquals(CSRF, body.getString("csrfToken"));
    assertEquals("U1", body.getJSONObject("environment").getString("userId"));
    assertEquals("O1", body.getJSONObject("environment").getString("orgId"));
    assertTrue(body.has("roleList"));
    assertEquals("no-store", resp.headers.get("Cache-Control"));
  }

  @Test
  public void environmentSwitchToAnotherOrganizationStillRotates() throws Exception {
    GoSessionRecord sessionRecord = sessionInEnvironment("O2");
    GoSessionRecord rotatedRecord = new GoSessionRecord();
    rotatedRecord.setUserId("U1");
    rotatedRecord.setCtxOrgId("O1");
    when(goSessionService.rotate(any()))
        .thenReturn(new IssuedGoSession("newtok", "newref", "newcsrf", rotatedRecord));

    CapturedResponse resp = enterEnvironment(sessionRecord);

    assertEquals(200, resp.status);
    verify(goSessionService).rotate(any());
    assertEquals("newcsrf", new JSONObject(resp.body.toString()).getString("csrfToken"));
  }

  // ETP-6152 — the session row must be committed before the response that hands out its cookie
  // is written: the request filter commits only after the servlet returns, and the client's next
  // request (sent the moment this one answers) otherwise finds no session and gets a 401.

  @Test
  public void environmentEntryCommitsTheRotatedSessionBeforeAnswering() throws Exception {
    when(goSessionService.rotate(any())).thenReturn(
        new IssuedGoSession("newtok", "newref", "newcsrf", new GoSessionRecord()));
    EtendoGoJwtSupport.RoleListData roles = new EtendoGoJwtSupport.RoleListData(
        "R1", new JSONArray().put(roleEntry("R1", "O1")));
    OBDal obDal = mock(OBDal.class);

    CapturedResponse resp = enterEnvironment(sessionInEnvironment("O2"), roles, new JSONObject()
        .put("userId", "U1").put("roleId", "R1").put("orgId", "O1"), "R1", obDal);

    assertEquals(200, resp.status);
    InOrder order = inOrder(goSessionService, obDal, resp.response);
    order.verify(goSessionService).rotate(any());
    order.verify(obDal).commitAndClose();
    order.verify(resp.response).addHeader(eq("Set-Cookie"),
        startsWith(GoSessionSecurity.COOKIE_NAME + "=newtok"));
    order.verify(resp.response).getWriter();
  }

  @Test
  public void createCommitsTheSessionBeforeAnswering() throws Exception {
    OBDal obDal = mock(OBDal.class);
    when(goSessionService.create(eq("ACC1"), eq("password"), any(), any())).thenReturn(
        new IssuedGoSession("sess-token-xyz", "refresh-abc", "csrf-xyz", new GoSessionRecord()));

    CapturedResponse resp = postSessionCreate(obDal);

    assertEquals(200, resp.status);
    InOrder order = inOrder(goSessionService, obDal, resp.response);
    order.verify(goSessionService).create(eq("ACC1"), eq("password"), any(), any());
    order.verify(obDal).commitAndClose();
    order.verify(resp.response).addHeader(eq("Set-Cookie"),
        startsWith(GoSessionSecurity.COOKIE_NAME + "=sess-token-xyz"));
    order.verify(resp.response).getWriter();
  }

  /** A session that could not be committed must not be answered with a 200 and its cookie. */
  @Test
  public void createAnswersAnErrorWithoutACookieWhenTheSessionCommitFails() throws Exception {
    OBDal obDal = mock(OBDal.class);
    doThrow(new IllegalStateException("commit failed")).when(obDal).commitAndClose();
    when(goSessionService.create(eq("ACC1"), eq("password"), any(), any())).thenReturn(
        new IssuedGoSession("sess-token-xyz", "refresh-abc", "csrf-xyz", new GoSessionRecord()));

    CapturedResponse resp = postSessionCreate(obDal);

    assertEquals(500, resp.status);
    assertNull("no cookie for a session that never landed",
        resp.cookie(GoSessionSecurity.COOKIE_NAME));
    verify(obDal).rollbackAndClose();
  }

  @Test
  public void logoutCommitsTheRevocationBeforeAnswering() throws Exception {
    GoSessionRecord sessionRecord = new GoSessionRecord();
    sessionRecord.setCsrfToken(CSRF);
    when(goSessionService.resolve("tok")).thenReturn(sessionRecord);
    OBDal obDal = mock(OBDal.class);

    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<OBDal> obDalStatic = mockStatic(OBDal.class)) {
      obDalStatic.when(OBDal::getInstance).thenReturn(obDal);
      servlet.doDelete(deleteRequest("tok", CSRF), resp.response);
    }

    assertEquals(204, resp.status);
    InOrder order = inOrder(goSessionService, obDal, resp.response);
    order.verify(goSessionService).revoke(sessionRecord);
    order.verify(obDal).commitAndClose();
    order.verify(resp.response).setStatus(204);
  }

  @Test
  public void refreshCommitsTheRotationBeforeSettingTheCookies() throws Exception {
    when(goSessionService.refresh("rtok")).thenReturn(
        new IssuedGoSession("newtok", "newref", "newcsrf", new GoSessionRecord()));
    OBDal obDal = mock(OBDal.class);

    CapturedResponse resp = postRefreshWith(obDal, "rtok");

    assertEquals(200, resp.status);
    InOrder order = inOrder(goSessionService, obDal, resp.response);
    order.verify(goSessionService).refresh("rtok");
    order.verify(obDal).commitAndClose();
    order.verify(resp.response).addHeader(eq("Set-Cookie"),
        startsWith(GoSessionSecurity.COOKIE_NAME + "=newtok"));
    order.verify(resp.response).getWriter();
  }

  /** A replayed refresh revokes the family: that revocation must land before the 401 is sent. */
  @Test
  public void refreshReplayCommitsTheRevocationBeforeAnswering401() throws Exception {
    when(goSessionService.refresh("rtok")).thenReturn(null);
    OBDal obDal = mock(OBDal.class);

    CapturedResponse resp = postRefreshWith(obDal, "rtok");

    assertEquals(401, resp.status);
    InOrder order = inOrder(goSessionService, obDal, resp.response);
    order.verify(goSessionService).refresh("rtok");
    order.verify(obDal).commitAndClose();
    order.verify(resp.response).addHeader(eq("Set-Cookie"),
        startsWith(GoSessionSecurity.COOKIE_NAME + "="));
    order.verify(resp.response).setStatus(401);
  }

  @Test
  public void refreshAnswersAnErrorWithoutCookiesWhenTheRotationCommitFails() throws Exception {
    when(goSessionService.refresh("rtok")).thenReturn(
        new IssuedGoSession("newtok", "newref", "newcsrf", new GoSessionRecord()));
    OBDal obDal = mock(OBDal.class);
    doThrow(new IllegalStateException("commit failed")).when(obDal).commitAndClose();

    CapturedResponse resp = postRefreshWith(obDal, "rtok");

    assertEquals(500, resp.status);
    assertNull("no cookie for a rotation that never landed",
        resp.cookie(GoSessionSecurity.COOKIE_NAME));
    assertNull(resp.cookie(GoSessionSecurity.REFRESH_COOKIE_NAME));
    verify(obDal).rollbackAndClose();
  }

  @Test
  public void loginLinkCommitsTheSessionBeforeAnswering() throws Exception {
    Account account = mock(Account.class);
    when(account.getId()).thenReturn("ACC1");
    when(account.getEmail()).thenReturn(EMAIL);
    when(goSessionService.create(eq("ACC1"), eq("link"), any(), any())).thenReturn(
        new IssuedGoSession("sess-token-xyz", "refresh-abc", "csrf-xyz", new GoSessionRecord()));
    OBDal obDal = mock(OBDal.class);

    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EtendoGoJwtDalHelper> dal = mockStatic(EtendoGoJwtDalHelper.class);
        MockedStatic<SignupAccountDalHelper> signup = mockStatic(SignupAccountDalHelper.class);
        MockedStatic<OBDal> obDalStatic = mockStatic(OBDal.class)) {
      signup.when(() -> SignupAccountDalHelper.findAccountByLoginLinkHash(
          eq(AccountRegistrationService.hashAuthToken("link-token")), any())).thenReturn(account);
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountById("ACC1")).thenReturn(account);
      signup.when(() -> SignupAccountDalHelper.environmentUserId(account)).thenReturn("USER1");
      obDalStatic.when(OBDal::getInstance).thenReturn(obDal);

      servlet.doPost(jsonPost("/session/link", new JSONObject().put("token", "link-token")),
          resp.response);
    }

    assertEquals(200, resp.status);
    InOrder order = inOrder(goSessionService, obDal, resp.response);
    order.verify(goSessionService).create(eq("ACC1"), eq("link"), any(), any());
    order.verify(obDal).commitAndClose();
    order.verify(resp.response).addHeader(eq("Set-Cookie"),
        startsWith(GoSessionSecurity.COOKIE_NAME + "=sess-token-xyz"));
    order.verify(resp.response).getWriter();
  }

  /** Change-password on the cookie path rotates the session: commit first, then the cookies. */
  @Test
  public void changePasswordOnACookieSessionCommitsTheRotationBeforeAnswering() throws Exception {
    GoSessionRecord sessionRecord = new GoSessionRecord();
    sessionRecord.setAccountId("ACC1");
    sessionRecord.setCsrfToken(CSRF);
    when(goSessionService.resolve("tok")).thenReturn(sessionRecord);
    when(goSessionService.rotate(sessionRecord)).thenReturn(
        new IssuedGoSession("newtok", "newref", "newcsrf", new GoSessionRecord()));
    Account account = mock(Account.class);
    when(account.getId()).thenReturn("ACC1");
    when(account.getEmail()).thenReturn(EMAIL);
    when(account.getName()).thenReturn("User");
    OBDal obDal = mock(OBDal.class);

    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EtendoGoJwtDalHelper> dal = mockStatic(EtendoGoJwtDalHelper.class);
        MockedStatic<OBDal> obDalStatic = mockStatic(OBDal.class)) {
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountById("ACC1")).thenReturn(account);
      // No local password: the account is enrolling, so no current password is verified.
      dal.when(() -> EtendoGoJwtDalHelper.hasLocalPassword(account)).thenReturn(false);
      obDalStatic.when(OBDal::getInstance).thenReturn(obDal);

      servlet.doPost(cookiePost("/change-password",
          new JSONObject().put("newPassword", "Str0ng!Pass1")), resp.response);
    }

    assertEquals(200, resp.status);
    InOrder order = inOrder(goSessionService, obDal, resp.response);
    order.verify(goSessionService).rotate(sessionRecord);
    order.verify(obDal).commitAndClose();
    order.verify(resp.response).addHeader(eq("Set-Cookie"),
        startsWith(GoSessionSecurity.COOKIE_NAME + "=newtok"));
    order.verify(resp.response).getWriter();
  }

  /**
   * ETP-6789 (pentest M11): a reset ends every session opened before it, and the revoke goes in
   * and is committed with the password write. (Here, not in EtendoGoJwtServletTest, because this
   * class holds the {@code goSessionService} mock wiring.)
   */
  @Test
  public void passwordResetConfirmRevokesEverySessionOfTheAccount()
      throws Exception {
    Account account = mock(Account.class);
    when(account.getId()).thenReturn("ACC1");

    // A shared call log: the static DAL helper cannot join a Mockito InOrder with the service mock.
    List<String> calls = new ArrayList<>();
    doAnswer(inv -> {
      calls.add("revoke");
      return 1;
    }).when(goSessionService).revokeAllForAccount("ACC1");

    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EtendoGoJwtDalHelper> dal = mockStatic(EtendoGoJwtDalHelper.class)) {
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountByResetTokenHash(anyString(), any()))
          .thenReturn(account);
      dal.when(() -> EtendoGoJwtDalHelper.consumePasswordReset(eq(account), anyString(), any()))
          .thenAnswer(inv -> {
            calls.add("consume");
            return null;
          });

      servlet.doPost(jsonPost("/password-reset/confirm",
          new JSONObject().put("token", "reset-token").put("password", "Str0ng!Pass1")),
          resp.response);
    }

    assertEquals(200, resp.status);
    // The revoke is uncommitted until consumePasswordReset commits it: it must come first.
    assertEquals(List.of("revoke", "consume"), calls);
  }

  @Test
  public void passwordResetConfirmWithAnInvalidTokenRevokesNothing() throws Exception {
    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EtendoGoJwtDalHelper> dal = mockStatic(EtendoGoJwtDalHelper.class)) {
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountByResetTokenHash(anyString(), any()))
          .thenReturn(null);

      servlet.doPost(jsonPost("/password-reset/confirm",
          new JSONObject().put("token", "bad").put("password", "Str0ng!Pass1")), resp.response);
    }

    assertEquals(400, resp.status);
    verify(goSessionService, never()).revokeAllForAccount(anyString());
  }

  /** ETP-6789: change-password ends the other sessions, keeps and rotates the caller's. */
  @Test
  public void changePasswordRevokesTheOtherSessionsAndKeepsTheCaller() throws Exception {
    GoSessionRecord sessionRecord = new GoSessionRecord();
    sessionRecord.setId("SESS-CALLER");
    sessionRecord.setAccountId("ACC1");
    sessionRecord.setCsrfToken(CSRF);
    when(goSessionService.resolve("tok")).thenReturn(sessionRecord);
    when(goSessionService.rotate(sessionRecord)).thenReturn(
        new IssuedGoSession("newtok", "newref", "newcsrf", new GoSessionRecord()));
    Account account = mock(Account.class);
    when(account.getId()).thenReturn("ACC1");
    when(account.getEmail()).thenReturn(EMAIL);
    when(account.getName()).thenReturn("User");
    OBDal obDal = mock(OBDal.class);
    // Order is behaviour: a revoke after rotate would kill the caller's fresh successor.
    List<String> calls = new ArrayList<>();
    doAnswer(inv -> {
      calls.add("revokeOthers");
      return 1;
    }).when(goSessionService)
        .revokeAllForAccountExcept("ACC1", "SESS-CALLER");
    doAnswer(inv -> {
      calls.add("rotate");
      return new IssuedGoSession("newtok", "newref", "newcsrf", new GoSessionRecord());
    }).when(goSessionService).rotate(sessionRecord);

    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EtendoGoJwtDalHelper> dal = mockStatic(EtendoGoJwtDalHelper.class);
        MockedStatic<OBDal> obDalStatic = mockStatic(OBDal.class)) {
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountById("ACC1")).thenReturn(account);
      dal.when(() -> EtendoGoJwtDalHelper.hasLocalPassword(account)).thenReturn(false);
      dal.when(() -> EtendoGoJwtDalHelper.changePassword(eq(account), anyString(), anyString(),
          any())).thenAnswer(inv -> {
        calls.add("changePassword");
        return null;
      });
      obDalStatic.when(OBDal::getInstance).thenReturn(obDal);

      servlet.doPost(cookiePost("/change-password",
          new JSONObject().put("newPassword", "Str0ng!Pass1")), resp.response);
    }

    assertEquals(200, resp.status);
    assertEquals(List.of("revokeOthers", "changePassword", "rotate"), calls);
  }

  @Test
  public void changePasswordWithAWrongCurrentPasswordRevokesNothing() throws Exception {
    GoSessionRecord sessionRecord = new GoSessionRecord();
    sessionRecord.setId("SESS-CALLER");
    sessionRecord.setAccountId("ACC1");
    sessionRecord.setCsrfToken(CSRF);
    when(goSessionService.resolve("tok")).thenReturn(sessionRecord);
    Account account = mock(Account.class);
    when(account.getId()).thenReturn("ACC1");
    when(account.getEmail()).thenReturn(EMAIL);
    when(account.getPasswordHash()).thenReturn(storedHash(PASSWORD));
    OBDal obDal = mock(OBDal.class);

    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EtendoGoJwtDalHelper> dal = mockStatic(EtendoGoJwtDalHelper.class);
        MockedStatic<OBDal> obDalStatic = mockStatic(OBDal.class)) {
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountById("ACC1")).thenReturn(account);
      dal.when(() -> EtendoGoJwtDalHelper.hasLocalPassword(account)).thenReturn(true);
      obDalStatic.when(OBDal::getInstance).thenReturn(obDal);

      servlet.doPost(cookiePost("/change-password", new JSONObject()
          .put("currentPassword", "Wrong!Pass123").put("newPassword", "Str0ng!Pass1")),
          resp.response);
    }

    assertTrue(resp.status >= 400 && resp.status < 500);
    verify(goSessionService, never()).revokeAllForAccountExcept(anyString(), any());
  }

  private CapturedResponse postRefreshWith(OBDal obDal, String refreshCookie) {
    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<OBDal> obDalStatic = mockStatic(OBDal.class)) {
      obDalStatic.when(OBDal::getInstance).thenReturn(obDal);
      servlet.doPost(postRefresh(refreshCookie), resp.response);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
    return resp;
  }

  /** A same-origin JSON POST carrying the session cookie {@code tok} and its CSRF token. */
  private static HttpServletRequest cookiePost(String path, JSONObject body) throws Exception {
    HttpServletRequest req = jsonPost(path, body);
    when(req.getHeader("Origin")).thenReturn(ORIGIN);
    when(req.getHeader("Referer")).thenReturn(null);
    when(req.getHeader(GoSessionSecurity.CSRF_HEADER)).thenReturn(CSRF);
    when(req.getRequestURL()).thenReturn(new StringBuffer(ORIGIN + "/sws/go" + path));
    when(req.getCookies()).thenReturn(
        new Cookie[] { new Cookie(GoSessionSecurity.COOKIE_NAME, "tok") });
    return req;
  }

  /** {@code POST /session} with valid credentials for ACC1, the servlet seeing {@code obDal}. */
  private CapturedResponse postSessionCreate(OBDal obDal) throws Exception {
    Account account = mock(Account.class);
    when(account.getId()).thenReturn("ACC1");
    when(account.getEmail()).thenReturn(EMAIL);
    when(account.getName()).thenReturn("User");
    when(account.getPasswordHash()).thenReturn(storedHash(PASSWORD));

    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EtendoGoJwtDalHelper> dal = mockStatic(EtendoGoJwtDalHelper.class);
        MockedStatic<OBDal> obDalStatic = mockStatic(OBDal.class)) {
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountByEmail(EMAIL)).thenReturn(account);
      dal.when(() -> EtendoGoJwtDalHelper.hasLocalPassword(account)).thenReturn(true);
      obDalStatic.when(OBDal::getInstance).thenReturn(obDal);

      servlet.doPost(jsonPost("/session",
          new JSONObject().put("email", EMAIL).put("password", PASSWORD)), resp.response);
    }
    return resp;
  }

  /** A live session already inside U1/R1/C1/{@code orgId}/W1, as the resolver returns it. */
  private static GoSessionRecord sessionInEnvironment(String orgId) {
    GoSessionRecord sessionRecord = new GoSessionRecord();
    sessionRecord.setAccountId("ACC1");
    sessionRecord.setCsrfToken(CSRF);
    sessionRecord.setUserId("U1");
    sessionRecord.setRoleId("R1");
    sessionRecord.setCtxClientId("C1");
    sessionRecord.setCtxOrgId(orgId);
    sessionRecord.setWarehouseId("W1");
    return sessionRecord;
  }

  /**
   * Posts {@code /session/environment} for U1/R1/O1 with the platform stubbed so the
   * context derivation yields U1/R1/C1/O1/W1. {@code rotate} is left to each test.
   */
  private CapturedResponse enterEnvironment(GoSessionRecord sessionRecord)
      throws Exception {
    EtendoGoJwtSupport.RoleListData roleListData = new EtendoGoJwtSupport.RoleListData(
        "R1", new JSONArray().put(roleEntry("R1", "O1")));
    return enterEnvironment(sessionRecord, roleListData, new JSONObject()
        .put("userId", "U1")
        .put("roleId", "R1")
        .put("orgId", "O1"), "R1");
  }

  /**
   * Posts {@code /session/environment} with {@code requestBody}, the user holding the roles in
   * {@code roleListData}; only {@code enteredRoleId} resolves to a {@link Role}, so entering with
   * any other role fails instead of passing by accident.
   */
  private CapturedResponse enterEnvironment(GoSessionRecord sessionRecord,
      EtendoGoJwtSupport.RoleListData roleListData, JSONObject requestBody, String enteredRoleId)
      throws Exception {
    return enterEnvironment(sessionRecord, roleListData, requestBody, enteredRoleId,
        mock(OBDal.class));
  }

  /** As above, with the {@link OBDal} the servlet sees, so a test can verify its commits. */
  private CapturedResponse enterEnvironment(GoSessionRecord sessionRecord,
      EtendoGoJwtSupport.RoleListData roleListData, JSONObject requestBody, String enteredRoleId,
      OBDal obDal) throws Exception {
    when(goSessionService.resolve("tok")).thenReturn(sessionRecord);

    Account account = mock(Account.class);
    when(account.getEmail()).thenReturn(EMAIL);

    User user = mock(User.class);
    Role role = mock(Role.class);
    when(obDal.get(User.class, "U1")).thenReturn(user);
    when(obDal.get(Role.class, enteredRoleId)).thenReturn(role);

    DecodedJWT decoded = mock(DecodedJWT.class);
    Claim userClaim = claim("U1");
    Claim roleClaim = claim(enteredRoleId);
    Claim clientClaim = claim("C1");
    Claim orgClaim = claim("O1");
    Claim warehouseClaim = claim("W1");
    when(decoded.getClaim("user")).thenReturn(userClaim);
    when(decoded.getClaim("role")).thenReturn(roleClaim);
    when(decoded.getClaim("client")).thenReturn(clientClaim);
    when(decoded.getClaim("organization")).thenReturn(orgClaim);
    when(decoded.getClaim("warehouse")).thenReturn(warehouseClaim);

    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EtendoGoJwtDalHelper> dal = mockStatic(EtendoGoJwtDalHelper.class);
        MockedStatic<EtendoGoJwtSupport> supp = mockStatic(EtendoGoJwtSupport.class);
        MockedStatic<OBDal> obDalStatic = mockStatic(OBDal.class);
        MockedStatic<SecureWebServicesUtils> sws = mockStatic(SecureWebServicesUtils.class)) {
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountById("ACC1")).thenReturn(account);
      supp.when(() -> EtendoGoJwtSupport.isEnvironmentUserOwnedByAccount(any(), eq("U1")))
          .thenReturn(true);
      supp.when(() -> EtendoGoJwtSupport.loadRoleListData("U1")).thenReturn(roleListData);
      obDalStatic.when(OBDal::getInstance).thenReturn(obDal);
      sws.when(() -> SecureWebServicesUtils.generateToken(user, role)).thenReturn("jwt");
      sws.when(() -> SecureWebServicesUtils.decodeToken("jwt")).thenReturn(decoded);

      servlet.doPost(postEnv(requestBody.toString(), "tok", CSRF), resp.response);
    }
    return resp;
  }

  /** The role the session was rotated into: what every later request is authorized with. */
  private String rotatedRoleId() {
    ArgumentCaptor<GoSessionRecord> captor = ArgumentCaptor.forClass(GoSessionRecord.class);
    verify(goSessionService).rotate(captor.capture());
    return captor.getValue().getRoleId();
  }

  private static JSONObject roleEntry(String roleId, String... orgIds) throws Exception {
    JSONArray orgList = new JSONArray();
    for (String orgId : orgIds) {
      orgList.put(new JSONObject().put("id", orgId));
    }
    return new JSONObject().put("id", roleId).put("orgList", orgList);
  }

  /** The client never sends a role, only its first organization (EnvSelectStep/loginEnvironment). */
  private static JSONObject entryWithoutRole() throws Exception {
    return new JSONObject().put("userId", "U1").put("orgId", "O1");
  }

  /** ETP-5096 — an entry with no role enters with the user's default role, not the oldest one. */
  @Test
  public void environmentEntryWithoutARoleUsesTheDefaultRole() throws Exception {
    when(goSessionService.rotate(any())).thenReturn(
        new IssuedGoSession("newsess", "newref", "newcsrf", new GoSessionRecord()));
    EtendoGoJwtSupport.RoleListData roles = new EtendoGoJwtSupport.RoleListData("R-OLD", "R-DEF",
        new JSONArray().put(roleEntry("R-OLD", "O1")).put(roleEntry("R-DEF", "O1")));

    CapturedResponse resp = enterEnvironment(sessionInEnvironment("O1"), roles,
        entryWithoutRole(), "R-DEF");

    assertEquals(200, resp.status);
    assertEquals("R-DEF", rotatedRoleId());
  }

  /**
   * ETP-5096 — the default role cannot open the organization the client sends, so entry keeps the
   * oldest role it used before instead of answering a 403 to someone who could enter yesterday.
   */
  @Test
  public void environmentEntryKeepsTheOldestRoleWhenTheDefaultCannotOpenTheOrg() throws Exception {
    when(goSessionService.rotate(any())).thenReturn(
        new IssuedGoSession("newsess", "newref", "newcsrf", new GoSessionRecord()));
    EtendoGoJwtSupport.RoleListData roles = new EtendoGoJwtSupport.RoleListData("R-OLD", "R-DEF",
        new JSONArray().put(roleEntry("R-OLD", "O1")).put(roleEntry("R-DEF", "O2")));

    CapturedResponse resp = enterEnvironment(sessionInEnvironment("O1"), roles,
        entryWithoutRole(), "R-OLD");

    assertEquals(200, resp.status);
    assertEquals("R-OLD", rotatedRoleId());
  }

  /** An explicit role is still honoured as requested, default or not. */
  @Test
  public void environmentEntryWithAnExplicitRoleIgnoresTheDefault() throws Exception {
    when(goSessionService.rotate(any())).thenReturn(
        new IssuedGoSession("newsess", "newref", "newcsrf", new GoSessionRecord()));
    EtendoGoJwtSupport.RoleListData roles = new EtendoGoJwtSupport.RoleListData("R-OLD", "R-DEF",
        new JSONArray().put(roleEntry("R-OLD", "O1")).put(roleEntry("R-DEF", "O1")));

    CapturedResponse resp = enterEnvironment(sessionInEnvironment("O1"), roles,
        entryWithoutRole().put("roleId", "R-OLD"), "R-OLD");

    assertEquals(200, resp.status);
    assertEquals("R-OLD", rotatedRoleId());
  }

  @Test
  public void createViaSsoSetsCookieWithoutLeakingToken() throws Exception {
    EtendoGoSsoAssertion assertion = mock(EtendoGoSsoAssertion.class);
    when(assertion.getProvider()).thenReturn("google");
    when(assertion.getSubject()).thenReturn("sub-1");
    when(assertion.getEmail()).thenReturn(EMAIL);
    when(assertion.getName()).thenReturn("SSO User");
    when(ssoRegistry.verify(eq("google"), any(), anyString())).thenReturn(assertion);

    Account account = mock(Account.class);
    when(account.getId()).thenReturn("ACC1");
    when(account.getEmail()).thenReturn(EMAIL);
    when(account.getName()).thenReturn("SSO User");

    IssuedGoSession issued = new IssuedGoSession("sess-sso", "ref-sso", "csrf-sso",
        new GoSessionRecord());
    when(goSessionService.create(eq("ACC1"), eq("sso"), any(), any())).thenReturn(issued);

    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EtendoGoJwtDalHelper> dal = mockStatic(EtendoGoJwtDalHelper.class)) {
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountBySsoIdentity("google", "sub-1"))
          .thenReturn(account);
      servlet.doPost(jsonPost("/session/sso/google",
          new JSONObject().put("credential", "google-id-token")), resp.response);
    }

    assertEquals(200, resp.status);
    assertNotNull(resp.cookie(GoSessionSecurity.COOKIE_NAME));
    assertNotNull(resp.cookie(GoSessionSecurity.REFRESH_COOKIE_NAME));
    JSONObject body = new JSONObject(resp.body.toString());
    assertFalse("platform token must NOT be in the body", body.has("token"));
    assertEquals("csrf-sso", body.getString("csrfToken"));
  }

  // ETP-5806 follow-up — writeSessionResponse() is the shared tail of register/login/SSO session
  // creation; before this fix it built { status, account, csrfToken } and never called
  // buildSessionCapabilities(), so a brand-new account's very first session (the one onboarding's
  // CompanyStep reads) always saw capabilities as {} on the frontend even with the flag on. These
  // three tests exercise each creation path end to end (not buildSessionCapabilities() directly,
  // already covered by EtendoGoJwtServletOnboardingPreflightTest) and check the flag is targeted
  // at the correct account email in each one.

  /** {@code POST /sws/go/session} (login): capabilities is evaluated for the authenticating account. */
  @Test
  public void loginSessionIncludesCapabilitiesForTheAuthenticatingAccount() throws Exception {
    Account account = mock(Account.class);
    when(account.getId()).thenReturn("ACC1");
    when(account.getEmail()).thenReturn(EMAIL);
    when(account.getName()).thenReturn("User");
    when(account.getPasswordHash()).thenReturn(storedHash(PASSWORD));
    when(goSessionService.create(eq("ACC1"), eq("password"), any(), any())).thenReturn(
        new IssuedGoSession("sess-token-xyz", "refresh-abc", "csrf-xyz", new GoSessionRecord()));

    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EtendoGoJwtDalHelper> dal = mockStatic(EtendoGoJwtDalHelper.class);
        MockedStatic<GoFeatureFlags> flags = mockStructuredAddressFlagTargetedAt(EMAIL)) {
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountByEmail(EMAIL)).thenReturn(account);
      dal.when(() -> EtendoGoJwtDalHelper.hasLocalPassword(account)).thenReturn(true);

      servlet.doPost(jsonPost("/session", new JSONObject().put("email", EMAIL).put("password", PASSWORD)),
          resp.response);

      flags.verify(() -> GoFeatureFlags.isEnabled(eq(GoFeatureFlags.FLAG_STRUCTURED_ADDRESS_FOR_SEPA),
          argThat(c -> EMAIL.equals(c.getTargetingKey()))));
    }

    assertEquals(200, resp.status);
    JSONObject body = new JSONObject(resp.body.toString());
    assertTrue("login response must carry the per-account capability", body.has("capabilities"));
    assertTrue(body.getJSONObject("capabilities").getBoolean("structuredAddressForSepa"));
  }

  /**
   * {@code POST /sws/go/session/link}: capabilities is evaluated for the account the link opens.
   * ETP-6782: this is how a new sign-up gets its first session now, since registering opens none.
   */
  @Test
  public void linkSessionIncludesCapabilitiesForTheNewAccount() throws Exception {
    Account account = mock(Account.class);
    when(account.getId()).thenReturn("ACC1");
    when(account.getEmail()).thenReturn(EMAIL);
    when(account.getName()).thenReturn("User");
    when(goSessionService.create(eq("ACC1"), eq("link"), any(), any())).thenReturn(
        new IssuedGoSession("session-link", "refresh-link", "csrf-link", new GoSessionRecord()));

    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EtendoGoJwtDalHelper> dal = mockStatic(EtendoGoJwtDalHelper.class);
        MockedStatic<SignupAccountDalHelper> signup = mockStatic(SignupAccountDalHelper.class);
        MockedStatic<GoFeatureFlags> flags = mockStructuredAddressFlagTargetedAt(EMAIL)) {
      signup.when(() -> SignupAccountDalHelper.findAccountByLoginLinkHash(
          eq(AccountRegistrationService.hashAuthToken("link-token")), any())).thenReturn(account);
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountById("ACC1")).thenReturn(account);
      signup.when(() -> SignupAccountDalHelper.environmentUserId(account)).thenReturn("USER1");

      servlet.doPost(jsonPost("/session/link", new JSONObject().put("token", "link-token")),
          resp.response);

      flags.verify(() -> GoFeatureFlags.isEnabled(eq(GoFeatureFlags.FLAG_STRUCTURED_ADDRESS_FOR_SEPA),
          argThat(c -> EMAIL.equals(c.getTargetingKey()))));
    }

    assertEquals(200, resp.status);
    JSONObject body = new JSONObject(resp.body.toString());
    assertTrue("link response must carry the per-account capability", body.has("capabilities"));
    assertTrue(body.getJSONObject("capabilities").getBoolean("structuredAddressForSepa"));
  }

  /** {@code POST /sws/go/session/sso/{provider}}: capabilities is evaluated for the SSO account. */
  @Test
  public void ssoSessionIncludesCapabilitiesForTheAuthenticatedAccount() throws Exception {
    EtendoGoSsoAssertion assertion = mock(EtendoGoSsoAssertion.class);
    when(assertion.getProvider()).thenReturn("google");
    when(assertion.getSubject()).thenReturn("sub-1");
    when(assertion.getEmail()).thenReturn(EMAIL);
    when(assertion.getName()).thenReturn("SSO User");
    when(ssoRegistry.verify(eq("google"), any(), anyString())).thenReturn(assertion);

    Account account = mock(Account.class);
    when(account.getId()).thenReturn("ACC1");
    when(account.getEmail()).thenReturn(EMAIL);
    when(account.getName()).thenReturn("SSO User");
    when(goSessionService.create(eq("ACC1"), eq("sso"), any(), any())).thenReturn(
        new IssuedGoSession("sess-sso", "ref-sso", "csrf-sso", new GoSessionRecord()));

    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<EtendoGoJwtDalHelper> dal = mockStatic(EtendoGoJwtDalHelper.class);
        MockedStatic<GoFeatureFlags> flags = mockStructuredAddressFlagTargetedAt(EMAIL)) {
      dal.when(() -> EtendoGoJwtDalHelper.findActiveAccountBySsoIdentity("google", "sub-1"))
          .thenReturn(account);

      servlet.doPost(jsonPost("/session/sso/google",
          new JSONObject().put("credential", "google-id-token")), resp.response);

      flags.verify(() -> GoFeatureFlags.isEnabled(eq(GoFeatureFlags.FLAG_STRUCTURED_ADDRESS_FOR_SEPA),
          argThat(c -> EMAIL.equals(c.getTargetingKey()))));
    }

    assertEquals(200, resp.status);
    JSONObject body = new JSONObject(resp.body.toString());
    assertTrue("SSO response must carry the per-account capability", body.has("capabilities"));
    assertTrue(body.getJSONObject("capabilities").getBoolean("structuredAddressForSepa"));
  }

  /**
   * Stubs {@code GoFeatureFlags.isEnabled(FLAG_STRUCTURED_ADDRESS_FOR_SEPA, ...)} to resolve
   * {@code true} ONLY when the context's targeting key is exactly {@code targetedEmail}, and
   * {@code false} for every other context — including an account-less one. This way a test that
   * forgets to pass the account's own email through to {@code buildSessionCapabilities} (e.g. a
   * regression that reintroduces a {@code null}/wrong account) fails on the capability assertion
   * instead of passing by accident.
   */
  private static MockedStatic<GoFeatureFlags> mockStructuredAddressFlagTargetedAt(
      String targetedEmail) {
    MockedStatic<GoFeatureFlags> flags = mockStatic(GoFeatureFlags.class);
    flags.when(() -> GoFeatureFlags.isEnabled(eq(GoFeatureFlags.FLAG_STRUCTURED_ADDRESS_FOR_SEPA),
        any())).thenReturn(false);
    flags.when(() -> GoFeatureFlags.isEnabled(eq(GoFeatureFlags.FLAG_STRUCTURED_ADDRESS_FOR_SEPA),
        argThat(ctx -> ctx != null && targetedEmail.equals(ctx.getTargetingKey()))))
        .thenReturn(true);
    return flags;
  }

  private static String errorMessage(CapturedResponse resp) throws Exception {
    return new JSONObject(resp.body.toString()).getJSONObject("error").getString("message");
  }

  private static Claim claim(String value) {
    Claim c = mock(Claim.class);
    when(c.asString()).thenReturn(value);
    return c;
  }

  private static HttpServletRequest postEnv(String bodyJson, String cookieValue, String csrf)
      throws Exception {
    HttpServletRequest req = mock(HttpServletRequest.class);
    when(req.getMethod()).thenReturn("POST");
    when(req.getPathInfo()).thenReturn("/session/environment");
    when(req.getContentType()).thenReturn("application/json");
    when(req.getReader()).thenReturn(new BufferedReader(new StringReader(bodyJson)));
    when(req.getHeader("Origin")).thenReturn(ORIGIN);
    when(req.getHeader("Referer")).thenReturn(null);
    when(req.getHeader(GoSessionSecurity.CSRF_HEADER)).thenReturn(csrf);
    when(req.getRequestURL()).thenReturn(new StringBuffer(ORIGIN + "/sws/go/session/environment"));
    if (cookieValue != null) {
      when(req.getCookies()).thenReturn(
          new Cookie[] { new Cookie(GoSessionSecurity.COOKIE_NAME, cookieValue) });
    } else {
      when(req.getCookies()).thenReturn(null);
    }
    return req;
  }

  @Test
  public void refreshRotatesAndSetsNewCookies() throws Exception {
    IssuedGoSession rotated = new IssuedGoSession("newtok", "newref", "newcsrf", new GoSessionRecord());
    when(goSessionService.refresh("rtok")).thenReturn(rotated);

    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class)) {
      servlet.doPost(postRefresh("rtok"), resp.response);
    }

    assertEquals(200, resp.status);
    assertTrue(resp.cookie(GoSessionSecurity.COOKIE_NAME)
        .startsWith(GoSessionSecurity.COOKIE_NAME + "=newtok"));
    assertTrue(resp.cookie(GoSessionSecurity.REFRESH_COOKIE_NAME)
        .startsWith(GoSessionSecurity.REFRESH_COOKIE_NAME + "=newref"));
    assertEquals("newcsrf", new JSONObject(resp.body.toString()).getString("csrfToken"));
  }

  @Test
  public void refreshWithoutCookieReturns401() throws Exception {
    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class)) {
      servlet.doPost(postRefresh(null), resp.response);
    }
    assertEquals(401, resp.status);
    verify(goSessionService, never()).refresh(anyString());
  }

  @Test
  public void refreshWithInvalidTokenReturns401AndClearsCookies() throws Exception {
    when(goSessionService.refresh("rtok")).thenReturn(null);

    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class)) {
      servlet.doPost(postRefresh("rtok"), resp.response);
    }

    assertEquals(401, resp.status);
    assertTrue(resp.cookie(GoSessionSecurity.COOKIE_NAME).contains("Max-Age=0"));
  }

  @Test
  public void refreshWithForeignOriginIsForbidden() throws Exception {
    HttpServletRequest req = mock(HttpServletRequest.class);
    when(req.getMethod()).thenReturn("POST");
    when(req.getPathInfo()).thenReturn("/session/refresh");
    when(req.getHeader("Origin")).thenReturn("https://evil.example.test");
    when(req.getHeader("Referer")).thenReturn(null);
    when(req.getRequestURL()).thenReturn(new StringBuffer(ORIGIN + "/sws/go/session/refresh"));
    when(req.getCookies()).thenReturn(
        new Cookie[] { new Cookie(GoSessionSecurity.REFRESH_COOKIE_NAME, "rtok") });

    CapturedResponse resp = new CapturedResponse();
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class)) {
      servlet.doPost(req, resp.response);
    }

    assertEquals(403, resp.status);
    assertEquals("Origin not allowed", errorMessage(resp));
    verify(goSessionService, never()).refresh(anyString());
  }

  private static HttpServletRequest postRefresh(String refreshCookieValue) {
    HttpServletRequest req = mock(HttpServletRequest.class);
    when(req.getMethod()).thenReturn("POST");
    when(req.getPathInfo()).thenReturn("/session/refresh");
    when(req.getHeader("Origin")).thenReturn(ORIGIN);
    when(req.getHeader("Referer")).thenReturn(null);
    when(req.getRequestURL()).thenReturn(new StringBuffer(ORIGIN + "/sws/go/session/refresh"));
    if (refreshCookieValue != null) {
      when(req.getCookies()).thenReturn(
          new Cookie[] { new Cookie(GoSessionSecurity.REFRESH_COOKIE_NAME, refreshCookieValue) });
    } else {
      when(req.getCookies()).thenReturn(null);
    }
    return req;
  }

  private static String storedHash(String password) throws Exception {
    byte[] salt = new byte[16];
    MessageDigest md = MessageDigest.getInstance("SHA-256");
    md.update(salt);
    byte[] hash = md.digest(password.getBytes(StandardCharsets.UTF_8));
    return Base64.getEncoder().encodeToString(salt) + ":" + Base64.getEncoder().encodeToString(hash);
  }

  private static HttpServletRequest jsonPost(String path, JSONObject body) throws Exception {
    HttpServletRequest req = mock(HttpServletRequest.class);
    when(req.getMethod()).thenReturn("POST");
    when(req.getPathInfo()).thenReturn(path);
    when(req.getContentType()).thenReturn("application/json");
    when(req.getReader()).thenReturn(new BufferedReader(new StringReader(body.toString())));
    return req;
  }

  private static HttpServletRequest deleteRequest(String cookieValue, String csrf) {
    HttpServletRequest req = mock(HttpServletRequest.class);
    when(req.getMethod()).thenReturn("DELETE");
    when(req.getPathInfo()).thenReturn("/session");
    when(req.getCookies()).thenReturn(
        new Cookie[] { new Cookie(GoSessionSecurity.COOKIE_NAME, cookieValue) });
    when(req.getHeader("Origin")).thenReturn(ORIGIN);
    when(req.getHeader("Referer")).thenReturn(null);
    when(req.getHeader(GoSessionSecurity.CSRF_HEADER)).thenReturn(csrf);
    when(req.getRequestURL()).thenReturn(new StringBuffer(ORIGIN + "/sws/go/session"));
    return req;
  }

  /** Mock {@link HttpServletResponse} that captures status, headers, {@code Set-Cookie}s and body. */
  private static final class CapturedResponse {
    final HttpServletResponse response = mock(HttpServletResponse.class);
    final Map<String, String> headers = new HashMap<>();
    final List<String> setCookies = new ArrayList<>();
    final StringWriter body = new StringWriter();
    int status;

    CapturedResponse() {
      try {
        doAnswer(inv -> {
          headers.put(inv.getArgument(0), inv.getArgument(1));
          return null;
        }).when(response).setHeader(anyString(), anyString());
        doAnswer(inv -> {
          if ("Set-Cookie".equals(inv.<String>getArgument(0))) {
            setCookies.add(inv.getArgument(1));
          }
          return null;
        }).when(response).addHeader(anyString(), anyString());
        doAnswer(inv -> {
          status = inv.getArgument(0);
          return null;
        }).when(response).setStatus(anyInt());
        when(response.getWriter()).thenReturn(new PrintWriter(body));
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
    }

    /** The {@code Set-Cookie} value for the given cookie name, or {@code null}. */
    String cookie(String name) {
      return setCookies.stream().filter(c -> c.startsWith(name + "=")).findFirst().orElse(null);
    }
  }
}
