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
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.concurrent.atomic.AtomicReference;

import javax.servlet.http.HttpServletResponse;

import org.hibernate.Session;
import org.junit.After;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.openbravo.advpaymentmngt.ProcessInvoiceUtil;
import org.openbravo.base.exception.OBException;
import org.openbravo.base.secureApp.VariablesSecureApp;
import org.openbravo.base.weld.WeldUtils;
import org.openbravo.dal.service.OBDal;
import org.openbravo.erpCommon.utility.OBError;
import org.openbravo.model.ad.ui.Process;

/**
 * Unit tests for {@link InvoiceCompletionService} (ETP-5381).
 *
 * <p>This class holds the completion logic that used to live inside
 * {@code AbstractInvoiceHeaderHandler.completeInvoiceIfNeeded}; the tests below are the
 * behavioral contract of that logic, now asserted directly on the extracted service.
 * {@code AbstractInvoiceHeaderHandlerTest} keeps its own copies of the same scenarios, but
 * there they assert the <em>delegation</em> from the handler — they are not duplicates.
 *
 * <p>Everything is exercised with {@link MockedStatic}: no CDI container, no database.
 *
 * <p>ETP-6365: every completion run here hands its status before and its answer to
 * {@link CurrencyConversionKpiTelemetry#invoiceCompleted} exactly once (the single emission point
 * of {@code backend_foreign_currency_invoice_completed}), and none when the completion is refused
 * by a plan quota or fails; the answer is returned unchanged.
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceCompletionService
 */
public class InvoiceCompletionServiceTest {

  private static final String PROCESS_ID_COMPLETE_INVOICE = "111";

  /** Builds a success {@link OBError}, the shape {@code ProcessInvoiceUtil} returns when the
   * document was completed. */
  private static OBError successResult(String message) {
    OBError result = new OBError();
    result.setType("Success");
    result.setTitle("Success");
    result.setMessage(message);
    return result;
  }

