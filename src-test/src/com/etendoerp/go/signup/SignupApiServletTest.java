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
package com.etendoerp.go.signup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.BufferedReader;
import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.time.LocalDate;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.apache.logging.log4j.Level;
import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.openbravo.dal.core.OBContext;

import com.etendoerp.go.accounts.AccessGrantAdmin;
import com.etendoerp.go.accounts.AccountGroupService;
import com.etendoerp.go.accounts.DemoExpiryService;
import com.etendoerp.go.rest.AccountRegistrationService;
import com.etendoerp.go.rest.AccountRegistrationService.EmailStatus;
import com.etendoerp.go.rest.SignupAccountService;
import com.etendoerp.go.rest.SignupAccountService.LinkRefusal;
import com.etendoerp.go.rest.SignupAccountService.LoginLink;
import com.etendoerp.go.rest.SignupAccountService.DemoReplacement;
import com.etendoerp.go.rest.SignupAccountService.ReplaceOutcome;
import com.etendoerp.go.rest.SignupAccountService.RetryOutcome;
import com.etendoerp.go.usageevents.LogCapture;

/**
 * Routing, key authentication and the error contract of the signup API (ETP-5847). The services
 * are mocked: what is under test is what the caller receives.
 *
 * <p>ETP-6223: the demo expiry and the account groups, on a servlet wired to mocked
 * {@link DemoExpiryService} and {@link AccountGroupService}.
 *
 * @covers com.etendoerp.go.signup.SignupApiServlet
 * @covers com.etendoerp.go.signup.SignupOptions
 * @covers com.etendoerp.go.signup.SignupAdminRequests
 *
 * <p>ETP-6515: the extended access calls, on {@link #adminServlet} with a mocked
 * {@link AccessGrantAdmin}.
 */
class SignupApiServletTest {

  private static final String KEY = "test-web-key";
  private static final String ACCOUNT_ID = "0123456789ABCDEF0123456789ABCDEF";

  private final AccountRegistrationService registration = mock(AccountRegistrationService.class);
  private final SignupAccountService signups = mock(SignupAccountService.class);
  private final SignupApiServlet servlet = new SignupApiServlet(registration, signups);
  private final DemoExpiryService demoExpiry = mock(DemoExpiryService.class);
  private final AccountGroupService groups = mock(AccountGroupService.class);
  private final SignupApiServlet adminServlet =
      new SignupApiServlet(registration, signups, demoExpiry, groups);
  private final AccessGrantAdmin accessGrants = mock(AccessGrantAdmin.class);
  private static final String CLIENT_ID = "FEDCBA9876543210FEDCBA9876543210";

  private final HttpServletRequest request = mock(HttpServletRequest.class);
  private final HttpServletResponse response = mock(HttpServletResponse.class);
  private final StringWriter body = new StringWriter();
  private final Map<String, String> headers = new HashMap<>();
  private int status;

  private MockedStatic<OBContext> obContext;

  @BeforeEach
  void setUp() throws Exception {
    adminServlet.accessGrants = accessGrants;
    System.setProperty(SignupApiKeys.PROPERTY, "web:" + SignupApiKeysTest.hashOf(KEY));
    obContext = mockStatic(OBContext.class);
    when(response.getWriter()).thenReturn(new PrintWriter(body));
    Mockito.doAnswer(call -> status = call.getArgument(0)).when(response).setStatus(Mockito.anyInt());
    Mockito.doAnswer(call -> headers.put(call.getArgument(0), call.getArgument(1)))
        .when(response).setHeader(anyString(), anyString());
  }

  @AfterEach
  void tearDown() {
    obContext.close();
    System.clearProperty(SignupApiKeys.PROPERTY);
    System.clearProperty(SignupDemoReplacement.CHANNELS_PROPERTY);
  }

  private void call(String method, String path, String key, String json) throws Exception {
    when(request.getMethod()).thenReturn(method);
    when(request.getPathInfo()).thenReturn(path);
    when(request.getHeader(SignupApiKeys.HEADER)).thenReturn(key);
    when(request.getReader()).thenReturn(new BufferedReader(new StringReader(json)));
    servlet.service(request, response);
  }

  private void call(String method, String path, String json) throws Exception {
    call(method, path, KEY, json);
  }

  /** A call to the servlet whose ETP-6223 services are mocked. */
  private void admin(String method, String path, String json) throws Exception {
    when(request.getMethod()).thenReturn(method);
    when(request.getPathInfo()).thenReturn(path);
    when(request.getHeader(SignupApiKeys.HEADER)).thenReturn(KEY);
    when(request.getReader()).thenReturn(new BufferedReader(new StringReader(json)));
    adminServlet.service(request, response);
  }

  private JSONObject json() throws Exception {
    return new JSONObject(body.toString());
  }

  private JSONObject error() throws Exception {
    return json().getJSONObject("error");
  }

  private static String validAccount() throws Exception {
    return new JSONObject()
        .put("name", "Ana García")
        .put("email", "ana@empresa.es")
        .put("companyName", "Empresa SL")
        .put("countryCode", "ES")
        .put("sendEmails", false)
        .toString();
  }

