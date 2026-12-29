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

package com.etendoerp.go.schemaforge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.ThreadContext;
import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;
import org.openbravo.dal.core.OBContext;
import org.openbravo.model.ad.system.Language;

import com.etendoerp.go.common.BoundedJsonParser;
import com.etendoerp.go.common.MalformedJsonException;
import com.etendoerp.go.common.NeoRequestLogContext;
import com.etendoerp.go.oauth2.PublicApiKeyAttribution;
import com.etendoerp.go.schemaforge.telemetry.AccountingKpiTelemetry;
import com.etendoerp.go.schemaforge.util.NeoLanguage;
import com.etendoerp.go.usageevents.PublicApiCall;
import com.etendoerp.go.usageevents.PublicApiCaller;
import com.etendoerp.go.usageevents.PublicApiUsageCounter;

/**
 * How {@link NeoServlet}'s request entry point maps a failure inside the routed handler to an HTTP
 * status. The collaborators the servlet builds in its field initializers are replaced with
 * {@code mockConstruction} so the routed call can be made to throw. ETP-6158: the response it
 * writes has its Classic fiscal messages reworded in the language captured after authentication.
 *
 * @covers com.etendoerp.go.schemaforge.NeoServlet
 * @covers com.etendoerp.go.schemaforge.telemetry.AccountingKpiTelemetry
 * @covers com.etendoerp.go.schemaforge.NeoPublicApiUsage
 * @covers com.etendoerp.go.schemaforge.util.NeoLanguage
 * @covers com.etendoerp.go.schemaforge.NeoErrorResponses
 * @covers com.etendoerp.go.schemaforge.ClassicMessageRemap
 */
class NeoServletProcessRequestTest {

  private static final String SECRET = "hunter2";

  private MockedStatic<OBContext> obContext;
  private MockedConstruction<NeoAuthenticator> authenticators;
  private MockedConstruction<NeoRequestRouter> routers;
  private MockedConstruction<NeoBuiltInEndpointHandler> builtIns;
  private MockedConstruction<NeoPseudoSpecDispatcher> pseudoSpecs;
  private final StringWriter body = new StringWriter();
  private HttpServletResponse response;
  private NeoServlet servlet;

  @BeforeEach
  void setUp() throws Exception {
    obContext = mockStatic(OBContext.class);
    authenticators = mockConstruction(NeoAuthenticator.class,
        (auth, ctx) -> when(auth.authenticateRequest(any(), any())).thenReturn(true));
    routers = mockConstruction(NeoRequestRouter.class,
        (router, ctx) -> when(router.parseRequestPath(any(), any()))
            .thenReturn(new NeoServlet.NeoPathInfo("spec", "entity", null)));
    builtIns = mockConstruction(NeoBuiltInEndpointHandler.class);
    pseudoSpecs = mockConstruction(NeoPseudoSpecDispatcher.class);
    servlet = new NeoServlet();
    response = mock(HttpServletResponse.class);
    when(response.getWriter()).thenReturn(new PrintWriter(body, true));
  }

  @AfterEach
  void tearDown() {
    ClassicMessageRemap.setTextsForTest(null);
    NeoLanguage.restoreRequestCode(null);
    pseudoSpecs.closeOnDemand();
    builtIns.close();
    routers.close();
    authenticators.close();
    obContext.close();
  }

  private void routedCallThrows(Exception e) throws Exception {
    doThrow(e).when(routers.constructed().get(0))
        .handleSpecRequest(any(), anyString(), any(), any());
  }

  private static MalformedJsonException parseFailureOf(String text) {
    try {
      BoundedJsonParser.parseObject(text);
    } catch (MalformedJsonException e) {
      return e;
    }
    throw new AssertionError("expected " + text + " to be malformed");
  }

  private static final String REVERSED_ES = "Si el tipo de factura es Rectificativa o Factura "
      + "emitida en sustitución de facturas simplificadas, debe añadir las facturas relacionadas "
      + "en la solapa Facturas Rectificativas.";
  private static final String REVERSED_GO_ES = "El Tipo de Factura de VERI*FACTU (pestaña SIF) es "
      + "rectificativo o F3 (emitida en sustitución de simplificadas): añade las facturas que "
      + "rectifica en la pestaña Rectificaciones.";

  private static void switchLanguage(OBContext ctx, String code) {
    Language language = mock(Language.class);
    when(language.getLanguage()).thenReturn(code);
    when(ctx.getLanguage()).thenReturn(language);
  }

