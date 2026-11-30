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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.erpCommon.utility.OBCurrencyUtils;
import org.openbravo.model.common.enterprise.DocumentType;

import com.etendoerp.go.schemaforge.telemetry.NeoInternalTenant;
import com.etendoerp.go.schemaforge.telemetry.NeoTelemetryEvents;
import com.etendoerp.go.schemaforge.telemetry.NeoTelemetryService;

/**
 * Unit tests for {@link CurrencyConversionKpiTelemetry} (ETP-6365): the two Currency Conversion KPI
 * events. {@code backend_foreign_currency_invoice_completed} is sent only when the completion moved
 * a non-return invoice in a currency other than its organization's into {@code CO} with
 * {@code currency-conversion-v2} on; {@code backend_manual_currency_created} for every manual
 * currency with an ISO code. Both carry the ISO code as their join key, {@code internal}, and never
 * throw into the request.
 *
 * <p>The decision runs on the test thread, against statically mocked {@link OBDal},
 * {@link OBContext} and {@link OBCurrencyUtils}; the flag and the automatic currencies come from the
 * class's {@code setSeams}. A scheduled event is recognized by the identity captured on the calling
 * thread, so "nothing is sent" is {@code verifyNoInteractions} on the telemetry service, with no
 * waiting; a sent one is awaited on the sender thread. {@code internal} is read there from the
 * {@link NeoInternalTenant} cache, seeded per tenant so no connection is ever opened.
 * {@code NeoTelemetryServiceTest} specifies how the service sanitizes the properties.
 *
 * <p>A class of its own: {@code CurrencyConversionKpiTelemetry} is a new production class.
 *
 * @covers com.etendoerp.go.schemaforge.CurrencyConversionKpiTelemetry
 */
class CurrencyConversionKpiTelemetryTest {

  private static final AtomicInteger IDS = new AtomicInteger();
  private static final String INVOICE = "INV-KPI";
  private static final String ORG = "ORG-KPI";
  private static final String DOC_TYPE = "DT-KPI";
  private static final String EUR_ID = "EUR-ID";
  private static final String USD_ID = "USD-ID";
  private static final String EVENT_INVOICE =
      NeoTelemetryEvents.BACKEND_FOREIGN_CURRENCY_INVOICE_COMPLETED;
  private static final String EVENT_CURRENCY = NeoTelemetryEvents.BACKEND_MANUAL_CURRENCY_CREATED;

  private String client;
  private NeoTelemetryService service;
  private OBDal dal;
  private DocumentType docType;
  private MockedStatic<OBDal> dalStatic;
  private MockedStatic<OBContext> contextStatic;
  private MockedStatic<OBCurrencyUtils> currencyStatic;

  @BeforeEach
  void setUp() throws Exception {
    client = "KPI-CUR-" + IDS.incrementAndGet();
    service = mock(NeoTelemetryService.class);
    CurrencyConversionKpiTelemetry.setTelemetryService(service);
    CurrencyConversionKpiTelemetry.setSeams((clientId, orgCurrencyId) -> Set.of(), () -> true);
    RectificativeSupport.setColumnPresentForTests(true);
    dal = mock(OBDal.class);
    dalStatic = mockStatic(OBDal.class);
    dalStatic.when(OBDal::getInstance).thenReturn(dal);
    contextStatic = mockStatic(OBContext.class);
    currencyStatic = mockStatic(OBCurrencyUtils.class);
    currencyStatic.when(() -> OBCurrencyUtils.getOrgCurrency(ORG)).thenReturn(EUR_ID);
    docType = mock(DocumentType.class);
    when(dal.get(DocumentType.class, DOC_TYPE)).thenReturn(docType);
    seedInternal(client, false);
  }

  @AfterEach
  void tearDown() throws Exception {
    currencyStatic.close();
    contextStatic.close();
    dalStatic.close();
    CurrencyConversionKpiTelemetry.setTelemetryService(null);
    CurrencyConversionKpiTelemetry.setSeams(null, null);
    RectificativeSupport.setColumnPresentForTests(null);
    Method reset = NeoInternalTenant.class.getDeclaredMethod("resetForTests");
    reset.setAccessible(true);
    reset.invoke(null);
  }