  @Test
  void aCallWithoutAKeyIsRefusedBeforeAnything() throws Exception {
    call("POST", "/accounts", null, validAccount());

    assertEquals(401, status);
    assertEquals("INVALID_API_KEY", error().getString("code"));
    verifyNoInteractions(registration, signups);
  }

  @Test
  void aCallWithAnUnknownKeyIsRefused() throws Exception {
    call("GET", "/config", "guessed", "");

    assertEquals(401, status);
    assertEquals("INVALID_API_KEY", error().getString("code"));
  }

  @Test
  void configPublishesTheOptionsAndIsNeverCached() throws Exception {
    call("GET", "/config", "");

    assertEquals(200, status);
    assertEquals("ES", json().getJSONArray("countries").getJSONObject(0).getString("code"));
    assertEquals(40, json().getJSONObject("limits").getInt("companyName"));
    assertFalse(json().has("password"));
    assertEquals("no-store", headers.get("Cache-Control"));
  }

  @Test
  void anUnknownPathIsNotFound() throws Exception {
    call("GET", "/nope", "");

    assertEquals(404, status);
    assertEquals("NOT_FOUND", error().getString("code"));
  }

  @Test
  void theWrongMethodIsRefused() throws Exception {
    // ETP-6515: GET /accounts is the lookup by email now, so PUT is the method /accounts refuses.
    call("PUT", "/accounts", "");

    assertEquals(405, status);
    assertEquals("METHOD_NOT_ALLOWED", error().getString("code"));
  }

  @Test
  void aBodyThatIsNotJsonIsAnInvalidRequest() throws Exception {
    call("POST", "/accounts", "not json");

    assertEquals(400, status);
    assertEquals("INVALID_REQUEST", error().getString("code"));
  }

  @Test
  void aValidationErrorNamesTheField() throws Exception {
    call("POST", "/accounts", new JSONObject(validAccount()).put("taxId", "123").toString());

    assertEquals(400, status);
    assertEquals("INVALID_TAX_ID_FORMAT", error().getString("code"));
    assertEquals("taxId", error().getString("field"));
    verifyNoInteractions(signups);
  }

  @Test
  void aNewAddressIsCreatedUnderTheKeysChannelAndAnsweredAtOnce() throws Exception {
    when(registration.emailStatus("ana@empresa.es")).thenReturn(EmailStatus.AVAILABLE);
    when(signups.create(any())).thenReturn(ACCOUNT_ID);

    call("POST", "/accounts/", validAccount());

    assertEquals(202, status);
    assertEquals(ACCOUNT_ID, json().getString("accountId"));
    assertEquals("provisioning", json().getString("status"));
    verify(signups).create(argThat(account -> "web".equals(account.channel())
        && !account.sendEmails() && "ana@empresa.es".equals(account.email())
        && account.onboardingDraft().contains("\"clientName\":\"Empresa SL\"")));
  }

  @Test
  void aRegisteredAddressIsTold() throws Exception {
    when(registration.emailStatus("ana@empresa.es")).thenReturn(EmailStatus.REGISTERED);

    call("POST", "/accounts", validAccount());

    assertEquals(409, status);
    assertEquals("EMAIL_ALREADY_REGISTERED", error().getString("code"));
    assertEquals("email", error().getString("field"));
    verify(signups, never()).create(any());
  }

  @Test
  void anAddressWaitingForItsConfirmationIsTold() throws Exception {
    when(registration.emailStatus("ana@empresa.es")).thenReturn(EmailStatus.PENDING_VERIFICATION);

    call("POST", "/accounts", validAccount());

    assertEquals(409, status);
    assertEquals("EMAIL_PENDING_VERIFICATION", error().getString("code"));
  }

  @Test
  void aReservedCompanyNameIsRefused() throws Exception {
    when(registration.isReservedCompanyName("Empresa SL")).thenReturn(true);

    call("POST", "/accounts", validAccount());

    assertEquals(400, status);
    assertEquals("RESERVED_COMPANY_NAME", error().getString("code"));
  }

  @Test
  void aServerFailureIsAStableCodeWithoutDetail() throws Exception {
    when(registration.emailStatus(anyString())).thenThrow(new IllegalStateException("db down"));

    call("POST", "/accounts", validAccount());

    assertEquals(500, status);
    assertEquals("SIGNUP_SERVER_ERROR", error().getString("code"));
    assertFalse(body.toString().contains("db down"));
  }

  @Test
  void aServerFailureLogsTheOperationWithoutPersonalData() throws Exception {
    when(registration.emailStatus(anyString()))
        .thenThrow(new IllegalStateException("db down x@y.com"));

    try (LogCapture log = LogCapture.of(SignupApiServlet.class)) {
      call("POST", "/accounts", validAccount());

      String line = onlyError(log);
      assertTrue(line.startsWith("Signup request failed: method=POST route=/accounts channel=web "
          + "exception=java.lang.IllegalStateException"), line);
      assertFalse(line.contains("db down"), line);
      assertFalse(line.contains("@"), line);
    }
  }