  /**
   * ETP-6158, REST end to end: a handler answers a Classic fiscal message after a Classic call
   * switched the {@code OBContext} language; the response leaves reworded in the language the
   * request was authenticated with, with the AD_MESSAGE key in {@code error.messageKeys}, and the
   * captured language does not outlive the request.
   */
  @Test
  void aClassicFiscalMessageLeavesRewordedInTheRequestLanguage() throws Exception {
    ClassicMessageRemap.setTextsForTest(Map.of("ETVFAC_reversed_invoice", List.of(REVERSED_ES)));
    OBContext ctx = mock(OBContext.class);
    switchLanguage(ctx, "es_ES");
    obContext.when(OBContext::getOBContext).thenReturn(ctx);
    doAnswer(inv -> {
      switchLanguage(ctx, "en_US"); // a Classic call changing the session language
      servlet.writeResponse(inv.getArgument(3),
          NeoResponse.ensureTopLevelMessage(NeoResponse.error(422, REVERSED_ES)));
      return null;
    }).when(routers.constructed().get(0)).handleSpecRequest(any(), anyString(), any(), any());

    servlet.doPost(mock(HttpServletRequest.class), response);

    verify(response).setStatus(422);
    JSONObject written = new JSONObject(body.toString());
    assertEquals(REVERSED_GO_ES, written.getString("message"));
    JSONObject error = written.getJSONObject("error");
    assertEquals(REVERSED_GO_ES, error.getString("message"));
    assertEquals("ETVFAC_reversed_invoice", error.getJSONArray("messageKeys").getString(0));
    assertEquals("en_US", NeoLanguage.requestCode());
  }

  /** writeResponse on its own: the remap runs before the body is serialized. */
  @Test
  void writeResponseRemapsBeforeWriting() throws Exception {
    ClassicMessageRemap.setTextsForTest(Map.of("ETVFAC_reversed_invoice", List.of(REVERSED_ES)));
    OBContext ctx = mock(OBContext.class);
    switchLanguage(ctx, "en_US");
    obContext.when(OBContext::getOBContext).thenReturn(ctx);

    servlet.writeResponse(response, NeoResponse.error(409, "Cannot complete: " + REVERSED_ES));

    verify(response).setStatus(409);
    verify(response).setContentType(eq("application/json"));
    JSONObject error = new JSONObject(body.toString()).getJSONObject("error");
    assertEquals("Cannot complete: The VERI*FACTU Invoice type (SIF tab) is a corrective one or "
        + "F3 (issued to replace simplified invoices): add the invoices it corrects in the "
        + "Rectifications tab.", error.getString("message"));
    assertEquals("ETVFAC_reversed_invoice", error.getJSONArray("messageKeys").getString(0));
  }

  /** ETP-4571 (SEC-12): authenticated NEO JSON is never stored by a browser or proxy cache. */
  @Test
  void jsonResponsesCarryNoStore() throws Exception {
    servlet.writeResponse(response, NeoResponse.error(409, "x"));

    verify(response).setHeader("Cache-Control", "no-store");
    verify(response).setHeader("X-Content-Type-Options", "nosniff");
  }

  /** ETP-4571 — the 5xx error path gets the same headers; a handler's own Cache-Control wins. */
  @Test
  void errorAndExplicitCachePolicyResponses() throws Exception {
    servlet.writeResponse(response, NeoResponse.error(500, "boom"));
    verify(response).setHeader("Cache-Control", "no-store");

    HttpServletResponse own = org.mockito.Mockito.mock(HttpServletResponse.class);
    when(own.getWriter()).thenReturn(new java.io.PrintWriter(new java.io.StringWriter()));
    NeoResponse cached = NeoResponse.ok(new JSONObject());
    cached.getHeaders().put("Cache-Control", "public, max-age=60");
    servlet.writeResponse(own, cached);
    verify(own).setHeader("Cache-Control", "public, max-age=60");
    verify(own, org.mockito.Mockito.never()).setHeader("Cache-Control", "no-store");
  }

  // ── ETP-6230: the request context the accounting KPI keeps on the servlet thread ───────────

  private static Object restRequestOnThisThread() throws Exception {
    java.lang.reflect.Field field = AccountingKpiTelemetry.class.getDeclaredField("REST_REQUEST");
    field.setAccessible(true);
    return ((ThreadLocal<?>) field.get(null)).get();
  }

  @Test
  void theKpiRequestContextIsSeenByTheRoutedCallAndClearedAfterwards() throws Exception {
    java.util.concurrent.atomic.AtomicReference<Object> during =
        new java.util.concurrent.atomic.AtomicReference<>();
    doAnswer(inv -> {
      during.set(restRequestOnThisThread());
      return null;
    }).when(routers.constructed().get(0)).handleSpecRequest(any(), anyString(), any(), any());

    servlet.doPost(mock(HttpServletRequest.class), response);

    org.junit.jupiter.api.Assertions.assertNotNull(during.get());
    org.junit.jupiter.api.Assertions.assertNull(restRequestOnThisThread());
  }