  /**
   * ETP-6361: the refusal also carries the AD message keys the process named (here the period key,
   * recognised by {@code NeoProcessService.translateClassicResult}), so a caller that records the
   * reason can publish an identity instead of prose. Still an {@link OBException}.
   */
  @Test
  public void completeInvoiceOrThrow_businessErrorWithKey_carriesTheMessageKeys() {
    ProcessInvoiceUtil processInvoiceUtil = mock(ProcessInvoiceUtil.class);
    when(processInvoiceUtil.process(
        eq("inv-throw-key"), eq("CO"), eq(""), eq(""), eq(""), any(), any()))
        .thenReturn(errorResult("@PeriodNotAvailable@"));

    try (MockedStatic<NeoDefaultsService> defaultsMock = Mockito.mockStatic(NeoDefaultsService.class);
        MockedStatic<WeldUtils> weldMock = Mockito.mockStatic(WeldUtils.class);
        MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {

      defaultsMock.when(() -> NeoDefaultsService.buildVariablesSecureApp(any()))
          .thenReturn(new VariablesSecureApp("u", "c", "o", "r", "en_US"));
      weldMock.when(() -> WeldUtils.getInstanceFromStaticBeanManager(ProcessInvoiceUtil.class))
          .thenReturn(processInvoiceUtil);

      OBDal dal = mockDal();
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      when(dal.get(Process.class, PROCESS_ID_COMPLETE_INVOICE)).thenReturn(mock(Process.class));

      try {
        InvoiceCompletionService.completeInvoiceOrThrow("inv-throw-key", null);
        fail("A business rejection must abort the caller, not return normally");
      } catch (InvoiceCompletionService.CompletionRefusal e) {
        assertTrue("The refusal is still an OBException", e instanceof OBException);
        assertTrue("The period key must travel with the refusal: " + e.messageKeys(),
            e.messageKeys().contains("PeriodNotAvailable"));
      }
    }
  }

  /**
   * ETP-6520 on top of ETP-6361: the {@link InvoiceCompletionService.CompletionRefusal} thrown by
   * {@code completeInvoiceOrThrow} is raised AFTER the service discarded the transaction, so a
   * creation handler that only maps the exception to a 400 still ends rolled back (once, and never
   * committed).
   */
  @Test
  public void completeInvoiceOrThrow_aCompletionRefusal_endsRolledBackAndNeverCommitted() {
    ProcessInvoiceUtil processInvoiceUtil = mock(ProcessInvoiceUtil.class);
    when(processInvoiceUtil.process(
        eq("inv-throw-rb"), eq("CO"), eq(""), eq(""), eq(""), any(), any()))
        .thenReturn(errorResult("@PeriodNotAvailable@"));

    try (MockedStatic<NeoDefaultsService> defaultsMock = Mockito.mockStatic(NeoDefaultsService.class);
        MockedStatic<WeldUtils> weldMock = Mockito.mockStatic(WeldUtils.class);
        MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {

      defaultsMock.when(() -> NeoDefaultsService.buildVariablesSecureApp(any()))
          .thenReturn(new VariablesSecureApp("u", "c", "o", "r", "en_US"));
      weldMock.when(() -> WeldUtils.getInstanceFromStaticBeanManager(ProcessInvoiceUtil.class))
          .thenReturn(processInvoiceUtil);
      OBDal dal = mockDal();
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      when(dal.get(Process.class, PROCESS_ID_COMPLETE_INVOICE)).thenReturn(mock(Process.class));

      try {
        InvoiceCompletionService.completeInvoiceOrThrow("inv-throw-rb", null);
        fail("A business rejection must abort the caller, not return normally");
      } catch (InvoiceCompletionService.CompletionRefusal e) {
        assertTrue(e.messageKeys().contains("PeriodNotAvailable"));
      }

      verify(dal, Mockito.times(1)).rollbackAndClose();
      verify(dal, Mockito.never()).commitAndClose();
    }
  }

  /** Builds a business-error {@link OBError}, the shape returned when a rule rejects completion. */
  private static OBError errorResult(String message) {
    OBError result = new OBError();
    result.setType("Error");
    result.setTitle("Error");
    result.setMessage(message);
    return result;
  }

  /**
   * An {@link OBDal} mock with a session: the completion flushes and clears it before running the
   * process (ETP-6414). Stubbed outside any {@code thenReturn(...)} so it is never nested stubbing.
   */
  private static OBDal mockDal() {
    OBDal dal = mock(OBDal.class);
    Session session = mock(Session.class);
    when(dal.getSession()).thenReturn(session);
    return dal;
  }

  /**
   * A blank invoice id is rejected before any CDI lookup or DB access is attempted: the caller
   * lost the id (the entity is detached after completion, so this is a real failure mode), and
   * running the process without one would be meaningless.
   */
  @Test
  public void completeInvoice_blankInvoiceId_returns400NoWeldLookup() {
    try (MockedStatic<WeldUtils> weldMock = Mockito.mockStatic(WeldUtils.class)) {
      NeoResponse result = InvoiceCompletionService.completeInvoice("", null);

      assertNotNull(result);
      assertEquals(HttpServletResponse.SC_BAD_REQUEST, result.getHttpStatus());
      assertTrue(result.getBody().toString().contains("Missing invoice record id for completion"));
      weldMock.verifyNoInteractions();
    }
  }

  /** Same guard for a null id — {@code StringUtils.isBlank} covers both. */
  @Test
  public void completeInvoice_nullInvoiceId_returns400() {
    NeoResponse result = InvoiceCompletionService.completeInvoice(null, null);

    assertNotNull(result);
    assertEquals(HttpServletResponse.SC_BAD_REQUEST, result.getHttpStatus());
  }

  /**
   * Happy path: obtains {@link ProcessInvoiceUtil} through
   * {@link WeldUtils#getInstanceFromStaticBeanManager} (never {@code new}, or the
   * {@code ProcessInvoiceHook} chain would be empty), calls {@code process(...)} with the exact
   * argument tuple the classic path uses — id, {@code "CO"}, and three empty strings for the
   * void-date/supplier-reference params that {@code ProcessInvoiceUtil} dereferences
   * unconditionally — and translates a success {@link OBError} into a 200.
   */
  @Test
  public void completeInvoice_success_invokesProcessInvoiceUtilAndReturnsOk() {
    VariablesSecureApp vars = new VariablesSecureApp("u", "c", "o", "r", "en_US");
    ProcessInvoiceUtil processInvoiceUtil = mock(ProcessInvoiceUtil.class);
    when(processInvoiceUtil.process(
        eq("inv-ok"), eq("CO"), eq(""), eq(""), eq(""), any(), any()))
        .thenReturn(successResult("Document completed"));

    try (MockedStatic<NeoDefaultsService> defaultsMock = Mockito.mockStatic(NeoDefaultsService.class);
        MockedStatic<WeldUtils> weldMock = Mockito.mockStatic(WeldUtils.class);
        MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {

      defaultsMock.when(() -> NeoDefaultsService.buildVariablesSecureApp(any())).thenReturn(vars);
      weldMock.when(() -> WeldUtils.getInstanceFromStaticBeanManager(ProcessInvoiceUtil.class))
          .thenReturn(processInvoiceUtil);

      OBDal dal = mockDal();
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      when(dal.get(Process.class, PROCESS_ID_COMPLETE_INVOICE)).thenReturn(mock(Process.class));

      NeoResponse result = InvoiceCompletionService.completeInvoice("inv-ok", null);

      assertNotNull(result);
      assertEquals(HttpServletResponse.SC_OK, result.getHttpStatus());
      verify(processInvoiceUtil).process(
          eq("inv-ok"), eq("CO"), eq(""), eq(""), eq(""), eq(vars), any());
    }
  }

  /**
   * A business-rule rejection inside {@code ProcessInvoiceUtil} (or one of its hooks) comes back
   * as an {@code Error}-typed {@link OBError} and must become a 400 carrying the translated
   * message — the text the user is shown, so it must not be swallowed.
   */
  @Test
  public void completeInvoice_errorOBError_returns400WithMessage() {
    ProcessInvoiceUtil processInvoiceUtil = mock(ProcessInvoiceUtil.class);
    when(processInvoiceUtil.process(
        eq("inv-err"), eq("CO"), eq(""), eq(""), eq(""), any(), any()))
        .thenReturn(errorResult("BP currency is not set"));

    try (MockedStatic<NeoDefaultsService> defaultsMock = Mockito.mockStatic(NeoDefaultsService.class);
        MockedStatic<WeldUtils> weldMock = Mockito.mockStatic(WeldUtils.class);
        MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {

      defaultsMock.when(() -> NeoDefaultsService.buildVariablesSecureApp(any()))
          .thenReturn(new VariablesSecureApp("u", "c", "o", "r", "en_US"));
      weldMock.when(() -> WeldUtils.getInstanceFromStaticBeanManager(ProcessInvoiceUtil.class))
          .thenReturn(processInvoiceUtil);

      OBDal dal = mockDal();
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      when(dal.get(Process.class, PROCESS_ID_COMPLETE_INVOICE)).thenReturn(mock(Process.class));

      NeoResponse result = InvoiceCompletionService.completeInvoice("inv-err", null);

      assertNotNull(result);
      assertEquals(HttpServletResponse.SC_BAD_REQUEST, result.getHttpStatus());
      assertTrue(result.getBody().toString().contains("BP currency is not set"));
    }
  }

  /**
   * ETP-5577: the core period refusal reaches this class already translated (and its AD_PInstance
   * rolled back), so the response must still carry {@code messageKeys: ["PeriodNotAvailable"]} —
   * the SPA keys its "open the period" action on it. Any other rejection carries no key.
   */
  @Test
  public void completeInvoice_periodNotOpen_publishesPeriodNotAvailableKey() throws Exception {
    assertEquals("[\"PeriodNotAvailable\"]",
        completeWithError("El Periodo no existe o no está abierto").getBody()
            .getJSONArray("messageKeys").toString());
    assertTrue(!completeWithError("BP currency is not set").getBody().has("messageKeys"));
  }

  private static NeoResponse completeWithError(String translatedMessage) {
    ProcessInvoiceUtil processInvoiceUtil = mock(ProcessInvoiceUtil.class);
    when(processInvoiceUtil.process(
        eq("inv-period"), eq("CO"), eq(""), eq(""), eq(""), any(), any()))
        .thenReturn(errorResult(translatedMessage));

    try (MockedStatic<NeoDefaultsService> defaultsMock = Mockito.mockStatic(NeoDefaultsService.class);
        MockedStatic<WeldUtils> weldMock = Mockito.mockStatic(WeldUtils.class);
        MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class);
        MockedStatic<com.etendoerp.go.schemaforge.util.NeoMessageTranslator> translator =
            Mockito.mockStatic(com.etendoerp.go.schemaforge.util.NeoMessageTranslator.class,
                Mockito.CALLS_REAL_METHODS)) {

      defaultsMock.when(() -> NeoDefaultsService.buildVariablesSecureApp(any()))
          .thenReturn(new VariablesSecureApp("u", "c", "o", "r", "es_ES"));
      weldMock.when(() -> WeldUtils.getInstanceFromStaticBeanManager(ProcessInvoiceUtil.class))
          .thenReturn(processInvoiceUtil);
      translator.when(() -> com.etendoerp.go.schemaforge.util.NeoMessageTranslator
          .recognizeMessageKeys(eq("El Periodo no existe o no está abierto"), any()))
          .thenReturn(java.util.List.of("PeriodNotAvailable"));

      OBDal dal = mockDal();
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      when(dal.get(Process.class, PROCESS_ID_COMPLETE_INVOICE)).thenReturn(mock(Process.class));

      NeoResponse result = InvoiceCompletionService.completeInvoice("inv-period", null);
      assertEquals(HttpServletResponse.SC_BAD_REQUEST, result.getHttpStatus());
      return result;
    }
  }

  /**
   * AD_Process 111 missing is a broken installation, not a user error: the completion may well
   * have run, so the response must be a 500 rather than a 400 that invites a retry.
   */
  @Test
  public void completeInvoice_processRecordMissing_returns500() {
    ProcessInvoiceUtil processInvoiceUtil = mock(ProcessInvoiceUtil.class);
    when(processInvoiceUtil.process(
        eq("inv-noproc"), eq("CO"), eq(""), eq(""), eq(""), any(), any()))
        .thenReturn(successResult("Document completed"));

    try (MockedStatic<NeoDefaultsService> defaultsMock = Mockito.mockStatic(NeoDefaultsService.class);
        MockedStatic<WeldUtils> weldMock = Mockito.mockStatic(WeldUtils.class);
        MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {

      defaultsMock.when(() -> NeoDefaultsService.buildVariablesSecureApp(any()))
          .thenReturn(new VariablesSecureApp("u", "c", "o", "r", "en_US"));
      weldMock.when(() -> WeldUtils.getInstanceFromStaticBeanManager(ProcessInvoiceUtil.class))
          .thenReturn(processInvoiceUtil);

      OBDal dal = mockDal();
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      when(dal.get(Process.class, PROCESS_ID_COMPLETE_INVOICE)).thenReturn(null);

      NeoResponse result = InvoiceCompletionService.completeInvoice("inv-noproc", null);

      assertNotNull(result);
      assertEquals(HttpServletResponse.SC_INTERNAL_SERVER_ERROR, result.getHttpStatus());
      assertTrue(result.getBody().toString().contains("Completion process configuration missing"));
    }
  }

  /**
   * Any unexpected exception (Weld unavailable, session gone) is caught and reported as a 500 —
   * never propagated, so the calling handler's own error mapping stays authoritative.
   */
  @Test
  public void completeInvoice_unexpectedException_returns500() {
    try (MockedStatic<NeoDefaultsService> defaultsMock = Mockito.mockStatic(NeoDefaultsService.class)) {
      defaultsMock.when(() -> NeoDefaultsService.buildVariablesSecureApp(any()))
          .thenThrow(new RuntimeException("session unavailable"));

      NeoResponse result = InvoiceCompletionService.completeInvoice("inv-boom", null);

      assertNotNull(result);
      assertEquals(HttpServletResponse.SC_INTERNAL_SERVER_ERROR, result.getHttpStatus());
      assertTrue(result.getBody().toString().contains("session unavailable"));
    }
  }

  /**
   * The creation flows flush line changes whose triggers rewrite {@code C_InvoiceTax}, leaving a
   * stale {@code InvoiceTax} in the session; the process then failed on it ("No row with the given
   * identifier exists") and rolled the creation back. The session must be flushed and cleared
   * before anything else touches the invoice (the Verifactu native UPDATE included) and before the
   * process runs.
   */
  @Test
  public void completeInvoiceOrThrow_flushesAndClearsSessionBeforeTheProcess() {
    RectificativeSupport.setColumnPresentForTests(false);
    ProcessInvoiceUtil processInvoiceUtil = mock(ProcessInvoiceUtil.class);
    when(processInvoiceUtil.process(
        eq("inv-stale-tax"), eq("CO"), eq(""), eq(""), eq(""), any(), any()))
        .thenReturn(successResult("Document completed"));
    Session session = mock(Session.class);
    Connection conn = mock(Connection.class);

    try (MockedStatic<NeoDefaultsService> defaultsMock = Mockito.mockStatic(NeoDefaultsService.class);
        MockedStatic<WeldUtils> weldMock = Mockito.mockStatic(WeldUtils.class);
        MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {

      defaultsMock.when(() -> NeoDefaultsService.buildVariablesSecureApp(any()))
          .thenReturn(new VariablesSecureApp("u", "c", "o", "r", "en_US"));
      weldMock.when(() -> WeldUtils.getInstanceFromStaticBeanManager(ProcessInvoiceUtil.class))
          .thenReturn(processInvoiceUtil);
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      when(dal.getSession()).thenReturn(session);
      when(dal.getConnection()).thenReturn(conn);
      when(dal.get(Process.class, PROCESS_ID_COMPLETE_INVOICE)).thenReturn(mock(Process.class));

      InvoiceCompletionService.completeInvoiceOrThrow("inv-stale-tax", null);

      InOrder order = Mockito.inOrder(dal, session, processInvoiceUtil);
      order.verify(dal).flush();
      order.verify(session).clear();
      // every read of the invoice comes after the clear: the KPI status read (ETP-6365) and the
      // Verifactu native UPDATE both take the connection
      order.verify(dal, atLeastOnce()).getConnection();
      order.verify(processInvoiceUtil).process(
          eq("inv-stale-tax"), eq("CO"), eq(""), eq(""), eq(""), any(), any());
    }
  }

  // ── completeInvoiceOrThrow ───────────────────────────────────────────────────

  /**
   * The throwing variant used by the creation handlers: a 400 (business rejection) becomes an
   * {@link OBException} carrying the same message, which those handlers already map to a 400.
   * Throwing is what guarantees the caller cannot build a success payload for a rolled-back
   * invoice.
   */
  @Test
  public void completeInvoiceOrThrow_businessError_throwsOBExceptionWithMessage() {
    ProcessInvoiceUtil processInvoiceUtil = mock(ProcessInvoiceUtil.class);
    when(processInvoiceUtil.process(
        eq("inv-throw-err"), eq("CO"), eq(""), eq(""), eq(""), any(), any()))
        .thenReturn(errorResult("Period is closed"));

    try (MockedStatic<NeoDefaultsService> defaultsMock = Mockito.mockStatic(NeoDefaultsService.class);
        MockedStatic<WeldUtils> weldMock = Mockito.mockStatic(WeldUtils.class);
        MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {

      defaultsMock.when(() -> NeoDefaultsService.buildVariablesSecureApp(any()))
          .thenReturn(new VariablesSecureApp("u", "c", "o", "r", "en_US"));
      weldMock.when(() -> WeldUtils.getInstanceFromStaticBeanManager(ProcessInvoiceUtil.class))
          .thenReturn(processInvoiceUtil);

      OBDal dal = mockDal();
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      when(dal.get(Process.class, PROCESS_ID_COMPLETE_INVOICE)).thenReturn(mock(Process.class));

      try {
        InvoiceCompletionService.completeInvoiceOrThrow("inv-throw-err", null);
        fail("A business rejection must abort the caller, not return normally");
      } catch (OBException e) {
        assertTrue("The business message must survive the translation to an exception",
            String.valueOf(e.getMessage()).contains("Period is closed"));
      }
    }
  }

  /** A 500 (infrastructure) must NOT surface as an {@code OBException}: the creation handlers map
   * {@code OBException} to a 400, which would mislabel an infrastructure failure as a user error. */
  @Test
  public void completeInvoiceOrThrow_infrastructureFailure_throwsIllegalStateException() {
    try (MockedStatic<NeoDefaultsService> defaultsMock = Mockito.mockStatic(NeoDefaultsService.class)) {
      defaultsMock.when(() -> NeoDefaultsService.buildVariablesSecureApp(any()))
          .thenThrow(new RuntimeException("weld down"));

      try {
        InvoiceCompletionService.completeInvoiceOrThrow("inv-infra", null);
        fail("An infrastructure failure must abort the caller");
      } catch (OBException e) {
        fail("An infrastructure failure must not be reported as a business error: " + e.getMessage());
      } catch (IllegalStateException e) {
        // The cause must survive. extractMessage() reads both body shapes on purpose: the 400
        // business path comes from NeoProcessService.translateClassicResult, which puts "message"
        // at the top level, while NeoResponse.error(int, String) nests it under
        // {"error":{"message":...}}. Reading only the top level flattened every infrastructure
        // failure to the generic fallback, losing the reason on exactly the errors worth
        // diagnosing (ETP-5381).
        assertTrue("The underlying cause must survive the translation to an exception: " + e.getMessage(),
            String.valueOf(e.getMessage()).contains("weld down"));
      }
    }
  }

  /** A successful completion returns silently so the caller can go on building its 201 payload. */
  @Test
  public void completeInvoiceOrThrow_success_doesNotThrow() {
    ProcessInvoiceUtil processInvoiceUtil = mock(ProcessInvoiceUtil.class);
    when(processInvoiceUtil.process(
        eq("inv-throw-ok"), eq("CO"), eq(""), eq(""), eq(""), any(), any()))
        .thenReturn(successResult("Document completed"));

    try (MockedStatic<NeoDefaultsService> defaultsMock = Mockito.mockStatic(NeoDefaultsService.class);
        MockedStatic<WeldUtils> weldMock = Mockito.mockStatic(WeldUtils.class);
        MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {

      defaultsMock.when(() -> NeoDefaultsService.buildVariablesSecureApp(any()))
          .thenReturn(new VariablesSecureApp("u", "c", "o", "r", "en_US"));
      weldMock.when(() -> WeldUtils.getInstanceFromStaticBeanManager(ProcessInvoiceUtil.class))
          .thenReturn(processInvoiceUtil);

      OBDal dal = mockDal();
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      when(dal.get(Process.class, PROCESS_ID_COMPLETE_INVOICE)).thenReturn(mock(Process.class));

      InvoiceCompletionService.completeInvoiceOrThrow("inv-throw-ok", null);

      verify(processInvoiceUtil).process(
          eq("inv-throw-ok"), eq("CO"), eq(""), eq(""), eq(""), any(), any());
    }
  }

  // ── populateVerifactuFieldsFromDocType (ETP-5745 CP-21) ─────────────────────

  @After
  public void tearDownRectificativeFlag() {
    RectificativeSupport.setColumnPresentForTests(null);
  }

  /**
   * Invokes the private {@code populateVerifactuFieldsFromDocType(String)} directly via
   * reflection — the same pattern already used elsewhere in this test suite for a
   * private/package method with no lighter public entry point — and captures the SQL text handed
   * to {@code conn.prepareStatement} for the main {@code UPDATE c_invoice} statement.
   *
   * @param isRectificative the value the method's own {@code em_etsg_isrectificative} lookup
   *     query answers
   * @return the captured {@code UPDATE} SQL text
   */
  private static String invokeAndCaptureUpdateSql(boolean isRectificative) throws Exception {
    RectificativeSupport.setColumnPresentForTests(true);
    Method method = InvoiceCompletionService.class
        .getDeclaredMethod("populateVerifactuFieldsFromDocType", String.class);
    method.setAccessible(true);

    Connection conn = mock(Connection.class);

    // isTargetDocTypeRectificative: SELECT dt.em_etsg_isrectificative FROM c_invoice i JOIN c_doctype ...
    PreparedStatement rectifPs = mock(PreparedStatement.class);
    ResultSet rectifRs = mock(ResultSet.class);
    when(rectifPs.executeQuery()).thenReturn(rectifRs);
    when(rectifRs.next()).thenReturn(true);
    when(rectifRs.getString(1)).thenReturn(isRectificative ? "Y" : "N");
    when(conn.prepareStatement(argThat(
            sql -> sql != null && sql.contains("em_etsg_isrectificative"))))
        .thenReturn(rectifPs);

    // The main UPDATE — only the SQL text matters here; executeUpdate() returns 0.
    PreparedStatement updatePs = mock(PreparedStatement.class);
    when(updatePs.executeUpdate()).thenReturn(0);
    when(conn.prepareStatement(argThat(sql -> sql != null && sql.startsWith("UPDATE c_invoice"))))
        .thenReturn(updatePs);

    try (MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      when(dal.getConnection()).thenReturn(conn);

      method.invoke(null, "inv-verifactu");
    }

    org.mockito.ArgumentCaptor<String> sqlCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
    verify(conn, Mockito.atLeastOnce()).prepareStatement(sqlCaptor.capture());
    return sqlCaptor.getAllValues().stream()
        .filter(sql -> sql.startsWith("UPDATE c_invoice"))
        .findFirst()
        .orElseThrow(() -> new AssertionError("UPDATE c_invoice was never prepared"));
  }

  /**
   * ETP-5745 CP-21: the THIRD place (after {@code InvoiceCalloutHelper} and
   * {@code SalesRectificativeFiscalDefaults}) found copying a DocType-configured VERI*FACTU code
   * onto a rectificative invoice. When the invoice's own document type IS rectificative,
   * {@code em_etvfac_inv_type} must be reassigned to itself (a no-op), never to the DocType's
   * {@code dt.em_etvfac_inv_type}.
   */
  @Test
  public void populateVerifactuFieldsFromDocType_rectificativeInvoice_neverCopiesDocTypeInvType()
      throws Exception {
    String updateSql = invokeAndCaptureUpdateSql(true);

    assertTrue("rectificative invoice: em_etvfac_inv_type must be a no-op self-assignment",
        updateSql.contains("em_etvfac_inv_type       = i.em_etvfac_inv_type,"));
    assertFalse("must not reference the DocType's own configured code",
        updateSql.contains("dt.em_etvfac_inv_type"));
  }

  /** The original (correct, unrelated-to-the-bug) behavior is preserved for a normal invoice. */
  @Test
  public void populateVerifactuFieldsFromDocType_nonRectificativeInvoice_stillCopiesDocTypeInvType()
      throws Exception {
    String updateSql = invokeAndCaptureUpdateSql(false);

    assertTrue("a normal invoice may still pick up the DocType's configured code",
        updateSql.contains("COALESCE(i.em_etvfac_inv_type, dt.em_etvfac_inv_type)"));
  }

  /**
   * Fail-SAFE control: when the rectificative flag cannot be resolved (e.g. SIF General not
   * installed — {@code RectificativeSupport#isColumnPresent} false),
   * {@code isTargetDocTypeRectificative} short-circuits to {@code false} rather than throwing or
   * guessing, so the legacy COALESCE copy STILL runs — correct, since without the column no
   * DocType can ever be flagged rectificative in the first place, so there is nothing to skip.
   * This is the one case in this test class where the copy is NOT skipped.
   */
  @Test
  public void populateVerifactuFieldsFromDocType_rectificativeColumnAbsent_stillCopiesDocTypeInvType()
      throws Exception {
    RectificativeSupport.setColumnPresentForTests(false);
    Method method = InvoiceCompletionService.class
        .getDeclaredMethod("populateVerifactuFieldsFromDocType", String.class);
    method.setAccessible(true);

    Connection conn = mock(Connection.class);
    PreparedStatement updatePs = mock(PreparedStatement.class);
    when(updatePs.executeUpdate()).thenReturn(0);
    when(conn.prepareStatement(argThat(sql -> sql != null && sql.startsWith("UPDATE c_invoice"))))
        .thenReturn(updatePs);

    try (MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      when(dal.getConnection()).thenReturn(conn);

      method.invoke(null, "inv-no-sifgeneral");
    }

    // isColumnPresent()==false short-circuits isTargetDocTypeRectificative to false (not an
    // error), so the UPDATE still runs with the normal COALESCE copy — correct, since without
    // the column no DocType can ever be flagged rectificative in the first place.
    verify(conn).prepareStatement(argThat(sql ->
        sql != null && sql.contains("COALESCE(i.em_etvfac_inv_type, dt.em_etvfac_inv_type)")));
  }

  // ── ETP-6060: a plan quota refuses the completion ────────────────────────────

  /** What the process does when {@link InvoiceCompletionQuotaHook} refuses in its preProcess. */
  private static ProcessInvoiceUtil processRefusedByTheQuotaHook(String invoiceId) {
    ProcessInvoiceUtil processInvoiceUtil = mock(ProcessInvoiceUtil.class);
    when(processInvoiceUtil.process(eq(invoiceId), eq("CO"), eq(""), eq(""), eq(""), any(), any()))
        .thenAnswer(call -> {
          try (MockedStatic<NeoQuotaCreateCheck> check =
              Mockito.mockStatic(NeoQuotaCreateCheck.class);
              MockedStatic<org.openbravo.erpCommon.utility.OBMessageUtils> messages =
                  Mockito.mockStatic(org.openbravo.erpCommon.utility.OBMessageUtils.class)) {
            check.when(() -> NeoQuotaCreateCheck.requireAllowedStatusChange(any(), any(), any()))
                .thenThrow(new NeoQuotaCreateCheck.Refused(NeoResponse.error(403,
                    new org.codehaus.jettison.json.JSONObject().put("error",
                        new org.codehaus.jettison.json.JSONObject()
                            .put("code", "QUOTA_EXCEEDED")
                            .put("message", "Quota exceeded: Facturas (2/2 facturas)"))), null));
            return new InvoiceCompletionQuotaHook().preProcess(
                mock(org.openbravo.model.common.invoice.Invoice.class), "CO");
          }
        });
    return processInvoiceUtil;
  }

  /**
   * The hook's {@link OBError} would read as a 400 business rejection; the completion answers the
   * refusal's own 403 {@code QUOTA_EXCEEDED}, so the SPA shows the quota sentence and refreshes
   * the banner, and rolls the transaction back.
   */
  @Test
  public void completeInvoice_quotaRefusal_returns403QuotaExceeded() throws Exception {
    ProcessInvoiceUtil processInvoiceUtil = processRefusedByTheQuotaHook("inv-quota");

    try (MockedStatic<NeoDefaultsService> defaultsMock = Mockito.mockStatic(NeoDefaultsService.class);
        MockedStatic<WeldUtils> weldMock = Mockito.mockStatic(WeldUtils.class);
        MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {

      defaultsMock.when(() -> NeoDefaultsService.buildVariablesSecureApp(any()))
          .thenReturn(new VariablesSecureApp("u", "c", "o", "r", "en_US"));
      weldMock.when(() -> WeldUtils.getInstanceFromStaticBeanManager(ProcessInvoiceUtil.class))
          .thenReturn(processInvoiceUtil);
      OBDal dal = mockDal();
      dalMock.when(OBDal::getInstance).thenReturn(dal);

      NeoResponse result = InvoiceCompletionService.completeInvoice("inv-quota", null);

      assertEquals(403, result.getHttpStatus());
      assertEquals("QUOTA_EXCEEDED",
          result.getBody().getJSONObject("error").getString("code"));
      // Rolled back once, by the refusal's own path: the generic rollback of ETP-6520 must not
      // add a second one on top (the refusal is thrown, it is not an answer to discard).
      verify(dal, Mockito.times(1)).rollbackAndClose();
      assertEquals(null, InvoiceCompletionQuotaHook.takeRefusal());
    }
  }

  /** The creation handlers catch {@link NeoQuotaCreateCheck.Refused} and answer its 403. */
  @Test
  public void completeInvoiceOrThrow_quotaRefusal_throwsTheRefusal() {
    ProcessInvoiceUtil processInvoiceUtil = processRefusedByTheQuotaHook("inv-quota-throw");

    try (MockedStatic<NeoDefaultsService> defaultsMock = Mockito.mockStatic(NeoDefaultsService.class);
        MockedStatic<WeldUtils> weldMock = Mockito.mockStatic(WeldUtils.class);
        MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {

      defaultsMock.when(() -> NeoDefaultsService.buildVariablesSecureApp(any()))
          .thenReturn(new VariablesSecureApp("u", "c", "o", "r", "en_US"));
      weldMock.when(() -> WeldUtils.getInstanceFromStaticBeanManager(ProcessInvoiceUtil.class))
          .thenReturn(processInvoiceUtil);
      OBDal dal = mockDal();
      dalMock.when(OBDal::getInstance).thenReturn(dal);

      try {
        InvoiceCompletionService.completeInvoiceOrThrow("inv-quota-throw", null);
        fail("expected the quota refusal");
      } catch (NeoQuotaCreateCheck.Refused refused) {
        assertEquals(403, refused.response().getHttpStatus());
      }
    }
  }

  // ── ETP-6365: the Currency Conversion KPI hears every completion once ─────────

  /** Runs {@code body} with the completion's static collaborators stubbed around {@code util}. */
  private static void withCompletionMocks(ProcessInvoiceUtil util, Runnable body) {
    try (MockedStatic<NeoDefaultsService> defaultsMock = Mockito.mockStatic(NeoDefaultsService.class);
        MockedStatic<WeldUtils> weldMock = Mockito.mockStatic(WeldUtils.class);
        MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {
      defaultsMock.when(() -> NeoDefaultsService.buildVariablesSecureApp(any()))
          .thenReturn(new VariablesSecureApp("u", "c", "o", "r", "en_US"));
      weldMock.when(() -> WeldUtils.getInstanceFromStaticBeanManager(ProcessInvoiceUtil.class))
          .thenReturn(util);
      OBDal dal = mockDal();
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      Process process = mock(Process.class);
      when(dal.get(Process.class, PROCESS_ID_COMPLETE_INVOICE)).thenReturn(process);
      body.run();
    }
  }

  private static ProcessInvoiceUtil processAnswering(String invoiceId, OBError result) {
    ProcessInvoiceUtil util = mock(ProcessInvoiceUtil.class);
    when(util.process(eq(invoiceId), eq("CO"), eq(""), eq(""), eq(""), any(), any()))
        .thenReturn(result);
    return util;
  }

  @Test
  public void completeInvoice_reportsTheStatusBeforeAndItsOwnAnswerToTheKpiOnce() {
    ProcessInvoiceUtil util = processAnswering("inv-kpi", successResult("Document completed"));
    AtomicReference<NeoResponse> returned = new AtomicReference<>();

    try (MockedStatic<CurrencyConversionKpiTelemetry> kpi =
        Mockito.mockStatic(CurrencyConversionKpiTelemetry.class)) {
      kpi.when(() -> CurrencyConversionKpiTelemetry.statusBeforeCompletion("inv-kpi"))
          .thenReturn("DR");

      withCompletionMocks(util,
          () -> returned.set(InvoiceCompletionService.completeInvoice("inv-kpi", null)));

      ArgumentCaptor<NeoResponse> heard = ArgumentCaptor.forClass(NeoResponse.class);
      kpi.verify(() -> CurrencyConversionKpiTelemetry.invoiceCompleted(eq("inv-kpi"), eq("DR"),
          heard.capture()), Mockito.times(1));
      assertEquals(HttpServletResponse.SC_OK, returned.get().getHttpStatus());
      assertSame("the answer is returned unchanged", heard.getValue(), returned.get());
    }
  }

  /** The create-and-complete flows go through the same single emission point. */
  @Test
  public void completeInvoiceOrThrow_reportsTheCompletionToTheKpiOnce() {
    ProcessInvoiceUtil util = processAnswering("inv-kpi-throw",
        successResult("Document completed"));

    try (MockedStatic<CurrencyConversionKpiTelemetry> kpi =
        Mockito.mockStatic(CurrencyConversionKpiTelemetry.class)) {
      kpi.when(() -> CurrencyConversionKpiTelemetry.statusBeforeCompletion("inv-kpi-throw"))
          .thenReturn("");

      withCompletionMocks(util,
          () -> InvoiceCompletionService.completeInvoiceOrThrow("inv-kpi-throw", null));

      ArgumentCaptor<NeoResponse> heard = ArgumentCaptor.forClass(NeoResponse.class);
      kpi.verify(() -> CurrencyConversionKpiTelemetry.invoiceCompleted(eq("inv-kpi-throw"),
          eq(""), heard.capture()), Mockito.times(1));
      assertEquals(HttpServletResponse.SC_OK, heard.getValue().getHttpStatus());
    }
  }

  /**
   * No completion to count when a plan quota refuses it (on both entry points) or the process
   * throws: the refusal and the 500 are answered as before, and the KPI hears nothing.
   */
  @Test
  public void aQuotaRefusalOrAFailedProcessReportsNothingToTheKpi() {
    ProcessInvoiceUtil failing = mock(ProcessInvoiceUtil.class);
    when(failing.process(eq("inv-kpi-boom"), eq("CO"), eq(""), eq(""), eq(""), any(), any()))
        .thenThrow(new IllegalStateException("connection reset"));

    try (MockedStatic<CurrencyConversionKpiTelemetry> kpi =
        Mockito.mockStatic(CurrencyConversionKpiTelemetry.class)) {
      AtomicReference<NeoResponse> refused = new AtomicReference<>();
      withCompletionMocks(processRefusedByTheQuotaHook("inv-kpi-quota"),
          () -> refused.set(InvoiceCompletionService.completeInvoice("inv-kpi-quota", null)));
      assertEquals(403, refused.get().getHttpStatus());

      withCompletionMocks(processRefusedByTheQuotaHook("inv-kpi-quota-throw"), () -> {
        try {
          InvoiceCompletionService.completeInvoiceOrThrow("inv-kpi-quota-throw", null);
          fail("expected the quota refusal");
        } catch (NeoQuotaCreateCheck.Refused expected) {
          assertEquals(403, expected.response().getHttpStatus());
        }
      });

      AtomicReference<NeoResponse> failed = new AtomicReference<>();
      withCompletionMocks(failing,
          () -> failed.set(InvoiceCompletionService.completeInvoice("inv-kpi-boom", null)));
      assertEquals(HttpServletResponse.SC_INTERNAL_SERVER_ERROR, failed.get().getHttpStatus());

      kpi.verify(() -> CurrencyConversionKpiTelemetry.invoiceCompleted(any(), any(), any()),
          Mockito.never());
    }
  }

  // ── ETP-6520: every non-success answer discards what the transaction wrote ───

  /**
   * Runs the completion with {@code util} behind {@link ProcessInvoiceUtil} and returns the
   * {@link OBDal} double, so the test can ask how many times the session was rolled back.
   * {@code orThrow} selects the creation-handlers' entry point; its refusals are handed to
   * {@code onRefusal}.
   */
  private static OBDal completeWithRollbackProbe(ProcessInvoiceUtil util, String invoiceId,
      boolean orThrow, java.util.function.Consumer<RuntimeException> onRefusal,
      java.util.function.Consumer<NeoResponse> onAnswer, Process process) {
    OBDal dal = mockDal();
    try (MockedStatic<NeoDefaultsService> defaultsMock = Mockito.mockStatic(NeoDefaultsService.class);
        MockedStatic<WeldUtils> weldMock = Mockito.mockStatic(WeldUtils.class);
        MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {
      defaultsMock.when(() -> NeoDefaultsService.buildVariablesSecureApp(any()))
          .thenReturn(new VariablesSecureApp("u", "c", "o", "r", "en_US"));
      weldMock.when(() -> WeldUtils.getInstanceFromStaticBeanManager(ProcessInvoiceUtil.class))
          .thenReturn(util);
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      when(dal.get(Process.class, PROCESS_ID_COMPLETE_INVOICE)).thenReturn(process);
      try {
        if (orThrow) {
          InvoiceCompletionService.completeInvoiceOrThrow(invoiceId, null);
        } else {
          onAnswer.accept(InvoiceCompletionService.completeInvoice(invoiceId, null));
        }
      } catch (RuntimeException e) {
        onRefusal.accept(e);
      }
    }
    return dal;
  }

  private static OBDal completeAnswering(ProcessInvoiceUtil util, String invoiceId,
      java.util.function.Consumer<NeoResponse> onAnswer) {
    return completeWithRollbackProbe(util, invoiceId, false, e -> {
      throw e;
    }, onAnswer, mock(Process.class));
  }

  /**
   * A business refusal after the purchase auto-matching has written (a later hook refuses, or the
   * business-partner currency check that follows the hooks): the process answers an error without
   * rolling back, so the completion must discard the links and split lines itself.
   */
  @Test
  public void completeInvoice_businessRefusal_rollsTheTransactionBack() {
    ProcessInvoiceUtil util = processAnswering("inv-rb-400", errorResult("BP currency is not set"));
    AtomicReference<NeoResponse> answer = new AtomicReference<>();

    OBDal dal = completeAnswering(util, "inv-rb-400", answer::set);

    assertEquals(HttpServletResponse.SC_BAD_REQUEST, answer.get().getHttpStatus());
    verify(dal, Mockito.times(1)).rollbackAndClose();
  }

  /** The 500 of a caught exception (the process threw) is a non-200 too: it rolls back. */
  @Test
  public void completeInvoice_exceptionAnswered500_rollsTheTransactionBack() {
    ProcessInvoiceUtil util = mock(ProcessInvoiceUtil.class);
    when(util.process(eq("inv-rb-500"), eq("CO"), eq(""), eq(""), eq(""), any(), any()))
        .thenThrow(new IllegalStateException("Purchase invoice matching failed"));
    AtomicReference<NeoResponse> answer = new AtomicReference<>();

    OBDal dal = completeAnswering(util, "inv-rb-500", answer::set);

    assertEquals(HttpServletResponse.SC_INTERNAL_SERVER_ERROR, answer.get().getHttpStatus());
    assertTrue(answer.get().getBody().toString().contains("Purchase invoice matching failed"));
    verify(dal, Mockito.times(1)).rollbackAndClose();
  }

  /** A broken installation (no AD_Process 111) answers 500 after the process ran: rolled back. */
  @Test
  public void completeInvoice_missingProcessRecordAnswered500_rollsTheTransactionBack() {
    ProcessInvoiceUtil util = processAnswering("inv-rb-noproc", successResult("Document completed"));
    AtomicReference<NeoResponse> answer = new AtomicReference<>();

    OBDal dal = completeWithRollbackProbe(util, "inv-rb-noproc", false, e -> {
      throw e;
    }, answer::set, null);

    assertEquals(HttpServletResponse.SC_INTERNAL_SERVER_ERROR, answer.get().getHttpStatus());
    verify(dal, Mockito.times(1)).rollbackAndClose();
  }

  /** A success keeps what the transaction wrote: no rollback. */
  @Test
  public void completeInvoice_aSuccessIsNeverRolledBack() {
    ProcessInvoiceUtil util = processAnswering("inv-rb-ok", successResult("Document completed"));
    AtomicReference<NeoResponse> answer = new AtomicReference<>();

    OBDal dal = completeAnswering(util, "inv-rb-ok", answer::set);

    assertEquals(HttpServletResponse.SC_OK, answer.get().getHttpStatus());
    verify(dal, Mockito.never()).rollbackAndClose();
  }

  /** A batch owns the transaction and rolls the whole set back itself: nothing is closed under it. */
  @Test
  public void completeInvoice_insideABatchARefusalDoesNotRollBackTheBatchsTransaction() {
    ProcessInvoiceUtil util = processAnswering("inv-rb-batch", errorResult("BP currency is not set"));
    AtomicReference<NeoResponse> answer = new AtomicReference<>();

    BatchService.beginCallerOwnedTransaction();
    OBDal dal;
    try {
      dal = completeAnswering(util, "inv-rb-batch", answer::set);
    } finally {
      BatchService.endCallerOwnedTransaction();
    }

    assertEquals("the refusal is still answered", HttpServletResponse.SC_BAD_REQUEST,
        answer.get().getHttpStatus());
    verify(dal, Mockito.never()).rollbackAndClose();
  }

  /** The creation handlers' entry point discards the writes before it throws the refusal. */
  @Test
  public void completeInvoiceOrThrow_businessRefusal_rollsBackAndStillThrows() {
    ProcessInvoiceUtil util = processAnswering("inv-rb-throw", errorResult("BP currency is not set"));
    AtomicReference<RuntimeException> thrown = new AtomicReference<>();

    OBDal dal = completeWithRollbackProbe(util, "inv-rb-throw", true, thrown::set, r -> { },
        mock(Process.class));

    assertTrue(thrown.get() instanceof OBException);
    verify(dal, Mockito.times(1)).rollbackAndClose();
  }

  @Test
  public void completeInvoiceOrThrow_infrastructureFailure_rollsBackAndStillThrows() {
    ProcessInvoiceUtil util = mock(ProcessInvoiceUtil.class);
    when(util.process(eq("inv-rb-throw500"), eq("CO"), eq(""), eq(""), eq(""), any(), any()))
        .thenThrow(new IllegalStateException("connection reset"));
    AtomicReference<RuntimeException> thrown = new AtomicReference<>();

    OBDal dal = completeWithRollbackProbe(util, "inv-rb-throw500", true, thrown::set, r -> { },
        mock(Process.class));

    assertTrue(thrown.get() instanceof IllegalStateException);
    verify(dal, Mockito.times(1)).rollbackAndClose();
  }

  @Test
  public void completeInvoiceOrThrow_aSuccessIsNeverRolledBack() {
    ProcessInvoiceUtil util = processAnswering("inv-rb-throw-ok", successResult("Document completed"));
    AtomicReference<RuntimeException> thrown = new AtomicReference<>();

    OBDal dal = completeWithRollbackProbe(util, "inv-rb-throw-ok", true, thrown::set, r -> { },
        mock(Process.class));

    assertEquals(null, thrown.get());
    verify(dal, Mockito.never()).rollbackAndClose();
  }

  /** The 400 for a blank id is a non-200 like any other: the rule is uniform, not per cause. */
  @Test
  public void completeInvoice_blankIdAnswers400AndRollsBackLikeAnyNon200() {
    try (MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mockDal();
      dalMock.when(OBDal::getInstance).thenReturn(dal);

      NeoResponse answer = InvoiceCompletionService.completeInvoice(" ", null);

      assertEquals(HttpServletResponse.SC_BAD_REQUEST, answer.getHttpStatus());
      verify(dal, Mockito.times(1)).rollbackAndClose();
    }
  }
}