  @Test
  void aServerFailureOnAnAccountLogsTheRouteWithoutItsId() throws Exception {
    when(demoExpiry.update(any(), any())).thenThrow(new IllegalStateException("db down"));

    try (LogCapture log = LogCapture.of(SignupApiServlet.class)) {
      admin("PATCH", "/accounts/" + ACCOUNT_ID, "{\"demoExpiresAt\":\"2026-12-01\"}");

      String line = onlyError(log);
      assertEquals(500, status);
      assertTrue(line.contains("method=PATCH route=/accounts/{id} channel=web "), line);
      assertFalse(line.contains(ACCOUNT_ID), line);
    }
  }

  private static String onlyError(LogCapture log) {
    List<String> errors = log.messages(Level.ERROR);
    assertEquals(1, errors.size());
    return errors.get(0);
  }

  @Test
  void statusReportsTheSignupState() throws Exception {
    when(signups.status(ACCOUNT_ID)).thenReturn(new SignupAccountService.Status(ACCOUNT_ID,
        "ana@empresa.es", "failed", "Organization not found"));

    call("GET", "/accounts/" + ACCOUNT_ID.toLowerCase(), "");

    assertEquals(200, status);
    assertEquals("failed", json().getString("status"));
    assertEquals("Organization not found", json().getString("error"));
  }

  @Test
  void statusOfAnAccountTheApiDidNotCreateIsNotFound() throws Exception {
    call("GET", "/accounts/" + ACCOUNT_ID, "");

    assertEquals(404, status);
    assertEquals("ACCOUNT_NOT_FOUND", error().getString("code"));
  }

  @Test
  void aLoginLinkIsReturnedAndMailedOnRequest() throws Exception {
    when(signups.issueLoginLink(ACCOUNT_ID, true, "en_US")).thenReturn(new LoginLink(
        "https://app/onboarding?loginToken=t", new Date(0), true, null));

    call("POST", "/accounts/" + ACCOUNT_ID + "/login-link",
        "{\"sendEmail\":true,\"language\":\"en_US\"}");

    assertEquals(200, status);
    assertEquals("https://app/onboarding?loginToken=t", json().getString("link"));
    assertEquals("1970-01-01T00:00:00Z", json().getString("expiresAt"));
    assertTrue(json().getBoolean("emailSent"));
  }

  @Test
  void aLoginLinkNeedsNoBodyAndMailsNothingByDefault() throws Exception {
    when(signups.issueLoginLink(eq(ACCOUNT_ID), eq(false), isNull())).thenReturn(new LoginLink(
        "l", new Date(0), false, null));

    call("POST", "/accounts/" + ACCOUNT_ID + "/login-link", "");

    assertEquals(200, status);
    assertFalse(json().getBoolean("emailSent"));
  }

  @Test
  void aLoginLinkBeforeTheEnvironmentIsReadyIsAConflict() throws Exception {
    when(signups.issueLoginLink(eq(ACCOUNT_ID), eq(false), isNull()))
        .thenReturn(new LoginLink(null, null, false, LinkRefusal.NOT_READY));

    call("POST", "/accounts/" + ACCOUNT_ID + "/login-link", "");

    assertEquals(409, status);
    assertEquals("ENVIRONMENT_NOT_READY", error().getString("code"));
  }

  @Test
  void aLoginLinkWithoutAPublicAppUrlIsUnavailable() throws Exception {
    when(signups.issueLoginLink(eq(ACCOUNT_ID), eq(false), isNull()))
        .thenReturn(new LoginLink(null, null, false, LinkRefusal.NOT_CONFIGURED));

    call("POST", "/accounts/" + ACCOUNT_ID + "/login-link", "");

    assertEquals(503, status);
    assertEquals("LOGIN_LINK_UNAVAILABLE", error().getString("code"));
  }

  @Test
  void retryRunsAFailedCreationAgain() throws Exception {
    when(signups.retry(ACCOUNT_ID)).thenReturn(RetryOutcome.STARTED);

    call("POST", "/accounts/" + ACCOUNT_ID + "/retry", "");

    assertEquals(202, status);
    assertEquals("provisioning", json().getString("status"));
  }

  @Test
  void retryOfACreationThatDidNotFailIsRefused() throws Exception {
    when(signups.retry(ACCOUNT_ID)).thenReturn(RetryOutcome.NOT_FAILED);

    call("POST", "/accounts/" + ACCOUNT_ID + "/retry", "");

    assertEquals(409, status);
    assertEquals("RETRY_NOT_ALLOWED", error().getString("code"));
  }

  // ===================== ETP-6861: replacing a demo =====================

  private static final String REPLACE = "/accounts/" + ACCOUNT_ID + "/demo/replace";

  @Test
  void aChannelThatIsNotNamedMayNotReplaceADemo() throws Exception {
    call("POST", REPLACE, "");
    assertEquals(403, status);
    assertEquals("CHANNEL_NOT_ALLOWED", error().getString("code"));

    resetBody();
    System.setProperty(SignupDemoReplacement.CHANNELS_PROPERTY, "ci, crm");
    call("POST", REPLACE, "");
    assertEquals(403, status);
    verify(signups, never()).replaceDemo(anyString(), any());
  }