  @Test
  void theRouteIsPublishedAsTheSlowRequestDetailWithoutIdsActionsQueryOrBody() throws Exception {
    when(routers.constructed().get(0).parseRequestPath(any(), any()))
        .thenReturn(new NeoServlet.NeoPathInfo("contacts", "contact", "REC-SECRET-1"));
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getQueryString()).thenReturn("name=hunter2");

    servlet.doDelete(request, response);

    org.mockito.Mockito.verify(request).setAttribute(
        com.etendoerp.go.common.RequestTimingFilter.SLOW_REQUEST_DETAIL_LINE_ATTRIBUTE,
        "neo method=DELETE spec=contacts entity=contact");
  }

  @Test
  void aFailingDetailPublicationDoesNotChangeTheRoutedCall() throws Exception {
    HttpServletRequest request = mock(HttpServletRequest.class);
    doThrow(new IllegalStateException("no attributes")).when(request)
        .setAttribute(anyString(), any());

    servlet.doDelete(request, response);

    org.mockito.Mockito.verify(routers.constructed().get(0))
        .handleSpecRequest(any(), anyString(), any(), any());
    org.mockito.Mockito.verify(response, org.mockito.Mockito.never()).setStatus(500);
  }

  @Test
  void theKpiRequestContextIsClearedWhenTheRoutedCallThrows() throws Exception {
    routedCallThrows(new IllegalStateException("boom"));

    servlet.doPost(mock(HttpServletRequest.class), response);

    org.junit.jupiter.api.Assertions.assertNull(restRequestOnThisThread());
  }

  @Test
  void aRoutedWriteIsReportedToTheKpiWithTheResponseStatusAndTheContextIsEnded()
      throws Exception {
    doAnswer(inv -> null).when(routers.constructed().get(0))
        .handleSpecRequest(any(), anyString(), any(), any());
    when(response.getStatus()).thenReturn(201);

    try (MockedStatic<AccountingKpiTelemetry> kpi = mockStatic(AccountingKpiTelemetry.class)) {
      servlet.doPost(mock(HttpServletRequest.class), response);

      kpi.verify(() -> AccountingKpiTelemetry.beginRestRequest("spec", "entity", "POST", null));
      kpi.verify(() -> AccountingKpiTelemetry.restWriteSucceeded(201));
      kpi.verify(AccountingKpiTelemetry::endRestRequest);
    }
  }

  @Test
  void aFailedRoutedCallIsObservedForRefusalsAndNeverCountsAsASuccessfulWrite() throws Exception {
    routedCallThrows(new IllegalStateException("boom"));

    try (MockedStatic<AccountingKpiTelemetry> kpi = mockStatic(AccountingKpiTelemetry.class)) {
      servlet.doPost(mock(HttpServletRequest.class), response);

      kpi.verify(() -> AccountingKpiTelemetry.restWriteSucceeded(org.mockito.ArgumentMatchers.anyInt()),
          never());
      kpi.verify(() -> AccountingKpiTelemetry.observeRestResponse(eq(500), any()));
      kpi.verify(AccountingKpiTelemetry::endRestRequest);
    }
  }

  @Test
  void aMalformedJsonBodyIsA400InvalidJsonBody() throws Exception {
    routedCallThrows(parseFailureOf("{\"x\":["));

    servlet.doPost(mock(HttpServletRequest.class), response);

    verify(response).setStatus(HttpServletResponse.SC_BAD_REQUEST);
    assertTrue(body.toString().contains("Invalid JSON body"), body.toString());
  }

  /** jettison's syntax error quotes the whole text; the 400 must not echo the client's body. */
  @Test
  void theErrorDoesNotEchoTheBody() throws Exception {
    routedCallThrows(parseFailureOf("{\"password\":\"" + SECRET + "\":1}"));

    servlet.doPost(mock(HttpServletRequest.class), response);

    verify(response).setStatus(HttpServletResponse.SC_BAD_REQUEST);
    assertTrue(body.toString().contains("Invalid JSON body"), body.toString());
    assertFalse(body.toString().contains(SECRET), body.toString());
  }

  /**
   * ETP-4558, at the servlet boundary: an oversized {@code POST /sws/neo/batch} goes through the real
   * servlet, the real pseudo-spec dispatch, {@link BatchService} and the capped body reader — only
   * authentication and path parsing are stubbed — and is answered with a structured 400 that names
   * the limit, echoes nothing and names no class. No operation runs, so nothing is persisted.
   */
  @Test
  void anOversizedPostIsAStructured400ThatLeaksNothing() throws Exception {
    pseudoSpecs.close();
    NeoServlet realDispatch = new NeoServlet();
    when(routers.constructed().get(1).parseRequestPath(any(), any()))
        .thenReturn(new NeoServlet.NeoPathInfo("batch", null, null));
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getContentLengthLong())
        .thenReturn(NeoRequestBodyParser.MAX_JSON_BODY_BYTES + 1L);

    realDispatch.doPost(request, response);

    verify(response).setStatus(HttpServletResponse.SC_BAD_REQUEST);
    verify(request, never()).getInputStream();
    JSONObject error = new JSONObject(body.toString()).getJSONObject("error");
    assertEquals(NeoRequestBodyParser.CODE_REQUEST_TOO_LARGE, error.getString("code"));
    assertEquals("Request body too large (limit 16 MB)", error.getString("message"));
    assertEquals(HttpServletResponse.SC_BAD_REQUEST, error.getInt("status"));
    assertFalse(body.toString().contains("Exception"), body.toString());
    assertFalse(body.toString().contains("com.etendoerp"), body.toString());
  }

  @Test
  void anyOtherFailureIsStillA500() throws Exception {
    routedCallThrows(new IllegalStateException("boom"));

    servlet.doPost(mock(HttpServletRequest.class), response);

    verify(response).setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
  }

  /**
   * ETP-5716 — the fiscal models catalog PUT refused because the stored catalog cannot be read
   * (an {@link IllegalStateException} out of the built-in endpoint, wrapping the preference
   * failure) is a 500: a server fault the client cannot fix by changing its body, not a 400, and
   * never a 200/204 that would read as saved.
   */
  @Test
  void aRefusedFiscalModelsCatalogSaveIsA500() throws Exception {
    when(builtIns.constructed().get(0).handle(any(), anyString(), any(), any()))
        .thenThrow(new IllegalStateException(
            "The stored fiscal models catalog could not be read; nothing was saved",
            new org.openbravo.erpCommon.utility.PropertyException("conflict", null)));

    servlet.doPut(mock(HttpServletRequest.class), response);

    verify(response).setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
    verify(response, org.mockito.Mockito.never()).setStatus(HttpServletResponse.SC_BAD_REQUEST);
    verify(response, org.mockito.Mockito.never()).setStatus(HttpServletResponse.SC_OK);
    verify(response, org.mockito.Mockito.never()).setStatus(HttpServletResponse.SC_NO_CONTENT);
  }

  /** A refused DAL access is a decision about the role, not a server failure. */
  @Test
  void aRefusedAccessIsA403() throws Exception {
    routedCallThrows(new org.openbravo.base.exception.OBSecurityException(
        "Entity C_Order is not writable by this role"));
    try (MockedStatic<org.openbravo.dal.service.OBDal> obdal =
        mockStatic(org.openbravo.dal.service.OBDal.class)) {
      obdal.when(org.openbravo.dal.service.OBDal::getInstance)
          .thenReturn(mock(org.openbravo.dal.service.OBDal.class));

      servlet.doPost(mock(HttpServletRequest.class), response);
    }

    verify(response).setStatus(HttpServletResponse.SC_FORBIDDEN);
    assertTrue(body.toString().contains("\"code\":\"forbidden\""), body.toString());
    assertFalse(body.toString().contains("C_Order"), body.toString());
  }

  /** A trigger refusal escaping a handler is the caller's to fix, and nothing it wrote is kept. */
  @Test
  void aTriggerRefusalIsA422AndRollsBack() throws Exception {
    routedCallThrows(new org.hibernate.exception.GenericJDBCException("could not execute",
        new java.sql.SQLException("ERROR: @20502@", "P0001")));
    org.openbravo.dal.service.OBDal dal = mock(org.openbravo.dal.service.OBDal.class);
    try (MockedStatic<org.openbravo.dal.service.OBDal> obdal =
        mockStatic(org.openbravo.dal.service.OBDal.class)) {
      obdal.when(org.openbravo.dal.service.OBDal::getInstance).thenReturn(dal);

      servlet.doPost(mock(HttpServletRequest.class), response);
    }

    verify(response).setStatus(422);
    verify(dal).rollbackAndClose();
    assertTrue(body.toString().contains("\"code\":\"business_rule\""), body.toString());
  }

  /**
   * ETP-5715 — the MCP attachment upload link is credentialed by its token, so it is answered BEFORE
   * authentication, exactly like the image link; nothing else about the request is trusted.
   */
  @Test
  void aPutToTheAttachmentUploadLinkIsServedWithoutAuthentication() throws Exception {
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getPathInfo()).thenReturn("/attachment/upload/some-token");

    try (MockedStatic<NeoAttachmentUploadEndpoint> endpoint =
        mockStatic(NeoAttachmentUploadEndpoint.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
      endpoint.when(() -> NeoAttachmentUploadEndpoint.handle(any(), any())).thenAnswer(i -> null);

      servlet.doPut(request, response);

      endpoint.verify(() -> NeoAttachmentUploadEndpoint.handle(request, response));
    }
    org.mockito.Mockito.verifyNoInteractions(authenticators.constructed().get(0));
  }

  /** Only a PUT is the link: any other verb on that path goes through authentication as usual. */
  @Test
  void aGetOnTheAttachmentUploadLinkPathIsNotTheLink() throws Exception {
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getPathInfo()).thenReturn("/attachment/upload/some-token");

    try (MockedStatic<NeoAttachmentUploadEndpoint> endpoint =
        mockStatic(NeoAttachmentUploadEndpoint.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
      servlet.doGet(request, response);

      endpoint.verify(() -> NeoAttachmentUploadEndpoint.handle(any(), any()),
          org.mockito.Mockito.never());
    }
    verify(authenticators.constructed().get(0)).authenticateRequest(request, response);
  }

  // ── public API usage (ETP-6057): the answer is counted whichever path wrote it ──

  private static final PublicApiCaller KEY =
      new PublicApiCaller("TENANT", "ORG", "USER", "ROLE", "key-public");

  private final AtomicInteger answeredStatus = new AtomicInteger(0);
  private PublicApiUsageCounter usageCounter;

  private HttpServletRequest publicKeyRequest(PublicApiCaller caller) {
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getAttribute(PublicApiKeyAttribution.REQUEST_ATTRIBUTE)).thenReturn(caller);
    when(request.getPathInfo()).thenReturn("/sales-order/order");
    doAnswer(inv -> {
      answeredStatus.set(inv.getArgument(0));
      return null;
    }).when(response).setStatus(org.mockito.ArgumentMatchers.anyInt());
    when(response.getStatus()).thenAnswer(inv -> answeredStatus.get());
    return request;
  }

  /** Runs {@code call} with the servlet's usage recorder wired to a mock counter. */
  private void counting(java.util.concurrent.Callable<Object> call) throws Exception {
    usageCounter = mock(PublicApiUsageCounter.class);
    NeoPublicApiUsage real = new NeoPublicApiUsage(usageCounter, () -> 0L);
    try (MockedStatic<NeoPublicApiUsage> usage = mockStatic(NeoPublicApiUsage.class);
        MockedStatic<org.openbravo.dal.service.OBDal> obdal =
            mockStatic(org.openbravo.dal.service.OBDal.class)) {
      usage.when(NeoPublicApiUsage::getDefault).thenReturn(real);
      obdal.when(org.openbravo.dal.service.OBDal::getInstance)
          .thenReturn(mock(org.openbravo.dal.service.OBDal.class));
      call.call();
    }
  }

  private void routedCallAnswers(int status) throws Exception {
    doAnswer(inv -> {
      response.setStatus(status);
      return null;
    }).when(routers.constructed().get(0)).handleSpecRequest(any(), anyString(), any(), any());
  }

  private void verifyCounted(String method, int status) {
    verify(usageCounter).count(KEY, PublicApiCall.of("sales-order", "order", null, method, status));
  }

  @Test
  void aPublicKeyRequestAnswered2xxIsCountedWithThatStatus() throws Exception {
    HttpServletRequest request = publicKeyRequest(KEY);
    routedCallAnswers(200);

    counting(() -> {
      servlet.doGet(request, response);
      return null;
    });

    verifyCounted("GET", 200);
  }

  @Test
  void aHandlerAnswering4xxIsCountedWithThatStatus() throws Exception {
    HttpServletRequest request = publicKeyRequest(KEY);
    routedCallAnswers(404);

    counting(() -> {
      servlet.doPost(request, response);
      return null;
    });

    verifyCounted("POST", 404);
  }

  @Test
  void aRefusedAccessIsCountedAs403() throws Exception {
    HttpServletRequest request = publicKeyRequest(KEY);
    routedCallThrows(new org.openbravo.base.exception.OBSecurityException("not writable"));

    counting(() -> {
      servlet.doPut(request, response);
      return null;
    });

    verifyCounted("PUT", 403);
  }

  @Test
  void anExceptionPathIsCountedWithTheStatusItAnswered() throws Exception {
    HttpServletRequest request = publicKeyRequest(KEY);
    routedCallThrows(new IllegalStateException("boom"));

    counting(() -> {
      servlet.doDelete(request, response);
      return null;
    });

    verifyCounted("DELETE", 500);
  }

  @Test
  void aRequestRefusedByAuthenticationIsStillCounted() throws Exception {
    HttpServletRequest request = publicKeyRequest(KEY);
    when(authenticators.constructed().get(0).authenticateRequest(any(), any()))
        .thenAnswer(inv -> {
          response.setStatus(HttpServletResponse.SC_PAYMENT_REQUIRED);
          return false;
        });

    counting(() -> {
      servlet.doGet(request, response);
      return null;
    });

    verifyCounted("GET", 402);
  }

  @Test
  void aTokenOrCookieSessionThatIsNotAPublicKeyIsNotCounted() throws Exception {
    HttpServletRequest request = publicKeyRequest(null);
    routedCallAnswers(200);

    counting(() -> {
      servlet.doGet(request, response);
      return null;
    });

    verify(usageCounter, never()).count(any(), any());
  }

  // ── ETP-6276: the failure log line names the request ──

  /** The ERROR/WARN lines {@link NeoErrorResponses} logs while {@code call} runs, fully formatted. */
  private static List<String> loggedWhile(Level level, ThrowingRunnable call) throws Exception {
    List<String> lines = new java.util.ArrayList<>();
    Logger logger = (Logger) LogManager.getLogger(NeoErrorResponses.class);
    AbstractAppender capture = new AbstractAppender("capture-etp-6276", null, null, true,
        org.apache.logging.log4j.core.config.Property.EMPTY_ARRAY) {
      @Override
      public void append(LogEvent event) {
        if (event.getLevel() == level) {
          lines.add(event.getMessage().getFormattedMessage());
        }
      }
    };
    capture.start();
    logger.addAppender(capture);
    try {
      call.run();
    } finally {
      logger.removeAppender(capture);
      capture.stop();
    }
    return lines;
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private void routeTo(NeoServlet.NeoPathInfo path) throws Exception {
    when(routers.constructed().get(0).parseRequestPath(any(), any())).thenReturn(path);
  }

  @Test
  void aServerErrorLogNamesTheSpecEntityAndRouteOfTheRequest() throws Exception {
    routeTo(new NeoServlet.NeoPathInfo("sales-order", "header", "ABC123"));
    routedCallThrows(new IllegalStateException("boom"));

    List<String> lines = loggedWhile(Level.ERROR,
        () -> servlet.doGet(mock(HttpServletRequest.class), response));

    assertEquals(1, lines.size(), lines.toString());
    assertEquals("NEO GET request [spec=sales-order entity=header route=record] failed: 500 "
        + "server_error", lines.get(0));
  }

  @Test
  void theFailureLogNeverCarriesTheRecordIdOrTheRequestData() throws Exception {
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getQueryString()).thenReturn("filter=" + SECRET);
    when(request.getPathInfo()).thenReturn("/sales-order/header/SECRET-ID");
    routedCallThrows(new IllegalStateException("password=" + SECRET));
    String[] paths = { "record", "selector", "action", "callout" };
    List<NeoServlet.NeoPathInfo> routes = List.of(
        new NeoServlet.NeoPathInfo("sales-order", "header", "SECRET-ID"),
        new NeoServlet.NeoPathInfo("sales-order", "header", "SECRET-ID", true, "partner field"),
        new NeoServlet.NeoPathInfo("sales-order", "header", "SECRET-ID", false, null, true,
            "post\nact"),
        new NeoServlet.NeoPathInfo("sales-order", "header", "SECRET-ID", false, null, false, null,
            false, true));

    for (int i = 0; i < routes.size(); i++) {
      routeTo(routes.get(i));
      List<String> lines = loggedWhile(Level.ERROR, () -> servlet.doPost(request, response));
      assertEquals(1, lines.size());
      String line = lines.get(0);
      assertTrue(line.contains("route=" + paths[i]), line);
      assertFalse(line.contains("SECRET"), line);
      assertFalse(line.contains(SECRET), line);
      assertFalse(line.contains("\n") || line.contains("partner field"),
          line);
    }
  }

  @Test
  void aPathSegmentCannotInjectALogLine() throws Exception {
    routeTo(new NeoServlet.NeoPathInfo("x\nFAKE ERROR\r", "e".repeat(200), null));
    routedCallThrows(new IllegalStateException("boom"));

    List<String> lines = loggedWhile(Level.ERROR,
        () -> servlet.doGet(mock(HttpServletRequest.class), response));

    String line = lines.get(0);
    assertFalse(line.contains("\n") || line.contains("\r"), line);
    assertTrue(line.contains("spec=x_FAKE_ERROR_ "), line);
    assertTrue(line.contains("entity=" + "e".repeat(64) + " "), line);
  }

  @Test
  void aRefusalWarnAlsoNamesTheRequest() throws Exception {
    routeTo(new NeoServlet.NeoPathInfo("sales-order", "lines", null));
    routedCallThrows(new org.openbravo.base.exception.OBSecurityException("not writable"));

    List<String> lines = loggedWhile(Level.WARN,
        () -> servlet.doPut(mock(HttpServletRequest.class), response));

    assertEquals(1, lines.size(), lines.toString());
    assertTrue(lines.get(0).startsWith("NEO PUT request [spec=sales-order entity=lines "
        + "route=list] refused: 403"), lines.get(0));
  }

  @Test
  void theContextIsTotalForPartialOrMissingPaths() {
    assertEquals("NEO GET request [spec=sales-order entity=- route=spec]",
        NeoErrorResponses.requestContext("NEO GET request",
            new NeoServlet.NeoPathInfo("sales-order", null, null)));
    assertEquals("NEO GET request", NeoErrorResponses.requestContext("NEO GET request", null));
    assertEquals("op [spec=- entity=- route=spec]", NeoErrorResponses.requestContext("op",
        new NeoServlet.NeoPathInfo(null, null, null)));
    assertEquals("op [spec=- entity=- route=spec]", NeoErrorResponses.requestContext("op",
        new NeoServlet.NeoPathInfo("", "", null)));
    String huge = "s".repeat(10_000);
    assertEquals("op [spec=" + "s".repeat(64) + " entity=- route=spec]",
        NeoErrorResponses.requestContext("op", new NeoServlet.NeoPathInfo(huge, null, null)));
  }

  @Test
  void theAnswerIsUnchangedByTheLogContext() throws Exception {
    routeTo(new NeoServlet.NeoPathInfo("sales-order", "header", "ABC123"));
    IllegalStateException failure = new IllegalStateException("boom");
    routedCallThrows(failure);

    servlet.doGet(mock(HttpServletRequest.class), response);

    NeoResponse expected = NeoErrorResponses.fromException(failure, "GET", "x", null);
    verify(response).setStatus(expected.getHttpStatus());
    assertEquals(expected.getBody().toString(), new JSONObject(body.toString()).toString());
    assertEquals("server_error",
        new JSONObject(body.toString()).getJSONObject("error").getString("code"));
  }

  // ── ETP-6456: Content-Language / Vary on authenticated answers ──

  private void authenticatedInLanguage(String code) {
    OBContext ctx = mock(OBContext.class);
    switchLanguage(ctx, code);
    obContext.when(OBContext::getOBContext).thenReturn(ctx);
  }

  @Test
  void aSuccessfulAnswerCarriesTheRequestLanguageAndVary() throws Exception {
    authenticatedInLanguage("es_ES");

    servlet.doGet(mock(HttpServletRequest.class), response);

    verify(response).setHeader("Content-Language", "es_ES");
    verify(response).addHeader("Vary", "Accept-Language");
  }

  @Test
  void anErrorAnswerCarriesTheRequestLanguage() throws Exception {
    authenticatedInLanguage("en_US");
    routedCallThrows(new IllegalStateException("boom"));

    servlet.doPost(mock(HttpServletRequest.class), response);

    verify(response).setStatus(500);
    verify(response).setHeader("Content-Language", "en_US");
  }

  @Test
  void aSwitchOfTheContextLanguageMidRequestDoesNotChangeTheHeader() throws Exception {
    authenticatedInLanguage("es_ES");
    OBContext ctx = OBContext.getOBContext();
    doAnswer(inv -> {
      switchLanguage(ctx, "en_US");
      return null;
    }).when(routers.constructed().get(0)).handleSpecRequest(any(), anyString(), any(), any());

    servlet.doGet(mock(HttpServletRequest.class), response);

    verify(response).setHeader("Content-Language", "es_ES");
    verify(response, never()).setHeader("Content-Language", "en_US");
  }

  @Test
  void noContentLanguageWhenThereIsNoRequestLanguageButVaryIsStillAdded() throws Exception {
    // OBContext.getOBContext() is stubbed to null: no language to name.
    servlet.doGet(mock(HttpServletRequest.class), response);

    verify(response, never()).setHeader(eq("Content-Language"), any());
    verify(response).addHeader("Vary", "Accept-Language");
    verify(response, never()).setHeader(eq("Vary"), any());
  }

  @Test
  void aRequestRefusedByAuthenticationGetsNeitherHeader() throws Exception {
    authenticatedInLanguage("es_ES");
    when(authenticators.constructed().get(0).authenticateRequest(any(), any()))
        .thenAnswer(inv -> {
          response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
          return false;
        });

    servlet.doGet(mock(HttpServletRequest.class), response);

    verify(response, never()).setHeader(eq("Content-Language"), any());
    verify(response, never()).addHeader(eq("Vary"), any());
  }

  @Test
  void anUnauthenticatedRouteGetsNeitherHeader() throws Exception {
    authenticatedInLanguage("es_ES");
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getPathInfo()).thenReturn("/attachment/upload/some-token");

    try (MockedStatic<NeoAttachmentUploadEndpoint> endpoint =
        mockStatic(NeoAttachmentUploadEndpoint.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
      endpoint.when(() -> NeoAttachmentUploadEndpoint.handle(any(), any())).thenAnswer(i -> null);

      servlet.doPut(request, response);
    }

    verify(response, never()).setHeader(eq("Content-Language"), any());
    verify(response, never()).addHeader(eq("Vary"), any());
  }

  @Test
  void theCapturedLanguageDoesNotLeakIntoTheNextRequestOnTheSameThread() throws Exception {
    authenticatedInLanguage("es_ES");
    servlet.doGet(mock(HttpServletRequest.class), response);
    verify(response).setHeader("Content-Language", "es_ES");

    // Second request, same thread, no language in its context.
    obContext.when(OBContext::getOBContext).thenReturn(null);
    HttpServletResponse second = mock(HttpServletResponse.class);
    when(second.getWriter()).thenReturn(new PrintWriter(new StringWriter(), true));

    servlet.doGet(mock(HttpServletRequest.class), second);

    verify(second, never()).setHeader(eq("Content-Language"), any());
    assertEquals(null, NeoLanguage.requestCode());
  }

  private static String routeSpec() {
    return ThreadContext.get(NeoRequestLogContext.NEO_SPEC);
  }

  private static String routeEntity() {
    return ThreadContext.get(NeoRequestLogContext.NEO_ENTITY);
  }

  @Test
  void theRouteIsInTheLogContextWhileDispatchingAndGoneAfterwards() throws Exception {
    AtomicReference<String> spec = new AtomicReference<>();
    AtomicReference<String> entity = new AtomicReference<>();
    doAnswer(inv -> {
      spec.set(routeSpec());
      entity.set(routeEntity());
      return null;
    }).when(routers.constructed().get(0)).handleSpecRequest(any(), anyString(), any(), any());

    servlet.doPost(mock(HttpServletRequest.class), response);

    assertEquals("spec", spec.get());
    assertEquals("entity", entity.get());
    assertNull(routeSpec());
    assertNull(routeEntity());
  }

  @Test
  void aBatchRouteHasTheSpecAndNoEntity() throws Exception {
    when(routers.constructed().get(0).parseRequestPath(any(), any()))
        .thenReturn(new NeoServlet.NeoPathInfo("batch", null, null));
    AtomicReference<String> spec = new AtomicReference<>();
    AtomicReference<String> entity = new AtomicReference<>("unset");
    doAnswer(inv -> {
      spec.set(routeSpec());
      entity.set(routeEntity());
      return null;
    }).when(routers.constructed().get(0)).handleSpecRequest(any(), anyString(), any(), any());

    servlet.doPost(mock(HttpServletRequest.class), response);

    assertEquals("batch", spec.get());
    assertNull(entity.get());
  }

  @Test
  void theRouteThatWasOnTheThreadIsRestoredAfterADispatchThatThrows() throws Exception {
    routedCallThrows(new IllegalStateException("boom"));
    ThreadContext.put(
        NeoRequestLogContext.NEO_SPEC, "outer");

    try {
      servlet.doPost(mock(HttpServletRequest.class), response);
      // the route that was on the thread before the call is restored, not wiped
      assertEquals("outer", routeSpec());
      assertNull(routeEntity());
    } finally {
      ThreadContext.remove(
          NeoRequestLogContext.NEO_SPEC);
    }
  }

  /** ETP-6712: every value of a repeated guarded parameter is judged, not only the first. */
  @Test
  void aRepeatedParameterWhoseSecondValueIsRefusedIsA400AndNoRouteRuns() throws Exception {
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getParameterValues("_sortBy"))
        .thenReturn(new String[] { "name", "fn(name)" });

    servlet.doGet(request, response);

    verify(response).setStatus(HttpServletResponse.SC_BAD_REQUEST);
    JSONObject error = new JSONObject(body.toString()).getJSONObject("error");
    assertEquals(NeoQueryParamGuard.CODE_REFUSED, error.getString("code"));
    assertTrue(error.getString("message").contains("'_sortBy'"), error.getString("message"));
    verify(builtIns.constructed().get(0), never()).handle(any(), anyString(), any(), any());
    verify(routers.constructed().get(0), never())
        .handleSpecRequest(any(), anyString(), any(), any());
  }

  /** ETP-6712: a request with plain guarded values is routed as before. */
  @Test
  void aPlainRequestStillReachesTheRouter() throws Exception {
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getParameterValues("_sortBy")).thenReturn(new String[] { "-name", "amount desc" });
    when(request.getParameterValues("criteria"))
        .thenReturn(new String[] { "[{\"fieldName\":\"name\",\"operator\":\"equals\"}]" });

    servlet.doGet(request, response);

    verify(routers.constructed().get(0)).handleSpecRequest(any(), eq("GET"), any(), any());
    verify(response, never()).setStatus(HttpServletResponse.SC_BAD_REQUEST);
  }
}