  // ── statusBeforeCompletion ───────────────────────────────────────────────────

  @ParameterizedTest
  @CsvSource(value = { "NULL, ''", "DR, DR", "CO, CO" }, nullValues = "NULL")
  void statusBeforeIsTheStoredStatusAndEmptyWhenNull(String stored, String expected)
      throws Exception {
    storedInvoice(stored, true, USD_ID, "USD");

    assertEquals(expected, CurrencyConversionKpiTelemetry.statusBeforeCompletion(INVOICE));
  }

  @Test
  void statusBeforeIsNullForAMissingInvoiceABlankIdOrAFailedRead() throws Exception {
    missingInvoice();
    assertNull(CurrencyConversionKpiTelemetry.statusBeforeCompletion(INVOICE), "missing");
    assertNull(CurrencyConversionKpiTelemetry.statusBeforeCompletion(" "), "blank id");

    Connection conn = mock(Connection.class);
    Savepoint savepoint = mock(Savepoint.class);
    when(conn.setSavepoint()).thenReturn(savepoint);
    when(conn.prepareStatement(anyString())).thenThrow(new SQLException("aborted"));
    when(dal.getConnection()).thenReturn(conn);

    assertNull(CurrencyConversionKpiTelemetry.statusBeforeCompletion(INVOICE), "failed read");
    verify(conn).rollback(savepoint);
  }

  // ── invoiceCompleted: when nothing is sent ───────────────────────────────────