  @Test
  void unsetTheAgentChannelMayReplaceAndASetListOverridesIt() throws Exception {
    String agentKey = "agent-key-0123456789abcdef0123456789abcdef";
    System.setProperty(SignupApiKeys.PROPERTY, "web:" + SignupApiKeysTest.hashOf(KEY)
        + ",agent:" + SignupApiKeysTest.hashOf(agentKey));
    when(signups.replaceDemo(eq(ACCOUNT_ID), any())).thenReturn(ReplaceOutcome.STARTED);

    call("POST", REPLACE, agentKey, "");
    assertEquals(202, status);

    resetBody();
    System.setProperty(SignupDemoReplacement.CHANNELS_PROPERTY, "ci");
    call("POST", REPLACE, agentKey, "");
    assertEquals(403, status);
    assertEquals("CHANNEL_NOT_ALLOWED", error().getString("code"));
    verify(signups, times(1)).replaceDemo(anyString(), any());
  }

  @Test
  void aNamedChannelReplacesTheDemoWithTheGivenChanges() throws Exception {
    System.setProperty(SignupDemoReplacement.CHANNELS_PROPERTY, "ci,web");
    when(signups.replaceDemo(eq(ACCOUNT_ID), any())).thenReturn(ReplaceOutcome.STARTED);

    call("POST", REPLACE, "{\"companyName\":\" CI 21-12 \",\"includeSampleData\":true}");

    assertEquals(202, status);
    assertEquals("provisioning", json().getString("status"));
    verify(signups).replaceDemo(ACCOUNT_ID, new DemoReplacement("CI 21-12", true));
  }

  @Test
  void anEmptyBodyKeepsTheCurrentCompanyData() throws Exception {
    System.setProperty(SignupDemoReplacement.CHANNELS_PROPERTY, "web");
    when(signups.replaceDemo(eq(ACCOUNT_ID), any())).thenReturn(ReplaceOutcome.STARTED);

    call("POST", REPLACE, "");

    assertEquals(202, status);
    verify(signups).replaceDemo(ACCOUNT_ID, new DemoReplacement(null, null));
    verifyNoInteractions(registration);
  }

  @Test
  void aBadReplacementBodyIsRefusedBeforeAnythingChanges() throws Exception {
    System.setProperty(SignupDemoReplacement.CHANNELS_PROPERTY, "web");

    call("POST", REPLACE, "{\"companyName\":\"  \"}");
    assertEquals(400, status);
    assertEquals("companyName", error().getString("field"));

    resetBody();
    call("POST", REPLACE, "{\"includeSampleData\":\"yes\"}");
    assertEquals(400, status);

    resetBody();
    when(registration.isReservedCompanyName("Etendo")).thenReturn(true);
    call("POST", REPLACE, "{\"companyName\":\"Etendo\"}");
    assertEquals(400, status);
    assertEquals("RESERVED_COMPANY_NAME", error().getString("code"));

    verify(signups, never()).replaceDemo(anyString(), any());
  }

  @Test
  void eachRefusalHasItsOwnCode() throws Exception {
    System.setProperty(SignupDemoReplacement.CHANNELS_PROPERTY, "web");
    Object[][] cases = {
        {ReplaceOutcome.NOT_FOUND, 404, "ACCOUNT_NOT_FOUND"},
        {ReplaceOutcome.NOT_INTERNAL, 403, "DOMAIN_NOT_ALLOWED"},
        {ReplaceOutcome.NOT_VERIFIED, 409, "EMAIL_NOT_VERIFIED"},
        {ReplaceOutcome.IN_PROGRESS, 409, "PROVISIONING_IN_PROGRESS"},
        {ReplaceOutcome.FAILED, 409, "ENVIRONMENT_NOT_READY"},
        {ReplaceOutcome.OTHER_ENVIRONMENTS, 409, "ACCOUNT_HAS_OTHER_ENVIRONMENTS"},
    };
    for (Object[] refusal : cases) {
      resetBody();
      when(signups.replaceDemo(eq(ACCOUNT_ID), any())).thenReturn((ReplaceOutcome) refusal[0]);
      call("POST", REPLACE, "");
      assertEquals(refusal[1], status, refusal[0].toString());
      assertEquals(refusal[2], error().getString("code"));
    }
  }

  @Test
  void anAccountActionNeedsAPost() throws Exception {
    call("GET", "/accounts/" + ACCOUNT_ID + "/retry", "");

    assertEquals(405, status);
  }

  // ===================== ETP-6223: demo expiry =====================

  private static final LocalDate DECEMBER_FIRST = LocalDate.of(2026, 12, 1);

  @Test
  void theStatusAddsTheDemoExpiryAndTheGroups() throws Exception {
    when(signups.status(ACCOUNT_ID)).thenReturn(
        new SignupAccountService.Status(ACCOUNT_ID, "ana@empresa.es", "ready", null));
    when(signups.details(ACCOUNT_ID)).thenReturn(
        new SignupAccountService.Details(DECEMBER_FIRST, List.of("beta")));

    admin("GET", "/accounts/" + ACCOUNT_ID, "");

    assertEquals(200, status);
    assertEquals("ready", json().getString("status"));
    assertEquals("ana@empresa.es", json().getString("email"));
    assertEquals("2026-12-01", json().getString("demoExpiresAt"));
    assertEquals("beta", json().getJSONArray("groups").getString(0));
  }

