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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import javax.servlet.http.HttpServletRequest;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.hibernate.Session;
import org.hibernate.criterion.Criterion;
import org.junit.After;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.openbravo.advpaymentmngt.ProcessInvoiceUtil;
import org.openbravo.base.secureApp.VariablesSecureApp;
import org.openbravo.base.weld.WeldUtils;
import org.openbravo.client.kernel.RequestContext;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBCriteria;
import org.openbravo.dal.service.OBDal;
import org.openbravo.erpCommon.utility.OBCurrencyUtils;
import org.openbravo.erpCommon.utility.OBError;
import org.openbravo.model.ad.ui.Process;
import org.openbravo.model.ad.ui.Tab;
import org.openbravo.model.ad.ui.Window;
import org.openbravo.model.common.currency.Currency;
import org.openbravo.model.common.enterprise.DocumentType;
import org.openbravo.model.common.enterprise.Organization;
import org.openbravo.model.common.invoice.Invoice;
import org.openbravo.model.financialmgmt.payment.FIN_PaymentMethod;
import org.openbravo.model.materialmgmt.transaction.ShipmentInOut;
import org.openbravo.model.materialmgmt.transaction.ShipmentInOutLine;

/**
 * Unit tests for {@link SalesInvoiceHeaderHandler}.
 *
 * <p>Covers two responsibilities:
 * <ul>
 *   <li>{@code handle()} — routes ACTION requests to the right downstream handler
 *       (clone record / register payment) or returns null when none matches.</li>
 *   <li>{@code afterHandle()} — adjusts {@code grandTotalAmount} and {@code outstandingAmount}
 *       in GET responses for draft invoices that carry a positive {@code etgoTotalDiscount}.</li>
 *   <li>{@code followUpFlows()} — the one goods-shipment follow-up and its sales-side wiring,
 *       and the {@code followUp} annotation written by {@code afterHandle()} (ETP-5576).</li>
 *   <li>{@code afterHandle()} on a CRUD write — the TicketBAI / VERI*FACTU rectificative defaults
 *       are applied to the written invoice and echoed in the write response (ETP-5747).</li>
 *   <li>{@code handle()} on a CRUD write — {@link VerifactuInvTypeGuard} refuses a VERI*FACTU
 *       invoice type GO does not offer (ETP-6419).</li>
 * </ul>
 *
 * @covers com.etendoerp.go.schemaforge.SalesInvoiceHeaderHandler
 * @covers com.etendoerp.go.schemaforge.AbstractInvoiceHeaderHandler
 * @covers com.etendoerp.go.schemaforge.VerifactuInvTypeGuard
 */
public class SalesInvoiceHeaderHandlerTest {

  /**
   * ETP-6007: without a DAL, {@code OBContext.setAdminMode(true)} pushes onto its thread-local
   * stack and only then throws (no session factory). The guards this class drives — {@code
   * InvoiceReactivationGuard#readInvoice}, {@code CompletedInvoiceWriteFence#read} and {@code
   * DocumentCurrencyRate} — all call it OUTSIDE their {@code try}, so the {@code finally} that
   * would restore the frame is never entered, and each guard then swallows the exception ("Could
   * not evaluate the reactivation guard for invoice …"). The cases pass and the orphan frames are
   * charged to the next {@code OBBaseTest} class in the same Gradle worker running as a non-admin
   * user — {@code StorageDetailCostColumnsIntegrationTest} in the merge-block cut. Same symptom and
   * same remedy as ETP-5953 ({@code NeoDefaultsServiceTest}, {@code NeoProcessServiceTest}).
   *
   * <p>The root fix is to make those guards enter through {@code NeoAdminMode#enter}, which already
   * restores the frame when {@code setAdminMode} throws; that is product code, so it goes in its
   * own ticket. It is a test-environment leak only: in production an {@code OBContext} always
   * exists, so {@code setAdminContextLocally()} is never reached and the pairs stay balanced.
   */
  @After
  public void clearAdminModeLeakedWithoutDal() {
    OBContext.clearAdminModeStack();
  }

  /**
   * Creates a {@link SalesInvoiceHeaderHandler} with its {@code @Inject} fields replaced by the
   * provided mocks via reflection, bypassing CDI in the unit-test context.
   *
   * @param mockClone
   *     mock for {@link NeoCloneRecordHandler}
   * @param mockPayment
   *     mock for {@link RegisterPaymentHandler}
   * @return handler instance with injected mocks
   * @throws Exception
   *     if reflection access fails
   */
  private static SalesInvoiceHeaderHandler handlerWithMocks(NeoCloneRecordHandler mockClone,
      RegisterPaymentHandler mockPayment) throws Exception {
    SalesInvoiceHeaderHandler handler = new SalesInvoiceHeaderHandler();
    Field cloneField = SalesInvoiceHeaderHandler.class.getDeclaredField("cloneRecordHandler");
    cloneField.setAccessible(true);
    cloneField.set(handler, mockClone);
    Field paymentField = SalesInvoiceHeaderHandler.class.getDeclaredField("registerPaymentHandler");
    paymentField.setAccessible(true);
    paymentField.set(handler, mockPayment);
    return handler;
  }

  /**
   * Creates a {@link SalesInvoiceHeaderHandler} with its {@code totalDiscountService} field
   * replaced by the provided mock via reflection, bypassing CDI in the unit-test context.
   *
   * @param mockTotalDiscountService
   *     mock for {@link TotalDiscountService}
   * @return handler instance with the mock injected
   * @throws Exception
   *     if reflection access fails
   */
  private static SalesInvoiceHeaderHandler handlerWithTotalDiscountMock(
      TotalDiscountService mockTotalDiscountService) throws Exception {
    SalesInvoiceHeaderHandler handler = new SalesInvoiceHeaderHandler();
    Field discountField = SalesInvoiceHeaderHandler.class.getDeclaredField("totalDiscountService");
    discountField.setAccessible(true);
    discountField.set(handler, mockTotalDiscountService);
    return handler;
  }

  /**
   * Builds a GET/CRUD {@link NeoContext} targeting the sales-invoice header entity.
   *
   * @return a fresh context suitable for {@code afterHandle()} tests
   */
  private static NeoContext getCtx() {
    return NeoContext.builder().specName("sales-invoice").entityName("header").httpMethod("GET").endpointType(
        NeoEndpointType.CRUD).build();
  }

  /**
   * Builds a minimal response body wrapping a single invoice record.
   *
   * @param processed
   *     value for the {@code processed} field
   * @param discount
   *     value for the {@code etgoTotalDiscount} field
   * @param grandTotal
   *     value for the {@code grandTotalAmount} field
   * @param outstanding
   *     value for the {@code outstandingAmount} field
   * @return JSON body in the standard {@code response → data[]} envelope
   * @throws JSONException
   *     if JSON construction fails
   */
  private static JSONObject invoiceBody(boolean processed, double discount, double grandTotal,
      double outstanding) throws JSONException {
    JSONObject invoice = new JSONObject().put("processed", processed).put("etgoTotalDiscount", discount).put(
        "grandTotalAmount", grandTotal).put("outstandingAmount", outstanding);
    JSONArray data = new JSONArray().put(invoice);
    return new JSONObject().put("response", new JSONObject().put("data", data));
  }

  // ── handle() dispatch ──────────────────────────────────────────────────────

  /**
   * Verifies that handle returns the register-payment response when the payment handler matches.
   */

  @Test
  public void testHandleDispatchesToRegisterPaymentHandler() throws Exception {
    NeoCloneRecordHandler mockClone = mock(NeoCloneRecordHandler.class);
    RegisterPaymentHandler mockPayment = mock(RegisterPaymentHandler.class);
    SalesInvoiceHeaderHandler handler = handlerWithMocks(mockClone, mockPayment);

    NeoResponse expected = NeoResponse.ok(new JSONObject().put("action", "registerPayment"));
    NeoContext ctx = NeoContext.builder().httpMethod("POST").endpointType(NeoEndpointType.ACTION).fieldName(
        "registerPayment").build();
    when(mockPayment.handle(ctx)).thenReturn(expected);

    assertSame(expected, handler.handle(ctx));
  }

  /**
   * Verifies that handle returns null when no downstream handler matches the context.
   */
  @Test
  public void testHandleReturnsNullWhenNoHandlerMatches() throws Exception {
    NeoCloneRecordHandler mockClone = mock(NeoCloneRecordHandler.class);
    RegisterPaymentHandler mockPayment = mock(RegisterPaymentHandler.class);
    SalesInvoiceHeaderHandler handler = handlerWithMocks(mockClone, mockPayment);

    NeoContext ctx = NeoContext.builder().httpMethod("GET").endpointType(NeoEndpointType.CRUD).build();
    when(mockClone.handle(ctx)).thenReturn(null);
    when(mockPayment.handle(ctx)).thenReturn(null);

    assertNull(handler.handle(ctx));
  }

  // ── afterHandle() guard conditions ────────────────────────────────────────

  /**
   * Verifies that afterHandle returns null for non-GET requests without modifying anything.
   */
  @Test
  public void testAfterHandleReturnsNullForNonGetMethod() {
    NeoContext ctx = NeoContext.builder().httpMethod("POST").endpointType(NeoEndpointType.ACTION).build();
    assertNull(new SalesInvoiceHeaderHandler().afterHandle(ctx));
  }

  /**
   * Verifies that afterHandle returns null for GET requests with a non-CRUD endpoint type.
   */
  @Test
  public void testAfterHandleReturnsNullForNonCrudEndpoint() {
    NeoContext ctx = NeoContext.builder().httpMethod("GET").endpointType(NeoEndpointType.SELECTOR).build();
    assertNull(new SalesInvoiceHeaderHandler().afterHandle(ctx));
  }

  // ── ETP-5547: action POSTs must not re-sync the rate row of a processed invoice ──

  private static final String ETP5547_INVOICE = "inv-5547";