  static Stream<Arguments> completionsThatAreNotCounted() {
    // name, status before, HTTP status (0 = no answer), status after, currency, flag
    return Stream.of(
        Arguments.of("status before unknown", null, 200, "CO", USD_ID, true),
        Arguments.of("already completed", "CO", 200, "CO", USD_ID, true),
        Arguments.of("completion refused", "DR", 400, "CO", USD_ID, true),
        Arguments.of("no answer", "DR", 0, "CO", USD_ID, true),
        Arguments.of("still not completed", "DR", 200, "DR", USD_ID, true),
        Arguments.of("organization currency", "DR", 200, "CO", EUR_ID, true),
        Arguments.of("flag off", "DR", 200, "CO", USD_ID, false));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("completionsThatAreNotCounted")
  void aCompletionThatDidNotMoveAForeignInvoiceIntoCompleteSendsNothing(String name,
      String statusBefore, int httpStatus, String statusAfter, String currencyId, boolean flag)
      throws Exception {
    CurrencyConversionKpiTelemetry.setSeams((c, o) -> Set.of(), () -> flag);
    storedInvoice(statusAfter, true, currencyId, "USD");
    NeoResponse response = httpStatus == 0 ? null : responseWith(httpStatus);

    CurrencyConversionKpiTelemetry.invoiceCompleted(INVOICE, statusBefore, response);

    verifyNoInteractions(service);
  }

  static Stream<Arguments> returnsAndCreditNotes() {
    // name, sales, category, IsReturn, rectificative flag
    return Stream.of(
        Arguments.of("sales credit note ARC", true, "ARC", false, false),
        Arguments.of("sales return ARI_RM", true, "ARI_RM", false, false),
        Arguments.of("purchase credit note APC", false, "APC", false, false),
        Arguments.of("purchase return API with IsReturn", false, "API", true, false),
        Arguments.of("rectificative flag", true, "ARI", false, true),
        Arguments.of("IsReturn alone on a sales type", true, "ARI", true, false));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("returnsAndCreditNotes")
  void aReturnOrCreditNoteIsNeverCounted(String name, boolean sales, String category,
      boolean isReturn, boolean rectificative) throws Exception {
    when(docType.getDocumentCategory()).thenReturn(category);
    when(docType.isReturn()).thenReturn(isReturn);
    when(docType.isEtsgIsRectificative()).thenReturn(rectificative);
    storedInvoice("CO", sales, USD_ID, "USD");

    CurrencyConversionKpiTelemetry.invoiceCompleted(INVOICE, "DR", responseWith(200));

    verifyNoInteractions(service);
  }

  // ── invoiceCompleted: what is sent ───────────────────────────────────────────

  @ParameterizedTest
  @CsvSource({ "true, true, false, ARI, sales, auto", "false, false, true, API, purchase, manual" })
  void aForeignInvoiceMovedIntoCompleteIsCountedOnce(boolean sales, boolean auto,
      boolean internal, String category, String invoiceType, String origin) throws Exception {
    CurrencyConversionKpiTelemetry.setSeams(
        (c, o) -> auto && client.equals(c) && EUR_ID.equals(o) ? Set.of(USD_ID) : Set.of(),
        () -> true);
    seedInternal(client, internal);
    when(docType.getDocumentCategory()).thenReturn(category);
    storedInvoice("CO", sales, USD_ID, " usd ");

    CurrencyConversionKpiTelemetry.invoiceCompleted(INVOICE, "DR", responseWith(200));

    Map<String, Object> properties = emitted(EVENT_INVOICE);
    verify(service).captureIdentity(client, null);
    assertEquals(List.of("account_id", "currency", "invoice_type", "currency_origin", "channel",
        "flag_enabled", "internal"), List.copyOf(properties.keySet()));
    assertEquals(client, properties.get("account_id"));
    assertEquals("USD", properties.get("currency"));
    assertEquals(invoiceType, properties.get("invoice_type"));
    assertEquals(origin, properties.get("currency_origin"));
    assertEquals("ui", properties.get("channel"));
    assertEquals(true, properties.get("flag_enabled"));
    assertEquals(internal, properties.get("internal"));
  }

  /** Telemetry is best effort: a read or a telemetry failure never reaches the completion. */
  @Test
  void neitherEventEverThrows() {
    when(dal.getConnection()).thenThrow(new IllegalStateException("session closed"));
    assertDoesNotThrow(
        () -> CurrencyConversionKpiTelemetry.invoiceCompleted(INVOICE, "DR", responseWith(200)));
    verifyNoInteractions(service);

    when(service.captureIdentity(any(), any())).thenThrow(new IllegalStateException("no sink"));
    assertDoesNotThrow(() -> CurrencyConversionKpiTelemetry.manualCurrencyCreated(client, "CHF"));
    verify(service, never()).emit(any(), any(), any());
  }

  // ── manualCurrencyCreated ────────────────────────────────────────────────────

  @ParameterizedTest
  @ValueSource(booleans = { true, false })
  void aManualCurrencyIsSentWithItsIsoKeyAndInternal(boolean internal) throws Exception {
    seedInternal(client, internal);

    CurrencyConversionKpiTelemetry.manualCurrencyCreated(client, " chf ");

    Map<String, Object> properties = emitted(EVENT_CURRENCY);
    verify(service).captureIdentity(client, null);
    assertEquals(List.of("account_id", "currency", "channel", "flag_enabled", "internal"),
        List.copyOf(properties.keySet()));
    assertEquals("CHF", properties.get("currency"));
    assertEquals(true, properties.get("flag_enabled"));
    assertEquals(internal, properties.get("internal"));
  }

  @Test
  void aManualCurrencyWithoutAnIsoCodeSendsNothing() {
    CurrencyConversionKpiTelemetry.manualCurrencyCreated(client, null);

    verifyNoInteractions(service);
  }

  // ── isoKey and the property builders ─────────────────────────────────────────

  @ParameterizedTest
  @CsvSource({ "' chf ', CHF", "usd, USD", "EUR, EUR" })
  void isoKeyTrimsAndUpperCases(String stored, String expected) {
    assertEquals(expected, CurrencyConversionKpiTelemetry.isoKey(stored));
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = { "   " })
  void isoKeyIsNullForABlankCode(String stored) {
    assertNull(CurrencyConversionKpiTelemetry.isoKey(stored));
  }

  @Test
  void bothBuildersEndWithTheRoleGroupsOnlyWhenThereAreSome() {
    Map<String, Object> invoice = CurrencyConversionKpiTelemetry.invoiceProperties("C1", "USD",
        false, true, "mcp", List.of("finance"));
    assertEquals(List.of("account_id", "currency", "invoice_type", "currency_origin", "channel",
        "flag_enabled", "role_groups"), List.copyOf(invoice.keySet()));
    assertEquals("purchase", invoice.get("invoice_type"));
    assertEquals("auto", invoice.get("currency_origin"));
    assertEquals("mcp", invoice.get("channel"));
    assertEquals(List.of("finance"), invoice.get("role_groups"));

    Map<String, Object> currency = CurrencyConversionKpiTelemetry.manualCurrencyProperties("C1",
        "CHF", "ui", List.of("finance"));
    assertEquals(List.of("account_id", "currency", "channel", "flag_enabled", "role_groups"),
        List.copyOf(currency.keySet()));

    for (List<String> none : java.util.Arrays.asList(List.<String> of(), (List<String>) null)) {
      assertFalse(CurrencyConversionKpiTelemetry.invoiceProperties("C1", "USD", true, false, "ui",
          none).containsKey("role_groups"));
      assertFalse(CurrencyConversionKpiTelemetry.manualCurrencyProperties("C1", "CHF", "ui", none)
          .containsKey("role_groups"));
    }
  }

  // ── helpers ──────────────────────────────────────────────────────────────────

  /** The invoice row the telemetry reads: status, IsSOTrx, currency and its ISO code. */
  private void storedInvoice(String docStatus, boolean sales, String currencyId, String iso)
      throws SQLException {
    ResultSet rs = mock(ResultSet.class);
    when(rs.next()).thenReturn(true);
    when(rs.getString(1)).thenReturn(docStatus);
    when(rs.getString(2)).thenReturn(sales ? "Y" : "N");
    when(rs.getString(3)).thenReturn(currencyId);
    when(rs.getString(4)).thenReturn(iso);
    when(rs.getString(5)).thenReturn(ORG);
    when(rs.getString(6)).thenReturn(client);
    when(rs.getString(7)).thenReturn(DOC_TYPE);
    answerWith(rs);
  }

  private void missingInvoice() throws SQLException {
    ResultSet rs = mock(ResultSet.class);
    when(rs.next()).thenReturn(false);
    answerWith(rs);
  }

  private void answerWith(ResultSet rs) throws SQLException {
    PreparedStatement ps = mock(PreparedStatement.class);
    when(ps.executeQuery()).thenReturn(rs);
    Connection conn = mock(Connection.class);
    when(conn.prepareStatement(anyString())).thenReturn(ps);
    when(dal.getConnection()).thenReturn(conn);
  }

  private static NeoResponse responseWith(int status) {
    return status < 400 ? NeoResponse.ok(new JSONObject()) : NeoResponse.error(status, "refused");
  }

  /** The properties of the one {@code event} sent for this tenant, awaited on the sender thread. */
  @SuppressWarnings({ "unchecked", "rawtypes" })
  private Map<String, Object> emitted(String event) {
    ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass((Class) Map.class);
    verify(service, timeout(2000)).emit(eq(event), captor.capture(), eq(client));
    return captor.getValue();
  }

  /** Caches {@code internal} for the tenant, so the sender thread opens no connection. */
  @SuppressWarnings("unchecked")
  private static void seedInternal(String clientId, boolean internal) throws Exception {
    if (internal) {
      ((Set<String>) staticField("INTERNAL_TRUE")).add(clientId);
    } else {
      ((Map<String, Long>) staticField("INTERNAL_UNTIL")).put(clientId, Long.MAX_VALUE);
    }
  }

  private static Object staticField(String name) throws Exception {
    Field field = NeoInternalTenant.class.getDeclaredField(name);
    field.setAccessible(true);
    return field.get(null);
  }
}