  @Test
  void theStatusOfAnAccountWithNoDemoYetReportsNoExpiryAndNoGroups() throws Exception {
    when(signups.status(ACCOUNT_ID)).thenReturn(
        new SignupAccountService.Status(ACCOUNT_ID, "ana@empresa.es", "provisioning", null));
    when(signups.details(ACCOUNT_ID)).thenReturn(
        new SignupAccountService.Details(null, List.of()));

    admin("GET", "/accounts/" + ACCOUNT_ID, "");

    assertEquals(200, status);
    assertTrue(json().isNull("demoExpiresAt"));
    assertEquals(0, json().getJSONArray("groups").length());
  }

  @Test
  void patchMovesTheDemoExpiry() throws Exception {
    when(demoExpiry.update(ACCOUNT_ID, DECEMBER_FIRST)).thenReturn(
        new DemoExpiryService.Result(DemoExpiryService.Outcome.UPDATED, DECEMBER_FIRST));

    admin("PATCH", "/accounts/" + ACCOUNT_ID.toLowerCase(), "{\"demoExpiresAt\":\"2026-12-01\"}");

    assertEquals(200, status);
    assertEquals(ACCOUNT_ID, json().getString("accountId"));
    assertEquals("2026-12-01", json().getString("demoExpiresAt"));
    verifyNoInteractions(registration);
  }

  @Test
  void patchWithANullDateGoesBackToTheStandardTrial() throws Exception {
    LocalDate standardEnd = LocalDate.of(2026, 11, 20);
    when(demoExpiry.update(ACCOUNT_ID, null)).thenReturn(
        new DemoExpiryService.Result(DemoExpiryService.Outcome.UPDATED, standardEnd));

    admin("PATCH", "/accounts/" + ACCOUNT_ID, "{\"demoExpiresAt\":null}");

    assertEquals(200, status);
    assertEquals("2026-11-20", json().getString("demoExpiresAt"));
  }

  @Test
  void patchWithAnInvalidDateIsRefusedBeforeTouchingTheAccount() throws Exception {
    for (String value : List.of("\"2026-02-30\"", "\"01/12/2026\"", "\"2026-12-1\"",
        "\"tomorrow\"", "20261201", "\"\"")) {
      admin("PATCH", "/accounts/" + ACCOUNT_ID, "{\"demoExpiresAt\":" + value + "}");

      assertEquals(400, status, value);
      assertEquals("INVALID_DATE", error().getString("code"), value);
      assertEquals("demoExpiresAt", error().getString("field"), value);
      body.getBuffer().setLength(0);
      when(response.getWriter()).thenReturn(new PrintWriter(body));
    }
    verifyNoInteractions(demoExpiry);
  }

  @Test
  void patchWithoutTheDateIsRefused() throws Exception {
    admin("PATCH", "/accounts/" + ACCOUNT_ID, "{}");

    assertEquals(400, status);
    assertEquals("REQUIRED_FIELD", error().getString("code"));
    assertEquals("demoExpiresAt", error().getString("field"));
    verifyNoInteractions(demoExpiry);
  }

  @Test
  void patchOfAnAccountWithoutADemoIsRefused() throws Exception {
    when(demoExpiry.update(ACCOUNT_ID, DECEMBER_FIRST)).thenReturn(
        new DemoExpiryService.Result(DemoExpiryService.Outcome.NO_DEMO, null));

    admin("PATCH", "/accounts/" + ACCOUNT_ID, "{\"demoExpiresAt\":\"2026-12-01\"}");

    assertEquals(409, status);
    assertEquals("ACCOUNT_HAS_NO_DEMO", error().getString("code"));
  }

  @Test
  void patchOfAnUnknownAccountIsNotFound() throws Exception {
    when(demoExpiry.update(ACCOUNT_ID, DECEMBER_FIRST)).thenReturn(
        new DemoExpiryService.Result(DemoExpiryService.Outcome.ACCOUNT_NOT_FOUND, null));

    admin("PATCH", "/accounts/" + ACCOUNT_ID, "{\"demoExpiresAt\":\"2026-12-01\"}");

    assertEquals(404, status);
    assertEquals("ACCOUNT_NOT_FOUND", error().getString("code"));
  }

  @Test
  void patchNeedsAKey() throws Exception {
    when(request.getMethod()).thenReturn("PATCH");
    when(request.getPathInfo()).thenReturn("/accounts/" + ACCOUNT_ID);
    when(request.getReader()).thenReturn(
        new BufferedReader(new StringReader("{\"demoExpiresAt\":\"2026-12-01\"}")));

    adminServlet.service(request, response);

    assertEquals(401, status);
    verifyNoInteractions(demoExpiry);
  }

  // ===================== ETP-6223: groups =====================

  private static final AccountGroupService.GroupInfo BETA =
      new AccountGroupService.GroupInfo("beta", "Beta", "Beta users", true);

