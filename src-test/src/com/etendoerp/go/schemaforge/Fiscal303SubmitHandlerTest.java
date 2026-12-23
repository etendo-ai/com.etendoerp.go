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

package com.etendoerp.go.schemaforge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.apache.commons.lang3.StringUtils;
import org.codehaus.jettison.json.JSONObject;
import org.hibernate.Session;
import org.hibernate.query.Query;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;
import org.openbravo.base.exception.OBException;
import org.openbravo.base.provider.OBProvider;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.client.application.attachment.AttachImplementationManager;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBCriteria;
import org.openbravo.dal.service.OBDal;
import org.openbravo.dal.service.OBQuery;
import org.openbravo.erpCommon.utility.OBMessageUtils;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.ad.system.Language;
import org.openbravo.model.common.enterprise.Organization;
import org.openbravo.model.financialmgmt.accounting.coa.AcctSchema;
import org.openbravo.model.financialmgmt.calendar.Period;
import org.openbravo.model.financialmgmt.calendar.Year;
import org.openbravo.module.aeat303.es.presentation.AEAT303DeclarationData;
import org.openbravo.module.aeat303.es.presentation.AEAT303SubmissionResult;
import org.openbravo.module.aeat303.es.presentation.AEAT303SubmissionService;
import org.openbravo.module.taxreportlauncher.TaxReport;
import org.openbravo.module.taxreportlauncher.erpCommon.ad_reports.OBTL_TaxReport_I;

import com.etendoerp.go.schemaforge.FiscalAeatValidationOutcome.Outcome;
import com.etendoerp.go.schemaforge.FiscalAeatValidationOutcome.Path;
import com.etendoerp.go.schemaforge.data.FiscalDecl;
import com.etendoerp.go.schemaforge.util.NeoAccessHelper;
import com.etendoerp.go.schemaforge.util.RoleAccessMatrix;

/**
 * Unit tests for the AEAT 303 telematic submission entity added to {@link Fiscal303BoxesHandler}
 * ({@code POST /neo/fiscal303/submit}).
 *
 * <p>Covers, in two groups:</p>
 * <ul>
 *   <li>Pure-logic / JSON-shape helpers (no mocking): {@code resolveNrcForSubmission},
 *       {@code safeFileToken}, {@code belongsTo}, {@code declarationDataJson},
 *       {@code buildFailureJson}, {@code buildSubmissionResultJson}, and the
 *       {@code isKnownEntity}/{@code allowsPost} routing contract.</li>
 *   <li>End-to-end {@code handle("submit", ...)} flows, with the real DB-resolution chain
 *       ({@code resolveTaxReport}/{@code resolveAcctSchema}/{@code resolvePeriods}) fully mocked
 *       via {@code stubFileGeneration} (a real {@link OBTL_TaxReport_I} test double,
 *       {@link FakeTaxReportGenerator}, backs the reflective {@code Class.forName(...)} call) and
 *       {@link AEAT303SubmissionService} intercepted via {@code mockConstruction} — covering the
 *       pre-flight gates (missing id, declaration not found, missing presenter, no certificate)
 *       and the full outcomes (test-mode success, production success with declaration
 *       persistence, AEAT error without persistence).</li>
 *   <li>The validation that precedes a real presentation and the attempt-log rows every AEAT
 *       call leaves (ETP-5716), through {@code submit(...)} / {@code SubmitRun}.</li>
 * </ul>
 *
 * @covers com.etendoerp.go.schemaforge.Fiscal303BoxesHandler
 * @covers com.etendoerp.go.schemaforge.Fiscal303SubmissionSupport
 * @covers com.etendoerp.go.schemaforge.FiscalAeatSubmissionSupport
 */
public class Fiscal303SubmitHandlerTest {

  /**
   * Minimal, well-formed Modelo 303 page-1 content: 12-char page marker, then declaration type
   * (1), NIF (9), name (80, space-padded), fiscal year (4), period (2) — contiguous, matching
   * {@code AEAT303DeclarationDataExtractor}'s fixed offsets exactly (108 chars total), so
   * {@code AEAT303DeclarationDataExtractor.extract} never throws in these tests.
   */
  private static final String SAMPLE_303_CONTENT = "<T30301000>" + "O" + "B12345678"
      + StringUtils.rightPad("ACME SA", 80) + "2026" + "2T";

  /**
   * AD_Message key/translation pair used by the {@code Fiscal303SubmissionSupport} translation
   * regression tests below (ETP-5027) — the same real key/text used by
   * {@code NeoMessageTranslatorTest}/{@code AbstractFiscalHandlerTest}.
   */
  private static final String AD_MESSAGE_KEY = "@AEAT303_Bad_Bankruptcy_Statement_Date_Format@";
  private static final String TRANSLATED_MESSAGE =
      "Formato incorrecto para Fecha declaración del concurso (DDMMYYYY)";

  /** A validation run ("Validar sin presentar") — the presenter is required there too (DIR-04). */
  private static final String TEST_MODE_BODY =
      "{\"testMode\":true,\"presenterNif\":\"B12345678\",\"presenterName\":\"ACME SA\"}";

  private Fiscal303BoxesHandler handler;

  /**
   * ETP-5546 — {@link AbstractFiscalHandler#handle} now gates every /fiscal303 sub-route
   * (including "submit") on the Tax Report window grant before any routing runs. Default every
   * test to "granted" so this file's submit-flow tests keep exercising what they were written
   * for; the denial itself is covered in {@link AbstractFiscalHandlerTest}, which owns the gate.
   */
  private MockedStatic<NeoAccessHelper> accessMock;

  @Before
  public void setUp() {
    handler = snapshotStubbed(mock(NeoServlet.class));
    accessMock = mockStatic(NeoAccessHelper.class);
    accessMock.when(() -> NeoAccessHelper.hasWindowAccess(
        eq(RoleAccessMatrix.TAX_MODELS_PROXY_WINDOW_ID), anyString())).thenReturn(true);
  }

  @After
  public void tearDown() {
    accessMock.close();
  }

  // ── resolveNrcForSubmission ─────────────────────────────────────────────────

  @Test
  public void testResolveNrcForSubmission_typeI_passesThrough() {
    assertEquals("NRC123", Fiscal303BoxesHandler.resolveNrcForSubmission("I", "NRC123"));
  }

  @Test
  public void testResolveNrcForSubmission_nonTypeI_returnsEmpty() {
    assertEquals("", Fiscal303BoxesHandler.resolveNrcForSubmission("O", "NRC123"));
    assertEquals("", Fiscal303BoxesHandler.resolveNrcForSubmission("V", "NRC123"));
    assertEquals("", Fiscal303BoxesHandler.resolveNrcForSubmission(null, "NRC123"));
  }

  @Test
  public void testResolveNrcForSubmission_nullNrcOnTypeI_returnsEmptyNotNull() {
    assertEquals("", Fiscal303BoxesHandler.resolveNrcForSubmission("I", null));
  }

  // ── safeFileToken ─────────────────────────────────────────────────────────

  @Test
  public void testSafeFileToken_blankReturnsNA() {
    assertEquals("NA", Fiscal303BoxesHandler.safeFileToken(null));
    assertEquals("NA", Fiscal303BoxesHandler.safeFileToken(""));
    assertEquals("NA", Fiscal303BoxesHandler.safeFileToken("   "));
  }

  @Test
  public void testSafeFileToken_specialCharsReplacedWithUnderscore() {
    assertEquals("2T_2026", Fiscal303BoxesHandler.safeFileToken("2T/2026"));
    assertEquals("A_B", Fiscal303BoxesHandler.safeFileToken("A B"));
  }

  // ── belongsTo ─────────────────────────────────────────────────────────────

  @Test
  public void testBelongsTo_nullDeclReturnsFalse() {
    assertFalse(handler.belongsTo(null, "client1", "org1"));
  }

  @Test
  public void testBelongsTo_mismatchedClientReturnsFalse() {
    FiscalDecl decl = mock(FiscalDecl.class);
    Client client = mock(Client.class);
    when(client.getId()).thenReturn("other-client");
    Organization org = mock(Organization.class);
    when(org.getId()).thenReturn("org1");
    when(decl.getClient()).thenReturn(client);
    when(decl.getOrganization()).thenReturn(org);

    assertFalse(handler.belongsTo(decl, "client1", "org1"));
  }

  @Test
  public void testBelongsTo_mismatchedOrgReturnsFalse() {
    FiscalDecl decl = mock(FiscalDecl.class);
    Client client = mock(Client.class);
    when(client.getId()).thenReturn("client1");
    Organization org = mock(Organization.class);
    when(org.getId()).thenReturn("other-org");
    when(decl.getClient()).thenReturn(client);
    when(decl.getOrganization()).thenReturn(org);

    assertFalse(handler.belongsTo(decl, "client1", "org1"));
  }

  @Test
  public void testBelongsTo_matchingReturnsTrue() {
    FiscalDecl decl = mock(FiscalDecl.class);
    Client client = mock(Client.class);
    when(client.getId()).thenReturn("client1");
    Organization org = mock(Organization.class);
    when(org.getId()).thenReturn("org1");
    when(decl.getClient()).thenReturn(client);
    when(decl.getOrganization()).thenReturn(org);

    assertTrue(handler.belongsTo(decl, "client1", "org1"));
  }

  // ── routing contract: isKnownEntity / allowsPost ─────────────────────────────

  @Test
  public void testIsKnownEntity_submitIsKnown() {
    assertTrue(handler.isKnownEntity("submit"));
    assertTrue(handler.isKnownEntity("boxes"));
    assertTrue(handler.isKnownEntity("generate"));
    assertFalse(handler.isKnownEntity("invoices"));
  }

  @Test
  public void testAllowsPost_onlySubmitAllowsPost() {
    assertTrue(handler.allowsPost("submit"));
    assertFalse(handler.allowsPost("boxes"));
    assertFalse(handler.allowsPost("generate"));
    assertFalse(handler.allowsPost("modified"));
  }

  /**
   * ETP-5027 (QA F7): {@code submit} was known and POST-accepted, but {@code allowsGet} was never
   * overridden, so the base default of {@code true} let a GET through the method check and
   * straight into a real AEAT filing. The other three entities are reads and must keep GET.
   */
  @Test
  public void testAllowsGet_submitIsPostOnly() {
    assertFalse(handler.allowsGet("submit"));
    assertTrue(handler.allowsGet("boxes"));
    assertTrue(handler.allowsGet("generate"));
    assertTrue(handler.allowsGet("modified"));
  }

  /**
   * The end-to-end consequence: a GET on {@code /fiscal303/submit} is answered 405 and never
   * reaches {@code dispatch}. Asserted through {@code handle} rather than only through
   * {@code allowsGet} so the method gate itself is covered — no year/period is supplied, so if
   * the request got past the gate it would fail with a 400 instead.
   */
  @Test
  public void testGetSubmitReturns405AndNeverDispatches() throws Exception {
    NeoServlet servlet = mock(NeoServlet.class);
    Fiscal303BoxesHandler h = snapshotStubbed(servlet);
    HttpServletRequest req = mock(HttpServletRequest.class);
    HttpServletResponse res = mock(HttpServletResponse.class);

    h.handle("submit", "GET", req, res);

    verify(servlet).sendError(eq(res), eq(HttpServletResponse.SC_METHOD_NOT_ALLOWED), anyString());
    verify(servlet, never())
        .sendError(eq(res), eq(HttpServletResponse.SC_BAD_REQUEST), anyString());
  }

  /** The reads are unaffected: a GET on them passes the method gate and reaches validation. */
  @Test
  public void testGetOnReadEntitiesPassesTheMethodGate() throws Exception {
    for (String entity : Arrays.asList("boxes", "generate", "modified")) {
      NeoServlet servlet = mock(NeoServlet.class);
      Fiscal303BoxesHandler h = snapshotStubbed(servlet);
      HttpServletRequest req = mock(HttpServletRequest.class);
      HttpServletResponse res = mock(HttpServletResponse.class);

      h.handle(entity, "GET", req, res);

      // Past the method gate: it fails on the missing year/period instead.
      verify(servlet, never()).sendError(eq(res),
          eq(HttpServletResponse.SC_METHOD_NOT_ALLOWED), anyString());
      verify(servlet).sendError(eq(res), eq(HttpServletResponse.SC_BAD_REQUEST), anyString());
    }
  }

  // ── declarationDataJson ───────────────────────────────────────────────────

  @Test
  public void testDeclarationDataJson_populatesAllFields() throws Exception {
    AEAT303DeclarationData data = new AEAT303DeclarationData();
    data.setNif("B12345678");
    data.setBusinessName("ACME SA");
    data.setFiscalYear("2026");
    data.setPeriod("2T");
    data.setDeclarationType("O");
    data.setResultAmount(new BigDecimal("123.45"));
    data.setIban("ES1234567890123456789012");

    JSONObject json = handler.declarationDataJson(data);

    assertEquals("B12345678", json.getString("nif"));
    assertEquals("ACME SA", json.getString("businessName"));
    assertEquals("2026", json.getString("fiscalYear"));
    assertEquals("2T", json.getString("period"));
    assertEquals("O", json.getString("declarationType"));
    assertEquals("123.45", json.getString("resultAmount"));
    assertEquals("ES1234567890123456789012", json.getString("iban"));
  }

  @Test
  public void testDeclarationDataJson_nullsBecomeJsonNull() throws Exception {
    AEAT303DeclarationData data = new AEAT303DeclarationData();
    // resultAmount and iban left null; string fields left null too.

    JSONObject json = handler.declarationDataJson(data);

    assertEquals("", json.getString("nif"));
    assertTrue(json.isNull("resultAmount"));
    assertTrue(json.isNull("iban"));
  }

  // ── buildFailureJson ──────────────────────────────────────────────────────

  @Test
  public void testBuildFailureJson_shape() throws Exception {
    JSONObject json = handler.buildFailureJson(false, "NO_CERTIFICATE", "No cert configured");

    assertEquals("ERROR", json.getString("status"));
    assertFalse(json.getBoolean("testMode"));
    assertEquals("NO_CERTIFICATE", json.getString("errorCode"));
    assertEquals(1, json.getJSONArray("errors").length());
    assertEquals("No cert configured", json.getJSONArray("errors").getString(0));
    assertEquals(0, json.getJSONArray("warnings").length());
  }

  // ── buildSubmissionResultJson ─────────────────────────────────────────────

  @Test
  public void testBuildSubmissionResultJson_productionSuccess() throws Exception {
    AEAT303SubmissionResult result = new AEAT303SubmissionResult();
    result.setStatus(AEAT303SubmissionResult.Status.SUCCESS);
    result.setTestMode(false);
    result.setCsv("CSV123");
    result.setPresentationDate("2026-07-21 10:00");
    result.setRegistryNumber("REG1");
    result.setJustificanteNumber("JUS1");
    result.setPdfContent("pdf-bytes".getBytes());

    JSONObject json = handler.buildSubmissionResultJson(result, sampleDeclarationData());

    assertEquals("SUCCESS", json.getString("status"));
    assertFalse(json.getBoolean("testMode"));
    assertEquals("CSV123", json.getString("csv"));
    assertEquals("REG1", json.getString("registryNumber"));
    assertEquals("JUS1", json.getString("justificanteNumber"));
    assertFalse(json.isNull("pdfBase64"));
    assertFalse(json.getBoolean("pdfDownloadFailed"));
    assertEquals(0, json.getJSONArray("errors").length());
  }

  @Test
  public void testBuildSubmissionResultJson_testModeSuccess() throws Exception {
    AEAT303SubmissionResult result = new AEAT303SubmissionResult();
    result.setStatus(AEAT303SubmissionResult.Status.SUCCESS);
    result.setTestMode(true);

    JSONObject json = handler.buildSubmissionResultJson(result, sampleDeclarationData());

    assertEquals("TEST_SUCCESS", json.getString("status"));
    assertTrue(json.getBoolean("testMode"));
  }

  @Test
  public void testBuildSubmissionResultJson_errorRegardlessOfTestMode() throws Exception {
    AEAT303SubmissionResult prodResult = new AEAT303SubmissionResult();
    prodResult.setStatus(AEAT303SubmissionResult.Status.ERROR);
    prodResult.setTestMode(false);
    prodResult.addError("E0100803 - some AEAT cause");

    JSONObject prodJson = handler.buildSubmissionResultJson(prodResult, sampleDeclarationData());
    assertEquals("ERROR", prodJson.getString("status"));
    assertEquals(1, prodJson.getJSONArray("errors").length());
    assertEquals("E0100803 - some AEAT cause", prodJson.getJSONArray("errors").getString(0));

    AEAT303SubmissionResult testResult = new AEAT303SubmissionResult();
    testResult.setStatus(AEAT303SubmissionResult.Status.ERROR);
    testResult.setTestMode(true);

    JSONObject testJson = handler.buildSubmissionResultJson(testResult, sampleDeclarationData());
    assertEquals("ERROR", testJson.getString("status"));
  }

  @Test
  public void testBuildSubmissionResultJson_noPdfContent_pdfBase64Null() throws Exception {
    AEAT303SubmissionResult result = new AEAT303SubmissionResult();
    result.setStatus(AEAT303SubmissionResult.Status.SUCCESS);

    JSONObject json = handler.buildSubmissionResultJson(result, sampleDeclarationData());

    assertTrue(json.isNull("pdfBase64"));
  }

  private static AEAT303DeclarationData sampleDeclarationData() {
    AEAT303DeclarationData data = new AEAT303DeclarationData();
    data.setFiscalYear("2026");
    data.setPeriod("2T");
    data.setDeclarationType("O");
    return data;
  }

  // ── handleSubmit (end-to-end via handle()) ────────────────────────────────

  /** GET /fiscal303/submit is method-gated the same as any other unknown-for-POST entity. */
  @Test
  public void testHandleSubmit_missingIdReturns400() throws IOException {
    NeoServlet servlet = mock(NeoServlet.class);
    Fiscal303BoxesHandler h = snapshotStubbed(servlet);
    HttpServletRequest req = mock(HttpServletRequest.class);
    HttpServletResponse res = mock(HttpServletResponse.class);
    when(req.getParameter("year")).thenReturn("2026");
    when(req.getParameter("period")).thenReturn("T2");
    // "id" is null (default) — the guard must trigger before any DB access.

    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1")) {
      h.handle("submit", "POST", req, res);
    }