  /**
   * Runs {@code afterHandle} for a header ACTION POST on a processed, foreign-currency invoice
   * with an exchange-rate override, and asserts the conversion-rate sync was never reached.
   * Before ETP-5547 every POST re-synced the invoice's rate row; on a posted invoice Core's
   * trigger rejected that write and the aborted transaction silently rolled back the confirmed
   * payment (registerPayment) or the clone (cloneRecord) after a 2xx had been answered.
   */
  private static void assertActionDoesNotSyncConversionRate(String actionName) throws Exception {
    NeoContext ctx = NeoContext.builder()
        .specName("sales-invoice").entityName("header")
        .httpMethod("POST").endpointType(NeoEndpointType.ACTION).fieldName(actionName)
        .recordId(ETP5547_INVOICE).requestBody(new JSONObject()).build();

    try (MockedStatic<OBContext> ctxMock = Mockito.mockStatic(OBContext.class);
         MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class);
         MockedStatic<OBCurrencyUtils> curMock = Mockito.mockStatic(OBCurrencyUtils.class);
         MockedStatic<ConversionRateDocumentSync> syncMock =
             Mockito.mockStatic(ConversionRateDocumentSync.class)) {
      ctxMock.when(() -> OBContext.setAdminMode(anyBoolean())).thenAnswer(i -> null);
      ctxMock.when(OBContext::restorePreviousMode).thenAnswer(i -> null);
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      org.hibernate.Session session = mock(org.hibernate.Session.class);
      when(dal.getSession()).thenReturn(session);

      Invoice invoice = mock(Invoice.class);
      Currency currency = mock(Currency.class);
      Organization org = mock(Organization.class);
      when(dal.get(Invoice.class, ETP5547_INVOICE)).thenReturn(invoice);
      when(invoice.getId()).thenReturn(ETP5547_INVOICE);
      when(invoice.isProcessed()).thenReturn(true);
      when(invoice.getPosted()).thenReturn("N");
      when(invoice.getCurrency()).thenReturn(currency);
      when(currency.getId()).thenReturn("usd-5547");
      when(invoice.getOrganization()).thenReturn(org);
      when(org.getId()).thenReturn("org-5547");
      when(invoice.getETGOCurrencyRate()).thenReturn(new BigDecimal("1.16"));
      when(invoice.getGrandTotalAmount()).thenReturn(new BigDecimal("29.39"));
      curMock.when(() -> OBCurrencyUtils.getOrgCurrency("org-5547")).thenReturn("eur-5547");

      new SalesInvoiceHeaderHandler().afterHandle(ctx);

      syncMock.verifyNoInteractions();
      Mockito.verify(dal, Mockito.never()).getConnection();
    }
  }

  @Test
  public void testAfterHandleDoesNotSyncConversionRateOnRegisterPaymentAction() throws Exception {
    assertActionDoesNotSyncConversionRate("registerPayment");
  }

  @Test
  public void testAfterHandleDoesNotSyncConversionRateOnCloneRecordAction() throws Exception {
    assertActionDoesNotSyncConversionRate("cloneRecord");
  }

  /**
   * Verifies that afterHandle returns null when no previous result is set on the context.
   */
  @Test
  public void testAfterHandleReturnsNullWhenPreviousResultIsNull() {
    NeoContext ctx = getCtx();
    assertNull(new SalesInvoiceHeaderHandler().afterHandle(ctx));
  }

  /**
   * Verifies that afterHandle returns null when the previous result carries a null body.
   */
  @Test
  public void testAfterHandleReturnsNullWhenBodyIsNull() {
    NeoContext ctx = getCtx();
    ctx.setPreviousResult(new NeoResponse(200, null));
    assertNull(new SalesInvoiceHeaderHandler().afterHandle(ctx));
  }

  /**
   * Verifies that afterHandle returns null when the data array in the response is empty.
   */
  @Test
  public void testAfterHandleReturnsNullWhenDataArrayIsEmpty() throws JSONException {
    JSONObject body = new JSONObject().put("response", new JSONObject().put("data", new JSONArray()));
    NeoContext ctx = getCtx();
    ctx.setPreviousResult(NeoResponse.ok(body));
    assertNull(new SalesInvoiceHeaderHandler().afterHandle(ctx));
  }

  // ── afterHandle() skip conditions ─────────────────────────────────────────

  /**
   * Verifies that confirmed invoices (processed=true) are not adjusted, because
   * TotalDiscountService already created negative lines in the DB at completion time.
   */
  @Test
  public void testAfterHandleSkipsConfirmedInvoice() throws Exception {
    JSONObject body = invoiceBody(true, 10.0, 470.63, 470.63);
    NeoContext ctx = getCtx();
    ctx.setPreviousResult(NeoResponse.ok(body));

    NeoResponse result = new SalesInvoiceHeaderHandler().afterHandle(ctx);

    assertNotNull(result);
    double grand = result.getBody().getJSONObject("response").getJSONArray("data").getJSONObject(0).getDouble(
        "grandTotalAmount");
    assertEquals(470.63, grand, 0.001);
  }

  /**
   * Verifies that a draft invoice with no total discount (etgoTotalDiscount=0) is not modified.
   */
  @Test
  public void testAfterHandleSkipsDraftInvoiceWithNoDiscount() throws Exception {
    JSONObject body = invoiceBody(false, 0.0, 470.63, 470.63);
    NeoContext ctx = getCtx();
    ctx.setPreviousResult(NeoResponse.ok(body));

    NeoResponse result = new SalesInvoiceHeaderHandler().afterHandle(ctx);

    assertNotNull(result);
    double grand = result.getBody().getJSONObject("response").getJSONArray("data").getJSONObject(0).getDouble(
        "grandTotalAmount");
    assertEquals(470.63, grand, 0.001);
  }

  /**
   * Verifies that a draft invoice whose discount is already materialized as a real line (e.g.
   * created from an order that already carried the discount, via InvoiceFromOrderSupport) is NOT
   * adjusted a second time — grandTotalAmount already reflects the discount in this case, so
   * re-applying the percentage would double-count it.
   */
  @Test
  public void testAfterHandleSkipsDraftWithMaterializedDiscountLine() throws Exception {
    TotalDiscountService mockTotalDiscountService = mock(TotalDiscountService.class);
    when(mockTotalDiscountService.hasDiscountLine("inv-with-line", true)).thenReturn(true);
    SalesInvoiceHeaderHandler handler = handlerWithTotalDiscountMock(mockTotalDiscountService);

    JSONObject invoice = new JSONObject().put("id", "inv-with-line").put("processed", false).put(
        "etgoTotalDiscount", 10.0).put("grandTotalAmount", 11.88).put("outstandingAmount", 11.88);
    JSONObject body = new JSONObject().put("response",
        new JSONObject().put("data", new JSONArray().put(invoice)));
    NeoContext ctx = getCtx();
    ctx.setPreviousResult(NeoResponse.ok(body));

    // ETP-5576: the record has an id, so afterHandle runs the follow-up lookup. Mock OBDal so it
    // degrades deterministically (FOLLOW_UP_LOOKUP_FAILED) instead of reaching a real DAL.
    NeoResponse result;
    try (MockedStatic<OBDal> obDalMock = Mockito.mockStatic(OBDal.class)) {
      result = handler.afterHandle(ctx);
    }

    assertNotNull(result);
    double grand = result.getBody().getJSONObject("response").getJSONArray("data").getJSONObject(0).getDouble(
        "grandTotalAmount");
    assertEquals(11.88, grand, 0.001);
  }

  // ── afterHandle() adjustment ───────────────────────────────────────────────

  /**
   * Verifies that a draft invoice with etgoTotalDiscount=5 and grandTotalAmount=470.63
   * is adjusted to 447.10 (470.63 × 0.95, rounded to 2 decimals).
   */
  @Test
  public void testAfterHandleAdjustsGrandTotalForDraftWithDiscount() throws Exception {
    JSONObject body = invoiceBody(false, 5.0, 470.63, 0.0);
    NeoContext ctx = getCtx();
    ctx.setPreviousResult(NeoResponse.ok(body));

    NeoResponse result = new SalesInvoiceHeaderHandler().afterHandle(ctx);

    assertNotNull(result);
    assertEquals(200, result.getHttpStatus());
    double grand = result.getBody().getJSONObject("response").getJSONArray("data").getJSONObject(0).getDouble(
        "grandTotalAmount");
    assertEquals(447.10, grand, 0.005);
  }

  /**
   * Verifies that a draft invoice with etgoTotalDiscount=5 and outstandingAmount=470.63
   * is adjusted to 447.10 alongside grandTotalAmount.
   */
  @Test
  public void testAfterHandleAdjustsOutstandingAmountForDraftWithDiscount() throws Exception {
    JSONObject body = invoiceBody(false, 5.0, 0.0, 470.63);
    NeoContext ctx = getCtx();
    ctx.setPreviousResult(NeoResponse.ok(body));

    NeoResponse result = new SalesInvoiceHeaderHandler().afterHandle(ctx);

    assertNotNull(result);
    double outstanding = result.getBody().getJSONObject("response").getJSONArray("data").getJSONObject(0).getDouble(
        "outstandingAmount");
    assertEquals(447.10, outstanding, 0.005);
  }

  /**
   * Verifies that all records in a list response are adjusted when each carries a positive discount.
   */
  @Test
  public void testAfterHandleAdjustsAllRecordsInListResponse() throws Exception {
    JSONArray data = new JSONArray().put(
        new JSONObject().put("processed", false).put("etgoTotalDiscount", 10.0).put("grandTotalAmount", 100.0).put(
            "outstandingAmount", 100.0)).put(
        new JSONObject().put("processed", false).put("etgoTotalDiscount", 20.0).put("grandTotalAmount", 200.0).put(
            "outstandingAmount", 200.0));
    JSONObject body = new JSONObject().put("response", new JSONObject().put("data", data));
    NeoContext ctx = getCtx();
    ctx.setPreviousResult(NeoResponse.ok(body));

    NeoResponse result = new SalesInvoiceHeaderHandler().afterHandle(ctx);

    assertNotNull(result);
    JSONArray resultData = result.getBody().getJSONObject("response").getJSONArray("data");
    assertEquals(90.0, resultData.getJSONObject(0).getDouble("grandTotalAmount"), 0.005);
    assertEquals(160.0, resultData.getJSONObject(1).getDouble("grandTotalAmount"), 0.005);
  }

  /**
   * Verifies that in a mixed list only the draft record with a positive discount is adjusted;
   * confirmed and zero-discount records remain untouched.
   */
  @Test
  public void testAfterHandleAdjustsOnlyEligibleRecordInMixedList() throws Exception {
    JSONArray data = new JSONArray().put(
            new JSONObject().put("processed", true).put("etgoTotalDiscount", 10.0).put("grandTotalAmount", 500.0).put(
                "outstandingAmount", 500.0))   // confirmed — skip
        .put(new JSONObject().put("processed", false).put("etgoTotalDiscount", 0.0).put("grandTotalAmount", 300.0).put(
            "outstandingAmount", 300.0))   // no discount — skip
        .put(new JSONObject().put("processed", false).put("etgoTotalDiscount", 5.0).put("grandTotalAmount", 470.63).put(
            "outstandingAmount", 470.63)); // adjust
    JSONObject body = new JSONObject().put("response", new JSONObject().put("data", data));
    NeoContext ctx = getCtx();
    ctx.setPreviousResult(NeoResponse.ok(body));

    NeoResponse result = new SalesInvoiceHeaderHandler().afterHandle(ctx);

    assertNotNull(result);
    JSONArray resultData = result.getBody().getJSONObject("response").getJSONArray("data");
    assertEquals(500.0, resultData.getJSONObject(0).getDouble("grandTotalAmount"), 0.005); // unchanged
    assertEquals(300.0, resultData.getJSONObject(1).getDouble("grandTotalAmount"), 0.005); // unchanged
    assertEquals(447.10, resultData.getJSONObject(2).getDouble("grandTotalAmount"), 0.005); // adjusted
  }

  // ── detail GET: no deduced source invoice (ETP-6002) ──────────────────────────────────────────────────

  /**
   * Builds a context for detail GET (recordId != null).
   */
  private static NeoContext getDetailCtx(String recordId) {
    return NeoContext.builder()
        .specName("sales-invoice")
        .entityName("header")
        .httpMethod("GET")
        .endpointType(NeoEndpointType.CRUD)
        .recordId(recordId)
        .build();
  }

  /**
   * Builds a minimal invoice response body.
   */
  private static JSONObject invoiceBodyNoDiscount(String id) throws JSONException {
    JSONObject invoice = new JSONObject()
        .put("id", id)
        .put("processed", false)
        .put("etgoTotalDiscount", 0.0)
        .put("grandTotalAmount", 100.0)
        .put("outstandingAmount", 100.0);
    return new JSONObject().put("response", new JSONObject().put("data", new JSONArray().put(invoice)));
  }

  /**
   * ETP-6002: the detail GET no longer deduces {@code sourceInvoice} / {@code sourceReturnReceipt}
   * through the return chain (invoice line → return line → cancelled shipment line → invoice).
   * A sales invoice relates to other invoices only through {@code C_Invoice_Reverse}
   * ({@code originInvoices} / {@code rectifyingInvoices}), and the return receipt is already
   * listed by {@code linkedShipments}. Every statement here would answer a row, so a surviving
   * deduction would show up.
   */
  @Test
  public void testDetailGetDoesNotDeduceSourceInvoiceFromTheReturnChain() throws Exception {
    try (MockedStatic<OBDal> obDalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      obDalMock.when(OBDal::getInstance).thenReturn(dal);
      obDalMock.when(OBDal::getReadOnlyInstance).thenReturn(dal);
      Connection conn = mock(Connection.class);
      when(dal.getConnection()).thenReturn(conn);
      PreparedStatement otherPs = mock(PreparedStatement.class);
      ResultSet emptyRs = mock(ResultSet.class);
      when(otherPs.executeQuery()).thenReturn(emptyRs);
      when(conn.prepareStatement(anyString())).thenReturn(otherPs);
      PreparedStatement chainPs = mock(PreparedStatement.class);
      when(conn.prepareStatement(contains("Canceled_Inoutline_ID"))).thenReturn(chainPs);
      ResultSet chainRs = mock(ResultSet.class);
      when(chainPs.executeQuery()).thenReturn(chainRs);
      when(chainRs.next()).thenReturn(true, false);
      when(chainRs.getString("ret_id")).thenReturn("ret-001");
      when(chainRs.getString("inv_id")).thenReturn("inv-orig-001");

      JSONObject body = invoiceBodyNoDiscount("inv-001");
      NeoContext ctx = getDetailCtx("inv-001");
      ctx.setPreviousResult(NeoResponse.ok(body));

      NeoResponse result = new SalesInvoiceHeaderHandler().afterHandle(ctx);

      assertNotNull(result);
      JSONObject rec = result.getBody()
          .getJSONObject("response").getJSONArray("data").getJSONObject(0);
      assertFalse(rec.has("sourceReturnReceipt"));
      assertFalse(rec.has("sourceInvoice"));
    }
  }

  /**
   * Verifies that neither sourceReturnReceipt nor sourceInvoice is injected on a detail GET
   * whose statements return no rows, and that the follow-up annotation still runs.
   */
  @Test
  public void testDetailGetInjectsNoSourceInvoiceWhenNoRowsFound() throws Exception {
    try (MockedStatic<OBDal> obDalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      obDalMock.when(OBDal::getInstance).thenReturn(dal);
      obDalMock.when(OBDal::getReadOnlyInstance).thenReturn(dal);
      Connection conn = mock(Connection.class);
      when(dal.getConnection()).thenReturn(conn);
      PreparedStatement ps = mock(PreparedStatement.class);
      when(conn.prepareStatement(anyString())).thenReturn(ps);
      ResultSet rs = mock(ResultSet.class);
      when(ps.executeQuery()).thenReturn(rs);
      when(rs.next()).thenReturn(false);

      JSONObject body = invoiceBodyNoDiscount("inv-003");
      NeoContext ctx = getDetailCtx("inv-003");
      ctx.setPreviousResult(NeoResponse.ok(body));

      NeoResponse result = new SalesInvoiceHeaderHandler().afterHandle(ctx);

      assertNotNull(result);
      JSONObject rec = result.getBody()
          .getJSONObject("response").getJSONArray("data").getJSONObject(0);

      assertFalse(rec.has("sourceReturnReceipt"));
      assertFalse(rec.has("sourceInvoice"));
      // ETP-5576: the page is annotated with the sales follow-up; the pending query found no
      // row for this id, so the shipment is not offered.
      JSONObject followUp = rec.getJSONObject("followUp");
      assertEquals(0, followUp.getJSONArray("available").length());
      JSONObject shipment = followUp.getJSONObject("shipment");
      assertFalse(shipment.getBoolean("needed"));
      assertEquals("FOLLOW_UP_SOURCE_NOT_FOUND", shipment.getString("reason"));
      assertEquals("createShipment", shipment.getString("action"));
    }
  }

  /**
   * Verifies that neither sourceReturnReceipt nor sourceInvoice appears in list results.
   */
  @Test
  public void testListViewInjectsNoSourceInvoice() throws Exception {
    JSONObject body = invoiceBody(false, 0.0, 100.0, 100.0);
    NeoContext ctx = getCtx(); // recordId = null — list view
    ctx.setPreviousResult(NeoResponse.ok(body));

    // No OBDal mock needed — list view runs no detail enrichment
    NeoResponse result = new SalesInvoiceHeaderHandler().afterHandle(ctx);

    assertNotNull(result);
    JSONObject rec = result.getBody()
        .getJSONObject("response").getJSONArray("data").getJSONObject(0);

    assertFalse(rec.has("sourceReturnReceipt"));
    assertFalse(rec.has("sourceInvoice"));
  }

  // ── linkedOrders wiring (ETP-5828) ─────────────────────────────────────────

  /**
   * Stubs OBDal so every statement of the detail GET reads an empty result except
   * {@link AbstractInvoiceHeaderHandler#LINKED_ORDERS_SQL}, which is answered by
   * {@code ordersPs}. Returns the connection so a test can verify on it.
   */
  private static Connection stubConnectionWithLinkedOrders(MockedStatic<OBDal> obDalMock,
      PreparedStatement ordersPs) throws Exception {
    OBDal dal = mock(OBDal.class);
    obDalMock.when(OBDal::getInstance).thenReturn(dal);
    obDalMock.when(OBDal::getReadOnlyInstance).thenReturn(dal);
    Connection conn = mock(Connection.class);
    when(dal.getConnection()).thenReturn(conn);
    PreparedStatement otherPs = mock(PreparedStatement.class);
    ResultSet emptyRs = mock(ResultSet.class);
    when(otherPs.executeQuery()).thenReturn(emptyRs);
    when(conn.prepareStatement(anyString())).thenReturn(otherPs);
    when(conn.prepareStatement(AbstractInvoiceHeaderHandler.LINKED_ORDERS_SQL)).thenReturn(ordersPs);
    return conn;
  }

  /**
   * ETP-5828: the detail GET of a sales invoice built from two orders (one of them a quotation)
   * carries both in {@code linkedOrders}, even though the header {@code C_Order_ID} is blank.
   */
  @Test
  public void testDetailGetInjectsLinkedOrdersFromInvoiceLines() throws Exception {
    try (MockedStatic<OBDal> obDalMock = Mockito.mockStatic(OBDal.class)) {
      PreparedStatement ordersPs = mock(PreparedStatement.class);
      ResultSet rs = mock(ResultSet.class);
      stubConnectionWithLinkedOrders(obDalMock, ordersPs);
      when(ordersPs.executeQuery()).thenReturn(rs);
      when(rs.next()).thenReturn(true, true, false);
      when(rs.getString(1)).thenReturn("ord-q", "ord-o");
      when(rs.getString(2)).thenReturn("SQ-1", "SO-2");
      when(rs.getString(3)).thenReturn("CO", "CO");
      when(rs.getBigDecimal(4)).thenReturn(new BigDecimal("10.00"), new BigDecimal("20.00"));
      when(rs.getString(5)).thenReturn("EUR", "EUR");
      when(rs.getDate(6)).thenReturn(java.sql.Date.valueOf("2026-01-10"),
          java.sql.Date.valueOf("2026-01-20"));
      when(rs.getString(7)).thenReturn("OB", "SO");

      JSONObject body = invoiceBodyNoDiscount("inv-5828");
      NeoContext ctx = getDetailCtx("inv-5828");
      ctx.setPreviousResult(NeoResponse.ok(body));

      NeoResponse result = new SalesInvoiceHeaderHandler().afterHandle(ctx);

      assertNotNull(result);
      assertEquals(200, result.getHttpStatus());
      JSONObject rec = result.getBody()
          .getJSONObject("response").getJSONArray("data").getJSONObject(0);
      JSONArray orders = rec.getJSONArray("linkedOrders");
      assertEquals(2, orders.length());
      JSONObject quotation = orders.getJSONObject(0);
      assertEquals("ord-q", quotation.getString("id"));
      assertEquals("SQ-1", quotation.getString("documentNo"));
      assertEquals("CO", quotation.getString("documentStatus"));
      assertEquals("EUR", quotation.getString("currency$_identifier"));
      assertEquals("2026-01-10", quotation.getString("orderDate"));
      assertTrue(quotation.getBoolean("isQuotation"));
      JSONObject order = orders.getJSONObject(1);
      assertEquals("ord-o", order.getString("id"));
      assertEquals("SO-2", order.getString("documentNo"));
      assertEquals("2026-01-20", order.getString("orderDate"));
      assertFalse(order.getBoolean("isQuotation"));
      Mockito.verify(ordersPs).setString(1, "inv-5828");
      Mockito.verify(ordersPs).setString(2, TotalDiscountService.DISCOUNT_PRODUCT_ID);
    }
  }

  /** ETP-5828: {@code linkedOrders} is detail-only — a list GET never runs the query. */
  @Test
  public void testListGetNeverInjectsLinkedOrders() throws Exception {
    JSONObject body = invoiceBody(false, 0.0, 100.0, 100.0);
    NeoContext ctx = getCtx(); // recordId = null — list view
    ctx.setPreviousResult(NeoResponse.ok(body));

    try (MockedStatic<OBDal> obDalMock = Mockito.mockStatic(OBDal.class)) {
      PreparedStatement ordersPs = mock(PreparedStatement.class);
      Connection conn = stubConnectionWithLinkedOrders(obDalMock, ordersPs);

      NeoResponse result = new SalesInvoiceHeaderHandler().afterHandle(ctx);

      assertNotNull(result);
      JSONArray resultData = result.getBody().getJSONObject("response").getJSONArray("data");
      for (int i = 0; i < resultData.length(); i++) {
        assertFalse(resultData.getJSONObject(i).has("linkedOrders"));
      }
      Mockito.verify(conn, Mockito.never())
          .prepareStatement(AbstractInvoiceHeaderHandler.LINKED_ORDERS_SQL);
    }
  }

  /** ETP-5828: a failing orders query drops only {@code linkedOrders}; the response stays OK. */
  @Test
  public void testDetailGetLinkedOrdersSqlFailureKeepsResponseOk() throws Exception {
    try (MockedStatic<OBDal> obDalMock = Mockito.mockStatic(OBDal.class)) {
      PreparedStatement ordersPs = mock(PreparedStatement.class);
      stubConnectionWithLinkedOrders(obDalMock, ordersPs);
      when(ordersPs.executeQuery()).thenThrow(new SQLException("boom"));

      JSONObject body = invoiceBodyNoDiscount("inv-5828-fail");
      NeoContext ctx = getDetailCtx("inv-5828-fail");
      ctx.setPreviousResult(NeoResponse.ok(body));

      NeoResponse result = new SalesInvoiceHeaderHandler().afterHandle(ctx);

      assertNotNull(result);
      assertEquals(200, result.getHttpStatus());
      JSONObject rec = result.getBody()
          .getJSONObject("response").getJSONArray("data").getJSONObject(0);
      assertFalse(rec.has("linkedOrders"));
      assertEquals("inv-5828-fail", rec.getString("id"));
    }
  }

  // ── SifSubRecordAttachments wiring (ETP-4888) ─────────────────────────────

  /**
   * Verifies that {@link SifSubRecordAttachments#enrich} is only invoked for detail GET
   * (recordId != null) — a list GET must never carry {@code aeatsiiFacturaId},
   * {@code tbaiSyncInvoiceId}, or {@code invoiceVerifactuId}.
   */
  @Test
  public void testSifSubRecordAttachmentsNotCalledForListView() throws Exception {
    JSONObject body = invoiceBody(false, 0.0, 100.0, 100.0);
    NeoContext ctx = getCtx(); // recordId = null — list view
    ctx.setPreviousResult(NeoResponse.ok(body));

    // No OBDal mock needed — SifSubRecordAttachments.enrich should not be reached
    NeoResponse result = new SalesInvoiceHeaderHandler().afterHandle(ctx);

    assertNotNull(result);
    JSONObject rec = result.getBody()
        .getJSONObject("response").getJSONArray("data").getJSONObject(0);

    assertFalse(rec.has("aeatsiiFacturaId"));
    assertFalse(rec.has("tbaiSyncInvoiceId"));
    assertFalse(rec.has("invoiceVerifactuId"));
  }

  // ── classifyDocType (via resolveSubtype) ──────────────────────────────────

  /**
   * Test accessor subclass that exposes resolveSubtype for direct testing.
   */
  private static class TestableSalesHandler extends SalesInvoiceHeaderHandler {
    public String callResolveSubtype(String docTypeId) {
      return resolveSubtype(docTypeId);
    }
  }

  @Test
  public void resolveSubtype_blankDocTypeId_returnsFac() {
    TestableSalesHandler h = new TestableSalesHandler();
    assertEquals("FAC", h.callResolveSubtype(null));
    assertEquals("FAC", h.callResolveSubtype(""));
    assertEquals("FAC", h.callResolveSubtype("   "));
  }

  @Test
  public void resolveSubtype_docTypeNotFound_returnsFac() {
    try (MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      when(dal.get(DocumentType.class, "dt-missing")).thenReturn(null);

      TestableSalesHandler h = new TestableSalesHandler();
      assertEquals("FAC", h.callResolveSubtype("dt-missing"));
    }
  }

  @Test
  public void resolveSubtype_arcCategory_returnsRectificativa() {
    try (MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);

      DocumentType dt = mock(DocumentType.class);
      when(dt.getDocumentCategory()).thenReturn("ARC");
      when(dal.get(DocumentType.class, "dt-arc")).thenReturn(dt);

      TestableSalesHandler h = new TestableSalesHandler();
      assertEquals("RECTIFICATIVA", h.callResolveSubtype("dt-arc"));
    }
  }

  @Test
  public void resolveSubtype_ariRmCategory_returnsRectificativa() {
    try (MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);

      DocumentType dt = mock(DocumentType.class);
      when(dt.getDocumentCategory()).thenReturn("ARI_RM");
      when(dal.get(DocumentType.class, "dt-ari-rm")).thenReturn(dt);

      TestableSalesHandler h = new TestableSalesHandler();
      assertEquals("RECTIFICATIVA", h.callResolveSubtype("dt-ari-rm"));
    }
  }

  /**
   * ETP-4737: the new unified rectificative doc type is driven primarily by the
   * {@code EM_Etsg_Isrectificative} flag, independent of {@code documentCategory} — proven here
   * with an otherwise-FAC category ("ARI", standard AR invoice) that only classifies as
   * RECTIFICATIVA because the flag is set.
   */
  @Test
  public void resolveSubtype_rectificativeFlagSet_returnsRectificativaRegardlessOfCategory() {
    AbstractInvoiceHeaderHandler.setRectificativeColumnPresentForTests(true);
    try (MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);

      DocumentType dt = mock(DocumentType.class);
      when(dt.getDocumentCategory()).thenReturn("ARI");
      when(dt.isEtsgIsRectificative()).thenReturn(true);
      when(dal.get(DocumentType.class, "dt-new-rectificativa")).thenReturn(dt);

      TestableSalesHandler h = new TestableSalesHandler();
      assertEquals("RECTIFICATIVA", h.callResolveSubtype("dt-new-rectificativa"));
    } finally {
      AbstractInvoiceHeaderHandler.setRectificativeColumnPresentForTests(null);
    }
  }

  /**
   * When the rectificative column is not present (SIF General not installed), classification
   * falls back to the legacy category-based rule even though the mock would otherwise report the
   * flag as set — {@link RectificativeSupport#isRectificative} must short-circuit to false.
   */
  @Test
  public void resolveSubtype_rectificativeColumnAbsent_fallsBackToCategory() {
    AbstractInvoiceHeaderHandler.setRectificativeColumnPresentForTests(false);
    try (MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);

      DocumentType dt = mock(DocumentType.class);
      when(dt.getDocumentCategory()).thenReturn("ARI");
      when(dal.get(DocumentType.class, "dt-ari-no-column")).thenReturn(dt);

      TestableSalesHandler h = new TestableSalesHandler();
      assertEquals("FAC", h.callResolveSubtype("dt-ari-no-column"));
    } finally {
      AbstractInvoiceHeaderHandler.setRectificativeColumnPresentForTests(null);
    }
  }

  /**
   * The static rule behind {@code classifyDocType} (its true/false cases are covered through
   * {@code resolveSubtype} above) is also called on an invoice whose document type may be unset —
   * the sales-invoice line pre-hook reads it off the parent. A missing type is not a rectificative.
   */
  @Test
  public void isRectificativeDocType_nullDocType_isFalse() {
    assertFalse(SalesInvoiceHeaderHandler.isRectificativeDocType(null));
  }

  @Test
  public void resolveSubtype_ariCategory_returnsFac() {
    try (MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);

      DocumentType dt = mock(DocumentType.class);
      when(dt.getDocumentCategory()).thenReturn("ARI");
      when(dal.get(DocumentType.class, "dt-ari")).thenReturn(dt);

      TestableSalesHandler h = new TestableSalesHandler();
      assertEquals("FAC", h.callResolveSubtype("dt-ari"));
    }
  }

  @Test
  public void resolveSubtype_otherCategory_returnsFac() {
    try (MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);

      DocumentType dt = mock(DocumentType.class);
      when(dt.getDocumentCategory()).thenReturn("MMO");
      when(dal.get(DocumentType.class, "dt-other")).thenReturn(dt);

      TestableSalesHandler h = new TestableSalesHandler();
      assertEquals("FAC", h.callResolveSubtype("dt-other"));
    }
  }

  @Test
  public void resolveSubtype_dbException_returnsFac() {
    try (MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      when(dal.get(DocumentType.class, "dt-err"))
          .thenThrow(new RuntimeException("DB error"));

      TestableSalesHandler h = new TestableSalesHandler();
      assertEquals("FAC", h.callResolveSubtype("dt-err"));
    }
  }

  // ── afterHandle(): the stored amount sign is passed through untouched ─────

  /**
   * Builds a body for subtype/sign tests with a specific transactionDocument field.
   */
  private static JSONObject invoiceBodyWithDocType(String docTypeId, double grand, double outstanding)
      throws Exception {
    JSONObject invoice = new JSONObject()
        .put("transactionDocument", docTypeId)
        .put("processed", false)
        .put("etgoTotalDiscount", 0.0)
        .put("grandTotalAmount", grand)
        .put("outstandingAmount", outstanding);
    return new JSONObject().put("response", new JSONObject().put("data", new JSONArray().put(invoice)));
  }

  /**
   * ETP-4841 regression guard for the deleted {@code applyAmountNegationForCredit}: a POSITIVE
   * Factura Rectificativa (via the legacy ARC / Credit Memo category) is an under-invoiced
   * correction that the customer OWES, so its amounts must reach the grid exactly as stored.
   * Forcing them negative made the list contradict the detail page and mislabelled a payable as a
   * "saldo a favor".
   */
  @Test
  public void afterHandle_positiveRectificativaViaArc_keepsPositiveAmounts() throws Exception {
    JSONObject body = invoiceBodyWithDocType("dt-arc", 150.0, 100.0);
    NeoContext ctx = getCtx(); // list mode — no recordId, no detail enrichment
    ctx.setPreviousResult(NeoResponse.ok(body));

    try (MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      DocumentType dt = mock(DocumentType.class);
      when(dt.getDocumentCategory()).thenReturn("ARC");
      when(dal.get(DocumentType.class, "dt-arc")).thenReturn(dt);

      NeoResponse result = new SalesInvoiceHeaderHandler().afterHandle(ctx);

      assertNotNull(result);
      JSONObject rec = result.getBody().getJSONObject("response").getJSONArray("data").getJSONObject(0);
      // The doc-type badge still says RECTIFICATIVA — only the SIGN rewriting is gone.
      assertEquals("RECTIFICATIVA", rec.getString("arInvoiceSubtype"));
      assertEquals(150.0, rec.getDouble("grandTotalAmount"), 0.001);
      assertEquals(100.0, rec.getDouble("outstandingAmount"), 0.001);
    }
  }

  /**
   * Same guard through the other legacy rectificative category (ARI_RM / Return Invoice): a
   * positive total is passed through untouched.
   */
  @Test
  public void afterHandle_positiveRectificativaViaAriRm_keepsPositiveAmounts() throws Exception {
    JSONObject body = invoiceBodyWithDocType("dt-ari-rm", 200.0, 200.0);
    NeoContext ctx = getCtx(); // list mode
    ctx.setPreviousResult(NeoResponse.ok(body));

    try (MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      DocumentType dt = mock(DocumentType.class);
      when(dt.getDocumentCategory()).thenReturn("ARI_RM");
      when(dal.get(DocumentType.class, "dt-ari-rm")).thenReturn(dt);

      NeoResponse result = new SalesInvoiceHeaderHandler().afterHandle(ctx);

      assertNotNull(result);
      JSONObject rec = result.getBody().getJSONObject("response").getJSONArray("data").getJSONObject(0);
      assertEquals("RECTIFICATIVA", rec.getString("arInvoiceSubtype"));
      assertEquals(200.0, rec.getDouble("grandTotalAmount"), 0.001);
      assertEquals(200.0, rec.getDouble("outstandingAmount"), 0.001);
    }
  }

  /**
   * A genuinely NEGATIVE rectificativa (the ordinary "saldo a favor" case) also passes through
   * unchanged — the handler neither negates nor re-negates, whatever the stored sign is.
   */
  @Test
  public void afterHandle_negativeRectificativa_keepsNegativeAmounts() throws Exception {
    JSONObject body = invoiceBodyWithDocType("dt-arc", -150.0, -100.0);
    NeoContext ctx = getCtx();
    ctx.setPreviousResult(NeoResponse.ok(body));

    try (MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      DocumentType dt = mock(DocumentType.class);
      when(dt.getDocumentCategory()).thenReturn("ARC");
      when(dal.get(DocumentType.class, "dt-arc")).thenReturn(dt);

      NeoResponse result = new SalesInvoiceHeaderHandler().afterHandle(ctx);

      assertNotNull(result);
      JSONObject rec = result.getBody().getJSONObject("response").getJSONArray("data").getJSONObject(0);
      assertEquals("RECTIFICATIVA", rec.getString("arInvoiceSubtype"));
      assertEquals(-150.0, rec.getDouble("grandTotalAmount"), 0.001);
      assertEquals(-100.0, rec.getDouble("outstandingAmount"), 0.001);
    }
  }

  /**
   * A NEGATIVE ordinary Factura (the case ETP-4841 made spendable in the payment modal) keeps both
   * its FAC subtype and its negative amounts: the handler must not "fix" the sign of a plain
   * invoice either.
   */
  @Test
  public void afterHandle_negativeOrdinaryFactura_keepsFacSubtypeAndNegativeAmounts() throws Exception {
    JSONObject body = invoiceBodyWithDocType("dt-ari", -80.0, -80.0);
    NeoContext ctx = getCtx();
    ctx.setPreviousResult(NeoResponse.ok(body));

    try (MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      DocumentType dt = mock(DocumentType.class);
      when(dt.getDocumentCategory()).thenReturn("ARI");
      when(dal.get(DocumentType.class, "dt-ari")).thenReturn(dt);

      NeoResponse result = new SalesInvoiceHeaderHandler().afterHandle(ctx);

      assertNotNull(result);
      JSONObject rec = result.getBody().getJSONObject("response").getJSONArray("data").getJSONObject(0);
      assertEquals("FAC", rec.getString("arInvoiceSubtype"));
      assertEquals(-80.0, rec.getDouble("grandTotalAmount"), 0.001);
      assertEquals(-80.0, rec.getDouble("outstandingAmount"), 0.001);
    }
  }

  // ── afterHandle(): enrichDocTypeLocked in detail view ───────────────────

  /**
   * Verifies that {@code docTypeLocked = true} is injected for detail-view GET responses
   * (i.e., when context carries a recordId).
   */
  @Test
  public void afterHandle_detailView_enrichesDocTypeLocked() throws Exception {
    JSONObject body = invoiceBodyNoDiscount("inv-lock");
    NeoContext ctx = getDetailCtx("inv-lock");
    ctx.setPreviousResult(NeoResponse.ok(body));

    try (MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      dalMock.when(OBDal::getReadOnlyInstance).thenReturn(dal);
      Connection conn = mock(Connection.class);
      when(dal.getConnection()).thenReturn(conn);
      PreparedStatement ps = mock(PreparedStatement.class);
      when(conn.prepareStatement(anyString())).thenReturn(ps);
      ResultSet rs = mock(ResultSet.class);
      when(ps.executeQuery()).thenReturn(rs);
      when(rs.next()).thenReturn(false); // no return receipt found

      NeoResponse result = new SalesInvoiceHeaderHandler().afterHandle(ctx);

      assertNotNull(result);
      JSONObject rec = result.getBody().getJSONObject("response").getJSONArray("data").getJSONObject(0);
      assertTrue("docTypeLocked must be true in detail view", rec.getBoolean("docTypeLocked"));
    }
  }

  /**
   * Verifies that a SQL exception in the detail enrichments is caught silently —
   * afterHandle still returns a valid response without rethrowing.
   */
  @Test
  public void testDetailEnrichmentSqlExceptionCaughtSilently() throws Exception {
    try (MockedStatic<OBDal> obDalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      obDalMock.when(OBDal::getInstance).thenReturn(dal);
      obDalMock.when(OBDal::getReadOnlyInstance).thenReturn(dal);
      Connection conn = mock(Connection.class);
      when(dal.getConnection()).thenReturn(conn);
      PreparedStatement ps = mock(PreparedStatement.class);
      when(conn.prepareStatement(anyString())).thenReturn(ps);
      when(ps.executeQuery()).thenThrow(new SQLException("connection closed"));

      JSONObject body = invoiceBodyNoDiscount("inv-004");
      NeoContext ctx = getDetailCtx("inv-004");
      ctx.setPreviousResult(NeoResponse.ok(body));

      NeoResponse result = new SalesInvoiceHeaderHandler().afterHandle(ctx);

      assertNotNull(result);
      assertEquals(200, result.getHttpStatus());
    }
  }

  // ── handle() — ETP-4388: discount recalculation must precede completion ─────
  //
  // AR mirror of PurchaseInvoiceHeaderHandlerTest#handle_completionAction_recalculatesDiscount-
  // BeforeCompleting / #handle_nonCompletionAction_doesNotRecalculateDiscount. The identical
  // reordering fix (AbstractOrderHeaderHandler.applyTotalDiscountBeforeComplete BEFORE
  // completeInvoiceIfNeeded) was applied to SalesInvoiceHeaderHandler.handle() but the AP-only
  // regression coverage never got an AR counterpart. These tests close that gap.

  /**
   * Regression for the review finding on ETP-4388: {@code completeInvoiceIfNeeded} must not
   * short-circuit {@code handle()} before {@code applyTotalDiscountBeforeComplete} runs, or the
   * discount line would be stale/missing when the document is completed. Verifies both that
   * {@code totalDiscountService.recalculate(...)} is actually invoked for a completion request,
   * and that it runs BEFORE {@code ProcessInvoiceUtil.process(...)}. CRUD-shape request (PATCH
   * with {@code documentAction=CO} in the body).
   */
  @Test
  public void handle_completionAction_recalculatesDiscountBeforeCompleting() throws Exception {
    JSONObject body = new JSONObject().put("documentAction", "CO");
    NeoContext ctx = NeoContext.builder()
        .httpMethod("PATCH")
        .endpointType(NeoEndpointType.CRUD)
        .recordId("ar-inv-discount-co")
        .requestBody(body)
        .build();

    VariablesSecureApp vars = new VariablesSecureApp("u", "c", "o", "r", "en_US");
    OBError success = new OBError();
    success.setType("Success");

    ProcessInvoiceUtil processInvoiceUtil = mock(ProcessInvoiceUtil.class);
    when(processInvoiceUtil.process(
        eq("ar-inv-discount-co"), eq("CO"), eq(""), eq(""), eq(""), any(), any()))
        .thenReturn(success);

    TotalDiscountService totalDiscountService = mock(TotalDiscountService.class);
    SalesInvoiceHeaderHandler handler = handlerWithTotalDiscountMock(totalDiscountService);

    try (MockedStatic<OBContext> obContextMock = Mockito.mockStatic(OBContext.class);
         MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class);
         MockedStatic<NeoDefaultsService> defaultsMock = Mockito.mockStatic(NeoDefaultsService.class);
         MockedStatic<WeldUtils> weldMock = Mockito.mockStatic(WeldUtils.class)) {
      obContextMock.when(() -> OBContext.setAdminMode(anyBoolean())).thenAnswer(i -> null);
      obContextMock.when(OBContext::restorePreviousMode).thenAnswer(i -> null);

      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      // InvoiceCompletionService flushes and clears the session before the process (ETP-6414).
      when(dal.getSession()).thenReturn(mock(Session.class));
      dalMock.when(OBDal::getReadOnlyInstance).thenReturn(dal);
      Connection conn = mock(Connection.class);
      PreparedStatement ps = mock(PreparedStatement.class);
      ResultSet rs = mock(ResultSet.class);
      when(dal.getConnection()).thenReturn(conn);
      when(conn.prepareStatement(anyString())).thenReturn(ps);
      when(ps.executeQuery()).thenReturn(rs);
      when(rs.next()).thenReturn(false);

      defaultsMock.when(() -> NeoDefaultsService.buildVariablesSecureApp(any())).thenReturn(vars);
      weldMock.when(() -> WeldUtils.getInstanceFromStaticBeanManager(ProcessInvoiceUtil.class))
          .thenReturn(processInvoiceUtil);
      when(dal.get(Process.class, "111")).thenReturn(mock(Process.class));

      NeoResponse result = handler.handle(ctx);

      assertNotNull(result);
      assertEquals(200, result.getHttpStatus());

      InOrder order = Mockito.inOrder(totalDiscountService, processInvoiceUtil);
      order.verify(totalDiscountService).recalculate("ar-inv-discount-co", true);
      order.verify(processInvoiceUtil).process(
          eq("ar-inv-discount-co"), eq("CO"), eq(""), eq(""), eq(""), any(), any());
    }
  }

  /**
   * ETP-5710 (same risk as the purchase side): a completion whose invoice still has a line with a
   * quantity and a price but a net amount of 0 is refused (422) before the total discount is
   * recalculated and before the document action runs.
   */
  @Test
  public void handle_completionWithLinesWithoutAmount_isRefusedBeforeAnythingRuns()
      throws Exception {
    JSONObject body = new JSONObject().put("documentAction", "CO");
    NeoContext ctx = NeoContext.builder()
        .httpMethod("PATCH")
        .endpointType(NeoEndpointType.CRUD)
        .recordId("ar-inv-zero-lines")
        .requestBody(body)
        .build();
    ProcessInvoiceUtil processInvoiceUtil = mock(ProcessInvoiceUtil.class);
    TotalDiscountService totalDiscountService = mock(TotalDiscountService.class);
    SalesInvoiceHeaderHandler handler = handlerWithTotalDiscountMock(totalDiscountService);

    try (MockedStatic<OBContext> obContextMock = Mockito.mockStatic(OBContext.class);
         MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class);
         MockedStatic<NeoDefaultsService> defaultsMock = Mockito.mockStatic(NeoDefaultsService.class);
         MockedStatic<WeldUtils> weldMock = Mockito.mockStatic(WeldUtils.class)) {
      obContextMock.when(() -> OBContext.setAdminMode(anyBoolean())).thenAnswer(i -> null);
      obContextMock.when(OBContext::restorePreviousMode).thenAnswer(i -> null);

      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      dalMock.when(OBDal::getReadOnlyInstance).thenReturn(dal);
      Connection conn = mock(Connection.class);
      PreparedStatement ps = mock(PreparedStatement.class);
      ResultSet rs = mock(ResultSet.class);
      when(dal.getConnection()).thenReturn(conn);
      when(conn.prepareStatement(anyString())).thenReturn(ps);
      when(ps.executeQuery()).thenReturn(rs);
      when(rs.next()).thenReturn(true, false);
      when(rs.getLong(1)).thenReturn(10L);
      weldMock.when(() -> WeldUtils.getInstanceFromStaticBeanManager(ProcessInvoiceUtil.class))
          .thenReturn(processInvoiceUtil);

      NeoResponse result = handler.handle(ctx);

      assertNotNull(result);
      assertEquals(422, result.getHttpStatus());
      Mockito.verify(totalDiscountService, Mockito.never()).recalculate(anyString(),
          anyBoolean());
      Mockito.verify(processInvoiceUtil, Mockito.never()).process(any(), any(), any(), any(),
          any(), any(), any());
    }
  }

  /**
   * ETP-6693: a record-process guard that refuses the completion (an empty mandatory custom field) answers
   * its 422 before the total discount is recalculated and before the document action runs: a pre-hook refusal
   * does not roll those writes back.
   */
  @Test
  public void handle_completionRefusedByARecordProcessGuard_returnsBeforeTheDiscountAndTheProcess()
      throws Exception {
    JSONObject body = new JSONObject().put("documentAction", "CO");
    NeoContext ctx = NeoContext.builder()
        .httpMethod("PATCH")
        .endpointType(NeoEndpointType.CRUD)
        .recordId("ar-inv-guarded")
        .requestBody(body)
        .build();
    ProcessInvoiceUtil processInvoiceUtil = mock(ProcessInvoiceUtil.class);
    TotalDiscountService totalDiscountService = mock(TotalDiscountService.class);
    SalesInvoiceHeaderHandler handler = handlerWithTotalDiscountMock(totalDiscountService);

    try (MockedStatic<OBContext> obContextMock = Mockito.mockStatic(OBContext.class);
         MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class);
         MockedStatic<NeoDefaultsService> defaultsMock = Mockito.mockStatic(NeoDefaultsService.class);
         MockedStatic<WeldUtils> weldMock = Mockito.mockStatic(WeldUtils.class);
         MockedStatic<NeoRecordProcessGuards> guards = Mockito.mockStatic(NeoRecordProcessGuards.class)) {
      obContextMock.when(() -> OBContext.setAdminMode(anyBoolean())).thenAnswer(i -> null);
      obContextMock.when(OBContext::restorePreviousMode).thenAnswer(i -> null);

      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      dalMock.when(OBDal::getReadOnlyInstance).thenReturn(dal);
      Connection conn = mock(Connection.class);
      PreparedStatement ps = mock(PreparedStatement.class);
      ResultSet rs = mock(ResultSet.class);
      when(dal.getConnection()).thenReturn(conn);
      when(conn.prepareStatement(anyString())).thenReturn(ps);
      when(ps.executeQuery()).thenReturn(rs);
      when(rs.next()).thenReturn(false); // no unpriced line: only the guard can refuse
      weldMock.when(() -> WeldUtils.getInstanceFromStaticBeanManager(ProcessInvoiceUtil.class))
          .thenReturn(processInvoiceUtil);
      guards.when(() -> NeoRecordProcessGuards.beforeDocAction(any(), eq("ar-inv-guarded"), eq("CO")))
          .thenReturn(NeoResponse.error(422, "custom field is mandatory"));

      NeoResponse result = handler.handle(ctx);

      assertNotNull(result);
      assertEquals(422, result.getHttpStatus());
      guards.verify(() -> NeoRecordProcessGuards.beforeDocAction(any(), eq("ar-inv-guarded"), eq("CO")));
      Mockito.verify(totalDiscountService, Mockito.never()).recalculate(anyString(), anyBoolean());
      Mockito.verify(processInvoiceUtil, Mockito.never()).process(any(), any(), any(), any(),
          any(), any(), any());
    }
  }

  /**
   * Non-completion requests must not trigger discount recalculation at all — only the CO path
   * does (guarded by {@code applyTotalDiscountBeforeComplete}'s own completion check).
   */
  @Test
  public void handle_nonCompletionAction_doesNotRecalculateDiscount() throws Exception {
    JSONObject body = new JSONObject().put("someOtherField", "x");
    NeoContext ctx = NeoContext.builder()
        .httpMethod("PATCH")
        .endpointType(NeoEndpointType.CRUD)
        .recordId("ar-inv-not-completing")
        .requestBody(body)
        .build();

    TotalDiscountService totalDiscountService = mock(TotalDiscountService.class);
    SalesInvoiceHeaderHandler handler = handlerWithTotalDiscountMock(totalDiscountService);

    try (MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);

      handler.handle(ctx);

      Mockito.verifyNoInteractions(totalDiscountService);
    }
  }

  // ── VERI*FACTU invoice type: a write may only set a code GO offers ────────────

  private static final String VF_INV_TYPE = "etvfacInvType";

  /** A CRUD write of {@code etvfacInvType = value} on {@code recordId} (null = create). */
  private static NeoContext invTypeWriteCtx(String method, String recordId, Object value)
      throws JSONException {
    return invTypeWriteBodyCtx(method, recordId, new JSONObject().put(VF_INV_TYPE, value));
  }

  /** A CRUD write of {@code body} on {@code recordId} (null = create). */
  private static NeoContext invTypeWriteBodyCtx(String method, String recordId,
      JSONObject body) {
    return NeoContext.builder()
        .specName("sales-invoice").entityName("header")
        .httpMethod(method)
        .endpointType(NeoEndpointType.CRUD)
        .recordId(recordId)
        .requestBody(body)
        .build();
  }

  /**
   * Runs {@code handle()} against a stored draft whose {@code etvfacInvType} is
   * {@code storedInvType}, and checks nothing was saved through the DAL.
   */
  private static NeoResponse handleInvTypeWrite(NeoContext ctx, String storedInvType)
      throws Exception {
    return handleInvTypeWriteStubbed(ctx, dal -> {
      Invoice stored = mock(Invoice.class);
      when(stored.getEtvfacInvType()).thenReturn(storedInvType);
      when(stored.isProcessed()).thenReturn(false);
      if (ctx.getRecordId() != null) {
        when(dal.get(Invoice.class, ctx.getRecordId())).thenReturn(stored);
      }
    });
  }

  /**
   * Runs {@code handle()} with the stored invoice read stubbed by {@code stubStored}, and checks
   * nothing was saved through the DAL.
   */
  private static NeoResponse handleInvTypeWriteStubbed(NeoContext ctx,
      Consumer<OBDal> stubStored) throws Exception {
    SalesInvoiceHeaderHandler handler = handlerWithTotalDiscountMock(
        mock(TotalDiscountService.class));
    try (MockedStatic<OBContext> obContextMock = Mockito.mockStatic(OBContext.class);
         MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      dalMock.when(OBDal::getReadOnlyInstance).thenReturn(dal);
      stubStored.accept(dal);
      NeoResponse result = handler.handle(ctx);
      Mockito.verify(dal, Mockito.never()).save(any());
      return result;
    }
  }

  private static void assertInvTypeRefused(NeoResponse result) throws JSONException {
    assertNotNull("a VERI*FACTU type GO does not offer must be refused", result);
    assertEquals(422, result.getHttpStatus());
    JSONObject body = result.getBody();
    assertFalse(body.getBoolean("success"));
    assertEquals(VerifactuInvTypeGuard.MSG_INV_TYPE_NOT_OFFERED,
        body.getJSONArray("messageKeys").getString(0));
    String message = body.getString("message");
    assertTrue(message, message.contains(VF_INV_TYPE));
    for (String code : List.of("F1", "F2", "R1", "R2", "R3", "R4", "R5")) {
      assertTrue(message, message.contains(code));
    }
  }

  /** ETP-6419: an update that changes etvfacInvType to F3 (never offered by the UI) is refused. */
  @Test
  public void handle_updateSettingVerifactuInvTypeF3_isRefused() throws Exception {
    assertInvTypeRefused(handleInvTypeWrite(invTypeWriteCtx("PATCH", "inv-f3", "F3"), "F1"));
  }

  /** ETP-6419: same rule on PUT (REST full update), with a code outside any VERI*FACTU list. */
  @Test
  public void handle_putSettingUnknownVerifactuInvType_isRefused() throws Exception {
    assertInvTypeRefused(handleInvTypeWrite(invTypeWriteCtx("PUT", "inv-xx", "XX"), "F1"));
  }

  /** ETP-6419: a create that sets etvfacInvType to F3 is refused. */
  @Test
  public void handle_createWithVerifactuInvTypeF3_isRefused() throws Exception {
    assertInvTypeRefused(handleInvTypeWrite(invTypeWriteCtx("POST", null, "F3"), null));
  }

  /**
   * ETP-6419: a draft that already holds F3 (created in Classic) stays editable — echoing the
   * unchanged value is not a change, so it is not refused.
   */
  @Test
  public void handle_updateEchoingStoredVerifactuInvTypeF3_isNotRefused() throws Exception {
    NeoResponse result = handleInvTypeWrite(invTypeWriteCtx("PATCH", "inv-f3-echo", "F3"), "F3");
    assertTrue("an unchanged F3 must not be refused",
        result == null || result.getHttpStatus() != 422);
  }

  /** ETP-6419: every code GO offers (F1, F2, R1-R5) is accepted, on update and on create. */
  @Test
  public void handle_writeWithOfferedVerifactuInvType_isNotRefused() throws Exception {
    for (String code : List.of("F1", "F2", "R1", "R2", "R3", "R4", "R5")) {
      NeoResponse update = handleInvTypeWrite(invTypeWriteCtx("PATCH", "inv-ok", code), "F3");
      assertTrue(code + " on update", update == null || update.getHttpStatus() != 422);
      NeoResponse create = handleInvTypeWrite(invTypeWriteCtx("POST", null, code), null);
      assertTrue(code + " on create", create == null || create.getHttpStatus() != 422);
    }
  }

  private static void assertInvTypeNotRefused(String why, NeoResponse result) {
    assertTrue(why, result == null || result.getHttpStatus() != 422);
  }

  /**
   * ETP-6419: when the stored invoice is not found, an F3 on PATCH counts as a change and is
   * refused — the guard fails closed.
   */
  @Test
  public void handle_updateSettingF3WhenStoredInvoiceMissing_isRefused() throws Exception {
    NeoContext ctx = invTypeWriteCtx("PATCH", "inv-gone", "F3");
    assertInvTypeRefused(handleInvTypeWriteStubbed(ctx,
        dal -> when(dal.get(Invoice.class, "inv-gone")).thenReturn(null)));
  }

  /** ETP-6419: when reading the stored invoice throws, an F3 on PATCH is still refused. */
  @Test
  public void handle_updateSettingF3WhenStoredInvoiceReadFails_isRefused() throws Exception {
    NeoContext ctx = invTypeWriteCtx("PATCH", "inv-broken", "F3");
    assertInvTypeRefused(handleInvTypeWriteStubbed(ctx,
        dal -> when(dal.get(Invoice.class, "inv-broken"))
            .thenThrow(new RuntimeException("read failed"))));
  }

  /** ETP-6419: a reference object {@code {id:"F3"}} names F3 just like the plain string. */
  @Test
  public void handle_createWithVerifactuInvTypeF3AsReferenceObject_isRefused() throws Exception {
    assertInvTypeRefused(handleInvTypeWrite(
        invTypeWriteCtx("POST", null, new JSONObject().put("id", "F3")), null));
  }

  /** ETP-6419: surrounding whitespace does not hide F3 on a create. */
  @Test
  public void handle_createWithPaddedVerifactuInvTypeF3_isRefused() throws Exception {
    NeoResponse result = handleInvTypeWrite(invTypeWriteCtx("POST", null, " F3 "), null);
    assertInvTypeRefused(result);
    assertEquals("F3", result.getBody().getJSONObject("messageParams").getString("value"));
  }

  /** ETP-6419: echoing a stored F3 padded or as a reference object is not a change. */
  @Test
  public void handle_updateEchoingStoredF3PaddedOrAsReference_isNotRefused() throws Exception {
    assertInvTypeNotRefused("padded echo",
        handleInvTypeWrite(invTypeWriteCtx("PATCH", "inv-f3", " F3 "), "F3"));
    assertInvTypeNotRefused("reference-object echo", handleInvTypeWrite(
        invTypeWriteCtx("PATCH", "inv-f3", new JSONObject().put("id", "F3")), "F3"));
  }

  /** ETP-6419: clearing the field (null, JSON null, blank) or omitting it is not refused. */
  @Test
  public void handle_writeWithBlankOrMissingVerifactuInvType_isNotRefused() throws Exception {
    assertInvTypeNotRefused("JSON null", handleInvTypeWrite(
        invTypeWriteCtx("POST", null, JSONObject.NULL), null));
    assertInvTypeNotRefused("null", handleInvTypeWrite(
        invTypeWriteCtx("POST", null, null), null));
    assertInvTypeNotRefused("blank", handleInvTypeWrite(
        invTypeWriteCtx("POST", null, ""), null));
    assertInvTypeNotRefused("missing", handleInvTypeWrite(
        invTypeWriteBodyCtx("POST", null, new JSONObject().put("description", "x")), null));
    assertInvTypeNotRefused("JSON null on update", handleInvTypeWrite(
        invTypeWriteCtx("PATCH", "inv-clear", JSONObject.NULL), "F1"));
  }

  // ── ETP-6419 QA pass 1: the offered set depends on the invoice's document type ──

  private static final String NORMAL_DOC_TYPE = "dt-normal";
  private static final String RECT_DOC_TYPE = "dt-rect";
  private static final List<String> NORMAL_TYPES = List.of("F1", "F2");
  private static final List<String> RECT_TYPES = List.of("R1", "R2", "R3", "R4", "R5");

  private static DocumentType docType(boolean rectificative) {
    DocumentType dt = mock(DocumentType.class);
    when(dt.isEtsgIsRectificative()).thenReturn(rectificative);
    when(dt.getId()).thenReturn(rectificative ? RECT_DOC_TYPE : NORMAL_DOC_TYPE);
    return dt;
  }

  /**
   * Runs {@code handle()} with SIF General's rectificative column present (unless
   * {@code columnPresent} is false), both document types readable by id, and a stored draft
   * holding {@code storedInvType} on {@code storedDocType} (null = none).
   */
  private static NeoResponse handleInvTypeWriteWithDocTypes(NeoContext ctx, String storedInvType,
      Boolean storedRectificative, boolean columnPresent) throws Exception {
    RectificativeSupport.setColumnPresentForTests(columnPresent);
    try {
      return handleInvTypeWriteStubbed(ctx, dal -> {
        DocumentType normal = docType(false);
        DocumentType rect = docType(true);
        when(dal.get(DocumentType.class, NORMAL_DOC_TYPE)).thenReturn(normal);
        when(dal.get(DocumentType.class, RECT_DOC_TYPE)).thenReturn(rect);
        if (ctx.getRecordId() != null) {
          Invoice stored = mock(Invoice.class);
          when(stored.getEtvfacInvType()).thenReturn(storedInvType);
          DocumentType storedDt = storedRectificative == null ? null
              : (storedRectificative ? rect : normal);
          when(stored.getTransactionDocument()).thenReturn(storedDt);
          when(dal.get(Invoice.class, ctx.getRecordId())).thenReturn(stored);
        }
      });
    } finally {
      RectificativeSupport.setColumnPresentForTests(null);
    }
  }

  private static NeoResponse handleInvTypeWriteWithDocTypes(NeoContext ctx, String storedInvType,
      Boolean storedRectificative) throws Exception {
    return handleInvTypeWriteWithDocTypes(ctx, storedInvType, storedRectificative, true);
  }

  private static NeoContext invTypeWithDocTypeCtx(String method, String recordId, String invType,
      String docTypeId) throws JSONException {
    return invTypeWriteBodyCtx(method, recordId, new JSONObject()
        .put(VF_INV_TYPE, invType).put("transactionDocument", docTypeId));
  }

  /** The refusal names exactly {@code allowed} in messageParams and in the English message. */
  private static void assertInvTypeRefusedWith(NeoResponse result, List<String> allowed)
      throws JSONException {
    assertNotNull("must be refused", result);
    assertEquals(422, result.getHttpStatus());
    JSONObject body = result.getBody();
    assertEquals(VerifactuInvTypeGuard.MSG_INV_TYPE_NOT_OFFERED,
        body.getJSONArray("messageKeys").getString(0));
    JSONArray sent = body.getJSONObject("messageParams").getJSONArray("allowed");
    List<String> got = new java.util.ArrayList<>();
    for (int i = 0; i < sent.length(); i++) {
      got.add(sent.getString(i));
    }
    assertEquals(allowed, got);
    assertTrue(body.getString("message"),
        body.getString("message").contains("must be one of " + String.join(", ", allowed)));
  }

  /** ETP-6419 CP-4: a create of an ordinary Factura with R2 is refused; only F1/F2 are offered. */
  @Test
  public void handle_createOrdinaryInvoiceWithRectificationCode_isRefused() throws Exception {
    assertInvTypeRefusedWith(handleInvTypeWriteWithDocTypes(
        invTypeWithDocTypeCtx("POST", null, "R2", NORMAL_DOC_TYPE), null, null), NORMAL_TYPES);
  }

  /** ETP-6419 CP-4: an update setting R1 on a stored ordinary Factura is refused. */
  @Test
  public void handle_updateOrdinaryInvoiceToRectificationCode_isRefused() throws Exception {
    assertInvTypeRefusedWith(handleInvTypeWriteWithDocTypes(
        invTypeWriteCtx("PATCH", "inv-normal", "R1"), "F1", false), NORMAL_TYPES);
  }

  /**
   * ETP-6419 CP-7: an update setting F1 on a rectificative is refused, instead of answering 200
   * and having the after-write defaults clear it (the stored value is null on a rectificative).
   */
  @Test
  public void handle_updateRectificativeToNormalType_isRefused() throws Exception {
    assertInvTypeRefusedWith(handleInvTypeWriteWithDocTypes(
        invTypeWriteCtx("PATCH", "inv-rect", "F1"), null, true), RECT_TYPES);
    assertInvTypeRefusedWith(handleInvTypeWriteWithDocTypes(
        invTypeWriteCtx("PUT", "inv-rect", "F2"), "R1", true), RECT_TYPES);
  }

  /** ETP-6419: a create of a rectificative with F1 is refused; only R1-R5 are offered. */
  @Test
  public void handle_createRectificativeWithNormalType_isRefused() throws Exception {
    assertInvTypeRefusedWith(handleInvTypeWriteWithDocTypes(
        invTypeWithDocTypeCtx("POST", null, "F1", RECT_DOC_TYPE), null, null), RECT_TYPES);
  }

  /**
   * ETP-6419 CP-12: MCP {@code etendo_create} fills the AD default {@code F1} before the pre-hook,
   * so on a rectificative the caller sent no type for, the body's {@code F1} is not the caller's
   * and must not be refused. When the channel lists the field as sent, the same value is refused.
   */
  @Test
  public void handle_createRectificativeWithF1_isRefusedOnlyWhenTheCallerSentIt()
      throws Exception {
    NeoContext defaulted = invTypeWithDocTypeCtx("POST", null, "F1", RECT_DOC_TYPE);
    defaulted.setAttribute(NeoContext.ATTR_CLIENT_PROVIDED_FIELDS,
        java.util.Set.of("transactionDocument", "businessPartner"));
    assertInvTypeNotRefused("a defaulted F1 is not the caller's choice",
        handleInvTypeWriteWithDocTypes(defaulted, null, null));

    NeoContext sent = invTypeWithDocTypeCtx("POST", null, "F1", RECT_DOC_TYPE);
    sent.setAttribute(NeoContext.ATTR_CLIENT_PROVIDED_FIELDS,
        java.util.Set.of("transactionDocument", VF_INV_TYPE));
    assertInvTypeRefusedWith(handleInvTypeWriteWithDocTypes(sent, null, null), RECT_TYPES);
  }

  /** ETP-6419 CP-12: an {@code F3} the caller sent is refused on a channel that lists sent keys. */
  @Test
  public void handle_createWithF3ListedAsSent_isRefused() throws Exception {
    for (String docTypeId : List.of(NORMAL_DOC_TYPE, RECT_DOC_TYPE)) {
      NeoContext ctx = invTypeWithDocTypeCtx("POST", null, "F3", docTypeId);
      ctx.setAttribute(NeoContext.ATTR_CLIENT_PROVIDED_FIELDS,
          java.util.Set.of("transactionDocument", VF_INV_TYPE));
      assertInvTypeRefusedWith(handleInvTypeWriteWithDocTypes(ctx, null, null),
          NORMAL_DOC_TYPE.equals(docTypeId) ? NORMAL_TYPES : RECT_TYPES);
    }
  }

  /** ETP-6419 CP-12: the sent-keys attribute only exempts creates; an update never consults it. */
  @Test
  public void handle_updateIgnoresTheSentKeysAttribute() throws Exception {
    NeoContext ctx = invTypeWriteCtx("PUT", "inv-rect", "F1");
    ctx.setAttribute(NeoContext.ATTR_CLIENT_PROVIDED_FIELDS,
        java.util.Set.of("transactionDocument"));
    assertInvTypeRefusedWith(handleInvTypeWriteWithDocTypes(ctx, null, true), RECT_TYPES);
  }

  /** ETP-6419: F3 on an ordinary Factura is refused with the ordinary set, not the full one. */
  @Test
  public void handle_updateOrdinaryInvoiceToF3_isRefusedWithOrdinarySet() throws Exception {
    assertInvTypeRefusedWith(handleInvTypeWriteWithDocTypes(
        invTypeWriteCtx("PATCH", "inv-normal", "F3"), "F1", false), NORMAL_TYPES);
  }

  /** ETP-6419: the codes offered for the document type are accepted, on create and on update. */
  @Test
  public void handle_writeWithTypeOfferedForDocType_isNotRefused() throws Exception {
    for (String code : NORMAL_TYPES) {
      assertInvTypeNotRefused(code + " create", handleInvTypeWriteWithDocTypes(
          invTypeWithDocTypeCtx("POST", null, code, NORMAL_DOC_TYPE), null, null));
      assertInvTypeNotRefused(code + " update", handleInvTypeWriteWithDocTypes(
          invTypeWriteCtx("PATCH", "inv-normal", code), "F3", false));
    }
    for (String code : RECT_TYPES) {
      assertInvTypeNotRefused(code + " create", handleInvTypeWriteWithDocTypes(
          invTypeWithDocTypeCtx("POST", null, code, RECT_DOC_TYPE), null, null));
      assertInvTypeNotRefused(code + " update", handleInvTypeWriteWithDocTypes(
          invTypeWriteCtx("PATCH", "inv-rect", code), null, true));
    }
  }

  /** ETP-6419: the document type the body sends wins over the stored one on an update. */
  @Test
  public void handle_updateChangingDocType_usesTheSentDocType() throws Exception {
    assertInvTypeNotRefused("R1 with a rectificative sent", handleInvTypeWriteWithDocTypes(
        invTypeWithDocTypeCtx("PATCH", "inv-normal", "R1", RECT_DOC_TYPE), "F1", false));
    assertInvTypeRefusedWith(handleInvTypeWriteWithDocTypes(
        invTypeWithDocTypeCtx("PATCH", "inv-rect", "R1", NORMAL_DOC_TYPE), null, true),
        NORMAL_TYPES);
    // Review W1: echoing the stored R1 while moving a rectificative to an ordinary type is a
    // change — it would otherwise leave an R code on an ordinary invoice, which nothing clears.
    assertInvTypeRefusedWith(handleInvTypeWriteWithDocTypes(
        invTypeWithDocTypeCtx("PATCH", "inv-rect", "R1", NORMAL_DOC_TYPE), "R1", true),
        NORMAL_TYPES);
    // ...while echoing it with the SAME document type sent is still not a change.
    assertInvTypeNotRefused("R1 echoed with its own doc type", handleInvTypeWriteWithDocTypes(
        invTypeWithDocTypeCtx("PATCH", "inv-normal", "R1", NORMAL_DOC_TYPE), "R1", false));
  }

  /**
   * Review S1: on an update whose sent document type id does not resolve, the stored invoice's
   * document type decides before the full set does.
   */
  @Test
  public void handle_updateWithUnresolvableSentDocType_usesTheStoredDocType() throws Exception {
    assertInvTypeRefusedWith(handleInvTypeWriteWithDocTypes(
        invTypeWithDocTypeCtx("PATCH", "inv-normal", "R2", "dt-unknown"), "F1", false),
        NORMAL_TYPES);
    assertInvTypeRefusedWith(handleInvTypeWriteWithDocTypes(
        invTypeWithDocTypeCtx("PATCH", "inv-rect", "F1", "dt-unknown"), null, true),
        RECT_TYPES);
  }

  /** ETP-6419: echoing an unchanged stored value outside the set is still not refused. */
  @Test
  public void handle_updateEchoingStoredValueOutsideDocTypeSet_isNotRefused() throws Exception {
    assertInvTypeNotRefused("R2 echoed on ordinary", handleInvTypeWriteWithDocTypes(
        invTypeWriteCtx("PATCH", "inv-normal", "R2"), "R2", false));
    assertInvTypeNotRefused("F1 echoed on rectificative", handleInvTypeWriteWithDocTypes(
        invTypeWriteCtx("PATCH", "inv-rect", "F1"), "F1", true));
  }

  /**
   * ETP-6419: when the document type cannot be resolved (unknown id, none stored, SIF General's
   * column absent) the full offered set applies — an unknown kind never blocks a write.
   */
  @Test
  public void handle_writeWithUnresolvableDocType_fallsBackToFullOfferedSet() throws Exception {
    assertInvTypeNotRefused("unknown doc type id", handleInvTypeWriteWithDocTypes(
        invTypeWithDocTypeCtx("POST", null, "R2", "dt-unknown"), null, null));
    assertInvTypeNotRefused("no stored doc type", handleInvTypeWriteWithDocTypes(
        invTypeWriteCtx("PATCH", "inv-nodt", "R2"), "F1", null));
    assertInvTypeNotRefused("column absent", handleInvTypeWriteWithDocTypes(
        invTypeWithDocTypeCtx("POST", null, "R2", NORMAL_DOC_TYPE), null, null, false));
    assertInvTypeRefusedWith(handleInvTypeWriteWithDocTypes(
        invTypeWithDocTypeCtx("POST", null, "F3", "dt-unknown"), null, null),
        List.of("F1", "F2", "R1", "R2", "R3", "R4", "R5"));
  }

  /**
   * ETP-6419: when reading the sent document type throws, the kind is unknown and the full offered
   * set applies — a document type read failure never blocks a write.
   */
  @Test
  public void handle_writeWhenDocTypeReadFails_fallsBackToFullOfferedSet() throws Exception {
    String brokenDocType = "dt-broken";
    RectificativeSupport.setColumnPresentForTests(true);
    try {
      Consumer<OBDal> failingDocTypeRead = dal -> when(dal.get(DocumentType.class, brokenDocType))
          .thenThrow(new RuntimeException("doc type read failed"));
      assertInvTypeNotRefused("R2 with an unreadable doc type", handleInvTypeWriteStubbed(
          invTypeWithDocTypeCtx("POST", null, "R2", brokenDocType), failingDocTypeRead));
      assertInvTypeNotRefused("F1 with an unreadable doc type", handleInvTypeWriteStubbed(
          invTypeWithDocTypeCtx("POST", null, "F1", brokenDocType), failingDocTypeRead));
      assertInvTypeRefusedWith(handleInvTypeWriteStubbed(
          invTypeWithDocTypeCtx("POST", null, "F3", brokenDocType), failingDocTypeRead),
          List.of("F1", "F2", "R1", "R2", "R3", "R4", "R5"));
    } finally {
      RectificativeSupport.setColumnPresentForTests(null);
    }
  }

  /**
   * ETP-6419: on an update that sends a document type while the stored invoice has none, the body
   * moves the invoice to a document type, so an echoed stored value is re-checked against the
   * sent document type's set instead of being exempted.
   */
  @Test
  public void handle_updateSendingDocTypeOnInvoiceWithoutOne_rechecksEchoedValue()
      throws Exception {
    assertInvTypeRefusedWith(handleInvTypeWriteWithDocTypes(
        invTypeWithDocTypeCtx("PATCH", "inv-nodt", "R1", NORMAL_DOC_TYPE), "R1", null),
        NORMAL_TYPES);
    assertInvTypeRefusedWith(handleInvTypeWriteWithDocTypes(
        invTypeWithDocTypeCtx("PATCH", "inv-nodt", "F1", RECT_DOC_TYPE), "F1", null),
        RECT_TYPES);
    assertInvTypeNotRefused("echoed F1 offered for the sent ordinary type",
        handleInvTypeWriteWithDocTypes(
            invTypeWithDocTypeCtx("PATCH", "inv-nodt", "F1", NORMAL_DOC_TYPE), "F1", null));
  }

  /**
   * ETP-6419: a POST that carries a recordId is a create — the stored value is not read, so
   * echoing it is no exemption, and the stored document type does not decide the offered set.
   */
  @Test
  public void handle_postWithRecordId_isCheckedAsACreate() throws Exception {
    // On a PATCH this echo would be exempt (handle_updateEchoingStoredVerifactuInvTypeF3_...).
    assertInvTypeRefused(handleInvTypeWrite(invTypeWriteCtx("POST", "inv-f3", "F3"), "F3"));
    // On a PATCH the stored ordinary type would refuse R2 with F1/F2; a create of unknown kind
    // falls back to the full set.
    assertInvTypeNotRefused("R2 on POST over a stored ordinary invoice",
        handleInvTypeWriteWithDocTypes(invTypeWriteCtx("POST", "inv-normal", "R2"), "R2", false));
    assertInvTypeRefusedWith(handleInvTypeWriteWithDocTypes(
        invTypeWriteCtx("POST", "inv-normal", "F3"), "F3", false),
        List.of("F1", "F2", "R1", "R2", "R3", "R4", "R5"));
  }

  /** ETP-6419: the match is case-sensitive, so a lowercase {@code f3} is not an offered code. */
  @Test
  public void handle_createWithLowercaseVerifactuInvTypeF3_isRefused() throws Exception {
    assertInvTypeRefused(handleInvTypeWrite(invTypeWriteCtx("POST", null, "f3"), null));
  }

  /**
   * ACTION-shape completion request (POST /action/documentAction with
   * {@code fieldValues.documentAction=CO} — the shape sent by the draft-mode confirm button) must
   * also recalculate the discount BEFORE completing. Closes the shape-coverage gap: the CRUD-shape
   * ordering was covered above (and, for AP, in PurchaseInvoiceHeaderHandlerTest), but neither
   * side had a regression test for the ACTION shape.
   */
  @Test
  public void handle_actionShapeCompletionAction_recalculatesDiscountBeforeCompleting()
      throws Exception {
    JSONObject fieldValues = new JSONObject().put("documentAction", "CO");
    JSONObject body = new JSONObject().put("fieldValues", fieldValues);
    NeoContext ctx = NeoContext.builder()
        .httpMethod("POST")
        .endpointType(NeoEndpointType.ACTION)
        .fieldName("documentAction")
        .recordId("ar-inv-action-co")
        .requestBody(body)
        .build();

    VariablesSecureApp vars = new VariablesSecureApp("u", "c", "o", "r", "en_US");
    OBError success = new OBError();
    success.setType("Success");

    ProcessInvoiceUtil processInvoiceUtil = mock(ProcessInvoiceUtil.class);
    when(processInvoiceUtil.process(
        eq("ar-inv-action-co"), eq("CO"), eq(""), eq(""), eq(""), any(), any()))
        .thenReturn(success);

    TotalDiscountService totalDiscountService = mock(TotalDiscountService.class);
    SalesInvoiceHeaderHandler handler = handlerWithTotalDiscountMock(totalDiscountService);

    try (MockedStatic<OBContext> obContextMock = Mockito.mockStatic(OBContext.class);
         MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class);
         MockedStatic<NeoDefaultsService> defaultsMock = Mockito.mockStatic(NeoDefaultsService.class);
         MockedStatic<WeldUtils> weldMock = Mockito.mockStatic(WeldUtils.class)) {
      obContextMock.when(() -> OBContext.setAdminMode(anyBoolean())).thenAnswer(i -> null);
      obContextMock.when(OBContext::restorePreviousMode).thenAnswer(i -> null);

      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      // InvoiceCompletionService flushes and clears the session before the process (ETP-6414).
      when(dal.getSession()).thenReturn(mock(Session.class));
      dalMock.when(OBDal::getReadOnlyInstance).thenReturn(dal);
      Connection conn = mock(Connection.class);
      PreparedStatement ps = mock(PreparedStatement.class);
      ResultSet rs = mock(ResultSet.class);
      when(dal.getConnection()).thenReturn(conn);
      when(conn.prepareStatement(anyString())).thenReturn(ps);
      when(ps.executeQuery()).thenReturn(rs);
      when(rs.next()).thenReturn(false);

      defaultsMock.when(() -> NeoDefaultsService.buildVariablesSecureApp(any())).thenReturn(vars);
      weldMock.when(() -> WeldUtils.getInstanceFromStaticBeanManager(ProcessInvoiceUtil.class))
          .thenReturn(processInvoiceUtil);
      when(dal.get(Process.class, "111")).thenReturn(mock(Process.class));

      NeoResponse result = handler.handle(ctx);

      assertNotNull(result);
      assertEquals(200, result.getHttpStatus());

      InOrder order = Mockito.inOrder(totalDiscountService, processInvoiceUtil);
      order.verify(totalDiscountService).recalculate("ar-inv-action-co", true);
      order.verify(processInvoiceUtil).process(
          eq("ar-inv-action-co"), eq("CO"), eq(""), eq(""), eq(""), any(), any());
    }
  }

  // ── ETP-5238: paymentMethod SELECTOR is independent of Financial Account ────

  /**
   * A SELECTOR context wired with an AD Tab/Window pair whose {@code isSalesTransaction()} is
   * {@code true} — the sales-invoice window declares {@link
   * com.etendoerp.go.schemaforge.handlers.PaymentMethodSelectorSupport.DirectionFallback#WINDOW},
   * so this is what the handler resolves direction from once the {@code IsSOTrx} request param
   * is absent.
   */
  private static NeoContext salesWindowSelectorCtx() {
    Window window = mock(Window.class);
    when(window.isSalesTransaction()).thenReturn(true);
    Tab tab = mock(Tab.class);
    when(tab.getWindow()).thenReturn(window);
    return NeoContext.builder()
        .specName("sales-invoice").entityName("header").httpMethod("GET")
        .endpointType(NeoEndpointType.SELECTOR).fieldName("paymentMethod")
        .adTab(tab).build();
  }

  private void stubPaymentMethodSelectorRequest(MockedStatic<RequestContext> reqCtx,
      Map<String, String> params) {
    RequestContext requestContext = mock(RequestContext.class);
    HttpServletRequest request = mock(HttpServletRequest.class);
    reqCtx.when(RequestContext::get).thenReturn(requestContext);
    when(requestContext.getRequest()).thenReturn(request);
    when(request.getParameter(anyString())).thenReturn(null);

    Map<String, String[]> parameterMap = new HashMap<>();
    for (Map.Entry<String, String> entry : params.entrySet()) {
      parameterMap.put(entry.getKey(), new String[] { entry.getValue() });
    }
    when(request.getParameterMap()).thenReturn(parameterMap);
  }

  @SuppressWarnings("unchecked")
  private ArgumentCaptor<Criterion> stubPaymentMethodCriteria(MockedStatic<OBDal> obDal,
      List<FIN_PaymentMethod> rows) {
    OBDal obDalMock = mock(OBDal.class);
    obDal.when(OBDal::getInstance).thenReturn(obDalMock);
    OBCriteria<FIN_PaymentMethod> criteria = mock(OBCriteria.class);
    when(obDalMock.createCriteria(FIN_PaymentMethod.class)).thenReturn(criteria);
    ArgumentCaptor<Criterion> captor = ArgumentCaptor.forClass(Criterion.class);
    when(criteria.add(captor.capture())).thenReturn(criteria);
    when(criteria.addOrderBy(any(), anyBoolean())).thenReturn(criteria);
    when(criteria.setMaxResults(anyInt())).thenReturn(criteria);
    when(criteria.setFirstResult(anyInt())).thenReturn(criteria);
    when(criteria.count()).thenReturn(rows.size());
    when(criteria.list()).thenReturn(rows);
    return captor;
  }

  /** Renders every captured restriction (read only AFTER invoking the method under test). */
  private List<String> renderedCriteria(ArgumentCaptor<Criterion> captor) {
    return captor.getAllValues().stream().map(Criterion::toString)
        .collect(java.util.stream.Collectors.toList());
  }

  /**
   * The paymentMethod SELECTOR request must be served by
   * {@code com.etendoerp.go.schemaforge.handlers.PaymentMethodSelectorSupport}, short-circuiting
   * before {@code postingService}/{@code totalDiscountService} or any ACTION delegate is reached,
   * and — since this window declares the {@code WINDOW} direction fallback — the criteria built
   * when {@code IsSOTrx} is absent must be against {@code payinAllow}, never {@code payoutAllow}.
   */
  @Test
  @SuppressWarnings("unchecked")
  public void testHandleServesPaymentMethodSelectorIndependentOfFinancialAccount() throws Exception {
    NeoContext ctx = salesWindowSelectorCtx();

    try (MockedStatic<RequestContext> reqCtx = Mockito.mockStatic(RequestContext.class);
        MockedStatic<OBDal> obDal = Mockito.mockStatic(OBDal.class);
        MockedStatic<OBContext> obCtxMock = Mockito.mockStatic(OBContext.class)) {
      stubPaymentMethodSelectorRequest(reqCtx, Collections.emptyMap());

      ArgumentCaptor<Criterion> captor = stubPaymentMethodCriteria(obDal, Collections.emptyList());

      NeoResponse response = new SalesInvoiceHeaderHandler().handle(ctx);

      assertNotNull(response);
      assertEquals(200, response.getHttpStatus());
      List<String> rendered = renderedCriteria(captor);
      assertTrue("expected a payinAllow filter, got: " + rendered,
          rendered.stream().anyMatch(s -> s.toLowerCase().contains("payinallow")));
      assertFalse("must not filter on payoutAllow for a sales document, got: " + rendered,
          rendered.stream().anyMatch(s -> s.toLowerCase().contains("payoutallow")));
    }
  }

  /**
   * Same window, but with the request explicitly sending {@code IsSOTrx=Y} (the normal case in
   * production) — must resolve identically to the absent-param case above.
   */
  @Test
  @SuppressWarnings("unchecked")
  public void testHandleServesPaymentMethodSelectorBuildsPayinCriteriaWhenIsSOTrxIsY() throws Exception {
    NeoContext ctx = salesWindowSelectorCtx();

    try (MockedStatic<RequestContext> reqCtx = Mockito.mockStatic(RequestContext.class);
        MockedStatic<OBDal> obDal = Mockito.mockStatic(OBDal.class);
        MockedStatic<OBContext> obCtxMock = Mockito.mockStatic(OBContext.class)) {
      Map<String, String> params = new HashMap<>();
      params.put("IsSOTrx", "Y");
      stubPaymentMethodSelectorRequest(reqCtx, params);

      ArgumentCaptor<Criterion> captor = stubPaymentMethodCriteria(obDal, Collections.emptyList());

      NeoResponse response = new SalesInvoiceHeaderHandler().handle(ctx);

      assertNotNull(response);
      assertEquals(200, response.getHttpStatus());
      List<String> rendered = renderedCriteria(captor);
      assertTrue("expected a payinAllow filter, got: " + rendered,
          rendered.stream().anyMatch(s -> s.toLowerCase().contains("payinallow")));
      assertFalse("must not filter on payoutAllow for a sales document, got: " + rendered,
          rendered.stream().anyMatch(s -> s.toLowerCase().contains("payoutallow")));
    }
  }

  /**
   * Non-selector requests are completely unaffected by the new SELECTOR branch (no-regression).
   */
  @Test
  public void testHandleStillReturnsNullForNonSelectorRequestAfterPaymentMethodWiring() {
    NeoContext ctx = NeoContext.builder().httpMethod("GET").endpointType(NeoEndpointType.CRUD).build();
    assertNull(new SalesInvoiceHeaderHandler().handle(ctx));
  }

  // ── follow-up document registration (ETP-5576) ────────────────────────────

  /**
   * A sales invoice offers exactly one follow-up, the goods shipment, wired end to end to the
   * SALES side: its resolver rejects a purchase invoice, its eligibility is this handler's own FAC
   * classification (a credit memo is not eligible), its creator builds a SALES movement through
   * {@link InvoiceInOutMapping}, and the created lines are linked through M_MatchSI.
   */
  @Test
  public void followUpFlowsRegisterTheGoodsShipmentWiredToTheSalesSide() throws Exception {
    List<FollowUpFlow> flows = new SalesInvoiceHeaderHandler().followUpFlows();

    assertEquals(1, flows.size());
    FollowUpFlow flow = flows.get(0);
    assertSame(FollowUpTarget.GOODS_SHIPMENT, flow.target());
    assertEquals(Invoice.class, flow.sourceEntity());
    InvoicePendingResolver resolver = (InvoicePendingResolver) flow.resolver();
    assertEquals(FollowUpException.Reason.WRONG_DIRECTION,
        resolver.ineligibility("N", "CO", "dt-ari"));
    try (MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      DocumentType creditMemo = mock(DocumentType.class);
      when(creditMemo.getDocumentCategory()).thenReturn("ARC");
      DocumentType standard = mock(DocumentType.class);
      when(standard.getDocumentCategory()).thenReturn("ARI");
      when(dal.get(DocumentType.class, "dt-arc")).thenReturn(creditMemo);
      when(dal.get(DocumentType.class, "dt-ari")).thenReturn(standard);

      assertEquals(FollowUpException.Reason.NOT_ELIGIBLE_TYPE,
          resolver.ineligibility("Y", "CO", "dt-arc"));
      assertNull(resolver.ineligibility("Y", "CO", "dt-ari"));
    }

    InOutTargetBuilder.Line line = InOutTargetBuilder.Line.builder().sourceLineId("il-1")
        .quantity(BigDecimal.ONE).stockable(false).build();
    Object[] buildArgs = createThroughFlow(flow, line);

    assertEquals(InOutTargetBuilder.Direction.SALES, buildArgs[0]);
    ShipmentInOutLine created = mock(ShipmentInOutLine.class);
    when(created.getId()).thenReturn("iol-1");
    try (MockedStatic<InvoiceLineLinker> linkerMock = Mockito.mockStatic(InvoiceLineLinker.class)) {
      ((InOutTargetBuilder.LineLinker) buildArgs[3]).link(line, created);

      linkerMock.verify(() -> InvoiceLineLinker.linkInvoiceLineToInOutLine("il-1", "iol-1",
          InOutInvoiceLinks.MatchTable.SALES));
    }
  }

  /**
   * Runs {@code flow.createTarget} with {@link InvoiceInOutMapping#mapDeliverableOrders} — the
   * sales mapper since ETP-6002 CP-14, which carries no quotation order line — answering one
   * {@code line} and {@link InOutTargetBuilder#build} mocked, and returns the arguments the
   * builder received (direction, header, lines, linker). The purchase mapper {@code map} is not
   * stubbed: a sales flow that still called it would get no mapping and fail here.
   */
  private static Object[] createThroughFlow(FollowUpFlow flow, InOutTargetBuilder.Line line) {
    List<PendingResolver.SourceLine> pending = Collections.singletonList(
        new PendingResolver.SourceLine("il-1", BigDecimal.ONE));
    InOutFollowUpCreator.Mapping mapping = new InOutFollowUpCreator.Mapping(
        new InOutTargetBuilder.Header(null, null, null, null, null, null, null),
        Collections.singletonList(line));
    ShipmentInOut inout = mock(ShipmentInOut.class);
    when(inout.getId()).thenReturn("io-1");
    AtomicReference<Object[]> buildArgs = new AtomicReference<>();
    try (MockedStatic<InvoiceInOutMapping> mappingMock = Mockito.mockStatic(InvoiceInOutMapping.class);
         MockedStatic<InOutTargetBuilder> builderMock = Mockito.mockStatic(InOutTargetBuilder.class)) {
      mappingMock.when(() -> InvoiceInOutMapping.mapDeliverableOrders("inv-1", pending,
          FollowUpInputs.none())).thenReturn(mapping);
      builderMock.when(() -> InOutTargetBuilder.build(any(), any(), any(), any()))
          .thenAnswer(inv -> {
            buildArgs.set(inv.getArguments());
            return inout;
          });

      assertEquals("io-1", flow.createTarget("inv-1", pending, FollowUpInputs.none()).getId());
      mappingMock.verify(() -> InvoiceInOutMapping.map(any(), any(), any()), Mockito.never());
    }
    return buildArgs.get();
  }

  // ---------------------------------------------------------------------------
  // ETP-5692 — completed-invoice write fence, wired into the header handler
  // ---------------------------------------------------------------------------

  /** A processed invoice whose stored {@code paymentMethod} / {@code costcenter} are "PM-1" / "CC-1". */
  private static Invoice etp5692Invoice(String docStatus, String posted) {
    java.util.Map<String, Object> stored = new java.util.HashMap<>();
    org.openbravo.base.structure.BaseOBObject pm = mock(org.openbravo.base.structure.BaseOBObject.class);
    when(pm.getId()).thenReturn("PM-1");
    org.openbravo.base.structure.BaseOBObject cc = mock(org.openbravo.base.structure.BaseOBObject.class);
    when(cc.getId()).thenReturn("CC-1");
    stored.put("paymentMethod", pm);
    stored.put("costcenter", cc);
    Invoice invoice = mock(Invoice.class);
    org.openbravo.base.model.Entity entity = mock(org.openbravo.base.model.Entity.class);
    when(entity.hasProperty(anyString())).thenAnswer(inv -> stored.containsKey(inv.getArgument(0)));
    when(invoice.getEntity()).thenReturn(entity);
    when(invoice.get(anyString())).thenAnswer(inv -> stored.get(inv.<String>getArgument(0)));
    when(invoice.isProcessed()).thenReturn(true);
    when(invoice.getDocumentStatus()).thenReturn(docStatus);
    when(invoice.getPosted()).thenReturn(posted);
    return invoice;
  }

  private static NeoResponse etp5692Patch(NeoHandler handler, Invoice invoice, String key,
      String value) throws Exception {
    JSONObject body = new JSONObject();
    body.put(key, value);
    NeoContext context = NeoContext.builder()
        .endpointType(NeoEndpointType.CRUD)
        .httpMethod("PATCH")
        .recordId("INV-5692")
        .requestBody(body)
        .build();
    try (MockedStatic<OBContext> obc = Mockito.mockStatic(OBContext.class);
        MockedStatic<OBDal> dal = Mockito.mockStatic(OBDal.class)) {
      OBDal obDal = mock(OBDal.class);
      dal.when(OBDal::getInstance).thenReturn(obDal);
      when(obDal.get(Invoice.class, "INV-5692")).thenReturn(invoice);
      return handler.handle(context);
    }
  }

  /**
   * ETP-5692 BUG-3 repro: a REST/MCP PATCH of a field the SPA locks on a Completed invoice used to
   * answer 200. The header handler now refuses it before the CRUD write.
   */
  @Test
  public void etp5692PatchOfLockedFieldOnCompletedInvoiceIsRefused() throws Exception {
    NeoResponse response = etp5692Patch(new SalesInvoiceHeaderHandler(),
        etp5692Invoice("CO", "N"), "paymentMethod", "PM-2");

    assertNotNull(response);
    assertEquals(422, response.getHttpStatus());
    assertEquals("completed_invoice_fields_locked",
        response.getBody().getJSONObject("error").getString("code"));
  }

  /** ETP-5692 BUG-2 repro: the header cost center of a POSTED invoice used to answer 200. */
  @Test
  public void etp5692PatchOfCostCenterOnPostedInvoiceIsRefused() throws Exception {
    NeoResponse response = etp5692Patch(new SalesInvoiceHeaderHandler(),
        etp5692Invoice("CO", "Y"), "costcenter", "CC-2");

    assertNotNull(response);
    assertEquals(422, response.getHttpStatus());
    assertEquals("posted_invoice_fields_locked",
        response.getBody().getJSONObject("error").getString("code"));
  }

  /**
   * ETP-5576 (MCP obs. 11): the keys this header injects on every GET record without a spec field
   * behind them — {@code followUp} and the subtype key — are declared, so an MCP
   * {@code fields:[…]} projection does not report them in {@code unknownFields} while the same
   * response carries them.
   */
  @Test
  public void responseEnrichedFields_declaresFollowUpAndSubtypeKey() {
    assertEquals(java.util.Set.of("followUp", "arInvoiceSubtype"),
        new SalesInvoiceHeaderHandler().responseEnrichedFields());
  }

  @Test
  public void actionContracts_declareCloneRecordNextToTheExistingOnes() throws Exception {
    Map<String, com.etendoerp.go.schemaforge.util.NeoActionContract> contracts = new SalesInvoiceHeaderHandler().actionContracts();

    assertNotNull("cloneRecord is served by handle() and must be declared (ETP-5709)",
        contracts.get("cloneRecord"));
    assertEquals("POST", contracts.get("cloneRecord").getHttpMethod());
    assertTrue(contracts.get("cloneRecord").getParams().isEmpty());
    assertTrue("the existing declarations are kept",
        contracts.keySet().containsAll(List.of("currencyOptions", "post", "unpost")));
    assertNull(com.etendoerp.go.schemaforge.util.NeoActionContract.validate(contracts, "cloneRecord", new org.codehaus.jettison.json.JSONObject()));
  }


  // ── line import (ETP-5713) ────────────────────────────────────────────────

  private static SalesInvoiceHeaderHandler salesWithImportDelegates(
      ImportOrderLinesIntoInvoiceHandler orders, ImportInOutLinesIntoInvoiceHandler shipments)
      throws Exception {
    SalesInvoiceHeaderHandler handler = new SalesInvoiceHeaderHandler();
    Field ordersField = SalesInvoiceHeaderHandler.class.getDeclaredField("importOrderLinesHandler");
    ordersField.setAccessible(true);
    ordersField.set(handler, orders);
    Field shipmentsField =
        SalesInvoiceHeaderHandler.class.getDeclaredField("importShipmentLinesHandler");
    shipmentsField.setAccessible(true);
    shipmentsField.set(handler, shipments);
    return handler;
  }

  @Test
  public void actionContracts_publishTheOrderAndShipmentImports() throws Exception {
    Map<String, com.etendoerp.go.schemaforge.util.NeoActionContract> contracts =
        new SalesInvoiceHeaderHandler().actionContracts();

    assertTrue(contracts.keySet().containsAll(List.of("availableOrders", "availableOrderLines",
        "importOrderLines", "availableShipments", "availableShipmentLines",
        "importShipmentLines")));
    assertFalse("a sales invoice does not take receipts",
        contracts.containsKey("importReceiptLines"));
    assertTrue("the existing declarations are kept",
        contracts.keySet().containsAll(List.of("currencyOptions", "post", "unpost", "cloneRecord",
            "createShipment")));
    assertNull(com.etendoerp.go.schemaforge.util.NeoActionContract.validate(contracts,
        "importShipmentLines", new JSONObject().put("shipmentId", "s1")));
    assertEquals(com.etendoerp.go.schemaforge.util.NeoActionContract.SC_UNPROCESSABLE,
        com.etendoerp.go.schemaforge.util.NeoActionContract.validate(contracts,
            "importShipmentLines", new JSONObject().put("receiptId", "s1")).getHttpStatus());
  }

  @Test
  public void handle_dispatchesTheImportsToTheirDelegates() throws Exception {
    ImportOrderLinesIntoInvoiceHandler orders = mock(ImportOrderLinesIntoInvoiceHandler.class);
    ImportInOutLinesIntoInvoiceHandler shipments = mock(ImportInOutLinesIntoInvoiceHandler.class);
    SalesInvoiceHeaderHandler handler = salesWithImportDelegates(orders, shipments);
    NeoContext orderCtx = NeoContext.builder().httpMethod("POST")
        .endpointType(NeoEndpointType.ACTION).fieldName("importOrderLines").recordId("i1").build();
    NeoContext shipmentCtx = NeoContext.builder().httpMethod("POST")
        .endpointType(NeoEndpointType.ACTION).fieldName("importShipmentLines").recordId("i1")
        .build();
    NeoResponse fromOrders = NeoResponse.ok(new JSONObject().put("from", "orders"));
    NeoResponse fromShipments = NeoResponse.ok(new JSONObject().put("from", "shipments"));
    when(orders.handle(orderCtx)).thenReturn(fromOrders);
    when(shipments.handle(shipmentCtx)).thenReturn(fromShipments);

    assertSame(fromOrders, handler.handle(orderCtx));
    assertSame(fromShipments, handler.handle(shipmentCtx));
  }

  @Test
  public void actionContracts_publishTheReturnAndOriginImports() throws Exception {
    Map<String, com.etendoerp.go.schemaforge.util.NeoActionContract> contracts =
        new SalesInvoiceHeaderHandler().actionContracts();

    assertTrue(contracts.keySet().containsAll(List.of("availableReturns", "availableReturnLines",
        "importReturnLines", "availableOriginInvoices", "availableOriginInvoiceLines",
        "importOriginInvoiceLines")));
    assertNull(com.etendoerp.go.schemaforge.util.NeoActionContract.validate(contracts,
        "importReturnLines", new JSONObject().put("returnId", "r1")));
    assertNull(com.etendoerp.go.schemaforge.util.NeoActionContract.validate(contracts,
        "importOriginInvoiceLines", new JSONObject().put("invoiceId", "f1")));
    assertTrue("the sales origin import keeps the order line",
        contracts.get("importOriginInvoiceLines").getDescription().contains("order line"));
  }

  /**
   * The import actions go with the KIND of invoice (ETP-5876), judged by this header's own rule:
   * the order import of a rectificative is refused and never reaches its delegate, a return import
   * on a normal invoice too, and the delegates are handed the same policy on the request.
   */
  @Test
  public void handle_routesTheImportsByTheKindOfInvoice() throws Exception {
    ImportOrderLinesIntoInvoiceHandler orders = mock(ImportOrderLinesIntoInvoiceHandler.class);
    ImportInOutLinesIntoInvoiceHandler shipments = mock(ImportInOutLinesIntoInvoiceHandler.class);
    SalesInvoiceHeaderHandler handler = salesWithImportDelegates(orders, shipments);
    AbstractInvoiceHeaderHandler.setRectificativeColumnPresentForTests(false);
    try (MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class);
        MockedStatic<OBContext> ctxMock = Mockito.mockStatic(OBContext.class)) {
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      OBContext context = mock(OBContext.class);
      org.openbravo.model.ad.system.Client client = mock(org.openbravo.model.ad.system.Client.class);
      when(client.getId()).thenReturn("c1");
      when(context.getCurrentClient()).thenReturn(client);
      ctxMock.when(OBContext::getOBContext).thenReturn(context);
      Invoice invoice = mock(Invoice.class);
      when(invoice.getClient()).thenReturn(client);
      when(invoice.getDocumentNo()).thenReturn("FVR1");
      DocumentType type = mock(DocumentType.class);
      when(type.getDocumentCategory()).thenReturn("ARC");
      when(invoice.getTransactionDocument()).thenReturn(type);
      when(dal.get(Invoice.class, "i1")).thenReturn(invoice);

      NeoContext orderCtx = NeoContext.builder().httpMethod("POST")
          .endpointType(NeoEndpointType.ACTION).fieldName("importOrderLines").recordId("i1")
          .build();
      NeoResponse refused = handler.handle(orderCtx);

      assertEquals("a rectificative takes no order import", 422, refused.getHttpStatus());
      assertEquals("importNotAvailableOnRectificative",
          refused.getBody().getJSONObject("error").getString("code"));
      Mockito.verify(orders, Mockito.never()).handle(any());

      when(type.getDocumentCategory()).thenReturn("ARI");
      NeoContext returnCtx = NeoContext.builder().httpMethod("POST")
          .endpointType(NeoEndpointType.ACTION).fieldName("importReturnLines").recordId("i1")
          .build();
      assertEquals("a normal invoice takes no return import", "importRequiresRectificative",
          handler.handle(returnCtx).getBody().getJSONObject("error").getString("code"));
      assertNotNull("the policy travels on the request",
          returnCtx.getAttribute(RectificativeImportPolicy.ATTRIBUTE));
    } finally {
      AbstractInvoiceHeaderHandler.setRectificativeColumnPresentForTests(null);
    }
  }

  // ── whole-set list totals (ETP-5757) ──────────────────────────────────────

  private static NeoContext listTotalsListCtx() {
    NeoContext ctx = getCtx();
    NeoListAggregateQuery.remember(ctx, Collections.emptyMap());
    return ctx;
  }

  /** Stubs {@code DocumentListTotals.create} for one document kind; everything else stays real. */
  private static MockedStatic<DocumentListTotals> stubbedTotals(boolean invoices,
      DocumentListTotals totals) {
    MockedStatic<DocumentListTotals> mocked = Mockito.mockStatic(DocumentListTotals.class,
        Mockito.CALLS_REAL_METHODS);
    mocked.when(() -> DocumentListTotals.create(invoices)).thenReturn(totals);
    return mocked;
  }

  private static NeoContext withEmptyPage(NeoContext ctx) throws Exception {
    ctx.setPreviousResult(NeoResponse.ok(new JSONObject().put("response",
        new JSONObject().put("data", new JSONArray()))));
    return ctx;
  }

  @Test
  public void listGetInjectsListTotalsEvenOnAnEmptyPage() throws Exception {
    SalesInvoiceHeaderHandler handler = new SalesInvoiceHeaderHandler();
    try (MockedStatic<DocumentListTotals> totalsMock = stubbedTotals(true,
            DocumentListTotalsTest.stub(true, Collections.emptyList()))) {
      NeoContext ctx = withEmptyPage(listTotalsListCtx());

      NeoResponse result = handler.afterHandle(ctx);

      assertNotNull(result);
      JSONObject totals = result.getBody().getJSONObject("response").getJSONObject("listTotals");
      assertEquals(0, totals.getInt("rowCount"));
      assertEquals("EUR", totals.getString("orgCurrencyIso"));
    }
  }

  @Test
  public void listGetWithoutAggregateQueryLeavesTheEmptyPageUntouched() throws Exception {
    SalesInvoiceHeaderHandler handler = new SalesInvoiceHeaderHandler();
    try (MockedStatic<DocumentListTotals> totalsMock = stubbedTotals(true,
            DocumentListTotalsTest.stub(true, Collections.emptyList()))) {
      NeoContext ctx = withEmptyPage(getCtx());

      assertNull(handler.afterHandle(ctx));
    }
  }

  @Test
  public void singleRecordGetDoesNotComputeListTotals() throws Exception {
    try (MockedStatic<DocumentListTotals> totalsMock = Mockito.mockStatic(DocumentListTotals.class,
            Mockito.CALLS_REAL_METHODS)) {
      SalesInvoiceHeaderHandler handler = new SalesInvoiceHeaderHandler();
      NeoContext ctx = withEmptyPage(NeoContext.builder().httpMethod("GET").endpointType(NeoEndpointType.CRUD).recordId("rec-1").build());
      NeoListAggregateQuery.remember(ctx, Collections.emptyMap());

      handler.afterHandle(ctx);

      totalsMock.verify(() -> DocumentListTotals.create(Mockito.anyBoolean()),
          Mockito.never());
    }
  }

  @Test
  public void failingListTotalsQueryIsSwallowedAndTheEmptyPageStaysUnchanged() throws Exception {
    SalesInvoiceHeaderHandler handler = new SalesInvoiceHeaderHandler();
    try (MockedStatic<DocumentListTotals> totalsMock = stubbedTotals(true,
            DocumentListTotalsTest.failing(true))) {
      NeoContext ctx = withEmptyPage(listTotalsListCtx());

      assertNull(handler.afterHandle(ctx));
      assertFalse(ctx.getPreviousResult().getBody().getJSONObject("response").has("listTotals"));
    }
  }

  @Test
  public void listGetWithRowsAddsListTotalsAndStillPostProcessesTheRows() throws Exception {
    SalesInvoiceHeaderHandler handler = new SalesInvoiceHeaderHandler();
    try (MockedStatic<DocumentListTotals> totalsMock = stubbedTotals(true,
            DocumentListTotalsTest.stub(true, Collections.emptyList()))) {
      NeoContext ctx = listTotalsListCtx();
      ctx.setPreviousResult(NeoResponse.ok(invoiceBody(false, 5.0, 470.63, 0.0)));

      NeoResponse result = handler.afterHandle(ctx);

      JSONObject response = result.getBody().getJSONObject("response");
      assertEquals(447.10, response.getJSONArray("data").getJSONObject(0).getDouble("grandTotalAmount"),
          0.005);
      assertEquals(0, response.getJSONObject("listTotals").getInt("rowCount"));
    }
  }

  @Test
  public void failingListTotalsQueryWithRowsKeepsTheRowsAndOmitsListTotals() throws Exception {
    SalesInvoiceHeaderHandler handler = new SalesInvoiceHeaderHandler();
    try (MockedStatic<DocumentListTotals> totalsMock = stubbedTotals(true,
            DocumentListTotalsTest.failing(true))) {
      NeoContext ctx = listTotalsListCtx();
      ctx.setPreviousResult(NeoResponse.ok(invoiceBody(false, 5.0, 470.63, 0.0)));

      NeoResponse result = handler.afterHandle(ctx);

      JSONObject response = result.getBody().getJSONObject("response");
      assertEquals(447.10, response.getJSONArray("data").getJSONObject(0).getDouble("grandTotalAmount"),
          0.005);
      assertFalse(response.has("listTotals"));
    }
  }

  @Test
  public void nonGetRequestDoesNotComputeListTotals() throws Exception {
    try (MockedStatic<DocumentListTotals> totalsMock = Mockito.mockStatic(DocumentListTotals.class,
            Mockito.CALLS_REAL_METHODS)) {
      SalesInvoiceHeaderHandler handler = new SalesInvoiceHeaderHandler();
      NeoContext ctx = withEmptyPage(NeoContext.builder().httpMethod("POST")
          .endpointType(NeoEndpointType.ACTION).build());
      NeoListAggregateQuery.remember(ctx, Collections.emptyMap());

      assertNull(handler.afterHandle(ctx));

      totalsMock.verify(() -> DocumentListTotals.create(Mockito.anyBoolean()),
          Mockito.never());
    }
  }

  // ── ETP-5747: the CRUD write response carries what the form needs ─────────────

  private static final String WRITE_RESPONSE_INVOICE = "inv-write-response";
  private static final String WRITE_RESPONSE_DOCTYPE = "dt-rectificative";

  private static NeoContext writeResponseCtx(String method, NeoResponse previous) {
    NeoContext ctx = NeoContext.builder().specName("sales-invoice").entityName("header")
        .httpMethod(method).endpointType(NeoEndpointType.CRUD).recordId(WRITE_RESPONSE_INVOICE)
        .requestBody(new JSONObject()).build();
    ctx.setPreviousResult(previous);
    return ctx;
  }

  private static JSONObject writtenInvoiceBody() throws JSONException {
    JSONObject rec = new JSONObject().put("id", WRITE_RESPONSE_INVOICE)
        .put("transactionDocument", WRITE_RESPONSE_DOCTYPE).put("organization", "org-write-response")
        .put("aeatsiiClaveTipo", "F1");
    return new JSONObject().put("response",
        new JSONObject().put("data", new JSONArray().put(rec)));
  }

  /** Every lookup answers one row whose first column is "Y" (rectificative doc type, TBAI on). */
  private static void stubRectificativeLookups(MockedStatic<OBDal> dalMock) throws SQLException {
    OBDal dal = mock(OBDal.class);
    dalMock.when(OBDal::getInstance).thenReturn(dal);
    dalMock.when(OBDal::getReadOnlyInstance).thenReturn(dal);
    Connection conn = mock(Connection.class);
    PreparedStatement ps = mock(PreparedStatement.class);
    ResultSet rs = mock(ResultSet.class);
    when(dal.getConnection()).thenReturn(conn);
    when(conn.prepareStatement(anyString())).thenReturn(ps);
    when(ps.executeQuery()).thenReturn(rs);
    when(rs.next()).thenReturn(true);
    when(rs.getString(1)).thenReturn("Y");
    DocumentType dt = mock(DocumentType.class);
    when(dt.isEtsgIsRectificative()).thenReturn(true);
    when(dal.get(DocumentType.class, WRITE_RESPONSE_DOCTYPE)).thenReturn(dt);
  }

  /**
   * ETP-5747 repro: a PATCH/POST of a rectificative sales invoice answered a record with no
   * {@code isRectificative}, so the SPA — which adopts a create's response as the record — never
   * applied the SII "Tipo factura = R" default until a reload. The write response now carries it,
   * with the document-type keys, {@code tbaiConfigActive} and the fiscal defaults just written.
   */
  @Test
  public void writeResponseCarriesIsRectificativeAndFiscalDefaults() throws Exception {
    AbstractInvoiceHeaderHandler.setRectificativeColumnPresentForTests(true);
    try (MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {
      stubRectificativeLookups(dalMock);
      NeoResponse previous = new NeoResponse(201, writtenInvoiceBody())
          .withHeader("X-Test", "kept");
      Map<String, Object> defaults = new HashMap<>();
      defaults.put("tbaiReverseinvoicecode", "R4");
      defaults.put("etvfacInvType", "R1");

      NeoResponse result = new SalesInvoiceHeaderHandler().completeWriteResponse(
          writeResponseCtx("POST", previous), null, defaults);

      assertNotNull(result);
      assertEquals(201, result.getHttpStatus());
      assertEquals("kept", result.getHeaders().get("X-Test"));
      JSONObject rec = result.getBody().getJSONObject("response").getJSONArray("data")
          .getJSONObject(0);
      assertTrue(rec.getBoolean("isRectificative"));
      assertTrue(rec.getBoolean("docTypeLocked"));
      assertEquals("RECTIFICATIVA", rec.getString("arInvoiceSubtype"));
      assertEquals("Y", rec.getString("tbaiConfigActive"));
      assertEquals("R4", rec.getString("tbaiReverseinvoicecode"));
      assertEquals("R1", rec.getString("etvfacInvType"));
      // The captured result itself is never mutated.
      assertFalse(previous.getBody().getJSONObject("response").getJSONArray("data")
          .getJSONObject(0).has("isRectificative"));
    } finally {
      AbstractInvoiceHeaderHandler.setRectificativeColumnPresentForTests(null);
    }
  }

  /**
   * The SII authorization number injected by ETP-4783 survives: the completion is applied on top
   * of that response, not instead of it.
   */
  @Test
  public void writeResponseKeepsTheInjectedAuthorizationNumber() throws Exception {
    AbstractInvoiceHeaderHandler.setRectificativeColumnPresentForTests(true);
    try (MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {
      stubRectificativeLookups(dalMock);
      JSONObject withAuthorization = writtenInvoiceBody();
      withAuthorization.getJSONObject("response").getJSONArray("data").getJSONObject(0)
          .put("aeatsiiAuthorizationno", "AUTH-1");

      NeoResponse result = new SalesInvoiceHeaderHandler().completeWriteResponse(
          writeResponseCtx("PATCH", NeoResponse.ok(writtenInvoiceBody())),
          NeoResponse.ok(withAuthorization), Collections.emptyMap());

      JSONObject rec = SalesInvoiceHeaderHandler.writtenRecord(result.getBody());
      assertEquals("AUTH-1", rec.getString("aeatsiiAuthorizationno"));
      assertTrue(rec.getBoolean("isRectificative"));
    } finally {
      AbstractInvoiceHeaderHandler.setRectificativeColumnPresentForTests(null);
    }
  }

  /**
   * A response that does not carry the document type or the organization never gets a key
   * computed from the missing value: "false" would overwrite the true value the client holds.
   */
  @Test
  public void writeResponseNeverDerivesKeysFromAbsentValues() throws Exception {
    JSONObject body = new JSONObject().put("response", new JSONObject().put("data",
        new JSONArray().put(new JSONObject().put("id", WRITE_RESPONSE_INVOICE))));

    NeoResponse result = new SalesInvoiceHeaderHandler().completeWriteResponse(
        writeResponseCtx("PATCH", NeoResponse.ok(body)), null, Collections.emptyMap());

    JSONObject rec = SalesInvoiceHeaderHandler.writtenRecord(result.getBody());
    assertFalse(rec.has("isRectificative"));
    assertFalse(rec.has("arInvoiceSubtype"));
    assertFalse(rec.has("tbaiConfigActive"));
    assertTrue(rec.getBoolean("docTypeLocked"));
  }

  /** An error, an id-less body and an {@code _onlyReturnIds} batch response are left alone. */
  @Test
  public void writeResponseLeavesErrorsAndIdsOnlyResponsesAlone() throws Exception {
    assertNull(new SalesInvoiceHeaderHandler().completeWriteResponse(
        writeResponseCtx("PATCH", NeoResponse.error(422, "refused")), null,
        Collections.emptyMap()));
    assertNull(new SalesInvoiceHeaderHandler().completeWriteResponse(
        writeResponseCtx("PATCH", NeoResponse.ok(new JSONObject().put("response",
            new JSONObject().put("data", new JSONArray())))), null, Collections.emptyMap()));
    assertNull(new SalesInvoiceHeaderHandler().completeWriteResponse(
        writeResponseCtx("PATCH", null), null, Collections.emptyMap()));

    NeoContext idsOnly = NeoContext.builder().specName("sales-invoice").entityName("header")
        .httpMethod("POST").endpointType(NeoEndpointType.CRUD).idsOnlyResponse(true)
        .requestBody(new JSONObject()).build();
    idsOnly.setPreviousResult(NeoResponse.ok(writtenInvoiceBody()));
    assertNull(new SalesInvoiceHeaderHandler().completeWriteResponse(idsOnly, null,
        Collections.emptyMap()));
  }

  // ── ETP-5747: afterHandle wires the fiscal defaults into every CRUD write ──────

  private static final String CREATED_INVOICE = "inv-created-5747";

  /** A write body with an id only: no key is derived from an absent doc type / organization. */
  private static JSONObject idOnlyWriteBody(String id) throws JSONException {
    return new JSONObject().put("response",
        new JSONObject().put("data", new JSONArray().put(new JSONObject().put("id", id))));
  }

  /**
   * Runs {@code afterHandle} with a DAL that finds nothing and answers no row, and with
   * {@link SalesRectificativeFiscalDefaults#apply} replaced by a stub that returns {@code applied}.
   *
   * @param appliedIds receives the invoice ids {@code apply} was called with, in call order
   * @return what {@code afterHandle} answered
   */
  private static NeoResponse afterHandleWithStubbedDefaults(NeoContext ctx,
      Map<String, Object> applied, AtomicReference<List<String>> appliedIds) throws Exception {
    List<String> ids = new java.util.ArrayList<>();
    appliedIds.set(ids);
    try (MockedStatic<OBContext> ctxMock = Mockito.mockStatic(OBContext.class);
         MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class);
         MockedStatic<SalesRectificativeFiscalDefaults> defaultsMock =
             Mockito.mockStatic(SalesRectificativeFiscalDefaults.class)) {
      ctxMock.when(() -> OBContext.setAdminMode(anyBoolean())).thenAnswer(i -> null);
      ctxMock.when(OBContext::restorePreviousMode).thenAnswer(i -> null);
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      dalMock.when(OBDal::getReadOnlyInstance).thenReturn(dal);
      Connection conn = mock(Connection.class);
      PreparedStatement ps = mock(PreparedStatement.class);
      ResultSet rs = mock(ResultSet.class);
      when(dal.getConnection()).thenReturn(conn);
      when(conn.prepareStatement(anyString())).thenReturn(ps);
      when(ps.executeQuery()).thenReturn(rs);
      when(rs.next()).thenReturn(false);
      defaultsMock.when(() -> SalesRectificativeFiscalDefaults.apply(Mockito.nullable(String.class)))
          .thenAnswer(i -> {
            ids.add(i.getArgument(0));
            return applied;
          });

      return new SalesInvoiceHeaderHandler().afterHandle(ctx);
    }
  }

  private static Map<String, Object> tbaiDefaults() {
    Map<String, Object> applied = new java.util.LinkedHashMap<>();
    applied.put("tbaiIsreverseinvoice", true);
    applied.put("tbaiReverseinvoicecode", "R4");
    return applied;
  }

  /** PATCH: the defaults are applied to the URL record and merged into the echoed record. */
  @Test
  public void afterHandlePatchAppliesFiscalDefaultsToTheRecordAndEchoesThem() throws Exception {
    NeoContext ctx = writeResponseCtx("PATCH",
        NeoResponse.ok(idOnlyWriteBody(WRITE_RESPONSE_INVOICE)));
    AtomicReference<List<String>> ids = new AtomicReference<>();

    NeoResponse result = afterHandleWithStubbedDefaults(ctx, tbaiDefaults(), ids);

    assertEquals(Collections.singletonList(WRITE_RESPONSE_INVOICE), ids.get());
    assertNotNull(result);
    JSONObject rec = SalesInvoiceHeaderHandler.writtenRecord(result.getBody());
    assertTrue(rec.getBoolean("tbaiIsreverseinvoice"));
    assertEquals("R4", rec.getString("tbaiReverseinvoicecode"));
  }

  /** POST: no URL id, so the defaults go to the id the create answered. */
  @Test
  public void afterHandlePostAppliesFiscalDefaultsToTheCreatedInvoice() throws Exception {
    NeoContext ctx = NeoContext.builder().specName("sales-invoice").entityName("header")
        .httpMethod("POST").endpointType(NeoEndpointType.CRUD).requestBody(new JSONObject())
        .build();
    ctx.setPreviousResult(new NeoResponse(201, idOnlyWriteBody(CREATED_INVOICE)));
    AtomicReference<List<String>> ids = new AtomicReference<>();

    NeoResponse result = afterHandleWithStubbedDefaults(ctx, tbaiDefaults(), ids);

    assertEquals(Collections.singletonList(CREATED_INVOICE), ids.get());
    assertNotNull(result);
    assertEquals(201, result.getHttpStatus());
    JSONObject rec = SalesInvoiceHeaderHandler.writtenRecord(result.getBody());
    assertEquals(CREATED_INVOICE, rec.getString("id"));
    assertEquals("R4", rec.getString("tbaiReverseinvoicecode"));
  }

  /** Batch import ({@code _onlyReturnIds}): the defaults are still written, the response is not enriched. */
  @Test
  public void afterHandleIdsOnlyWriteAppliesDefaultsButLeavesTheResponseAlone() throws Exception {
    NeoContext ctx = NeoContext.builder().specName("sales-invoice").entityName("header")
        .httpMethod("POST").endpointType(NeoEndpointType.CRUD).idsOnlyResponse(true)
        .requestBody(new JSONObject()).build();
    NeoResponse previous = new NeoResponse(201, idOnlyWriteBody(CREATED_INVOICE));
    ctx.setPreviousResult(previous);
    AtomicReference<List<String>> ids = new AtomicReference<>();

    NeoResponse result = afterHandleWithStubbedDefaults(ctx, tbaiDefaults(), ids);

    assertEquals(Collections.singletonList(CREATED_INVOICE), ids.get());
    assertNull(result);
    assertFalse(SalesInvoiceHeaderHandler.writtenRecord(previous.getBody())
        .has("tbaiReverseinvoicecode"));
  }

  /** A read never writes fiscal defaults. */
  @Test
  public void afterHandleGetNeverAppliesFiscalDefaults() throws Exception {
    NeoContext ctx = writeResponseCtx("GET",
        NeoResponse.ok(idOnlyWriteBody(WRITE_RESPONSE_INVOICE)));
    AtomicReference<List<String>> ids = new AtomicReference<>();

    afterHandleWithStubbedDefaults(ctx, tbaiDefaults(), ids);

    assertTrue(ids.get().isEmpty());
  }

  /** An ACTION POST (register payment, clone, …) is not a header write: no fiscal defaults. */
  @Test
  public void afterHandleActionPostNeverAppliesFiscalDefaults() throws Exception {
    NeoContext ctx = NeoContext.builder().specName("sales-invoice").entityName("header")
        .httpMethod("POST").endpointType(NeoEndpointType.ACTION).fieldName("cloneRecord")
        .recordId(WRITE_RESPONSE_INVOICE).requestBody(new JSONObject()).build();
    ctx.setPreviousResult(NeoResponse.ok(idOnlyWriteBody(WRITE_RESPONSE_INVOICE)));
    AtomicReference<List<String>> ids = new AtomicReference<>();

    NeoResponse result = afterHandleWithStubbedDefaults(ctx, tbaiDefaults(), ids);

    assertTrue(ids.get().isEmpty());
    assertNull(result);
  }
}