  @Test
  void aGroupIsCreated() throws Exception {
    when(groups.create("early-access", "Early access", null)).thenReturn(Optional.of(
        new AccountGroupService.GroupInfo("early-access", "Early access", null, true)));

    admin("POST", "/groups", "{\"key\":\"early-access\",\"name\":\" Early access \"}");

    assertEquals(201, status);
    assertEquals("early-access", json().getString("key"));
    assertEquals("Early access", json().getString("name"));
    assertTrue(json().isNull("description"));
    assertTrue(json().getBoolean("active"));
  }

  @Test
  void aDuplicateGroupKeyIsRefused() throws Exception {
    when(groups.create("beta", "Beta", "Again")).thenReturn(Optional.empty());

    admin("POST", "/groups", "{\"key\":\"beta\",\"name\":\"Beta\",\"description\":\"Again\"}");

    assertEquals(409, status);
    assertEquals("GROUP_ALREADY_EXISTS", error().getString("code"));
    assertEquals("key", error().getString("field"));
  }

  @Test
  void aGroupKeyOutsideItsAlphabetIsRefused() throws Exception {
    for (String key : List.of("Beta", "beta users", "-beta", "beta.users", "béta")) {
      admin("POST", "/groups", new JSONObject().put("key", key).put("name", "Beta").toString());

      assertEquals(400, status, key);
      assertEquals("INVALID_GROUP_KEY", error().getString("code"), key);
      body.getBuffer().setLength(0);
      when(response.getWriter()).thenReturn(new PrintWriter(body));
    }
    verifyNoInteractions(groups);
  }

  @Test
  void aGroupNeedsAKeyAndAName() throws Exception {
    admin("POST", "/groups", "{\"key\":\"beta\"}");

    assertEquals(400, status);
    assertEquals("REQUIRED_FIELD", error().getString("code"));
    assertEquals("name", error().getString("field"));
    verifyNoInteractions(groups);
  }

  @Test
  void aGroupFieldOverItsColumnIsTooLong() throws Exception {
    admin("POST", "/groups", new JSONObject().put("key", "beta").put("name", "Beta")
        .put("description", "x".repeat(256)).toString());

    assertEquals(400, status);
    assertEquals("FIELD_TOO_LONG", error().getString("code"));
    assertEquals("description", error().getString("field"));
    assertEquals(255, error().getInt("max"));
  }

  @Test
  void theGroupsAreListed() throws Exception {
    when(groups.list()).thenReturn(List.of(BETA));

    admin("GET", "/groups", "");

    assertEquals(200, status);
    JSONObject first = json().getJSONArray("groups").getJSONObject(0);
    assertEquals("beta", first.getString("key"));
    assertEquals("Beta users", first.getString("description"));
  }

  @Test
  void theMembersOfAGroupAreListed() throws Exception {
    when(groups.members("beta")).thenReturn(Optional.of(List.of(new AccountGroupService.Member(
        ACCOUNT_ID, "ana@empresa.es", "Ana", new Date(0)))));

    admin("GET", "/groups/beta/accounts", "");

    assertEquals(200, status);
    assertEquals("beta", json().getString("key"));
    JSONObject member = json().getJSONArray("accounts").getJSONObject(0);
    assertEquals(ACCOUNT_ID, member.getString("accountId"));
    assertEquals("ana@empresa.es", member.getString("email"));
    assertEquals("1970-01-01T00:00:00Z", member.getString("addedAt"));
  }

  @Test
  void theMembersOfAnUnknownGroupAreNotFound() throws Exception {
    when(groups.members("nope")).thenReturn(Optional.empty());

    admin("GET", "/groups/nope/accounts", "");

    assertEquals(404, status);
    assertEquals("GROUP_NOT_FOUND", error().getString("code"));
  }

  @Test
  void addingAMemberIsIdempotent() throws Exception {
    when(groups.add("beta", ACCOUNT_ID)).thenReturn(AccountGroupService.MembershipOutcome.CHANGED,
        AccountGroupService.MembershipOutcome.UNCHANGED);

    admin("PUT", "/groups/beta/accounts/" + ACCOUNT_ID.toLowerCase(), "");
    assertEquals(200, status);
    assertTrue(json().getBoolean("member"));
    assertTrue(json().getBoolean("changed"));

    body.getBuffer().setLength(0);
    when(response.getWriter()).thenReturn(new PrintWriter(body));
    admin("PUT", "/groups/beta/accounts/" + ACCOUNT_ID, "");
    assertEquals(200, status);
    assertTrue(json().getBoolean("member"));
    assertFalse(json().getBoolean("changed"));
  }

  @Test
  void removingAMemberIsIdempotent() throws Exception {
    when(groups.remove("beta", ACCOUNT_ID))
        .thenReturn(AccountGroupService.MembershipOutcome.UNCHANGED);

    admin("DELETE", "/groups/beta/accounts/" + ACCOUNT_ID, "");

    assertEquals(200, status);
    assertFalse(json().getBoolean("member"));
    assertFalse(json().getBoolean("changed"));
  }