    verify(servlet).sendError(eq(res), eq(HttpServletResponse.SC_BAD_REQUEST), anyString());
  }

  @Test
  public void testHandleSubmit_declarationNotFoundReturns404() throws IOException {
    NeoServlet servlet = mock(NeoServlet.class);
    Fiscal303BoxesHandler h = snapshotStubbed(servlet);
    HttpServletRequest req = mock(HttpServletRequest.class);
    HttpServletResponse res = mock(HttpServletResponse.class);
    when(req.getParameter("year")).thenReturn("2026");
    when(req.getParameter("period")).thenReturn("T2");
    when(req.getParameter("id")).thenReturn("missing-decl");

    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class)) {
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      when(obDal.get(FiscalDecl.class, "missing-decl")).thenReturn(null);

      h.handle("submit", "POST", req, res);
    }

    verify(servlet).sendError(eq(res), eq(HttpServletResponse.SC_NOT_FOUND), anyString());
  }

  @Test
  public void testHandleSubmit_missingPresenterInProductionReturns400Json() throws Exception {
    StringWriter capturedBody = new StringWriter();
    HttpServletResponse res = responseCapturing(capturedBody);
    HttpServletRequest req = requestFor("2026", "T2", "decl-1",
        "{\"testMode\":false}");
    NeoServlet servlet = mock(NeoServlet.class);
    Fiscal303BoxesHandler h = snapshotStubbed(servlet);

    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class)) {
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      FiscalDecl decl = matchingDecl("client1", "org1");
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);

      h.handle("submit", "POST", req, res);
    }

    verify(res).setStatus(HttpServletResponse.SC_BAD_REQUEST);
    JSONObject body = new JSONObject(capturedBody.toString());
    assertEquals("ERROR", body.getString("status"));
    assertEquals("MISSING_PRESENTER", body.getString("errorCode"));
  }

  /**
   * DIR-04 (ETP-5716): a validation run ("Validar sin presentar") with a blank presenter name is
   * refused before any AEAT service is built — it used to answer 200 and reach the AEAT.
   */
  @Test
  public void testHandleSubmit_missingPresenterInTestModeReturns400Json() throws Exception {
    StringWriter capturedBody = new StringWriter();
    HttpServletResponse res = responseCapturing(capturedBody);
    HttpServletRequest req = requestFor("2026", "T2", "decl-1",
        "{\"testMode\":true,\"presenterNif\":\"B12345678\",\"presenterName\":\" \"}");
    NeoServlet servlet = mock(NeoServlet.class);
    Fiscal303BoxesHandler h = snapshotStubbed(servlet);

    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class)) {
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      FiscalDecl decl = matchingDecl("client1", "org1");
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);

      h.handle("submit", "POST", req, res);

      assertTrue("no AEAT service may be built", serviceMock.constructed().isEmpty());
    }

    verify(res).setStatus(HttpServletResponse.SC_BAD_REQUEST);
    JSONObject body = new JSONObject(capturedBody.toString());
    assertEquals("ERROR", body.getString("status"));
    assertEquals("MISSING_PRESENTER", body.getString("errorCode"));
  }

  @Test
  public void testHandleSubmit_noCertificateInProductionReturns409Json() throws Exception {
    StringWriter capturedBody = new StringWriter();
    HttpServletResponse res = responseCapturing(capturedBody);
    HttpServletRequest req = requestFor("2026", "T2", "decl-1",
        "{\"testMode\":false,\"presenterNif\":\"B12345678\",\"presenterName\":\"ACME SA\"}");
    NeoServlet servlet = mock(NeoServlet.class);
    Fiscal303BoxesHandler h = snapshotStubbed(servlet);

    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class,
                (mockService, ctx) -> when(mockService.hasOrgCertificate(any())).thenReturn(false))) {
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      FiscalDecl decl = matchingDecl("client1", "org1");
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);
      when(obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));

      h.handle("submit", "POST", req, res);
    }

    verify(res).setStatus(HttpServletResponse.SC_CONFLICT);
    JSONObject body = new JSONObject(capturedBody.toString());
    assertEquals("ERROR", body.getString("status"));
    assertEquals("NO_CERTIFICATE", body.getString("errorCode"));
  }

  /**
   * ETP-6158: the no-certificate refusal is GO text ({@code ETGO_FiscalSubmitNoCertificate}) in
   * the request language, Spanish and English.
   */
  @Test
  public void testHandleSubmit_noCertificateMessageIsInTheRequestLanguage() throws Exception {
    assertEquals("Esta organización no tiene un certificado configurado. Sube uno desde "
        + "Impuestos → Configuración Fiscal antes de presentar en producción (el modo de "
        + "prueba no requiere certificado).", noCertificateMessage("es_ES"));
    assertEquals("This organization has no certificate configured. Upload one from Taxes → Fiscal "
        + "Configuration before submitting in production (test mode does not require a "
        + "certificate).", noCertificateMessage("en_US"));
  }

  /** The {@code errors[0]} of a production submit refused for lack of a certificate. */
  private String noCertificateMessage(String languageCode) throws Exception {
    StringWriter capturedBody = new StringWriter();
    HttpServletResponse res = responseCapturing(capturedBody);
    HttpServletRequest req = requestFor("2026", "T2", "decl-1",
        "{\"testMode\":false,\"presenterNif\":\"B12345678\",\"presenterName\":\"ACME SA\"}");
    Fiscal303BoxesHandler h = snapshotStubbed(mock(NeoServlet.class));

    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class,
                (mockService, ctx) -> when(mockService.hasOrgCertificate(any())).thenReturn(false))) {
      Language language = mock(Language.class);
      when(language.getLanguage()).thenReturn(languageCode);
      when(OBContext.getOBContext().getLanguage()).thenReturn(language);
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      FiscalDecl decl = matchingDecl("client1", "org1");
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);
      when(obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));

      h.handle("submit", "POST", req, res);
    }

    verify(res).setStatus(HttpServletResponse.SC_CONFLICT);
    JSONObject body = new JSONObject(capturedBody.toString());
    assertEquals("NO_CERTIFICATE", body.getString("errorCode"));
    return body.getJSONArray("errors").getString(0);
  }

  @SuppressWarnings("unchecked")
  @Test
  public void testHandleSubmit_testModeHappyPath_doesNotMutateDeclaration() throws Exception {
    StringWriter capturedBody = new StringWriter();
    HttpServletResponse res = responseCapturing(capturedBody);
    HttpServletRequest req = requestFor("2026", "T2", "decl-1", TEST_MODE_BODY);
    NeoServlet servlet = mock(NeoServlet.class);
    Fiscal303BoxesHandler h = snapshotStubbed(servlet);
    FiscalDecl decl = matchingDecl("client1", "org1");

    AEAT303SubmissionResult validationResult = new AEAT303SubmissionResult();
    validationResult.setStatus(AEAT303SubmissionResult.Status.SUCCESS);
    validationResult.setTestMode(true);
    validationResult.setPdfContent("draft-pdf".getBytes());

    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class,
                (mockService, ctx) -> when(
                    mockService.submitValidation(anyString(), anyString(), anyString(), anyString()))
                    .thenReturn(validationResult))) {
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);
      when(obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));
      stubFileGeneration(obDal);

      h.handle("submit", "POST", req, res);
    }

    JSONObject body = new JSONObject(capturedBody.toString());
    assertEquals("TEST_SUCCESS", body.getString("status"));
    assertFalse(body.isNull("pdfBase64"));
    // Test mode must never mutate the declaration record.
    verify(decl, never()).setDeclarationStatus(anyString());
    // ETP-4755: submissionMethod is a production-only, real-success write — test mode never sets it.
    verify(decl, never()).setSubmissionMethod(anyString());
  }

  @SuppressWarnings("unchecked")
  @Test
  public void testHandleSubmit_productionHappyPath_updatesDeclarationStatus() throws Exception {
    StringWriter capturedBody = new StringWriter();
    HttpServletResponse res = responseCapturing(capturedBody);
    HttpServletRequest req = requestFor("2026", "T2", "decl-1",
        "{\"testMode\":false,\"presenterNif\":\"B12345678\",\"presenterName\":\"ACME SA\"}");
    NeoServlet servlet = mock(NeoServlet.class);
    Fiscal303BoxesHandler h = snapshotStubbed(servlet);
    FiscalDecl decl = matchingDecl("client1", "org1");
    when(decl.getId()).thenReturn("decl-1");

    AEAT303SubmissionResult prodResult = new AEAT303SubmissionResult();
    prodResult.setStatus(AEAT303SubmissionResult.Status.SUCCESS);
    prodResult.setTestMode(false);
    prodResult.setCsv("CSV999");
    // No PDF content: exercises the "attach skipped, no PDF to attach" branch without needing
    // filesystem/AD_Tab setup — attachment persistence itself is covered separately (known gap,
    // see Fiscal303BoxesHandler#attachJustificante javadoc).

    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class, (mockService, ctx) -> {
              when(mockService.hasOrgCertificate(any())).thenReturn(true);
              when(mockService.submitProduction(any())).thenReturn(prodResult);
            })) {
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);
      when(obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));
      stubFileGeneration(obDal);

      h.handle("submit", "POST", req, res);

      JSONObject body = new JSONObject(capturedBody.toString());
      assertEquals("SUCCESS", body.getString("status"));
      assertEquals("CSV999", body.getString("csv"));
      verify(decl).setDeclarationStatus("submitted_ack");
      verify(decl).setFileExternal(false);
      // ETP-4755: a real production success also sets submissionMethod = aeat_telematic,
      // disambiguating this path from the two manual "Presentado" paths that also land on
      // submitted_ack.
      verify(decl).setSubmissionMethod("aeat_telematic");
      // ETP-5438: the boxes payload computed before the AEAT call is persisted as the snapshot.
      verify(decl).setSubmittedSnapshot(
          argThat(v -> v != null && v.contains("\"46\":\"123.45\"")));
      verify(obDal, times(1)).commitAndClose();
    }
  }

  /**
   * ETP-5438 — when the snapshot cannot be computed the production filing is aborted BEFORE the
   * AEAT is contacted: once Hacienda accepts a filing it cannot be undone, and a declaration must
   * never end up presented without its frozen figures.
   */
  @SuppressWarnings("unchecked")
  @Test
  public void testHandleSubmit_productionSnapshotFails_neverCallsAeatNorMutatesDeclaration()
      throws Exception {
    StringWriter capturedBody = new StringWriter();
    HttpServletResponse res = responseCapturing(capturedBody);
    HttpServletRequest req = requestFor("2026", "T2", "decl-1",
        "{\"testMode\":false,\"presenterNif\":\"B12345678\",\"presenterName\":\"ACME SA\"}");
    Fiscal303BoxesHandler h = new Fiscal303BoxesHandler(mock(NeoServlet.class)) {
      @Override
      JSONObject computeLivePayload(String orgId, int year, String period) {
        throw new IllegalStateException("No periods found");
      }
    };
    FiscalDecl decl = matchingDecl("client1", "org1");
    when(decl.getId()).thenReturn("decl-1");

    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class, (mockService, ctx) ->
                when(mockService.hasOrgCertificate(any())).thenReturn(true))) {
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);
      when(obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));
      stubFileGeneration(obDal);

      h.handle("submit", "POST", req, res);

      verify(res).setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
      JSONObject body = new JSONObject(capturedBody.toString());
      assertEquals("ERROR", body.getString("status"));
      assertEquals("SNAPSHOT_FAILED", body.getString("errorCode"));
      assertTrue(body.getJSONArray("errors").getString(0).contains("No periods found"));
      verify(serviceMock.constructed().get(0), never()).submitProduction(any());
      verify(decl, never()).setDeclarationStatus(anyString());
      verify(decl, never()).setSubmittedSnapshot(any());
      verify(obDal, never()).commitAndClose();
    }
  }

  /**
   * A realistic live boxes payload — 40 boxes plus {@code sourceRows} per-invoice source rows
   * (~200 chars each), i.e. what GET /fiscal303/boxes returns for a busy period.
   */
  private static JSONObject bigLivePayload(int sourceRows) throws Exception {
    JSONObject boxes = new JSONObject();
    for (int i = 1; i <= 40; i++) {
      boxes.put(String.valueOf(i), "12345.67");
    }
    org.codehaus.jettison.json.JSONArray sources = new org.codehaus.jettison.json.JSONArray();
    for (int i = 0; i < sourceRows; i++) {
      sources.put(new JSONObject().put("id", "7CF823B7ACC4404DADAF0F658F1172BD")
          .put("ref", "FV2026/" + i).put("date", "2026-09-15").put("type", "Venta")
          .put("party", "Cliente Ejemplo de Pruebas SL").put("base", "1000.00").put("vat", "210.00")
          .put("total", "1210.00").put("boxes", "7,9"));
    }
    return new JSONObject().put("boxes", boxes).put("summary", new JSONObject().put("result", "0"))
        .put("sources", sources);
  }

  private static org.openbravo.base.model.Property snapshotProperty(int fieldLength) {
    org.openbravo.base.model.Property p = new org.openbravo.base.model.Property();
    p.setName(FiscalDeclCrudHandler.PROPERTY_SUBMITTED_SNAPSHOT);
    p.setColumnName("Submitted_Snapshot");
    p.setDomainType(new org.openbravo.base.model.domaintype.StringDomainType());
    p.setFieldLength(fieldLength);
    // An owning entity, as in the runtime model: ValidationException builds its message from it.
    org.openbravo.base.model.Entity owner = new org.openbravo.base.model.Entity();
    owner.setName(FiscalDeclCrudHandler.ENTITY_FISCAL_DECL);
    p.setEntity(owner);
    org.openbravo.base.validation.StringPropertyValidator v =
        new org.openbravo.base.validation.StringPropertyValidator();
    v.setProperty(p);
    v.initialize();
    p.setValidator(v);
    return p;
  }

  /**
   * ETP-5438 QA BUG-1 — a snapshot the column cannot hold (validated through the entity's REAL
   * property validator) fails as SNAPSHOT_FAILED BEFORE the AEAT is contacted, instead of the
   * filing succeeding and the declaration update failing afterwards. The column is deliberately
   * shrunk to 100 chars here: a real snapshot is size-bounded (no per-invoice rows) and fits.
   */
  @SuppressWarnings("unchecked")
  @Test
  public void testHandleSubmit_productionSnapshotTooLongForColumn_neverCallsAeat() throws Exception {
    StringWriter capturedBody = new StringWriter();
    HttpServletResponse res = responseCapturing(capturedBody);
    HttpServletRequest req = requestFor("2026", "T2", "decl-1",
        "{\"testMode\":false,\"presenterNif\":\"B12345678\",\"presenterName\":\"ACME SA\"}");
    Fiscal303BoxesHandler h = new Fiscal303BoxesHandler(mock(NeoServlet.class)) {
      @Override
      JSONObject computeLivePayload(String orgId, int year, String period) throws Exception {
        return bigLivePayload(60);
      }
    };
    FiscalDecl decl = matchingDecl("client1", "org1");
    when(decl.getId()).thenReturn("decl-1");
    org.openbravo.base.model.Entity entity = mock(org.openbravo.base.model.Entity.class);
    when(decl.getEntity()).thenReturn(entity);
    when(entity.getProperty(FiscalDeclCrudHandler.PROPERTY_SUBMITTED_SNAPSHOT))
        .thenReturn(snapshotProperty(100));

    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class, (mockService, ctx) ->
                when(mockService.hasOrgCertificate(any())).thenReturn(true))) {
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);
      when(obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));
      stubFileGeneration(obDal);

      h.handle("submit", "POST", req, res);

      assertEquals("SNAPSHOT_FAILED", new JSONObject(capturedBody.toString()).getString("errorCode"));
      verify(serviceMock.constructed().get(0), never()).submitProduction(any());
      verify(decl, never()).setDeclarationStatus(anyString());
      verify(decl, never()).setSubmittedSnapshot(any());
    }
  }

  /**
   * ETP-5438 — a busy period (5,000 source invoices, ~1 MB live payload) still yields a small,
   * bounded snapshot: the per-invoice sources are replaced by their count, it passes the real
   * property validator at the committed column length and is persisted with the filing.
   */
  @SuppressWarnings("unchecked")
  @Test
  public void testHandleSubmit_productionRealisticSnapshot_validatedAndPersisted() throws Exception {
    StringWriter capturedBody = new StringWriter();
    HttpServletResponse res = responseCapturing(capturedBody);
    HttpServletRequest req = requestFor("2026", "T2", "decl-1",
        "{\"testMode\":false,\"presenterNif\":\"B12345678\",\"presenterName\":\"ACME SA\"}");
    Fiscal303BoxesHandler h = new Fiscal303BoxesHandler(mock(NeoServlet.class)) {
      @Override
      JSONObject computeLivePayload(String orgId, int year, String period) throws Exception {
        return bigLivePayload(5000);
      }
    };
    FiscalDecl decl = matchingDecl("client1", "org1");
    when(decl.getId()).thenReturn("decl-1");
    org.openbravo.base.model.Entity entity = mock(org.openbravo.base.model.Entity.class);
    when(decl.getEntity()).thenReturn(entity);
    when(entity.getProperty(FiscalDeclCrudHandler.PROPERTY_SUBMITTED_SNAPSHOT))
        .thenReturn(snapshotProperty(1_000_000));
    AEAT303SubmissionResult prodResult = new AEAT303SubmissionResult();
    prodResult.setStatus(AEAT303SubmissionResult.Status.SUCCESS);
    prodResult.setTestMode(false);

    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class, (mockService, ctx) -> {
              when(mockService.hasOrgCertificate(any())).thenReturn(true);
              when(mockService.submitProduction(any())).thenReturn(prodResult);
            })) {
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);
      when(obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));
      stubFileGeneration(obDal);

      h.handle("submit", "POST", req, res);

      assertEquals("SUCCESS", new JSONObject(capturedBody.toString()).getString("status"));
      ArgumentCaptor<String> stored = ArgumentCaptor.forClass(String.class);
      verify(decl).setSubmittedSnapshot(stored.capture());
      JSONObject snapshot = new JSONObject(stored.getValue());
      assertFalse(snapshot.has("sources"));
      assertEquals(5000, snapshot.getInt("sourceCount"));
      assertEquals("12345.67", snapshot.getJSONObject("boxes").getString("7"));
      assertTrue("snapshot must be size-bounded, was " + stored.getValue().length(),
          stored.getValue().length() < 4000);
      verify(decl).setDeclarationStatus("submitted_ack");
    }
  }

  /**
   * ETP-5438 QA BUG-1 — should storing the snapshot still fail AFTER Hacienda accepted the filing,
   * the declaration must not be left half-updated: it keeps submitted_ack/aeat_telematic and is
   * saved (served live, like a legacy declaration) — the failure is logged, not propagated.
   */
  @SuppressWarnings("unchecked")
  @Test
  public void testHandleSubmit_snapshotSetFailsAfterFiling_declarationStillFullySubmitted()
      throws Exception {
    StringWriter capturedBody = new StringWriter();
    HttpServletResponse res = responseCapturing(capturedBody);
    HttpServletRequest req = requestFor("2026", "T2", "decl-1",
        "{\"testMode\":false,\"presenterNif\":\"B12345678\",\"presenterName\":\"ACME SA\"}");
    Fiscal303BoxesHandler h = snapshotStubbed(mock(NeoServlet.class));
    FiscalDecl decl = matchingDecl("client1", "org1");
    when(decl.getId()).thenReturn("decl-1");
    org.mockito.Mockito.doThrow(new org.openbravo.base.validation.ValidationException())
        .when(decl).setSubmittedSnapshot(anyString());
    AEAT303SubmissionResult prodResult = new AEAT303SubmissionResult();
    prodResult.setStatus(AEAT303SubmissionResult.Status.SUCCESS);
    prodResult.setTestMode(false);

    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class, (mockService, ctx) -> {
              when(mockService.hasOrgCertificate(any())).thenReturn(true);
              when(mockService.submitProduction(any())).thenReturn(prodResult);
            })) {
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);
      when(obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));
      stubFileGeneration(obDal);

      h.handle("submit", "POST", req, res);

      assertEquals("SUCCESS", new JSONObject(capturedBody.toString()).getString("status"));
      verify(decl).setDeclarationStatus("submitted_ack");
      verify(decl).setSubmissionMethod("aeat_telematic");
      verify(decl).setFileExternal(false);
      verify(obDal).save(decl);
      verify(obDal, times(1)).commitAndClose();
    }
  }

  /** ETP-5438 — test mode never changes the declaration, so it computes no snapshot at all. */
  @SuppressWarnings("unchecked")
  @Test
  public void testHandleSubmit_testMode_takesNoSnapshot() throws Exception {
    StringWriter capturedBody = new StringWriter();
    HttpServletResponse res = responseCapturing(capturedBody);
    HttpServletRequest req = requestFor("2026", "T2", "decl-1", TEST_MODE_BODY);
    int[] computeCalls = { 0 };
    Fiscal303BoxesHandler h = new Fiscal303BoxesHandler(mock(NeoServlet.class)) {
      @Override
      JSONObject computeLivePayload(String orgId, int year, String period) {
        computeCalls[0]++;
        return new JSONObject();
      }
    };
    FiscalDecl decl = matchingDecl("client1", "org1");
    when(decl.getId()).thenReturn("decl-1");
    AEAT303SubmissionResult testResult = new AEAT303SubmissionResult();
    testResult.setStatus(AEAT303SubmissionResult.Status.SUCCESS);
    testResult.setTestMode(true);

    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class, (mockService, ctx) ->
                when(mockService.submitValidation(anyString(), anyString(), anyString(),
                    anyString())).thenReturn(testResult))) {
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);
      when(obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));
      stubFileGeneration(obDal);

      h.handle("submit", "POST", req, res);

      assertEquals("TEST_SUCCESS", new JSONObject(capturedBody.toString()).getString("status"));
      assertEquals(0, computeCalls[0]);
      verify(decl, never()).setSubmittedSnapshot(any());
    }
  }

  @SuppressWarnings("unchecked")
  @Test
  public void testHandleSubmit_productionAeatError_doesNotMutateDeclaration() throws Exception {
    StringWriter capturedBody = new StringWriter();
    HttpServletResponse res = responseCapturing(capturedBody);
    HttpServletRequest req = requestFor("2026", "T2", "decl-1",
        "{\"testMode\":false,\"presenterNif\":\"B12345678\",\"presenterName\":\"ACME SA\"}");
    NeoServlet servlet = mock(NeoServlet.class);
    Fiscal303BoxesHandler h = snapshotStubbed(servlet);
    FiscalDecl decl = matchingDecl("client1", "org1");

    AEAT303SubmissionResult errorResult = new AEAT303SubmissionResult();
    errorResult.setStatus(AEAT303SubmissionResult.Status.ERROR);
    errorResult.setTestMode(false);
    errorResult.addError("E0100803 - Razon social del Declarante");

    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class, (mockService, ctx) -> {
              when(mockService.hasOrgCertificate(any())).thenReturn(true);
              when(mockService.submitProduction(any())).thenReturn(errorResult);
            })) {
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);
      when(obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));
      stubFileGeneration(obDal);

      h.handle("submit", "POST", req, res);
    }

    JSONObject body = new JSONObject(capturedBody.toString());
    assertEquals("ERROR", body.getString("status"));
    assertEquals("E0100803 - Razon social del Declarante", body.getJSONArray("errors").getString(0));
    verify(decl, never()).setDeclarationStatus(anyString());
    // ETP-4755: a failed production submission must not set submissionMethod either.
    verify(decl, never()).setSubmissionMethod(anyString());
  }

  /**
   * Runs a REAL (production) 303 submit whose filing call is {@code filing}, and returns the
   * answer; the incident query is stubbed so a write to the incidents would be visible on
   * {@code obDal}.
   */
  @SuppressWarnings("unchecked")
  private JSONObject submitProductionWhere(FiscalDecl decl, OBDal obDal, HttpServletResponse res,
      StringWriter capturedBody, java.util.function.Consumer<AEAT303SubmissionService> filing)
      throws Exception {
    HttpServletRequest req = requestFor("2026", "T2", "decl-1",
        "{\"testMode\":false,\"presenterNif\":\"B12345678\",\"presenterName\":\"ACME SA\"}");
    Fiscal303BoxesHandler h = snapshotStubbed(mock(NeoServlet.class));
    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class, (mockService, ctx) -> {
              when(mockService.hasOrgCertificate(any())).thenReturn(true);
              filing.accept(mockService);
            })) {
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);
      when(obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));
      stubFileGeneration(obDal);
      OBQuery<BaseOBObject> incQuery = mock(OBQuery.class);
      when(obDal.createQuery(eq(FiscalDeclCrudHandler.ENTITY_FISCAL_DECL_INCIDENT), anyString()))
          .thenReturn(incQuery);

      h.handle("submit", "POST", req, res);
    }
    return new JSONObject(capturedBody.toString());
  }

  /**
   * ETP-5716: the REAL filing service answers with its own outage (EV0, its database connection
   * unavailable). Not a rejection of the declaration: {@code AEAT_UNAVAILABLE} (the front end
   * shows "AEAT unavailable, try again later" in amber), the declaration stays a draft and NO AEAT
   * incident is written — the previous ones are left as they were.
   */
  @Test
  public void testHandleSubmit_productionAeatServiceFailure_isUnavailableAndStoresNoIncident()
      throws Exception {
    StringWriter capturedBody = new StringWriter();
    HttpServletResponse res = responseCapturing(capturedBody);
    FiscalDecl decl = matchingDecl("client1", "org1");
    OBDal obDal = mock(OBDal.class);
    AEAT303SubmissionResult outage = new AEAT303SubmissionResult();
    outage.setStatus(AEAT303SubmissionResult.Status.ERROR);
    outage.setTestMode(false);
    outage.addError("EV0 - Error al obtener la respuesta de la impresión OSGI.Mensaje del error:"
        + " Conexión a jdbc/Conexion_Oracle no disponible.");

    JSONObject body = submitProductionWhere(decl, obDal, res, capturedBody,
        service -> when(service.submitProduction(any())).thenReturn(outage));

    assertEquals("ERROR", body.getString("status"));
    assertFalse(body.getBoolean("testMode"));
    assertEquals(FiscalAeatSubmissionSupport.ERR_AEAT_UNAVAILABLE, body.getString("errorCode"));
    verify(obDal, never()).createQuery(eq(FiscalDeclCrudHandler.ENTITY_FISCAL_DECL_INCIDENT),
        anyString());
    verify(decl, never()).setDeclarationStatus(anyString());
    verify(decl, never()).setSubmissionMethod(anyString());
  }

  /**
   * ETP-5716: the REAL filing could not connect (refused — it never reached the AEAT): {@code 502
   * AEAT_UNAVAILABLE} instead of the red {@code SUBMISSION_FAILED}; draft, no incident written.
   */
  @Test
  public void testHandleSubmit_productionConnectFailure_isUnavailableAndStoresNoIncident()
      throws Exception {
    StringWriter capturedBody = new StringWriter();
    HttpServletResponse res = responseCapturing(capturedBody);
    FiscalDecl decl = matchingDecl("client1", "org1");
    OBDal obDal = mock(OBDal.class);

    JSONObject body = submitProductionWhere(decl, obDal, res, capturedBody,
        service -> when(service.submitProduction(any())).thenThrow(
            new OBException("refused", new java.net.ConnectException("Connection refused"))));

    verify(res).setStatus(HttpServletResponse.SC_BAD_GATEWAY);
    assertEquals(FiscalAeatSubmissionSupport.ERR_AEAT_UNAVAILABLE, body.getString("errorCode"));
    verify(obDal, never()).createQuery(eq(FiscalDeclCrudHandler.ENTITY_FISCAL_DECL_INCIDENT),
        anyString());
    verify(decl, never()).setDeclarationStatus(anyString());
  }

  /**
   * ETP-5716 (review W1): the REAL filing was sent and the answer never came (read timeout): the
   * AEAT may have it — {@code 502 AEAT_UNCONFIRMED}, draft, no incident written.
   */
  @Test
  public void testHandleSubmit_productionReadTimeout_isUnconfirmedAndStoresNoIncident()
      throws Exception {
    StringWriter capturedBody = new StringWriter();
    HttpServletResponse res = responseCapturing(capturedBody);
    FiscalDecl decl = matchingDecl("client1", "org1");
    OBDal obDal = mock(OBDal.class);

    JSONObject body = submitProductionWhere(decl, obDal, res, capturedBody,
        service -> when(service.submitProduction(any())).thenThrow(
            new OBException("timeout", new java.net.SocketTimeoutException("Read timed out"))));

    verify(res).setStatus(HttpServletResponse.SC_BAD_GATEWAY);
    assertEquals(FiscalAeatSubmissionSupport.ERR_AEAT_UNCONFIRMED, body.getString("errorCode"));
    verify(obDal, never()).createQuery(eq(FiscalDeclCrudHandler.ENTITY_FISCAL_DECL_INCIDENT),
        anyString());
    verify(decl, never()).setDeclarationStatus(anyString());
    verify(decl, never()).setSubmissionMethod(anyString());
  }

  /**
   * PARTIALLY FIXED (ETP-5027). {@code handleSubmit}'s own try/catch around
   * {@code submitProduction}/{@code submitValidation} only catches {@link OBException} — the
   * documented AEAT-specific failure type. A genuinely unexpected {@link RuntimeException} (a bug
   * in the reflective call, a {@code ClassCastException}, a {@code NullPointerException} from an
   * AEAT response shape the parser wasn't built for, ...) is still NOT caught there: it
   * propagates through {@code dispatch()}'s generic catch and is wrapped in a
   * {@code FiscalHandlerException(cause)}.
   *
   * <p>What ETP-5027 changed is the message that reaches the client.
   * {@code FiscalHandlerException} is built as {@code super(cause)}, so its {@code getMessage()}
   * is {@code cause.toString()} — previously forwarded verbatim, leaking the internal exception
   * CLASS NAME (e.g. {@code "java.lang.NullPointerException: boom"}). {@code
   * AbstractFiscalHandler.userMessage()} now unwraps that wrapper and reports the cause's own
   * message, and runs it through {@code NeoMessageTranslator} so AD_Message keys are resolved.
   * The full exception, class name and stack trace included, is still written to the server log
   * by the same catch block — diagnosability is unchanged, only the browser-facing text is.</p>
   *
   * <p>Still open, and deliberately out of ETP-5027's scope: the response arrives in a completely
   * different JSON shape ({@code {"error":{"message":...,"status":...}}}, from {@link
   * NeoResponse#error}) than every other submit-flow outcome ({@code
   * {"status":"ERROR","errorCode":...}}, from {@code buildFailureJson}/{@code
   * buildSubmissionResultJson}). The frontend (`AeatSubmitFlow.jsx`) has no top-level {@code
   * status} field to branch on for this shape, so it falls through to the generic "connection
   * error" message — safe (no crash, no misleading success), but the user gets no indication this
   * was a server-side crash rather than a real network issue.</p>
   */
  @SuppressWarnings("unchecked")
  @Test
  public void testHandleSubmit_unexpectedRuntimeExceptionFromAeatService_reportsUnwrappedCause()
      throws Exception {
    NeoServlet servlet = mock(NeoServlet.class);
    Fiscal303BoxesHandler h = snapshotStubbed(servlet);
    HttpServletRequest req = requestFor("2026", "T2", "decl-1",
        "{\"testMode\":false,\"presenterNif\":\"B12345678\",\"presenterName\":\"ACME SA\"}");
    HttpServletResponse res = mock(HttpServletResponse.class);
    FiscalDecl decl = matchingDecl("client1", "org1");

    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class, (mockService, ctx) -> {
              when(mockService.hasOrgCertificate(any())).thenReturn(true);
              when(mockService.submitProduction(any())).thenThrow(new NullPointerException("boom"));
            })) {
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);
      when(obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));
      stubFileGeneration(obDal);

      h.handle("submit", "POST", req, res);
    }

    // ETP-5027: the cause's own message, with the FiscalHandlerException wrapper's
    // class-name prefix stripped — no internal type names reach the browser.
    verify(servlet).sendError(eq(res), eq(HttpServletResponse.SC_INTERNAL_SERVER_ERROR),
        argThat(msg -> "boom".equals(msg)));
    // The crash path must not also corrupt persisted state.
    verify(decl, never()).setDeclarationStatus(anyString());
  }

  /**
   * ETP-5027: {@code Fiscal303SubmissionSupport}'s AEAT submission failure branch (site 2) — the
   * documented {@link OBException} catch, distinct from the unexpected-{@code RuntimeException}
   * path exercised just above — must also run {@code e.getMessage()} through
   * {@code NeoMessageTranslator} so a real AEAT-raised {@code @AD_Message_Key@} comes back
   * translated instead of as the literal key.
   */
  @SuppressWarnings("unchecked")
  @Test
  public void testHandleSubmit_aeatOBExceptionCarriesAdMessageKey_returnsTranslatedMessage()
      throws Exception {
    StringWriter capturedBody = new StringWriter();
    HttpServletResponse res = responseCapturing(capturedBody);
    NeoServlet servlet = mock(NeoServlet.class);
    Fiscal303BoxesHandler h = snapshotStubbed(servlet);
    HttpServletRequest req = requestFor("2026", "T2", "decl-1",
        "{\"testMode\":false,\"presenterNif\":\"B12345678\",\"presenterName\":\"ACME SA\"}");
    FiscalDecl decl = matchingDecl("client1", "org1");

    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedStatic<OBMessageUtils> msgMock = mockStatic(OBMessageUtils.class);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class, (mockService, ctx) -> {
              when(mockService.hasOrgCertificate(any())).thenReturn(true);
              when(mockService.submitProduction(any())).thenThrow(new OBException(AD_MESSAGE_KEY));
            })) {
      msgMock.when(() -> OBMessageUtils.parseTranslation(AD_MESSAGE_KEY))
          .thenReturn(TRANSLATED_MESSAGE);
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);
      when(obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));
      stubFileGeneration(obDal);

      h.handle("submit", "POST", req, res);

      JSONObject body = new JSONObject(capturedBody.toString());
      assertEquals("SUBMISSION_FAILED", body.getString("errorCode"));
      assertEquals(TRANSLATED_MESSAGE, body.getJSONArray("errors").getString(0));
    }
    verify(decl, never()).setDeclarationStatus(anyString());
  }

  /**
   * ETP-5027: same AEAT-failure branch (site 2), but without a live OBContext — translation
   * cannot run, so the raw {@code @AD_Message_Key@} text must be returned unchanged rather than
   * throwing or blanking the error out (mirrors {@code NeoMessageTranslator}'s own fallback
   * contract).
   */
  @SuppressWarnings("unchecked")
  @Test
  public void testHandleSubmit_aeatOBExceptionCarriesAdMessageKey_fallsBackWhenNoContext()
      throws Exception {
    StringWriter capturedBody = new StringWriter();
    HttpServletResponse res = responseCapturing(capturedBody);
    NeoServlet servlet = mock(NeoServlet.class);
    Fiscal303BoxesHandler h = snapshotStubbed(servlet);
    HttpServletRequest req = requestFor("2026", "T2", "decl-1",
        "{\"testMode\":false,\"presenterNif\":\"B12345678\",\"presenterName\":\"ACME SA\"}");
    FiscalDecl decl = matchingDecl("client1", "org1");

    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedStatic<OBMessageUtils> msgMock = mockStatic(OBMessageUtils.class);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class, (mockService, ctx) -> {
              when(mockService.hasOrgCertificate(any())).thenReturn(true);
              when(mockService.submitProduction(any())).thenThrow(new OBException(AD_MESSAGE_KEY));
            })) {
      msgMock.when(() -> OBMessageUtils.parseTranslation(AD_MESSAGE_KEY))
          .thenThrow(new NullPointerException("no OBContext"));
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);
      when(obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));
      stubFileGeneration(obDal);

      h.handle("submit", "POST", req, res);

      JSONObject body = new JSONObject(capturedBody.toString());
      assertEquals("SUBMISSION_FAILED", body.getString("errorCode"));
      assertEquals(AD_MESSAGE_KEY, body.getJSONArray("errors").getString(0));
    }
  }

  /**
   * FIXED (Sentinel QA BUG-1, ETP-4456): {@code handleSubmit} now reads {@code
   * decl.getDeclarationStatus()} before ever regenerating the file or touching the AEAT service.
   * A production submission for a declaration already {@code submitted_ack} is rejected outright
   * with {@code errorCode=ALREADY_SUBMITTED} — {@link AEAT303SubmissionService} is never even
   * constructed ({@code mockConstruction}'s {@code constructed()} list stays empty), which proves
   * no stray call could possibly reach the real AEAT endpoint. This blocks the silent
   * double-submission risk (double-click, network retry, second tab); filing a genuine
   * complementaria for an already-submitted declaration remains a separate, manual process,
   * deliberately not implemented by this endpoint (see {@code handleSubmit} javadoc).
   */
  @SuppressWarnings("unchecked")
  @Test
  public void testHandleSubmit_alreadySubmittedDeclaration_blocksResubmission() throws Exception {
    assertHandleSubmitBlocksResubmission("submitted_ack");
  }

  /**
   * ETP-5438 (user decision) — "la presentación telemática debería funcionar igual que los
   * otros casos": the resubmission guard was widened from a {@code submitted_ack}-only check to
   * the full submitted family. These two cover the other two members.
   */
  @SuppressWarnings("unchecked")
  @Test
  public void testHandleSubmit_alreadySubmittedDeclaration_submitted_blocksResubmission()
      throws Exception {
    assertHandleSubmitBlocksResubmission("submitted");
  }

  @SuppressWarnings("unchecked")
  @Test
  public void testHandleSubmit_alreadySubmittedDeclaration_submittedExt_blocksResubmission()
      throws Exception {
    assertHandleSubmitBlocksResubmission("submitted_ext");
  }

  /**
   * Shared body for the three "already submitted -> blocks resubmission" tests above — same
   * assertions {@code testHandleSubmit_alreadySubmittedDeclaration_blocksResubmission} always
   * made, parametrized on {@code declarationStatus} so all three members of {@link
   * FiscalDeclCrudHandler#SUBMITTED_STATUSES} get identical coverage.
   */
  private void assertHandleSubmitBlocksResubmission(String declarationStatus) throws Exception {
    StringWriter capturedBody = new StringWriter();
    HttpServletResponse res = responseCapturing(capturedBody);
    HttpServletRequest req = requestFor("2026", "T2", "decl-1",
        "{\"testMode\":false,\"presenterNif\":\"B12345678\",\"presenterName\":\"ACME SA\"}");
    NeoServlet servlet = mock(NeoServlet.class);
    Fiscal303BoxesHandler h = snapshotStubbed(servlet);
    FiscalDecl decl = matchingDecl("client1", "org1");
    // Declaration was already successfully submitted (via some path) in a prior call.
    when(decl.getDeclarationStatus()).thenReturn(declarationStatus);

    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class)) {
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);

      h.handle("submit", "POST", req, res);

      // The guard fires before Organization lookup, file generation, and — crucially — before
      // `new AEAT303SubmissionService()` itself, so the AEAT service is never even constructed.
      assertTrue("AEAT303SubmissionService must not be constructed for an already-submitted decl",
          serviceMock.constructed().isEmpty());
      verify(res).setStatus(HttpServletResponse.SC_CONFLICT);
      JSONObject body = new JSONObject(capturedBody.toString());
      assertEquals("ERROR", body.getString("status"));
      assertEquals("ALREADY_SUBMITTED", body.getString("errorCode"));
      verify(decl, never()).setDeclarationStatus(anyString());
    }
  }

  /**
   * ETP-5546 — a role whose Tax Report window grant is read-only (or absent) gets 403 for
   * {@code POST /fiscal303/submit}, the single most sensitive write in this handler's scope: it
   * files the declaration with the AEAT. The gate in {@link AbstractFiscalHandler#handle} runs
   * before any of {@code handleSubmit}'s own logic, so denial must short-circuit before the
   * declaration is even looked up — proven the same way
   * {@link #testHandleSubmit_alreadySubmittedDeclaration_blocksResubmission} already proves its
   * own trigger: {@link AEAT303SubmissionService} is never constructed.
   *
   * @covers com.etendoerp.go.schemaforge.AbstractFiscalHandler
   * @covers com.etendoerp.go.schemaforge.Fiscal303BoxesHandler
   */
  @SuppressWarnings("unchecked")
  @Test
  public void testHandleSubmit_deniedAccess_returnsForbiddenWithoutSubmitting() throws Exception {
    NeoServlet servlet = mock(NeoServlet.class);
    HttpServletResponse res = mock(HttpServletResponse.class);
    HttpServletRequest req = requestFor("2026", "T2", "decl-1",
        "{\"testMode\":false,\"presenterNif\":\"B12345678\",\"presenterName\":\"ACME SA\"}");
    Fiscal303BoxesHandler h = snapshotStubbed(servlet);

    accessMock.when(() -> NeoAccessHelper.hasWindowAccess(
        eq(RoleAccessMatrix.TAX_MODELS_PROXY_WINDOW_ID), eq("POST"))).thenReturn(false);

    try (MockedConstruction<AEAT303SubmissionService> serviceMock =
        mockConstruction(AEAT303SubmissionService.class)) {
      h.handle("submit", "POST", req, res);

      assertTrue("AEAT303SubmissionService must not be constructed when access is denied",
          serviceMock.constructed().isEmpty());
    }
    verify(servlet).sendError(eq(res), eq(HttpServletResponse.SC_FORBIDDEN), eq("Access denied"));
    verify(res, never()).setStatus(anyInt());
  }

  /**
   * Companion to the guard above: test-mode (ServValiDos) validations must NEVER be blocked by
   * the already-submitted check, regardless of the declaration's current status. Test-mode never
   * changes declaration status, so re-validating an already-{@code submitted_ack} declaration is
   * harmless and legitimate (e.g. a user re-checking the file before deciding to go to
   * production again for a later period).
   */
  @SuppressWarnings("unchecked")
  @Test
  public void testHandleSubmit_testModeResubmissionOfAlreadySubmittedDeclaration_isAllowed()
      throws Exception {
    StringWriter capturedBody = new StringWriter();
    HttpServletResponse res = responseCapturing(capturedBody);
    HttpServletRequest req = requestFor("2026", "T2", "decl-1", TEST_MODE_BODY);
    NeoServlet servlet = mock(NeoServlet.class);
    Fiscal303BoxesHandler h = snapshotStubbed(servlet);
    FiscalDecl decl = matchingDecl("client1", "org1");
    // Already submitted_ack from a prior PRODUCTION call — must not block a TEST-mode re-check.
    when(decl.getDeclarationStatus()).thenReturn("submitted_ack");

    AEAT303SubmissionResult validationResult = new AEAT303SubmissionResult();
    validationResult.setStatus(AEAT303SubmissionResult.Status.SUCCESS);
    validationResult.setTestMode(true);

    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class,
                (mockService, ctx) -> when(
                    mockService.submitValidation(anyString(), anyString(), anyString(), anyString()))
                    .thenReturn(validationResult))) {
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);
      when(obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));
      stubFileGeneration(obDal);

      h.handle("submit", "POST", req, res);

      verify(serviceMock.constructed().get(0))
          .submitValidation(anyString(), anyString(), anyString(), anyString());
      JSONObject body = new JSONObject(capturedBody.toString());
      assertEquals("TEST_SUCCESS", body.getString("status"));
      // Test mode must never mutate the declaration, resubmission guard or not.
      verify(decl, never()).setDeclarationStatus(anyString());
    }
  }

  /**
   * Coverage gap (Sentinel QA, ETP-4456), not a bug: {@code handleSubmit}'s try/catch around
   * {@code generateElectronicFile} — distinct from the AEAT-call try/catch, and unlike it, this
   * one catches generic {@link Exception}, not just {@link OBException} — had zero test coverage
   * before this. Confirms a mid-generation failure (e.g. malformed accounting data throwing from
   * the reflective {@code OBTL_TaxReport_I} implementation) degrades gracefully: it responds with
   * the same AEAT-shaped JSON contract as every other outcome ({@code errorCode:
   * SUBMISSION_FAILED}), and — critically — is distinguishable from a real AEAT rejection because
   * an actual rejection never sets {@code errorCode} at all. AEAT is never contacted for this
   * failure mode, confirmed via the service mock never receiving a submit call.
   */
  @SuppressWarnings("unchecked")
  @Test
  public void testHandleSubmit_fileGenerationThrows_returnsSubmissionFailedWithoutCallingAeat()
      throws Exception {
    StringWriter capturedBody = new StringWriter();
    HttpServletResponse res = responseCapturing(capturedBody);
    HttpServletRequest req = requestFor("2026", "T2", "decl-1",
        "{\"testMode\":false,\"presenterNif\":\"B12345678\",\"presenterName\":\"ACME SA\"}");
    NeoServlet servlet = mock(NeoServlet.class);
    Fiscal303BoxesHandler h = snapshotStubbed(servlet);
    FiscalDecl decl = matchingDecl("client1", "org1");

    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class, (mockService, ctx) ->
                when(mockService.hasOrgCertificate(any())).thenReturn(true))) {
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);
      when(obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));
      stubFileGeneration(obDal, ThrowingTaxReportGenerator.class);

      h.handle("submit", "POST", req, res);

      JSONObject body = new JSONObject(capturedBody.toString());
      assertEquals("ERROR", body.getString("status"));
      assertEquals("SUBMISSION_FAILED", body.getString("errorCode"));
      // The AEAT service must never have been reached — this failed before submission.
      verify(serviceMock.constructed().get(0), never()).submitProduction(any());
      verify(decl, never()).setDeclarationStatus(anyString());
    }

    verify(res).setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
  }

  /**
   * ETP-5027: {@code Fiscal303SubmissionSupport}'s file-generation failure branch (site 1) must
   * run {@code e.getMessage()} through {@code NeoMessageTranslator} before it reaches the
   * response — a raw {@code @AD_Message_Key@} token must never leak to the browser the way
   * {@code @AEAT303_Bad_Bankruptcy_Statement_Date_Format@} did before this fix.
   */
  @SuppressWarnings("unchecked")
  @Test
  public void testHandleSubmit_fileGenerationThrowsAdMessageKey_returnsTranslatedMessage()
      throws Exception {
    StringWriter capturedBody = new StringWriter();
    HttpServletResponse res = responseCapturing(capturedBody);
    HttpServletRequest req = requestFor("2026", "T2", "decl-1",
        "{\"testMode\":false,\"presenterNif\":\"B12345678\",\"presenterName\":\"ACME SA\"}");
    NeoServlet servlet = mock(NeoServlet.class);
    Fiscal303BoxesHandler h = snapshotStubbed(servlet);
    FiscalDecl decl = matchingDecl("client1", "org1");

    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedStatic<OBMessageUtils> msgMock = mockStatic(OBMessageUtils.class);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class, (mockService, ctx) ->
                when(mockService.hasOrgCertificate(any())).thenReturn(true))) {
      msgMock.when(() -> OBMessageUtils.parseTranslation(AD_MESSAGE_KEY))
          .thenReturn(TRANSLATED_MESSAGE);
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);
      when(obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));
      stubFileGeneration(obDal, KeyThrowingTaxReportGenerator.class);

      h.handle("submit", "POST", req, res);

      JSONObject body = new JSONObject(capturedBody.toString());
      assertEquals("SUBMISSION_FAILED", body.getString("errorCode"));
      assertEquals(TRANSLATED_MESSAGE, body.getJSONArray("errors").getString(0));
    }
  }

  /**
   * ETP-5027: without a live OBContext (translation cannot run — the everyday unit-test
   * situation), the file-generation failure branch must degrade to the raw message unchanged
   * rather than throwing or blanking the error out.
   */
  @SuppressWarnings("unchecked")
  @Test
  public void testHandleSubmit_fileGenerationThrowsAdMessageKey_fallsBackWhenNoContext()
      throws Exception {
    StringWriter capturedBody = new StringWriter();
    HttpServletResponse res = responseCapturing(capturedBody);
    HttpServletRequest req = requestFor("2026", "T2", "decl-1",
        "{\"testMode\":false,\"presenterNif\":\"B12345678\",\"presenterName\":\"ACME SA\"}");
    NeoServlet servlet = mock(NeoServlet.class);
    Fiscal303BoxesHandler h = snapshotStubbed(servlet);
    FiscalDecl decl = matchingDecl("client1", "org1");

    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedStatic<OBMessageUtils> msgMock = mockStatic(OBMessageUtils.class);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class, (mockService, ctx) ->
                when(mockService.hasOrgCertificate(any())).thenReturn(true))) {
      msgMock.when(() -> OBMessageUtils.parseTranslation(AD_MESSAGE_KEY))
          .thenThrow(new NullPointerException("no OBContext"));
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);
      when(obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));
      stubFileGeneration(obDal, KeyThrowingTaxReportGenerator.class);

      h.handle("submit", "POST", req, res);

      JSONObject body = new JSONObject(capturedBody.toString());
      assertEquals("SUBMISSION_FAILED", body.getString("errorCode"));
      assertEquals(AD_MESSAGE_KEY, body.getJSONArray("errors").getString(0));
    }
  }

  // ── handleSubmit — Justificante attachment behavior (test-mode attach follow-up, ETP-4456) ──
  //
  // Covers the gating change in handleSubmit: `result.isSuccessful()` now branches on `testMode`
  // to call either `attachTestJustificante` (test mode: attaches a "TEST-" prefixed PDF, never
  // touches `decl`) or the pre-existing `persistSuccessfulSubmission` (production: attaches the
  // real justificante AND mutates `decl`). `NeoAttachmentsHelper` is mocked statically so
  // `attachJustificante`'s tab-resolution + `AttachImplementationManager.upload(...)` call can be
  // observed instead of silently no-op'ing (as it does, best-effort, in the tests above that
  // don't mock it).

  @SuppressWarnings("unchecked")
  @Test
  public void testHandleSubmit_testModeSuccessWithPdf_attachesTestPrefixedJustificante()
      throws Exception {
    HttpServletResponse res = responseCapturing(new StringWriter());
    HttpServletRequest req = requestFor("2026", "T2", "decl-1", TEST_MODE_BODY);
    Fiscal303BoxesHandler h = snapshotStubbed(mock(NeoServlet.class));
    FiscalDecl decl = matchingDecl("client1", "org1");

    AEAT303SubmissionResult validationResult = new AEAT303SubmissionResult();
    validationResult.setStatus(AEAT303SubmissionResult.Status.SUCCESS);
    validationResult.setTestMode(true);
    validationResult.setPdfContent("draft-pdf".getBytes());

    AttachImplementationManager aim = NeoAttachmentTestFixtures.mockStorageManager();
    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedStatic<NeoAttachmentsHelper> attachMock = mockAttachInfra(aim);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class,
                (mockService, ctx) -> when(
                    mockService.submitValidation(anyString(), anyString(), anyString(), anyString()))
                    .thenReturn(validationResult))) {
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);
      when(obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));
      stubFileGeneration(obDal);

      h.handle("submit", "POST", req, res);

      ArgumentCaptor<File> fileCaptor = ArgumentCaptor.forClass(File.class);
      verify(aim).upload(any(), eq("tab-1"), any(), any(), fileCaptor.capture());
      String uploadedName = fileCaptor.getValue().getName();
      assertTrue("expected a TEST- prefixed filename, got: " + uploadedName,
          uploadedName.startsWith("TEST-justificante-303-"));
      assertTrue(uploadedName.endsWith(".pdf"));
    }
  }

  @SuppressWarnings("unchecked")
  @Test
  public void testHandleSubmit_testModeSuccessWithPdf_neverMutatesOrSavesDeclaration()
      throws Exception {
    HttpServletResponse res = responseCapturing(new StringWriter());
    HttpServletRequest req = requestFor("2026", "T2", "decl-1", TEST_MODE_BODY);
    Fiscal303BoxesHandler h = snapshotStubbed(mock(NeoServlet.class));
    FiscalDecl decl = matchingDecl("client1", "org1");

    AEAT303SubmissionResult validationResult = new AEAT303SubmissionResult();
    validationResult.setStatus(AEAT303SubmissionResult.Status.SUCCESS);
    validationResult.setTestMode(true);
    validationResult.setPdfContent("draft-pdf".getBytes());

    AttachImplementationManager aim = NeoAttachmentTestFixtures.mockStorageManager();
    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedStatic<NeoAttachmentsHelper> attachMock = mockAttachInfra(aim);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class,
                (mockService, ctx) -> when(
                    mockService.submitValidation(anyString(), anyString(), anyString(), anyString()))
                    .thenReturn(validationResult))) {
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);
      when(obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));
      stubFileGeneration(obDal);

      h.handle("submit", "POST", req, res);

      verify(decl, never()).setDeclarationStatus(anyString());
      verify(decl, never()).setDeclarationFileName(anyString());
      verify(decl, never()).setFileExternal(any(Boolean.class));
      // ETP-4755: test mode must never set submissionMethod either — only a real production
      // success does (persistSuccessfulSubmission).
      verify(decl, never()).setSubmissionMethod(anyString());
      verify(obDal, never()).save(decl);
    }
  }

  @SuppressWarnings("unchecked")
  @Test
  public void testHandleSubmit_testModeSuccessWithNullPdf_neverAttempsToAttach() throws Exception {
    HttpServletResponse res = responseCapturing(new StringWriter());
    HttpServletRequest req = requestFor("2026", "T2", "decl-1", TEST_MODE_BODY);
    Fiscal303BoxesHandler h = snapshotStubbed(mock(NeoServlet.class));
    FiscalDecl decl = matchingDecl("client1", "org1");

    AEAT303SubmissionResult validationResult = new AEAT303SubmissionResult();
    validationResult.setStatus(AEAT303SubmissionResult.Status.SUCCESS);
    validationResult.setTestMode(true);
    // No PDF content — the attach path must not even be attempted.

    AttachImplementationManager aim = NeoAttachmentTestFixtures.mockStorageManager();
    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedStatic<NeoAttachmentsHelper> attachMock = mockAttachInfra(aim);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class,
                (mockService, ctx) -> when(
                    mockService.submitValidation(anyString(), anyString(), anyString(), anyString()))
                    .thenReturn(validationResult))) {
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);
      when(obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));
      stubFileGeneration(obDal);

      h.handle("submit", "POST", req, res);

      attachMock.verify(NeoAttachmentsHelper::getAttachManager, never());
      verify(aim, never()).upload(any(), anyString(), any(), any(), any());
    }
  }

  @SuppressWarnings("unchecked")
  @Test
  public void testHandleSubmit_productionSuccessWithPdf_attachesNonTestPrefixedJustificante()
      throws Exception {
    HttpServletResponse res = responseCapturing(new StringWriter());
    HttpServletRequest req = requestFor("2026", "T2", "decl-1",
        "{\"testMode\":false,\"presenterNif\":\"B12345678\",\"presenterName\":\"ACME SA\"}");
    Fiscal303BoxesHandler h = snapshotStubbed(mock(NeoServlet.class));
    FiscalDecl decl = matchingDecl("client1", "org1");

    AEAT303SubmissionResult prodResult = new AEAT303SubmissionResult();
    prodResult.setStatus(AEAT303SubmissionResult.Status.SUCCESS);
    prodResult.setTestMode(false);
    prodResult.setCsv("CSV999");
    prodResult.setPdfContent("real-pdf".getBytes());

    AttachImplementationManager aim = NeoAttachmentTestFixtures.mockStorageManager();
    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedStatic<NeoAttachmentsHelper> attachMock = mockAttachInfra(aim);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class, (mockService, ctx) -> {
              when(mockService.hasOrgCertificate(any())).thenReturn(true);
              when(mockService.submitProduction(any())).thenReturn(prodResult);
            })) {
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);
      when(obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));
      stubFileGeneration(obDal);

      h.handle("submit", "POST", req, res);

      verify(decl).setDeclarationStatus("submitted_ack");
      verify(decl).setFileExternal(false);
      // ETP-4755: paired assertion — this production success also sets submissionMethod.
      verify(decl).setSubmissionMethod("aeat_telematic");
      verify(obDal).save(decl);

      ArgumentCaptor<File> fileCaptor = ArgumentCaptor.forClass(File.class);
      verify(aim).upload(any(), eq("tab-1"), any(), any(), fileCaptor.capture());
      String uploadedName = fileCaptor.getValue().getName();
      assertFalse("production filename must never carry the TEST- marker: " + uploadedName,
          uploadedName.startsWith("TEST-"));
      assertTrue(uploadedName.startsWith("justificante-303-"));
    }
  }

  @SuppressWarnings("unchecked")
  @Test
  public void testHandleSubmit_testModeAeatError_neverAttachesOrMutatesDeclaration()
      throws Exception {
    HttpServletResponse res = responseCapturing(new StringWriter());
    HttpServletRequest req = requestFor("2026", "T2", "decl-1", TEST_MODE_BODY);
    Fiscal303BoxesHandler h = snapshotStubbed(mock(NeoServlet.class));
    FiscalDecl decl = matchingDecl("client1", "org1");

    AEAT303SubmissionResult errorResult = new AEAT303SubmissionResult();
    errorResult.setStatus(AEAT303SubmissionResult.Status.ERROR);
    errorResult.setTestMode(true);
    errorResult.addError("E0100803 - some AEAT cause");

    AttachImplementationManager aim = NeoAttachmentTestFixtures.mockStorageManager();
    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedStatic<NeoAttachmentsHelper> attachMock = mockAttachInfra(aim);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class,
                (mockService, ctx) -> when(
                    mockService.submitValidation(anyString(), anyString(), anyString(), anyString()))
                    .thenReturn(errorResult))) {
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);
      when(obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));
      stubFileGeneration(obDal);

      h.handle("submit", "POST", req, res);

      attachMock.verify(NeoAttachmentsHelper::getAttachManager, never());
      verify(decl, never()).setDeclarationStatus(anyString());
      verify(obDal, never()).save(decl);
    }
  }

  @SuppressWarnings("unchecked")
  @Test
  public void testHandleSubmit_productionAeatError_neverAttachesOrMutatesDeclaration()
      throws Exception {
    HttpServletResponse res = responseCapturing(new StringWriter());
    HttpServletRequest req = requestFor("2026", "T2", "decl-1",
        "{\"testMode\":false,\"presenterNif\":\"B12345678\",\"presenterName\":\"ACME SA\"}");
    Fiscal303BoxesHandler h = snapshotStubbed(mock(NeoServlet.class));
    FiscalDecl decl = matchingDecl("client1", "org1");

    AEAT303SubmissionResult errorResult = new AEAT303SubmissionResult();
    errorResult.setStatus(AEAT303SubmissionResult.Status.ERROR);
    errorResult.setTestMode(false);
    errorResult.addError("E0100803 - Razon social del Declarante");

    AttachImplementationManager aim = NeoAttachmentTestFixtures.mockStorageManager();
    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedStatic<NeoAttachmentsHelper> attachMock = mockAttachInfra(aim);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class, (mockService, ctx) -> {
              when(mockService.hasOrgCertificate(any())).thenReturn(true);
              when(mockService.submitProduction(any())).thenReturn(errorResult);
            })) {
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);
      when(obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));
      stubFileGeneration(obDal);

      h.handle("submit", "POST", req, res);

      attachMock.verify(NeoAttachmentsHelper::getAttachManager, never());
      verify(decl, never()).setDeclarationStatus(anyString());
      verify(obDal, never()).save(decl);
    }
  }

  // ── AEAT incidents persistence (ETP-4456) ──────────────────────────────────────────────
  //
  // handleSubmit must persist result.getErrors() into ETGO_Fiscal_Decl_Incident on EVERY
  // attempt — test mode and production, success or failure — via
  // AbstractFiscalHandler#replaceIncidents -> FiscalDeclCrudHandler#replaceIncidents. These
  // tests stub the OBQuery/OBProvider plumbing that method uses so its side effects (delete
  // existing rows, insert one per error) are directly observable.

  @SuppressWarnings("unchecked")
  @Test
  public void testHandleSubmit_testModeAeatError_persistsIncidents() throws Exception {
    HttpServletResponse res = responseCapturing(new StringWriter());
    HttpServletRequest req = requestFor("2026", "T2", "decl-1", TEST_MODE_BODY);
    Fiscal303BoxesHandler h = snapshotStubbed(mock(NeoServlet.class));
    FiscalDecl decl = matchingDecl("client1", "org1");
    when(decl.getId()).thenReturn("decl-1");

    AEAT303SubmissionResult errorResult = new AEAT303SubmissionResult();
    errorResult.setStatus(AEAT303SubmissionResult.Status.ERROR);
    errorResult.setTestMode(true);
    errorResult.addError("35068 - El resultado a ingresar es distinto de cero.");
    errorResult.addError("E010124 - Para periodo mensual de 01 a 11.");

    BaseOBObject staleInc = mock(BaseOBObject.class);
    BaseOBObject newInc = mock(BaseOBObject.class);

    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedStatic<OBProvider> providerMock = mockStatic(OBProvider.class);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class,
                (mockService, ctx) -> when(
                    mockService.submitValidation(anyString(), anyString(), anyString(), anyString()))
                    .thenReturn(errorResult))) {
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);
      when(obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));
      stubFileGeneration(obDal);

      OBQuery<BaseOBObject> incQuery = mock(OBQuery.class);
      when(obDal.createQuery(eq(FiscalDeclCrudHandler.ENTITY_FISCAL_DECL_INCIDENT), anyString())).thenReturn(incQuery);
      when(incQuery.list()).thenReturn(Collections.singletonList(staleInc));
      OBProvider provider = mock(OBProvider.class);
      providerMock.when(OBProvider::getInstance).thenReturn(provider);
      when(provider.get(FiscalDeclCrudHandler.ENTITY_FISCAL_DECL_INCIDENT)).thenReturn(newInc);

      h.handle("submit", "POST", req, res);

      // Existing (prior-attempt) row deleted, one new row inserted per AEAT error.
      verify(obDal).remove(staleInc);
      verify(obDal, times(2)).save(newInc);
      verify(newInc).set("code", "35068");
      verify(newInc).set("message", "El resultado a ingresar es distinto de cero.");
      verify(newInc).set("code", "E010124");
      verify(newInc).set("message", "Para periodo mensual de 01 a 11.");
    }
  }

  @SuppressWarnings("unchecked")
  @Test
  public void testHandleSubmit_testModeSuccess_clearsIncidentsWithNoInsert() throws Exception {
    HttpServletResponse res = responseCapturing(new StringWriter());
    HttpServletRequest req = requestFor("2026", "T2", "decl-1", TEST_MODE_BODY);
    Fiscal303BoxesHandler h = snapshotStubbed(mock(NeoServlet.class));
    FiscalDecl decl = matchingDecl("client1", "org1");
    when(decl.getId()).thenReturn("decl-1");

    AEAT303SubmissionResult successResult = new AEAT303SubmissionResult();
    successResult.setStatus(AEAT303SubmissionResult.Status.SUCCESS);
    successResult.setTestMode(true);
    // No errors added — the success case.

    BaseOBObject staleIncFromPriorFailedAttempt = mock(BaseOBObject.class);

    AttachImplementationManager aim = NeoAttachmentTestFixtures.mockStorageManager();
    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedStatic<NeoAttachmentsHelper> attachMock = mockAttachInfra(aim);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class,
                (mockService, ctx) -> when(
                    mockService.submitValidation(anyString(), anyString(), anyString(), anyString()))
                    .thenReturn(successResult))) {
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);
      when(obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));
      stubFileGeneration(obDal);

      OBQuery<BaseOBObject> incQuery = mock(OBQuery.class);
      when(obDal.createQuery(eq(FiscalDeclCrudHandler.ENTITY_FISCAL_DECL_INCIDENT), anyString())).thenReturn(incQuery);
      // Simulates a row left over from a previous FAILED attempt — must be deleted even though
      // this attempt succeeds, so the tab ends up empty rather than showing stale errors.
      when(incQuery.list()).thenReturn(Collections.singletonList(staleIncFromPriorFailedAttempt));

      h.handle("submit", "POST", req, res);

      verify(obDal).remove(staleIncFromPriorFailedAttempt);
      // Empty errors list -> delete only, nothing (re)inserted.
      verify(obDal, never()).save(argThat(o -> o != decl && o != null && o != staleIncFromPriorFailedAttempt));
    }
  }

  /**
   * MEDIUM bug closed (Sentinel finding, ETP-4456): every incidents-persistence test above this
   * point uses {@code testMode:true}. Both existing production-mode tests
   * ({@code testHandleSubmit_productionHappyPath_updatesDeclarationStatus} /
   * {@code testHandleSubmit_productionAeatError_doesNotMutateDeclaration}) never stub the
   * incidents-persistence DAL calls ({@code OBProvider}/the incidents {@code OBQuery}), so an NPE
   * inside {@code persistIncidentsBestEffort} for a production call is silently swallowed by its
   * best-effort {@code catch} — those tests would pass identically whether or not production-mode
   * incident persistence actually works. This test properly stubs the incidents plumbing (mirroring
   * {@link #testHandleSubmit_testModeAeatError_persistsIncidents}) for a PRODUCTION submission that
   * gets an AEAT rejection with both errors and warnings, and verifies — via explicit mock
   * verification, not a vacuous assertion — that both are actually persisted with the correct
   * severities. Closes the coverage gap for real.
   */
  @SuppressWarnings("unchecked")
  @Test
  public void testHandleSubmit_productionAeatErrorAndWarning_persistsBothSeverities()
      throws Exception {
    HttpServletResponse res = responseCapturing(new StringWriter());
    HttpServletRequest req = requestFor("2026", "T2", "decl-1",
        "{\"testMode\":false,\"presenterNif\":\"B12345678\",\"presenterName\":\"ACME SA\"}");
    Fiscal303BoxesHandler h = snapshotStubbed(mock(NeoServlet.class));
    FiscalDecl decl = matchingDecl("client1", "org1");
    when(decl.getId()).thenReturn("decl-1");

    AEAT303SubmissionResult mixedResult = new AEAT303SubmissionResult();
    mixedResult.setStatus(AEAT303SubmissionResult.Status.ERROR);
    mixedResult.setTestMode(false);
    mixedResult.addError("E0100803 - Razon social del Declarante.");
    mixedResult.addWarning("A001 - Aviso informativo AEAT.");

    BaseOBObject staleInc = mock(BaseOBObject.class);
    BaseOBObject newInc = mock(BaseOBObject.class);

    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedStatic<OBProvider> providerMock = mockStatic(OBProvider.class);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class, (mockService, ctx) -> {
              when(mockService.hasOrgCertificate(any())).thenReturn(true);
              when(mockService.submitProduction(any())).thenReturn(mixedResult);
            })) {
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);
      when(obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));
      stubFileGeneration(obDal);

      OBQuery<BaseOBObject> incQuery = mock(OBQuery.class);
      when(obDal.createQuery(eq(FiscalDeclCrudHandler.ENTITY_FISCAL_DECL_INCIDENT), anyString()))
          .thenReturn(incQuery);
      // Simulates a row left over from a prior attempt — must be deleted regardless of mode.
      when(incQuery.list()).thenReturn(Collections.singletonList(staleInc));
      OBProvider provider = mock(OBProvider.class);
      providerMock.when(OBProvider::getInstance).thenReturn(provider);
      when(provider.get(FiscalDeclCrudHandler.ENTITY_FISCAL_DECL_INCIDENT)).thenReturn(newInc);

      h.handle("submit", "POST", req, res);

      verify(obDal).remove(staleInc);
      verify(obDal, times(2)).save(newInc);
      verify(newInc).set(FiscalDeclCrudHandler.PROPERTY_INCIDENT_CODE, "E0100803");
      verify(newInc).set(FiscalDeclCrudHandler.PROPERTY_INCIDENT_MESSAGE,
          "Razon social del Declarante.");
      verify(newInc).set(FiscalDeclCrudHandler.PROPERTY_INCIDENT_SEVERITY,
          FiscalDeclCrudHandler.SEVERITY_BLOCK);
      verify(newInc).set(FiscalDeclCrudHandler.PROPERTY_INCIDENT_CODE, "A001");
      verify(newInc).set(FiscalDeclCrudHandler.PROPERTY_INCIDENT_MESSAGE,
          "Aviso informativo AEAT.");
      verify(newInc).set(FiscalDeclCrudHandler.PROPERTY_INCIDENT_SEVERITY,
          FiscalDeclCrudHandler.SEVERITY_WARN);
      // A failed production submission must never mutate the declaration itself.
      verify(decl, never()).setDeclarationStatus(anyString());
    }
  }

  /**
   * A submission whose AEAT response carries BOTH errors and warnings (e.g. a validation attempt
   * that is rejected but also returns informational avisos) must persist both groups, tagged with
   * the correct severity — {@code result.getErrors()} as {@code block}, {@code
   * result.getWarnings()} as {@code warn}. End-to-end via {@code handle("submit", ...)}, matching
   * {@link #testHandleSubmit_testModeAeatError_persistsIncidents} but exercising the previously
   * discarded warnings channel.
   */
  @SuppressWarnings("unchecked")
  @Test
  public void testHandleSubmit_testModeAeatErrorAndWarning_persistsBothSeverities() throws Exception {
    HttpServletResponse res = responseCapturing(new StringWriter());
    HttpServletRequest req = requestFor("2026", "T2", "decl-1", TEST_MODE_BODY);
    Fiscal303BoxesHandler h = snapshotStubbed(mock(NeoServlet.class));
    FiscalDecl decl = matchingDecl("client1", "org1");
    when(decl.getId()).thenReturn("decl-1");

    AEAT303SubmissionResult mixedResult = new AEAT303SubmissionResult();
    mixedResult.setStatus(AEAT303SubmissionResult.Status.ERROR);
    mixedResult.setTestMode(true);
    mixedResult.addError("35068 - El resultado a ingresar es distinto de cero.");
    mixedResult.addWarning("A001 - Aviso informativo AEAT.");

    BaseOBObject newInc = mock(BaseOBObject.class);

    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedStatic<OBProvider> providerMock = mockStatic(OBProvider.class);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class,
                (mockService, ctx) -> when(
                    mockService.submitValidation(anyString(), anyString(), anyString(), anyString()))
                    .thenReturn(mixedResult))) {
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);
      when(obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));
      stubFileGeneration(obDal);

      OBQuery<BaseOBObject> incQuery = mock(OBQuery.class);
      when(obDal.createQuery(eq(FiscalDeclCrudHandler.ENTITY_FISCAL_DECL_INCIDENT), anyString())).thenReturn(incQuery);
      when(incQuery.list()).thenReturn(Collections.emptyList());
      OBProvider provider = mock(OBProvider.class);
      providerMock.when(OBProvider::getInstance).thenReturn(provider);
      when(provider.get(FiscalDeclCrudHandler.ENTITY_FISCAL_DECL_INCIDENT)).thenReturn(newInc);

      h.handle("submit", "POST", req, res);

      verify(obDal, times(2)).save(newInc);
      verify(newInc).set("code", "35068");
      verify(newInc).set(FiscalDeclCrudHandler.PROPERTY_INCIDENT_SEVERITY,
          FiscalDeclCrudHandler.SEVERITY_BLOCK);
      verify(newInc).set("code", "A001");
      verify(newInc).set("message", "Aviso informativo AEAT.");
      verify(newInc).set(FiscalDeclCrudHandler.PROPERTY_INCIDENT_SEVERITY,
          FiscalDeclCrudHandler.SEVERITY_WARN);
    }
  }

  /**
   * A subsequent successful attempt (no errors, no warnings) after a prior mixed attempt must
   * clear BOTH severities — not just the blocking ones. Regression guard for a partial-clear bug
   * (e.g. only deleting {@code block} rows and leaving stale {@code warn} rows behind).
   */
  @SuppressWarnings("unchecked")
  @Test
  public void testHandleSubmit_successAfterMixedAttempt_clearsBothSeverities() throws Exception {
    HttpServletResponse res = responseCapturing(new StringWriter());
    HttpServletRequest req = requestFor("2026", "T2", "decl-1", TEST_MODE_BODY);
    Fiscal303BoxesHandler h = snapshotStubbed(mock(NeoServlet.class));
    FiscalDecl decl = matchingDecl("client1", "org1");
    when(decl.getId()).thenReturn("decl-1");

    AEAT303SubmissionResult successResult = new AEAT303SubmissionResult();
    successResult.setStatus(AEAT303SubmissionResult.Status.SUCCESS);
    successResult.setTestMode(true);
    // No errors, no warnings added — the clean success case.

    BaseOBObject staleBlockInc = mock(BaseOBObject.class);
    BaseOBObject staleWarnInc = mock(BaseOBObject.class);

    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class,
                (mockService, ctx) -> when(
                    mockService.submitValidation(anyString(), anyString(), anyString(), anyString()))
                    .thenReturn(successResult))) {
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);
      when(obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));
      stubFileGeneration(obDal);

      OBQuery<BaseOBObject> incQuery = mock(OBQuery.class);
      when(obDal.createQuery(eq(FiscalDeclCrudHandler.ENTITY_FISCAL_DECL_INCIDENT), anyString())).thenReturn(incQuery);
      // Simulates rows of BOTH severities left over from the prior mixed attempt.
      when(incQuery.list()).thenReturn(Arrays.asList(staleBlockInc, staleWarnInc));

      h.handle("submit", "POST", req, res);

      verify(obDal).remove(staleBlockInc);
      verify(obDal).remove(staleWarnInc);
      verify(obDal, never()).save(argThat(o -> o != decl && o != null
          && o != staleBlockInc && o != staleWarnInc));
    }
  }

  // ── Transaction atomicity — single consolidated commit (ETP-4456) ─────────────────────────
  //
  // Before this fix, a successful submission could trigger up to 3 independent
  // commitAndClose() calls: one inside persistIncidentsBestEffort (via the committing
  // FiscalDeclCrudHandler#replaceIncidents), one inside persistSuccessfulSubmission, and one
  // inside attachJustificante. A process death between any two of those could leave a reachable
  // partial state (e.g. incidents persisted but the declaration status/attachment not updated).
  // The fix routes everything through the no-commit variants and a single, final
  // commitSubmissionBestEffort(declId) call. These two tests exercise a FULL success path —
  // incidents write (with a warning, so insertIncidents actually runs) + the status/attachment
  // write + the PDF attach — for both production and test mode, and assert commitAndClose() is
  // invoked exactly ONCE for the whole call, not 2-3 times.

  @SuppressWarnings("unchecked")
  @Test
  public void testHandleSubmit_productionFullSuccessPath_commitsExactlyOnce() throws Exception {
    HttpServletResponse res = responseCapturing(new StringWriter());
    HttpServletRequest req = requestFor("2026", "T2", "decl-1",
        "{\"testMode\":false,\"presenterNif\":\"B12345678\",\"presenterName\":\"ACME SA\"}");
    Fiscal303BoxesHandler h = snapshotStubbed(mock(NeoServlet.class));
    FiscalDecl decl = matchingDecl("client1", "org1");
    when(decl.getId()).thenReturn("decl-1");

    AEAT303SubmissionResult prodResult = new AEAT303SubmissionResult();
    prodResult.setStatus(AEAT303SubmissionResult.Status.SUCCESS);
    prodResult.setTestMode(false);
    prodResult.setCsv("CSV999");
    prodResult.setPdfContent("real-pdf".getBytes());
    // A success can still carry AEAT warnings (avisos) — exercises insertIncidents for real
    // rather than the "empty lists, delete-only" branch.
    prodResult.addWarning("A001 - Aviso informativo AEAT.");

    BaseOBObject newInc = mock(BaseOBObject.class);
    AttachImplementationManager aim = NeoAttachmentTestFixtures.mockStorageManager();
    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedStatic<OBProvider> providerMock = mockStatic(OBProvider.class);
        MockedStatic<NeoAttachmentsHelper> attachMock = mockAttachInfra(aim);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class, (mockService, ctx) -> {
              when(mockService.hasOrgCertificate(any())).thenReturn(true);
              when(mockService.submitProduction(any())).thenReturn(prodResult);
            })) {
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);
      when(obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));
      stubFileGeneration(obDal);

      OBQuery<BaseOBObject> incQuery = mock(OBQuery.class);
      when(obDal.createQuery(eq(FiscalDeclCrudHandler.ENTITY_FISCAL_DECL_INCIDENT), anyString()))
          .thenReturn(incQuery);
      when(incQuery.list()).thenReturn(Collections.emptyList());
      OBProvider provider = mock(OBProvider.class);
      providerMock.when(OBProvider::getInstance).thenReturn(provider);
      when(provider.get(FiscalDeclCrudHandler.ENTITY_FISCAL_DECL_INCIDENT)).thenReturn(newInc);

      h.handle("submit", "POST", req, res);

      // All three write paths actually ran...
      verify(decl).setDeclarationStatus("submitted_ack");
      // ETP-4755: paired assertion — the consolidated production success path also sets
      // submissionMethod, part of the same single commit as everything else here.
      verify(decl).setSubmissionMethod("aeat_telematic");
      verify(obDal).save(decl);
      verify(aim).upload(any(), eq("tab-1"), any(), any(), any(File.class));
      verify(newInc).set(FiscalDeclCrudHandler.PROPERTY_INCIDENT_SEVERITY,
          FiscalDeclCrudHandler.SEVERITY_WARN);
      // ...but they all share ONE consolidated commit, not one each.
      verify(obDal, times(1)).commitAndClose();
    }
  }

  @SuppressWarnings("unchecked")
  @Test
  public void testHandleSubmit_testModeFullSuccessPath_commitsExactlyOnce() throws Exception {
    HttpServletResponse res = responseCapturing(new StringWriter());
    HttpServletRequest req = requestFor("2026", "T2", "decl-1", TEST_MODE_BODY);
    Fiscal303BoxesHandler h = snapshotStubbed(mock(NeoServlet.class));
    FiscalDecl decl = matchingDecl("client1", "org1");
    when(decl.getId()).thenReturn("decl-1");

    AEAT303SubmissionResult validationResult = new AEAT303SubmissionResult();
    validationResult.setStatus(AEAT303SubmissionResult.Status.SUCCESS);
    validationResult.setTestMode(true);
    validationResult.setPdfContent("draft-pdf".getBytes());
    validationResult.addWarning("A001 - Aviso informativo AEAT.");

    BaseOBObject newInc = mock(BaseOBObject.class);
    AttachImplementationManager aim = NeoAttachmentTestFixtures.mockStorageManager();
    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedStatic<OBProvider> providerMock = mockStatic(OBProvider.class);
        MockedStatic<NeoAttachmentsHelper> attachMock = mockAttachInfra(aim);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class,
                (mockService, ctx) -> when(
                    mockService.submitValidation(anyString(), anyString(), anyString(), anyString()))
                    .thenReturn(validationResult))) {
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);
      when(obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));
      stubFileGeneration(obDal);

      OBQuery<BaseOBObject> incQuery = mock(OBQuery.class);
      when(obDal.createQuery(eq(FiscalDeclCrudHandler.ENTITY_FISCAL_DECL_INCIDENT), anyString()))
          .thenReturn(incQuery);
      when(incQuery.list()).thenReturn(Collections.emptyList());
      OBProvider provider = mock(OBProvider.class);
      providerMock.when(OBProvider::getInstance).thenReturn(provider);
      when(provider.get(FiscalDeclCrudHandler.ENTITY_FISCAL_DECL_INCIDENT)).thenReturn(newInc);

      h.handle("submit", "POST", req, res);

      // Attach + incidents write ran, declaration itself stays untouched (test mode)...
      ArgumentCaptor<File> fileCaptor = ArgumentCaptor.forClass(File.class);
      verify(aim).upload(any(), eq("tab-1"), any(), any(), fileCaptor.capture());
      assertTrue(fileCaptor.getValue().getName().startsWith("TEST-justificante-303-"));
      verify(decl, never()).setDeclarationStatus(anyString());
      // ETP-4755: test mode never sets submissionMethod, even on the full success path.
      verify(decl, never()).setSubmissionMethod(anyString());
      verify(newInc).set(FiscalDeclCrudHandler.PROPERTY_INCIDENT_SEVERITY,
          FiscalDeclCrudHandler.SEVERITY_WARN);
      // ...but everything still shares ONE consolidated commit.
      verify(obDal, times(1)).commitAndClose();
    }
  }

  // ── generateElectronicFile — AEAT request param forwarding (bug fix, ETP-4456) ─────────────
  //
  // Regression coverage for the bug where Fiscal303BoxesHandler built inputParams from only
  // three hardcoded keys, silently dropping every AEAT-protocol param the frontend sends
  // (IBAN, BIC, Special_Compensations, ...). For declaration types D/G/I/V/U/X, AEAT303Report2014
  // hard-requires IBAN downstream and throws when it is missing — the exact error the user hit
  // submitting a tipo=U (domiciliación) declaration.

  @SuppressWarnings("unchecked")
  @Test
  public void testHandleSubmit_forwardsIbanFromRequestParams() throws Exception {
    RecordingTaxReportGenerator.lastInputParams = null;
    HttpServletResponse res = responseCapturing(new StringWriter());
    Map<String, String[]> extraParams = new HashMap<>();
    extraParams.put("IBAN", new String[]{"ES1234567890123456789012"});
    HttpServletRequest req = requestFor("2026", "T2", "decl-1", TEST_MODE_BODY, extraParams);
    when(req.getParameter("tipo")).thenReturn("U");
    Fiscal303BoxesHandler h = snapshotStubbed(mock(NeoServlet.class));
    FiscalDecl decl = matchingDecl("client1", "org1");

    AEAT303SubmissionResult validationResult = new AEAT303SubmissionResult();
    validationResult.setStatus(AEAT303SubmissionResult.Status.SUCCESS);
    validationResult.setTestMode(true);

    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class,
                (mockService, ctx) -> when(
                    mockService.submitValidation(anyString(), anyString(), anyString(), anyString()))
                    .thenReturn(validationResult))) {
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);
      when(obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));
      stubFileGeneration(obDal, RecordingTaxReportGenerator.class);

      h.handle("submit", "POST", req, res);
    }

    assertEquals("ES1234567890123456789012", RecordingTaxReportGenerator.lastInputParams.get("IBAN"));
  }

  // ── box [112] 303FUEL_ADVANCE_PAYMENT (ETP-5716): 2026 design on, monthly 02-12, unsigned ───

  /** Runs a test-mode submit with the given extra AEAT params; returns the captured body. */
  @SuppressWarnings("unchecked")
  private static String submitWithParams(String year, String period,
      Map<String, String[]> extraParams, HttpServletResponse res, StringWriter body)
      throws Exception {
    HttpServletRequest req = requestFor(year, period, "decl-1", TEST_MODE_BODY, extraParams);
    Fiscal303BoxesHandler h = snapshotStubbed(mock(NeoServlet.class));
    FiscalDecl decl = matchingDecl("client1", "org1");

    AEAT303SubmissionResult validationResult = new AEAT303SubmissionResult();
    validationResult.setStatus(AEAT303SubmissionResult.Status.SUCCESS);
    validationResult.setTestMode(true);

    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class,
                (mockService, ctx) -> when(
                    mockService.submitValidation(anyString(), anyString(), anyString(), anyString()))
                    .thenReturn(validationResult))) {
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);
      when(obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));
      stubFileGeneration(obDal, RecordingTaxReportGenerator.class);

      h.handle("submit", "POST", req, res);
    }
    return body.toString();
  }

  @Test
  public void testHandleSubmit_forwardsBox112NormalisedFrom2026() throws Exception {
    RecordingTaxReportGenerator.lastInputParams = null;
    StringWriter body = new StringWriter();
    Map<String, String[]> extraParams = new HashMap<>();
    extraParams.put(Fiscal303SubmissionSupport.FUEL_ADVANCE_PAYMENT, new String[]{"123,45"});

    submitWithParams("2026", "02", extraParams, responseCapturing(body), body);

    assertEquals("123.45", RecordingTaxReportGenerator.lastInputParams
        .get(Fiscal303SubmissionSupport.FUEL_ADVANCE_PAYMENT));
  }

  @Test
  public void testHandleSubmit_negativeBox112Is400InvalidBoxInput() throws Exception {
    RecordingTaxReportGenerator.lastInputParams = null;
    StringWriter body = new StringWriter();
    HttpServletResponse res = responseCapturing(body);
    Map<String, String[]> extraParams = new HashMap<>();
    extraParams.put(Fiscal303SubmissionSupport.FUEL_ADVANCE_PAYMENT, new String[]{"-1"});

    String out = submitWithParams("2026", "02", extraParams, res, body);

    verify(res).setStatus(HttpServletResponse.SC_BAD_REQUEST);
    assertEquals("INVALID_BOX_INPUT", new JSONObject(out).getString("errorCode"));
    assertEquals(null, RecordingTaxReportGenerator.lastInputParams);
  }

  /** DR303e26v101 page 3 [112] Nota 2: a quarterly 303 cannot carry [112] — 400, no file. */
  @Test
  public void testHandleSubmit_box112InAQuarterIs400InvalidBoxInput() throws Exception {
    RecordingTaxReportGenerator.lastInputParams = null;
    StringWriter body = new StringWriter();
    HttpServletResponse res = responseCapturing(body);
    Map<String, String[]> extraParams = new HashMap<>();
    extraParams.put(Fiscal303SubmissionSupport.FUEL_ADVANCE_PAYMENT, new String[]{"10"});

    String out = submitWithParams("2026", "T1", extraParams, res, body);

    verify(res).setStatus(HttpServletResponse.SC_BAD_REQUEST);
    assertEquals("INVALID_BOX_INPUT", new JSONObject(out).getString("errorCode"));
    assertEquals(null, RecordingTaxReportGenerator.lastInputParams);
  }

  @Test
  public void testNormalizeFuelAdvancePayment_dropsTheBoxBefore2026() {
    Map<String, String> in = new HashMap<>();
    in.put(Fiscal303SubmissionSupport.FUEL_ADVANCE_PAYMENT, "50");
    Fiscal303SubmissionSupport.normalizeFuelAdvancePayment(in, 2025, "T2");
    assertFalse(in.containsKey(Fiscal303SubmissionSupport.FUEL_ADVANCE_PAYMENT));
  }

  @Test
  public void testNormalizeFuelAdvancePayment_blankIsDroppedAndAbsentIsUntouched() {
    Map<String, String> in = new HashMap<>();
    Fiscal303SubmissionSupport.normalizeFuelAdvancePayment(in, 2026, "T2");
    assertTrue(in.isEmpty());
    in.put(Fiscal303SubmissionSupport.FUEL_ADVANCE_PAYMENT, "  ");
    Fiscal303SubmissionSupport.normalizeFuelAdvancePayment(in, 2026, "T2");
    assertFalse(in.containsKey(Fiscal303SubmissionSupport.FUEL_ADVANCE_PAYMENT));
  }

  @Test
  public void testNormalizeFuelAdvancePayment_roundsToCents() {
    Map<String, String> in = new HashMap<>();
    in.put(Fiscal303SubmissionSupport.FUEL_ADVANCE_PAYMENT, " 10.005 ");
    Fiscal303SubmissionSupport.normalizeFuelAdvancePayment(in, 2027, "02");
    assertEquals("10.01", in.get(Fiscal303SubmissionSupport.FUEL_ADVANCE_PAYMENT));
  }

  /**
   * DR303e26v101 page 3 [112] Nota 2 ("Sólo para periodo 02 y siguientes") and page 1 position 130
   * Nota 8 ("0 = Para los periodos 1T, 2T, 3T, 4T y 01"): a quarter or a monthly January cannot
   * carry [112] — a zero is dropped, an amount is rejected.
   */
  @Test
  public void testNormalizeFuelAdvancePayment_quartersAndJanuaryDropZeroAndRejectAnAmount() {
    for (String period : new String[] { "01", "T1", "T2", "T3", "T4" }) {
      for (String zero : new String[] { "0", "0,00", " " }) {
        Map<String, String> in = new HashMap<>();
        in.put(Fiscal303SubmissionSupport.FUEL_ADVANCE_PAYMENT, zero);
        Fiscal303SubmissionSupport.normalizeFuelAdvancePayment(in, 2026, period);
        assertFalse(period + zero, in.containsKey(Fiscal303SubmissionSupport.FUEL_ADVANCE_PAYMENT));
      }
      Map<String, String> in = new HashMap<>();
      in.put(Fiscal303SubmissionSupport.FUEL_ADVANCE_PAYMENT, "123.45");
      try {
        Fiscal303SubmissionSupport.normalizeFuelAdvancePayment(in, 2026, period);
        fail("expected a rejection for " + period);
      } catch (Fiscal303SubmissionSupport.InvalidBoxInputException e) {
        assertTrue(e.getMessage(), e.getMessage().contains("period 02"));
      }
    }
  }

  /**
   * Only the canonical monthly codes "02".."12" carry [112]: any other code ("1", "1T", "2",
   * "13", null) drops a zero and rejects an amount with INVALID_BOX_INPUT, so it never reaches
   * classic (which would answer a 500).
   */
  @Test
  public void testNormalizeFuelAdvancePayment_nonCanonicalPeriodsAreTreatedAsNoBox112() {
    for (String period : new String[] { "1", "1T", "2", "13", "00", null }) {
      Map<String, String> zero = new HashMap<>();
      zero.put(Fiscal303SubmissionSupport.FUEL_ADVANCE_PAYMENT, "0");
      Fiscal303SubmissionSupport.normalizeFuelAdvancePayment(zero, 2026, period);
      assertFalse(String.valueOf(period),
          zero.containsKey(Fiscal303SubmissionSupport.FUEL_ADVANCE_PAYMENT));
      Map<String, String> in = new HashMap<>();
      in.put(Fiscal303SubmissionSupport.FUEL_ADVANCE_PAYMENT, "10");
      try {
        Fiscal303SubmissionSupport.normalizeFuelAdvancePayment(in, 2026, period);
        fail("expected a rejection for " + period);
      } catch (Fiscal303SubmissionSupport.InvalidBoxInputException e) {
        assertTrue(e.getMessage(), e.getMessage().contains("period 02"));
      }
    }
  }

  /** A monthly declaration from February on keeps [112]. */
  @Test
  public void testNormalizeFuelAdvancePayment_monthlyFromFebruaryKeepsTheAmount() {
    for (String period : new String[] { "02", "07", "12" }) {
      Map<String, String> in = new HashMap<>();
      in.put(Fiscal303SubmissionSupport.FUEL_ADVANCE_PAYMENT, "123,45");
      Fiscal303SubmissionSupport.normalizeFuelAdvancePayment(in, 2026, period);
      assertEquals(period, "123.45", in.get(Fiscal303SubmissionSupport.FUEL_ADVANCE_PAYMENT));
    }
  }

  @Test
  public void testNormalizeFuelAdvancePayment_rejectsNegativeAndNonNumeric() {
    for (String bad : new String[] { "-0.01", "abc" }) {
      Map<String, String> in = new HashMap<>();
      in.put(Fiscal303SubmissionSupport.FUEL_ADVANCE_PAYMENT, bad);
      try {
        Fiscal303SubmissionSupport.normalizeFuelAdvancePayment(in, 2026, "02");
        fail("expected a rejection for " + bad);
      } catch (Fiscal303SubmissionSupport.InvalidBoxInputException e) {
        assertTrue(e.getMessage(), e.getMessage().contains("[112]"));
      }
    }
  }

  /**
   * DR303e27 page 1 position 130 Nota 8 no longer lists "01": from 2027 a monthly January keeps
   * [112], while a quarter still rejects an amount.
   */
  @Test
  public void testNormalizeFuelAdvancePayment_from2027JanuaryKeepsTheAmountAndQuartersStillReject() {
    Map<String, String> january = new HashMap<>();
    january.put(Fiscal303SubmissionSupport.FUEL_ADVANCE_PAYMENT, "12,30");
    Fiscal303SubmissionSupport.normalizeFuelAdvancePayment(january, 2027, "01");
    assertEquals("12.30", january.get(Fiscal303SubmissionSupport.FUEL_ADVANCE_PAYMENT));

    Map<String, String> quarter = new HashMap<>();
    quarter.put(Fiscal303SubmissionSupport.FUEL_ADVANCE_PAYMENT, "12.30");
    try {
      Fiscal303SubmissionSupport.normalizeFuelAdvancePayment(quarter, 2027, "T1");
      fail("expected a rejection for a 2027 quarter");
    } catch (Fiscal303SubmissionSupport.InvalidBoxInputException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("[112]"));
    }
  }

  /** Boxes (A)/(B) are dropped before 2027 and, from 2027, without the debit-cancel mark. */
  @Test
  public void testNormalizeRectifyingDebitAmounts_dropsOutsideTheDesignOrWithoutTheMark() {
    Map<String, String> before = rectifyingDebitParams("Y", "100", "40");
    Fiscal303SubmissionSupport.normalizeRectifyingDebitAmounts(before, 2026);
    assertFalse(before.containsKey(Fiscal303SubmissionSupport.PREVIOUS_PERIOD_RESULT));
    assertFalse(before.containsKey(Fiscal303SubmissionSupport.PREVIOUS_DIRECT_DEBITS_AMOUNT));

    Map<String, String> noMark = rectifyingDebitParams(null, "100", "40");
    Fiscal303SubmissionSupport.normalizeRectifyingDebitAmounts(noMark, 2027);
    assertFalse(noMark.containsKey(Fiscal303SubmissionSupport.PREVIOUS_PERIOD_RESULT));
    assertFalse(noMark.containsKey(Fiscal303SubmissionSupport.PREVIOUS_DIRECT_DEBITS_AMOUNT));

    Map<String, String> blank = rectifyingDebitParams("Y", " ", null);
    Fiscal303SubmissionSupport.normalizeRectifyingDebitAmounts(blank, 2027);
    assertFalse(blank.containsKey(Fiscal303SubmissionSupport.PREVIOUS_PERIOD_RESULT));
    assertFalse(blank.containsKey(Fiscal303SubmissionSupport.PREVIOUS_DIRECT_DEBITS_AMOUNT));
  }

  /** (A)/(B) are signed N 17 amounts: a negative passes, every value is normalised to cents. */
  @Test
  public void testNormalizeRectifyingDebitAmounts_keepsSignedAmountsInCents() {
    Map<String, String> in = rectifyingDebitParams("Y", " -12,345 ", "999999999999999.99");
    Fiscal303SubmissionSupport.normalizeRectifyingDebitAmounts(in, 2027);
    assertEquals("-12.35", in.get(Fiscal303SubmissionSupport.PREVIOUS_PERIOD_RESULT));
    assertEquals("999999999999999.99",
        in.get(Fiscal303SubmissionSupport.PREVIOUS_DIRECT_DEBITS_AMOUNT));
  }

  /** A non-number, 16 integer digits, or a negative with 15 integer digits is a clean 400. */
  @Test
  public void testNormalizeRectifyingDebitAmounts_rejectsNonNumericAndOutOfRange() {
    for (String bad : new String[] { "abc", "1000000000000000", "-100000000000000" }) {
      Map<String, String> in = rectifyingDebitParams("Y", bad, "0");
      try {
        Fiscal303SubmissionSupport.normalizeRectifyingDebitAmounts(in, 2027);
        fail("expected a rejection for " + bad);
      } catch (Fiscal303SubmissionSupport.InvalidBoxInputException e) {
        assertTrue(e.getMessage(),
            e.getMessage().contains(Fiscal303SubmissionSupport.PREVIOUS_PERIOD_RESULT));
      }
    }
  }

  private static Map<String, String> rectifyingDebitParams(String mark, String a, String b) {
    Map<String, String> in = new HashMap<>();
    if (mark != null) {
      in.put(Fiscal303SubmissionSupport.CANCEL_MODIFY_DEBIT, mark);
    }
    if (a != null) {
      in.put(Fiscal303SubmissionSupport.PREVIOUS_PERIOD_RESULT, a);
    }
    if (b != null) {
      in.put(Fiscal303SubmissionSupport.PREVIOUS_DIRECT_DEBITS_AMOUNT, b);
    }
    return in;
  }

  @SuppressWarnings("unchecked")
  @Test
  public void testHandleSubmit_omitsAeatParamsAbsentFromRequest() throws Exception {
    RecordingTaxReportGenerator.lastInputParams = null;
    HttpServletResponse res = responseCapturing(new StringWriter());
    Map<String, String[]> extraParams = new HashMap<>();
    extraParams.put("IBAN", new String[]{"ES1234567890123456789012"});
    // BIC is deliberately absent from the request.
    HttpServletRequest req = requestFor("2026", "T2", "decl-1", TEST_MODE_BODY, extraParams);
    Fiscal303BoxesHandler h = snapshotStubbed(mock(NeoServlet.class));
    FiscalDecl decl = matchingDecl("client1", "org1");

    AEAT303SubmissionResult validationResult = new AEAT303SubmissionResult();
    validationResult.setStatus(AEAT303SubmissionResult.Status.SUCCESS);
    validationResult.setTestMode(true);

    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class,
                (mockService, ctx) -> when(
                    mockService.submitValidation(anyString(), anyString(), anyString(), anyString()))
                    .thenReturn(validationResult))) {
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);
      when(obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));
      stubFileGeneration(obDal, RecordingTaxReportGenerator.class);

      h.handle("submit", "POST", req, res);
    }

    assertFalse("BIC was never in the request and must not appear (no blank-string pollution)",
        RecordingTaxReportGenerator.lastInputParams.containsKey("BIC"));
  }

  @SuppressWarnings("unchecked")
  @Test
  public void testHandleSubmit_structuralParamsNeverMergedIntoInputParams() throws Exception {
    RecordingTaxReportGenerator.lastInputParams = null;
    HttpServletResponse res = responseCapturing(new StringWriter());
    // "period" is a structural routing param (already consumed via request.getParameter("period"))
    // and must never be forwarded as a literal AEAT param, even though it is present in the map
    // returned by request.getParameterMap() (real servlet containers expose it there too).
    Map<String, String[]> extraParams = new HashMap<>();
    extraParams.put("period", new String[]{"T2"});
    extraParams.put("year", new String[]{"2026"});
    extraParams.put("tipo", new String[]{"U"});
    extraParams.put("id", new String[]{"decl-1"});
    HttpServletRequest req = requestFor("2026", "T2", "decl-1", TEST_MODE_BODY, extraParams);
    Fiscal303BoxesHandler h = snapshotStubbed(mock(NeoServlet.class));
    FiscalDecl decl = matchingDecl("client1", "org1");

    AEAT303SubmissionResult validationResult = new AEAT303SubmissionResult();
    validationResult.setStatus(AEAT303SubmissionResult.Status.SUCCESS);
    validationResult.setTestMode(true);

    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class,
                (mockService, ctx) -> when(
                    mockService.submitValidation(anyString(), anyString(), anyString(), anyString()))
                    .thenReturn(validationResult))) {
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);
      when(obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));
      stubFileGeneration(obDal, RecordingTaxReportGenerator.class);

      h.handle("submit", "POST", req, res);
    }

    Map<String, String> params = RecordingTaxReportGenerator.lastInputParams;
    assertFalse(params.containsKey("period"));
    assertFalse(params.containsKey("year"));
    assertFalse(params.containsKey("tipo"));
    assertFalse(params.containsKey("id"));
  }

  @SuppressWarnings("unchecked")
  @Test
  public void testHandleSubmit_hardcodedParamsUnchangedWithNoExtraRequestParams() throws Exception {
    RecordingTaxReportGenerator.lastInputParams = null;
    HttpServletResponse res = responseCapturing(new StringWriter());
    HttpServletRequest req =
        requestFor("2026", "T2", "decl-1", TEST_MODE_BODY, Collections.emptyMap());
    when(req.getParameter("tipo")).thenReturn("U");
    Fiscal303BoxesHandler h = snapshotStubbed(mock(NeoServlet.class));
    FiscalDecl decl = matchingDecl("client1", "org1");

    AEAT303SubmissionResult validationResult = new AEAT303SubmissionResult();
    validationResult.setStatus(AEAT303SubmissionResult.Status.SUCCESS);
    validationResult.setTestMode(true);

    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class,
                (mockService, ctx) -> when(
                    mockService.submitValidation(anyString(), anyString(), anyString(), anyString()))
                    .thenReturn(validationResult))) {
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);
      when(obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));
      stubFileGeneration(obDal, RecordingTaxReportGenerator.class);

      h.handle("submit", "POST", req, res);
    }

    Map<String, String> params = RecordingTaxReportGenerator.lastInputParams;
    assertEquals("303_T2_2026", params.get("FileName"));
    assertEquals("Y", params.get("Declaration_U"));
    assertEquals("100", params.get("ToPublicTreasury"));
    assertEquals("No extra keys must be present when the request has no extra params",
        3, params.size());
  }

  /**
   * ETP-6933: a quarter without fiscal periods is a 422 on {@code generate} and on {@code submit},
   * naming the year and the period but never the organization id.
   */
  @SuppressWarnings("unchecked")
  @Test
  public void testQuarterWithoutFiscalPeriodsIs422() throws Exception {
    StringWriter body = new StringWriter();
    HttpServletResponse res = responseCapturing(body);
    HttpServletRequest req = requestFor("2024", "T4", "decl-1", TEST_MODE_BODY);
    NeoServlet servlet = mock(NeoServlet.class);
    FiscalDecl decl = matchingDecl("client1", "org1");

    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        FiscalLogCapture logs = new FiscalLogCapture()) {
      OBDal obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(obDal);
      stubNoSiblingDeclarations(obDal);
      when(obDal.get(FiscalDecl.class, "decl-1")).thenReturn(decl);
      when(obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));
      stubFileGeneration(obDal);
      Query<Period> noPeriods = obDal.getSession().createQuery("", Period.class);
      when(noPeriods.list()).thenReturn(Collections.emptyList());

      new Fiscal303BoxesHandler(servlet).handle("generate", "GET", req, res);
      new Fiscal303BoxesHandler(servlet).handle("submit", "POST", req, res);
      assertNotNull(logs.only("303 submission (decl=decl-1) rejected").getThrown());

      // Any other failure of the generation: a 500 whose cause is on the first line of the log.
      when(noPeriods.list()).thenThrow(new IllegalStateException("no connection\n  Detail: x"));
      new Fiscal303BoxesHandler(servlet).handle("submit", "POST",
          requestFor("2024", "T4", "decl-1", TEST_MODE_BODY),
          responseCapturing(new StringWriter()));
      String failure = logs.only("Could not generate the 303").getMessage().getFormattedMessage();
      assertTrue(failure, failure.endsWith("java.lang.IllegalStateException: no connection"));
    }

    verify(servlet).sendError(eq(res), eq(422), argThat(text ->
        text.contains("2024") && text.contains("T4") && !text.contains("org1")));
    verify(res).setStatus(422);
    String error = new JSONObject(body.toString()).getJSONArray("errors").getString(0);
    assertTrue(error, error.contains("2024") && error.contains("T4") && !error.contains("org1"));
  }

  // ── test helpers ──────────────────────────────────────────────────────────

  /**
   * Stubs the real DB-resolution chain {@code generateElectronicFile} walks (
   * {@code resolveTaxReport} → {@code resolveAcctSchema} → {@code resolvePeriods}), pointing the
   * reflective {@code Class.forName(taxReport.getJavaClassName())} call at {@link
   * FakeTaxReportGenerator} so the real, unmodified {@code generateElectronicFile} executes end
   * to end and returns {@link #SAMPLE_303_CONTENT}.
   *
   * <p>Earlier revision of these tests tried to bypass this chain entirely by spying {@code
   * Fiscal303BoxesHandler} and stubbing the package-private {@code generateElectronicFile}
   * directly via {@code doReturn(...).when(spy).generateElectronicFile(...)}. That does not work
   * reliably here: the call happens as a <b>self-invocation</b> several hops deep (
   * {@code AbstractFiscalHandler.handle()} → {@code dispatch()} → the private
   * {@code handleSubmit()} → {@code generateElectronicFile()}), and the spy's stub was never
   * observed — the real method ran instead and hit the (deliberately incomplete, for those
   * tests' purposes) {@code OBCriteria} mocks, producing a NullPointerException on
   * {@code crit.add(...)} because the unstubbed {@code createCriteria(...)} returned {@code
   * null}. Fully mocking the real resolution chain instead (this method) sidesteps the
   * self-invocation question entirely and, as a side benefit, exercises more real handler code.
   */
  @SuppressWarnings("unchecked")
  private static void stubFileGeneration(OBDal obDal) {
    stubFileGeneration(obDal, FakeTaxReportGenerator.class);
  }

  /**
   * Same as {@link #stubFileGeneration(OBDal)} but lets the caller point the reflective
   * {@code Class.forName(...)} call at a different {@link OBTL_TaxReport_I} test double — used by
   * {@code testHandleSubmit_fileGenerationThrows_returnsSubmissionFailedWithoutCallingAeat} to
   * exercise the "file generation itself fails mid-way" branch with {@link
   * ThrowingTaxReportGenerator}.
   */
  @SuppressWarnings("unchecked")
  private static void stubFileGeneration(OBDal obDal, Class<? extends OBTL_TaxReport_I> generatorClass) {
    TaxReport taxReport = mock(TaxReport.class);
    when(taxReport.getId()).thenReturn("report-1");
    when(taxReport.getJavaClassName()).thenReturn(generatorClass.getName());
    OBCriteria<TaxReport> taxCriteria = mock(OBCriteria.class);
    when(obDal.createCriteria(TaxReport.class)).thenReturn(taxCriteria);
    when(taxCriteria.add(any())).thenReturn(taxCriteria);
    when(taxCriteria.setMaxResults(1)).thenReturn(taxCriteria);
    when(taxCriteria.list()).thenReturn(Collections.singletonList(taxReport));

    AcctSchema acctSchema = mock(AcctSchema.class);
    when(acctSchema.getId()).thenReturn("acct-1");
    OBCriteria<AcctSchema> acctCriteria = mock(OBCriteria.class);
    when(obDal.createCriteria(AcctSchema.class)).thenReturn(acctCriteria);
    when(acctCriteria.add(any())).thenReturn(acctCriteria);
    when(acctCriteria.setMaxResults(1)).thenReturn(acctCriteria);
    when(acctCriteria.list()).thenReturn(Collections.singletonList(acctSchema));

    Year fiscalYear = mock(Year.class);
    when(fiscalYear.getId()).thenReturn("year-1");
    Period period = mock(Period.class);
    when(period.getId()).thenReturn("period-1");
    when(period.getYear()).thenReturn(fiscalYear);

    Session session = mock(Session.class);
    when(obDal.getSession()).thenReturn(session);
    Query<Period> periodQuery = mock(Query.class);
    when(session.createQuery(anyString(), eq(Period.class))).thenReturn(periodQuery);
    when(periodQuery.setParameter(anyString(), any())).thenReturn(periodQuery);
    when(periodQuery.list()).thenReturn(Collections.singletonList(period));
  }

  /**
   * Minimal real {@link OBTL_TaxReport_I} implementation used only so
   * {@code Fiscal303BoxesHandler#generateElectronicFile}'s reflective
   * {@code Class.forName(...).getDeclaredConstructor().newInstance()} call resolves to something
   * real and returns {@link #SAMPLE_303_CONTENT} — see {@link #stubFileGeneration}.
   */
  public static final class FakeTaxReportGenerator implements OBTL_TaxReport_I {
    @Override
    public HashMap<String, Object> generateElectronicFile(String strOrgId, String strReportId,
        String strAcctSchemaId, String strYearId, String strPeriodId,
        Map<String, String> inputParams) {
      HashMap<String, Object> result = new HashMap<>();
      result.put("file", SAMPLE_303_CONTENT);
      return result;
    }
  }

  /**
   * {@link OBTL_TaxReport_I} test double that always throws, simulating a mid-generation failure
   * (e.g. malformed accounting data) — used by
   * {@code testHandleSubmit_fileGenerationThrows_returnsSubmissionFailedWithoutCallingAeat} to
   * verify {@code handleSubmit}'s dedicated try/catch around {@code generateElectronicFile}
   * degrades gracefully (AEAT-shaped JSON, {@code errorCode=SUBMISSION_FAILED}, AEAT never
   * contacted) rather than propagating like an uncaught {@link RuntimeException} would.
   */
  public static final class ThrowingTaxReportGenerator implements OBTL_TaxReport_I {
    @Override
    public HashMap<String, Object> generateElectronicFile(String strOrgId, String strReportId,
        String strAcctSchemaId, String strYearId, String strPeriodId,
        Map<String, String> inputParams) {
      throw new IllegalStateException("Malformed accounting data — cannot generate file");
    }
  }

  /**
   * {@link OBTL_TaxReport_I} test double that throws an {@link OBException} carrying a raw
   * {@code @AD_Message_Key@} token (mirroring what {@code AEAT303Report2023#isValidDate} actually
   * raises via {@code OBTL_Exception}, e.g. {@code AD_MESSAGE_KEY}) — used by the ETP-5027
   * translation regression tests below to verify {@code handleSubmit}'s file-generation catch
   * block ({@code Fiscal303SubmissionSupport} site 1) runs the message through
   * {@code NeoMessageTranslator} before it reaches {@code buildFailureJson}.
   */
  public static final class KeyThrowingTaxReportGenerator implements OBTL_TaxReport_I {
    @Override
    public HashMap<String, Object> generateElectronicFile(String strOrgId, String strReportId,
        String strAcctSchemaId, String strYearId, String strPeriodId,
        Map<String, String> inputParams) {
      throw new OBException(AD_MESSAGE_KEY);
    }
  }

  /**
   * {@link OBTL_TaxReport_I} test double that records the {@code inputParams} map it was called
   * with into a static field — used by the {@code generateElectronicFile} AEAT-param-forwarding
   * regression tests below (ETP-4456) to inspect what {@code Fiscal303BoxesHandler} actually built,
   * since {@code generateElectronicFile} is only reachable end-to-end via {@code handleSubmit}
   * (see {@link #stubFileGeneration} javadoc on why direct spying does not work here). Static
   * because {@code Class.forName(...).getDeclaredConstructor().newInstance()} creates a fresh
   * instance per call; each test resets the field before invoking {@code handle(...)}.
   */
  public static final class RecordingTaxReportGenerator implements OBTL_TaxReport_I {
    static Map<String, String> lastInputParams;

    @Override
    public HashMap<String, Object> generateElectronicFile(String strOrgId, String strReportId,
        String strAcctSchemaId, String strYearId, String strPeriodId,
        Map<String, String> inputParams) {
      lastInputParams = inputParams;
      HashMap<String, Object> result = new HashMap<>();
      result.put("file", SAMPLE_303_CONTENT);
      return result;
    }
  }

  /**
   * ETP-5438 — the {@code GET /fiscal303/boxes} payload a production submission snapshots before
   * calling the AEAT. Stubbed because the real compute needs the AEAT303 accounting helpers.
   */
  private static final String SNAPSHOT_JSON =
      "{\"boxes\":{\"46\":\"123.45\"},\"summary\":{\"result\":\"123.45\"},\"sources\":[]}";

  /**
   * A handler whose snapshot compute returns {@link #SNAPSHOT_JSON}. An anonymous subclass rather
   * than a Mockito spy: {@code Fiscal303SubmissionSupport} keeps a reference to the handler that
   * constructed it, which is the original object, not a spy copy.
   */
  private static Fiscal303BoxesHandler snapshotStubbed(NeoServlet servlet) {
    return new Fiscal303BoxesHandler(servlet) {
      @Override
      JSONObject computeLivePayload(String orgId, int year, String period) throws Exception {
        return new JSONObject(SNAPSHOT_JSON);
      }
    };
  }

  // ── validation before a real presentation + attempt log (ETP-5716) ─────────────────────

  private static final String PRODUCTION_REQUEST =
      "{\"testMode\":false,\"presenterNif\":\"B12345678\",\"presenterName\":\"ACME SA\"}";
  private static final String VALIDATOR_ERROR = "E0100803 - Razon social del Declarante.";
  private static final String VALIDATOR_WARNING = "A001 - Aviso informativo AEAT.";

  /** One {@code POST /fiscal303/submit} run: its fixtures, and what it left behind. */
  private static final class SubmitRun {
    final FiscalAeatAttemptLog attemptLog = mock(FiscalAeatAttemptLog.class);
    final FiscalDecl decl = matchingDecl("client1", "org1");
    final BaseOBObject staleIncident = mock(BaseOBObject.class);
    final BaseOBObject newIncident = mock(BaseOBObject.class);
    /** Makes the submission snapshot fail to compute. */
    boolean snapshotFails;
    OBDal obDal;
    HttpServletResponse response;
    JSONObject body;
    /** The AEAT service the request built; null when it stopped before building one. */
    AEAT303SubmissionService service;

    /** The rows left in the attempt log, in order — all for the submitted declaration. */
    List<FiscalAeatValidationOutcome> attemptRows(int expected) {
      ArgumentCaptor<FiscalAeatAttemptLog.Declaration> declaration =
          ArgumentCaptor.forClass(FiscalAeatAttemptLog.Declaration.class);
      ArgumentCaptor<FiscalAeatValidationOutcome> outcome =
          ArgumentCaptor.forClass(FiscalAeatValidationOutcome.class);
      verify(attemptLog, times(expected)).recordAttempt(declaration.capture(), outcome.capture(), any());
      for (FiscalAeatAttemptLog.Declaration d : declaration.getAllValues()) {
        assertEquals(new FiscalAeatAttemptLog.Declaration("303", 2026, "T2", "decl-1", "org1"), d);
      }
      for (FiscalAeatValidationOutcome o : outcome.getAllValues()) {
        assertEquals("303", o.model());
      }
      return outcome.getAllValues();
    }

    /** Asserts that neither the validator nor the presentation was called, and no row written. */
    void assertTheAeatWasNeverCalled() {
      if (service != null) {
        verify(service, never()).submitValidation(anyString(), anyString(), anyString(),
            anyString(), anyString());
        verify(service, never()).submitValidation(anyString(), anyString(), anyString(),
            anyString());
        verify(service, never()).submitProduction(any());
      }
      verifyNoInteractions(attemptLog);
    }
  }

  /**
   * Runs {@code POST /fiscal303/submit} for declaration {@code decl-1} with the file generation
   * and the incidents persistence stubbed, the attempt log replaced by {@code run.attemptLog}
   * and the AEAT service built by the handler prepared by {@code aeat}.
   */
  @SuppressWarnings("unchecked")
  private static SubmitRun submit(String jsonBody, SubmitRun run,
      MockedConstruction.MockInitializer<AEAT303SubmissionService> aeat) throws Exception {
    when(run.decl.getId()).thenReturn("decl-1");
    StringWriter capturedBody = new StringWriter();
    run.response = responseCapturing(capturedBody);
    Fiscal303BoxesHandler h = new Fiscal303BoxesHandler(mock(NeoServlet.class)) {
      @Override
      JSONObject computeLivePayload(String orgId, int year, String period) throws Exception {
        if (run.snapshotFails) {
          throw new IllegalStateException("No periods found");
        }
        return new JSONObject(SNAPSHOT_JSON);
      }
    };
    h.attemptLog = run.attemptLog;

    try (MockedStatic<OBContext> ctxMock = mockContext("client1", "org1");
        MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
        MockedStatic<OBProvider> providerMock = mockStatic(OBProvider.class);
        MockedConstruction<AEAT303SubmissionService> serviceMock =
            mockConstruction(AEAT303SubmissionService.class, aeat)) {
      run.obDal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(run.obDal);
      stubNoSiblingDeclarations(run.obDal);
      when(run.obDal.get(FiscalDecl.class, "decl-1")).thenReturn(run.decl);
      when(run.obDal.get(Organization.class, "org1")).thenReturn(mock(Organization.class));
      stubFileGeneration(run.obDal);
      OBQuery<BaseOBObject> incQuery = mock(OBQuery.class);
      when(run.obDal.createQuery(eq(FiscalDeclCrudHandler.ENTITY_FISCAL_DECL_INCIDENT),
          anyString())).thenReturn(incQuery);
      when(incQuery.list()).thenReturn(Collections.singletonList(run.staleIncident));
      OBProvider provider = mock(OBProvider.class);
      providerMock.when(OBProvider::getInstance).thenReturn(provider);
      when(provider.get(FiscalDeclCrudHandler.ENTITY_FISCAL_DECL_INCIDENT))
          .thenReturn(run.newIncident);

      h.handle("submit", "POST", requestFor("2026", "T2", "decl-1", jsonBody), run.response);

      run.service = serviceMock.constructed().isEmpty() ? null : serviceMock.constructed().get(0);
      assertTrue("one AEAT service per request at most", serviceMock.constructed().size() <= 1);
    }
    run.body = new JSONObject(capturedBody.toString());
    return run;
  }

  private static AEAT303SubmissionResult validatorResult(boolean accepted) {
    AEAT303SubmissionResult r = new AEAT303SubmissionResult();
    r.setStatus(accepted ? AEAT303SubmissionResult.Status.SUCCESS
        : AEAT303SubmissionResult.Status.ERROR);
    r.setTestMode(true);
    return r;
  }

  private static AEAT303SubmissionResult presentationResult(boolean accepted) {
    AEAT303SubmissionResult r = new AEAT303SubmissionResult();
    r.setStatus(accepted ? AEAT303SubmissionResult.Status.SUCCESS
        : AEAT303SubmissionResult.Status.ERROR);
    r.setTestMode(false);
    return r;
  }

  private static Object requestField(Object request, String name) throws Exception {
    Field f = request.getClass().getDeclaredField(name);
    f.setAccessible(true);
    return f.get(request);
  }

  /**
   * The validator rejects the file a real presentation is about to send: nothing is presented,
   * the validator's errors and warnings replace the declaration's AEAT incidents, the
   * declaration stays as it was and the only attempt row is the validation's.
   */
  @Test
  public void testHandleSubmit_productionValidatorRejects_neverPresents() throws Exception {
    AEAT303SubmissionResult rejected = validatorResult(false);
    rejected.addError(VALIDATOR_ERROR);
    rejected.addWarning(VALIDATOR_WARNING);

    SubmitRun run = submit(PRODUCTION_REQUEST, new SubmitRun(), (service, ctx) -> {
      when(service.hasOrgCertificate(any())).thenReturn(true);
      when(service.submitValidation(eq("303"), anyString(), anyString(), anyString(),
          anyString())).thenReturn(rejected);
    });

    verify(run.service, never()).submitProduction(any());
    verify(run.obDal).remove(run.staleIncident);
    verify(run.obDal, times(2)).save(run.newIncident);
    verify(run.newIncident).set(FiscalDeclCrudHandler.PROPERTY_INCIDENT_CODE, "E0100803");
    verify(run.newIncident).set(FiscalDeclCrudHandler.PROPERTY_INCIDENT_SEVERITY,
        FiscalDeclCrudHandler.SEVERITY_BLOCK);
    verify(run.newIncident).set(FiscalDeclCrudHandler.PROPERTY_INCIDENT_CODE, "A001");
    verify(run.newIncident).set(FiscalDeclCrudHandler.PROPERTY_INCIDENT_SEVERITY,
        FiscalDeclCrudHandler.SEVERITY_WARN);
    verify(run.obDal, times(1)).commitAndClose();
    verify(run.decl, never()).setDeclarationStatus(anyString());
    verify(run.decl, never()).setSubmissionMethod(anyString());
    verify(run.decl, never()).setSubmittedSnapshot(any());
    verify(run.obDal, never()).save(run.decl);

    verify(run.response).setStatus(HttpServletResponse.SC_OK);
    assertEquals("ERROR", run.body.getString("status"));
    assertEquals(FiscalAeatSubmissionSupport.STAGE_VALIDATION, run.body.getString("stage"));
    assertFalse(run.body.getBoolean("testMode"));
    assertEquals(VALIDATOR_ERROR, run.body.getJSONArray("errors").getString(0));
    assertTrue(run.body.has("declarationData"));

    List<FiscalAeatValidationOutcome> rows = run.attemptRows(1);
    assertEquals(Path.PRE_SUBMISSION_VALIDATION, rows.get(0).path());
    assertEquals(Outcome.REJECTED, rows.get(0).outcome());
    assertEquals(List.of("E0100803"), rows.get(0).loggedErrorCodes());
  }

  /**
   * The validator accepts: the presentation goes ahead with the very file that was validated,
   * and the request leaves two rows — the validation, then the presentation.
   */
  @Test
  public void testHandleSubmit_productionValidatorAccepts_presentsTheValidatedFile()
      throws Exception {
    SubmitRun run = submit(PRODUCTION_REQUEST, new SubmitRun(), (service, ctx) -> {
      when(service.hasOrgCertificate(any())).thenReturn(true);
      when(service.submitValidation(eq("303"), anyString(), anyString(), anyString(),
          anyString())).thenReturn(validatorResult(true));
      when(service.submitProduction(any())).thenReturn(presentationResult(true));
    });

    ArgumentCaptor<String> validated = ArgumentCaptor.forClass(String.class);
    verify(run.service).submitValidation(eq("303"), validated.capture(), anyString(),
        anyString(), eq("ES"));
    ArgumentCaptor<AEAT303SubmissionService.ProductionSubmissionRequest> presented =
        ArgumentCaptor.forClass(AEAT303SubmissionService.ProductionSubmissionRequest.class);
    verify(run.service).submitProduction(presented.capture());
    assertEquals(SAMPLE_303_CONTENT, validated.getValue());
    assertEquals(validated.getValue(), requestField(presented.getValue(), "fileContent"));

    assertEquals("SUCCESS", run.body.getString("status"));
    assertFalse(run.body.has("stage"));
    // A validated file: the answer does not say "not validated".
    assertFalse(run.body.has(FiscalAeatSubmissionSupport.PARAM_PRE_VALIDATION));
    verify(run.decl).setDeclarationStatus("submitted_ack");

    List<FiscalAeatValidationOutcome> rows = run.attemptRows(2);
    assertEquals(Path.PRE_SUBMISSION_VALIDATION, rows.get(0).path());
    assertEquals(Outcome.ACCEPTED, rows.get(0).outcome());
    assertTrue(rows.get(0).testMode());
    assertEquals(Path.DIRECT_SUBMISSION, rows.get(1).path());
    assertEquals(Outcome.ACCEPTED, rows.get(1).outcome());
    assertFalse(rows.get(1).testMode());
  }

  /**
   * The AEAT call fails with a RuntimeException that is not an OBException (a response that
   * cannot be parsed): the attempt is still recorded ({@code not_validated}) and the exception
   * goes on as before — it leaves handleSubmit, so the request writes none of the 502
   * {@code SUBMISSION_FAILED} JSON an OBException gets.
   */
  @Test
  public void testHandleSubmit_unparseableAeatAnswer_isRecordedAndRethrown() throws Exception {
    SubmitRun run = new SubmitRun();
    try {
      submit(TEST_MODE_BODY, run, (service, ctx) -> when(service.submitValidation(anyString(),
          anyString(), anyString(), anyString())).thenThrow(
              new IllegalStateException("not a JSON object")));
      fail("no JSON answer is expected: the RuntimeException must leave handleSubmit");
    } catch (org.codehaus.jettison.json.JSONException expected) {
      // the body is empty: the exception went on instead of being answered as SUBMISSION_FAILED
    }
    verify(run.response, never()).setStatus(HttpServletResponse.SC_BAD_GATEWAY);

    ArgumentCaptor<FiscalAeatValidationOutcome> outcome =
        ArgumentCaptor.forClass(FiscalAeatValidationOutcome.class);
    verify(run.attemptLog).recordAttempt(any(), outcome.capture(), any());
    assertEquals(Path.MANUAL_VALIDATION, outcome.getValue().path());
    assertEquals(Outcome.NOT_VALIDATED, outcome.getValue().outcome());
  }

  /**
   * The validator does not answer: what happens next is
   * {@link FiscalAeatSubmissionSupport#PRESENT_WHEN_VALIDATOR_UNANSWERED} — present anyway, or
   * stop with {@code VALIDATION_UNAVAILABLE}.
   */
  @Test
  public void testHandleSubmit_productionValidatorThrows_followsThePolicy() throws Exception {
    SubmitRun run = submit(PRODUCTION_REQUEST, new SubmitRun(), (service, ctx) -> {
      when(service.hasOrgCertificate(any())).thenReturn(true);
      when(service.submitValidation(anyString(), anyString(), anyString(), anyString(),
          anyString())).thenThrow(new OBException("timeout", new java.net.ConnectException()));
      when(service.submitProduction(any())).thenReturn(presentationResult(true));
    });

    if (FiscalAeatSubmissionSupport.PRESENT_WHEN_VALIDATOR_UNANSWERED) {
      verify(run.service).submitProduction(any());
      assertEquals("SUCCESS", run.body.getString("status"));
      assertEquals(FiscalAeatSubmissionSupport.PRE_VALIDATION_NOT_VALIDATED,
          run.body.getString(FiscalAeatSubmissionSupport.PARAM_PRE_VALIDATION));
      List<FiscalAeatValidationOutcome> rows = run.attemptRows(2);
      assertEquals(Path.PRE_SUBMISSION_VALIDATION, rows.get(0).path());
      assertEquals(Outcome.CONNECTION_FAILURE, rows.get(0).outcome());
      assertEquals(Path.DIRECT_SUBMISSION, rows.get(1).path());
    } else {
      verify(run.service, never()).submitProduction(any());
      verify(run.response).setStatus(HttpServletResponse.SC_BAD_GATEWAY);
      assertEquals(FiscalAeatSubmissionSupport.ERR_VALIDATION_UNAVAILABLE,
          run.body.getString("errorCode"));
      assertEquals(Outcome.CONNECTION_FAILURE, run.attemptRows(1).get(0).outcome());
    }
  }

  /** The validator's EV0 answer for a model/exercise it has not loaded yet. */
  private static final String MODEL_NOT_LOADED_ERROR =
      "EV0 - Error al cargar el modelo: No existe información del modelo: 303, 2026.";

  /**
   * "Validar sin presentar" while the validator has not loaded the 303 for the exercise (EV0):
   * no verdict, so a 200 {@code ERROR / NOT_VALIDATED} in test mode, and no AEAT incident stored
   * — the declaration's incidents are neither replaced nor committed.
   */
  @Test
  public void testHandleSubmit_testModeModelNotLoaded_isNotValidatedAndStoresNoIncidents()
      throws Exception {
    AEAT303SubmissionResult notLoaded = validatorResult(false);
    notLoaded.addError(MODEL_NOT_LOADED_ERROR);

    SubmitRun run = submit(TEST_MODE_BODY, new SubmitRun(), (service, ctx) ->
        when(service.submitValidation(anyString(), anyString(), anyString(), anyString()))
            .thenReturn(notLoaded));

    verify(run.response).setStatus(HttpServletResponse.SC_OK);
    assertEquals("ERROR", run.body.getString("status"));
    assertTrue(run.body.getBoolean("testMode"));
    assertEquals(FiscalAeatSubmissionSupport.ERR_NOT_VALIDATED,
        run.body.getString("errorCode"));
    verify(run.service, never()).submitProduction(any());
    verify(run.obDal, never()).remove(run.staleIncident);
    verify(run.obDal, never()).save(run.newIncident);
    verify(run.obDal, never()).commitAndClose();

    List<FiscalAeatValidationOutcome> rows = run.attemptRows(1);
    assertEquals(Path.MANUAL_VALIDATION, rows.get(0).path());
    assertEquals(Outcome.NOT_VALIDATED, rows.get(0).outcome());
  }

  /**
   * The validation before a real presentation answers EV0 (model not loaded): that is no verdict,
   * never a rejection, so the attempt is {@code NOT_VALIDATED} and — under
   * {@link FiscalAeatSubmissionSupport#PRESENT_WHEN_VALIDATOR_UNANSWERED} — the presentation to
   * PresBasicaDos goes ahead.
   */
  @Test
  public void testHandleSubmit_productionValidatorModelNotLoaded_followsThePolicy()
      throws Exception {
    AEAT303SubmissionResult notLoaded = validatorResult(false);
    notLoaded.addError(MODEL_NOT_LOADED_ERROR);

    SubmitRun run = submit(PRODUCTION_REQUEST, new SubmitRun(), (service, ctx) -> {
      when(service.hasOrgCertificate(any())).thenReturn(true);
      when(service.submitValidation(eq("303"), anyString(), anyString(), anyString(),
          anyString())).thenReturn(notLoaded);
      when(service.submitProduction(any())).thenReturn(presentationResult(true));
    });

    if (FiscalAeatSubmissionSupport.PRESENT_WHEN_VALIDATOR_UNANSWERED) {
      verify(run.service).submitProduction(any());
      assertEquals("SUCCESS", run.body.getString("status"));
      assertFalse(run.body.has("stage"));
      // ETP-5716 — presented, but the answer says the file was not validated first.
      assertEquals(FiscalAeatSubmissionSupport.PRE_VALIDATION_NOT_VALIDATED,
          run.body.getString(FiscalAeatSubmissionSupport.PARAM_PRE_VALIDATION));
      verify(run.decl).setDeclarationStatus("submitted_ack");
      List<FiscalAeatValidationOutcome> rows = run.attemptRows(2);
      assertEquals(Path.PRE_SUBMISSION_VALIDATION, rows.get(0).path());
      assertEquals(Outcome.NOT_VALIDATED, rows.get(0).outcome());
      assertEquals(Path.DIRECT_SUBMISSION, rows.get(1).path());
      assertEquals(Outcome.ACCEPTED, rows.get(1).outcome());
    } else {
      verify(run.service, never()).submitProduction(any());
      verify(run.response).setStatus(HttpServletResponse.SC_BAD_GATEWAY);
      assertEquals(FiscalAeatSubmissionSupport.ERR_VALIDATION_UNAVAILABLE,
          run.body.getString("errorCode"));
      assertEquals(Outcome.NOT_VALIDATED, run.attemptRows(1).get(0).outcome());
    }
  }

  /**
   * EV0 before the presentation, then PresBasicaDos rejects the filing: the answer is the usual
   * {@code ERROR} (nothing presented) AND says the file was not validated first (ETP-5716).
   */
  @Test
  public void testHandleSubmit_productionModelNotLoadedThenRejected_saysNotValidated()
      throws Exception {
    AEAT303SubmissionResult notLoaded = validatorResult(false);
    notLoaded.addError(MODEL_NOT_LOADED_ERROR);

    SubmitRun run = submit(PRODUCTION_REQUEST, new SubmitRun(), (service, ctx) -> {
      when(service.hasOrgCertificate(any())).thenReturn(true);
      when(service.submitValidation(eq("303"), anyString(), anyString(), anyString(),
          anyString())).thenReturn(notLoaded);
      when(service.submitProduction(any())).thenReturn(presentationResult(false));
    });

    if (FiscalAeatSubmissionSupport.PRESENT_WHEN_VALIDATOR_UNANSWERED) {
      verify(run.service).submitProduction(any());
      assertEquals("ERROR", run.body.getString("status"));
      assertFalse(run.body.getBoolean("testMode"));
      assertEquals(FiscalAeatSubmissionSupport.PRE_VALIDATION_NOT_VALIDATED,
          run.body.getString(FiscalAeatSubmissionSupport.PARAM_PRE_VALIDATION));
      verify(run.decl, never()).setDeclarationStatus("submitted_ack");
    }
  }

  /**
   * EV0 before the presentation, then the filing call itself throws: the 502
   * {@code SUBMISSION_FAILED} also says the file was not validated first (ETP-5716).
   */
  @Test
  public void testHandleSubmit_productionModelNotLoadedThenCallFails_saysNotValidated()
      throws Exception {
    AEAT303SubmissionResult notLoaded = validatorResult(false);
    notLoaded.addError(MODEL_NOT_LOADED_ERROR);

    SubmitRun run = submit(PRODUCTION_REQUEST, new SubmitRun(), (service, ctx) -> {
      when(service.hasOrgCertificate(any())).thenReturn(true);
      when(service.submitValidation(eq("303"), anyString(), anyString(), anyString(),
          anyString())).thenReturn(notLoaded);
      when(service.submitProduction(any())).thenThrow(new OBException("refused"));
    });

    if (FiscalAeatSubmissionSupport.PRESENT_WHEN_VALIDATOR_UNANSWERED) {
      verify(run.response).setStatus(HttpServletResponse.SC_BAD_GATEWAY);
      assertEquals("SUBMISSION_FAILED", run.body.getString("errorCode"));
      assertEquals(FiscalAeatSubmissionSupport.PRE_VALIDATION_NOT_VALIDATED,
          run.body.getString(FiscalAeatSubmissionSupport.PARAM_PRE_VALIDATION));
    }
  }

  /** A real error the validator can return next to EV0: a verdict about the file. */
  private static final String OTHER_VALIDATOR_ERROR = "PAR016 - Error en el parametro PERIODO.";

  /**
   * "Validar sin presentar" answered with EV0 AND another real error: the EV0 is not the whole
   * answer, so it is a rejection — not {@code NOT_VALIDATED}. The AEAT incidents are replaced
   * with both errors, committed, and the attempt row is {@code REJECTED}.
   */
  @Test
  public void testHandleSubmit_testModeModelNotLoadedWithAnotherError_isRejected()
      throws Exception {
    AEAT303SubmissionResult mixed = validatorResult(false);
    mixed.addError(MODEL_NOT_LOADED_ERROR);
    mixed.addError(OTHER_VALIDATOR_ERROR);

    SubmitRun run = submit(TEST_MODE_BODY, new SubmitRun(), (service, ctx) ->
        when(service.submitValidation(anyString(), anyString(), anyString(), anyString()))
            .thenReturn(mixed));

    verify(run.response).setStatus(HttpServletResponse.SC_OK);
    assertEquals("ERROR", run.body.getString("status"));
    assertTrue(run.body.getBoolean("testMode"));
    assertFalse("a rejection is not NOT_VALIDATED", run.body.has("errorCode"));
    assertEquals(2, run.body.getJSONArray("errors").length());
    assertEquals(OTHER_VALIDATOR_ERROR, run.body.getJSONArray("errors").getString(1));
    verify(run.service, never()).submitProduction(any());
    verify(run.obDal).remove(run.staleIncident);
    verify(run.obDal, times(2)).save(run.newIncident);
    verify(run.newIncident).set(FiscalDeclCrudHandler.PROPERTY_INCIDENT_CODE, "EV0");
    verify(run.newIncident).set(FiscalDeclCrudHandler.PROPERTY_INCIDENT_CODE, "PAR016");
    verify(run.obDal).commitAndClose();

    List<FiscalAeatValidationOutcome> rows = run.attemptRows(1);
    assertEquals(Path.MANUAL_VALIDATION, rows.get(0).path());
    assertEquals(Outcome.REJECTED, rows.get(0).outcome());
  }

  /**
   * The validation before a real presentation answers EV0 AND another real error: a rejection,
   * so the presentation stops — PresBasicaDos is never called — and the answer is the
   * validation's, without {@code preValidation} (the file WAS validated, and rejected).
   */
  @Test
  public void testHandleSubmit_productionModelNotLoadedWithAnotherError_neverPresents()
      throws Exception {
    AEAT303SubmissionResult mixed = validatorResult(false);
    mixed.addError(MODEL_NOT_LOADED_ERROR);
    mixed.addError(OTHER_VALIDATOR_ERROR);

    SubmitRun run = submit(PRODUCTION_REQUEST, new SubmitRun(), (service, ctx) -> {
      when(service.hasOrgCertificate(any())).thenReturn(true);
      when(service.submitValidation(eq("303"), anyString(), anyString(), anyString(),
          anyString())).thenReturn(mixed);
      when(service.submitProduction(any())).thenReturn(presentationResult(true));
    });

    verify(run.service, never()).submitProduction(any());
    verify(run.decl, never()).setDeclarationStatus(anyString());
    verify(run.obDal, times(2)).save(run.newIncident);
    verify(run.response).setStatus(HttpServletResponse.SC_OK);
    assertEquals("ERROR", run.body.getString("status"));
    assertEquals(FiscalAeatSubmissionSupport.STAGE_VALIDATION, run.body.getString("stage"));
    assertFalse(run.body.getBoolean("testMode"));
    assertFalse(run.body.has(FiscalAeatSubmissionSupport.PARAM_PRE_VALIDATION));

    List<FiscalAeatValidationOutcome> rows = run.attemptRows(1);
    assertEquals(Path.PRE_SUBMISSION_VALIDATION, rows.get(0).path());
    assertEquals(Outcome.REJECTED, rows.get(0).outcome());
  }

  /** "Validar sin presentar": ONE call to the validator, one {@code manual_validation} row. */
  @Test
  public void testHandleSubmit_testMode_validatesOnceAndLeavesAManualValidationRow()
      throws Exception {
    SubmitRun run = submit(TEST_MODE_BODY, new SubmitRun(), (service, ctx) ->
        when(service.submitValidation(anyString(), anyString(), anyString(), anyString()))
            .thenReturn(validatorResult(true)));

    verify(run.service, times(1)).submitValidation(eq(SAMPLE_303_CONTENT), anyString(),
        anyString(), eq("ES"));
    verify(run.service, never()).submitValidation(anyString(), anyString(), anyString(),
        anyString(), anyString());
    verify(run.service, never()).submitProduction(any());
    assertEquals("TEST_SUCCESS", run.body.getString("status"));

    List<FiscalAeatValidationOutcome> rows = run.attemptRows(1);
    assertEquals(Path.MANUAL_VALIDATION, rows.get(0).path());
    assertEquals(Outcome.ACCEPTED, rows.get(0).outcome());
    assertTrue(rows.get(0).testMode());
  }

  /** No certificate: refused before the validator is asked; not an attempt. */
  @Test
  public void testHandleSubmit_noCertificate_neverValidatesNorLogsAnAttempt() throws Exception {
    SubmitRun run = submit(PRODUCTION_REQUEST, new SubmitRun(), (service, ctx) ->
        when(service.hasOrgCertificate(any())).thenReturn(false));

    verify(run.response).setStatus(HttpServletResponse.SC_CONFLICT);
    assertEquals("NO_CERTIFICATE", run.body.getString("errorCode"));
    run.assertTheAeatWasNeverCalled();
  }

  /** Already submitted: refused before the AEAT service even exists; not an attempt. */
  @Test
  public void testHandleSubmit_alreadySubmitted_neverValidatesNorLogsAnAttempt()
      throws Exception {
    SubmitRun fixtures = new SubmitRun();
    when(fixtures.decl.getDeclarationStatus()).thenReturn("submitted_ack");

    SubmitRun run = submit(PRODUCTION_REQUEST, fixtures, (service, ctx) ->
        when(service.hasOrgCertificate(any())).thenReturn(true));

    verify(run.response).setStatus(HttpServletResponse.SC_CONFLICT);
    assertEquals("ALREADY_SUBMITTED", run.body.getString("errorCode"));
    assertTrue("the AEAT service must not even be built", run.service == null);
    run.assertTheAeatWasNeverCalled();
  }

  /** Figures that cannot be frozen: stopped before the validator is asked; not an attempt. */
  @Test
  public void testHandleSubmit_snapshotFails_neverValidatesNorLogsAnAttempt() throws Exception {
    SubmitRun fixtures = new SubmitRun();
    fixtures.snapshotFails = true;

    SubmitRun run = submit(PRODUCTION_REQUEST, fixtures, (service, ctx) ->
        when(service.hasOrgCertificate(any())).thenReturn(true));

    verify(run.response).setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
    assertEquals("SNAPSHOT_FAILED", run.body.getString("errorCode"));
    run.assertTheAeatWasNeverCalled();
  }

  /** A presentation that fails with an exception is an attempt too: its row is still written. */
  @Test
  public void testHandleSubmit_presentationThrows_stillLeavesItsAttemptRow() throws Exception {
    SubmitRun run = submit(PRODUCTION_REQUEST, new SubmitRun(), (service, ctx) -> {
      when(service.hasOrgCertificate(any())).thenReturn(true);
      when(service.submitValidation(eq("303"), anyString(), anyString(), anyString(),
          anyString())).thenReturn(validatorResult(true));
      when(service.submitProduction(any()))
          .thenThrow(new OBException("AEAT unreachable", new java.net.SocketTimeoutException()));
    });

    verify(run.response).setStatus(HttpServletResponse.SC_BAD_GATEWAY);
    // ETP-5716 (review W1): a timeout that cannot be placed in the connect phase may have
    // reached the AEAT — "not confirmed, check the Sede", never "retry".
    assertEquals(FiscalAeatSubmissionSupport.ERR_AEAT_UNCONFIRMED,
        run.body.getString("errorCode"));
    verify(run.decl, never()).setDeclarationStatus(anyString());

    List<FiscalAeatValidationOutcome> rows = run.attemptRows(2);
    assertEquals(Path.PRE_SUBMISSION_VALIDATION, rows.get(0).path());
    assertEquals(Outcome.ACCEPTED, rows.get(0).outcome());
    assertEquals(Path.DIRECT_SUBMISSION, rows.get(1).path());
    assertEquals(Outcome.CONNECTION_FAILURE, rows.get(1).outcome());
    assertFalse(rows.get(1).testMode());
  }

  /**
   * ETP-5716 (review W1): a REAL filing whose answer never came (read timeout) is {@code 502
   * AEAT_UNCONFIRMED} and leaves exactly one presentation row, {@code CONNECTION_FAILURE} — the
   * attempt-log twin of {@link #testHandleSubmit_productionReadTimeout_isUnconfirmedAndStoresNoIncident}
   * and of the 390's {@code testProductionReadTimeoutIsUnconfirmed}.
   */
  @Test
  public void testHandleSubmit_productionReadTimeout_leavesOneConnectionFailureRow()
      throws Exception {
    SubmitRun run = submit(PRODUCTION_REQUEST, new SubmitRun(), (service, ctx) -> {
      when(service.hasOrgCertificate(any())).thenReturn(true);
      when(service.submitValidation(eq("303"), anyString(), anyString(), anyString(),
          anyString())).thenReturn(validatorResult(true));
      when(service.submitProduction(any())).thenThrow(
          new OBException("timeout", new java.net.SocketTimeoutException("Read timed out")));
    });

    verify(run.response).setStatus(HttpServletResponse.SC_BAD_GATEWAY);
    assertEquals(FiscalAeatSubmissionSupport.ERR_AEAT_UNCONFIRMED,
        run.body.getString("errorCode"));
    assertOneConnectionFailurePresentationRow(run);
  }

  /**
   * ETP-5716: a REAL filing that could not connect is {@code 502 AEAT_UNAVAILABLE} and leaves
   * exactly one presentation row, {@code CONNECTION_FAILURE} — the attempt-log twin of
   * {@link #testHandleSubmit_productionConnectFailure_isUnavailableAndStoresNoIncident}.
   */
  @Test
  public void testHandleSubmit_productionConnectFailure_leavesOneConnectionFailureRow()
      throws Exception {
    SubmitRun run = submit(PRODUCTION_REQUEST, new SubmitRun(), (service, ctx) -> {
      when(service.hasOrgCertificate(any())).thenReturn(true);
      when(service.submitValidation(eq("303"), anyString(), anyString(), anyString(),
          anyString())).thenReturn(validatorResult(true));
      when(service.submitProduction(any())).thenThrow(
          new OBException("refused", new java.net.ConnectException("Connection refused")));
    });

    verify(run.response).setStatus(HttpServletResponse.SC_BAD_GATEWAY);
    assertEquals(FiscalAeatSubmissionSupport.ERR_AEAT_UNAVAILABLE,
        run.body.getString("errorCode"));
    assertOneConnectionFailurePresentationRow(run);
  }

  /** Validation ACCEPTED, then one presentation row — the only CONNECTION_FAILURE; draft kept. */
  private static void assertOneConnectionFailurePresentationRow(SubmitRun run) {
    verify(run.decl, never()).setDeclarationStatus(anyString());
    List<FiscalAeatValidationOutcome> rows = run.attemptRows(2);
    assertEquals(Path.PRE_SUBMISSION_VALIDATION, rows.get(0).path());
    assertEquals(Outcome.ACCEPTED, rows.get(0).outcome());
    assertEquals(Path.DIRECT_SUBMISSION, rows.get(1).path());
    assertEquals(Outcome.CONNECTION_FAILURE, rows.get(1).outcome());
    assertFalse(rows.get(1).testMode());
    assertEquals(1, rows.stream().filter(r -> r.outcome() == Outcome.CONNECTION_FAILURE).count());
  }

  /**
   * DIR-04 (ETP-5716): each half of the presenter is required on its own — a missing, empty or
   * whitespace-only NIF or name (the other half valid) is {@code 400 MISSING_PRESENTER} before
   * the AEAT is called, in a validation run and in a real filing alike.
   */
  @Test
  public void testHandleSubmit_eachBlankPresenterHalfIs400InBothModes() throws Exception {
    String[][] presenters = {
        { "", "ACME SA" }, { "   ", "ACME SA" }, { "\t", "ACME SA" },
        { "B12345678", "" }, { "B12345678", "   " }, { "B12345678", "\t" } };
    for (boolean testMode : new boolean[] { true, false }) {
      for (String[] p : presenters) {
        String body = new JSONObject().put("testMode", testMode)
            .put("presenterNif", p[0]).put("presenterName", p[1]).toString();

        SubmitRun run = submit(body, new SubmitRun(), (service, ctx) ->
            when(service.hasOrgCertificate(any())).thenReturn(true));

        String label = "testMode=" + testMode + " nif='" + p[0] + "' name='" + p[1] + "'";
        verify(run.response).setStatus(HttpServletResponse.SC_BAD_REQUEST);
        assertEquals(label, "MISSING_PRESENTER", run.body.getString("errorCode"));
        run.assertTheAeatWasNeverCalled();
      }
    }
  }

  private static FiscalDecl matchingDecl(String clientId, String orgId) {
    FiscalDecl decl = mock(FiscalDecl.class);
    Client client = mock(Client.class);
    when(client.getId()).thenReturn(clientId);
    Organization org = mock(Organization.class);
    when(org.getId()).thenReturn(orgId);
    when(decl.getClient()).thenReturn(client);
    when(decl.getOrganization()).thenReturn(org);
    return decl;
  }

  /**
   * ETP-5725 (reopened QA review, Blocker B1) — stubs {@code obDal.createQuery(ENTITY_FISCAL_DECL,
   * ...)} (the shared {@code naturalKeyQuery} helper {@code AbstractFiscalHandler
   * #guardCorrectiveConsistency} funnels through, now called from {@code
   * Fiscal303SubmissionSupport#handleSubmit} before every production/test-mode AEAT filing) to
   * report NO sibling declarations at all — matching the implicit single-declaration assumption
   * every pre-existing {@code handleSubmit} test in this file already made. Mirrors {@code
   * FiscalDeclCrudHandlerTest#stubNoSiblings}; duplicated rather than shared across test classes
   * because the two mock {@code OBDal} independently within their own try-with-resources scopes.
   */
  @SuppressWarnings("unchecked")
  private static void stubNoSiblingDeclarations(OBDal obDal) {
    OBQuery<BaseOBObject> query = mock(OBQuery.class);
    when(obDal.createQuery(eq(FiscalDeclCrudHandler.ENTITY_FISCAL_DECL), anyString()))
        .thenReturn(query);
    when(query.list()).thenReturn(Collections.emptyList());
  }

  /**
   * Mocks the {@link NeoAttachmentsHelper} static façade so {@code attachJustificante} (invoked
   * from either {@code attachTestJustificante} or {@code persistSuccessfulSubmission}) resolves a
   * fixed table/tab id and hands out the given {@link AttachImplementationManager} mock instead of
   * hitting the real DB / Weld container — letting tests observe {@code upload(...)} calls instead
   * of the method silently degrading to a no-op (best-effort, per {@code attachJustificante}
   * javadoc) as it does in tests that don't mock this class.
   */
  private static MockedStatic<NeoAttachmentsHelper> mockAttachInfra(AttachImplementationManager aim) {
    MockedStatic<NeoAttachmentsHelper> attachMock = mockStatic(NeoAttachmentsHelper.class);
    attachMock.when(() -> NeoAttachmentsHelper.resolveTableId(anyString())).thenReturn("table-1");
    attachMock.when(() -> NeoAttachmentsHelper.resolveTabId(anyString(), any())).thenReturn("tab-1");
    attachMock.when(NeoAttachmentsHelper::getAttachManager).thenReturn(aim);
    return attachMock;
  }

  private static MockedStatic<OBContext> mockContext(String clientId, String orgId) {
    MockedStatic<OBContext> ctxMock = mockStatic(OBContext.class);
    OBContext context = mock(OBContext.class);
    Client contextClient = mock(Client.class);
    when(contextClient.getId()).thenReturn(clientId);
    Organization contextOrg = mock(Organization.class);
    when(contextOrg.getId()).thenReturn(orgId);
    when(context.getCurrentClient()).thenReturn(contextClient);
    when(context.getCurrentOrganization()).thenReturn(contextOrg);
    ctxMock.when(OBContext::getOBContext).thenReturn(context);
    return ctxMock;
  }

  private static HttpServletRequest requestFor(String year, String period, String declId,
      String jsonBody) throws IOException {
    return requestFor(year, period, declId, jsonBody, Collections.emptyMap());
  }

  /**
   * Same as {@link #requestFor(String, String, String, String)} but also stubs {@code
   * getParameterMap()} with the given extra AEAT params — exercised by the {@code
   * generateElectronicFile} param-forwarding tests below. {@code getParameterMap()} is stubbed
   * unconditionally (even to an empty map) because {@code generateElectronicFile} always calls
   * it; an unstubbed Mockito mock would return {@code null} there and NPE on {@code entrySet()}.
   *
   * <p>ETP-5187: also defaults {@code getParameter("tipo")} to {@code "D"}, one of
   * {@link Fiscal303BoxesHandler}'s {@code VALID_DECL_TYPES}. Before ETP-5187's
   * {@code resolveDeclType} hardening, an unstubbed (null) {@code tipo} silently defaulted to
   * {@code "N"} downstream; now it is rejected outright with {@code INVALID_DECL_TYPE}, which is
   * correct/intentional for real callers but was breaking every test in this file that predates
   * that hardening and never had a reason to care about {@code tipo} resolution itself (that
   * behavior is covered on its own by {@code Fiscal303BoxesHandlerTest#testResolveDeclType_*}).
   * Tests that stub {@code req.getParameter("tipo")} themselves after calling this factory
   * override this default, since Mockito keeps the most recent stub for a given invocation.
   */
  private static HttpServletRequest requestFor(String year, String period, String declId,
      String jsonBody, Map<String, String[]> extraParams) throws IOException {
    HttpServletRequest req = mock(HttpServletRequest.class);
    when(req.getParameter("year")).thenReturn(year);
    when(req.getParameter("period")).thenReturn(period);
    when(req.getParameter("id")).thenReturn(declId);
    when(req.getParameter("tipo")).thenReturn("D");
    when(req.getReader()).thenReturn(new BufferedReader(new StringReader(jsonBody)));
    when(req.getParameterMap()).thenReturn(extraParams);
    return req;
  }

  private static HttpServletResponse responseCapturing(StringWriter capturedBody)
      throws IOException {
    HttpServletResponse res = mock(HttpServletResponse.class);
    when(res.getWriter()).thenReturn(new PrintWriter(capturedBody));
    return res;
  }
}