  @Test
  void aMembershipOfAnUnknownGroupOrAccountIsNotFound() throws Exception {
    when(groups.add("nope", ACCOUNT_ID))
        .thenReturn(AccountGroupService.MembershipOutcome.GROUP_NOT_FOUND);
    admin("PUT", "/groups/nope/accounts/" + ACCOUNT_ID, "");
    assertEquals(404, status);
    assertEquals("GROUP_NOT_FOUND", error().getString("code"));

    body.getBuffer().setLength(0);
    when(response.getWriter()).thenReturn(new PrintWriter(body));
    when(groups.remove("beta", ACCOUNT_ID))
        .thenReturn(AccountGroupService.MembershipOutcome.ACCOUNT_NOT_FOUND);
    admin("DELETE", "/groups/beta/accounts/" + ACCOUNT_ID, "");
    assertEquals(404, status);
    assertEquals("ACCOUNT_NOT_FOUND", error().getString("code"));
  }

  @Test
  void theGroupPathsRefuseOtherMethods() throws Exception {
    admin("POST", "/groups/beta/accounts", "");
    assertEquals(405, status);
    admin("POST", "/groups/beta/accounts/" + ACCOUNT_ID, "");
    assertEquals(405, status);
    admin("DELETE", "/groups", "");
    assertEquals(405, status);
    verifyNoInteractions(groups);
  }

  // ===================== ETP-6515 — extended access =====================

  private static AccessGrantAdmin.GrantView grantUntil(String day) {
    return new AccessGrantAdmin.GrantView("G1", CLIENT_ID, LocalDate.parse(day));
  }

  private void resetBody() throws Exception {
    body.getBuffer().setLength(0);
    when(response.getWriter()).thenReturn(new PrintWriter(body));
  }

  @Test
  void anAccountIsFoundByItsEmail() throws Exception {
    when(request.getParameter("email")).thenReturn(" qa@etendo.ai ");
    when(accessGrants.findAccountId("qa@etendo.ai")).thenReturn(ACCOUNT_ID);

    admin("GET", "/accounts", "");

    assertEquals(200, status);
    assertEquals(ACCOUNT_ID, json().getString("accountId"));
  }

  @Test
  void findingAnAccountNeedsAnEmailAndAnswersNotFoundForAnUnknownOne() throws Exception {
    admin("GET", "/accounts", "");
    assertEquals(400, status);
    assertEquals("REQUIRED_FIELD", error().getString("code"));

    resetBody();
    when(request.getParameter("email")).thenReturn("nobody@etendo.ai");
    admin("GET", "/accounts", "");
    assertEquals(404, status);
    assertEquals("ACCOUNT_NOT_FOUND", error().getString("code"));
  }

  @Test
  void theEnvironmentsListTheirAccessTheirExtendedAccessAndThePendingPass() throws Exception {
    List<AccessGrantAdmin.EnvironmentView> environments = List.of(
        new AccessGrantAdmin.EnvironmentView(CLIENT_ID, "QA Prod", "productive", "legacy",
            "EXPIRED", "ALLOWED", grantUntil("2026-12-31"), null),
        new AccessGrantAdmin.EnvironmentView("DEMO", "QA Demo", "demo", null, "NONE",
            "DEMO_TRIAL_EXPIRED", null, java.time.LocalDate.parse("2026-12-20")));
    when(accessGrants.environments(ACCOUNT_ID)).thenReturn(environments);
    when(accessGrants.pendingPass(ACCOUNT_ID)).thenReturn(null);

    admin("GET", "/accounts/" + ACCOUNT_ID + "/environments", "");

    assertEquals(200, status);
    JSONObject environment = json().getJSONArray("environments").getJSONObject(0);
    assertEquals("legacy", environment.getString("origin"));
    assertEquals("ALLOWED", environment.getString("accessState"));
    assertEquals("2026-12-31", environment.getJSONObject("accessGrant").getString("grantedUntil"));
    assertTrue(environment.isNull("demoExpiresAt"));
    JSONObject demo = json().getJSONArray("environments").getJSONObject(1);
    assertEquals("demo", demo.getString("type"));
    assertTrue(demo.isNull("origin"));
    assertTrue(demo.isNull("accessGrant"));
    assertEquals("2026-12-20", demo.getString("demoExpiresAt"));
    assertTrue(json().isNull("accessPass"));
  }

  @Test
  void theEnvironmentsOfAnUnknownAccountAreNotFound() throws Exception {
    when(accessGrants.environments(ACCOUNT_ID)).thenReturn(null);

    admin("GET", "/accounts/" + ACCOUNT_ID + "/environments", "");

    assertEquals(404, status);
    assertEquals("ACCOUNT_NOT_FOUND", error().getString("code"));
  }

  @Test
  void anAccessIsExtendedUntilTheDateGiven() throws Exception {
    AccessGrantAdmin.Result granted = new AccessGrantAdmin.Result(AccessGrantAdmin.Outcome.OK,
        null, grantUntil("2026-12-31"), true);
    when(accessGrants.putGrant(ACCOUNT_ID, CLIENT_ID, LocalDate.parse("2026-12-31")))
        .thenReturn(granted);

    admin("PUT", "/accounts/" + ACCOUNT_ID + "/access-grants/" + CLIENT_ID.toLowerCase(),
        "{\"grantedUntil\":\"2026-12-31\"}");

    assertEquals(200, status);
    assertEquals(CLIENT_ID, json().getString("clientId"));
    assertTrue(json().getBoolean("changed"));
  }

  @Test
  void anExtensionWithoutABodyGetsTheDefaultDuration() throws Exception {
    AccessGrantAdmin.Result granted = new AccessGrantAdmin.Result(AccessGrantAdmin.Outcome.OK,
        null, grantUntil("2026-12-31"), true);
    when(accessGrants.putGrant(eq(ACCOUNT_ID), eq(CLIENT_ID), isNull())).thenReturn(granted);

    admin("PUT", "/accounts/" + ACCOUNT_ID + "/access-grants/" + CLIENT_ID, "");

    assertEquals(200, status);
  }

  @Test
  void aMalformedDateIsRefusedBeforeAnythingIsWritten() throws Exception {
    admin("PUT", "/accounts/" + ACCOUNT_ID + "/access-grants/" + CLIENT_ID,
        "{\"grantedUntil\":\"31/12/2026\"}");

    assertEquals(400, status);
    assertEquals("INVALID_DATE", error().getString("code"));
    assertEquals("grantedUntil", error().getString("field"));
    verifyNoInteractions(accessGrants);
  }

  @Test
  void eachBrokenRuleHasItsOwnStatusAndCode() throws Exception {
    Object[][] cases = {
        { "ETGO_AccessGrantDomainNotAllowed", 403, "DOMAIN_NOT_ALLOWED" },
        { "ETGO_AccessGrantEmailNotVerified", 409, "EMAIL_NOT_VERIFIED" },
        { "ETGO_AccessGrantNotOwnedProductive", 409, "NOT_OWNED_PRODUCTIVE" },
        { "ETGO_AccessGrantPastDate", 400, "INVALID_DATE" },
        { "ETGO_AccessGrantDuplicate", 409, "GRANT_ALREADY_ACTIVE" },
        { "ETGO_AccessGrantDuplicatePass", 409, "PASS_ALREADY_PENDING" } };
    for (Object[] refusal : cases) {
      SignupException e = SignupApiServlet.grantRefusal((String) refusal[0]);
      assertEquals(refusal[1], e.status(), (String) refusal[0]);
      assertEquals(refusal[2], e.code(), (String) refusal[0]);
    }
  }

  @Test
  void aRefusedExtensionAnswersTheRule() throws Exception {
    when(accessGrants.putGrant(anyString(), anyString(), any()))
        .thenReturn(AccessGrantAdmin.Result.refusedFor("ETGO_AccessGrantDomainNotAllowed"));

    admin("PUT", "/accounts/" + ACCOUNT_ID + "/access-grants/" + CLIENT_ID, "{}");

    assertEquals(403, status);
    assertEquals("DOMAIN_NOT_ALLOWED", error().getString("code"));
  }

  @Test
  void revokingAnExtendedAccessIsIdempotent() throws Exception {
    AccessGrantAdmin.Result unchanged = new AccessGrantAdmin.Result(AccessGrantAdmin.Outcome.OK,
        null, null, false);
    when(accessGrants.revokeGrant(ACCOUNT_ID, CLIENT_ID)).thenReturn(unchanged);

    admin("DELETE", "/accounts/" + ACCOUNT_ID + "/access-grants/" + CLIENT_ID, "");

    assertEquals(200, status);
    assertFalse(json().getBoolean("changed"));
    assertTrue(json().isNull("accessGrant"));
  }

  @Test
  void thePassIsGrantedAndRevokedOnTheAccount() throws Exception {
    AccessGrantAdmin.Result pass = new AccessGrantAdmin.Result(AccessGrantAdmin.Outcome.OK, null,
        new AccessGrantAdmin.GrantView("P1", null, LocalDate.parse("2026-12-31")), true);
    when(accessGrants.putPass(eq(ACCOUNT_ID), isNull())).thenReturn(pass);
    admin("PUT", "/accounts/" + ACCOUNT_ID + "/access-pass", "");
    assertEquals(200, status);
    assertTrue(json().isNull("clientId"));
    assertEquals("2026-12-31", json().getJSONObject("accessGrant").getString("grantedUntil"));

    resetBody();
    AccessGrantAdmin.Result notFound = new AccessGrantAdmin.Result(
        AccessGrantAdmin.Outcome.ACCOUNT_NOT_FOUND, null, null, false);
    when(accessGrants.revokePass(ACCOUNT_ID)).thenReturn(notFound);
    admin("DELETE", "/accounts/" + ACCOUNT_ID + "/access-pass", "");
    assertEquals(404, status);
    assertEquals("ACCOUNT_NOT_FOUND", error().getString("code"));
  }

  @Test
  void theExtendedAccessPathsRefuseOtherMethods() throws Exception {
    admin("POST", "/accounts/" + ACCOUNT_ID + "/environments", "");
    assertEquals(405, status);
    admin("POST", "/accounts/" + ACCOUNT_ID + "/access-pass", "");
    assertEquals(405, status);
    admin("GET", "/accounts/" + ACCOUNT_ID + "/access-grants/" + CLIENT_ID, "");
    assertEquals(405, status);
    verifyNoInteractions(accessGrants);
  }
}
