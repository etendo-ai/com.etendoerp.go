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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.dal.service.OBQuery;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.ad.system.Language;
import org.openbravo.model.common.currency.Currency;
import org.openbravo.model.common.enterprise.Organization;
import org.openbravo.model.financialmgmt.accounting.coa.AcctSchema;

import com.etendoerp.go.schemaforge.util.NeoAccessHelper;
import com.etendoerp.go.schemaforge.util.NeoReportParam;

/**
 * Unit tests for {@link TaxReportHandler}.
 *
 * <p>Covers: GET descriptor, POST with missing body (400), POST with missing dates (400),
 * POST with valid params (purchase only, sales only, both), method guard (405),
 * exception handling (500), buildSection with showDetails true/false and groupByBp
 * true/false, nullSafe and sum via the full flow, and resolveCurrencySymbol fallback.
 *
 * <p>Since ETP-5335 the handler refuses before it does anything else unless the role holds the
 * grant on the report's own {@code AD_Process}, so every test below runs as a granted role —
 * otherwise each one would assert its own subject against a 403. The refusal itself is asserted
 * here ({@link #testPostWithoutTheProcessGrantIsRefused()}) and in
 * {@code ReportHandlerAccessGateTest}.</p>
 *
 * <p>A request {@code orgId} must belong to the caller's client and be readable by the role,
 * else 400 {@code organization_not_resolved} (ETP-5794).</p>
 *
 * <p>ETP-6618: the {@code dynamic-tax-report} seam ({@code dynamicViewEnabled}) is overridden per
 * test, never read from the real flag store: the default {@code handler} is the flag-off one, so the
 * legacy expectations hold whatever flag the machine has enabled. On, {@link TaxReportView}
 * validates and parses the view options; off, the answer is the legacy one. {@link RectificativeSupport}'s column-presence cache is pinned in setUp and reset in
 * tearDown.
 *
 * @covers com.etendoerp.go.schemaforge.TaxReportHandler
 * @covers com.etendoerp.go.schemaforge.TaxReportView
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TaxReportHandlerTest {

  private TaxReportHandler handler;

  @Mock
  private OBDal obDal;
  @Mock
  private OBContext obContext;
  @Mock
  private Client client;
  @Mock
  private Organization organization;
  @Mock
  private Language language;
  @Mock
  private Connection connection;
  @Mock
  private PreparedStatement preparedStatement;
  @Mock
  private ResultSet resultSet;

  private MockedStatic<OBDal> obDalMock;
  private MockedStatic<OBContext> obContextMock;
  private MockedStatic<NeoAccessHelper> accessMock;

  @BeforeEach
  void setUp() throws SQLException {
    // Pinned flag-off: a plain new TaxReportHandler() reads the real dynamic-tax-report flag, so
    // the legacy expectations below would follow whatever the machine running them has enabled.
    handler = legacyHandler();
    // The rectificative-column presence is a static cache: pinned here and reset in tearDown so no
    // test depends on which test (or class) resolved it first. Absent by default, as on a database
    // without SIF General.
    RectificativeSupport.setColumnPresentForTests(false);
    obDalMock = mockStatic(OBDal.class);
    obContextMock = mockStatic(OBContext.class);
    // ETP-5335: the report is gated on its AD_Process. These tests are about what the report
    // returns, so they run as a role that holds the grant; the gate is asserted on its own below.
    accessMock = mockStatic(NeoAccessHelper.class);
    accessMock.when(() -> NeoAccessHelper.hasProcessAccess(anyString())).thenReturn(true);

    obDalMock.when(OBDal::getInstance).thenReturn(obDal);
    obContextMock.when(OBContext::getOBContext).thenReturn(obContext);
    when(obContext.getCurrentClient()).thenReturn(client);
    when(client.getId()).thenReturn("test-client-id");
    when(obContext.getCurrentOrganization()).thenReturn(organization);
    when(organization.getId()).thenReturn("test-org-id");
    // ETP-5794: a request orgId and the default-currency org go through TenantOwnership.loadOwned
    // plus the role's readable organizations.
    when(obContext.getReadableClients()).thenReturn(new String[] { "test-client-id", "0" });
    when(obContext.getReadableOrganizations())
        .thenReturn(new String[] { "test-org-id", "custom-org-id", "0" });
    when(obContext.getLanguage()).thenReturn(language);
    when(language.getLanguage()).thenReturn("en_US");
    when(obDal.getConnection()).thenReturn(connection);
    when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);
  }

  @AfterEach
  void tearDown() {
    obDalMock.close();
    obContextMock.close();
    accessMock.close();
    RectificativeSupport.setColumnPresentForTests(null);
  }

  /**
   * The defect this gate closes (ETP-5335): with no grant of any kind, a POST returned invoices,
   * amounts, VAT rates and every contact's tax id. It must be refused, and refused before the
   * query runs.
   */
  @Test
  void testPostWithoutTheProcessGrantIsRefused() throws Exception {
    accessMock.when(() -> NeoAccessHelper.hasProcessAccess(anyString())).thenReturn(false);
    JSONObject body = new JSONObject();
    body.put("dateFrom", "2026-01-01");
    body.put("dateTo", "2026-12-31");

    NeoResponse response = handler.handle(buildPostContext(body));

    assertEquals(403, response.getHttpStatus());
    verify(connection, never()).prepareStatement(anyString());
  }

  // ---- dynamic-tax-report on (ETP-6618) ---------------------------------------

  /** The handler with {@code dynamic-tax-report} off: the flag seam, no flag store needed. */
  private static TaxReportHandler legacyHandler() {
    return new TaxReportHandler() {
      @Override
      boolean dynamicViewEnabled() {
        return false;
      }
    };
  }

  /** The handler with {@code dynamic-tax-report} on: the flag seam, no flag store needed. */
  private static TaxReportHandler dynamicHandler() {
    return new TaxReportHandler() {
      @Override
      boolean dynamicViewEnabled() {
        return true;
      }
    };
  }

  /**
   * With the dynamic view on, an unknown {@code groupBy} / {@code sort} / {@code sortDirection} /
   * {@code dateType} is refused with a 400 naming the field and its accepted values, before any
   * query runs. The legacy {@code dateType} {@code invoiced} is not refused (next test).
   */
  @Test
  void testDynamicViewRefusesAnUnknownOptionWithItsAcceptedValues() throws Exception {
    String[][] cases = { { "groupBy", "bogus", "tax" }, { "sort", "bogus", "date" },
        { "sortDirection", "up", "asc" }, { "dateType", "bogus", "operation" } };
    for (String[] c : cases) {
      JSONObject body = buildValidBody("B", false, false);
      body.put(c[0], c[1]);
      NeoResponse response = dynamicHandler().handle(buildPostContext(body));

      assertEquals(400, response.getHttpStatus(), c[0]);
      JSONObject error = response.getBody().getJSONObject("error");
      assertEquals(c[0], error.getString("field"));
      assertTrue(error.getString("message").contains(c[1]), error.toString());
      assertTrue(error.getJSONArray("allowedValues").toString().contains(c[2]), error.toString());
    }
    verify(connection, never()).prepareStatement(anyString());
  }

  /**
   * With the dynamic view on: {@code data} is the view alone (no classic {@code purchase} /
   * {@code sales} sections), {@code meta} leaves out {@code showDetails} / {@code groupByBp} /
   * {@code bpNameType}, the legacy {@code invoiced} reads as {@code operation}, a padded
   * {@code groupBy} / {@code sort} / {@code sortDirection} is read trimmed (applied, not replaced
   * by its default), and a side with no line is not listed.
   */
  @Test
  void testDynamicViewMetaDateTypeAndEmptySides() throws Exception {
    mockResultSetRows(0);
    JSONObject body = buildValidBody("B", false, true);
    body.put("dateType", "invoiced");
    body.put("groupBy", " category ");
    body.put("sort", " amount ");
    body.put("sortDirection", " desc ");
    NeoResponse response = dynamicHandler().handle(buildPostContext(body));

    assertEquals(200, response.getHttpStatus());
    JSONObject answer = response.getBody().getJSONObject("response");
    JSONObject meta = answer.getJSONObject("meta");
    assertFalse(meta.has("showDetails"));
    assertFalse(meta.has("groupByBp"));
    assertFalse(meta.has("bpNameType"));
    assertEquals("operation", meta.getString("dateType"));
    JSONObject data = answer.getJSONObject("data");
    assertFalse(data.has("purchase"), data.toString());
    assertFalse(data.has("sales"), data.toString());
    JSONObject view = data.getJSONObject("view");
    assertEquals(0, view.getJSONArray("sides").length());
    // Read trimmed, as validateOptions accepted it: not the silent fallback to 'tax'.
    assertEquals("category", view.getString("groupBy"));
    assertEquals("amount", view.getString("sort"));
    assertEquals("desc", view.getString("sortDirection"));
  }

  /**
   * With the dynamic view off the answer is the pre-ETP-6618 one: an unknown {@code groupBy} is not
   * refused, there is no {@code data.view}, {@code groupByBp} / {@code bpNameType} are echoed and
   * {@code bpNameType=legal} still reads {@code name2}, and {@code dateType} is kept as sent (the
   * legacy {@code invoiced} is not renamed) while still filtering on the invoice date.
   */
  @Test
  void testFlagOffKeepsTheLegacyAnswer() throws Exception {
    mockResultSetRows(0);
    JSONObject body = buildValidBody("P", true, true);
    body.put("bpNameType", "legal");
    body.put("dateType", "invoiced");
    body.put("groupBy", "bogus");

    NeoResponse response = legacyHandler().handle(buildPostContext(body));

    assertEquals(200, response.getHttpStatus());
    JSONObject answer = response.getBody().getJSONObject("response");
    assertFalse(answer.getJSONObject("data").has("view"));
    JSONObject meta = answer.getJSONObject("meta");
    assertTrue(meta.getBoolean("groupByBp"));
    assertEquals("legal", meta.getString("bpNameType"));
    assertEquals("invoiced", meta.getString("dateType"));
    String sql = captureSql();
    assertTrue(sql.contains("COALESCE(NULLIF(bp.name2,''), bp.name)     AS bp_name"), sql);
    assertTrue(sql.contains("AND i.dateinvoiced >= TO_DATE"), sql);
  }

  /**
   * The rectificative flag is selected from {@code c_doctype} only when SIF General installed the
   * column; without it the SQL never names the column (a SELECT on a missing column aborts the
   * shared transaction) and reads the literal {@code 'N'}.
   */
  @ParameterizedTest
  @ValueSource(booleans = { true, false })
  void testRectificativeColumnIsSelectedOnlyWhenPresent(boolean present) throws Exception {
    RectificativeSupport.setColumnPresentForTests(present);
    mockResultSetRows(0);

    NeoResponse response = legacyHandler().handle(
        buildPostContext(buildValidBody("P", false, false)));

    assertEquals(200, response.getHttpStatus());
    String sql = captureSql();
    assertEquals(present, sql.contains("em_etsg_isrectificative"), sql);
    String expected = present
        ? "COALESCE(dt.em_etsg_isrectificative,'N') AS doc_is_rectificative"
        : "'N' AS doc_is_rectificative";
    assertTrue(sql.contains(expected), sql);
  }

  /**
   * {@code dateType} declares the report contract's values with the flag on, the old ones off. On,
   * the classic-only inputs ({@code taxId}, {@code showDetails}, {@code groupByBp},
   * {@code bpNameType}) and the fixed ones ({@code taxType}, {@code currencyId}) are not declared to
   * the MCP, and {@code transactionType} declares its default as S; off, the declared list is the
   * pre-ETP-6618 one in its pre-ETP-6618 order, defaulting to B.
   */
  @Test
  void testDateTypeDeclarationFollowsTheFlag() {
    List<String> on = dynamicHandler().reportParameters().orElseThrow().stream()
        .filter(p -> "dateType".equals(p.getName())).findFirst().orElseThrow().getAllowedValues();
    assertEquals(List.of("acct", "operation"), on);
    List<String> legacy = legacyHandler().reportParameters().orElseThrow().stream()
        .filter(p -> "dateType".equals(p.getName())).findFirst().orElseThrow().getAllowedValues();
    assertEquals(List.of("acct", "invoiced"), legacy);

    List<String> onNames = dynamicHandler().reportParameters().orElseThrow().stream()
        .map(NeoReportParam::getName).collect(Collectors.toList());
    for (String undeclared : List.of("taxId", "showDetails", "groupByBp", "bpNameType", "taxType",
        "currencyId")) {
      assertFalse(onNames.contains(undeclared),
          undeclared + " declared with the flag on: " + onNames);
    }
    List<String> offNames = legacyHandler().reportParameters().orElseThrow().stream()
        .map(NeoReportParam::getName).collect(Collectors.toList());
    assertEquals(List.of("dateFrom", "dateTo", "dateType", "transactionType", "taxType", "taxId",
        "bPartnerId", "orgId", "currencyId", "showDetails", "groupByBp", "bpNameType"), offNames);

    String onTxType = dynamicHandler().reportParameters().orElseThrow().stream()
        .filter(p -> "transactionType".equals(p.getName())).findFirst().orElseThrow()
        .getDescription();
    assertTrue(onTxType.contains("(default: S)"), onTxType);
    String offTxType = legacyHandler().reportParameters().orElseThrow().stream()
        .filter(p -> "transactionType".equals(p.getName())).findFirst().orElseThrow()
        .getDescription();
    assertTrue(offTxType.contains("(default: B)"), offTxType);
  }

  /**
   * With the dynamic view on, {@code taxType} and {@code currencyId} are not read even when sent:
   * a {@code withholding} request still reports the deductible taxes, a sent currency gives way to
   * the organization's (here the client's, the org having no ledger currency), and an omitted
   * {@code transactionType} queries the sales side only. {@code meta} echoes the resolved
   * currency, {@code S}, and no {@code taxType}.
   */
  @Test
  void testDynamicViewIgnoresTaxTypeAndCurrencyAndDefaultsToSales() throws Exception {
    Currency clientCurrency = mock(Currency.class);
    when(clientCurrency.getId()).thenReturn("client-curr");
    when(client.getCurrency()).thenReturn(clientCurrency);
    mockResultSetRows(0);
    JSONObject body = buildValidBody("B", false, false);
    body.remove("transactionType");
    body.put("taxType", "withholding");
    body.put("currencyId", "sent-curr");

    NeoResponse response = dynamicHandler().handle(buildPostContext(body));

    assertEquals(200, response.getHttpStatus());
    // captureSql verifies a single statement: the sales side alone, never the purchase one.
    String sql = captureSql();
    assertTrue(sql.contains("AND (t.istaxundeductable IS NULL OR t.istaxundeductable = 'N')"), sql);
    assertFalse(sql.contains("t.istaxundeductable = 'Y'"), sql);
    List<Object> binds = captureBinds();
    assertEquals("client-curr", binds.get(0), "the org/client currency is bound, not the sent one");
    assertFalse(binds.contains("sent-curr"), binds.toString());
    assertTrue(binds.contains("Y"), "issotrx of the sales side: " + binds);
    assertFalse(binds.contains("N"), "no purchase-side query: " + binds);

    JSONObject meta = response.getBody().getJSONObject("response").getJSONObject("meta");
    assertEquals(List.of("dateFrom", "dateTo", "dateType", "transactionType", "currencyId",
        "currencySymbol"), metaKeys(meta));
    assertEquals("S", meta.getString("transactionType"));
    assertEquals("client-curr", meta.getString("currencyId"));
  }

  // ---- Helper methods -------------------------------------------------------

  private NeoContext buildContext(String method) {
    return NeoContext.builder()
        .specName("tax-report")
        .entityName("tax-report")
        .httpMethod(method)
        .endpointType(NeoEndpointType.CRUD)
        .build();
  }

  private NeoContext buildPostContext(JSONObject body) {
    return NeoContext.builder()
        .specName("tax-report")
        .entityName("tax-report")
        .httpMethod("POST")
        .requestBody(body)
        .endpointType(NeoEndpointType.CRUD)
        .build();
  }

  /**
   * Sets up the ResultSet mock to return the given number of rows.
   * Each row has distinct tax/bp/invoice data.
   */
  private void mockResultSetRows(int rowCount) throws SQLException {
    if (rowCount == 0) {
      when(resultSet.next()).thenReturn(false);
      when(preparedStatement.executeQuery()).thenReturn(resultSet);
      return;
    }

    // Build a chain: true, true, ... , false
    Boolean[] nextResults = new Boolean[rowCount + 1];
    for (int i = 0; i < rowCount; i++) {
      nextResults[i] = true;
    }
    nextResults[rowCount] = false;

    if (rowCount == 1) {
      when(resultSet.next()).thenReturn(true, false);
    } else if (rowCount == 2) {
      when(resultSet.next()).thenReturn(true, true, false);
    } else {
      Boolean[] rest = new Boolean[rowCount];
      for (int i = 0; i < rowCount - 1; i++) {
        rest[i] = true;
      }
      rest[rowCount - 1] = false;
      when(resultSet.next()).thenReturn(true, rest);
    }

    // Return different values for successive calls to simulate different rows
    when(resultSet.getString("tax_id")).thenReturn("tax-001", "tax-002", "tax-001");
    when(resultSet.getString("tax_name")).thenReturn("VAT 21%", "VAT 10%", "VAT 21%");
    when(resultSet.getBigDecimal("rate")).thenReturn(new BigDecimal("21"), new BigDecimal("10"), new BigDecimal("21"));
    when(resultSet.getString("tax_category_id")).thenReturn("cat-001", "cat-002", "cat-001");
    when(resultSet.getString("tax_category_name")).thenReturn("Standard VAT", "Reduced VAT", "Standard VAT");
    when(resultSet.getString("bp_id")).thenReturn("bp-001", "bp-002", "bp-001");
    when(resultSet.getString("bp_name")).thenReturn("Acme Corp", "Beta Inc", "Acme Corp");
    when(resultSet.getString("bp_taxid")).thenReturn("B12345678", "B87654321", "B12345678");
    when(resultSet.getString("bp_country")).thenReturn("Spain", "France", "Spain");
    when(resultSet.getString("bp_region")).thenReturn("Madrid", "Paris", "Madrid");
    when(resultSet.getString("invoice_id")).thenReturn("inv-001", "inv-002", "inv-003");
    when(resultSet.getString("doc_no")).thenReturn("AP/0001", "AP/0002", "AP/0003");
    when(resultSet.getString("doc_type")).thenReturn("AP Invoice", "AP Invoice", "AP Invoice");
    when(resultSet.getString("doc_date")).thenReturn("2025-01-15", "2025-01-20", "2025-02-01");
    when(resultSet.getString("acct_date")).thenReturn("2025-01-15", "2025-01-20", "2025-02-01");
    when(resultSet.getBigDecimal("tax_base_amt")).thenReturn(
        new BigDecimal("1000.00"), new BigDecimal("500.00"), new BigDecimal("2000.00"));
    when(resultSet.getBigDecimal("tax_amt")).thenReturn(
        new BigDecimal("210.00"), new BigDecimal("50.00"), new BigDecimal("420.00"));
    when(resultSet.getBigDecimal("total_amt")).thenReturn(
        new BigDecimal("1210.00"), new BigDecimal("550.00"), new BigDecimal("2420.00"));

    when(preparedStatement.executeQuery()).thenReturn(resultSet);
  }

  /**
   * Builds a minimal valid request body with dates and transaction type.
   */
  private JSONObject buildValidBody(String transactionType, boolean showDetails, boolean groupByBp)
      throws Exception {
    JSONObject body = new JSONObject();
    body.put("dateFrom", "2025-01-01");
    body.put("dateTo", "2025-12-31");
    body.put("dateType", "acct");
    body.put("transactionType", transactionType);
    body.put("taxType", "tax");
    body.put("showDetails", showDetails);
    body.put("groupByBp", groupByBp);
    body.put("bpNameType", "commercial");
    return body;
  }

  // ---- GET descriptor -------------------------------------------------------

  /**
   * Verifies that a GET request returns HTTP 200 with the report descriptor
   * containing name and description fields.
   */
  @Test
  void testGetReturnsDescriptor() throws Exception {
    NeoResponse response = handler.handle(buildContext("GET"));

    assertEquals(200, response.getHttpStatus());
    JSONObject body = response.getBody();
    assertNotNull(body);
    assertEquals("Tax Report", body.getString("name"));
    assertTrue(body.has("description"));
  }

  // ---- Method guard ---------------------------------------------------------

  /**
   * Verifies that PUT returns HTTP 405 Method not allowed.
   */
  @Test
  void testPutReturns405() {
    NeoResponse response = handler.handle(buildContext("PUT"));
    assertEquals(405, response.getHttpStatus());
  }

  /**
   * Verifies that DELETE returns HTTP 405 Method not allowed.
   */
  @Test
  void testDeleteReturns405() {
    NeoResponse response = handler.handle(buildContext("DELETE"));
    assertEquals(405, response.getHttpStatus());
  }

  /**
   * Verifies that PATCH returns HTTP 405 Method not allowed.
   */
  @Test
  void testPatchReturns405() {
    NeoResponse response = handler.handle(buildContext("PATCH"));
    assertEquals(405, response.getHttpStatus());
  }

  // ---- POST with missing body -----------------------------------------------

  /**
   * Verifies that a POST with null body returns HTTP 400.
   */
  @Test
  void testPostWithNullBodyReturns400() {
    NeoContext ctx = buildPostContext(null);
    NeoResponse response = handler.handle(ctx);
    assertEquals(400, response.getHttpStatus());
  }

  // ---- POST with missing dates ----------------------------------------------

  /**
   * Verifies that a POST with empty dateFrom returns HTTP 400.
   */
  @Test
  void testPostWithMissingDateFromReturns400() throws Exception {
    JSONObject body = new JSONObject();
    body.put("dateTo", "2025-12-31");
    NeoResponse response = handler.handle(buildPostContext(body));
    assertEquals(400, response.getHttpStatus());
  }

  /**
   * Verifies that a POST with empty dateTo returns HTTP 400.
   */
  @Test
  void testPostWithMissingDateToReturns400() throws Exception {
    JSONObject body = new JSONObject();
    body.put("dateFrom", "2025-01-01");
    NeoResponse response = handler.handle(buildPostContext(body));
    assertEquals(400, response.getHttpStatus());
  }

  /**
   * Verifies that a POST with both dates missing returns HTTP 400.
   */
  @Test
  void testPostWithBothDatesMissingReturns400() throws Exception {
    JSONObject body = new JSONObject();
    NeoResponse response = handler.handle(buildPostContext(body));
    assertEquals(400, response.getHttpStatus());
  }

  // ---- POST with valid params: purchase only --------------------------------

  /**
   * Verifies a successful POST with transactionType=P (purchase only).
   * The sales section should have empty detail, and the purchase section
   * should have summaryByCategory and summaryByRate.
   */
  @Test
  void testPostPurchaseOnlyReturns200WithData() throws Exception {
    mockResultSetRows(2);
    JSONObject body = buildValidBody("P", false, false);
    NeoResponse response = handler.handle(buildPostContext(body));

    assertEquals(200, response.getHttpStatus());
    JSONObject wrapper = response.getBody();
    JSONObject responseData = wrapper.getJSONObject("response");
    JSONObject data = responseData.getJSONObject("data");

    // Purchase section should have data
    JSONObject purchase = data.getJSONObject("purchase");
    assertNotNull(purchase);
    assertTrue(purchase.has("summaryByCategory"));
    assertTrue(purchase.has("summaryByRate"));

    // Sales section should be empty (no query was executed for sales)
    JSONObject sales = data.getJSONObject("sales");
    assertNotNull(sales);
    assertEquals(0, sales.getJSONArray("detail").length());
    assertEquals(0, sales.getJSONArray("summaryByCategory").length());
    assertEquals(0, sales.getJSONArray("summaryByRate").length());

    // Meta section should be present
    JSONObject meta = responseData.getJSONObject("meta");
    assertEquals("2025-01-01", meta.getString("dateFrom"));
    assertEquals("2025-12-31", meta.getString("dateTo"));
    assertEquals("P", meta.getString("transactionType"));
  }

  // ---- POST with valid params: sales only -----------------------------------

  /**
   * Verifies a successful POST with transactionType=S (sales only).
   * The purchase section should have empty arrays.
   */
  @Test
  void testPostSalesOnlyReturns200WithData() throws Exception {
    mockResultSetRows(2);
    JSONObject body = buildValidBody("S", false, false);
    NeoResponse response = handler.handle(buildPostContext(body));

    assertEquals(200, response.getHttpStatus());
    JSONObject data = response.getBody().getJSONObject("response").getJSONObject("data");

    // Purchase section should be empty
    JSONObject purchase = data.getJSONObject("purchase");
    assertEquals(0, purchase.getJSONArray("detail").length());
    assertEquals(0, purchase.getJSONArray("summaryByCategory").length());
    assertEquals(0, purchase.getJSONArray("summaryByRate").length());

    // Sales section should have data
    JSONObject sales = data.getJSONObject("sales");
    assertTrue(sales.getJSONArray("summaryByCategory").length() > 0);
    assertTrue(sales.getJSONArray("summaryByRate").length() > 0);
  }

  // ---- POST with valid params: both -----------------------------------------

  /**
   * Verifies a successful POST with transactionType=B (both purchase and sales).
   * Both sections should have populated data.
   */
  @Test
  void testPostBothTransactionsReturns200WithBothSections() throws Exception {
    mockResultSetRows(2);
    JSONObject body = buildValidBody("B", false, false);
    NeoResponse response = handler.handle(buildPostContext(body));

    assertEquals(200, response.getHttpStatus());
    JSONObject data = response.getBody().getJSONObject("response").getJSONObject("data");

    JSONObject purchase = data.getJSONObject("purchase");
    JSONObject sales = data.getJSONObject("sales");
    assertTrue(purchase.has("summaryByCategory"));
    assertTrue(sales.has("summaryByCategory"));
  }

  // ---- POST with showDetails=true, groupByBp=false --------------------------

  /**
   * Verifies that when showDetails=true and groupByBp=false the detail section
   * contains tax groups with doc rows (not BP groups).
   */
  @Test
  void testPostShowDetailsWithoutGroupByBp() throws Exception {
    mockResultSetRows(2);
    JSONObject body = buildValidBody("P", true, false);
    NeoResponse response = handler.handle(buildPostContext(body));

    assertEquals(200, response.getHttpStatus());
    JSONObject purchase = response.getBody()
        .getJSONObject("response").getJSONObject("data").getJSONObject("purchase");
    JSONArray detail = purchase.getJSONArray("detail");

    assertTrue(detail.length() > 0, "Detail should have tax groups when showDetails=true");
    JSONObject firstGroup = detail.getJSONObject(0);
    assertTrue(firstGroup.has("taxId"));
    assertTrue(firstGroup.has("taxName"));
    assertTrue(firstGroup.has("taxBaseAmt"));
    assertTrue(firstGroup.has("taxAmt"));
    assertTrue(firstGroup.has("totalAmt"));
    // With groupByBp=false, docs should be populated and bpGroups empty
    assertTrue(firstGroup.has("docs"));
    assertEquals(0, firstGroup.getJSONArray("bpGroups").length(),
        "bpGroups should be empty when groupByBp=false");
  }

  // ---- POST with showDetails=true, groupByBp=true ---------------------------

  /**
   * Verifies that when showDetails=true and groupByBp=true the detail section
   * contains tax groups with BP subgroups (not flat doc rows).
   */
  @Test
  void testPostShowDetailsWithGroupByBp() throws Exception {
    mockResultSetRows(2);
    JSONObject body = buildValidBody("P", true, true);
    NeoResponse response = handler.handle(buildPostContext(body));

    assertEquals(200, response.getHttpStatus());
    JSONObject purchase = response.getBody()
        .getJSONObject("response").getJSONObject("data").getJSONObject("purchase");
    JSONArray detail = purchase.getJSONArray("detail");

    assertTrue(detail.length() > 0, "Detail should have tax groups when showDetails=true");
    JSONObject firstGroup = detail.getJSONObject(0);
    // With groupByBp=true, bpGroups should be populated and docs empty
    assertTrue(firstGroup.getJSONArray("bpGroups").length() > 0,
        "bpGroups should be populated when groupByBp=true");
    assertEquals(0, firstGroup.getJSONArray("docs").length(),
        "docs should be empty when groupByBp=true");
  }

  // ---- POST with showDetails=false ------------------------------------------

  /**
   * Verifies that when showDetails=false the detail array is empty.
   */
  @Test
  void testPostWithoutShowDetailsReturnsEmptyDetail() throws Exception {
    mockResultSetRows(2);
    JSONObject body = buildValidBody("P", false, false);
    NeoResponse response = handler.handle(buildPostContext(body));

    assertEquals(200, response.getHttpStatus());
    JSONObject purchase = response.getBody()
        .getJSONObject("response").getJSONObject("data").getJSONObject("purchase");
    assertEquals(0, purchase.getJSONArray("detail").length(),
        "Detail should be empty when showDetails=false");
  }

  // ---- summaryByCategory structure ------------------------------------------

  /**
   * Verifies the summaryByCategory section contains taxCategoryId, taxCategoryName,
   * and a nested taxes array with rate, taxBaseAmt, taxAmt, totalAmt, bpCount.
   */
  @Test
  void testSummaryByCategoryStructure() throws Exception {
    mockResultSetRows(2);
    JSONObject body = buildValidBody("P", false, false);
    NeoResponse response = handler.handle(buildPostContext(body));

    JSONObject purchase = response.getBody()
        .getJSONObject("response").getJSONObject("data").getJSONObject("purchase");
    JSONArray summaryByCategory = purchase.getJSONArray("summaryByCategory");

    assertTrue(summaryByCategory.length() > 0);
    JSONObject firstCategory = summaryByCategory.getJSONObject(0);
    assertTrue(firstCategory.has("taxCategoryId"));
    assertTrue(firstCategory.has("taxCategoryName"));
    JSONArray taxes = firstCategory.getJSONArray("taxes");
    assertTrue(taxes.length() > 0);
    JSONObject firstTax = taxes.getJSONObject(0);
    assertTrue(firstTax.has("taxId"));
    assertTrue(firstTax.has("taxName"));
    assertTrue(firstTax.has("rate"));
    assertTrue(firstTax.has("taxBaseAmt"));
    assertTrue(firstTax.has("taxAmt"));
    assertTrue(firstTax.has("totalAmt"));
    assertTrue(firstTax.has("bpCount"));
  }

  // ---- summaryByRate structure ----------------------------------------------

  /**
   * Verifies the summaryByRate section contains rate, bpGroups, taxes,
   * taxBaseAmt, taxAmt, totalAmt, and bpCount.
   */
  @Test
  void testSummaryByRateStructure() throws Exception {
    mockResultSetRows(2);
    JSONObject body = buildValidBody("P", false, false);
    NeoResponse response = handler.handle(buildPostContext(body));

    JSONObject purchase = response.getBody()
        .getJSONObject("response").getJSONObject("data").getJSONObject("purchase");
    JSONArray summaryByRate = purchase.getJSONArray("summaryByRate");

    assertTrue(summaryByRate.length() > 0);
    JSONObject firstRate = summaryByRate.getJSONObject(0);
    assertTrue(firstRate.has("rate"));
    assertTrue(firstRate.has("bpGroups"));
    assertTrue(firstRate.has("taxes"));
    assertTrue(firstRate.has("taxBaseAmt"));
    assertTrue(firstRate.has("taxAmt"));
    assertTrue(firstRate.has("totalAmt"));
    assertTrue(firstRate.has("bpCount"));
  }

  // ---- summaryByRate bpGroups have taxes and bpTaxId ------------------------

  /**
   * Verifies that bpGroups inside summaryByRate contain bpTaxId and a nested
   * taxes array (forRate=true path in buildBpGroups).
   */
  @Test
  void testSummaryByRateBpGroupsHaveTaxesArray() throws Exception {
    mockResultSetRows(2);
    JSONObject body = buildValidBody("P", false, false);
    NeoResponse response = handler.handle(buildPostContext(body));

    JSONObject purchase = response.getBody()
        .getJSONObject("response").getJSONObject("data").getJSONObject("purchase");
    JSONArray summaryByRate = purchase.getJSONArray("summaryByRate");
    JSONObject firstRate = summaryByRate.getJSONObject(0);
    JSONArray bpGroups = firstRate.getJSONArray("bpGroups");

    assertTrue(bpGroups.length() > 0, "bpGroups should not be empty in summaryByRate");
    JSONObject firstBpGroup = bpGroups.getJSONObject(0);
    assertTrue(firstBpGroup.has("bpTaxId"), "bpGroup in summaryByRate must have bpTaxId");
    assertTrue(firstBpGroup.has("taxes"), "bpGroup in summaryByRate must have taxes array");
  }

  // ---- Amounts are summed correctly (nullSafe and sum tested via flow) -------

  /**
   * Verifies that the amounts in summaryByCategory are summed correctly
   * from the individual rows, implicitly testing nullSafe and sum helpers.
   */
  @Test
  void testAmountsAreSummedCorrectly() throws Exception {
    // Set up a single-row result to get exact values
    when(resultSet.next()).thenReturn(true, false);
    when(resultSet.getString("tax_id")).thenReturn("tax-001");
    when(resultSet.getString("tax_name")).thenReturn("VAT 21%");
    when(resultSet.getBigDecimal("rate")).thenReturn(new BigDecimal("21"));
    when(resultSet.getString("tax_category_id")).thenReturn("cat-001");
    when(resultSet.getString("tax_category_name")).thenReturn("Standard VAT");
    when(resultSet.getString("bp_id")).thenReturn("bp-001");
    when(resultSet.getString("bp_name")).thenReturn("Acme Corp");
    when(resultSet.getString("bp_taxid")).thenReturn("B12345678");
    when(resultSet.getString("bp_country")).thenReturn("Spain");
    when(resultSet.getString("bp_region")).thenReturn("Madrid");
    when(resultSet.getString("invoice_id")).thenReturn("inv-001");
    when(resultSet.getString("doc_no")).thenReturn("AP/0001");
    when(resultSet.getString("doc_type")).thenReturn("AP Invoice");
    when(resultSet.getString("doc_date")).thenReturn("2025-01-15");
    when(resultSet.getString("acct_date")).thenReturn("2025-01-15");
    when(resultSet.getBigDecimal("tax_base_amt")).thenReturn(new BigDecimal("1000.00"));
    when(resultSet.getBigDecimal("tax_amt")).thenReturn(new BigDecimal("210.00"));
    when(resultSet.getBigDecimal("total_amt")).thenReturn(new BigDecimal("1210.00"));
    when(preparedStatement.executeQuery()).thenReturn(resultSet);

    JSONObject body = buildValidBody("P", false, false);
    NeoResponse response = handler.handle(buildPostContext(body));

    JSONObject purchase = response.getBody()
        .getJSONObject("response").getJSONObject("data").getJSONObject("purchase");
    JSONArray summaryByCategory = purchase.getJSONArray("summaryByCategory");
    JSONObject firstCategory = summaryByCategory.getJSONObject(0);
    JSONArray taxes = firstCategory.getJSONArray("taxes");
    JSONObject tax = taxes.getJSONObject(0);

    assertEquals(0, new BigDecimal("1000.00").compareTo(getBd(tax, "taxBaseAmt")),
        "taxBaseAmt should be 1000.00");
    assertEquals(0, new BigDecimal("210.00").compareTo(getBd(tax, "taxAmt")),
        "taxAmt should be 210.00");
    assertEquals(0, new BigDecimal("1210.00").compareTo(getBd(tax, "totalAmt")),
        "totalAmt should be 1210.00");
    assertEquals(1, tax.getInt("bpCount"), "bpCount should be 1");
  }

  // ---- nullSafe: null BigDecimal becomes ZERO --------------------------------

  /**
   * Verifies that when the ResultSet returns null for amount fields,
   * they become BigDecimal.ZERO in the output (testing nullSafe via mapRow).
   */
  @Test
  void testNullSafeHandlesNullAmounts() throws Exception {
    when(resultSet.next()).thenReturn(true, false);
    when(resultSet.getString("tax_id")).thenReturn("tax-001");
    when(resultSet.getString("tax_name")).thenReturn("VAT 21%");
    when(resultSet.getBigDecimal("rate")).thenReturn(new BigDecimal("21"));
    when(resultSet.getString("tax_category_id")).thenReturn("cat-001");
    when(resultSet.getString("tax_category_name")).thenReturn("Standard VAT");
    when(resultSet.getString("bp_id")).thenReturn("bp-001");
    when(resultSet.getString("bp_name")).thenReturn("Acme Corp");
    when(resultSet.getString("bp_taxid")).thenReturn(null);
    when(resultSet.getString("bp_country")).thenReturn(null);
    when(resultSet.getString("bp_region")).thenReturn(null);
    when(resultSet.getString("invoice_id")).thenReturn("inv-001");
    when(resultSet.getString("doc_no")).thenReturn("AP/0001");
    when(resultSet.getString("doc_type")).thenReturn("AP Invoice");
    when(resultSet.getString("doc_date")).thenReturn("2025-01-15");
    when(resultSet.getString("acct_date")).thenReturn("2025-01-15");
    // Return null for amounts to trigger nullSafe
    when(resultSet.getBigDecimal("tax_base_amt")).thenReturn(null);
    when(resultSet.getBigDecimal("tax_amt")).thenReturn(null);
    when(resultSet.getBigDecimal("total_amt")).thenReturn(null);
    when(preparedStatement.executeQuery()).thenReturn(resultSet);

    JSONObject body = buildValidBody("P", true, false);
    NeoResponse response = handler.handle(buildPostContext(body));

    assertEquals(200, response.getHttpStatus());
    JSONObject purchase = response.getBody()
        .getJSONObject("response").getJSONObject("data").getJSONObject("purchase");
    JSONArray detail = purchase.getJSONArray("detail");
    JSONObject taxGroup = detail.getJSONObject(0);

    assertEquals(0, BigDecimal.ZERO.compareTo(getBd(taxGroup, "taxBaseAmt")),
        "Null taxBaseAmt should become 0");
    assertEquals(0, BigDecimal.ZERO.compareTo(getBd(taxGroup, "taxAmt")),
        "Null taxAmt should become 0");
    assertEquals(0, BigDecimal.ZERO.compareTo(getBd(taxGroup, "totalAmt")),
        "Null totalAmt should become 0");
  }

  // ---- Empty result set produces empty sections -----------------------------

  /**
   * Verifies that when queryRows returns no rows, all sections are empty arrays.
   */
  @Test
  void testPostWithNoRowsReturnsEmptySections() throws Exception {
    mockResultSetRows(0);
    JSONObject body = buildValidBody("P", true, false);
    NeoResponse response = handler.handle(buildPostContext(body));

    assertEquals(200, response.getHttpStatus());
    JSONObject purchase = response.getBody()
        .getJSONObject("response").getJSONObject("data").getJSONObject("purchase");
    assertEquals(0, purchase.getJSONArray("detail").length());
    assertEquals(0, purchase.getJSONArray("summaryByCategory").length());
    assertEquals(0, purchase.getJSONArray("summaryByRate").length());
  }

  // ---- Exception handling (500) ---------------------------------------------

  /**
   * Verifies that an exception during report execution returns HTTP 500.
   */
  @Test
  void testPostWithSQLExceptionReturns500() throws Exception {
    when(connection.prepareStatement(anyString())).thenThrow(new SQLException("DB error"));
    JSONObject body = buildValidBody("P", false, false);
    NeoResponse response = handler.handle(buildPostContext(body));

    assertEquals(500, response.getHttpStatus());
    assertEquals("server_error", response.getBody().getJSONObject("error").getString("code"));
  }

  /**
   * Verifies that an OBContext failure during POST returns HTTP 500.
   */
  @Test
  void testPostWithOBContextExceptionReturns500() throws Exception {
    obContextMock.when(OBContext::getOBContext).thenThrow(new RuntimeException("Context unavailable"));
    JSONObject body = buildValidBody("P", false, false);
    NeoResponse response = handler.handle(buildPostContext(body));

    assertEquals(500, response.getHttpStatus());
  }

  /** ETP-6659: a missing exchange rate (P0001 from C_CURRENCY_RATE) is a 422 the caller can fix. */
  @Test
  void testPostWithMissingExchangeRateAnswers422BusinessRule() throws Exception {
    PreparedStatement failing = mock(PreparedStatement.class);
    when(connection.prepareStatement(anyString())).thenReturn(failing);
    when(failing.executeQuery())
        .thenThrow(new SQLException("ERROR: @NoConversionRate@ EUR USD 2025-06-30", "P0001"));

    NeoResponse response = handler.handle(buildPostContext(buildValidBody("P", false, false)));

    assertEquals(422, response.getHttpStatus());
    JSONObject error = response.getBody().getJSONObject("error");
    assertEquals("business_rule", error.getString("code"));
    assertFalse(error.getString("message").isEmpty());
    verify(obDal).rollbackAndClose();
  }

  /** ETP-6659: a class-22 database error is an invalid value, not a 500. */
  @Test
  void testPostWithInvalidDatabaseValueAnswers422InvalidValue() throws Exception {
    when(connection.prepareStatement(anyString()))
        .thenThrow(new SQLException("invalid input", "22008"));

    NeoResponse response = handler.handle(buildPostContext(buildValidBody("P", false, false)));

    assertEquals(422, response.getHttpStatus());
    assertEquals("invalid_value", response.getBody().getJSONObject("error").getString("code"));
  }

  /** ETP-6659: bad or inverted dates are refused with a 400 before any query is prepared. */
  @Test
  void testPostWithInvalidDatesAnswers400BeforeAnyQuery() throws Exception {
    String[][] cases = {
        {"2026-13-01", "2026-12-31", "date_from_invalid"},
        {"01/12/2026", "2026-12-31", "date_from_invalid"},
        {"2025-01-01", "31/12/2025", "date_to_invalid"},
        {"2025-12-31", "2025-01-01", "date_range_invalid"}};
    for (String[] c : cases) {
      JSONObject body = buildValidBody("P", false, false);
      body.put("dateFrom", c[0]);
      body.put("dateTo", c[1]);

      NeoResponse response = handler.handle(buildPostContext(body));

      assertEquals(400, response.getHttpStatus(), c[2]);
      assertEquals(c[2], response.getBody().getString("error"), c[2]);
    }
    verify(connection, never()).prepareStatement(anyString());
  }

  // ---- resolveOrgId with explicit orgId -------------------------------------

  /**
   * Verifies that when orgId is provided in the body, it is used instead of the
   * context organization.
   */
  @Test
  void testResolveOrgIdUsesBodyValueWhenPresent() throws Exception {
    mockResultSetRows(0);
    JSONObject body = buildValidBody("P", false, false);
    body.put("orgId", "custom-org-id");
    Organization customOrg = mock(Organization.class);
    when(customOrg.getClient()).thenReturn(client);
    when(obDal.get(Organization.class, "custom-org-id")).thenReturn(customOrg);
    NeoResponse response = handler.handle(buildPostContext(body));

    assertEquals(200, response.getHttpStatus());
  }

  // ---- Request orgId scoped to the tenant and the role ----------------------

  /**
   * A request {@code orgId} of another client, an unknown one, and one of the caller's own client
   * that the role cannot read all answer the same 400 {@code organization_not_resolved} — the
   * envelopes differ only by the echoed id, so the caller cannot tell which case it hit — and the
   * report query never runs.
   */
  @Test
  void testForeignUnknownAndUnreadableOrgIdsAnswerTheSameRefusal() throws Exception {
    Client foreignClient = mock(Client.class);
    when(foreignClient.getId()).thenReturn("foreign-client-id");
    Organization foreignOrg = mock(Organization.class);
    when(foreignOrg.getClient()).thenReturn(foreignClient);
    when(obDal.get(Organization.class, "foreign-org-id")).thenReturn(foreignOrg);
    Organization hiddenOrg = mock(Organization.class);
    when(hiddenOrg.getClient()).thenReturn(client);
    when(obDal.get(Organization.class, "hidden-org-id")).thenReturn(hiddenOrg);

    String foreign = refusalWithoutId("foreign-org-id");
    String unknown = refusalWithoutId("unknown-org-id");
    String unreadable = refusalWithoutId("hidden-org-id");

    assertEquals(foreign, unknown, "an unknown org must be indistinguishable from a foreign one");
    assertEquals(foreign, unreadable,
        "an own-client org the role cannot read must be indistinguishable from a foreign one");
    verify(connection, never()).prepareStatement(anyString());
  }

  /**
   * Posts {@code orgId}, asserts the 400 {@code organization_not_resolved} envelope, and returns
   * the body with the echoed id masked so the three refusals can be compared.
   */
  private String refusalWithoutId(String orgId) throws Exception {
    JSONObject body = buildValidBody("P", false, false);
    body.put("orgId", orgId);

    NeoResponse response = handler.handle(buildPostContext(body));

    assertEquals(400, response.getHttpStatus(), orgId);
    assertEquals("organization_not_resolved", response.getBody().getString("error"), orgId);
    // Anchored on the echoed sentence, so a blank or padded id masks exactly its own occurrence.
    String echoed = "organization " + orgId + " for";
    String refusal = response.getBody().toString();
    assertTrue(refusal.contains(echoed), orgId);
    return refusal.replace(echoed, "organization <org> for");
  }

  /** An own-client org that the role can read is accepted and reaches the query. */
  @Test
  void testOwnReadableOrgIdIsAccepted() throws Exception {
    mockResultSetRows(0);
    Organization customOrg = mock(Organization.class);
    when(customOrg.getClient()).thenReturn(client);
    when(obDal.get(Organization.class, "custom-org-id")).thenReturn(customOrg);
    JSONObject body = buildValidBody("P", false, false);
    body.put("orgId", "custom-org-id");

    NeoResponse response = handler.handle(buildPostContext(body));

    assertEquals(200, response.getHttpStatus());
    assertTrue(captureBinds().contains("custom-org-id"), "the requested org must be bound");
  }

  /** An explicit {@code orgId: "0"} (system client, readable) is accepted. */
  @Test
  void testExplicitOrgZeroIsAccepted() throws Exception {
    mockResultSetRows(0);
    Client systemClient = mock(Client.class);
    when(systemClient.getId()).thenReturn("0");
    Organization orgZero = mock(Organization.class);
    when(orgZero.getClient()).thenReturn(systemClient);
    when(obDal.get(Organization.class, "0")).thenReturn(orgZero);
    JSONObject body = buildValidBody("P", false, false);
    body.put("orgId", "0");

    NeoResponse response = handler.handle(buildPostContext(body));

    assertEquals(200, response.getHttpStatus());
  }

  /**
   * An omitted {@code orgId} defaults to the session organization, which is not validated: with
   * session org {@code 0}, no Organization row resolvable and {@code 0} absent from the readable
   * set, the report still answers 200 — the request-orgId check would have refused it.
   */
  @Test
  void testOmittedOrgIdWithSessionOrgZeroIsNotValidated() throws Exception {
    mockResultSetRows(0);
    when(organization.getId()).thenReturn("0");
    when(obContext.getReadableOrganizations()).thenReturn(new String[] { "test-org-id" });
    JSONObject body = buildValidBody("P", false, false);

    NeoResponse response = handler.handle(buildPostContext(body));

    assertEquals(200, response.getHttpStatus());
    assertTrue(captureBinds().contains("0"), "the session org must be bound");
  }

  /**
   * With {@code currencyId} omitted and a foreign {@code orgId}, the default-currency lookup is
   * never reached: neither the org's general ledger nor the {@code OrganizationAcctSchema} query
   * is touched, so no foreign ledger currency can surface.
   */
  @Test
  void testForeignOrgIdNeverReachesTheLedgerCurrencyLookup() throws Exception {
    Client foreignClient = mock(Client.class);
    when(foreignClient.getId()).thenReturn("foreign-client-id");
    Organization foreignOrg = mock(Organization.class);
    when(foreignOrg.getClient()).thenReturn(foreignClient);
    AcctSchema foreignLedger = mock(AcctSchema.class);
    Currency foreignCurrency = mock(Currency.class);
    when(foreignCurrency.getId()).thenReturn("foreign-curr");
    when(foreignLedger.getCurrency()).thenReturn(foreignCurrency);
    when(foreignOrg.getGeneralLedger()).thenReturn(foreignLedger);
    when(obDal.get(Organization.class, "foreign-org-id")).thenReturn(foreignOrg);
    JSONObject body = buildValidBody("P", false, false);
    body.put("orgId", "foreign-org-id");

    NeoResponse response = handler.handle(buildPostContext(body));

    assertEquals(400, response.getHttpStatus());
    assertFalse(response.getBody().toString().contains("foreign-curr"));
    verify(foreignOrg, never()).getGeneralLedger();
    verify(obDal, never()).createQuery(eq(AcctSchema.class), anyString());
  }

  /** A context without a readable-organization set fails closed for a request {@code orgId}. */
  @Test
  void testMissingReadableOrgSetFailsClosed() throws Exception {
    when(obContext.getReadableOrganizations()).thenReturn(null);
    Organization customOrg = mock(Organization.class);
    when(customOrg.getClient()).thenReturn(client);
    when(obDal.get(Organization.class, "custom-org-id")).thenReturn(customOrg);
    JSONObject body = buildValidBody("P", false, false);
    body.put("orgId", "custom-org-id");

    NeoResponse response = handler.handle(buildPostContext(body));

    assertEquals(400, response.getHttpStatus());
    assertEquals("organization_not_resolved", response.getBody().getString("error"));
    verify(connection, never()).prepareStatement(anyString());
  }

  /**
   * A blank-but-not-empty {@code orgId} is not an omitted one: it is not defaulted to the session
   * organization (which would answer 200) but refused exactly like a foreign id, and the query
   * never runs.
   */
  @Test
  void testBlankOrgIdIsRefusedNotTreatedAsOmitted() throws Exception {
    mockResultSetRows(0);
    stubForeignOrg("foreign-org-id");
    String foreign = refusalWithoutId("foreign-org-id");

    String blank = refusalWithoutId("   ");

    assertEquals(foreign, blank, "a blank orgId must answer the same refusal as a foreign one");
    verify(connection, never()).prepareStatement(anyString());
  }

  /**
   * A valid, own-client, readable org id padded with spaces is not trimmed into that id: the
   * trimmed id would be accepted, the padded one is refused like a foreign id and never bound.
   */
  @Test
  void testPaddedOwnReadableOrgIdIsRefusedNotTrimmed() throws Exception {
    mockResultSetRows(0);
    Organization customOrg = mock(Organization.class);
    when(customOrg.getClient()).thenReturn(client);
    when(obDal.get(Organization.class, "custom-org-id")).thenReturn(customOrg);
    stubForeignOrg("foreign-org-id");
    String foreign = refusalWithoutId("foreign-org-id");

    String padded = refusalWithoutId(" custom-org-id ");

    assertEquals(foreign, padded, "a padded orgId must answer the same refusal as a foreign one");
    verify(connection, never()).prepareStatement(anyString());
  }

  // ---- The org check runs before every other parameter ----------------------

  /**
   * A foreign {@code orgId} with an explicit {@code currencyId} is refused before the
   * currency-symbol lookup.
   */
  @Test
  void testForeignOrgIdWithExplicitCurrencyIsRefusedBeforeTheSymbolLookup() throws Exception {
    JSONObject body = buildValidBody("P", false, false);
    body.put("currencyId", "curr-001");

    assertRefusedBeforeAnyParameterIsResolved(body);
  }

  /**
   * A foreign {@code orgId} with missing or empty dates answers {@code organization_not_resolved},
   * not the "dates required" error.
   */
  @Test
  void testForeignOrgIdWithoutDatesAnswersTheOrgRefusalNotTheDatesError() throws Exception {
    JSONObject missing = buildValidBody("P", false, false);
    missing.remove("dateFrom");
    missing.remove("dateTo");
    JSONObject empty = buildValidBody("P", false, false);
    empty.put("dateFrom", "");
    empty.put("dateTo", "");

    assertRefusedBeforeAnyParameterIsResolved(missing);
    assertRefusedBeforeAnyParameterIsResolved(empty);
  }

  /** A foreign {@code orgId} on a sales-only report is refused like any other. */
  @Test
  void testForeignOrgIdOnASalesOnlyReportIsRefused() throws Exception {
    assertRefusedBeforeAnyParameterIsResolved(buildValidBody("S", false, false));
  }

  /**
   * Posts {@code body} with a foreign {@code orgId} and asserts the {@code organization_not_resolved}
   * 400 came first: no currency (symbol or default) was resolved and no query was prepared.
   */
  private void assertRefusedBeforeAnyParameterIsResolved(JSONObject body) throws Exception {
    Organization foreignOrg = stubForeignOrg("foreign-org-id");
    body.put("orgId", "foreign-org-id");

    NeoResponse response = handler.handle(buildPostContext(body));

    assertEquals(400, response.getHttpStatus());
    assertEquals("organization_not_resolved", response.getBody().getString("error"));
    assertFalse(response.getBody().toString().contains("dateFrom and dateTo are required"));
    verify(obDal, never()).get(eq(Currency.class), anyString());
    verify(obDal, never()).createQuery(eq(AcctSchema.class), anyString());
    verify(foreignOrg, never()).getGeneralLedger();
    verify(client, never()).getCurrency();
    verify(connection, never()).prepareStatement(anyString());
  }

  /** Stubs {@code orgId} as an Organization owned by another client. */
  private Organization stubForeignOrg(String orgId) {
    Client foreignClient = mock(Client.class);
    when(foreignClient.getId()).thenReturn("foreign-client-id");
    Organization foreignOrg = mock(Organization.class);
    when(foreignOrg.getClient()).thenReturn(foreignClient);
    when(obDal.get(Organization.class, orgId)).thenReturn(foreignOrg);
    return foreignOrg;
  }

  // ---- dateType=invoice uses dateinvoiced -----------------------------------

  /**
   * Verifies that dateType other than 'acct' uses the invoice date column.
   */
  @Test
  void testDateTypeInvoiceUsesDateInvoiced() throws Exception {
    mockResultSetRows(0);
    JSONObject body = buildValidBody("P", false, false);
    body.put("dateType", "invoice");
    NeoResponse response = handler.handle(buildPostContext(body));

    assertEquals(200, response.getHttpStatus());
  }

  // ---- taxType=withholding filters correctly --------------------------------

  private static Stream<Arguments> taxTypePredicates() {
    return Stream.of(
        Arguments.of("withholding", "AND t.istaxundeductable = 'Y'",
            "t.istaxundeductable IS NULL"),
        Arguments.of("tax", "AND (t.istaxundeductable IS NULL OR t.istaxundeductable = 'N')",
            "t.istaxundeductable = 'Y'"));
  }

  /**
   * {@code taxType} filters on {@code istaxundeductable} exactly as before ETP-6618 isolated it in
   * {@code taxTypePredicate}: 'withholding' keeps the flagged taxes, anything else the rest.
   */
  @ParameterizedTest
  @MethodSource("taxTypePredicates")
  void testTaxTypeSelectsTheUndeductablePredicate(String taxType, String expected,
      String excluded) throws Exception {
    mockResultSetRows(0);
    JSONObject body = buildValidBody("P", false, false);
    body.put("taxType", taxType);
    NeoResponse response = legacyHandler().handle(buildPostContext(body));

    assertEquals(200, response.getHttpStatus());
    String sql = captureSql();
    assertTrue(sql.contains(expected), sql);
    assertFalse(sql.contains(excluded), sql);
  }

  // ---- taxId filter ---------------------------------------------------------

  /**
   * A sent {@code taxId} restricts the query to that tax with the flag off. With the flag on it is
   * not declared, so it is not read either (ETP-6618): neither the predicate nor its bind reach the
   * SQL, and the caller gets the dynamic answer as if it had not sent it.
   */
  @ParameterizedTest
  @ValueSource(booleans = { false, true })
  void testTaxIdFilter(boolean dynamic) throws Exception {
    mockResultSetRows(0);
    JSONObject body = buildValidBody("P", false, false);
    body.put("taxId", "specific-tax-id");
    TaxReportHandler subject = dynamic ? dynamicHandler() : legacyHandler();
    NeoResponse response = subject.handle(buildPostContext(body));

    assertEquals(200, response.getHttpStatus());
    String sql = captureSql();
    assertEquals(!dynamic, sql.contains("AND t.c_tax_id = ?"), sql);
    assertEquals(!dynamic, captureBinds().contains("specific-tax-id"));
  }

  // ---- bPartnerId filter with multiple IDs ----------------------------------

  /**
   * Verifies that providing a comma-separated bPartnerId is accepted.
   */
  @Test
  void testBPartnerIdFilter() throws Exception {
    mockResultSetRows(0);
    JSONObject body = buildValidBody("P", false, false);
    body.put("bPartnerId", "bp-001,bp-002,bp-003");
    NeoResponse response = handler.handle(buildPostContext(body));

    assertEquals(200, response.getHttpStatus());
  }

  // ---- bpNameType=legal covers the COALESCE branch --------------------------

  /**
   * Verifies that bpNameType=legal is accepted (it changes the SQL column).
   */
  @Test
  void testBpNameTypeLegal() throws Exception {
    mockResultSetRows(0);
    JSONObject body = buildValidBody("P", false, false);
    body.put("bpNameType", "legal");
    NeoResponse response = handler.handle(buildPostContext(body));

    assertEquals(200, response.getHttpStatus());
  }

  // ---- resolveCurrencySymbol with valid currencyId --------------------------

  /**
   * Verifies that when a currencyId is provided, resolveCurrencySymbol tries to
   * look up the currency and the symbol appears in meta.
   */
  @Test
  void testResolveCurrencySymbolWithValidId() throws Exception {
    mockResultSetRows(0);
    org.openbravo.model.common.currency.Currency currency =
        mock(org.openbravo.model.common.currency.Currency.class);
    when(currency.getSymbol()).thenReturn("EUR");
    when(obDal.get(org.openbravo.model.common.currency.Currency.class, "curr-001"))
        .thenReturn(currency);

    JSONObject body = buildValidBody("P", false, false);
    body.put("currencyId", "curr-001");
    NeoResponse response = handler.handle(buildPostContext(body));

    assertEquals(200, response.getHttpStatus());
    String symbol = response.getBody().getJSONObject("response")
        .getJSONObject("meta").getString("currencySymbol");
    assertEquals("EUR", symbol);
  }

  /**
   * Verifies that when the currency lookup returns null, the symbol is empty.
   */
  @Test
  void testResolveCurrencySymbolWithUnknownId() throws Exception {
    mockResultSetRows(0);
    when(obDal.get(org.openbravo.model.common.currency.Currency.class, "unknown-id"))
        .thenReturn(null);

    JSONObject body = buildValidBody("P", false, false);
    body.put("currencyId", "unknown-id");
    NeoResponse response = handler.handle(buildPostContext(body));

    assertEquals(200, response.getHttpStatus());
    String symbol = response.getBody().getJSONObject("response")
        .getJSONObject("meta").getString("currencySymbol");
    assertEquals("", symbol);
  }

  /**
   * Verifies that when the currency lookup throws an exception, the symbol is empty.
   */
  @Test
  void testResolveCurrencySymbolWithExceptionReturnsEmpty() throws Exception {
    mockResultSetRows(0);
    when(obDal.get(org.openbravo.model.common.currency.Currency.class, "bad-id"))
        .thenThrow(new RuntimeException("DB error"));

    JSONObject body = buildValidBody("P", false, false);
    body.put("currencyId", "bad-id");
    NeoResponse response = handler.handle(buildPostContext(body));

    assertEquals(200, response.getHttpStatus());
    String symbol = response.getBody().getJSONObject("response")
        .getJSONObject("meta").getString("currencySymbol");
    assertEquals("", symbol);
  }

  // ---- Meta structure -------------------------------------------------------

  /**
   * Verifies that the meta object contains all expected fields, in the pre-ETP-6618 order, and that
   * with the flag off an omitted {@code transactionType} defaults to B.
   */
  @Test
  void testMetaContainsAllExpectedFields() throws Exception {
    mockResultSetRows(0);
    JSONObject body = buildValidBody("B", true, true);
    body.remove("transactionType"); // flag off, an omitted transactionType still defaults to B
    NeoResponse response = handler.handle(buildPostContext(body));

    JSONObject meta = response.getBody().getJSONObject("response").getJSONObject("meta");
    // Flag off the meta keeps its pre-ETP-6618 key order.
    assertEquals(List.of("dateFrom", "dateTo", "dateType", "transactionType", "taxType",
        "currencyId", "currencySymbol", "showDetails", "groupByBp", "bpNameType"), metaKeys(meta));
    assertEquals("2025-01-01", meta.getString("dateFrom"));
    assertEquals("2025-12-31", meta.getString("dateTo"));
    assertEquals("acct", meta.getString("dateType"));
    assertEquals("B", meta.getString("transactionType"));
    assertEquals("tax", meta.getString("taxType"));
    assertTrue(meta.has("currencySymbol"));
    assertEquals(true, meta.getBoolean("showDetails"));
    assertEquals(true, meta.getBoolean("groupByBp"));
    assertEquals("commercial", meta.getString("bpNameType"));
  }

  // ---- Multiple rows summing ------------------------------------------------

  /**
   * Verifies that with 3 rows (two for same tax, one for different tax),
   * the summaryByCategory correctly aggregates amounts across multiple rows.
   */
  @Test
  void testMultipleRowsSummedInSummaryByCategory() throws Exception {
    // 3 rows: 2 for tax-001 + 1 for tax-002
    when(resultSet.next()).thenReturn(true, true, true, false);
    when(resultSet.getString("tax_id")).thenReturn("tax-001", "tax-001", "tax-002");
    when(resultSet.getString("tax_name")).thenReturn("VAT 21%", "VAT 21%", "VAT 10%");
    when(resultSet.getBigDecimal("rate")).thenReturn(
        new BigDecimal("21"), new BigDecimal("21"), new BigDecimal("10"));
    when(resultSet.getString("tax_category_id")).thenReturn("cat-001", "cat-001", "cat-001");
    when(resultSet.getString("tax_category_name")).thenReturn(
        "Standard VAT", "Standard VAT", "Standard VAT");
    when(resultSet.getString("bp_id")).thenReturn("bp-001", "bp-002", "bp-001");
    when(resultSet.getString("bp_name")).thenReturn("Acme Corp", "Beta Inc", "Acme Corp");
    when(resultSet.getString("bp_taxid")).thenReturn("B12345678", "B87654321", "B12345678");
    when(resultSet.getString("bp_country")).thenReturn("Spain", "France", "Spain");
    when(resultSet.getString("bp_region")).thenReturn("Madrid", "Paris", "Madrid");
    when(resultSet.getString("invoice_id")).thenReturn("inv-001", "inv-002", "inv-003");
    when(resultSet.getString("doc_no")).thenReturn("AP/0001", "AP/0002", "AP/0003");
    when(resultSet.getString("doc_type")).thenReturn("AP Invoice", "AP Invoice", "AP Invoice");
    when(resultSet.getString("doc_date")).thenReturn("2025-01-15", "2025-01-20", "2025-02-01");
    when(resultSet.getString("acct_date")).thenReturn("2025-01-15", "2025-01-20", "2025-02-01");
    when(resultSet.getBigDecimal("tax_base_amt")).thenReturn(
        new BigDecimal("1000.00"), new BigDecimal("500.00"), new BigDecimal("2000.00"));
    when(resultSet.getBigDecimal("tax_amt")).thenReturn(
        new BigDecimal("210.00"), new BigDecimal("50.00"), new BigDecimal("420.00"));
    when(resultSet.getBigDecimal("total_amt")).thenReturn(
        new BigDecimal("1210.00"), new BigDecimal("550.00"), new BigDecimal("2420.00"));
    when(preparedStatement.executeQuery()).thenReturn(resultSet);

    JSONObject body = buildValidBody("P", true, false);
    NeoResponse response = handler.handle(buildPostContext(body));

    assertEquals(200, response.getHttpStatus());

    JSONObject purchase = response.getBody()
        .getJSONObject("response").getJSONObject("data").getJSONObject("purchase");

    // All 3 rows are in the same category (cat-001)
    JSONArray summaryByCategory = purchase.getJSONArray("summaryByCategory");
    assertEquals(1, summaryByCategory.length(), "All rows should be in a single category");

    // Two different taxes in the taxes array
    JSONArray taxes = summaryByCategory.getJSONObject(0).getJSONArray("taxes");
    assertEquals(2, taxes.length(), "Should have 2 distinct taxes");

    // Detail should have 2 tax groups
    JSONArray detail = purchase.getJSONArray("detail");
    assertEquals(2, detail.length(), "Detail should have 2 tax groups");

    // First tax group (tax-001) should sum 2 rows
    JSONObject taxGroup001 = detail.getJSONObject(0);
    assertEquals(0, new BigDecimal("1500.00").compareTo(getBd(taxGroup001, "taxBaseAmt")),
        "taxBaseAmt for tax-001 should be 1000+500=1500");
    assertEquals(0, new BigDecimal("260.00").compareTo(getBd(taxGroup001, "taxAmt")),
        "taxAmt for tax-001 should be 210+50=260");
  }

  // ---- bpCount in summaryByRate ---------------------------------------------

  /**
   * Verifies that bpCount in summaryByRate correctly counts distinct business partners.
   */
  @Test
  void testBpCountInSummaryByRate() throws Exception {
    // 2 rows, same rate, different BPs
    when(resultSet.next()).thenReturn(true, true, false);
    when(resultSet.getString("tax_id")).thenReturn("tax-001", "tax-001");
    when(resultSet.getString("tax_name")).thenReturn("VAT 21%", "VAT 21%");
    when(resultSet.getBigDecimal("rate")).thenReturn(new BigDecimal("21"), new BigDecimal("21"));
    when(resultSet.getString("tax_category_id")).thenReturn("cat-001", "cat-001");
    when(resultSet.getString("tax_category_name")).thenReturn("Standard VAT", "Standard VAT");
    when(resultSet.getString("bp_id")).thenReturn("bp-001", "bp-002");
    when(resultSet.getString("bp_name")).thenReturn("Acme Corp", "Beta Inc");
    when(resultSet.getString("bp_taxid")).thenReturn("B12345678", "B87654321");
    when(resultSet.getString("bp_country")).thenReturn("Spain", "France");
    when(resultSet.getString("bp_region")).thenReturn("Madrid", "Paris");
    when(resultSet.getString("invoice_id")).thenReturn("inv-001", "inv-002");
    when(resultSet.getString("doc_no")).thenReturn("AP/0001", "AP/0002");
    when(resultSet.getString("doc_type")).thenReturn("AP Invoice", "AP Invoice");
    when(resultSet.getString("doc_date")).thenReturn("2025-01-15", "2025-01-20");
    when(resultSet.getString("acct_date")).thenReturn("2025-01-15", "2025-01-20");
    when(resultSet.getBigDecimal("tax_base_amt")).thenReturn(
        new BigDecimal("1000.00"), new BigDecimal("500.00"));
    when(resultSet.getBigDecimal("tax_amt")).thenReturn(
        new BigDecimal("210.00"), new BigDecimal("105.00"));
    when(resultSet.getBigDecimal("total_amt")).thenReturn(
        new BigDecimal("1210.00"), new BigDecimal("605.00"));
    when(preparedStatement.executeQuery()).thenReturn(resultSet);

    JSONObject body = buildValidBody("P", false, false);
    NeoResponse response = handler.handle(buildPostContext(body));

    JSONObject purchase = response.getBody()
        .getJSONObject("response").getJSONObject("data").getJSONObject("purchase");
    JSONArray summaryByRate = purchase.getJSONArray("summaryByRate");

    assertEquals(1, summaryByRate.length(), "Both rows have same rate, so one group");
    JSONObject rateGroup = summaryByRate.getJSONObject(0);
    assertEquals(2, rateGroup.getInt("bpCount"), "Two distinct business partners");
    assertEquals(2, rateGroup.getJSONArray("bpGroups").length(),
        "Should have 2 BP groups in summaryByRate");
  }

  // ---- Detail doc rows structure (groupByBp=false) --------------------------

  /**
   * Verifies the document-level row fields when groupByBp=false and showDetails=true.
   */
  @Test
  void testDocRowsContainAllFields() throws Exception {
    when(resultSet.next()).thenReturn(true, false);
    when(resultSet.getString("tax_id")).thenReturn("tax-001");
    when(resultSet.getString("tax_name")).thenReturn("VAT 21%");
    when(resultSet.getBigDecimal("rate")).thenReturn(new BigDecimal("21"));
    when(resultSet.getString("tax_category_id")).thenReturn("cat-001");
    when(resultSet.getString("tax_category_name")).thenReturn("Standard VAT");
    when(resultSet.getString("bp_id")).thenReturn("bp-001");
    when(resultSet.getString("bp_name")).thenReturn("Acme Corp");
    when(resultSet.getString("bp_taxid")).thenReturn("B12345678");
    when(resultSet.getString("bp_country")).thenReturn("Spain");
    when(resultSet.getString("bp_region")).thenReturn("Madrid");
    when(resultSet.getString("invoice_id")).thenReturn("inv-001");
    when(resultSet.getString("doc_no")).thenReturn("AP/0001");
    when(resultSet.getString("doc_type")).thenReturn("AP Invoice");
    when(resultSet.getString("doc_date")).thenReturn("2025-01-15");
    when(resultSet.getString("acct_date")).thenReturn("2025-01-15");
    when(resultSet.getBigDecimal("tax_base_amt")).thenReturn(new BigDecimal("1000.00"));
    when(resultSet.getBigDecimal("tax_amt")).thenReturn(new BigDecimal("210.00"));
    when(resultSet.getBigDecimal("total_amt")).thenReturn(new BigDecimal("1210.00"));
    when(preparedStatement.executeQuery()).thenReturn(resultSet);

    JSONObject body = buildValidBody("P", true, false);
    NeoResponse response = handler.handle(buildPostContext(body));

    JSONObject purchase = response.getBody()
        .getJSONObject("response").getJSONObject("data").getJSONObject("purchase");
    JSONArray detail = purchase.getJSONArray("detail");
    JSONObject taxGroup = detail.getJSONObject(0);
    JSONArray docs = taxGroup.getJSONArray("docs");
    assertEquals(1, docs.length());

    JSONObject doc = docs.getJSONObject(0);
    assertEquals("inv-001", doc.getString("invoiceId"));
    assertEquals("AP/0001", doc.getString("docNo"));
    assertEquals("AP Invoice", doc.getString("docType"));
    assertEquals("2025-01-15", doc.getString("docDate"));
    assertEquals("2025-01-15", doc.getString("acctDate"));
    assertEquals("Acme Corp", doc.getString("bPartner"));
    assertEquals("Spain", doc.getString("bpCountry"));
    assertEquals("Madrid", doc.getString("bpRegion"));
    assertEquals(0, new BigDecimal("1000.00").compareTo(getBd(doc, "taxBaseAmt")));
    assertEquals(0, new BigDecimal("210.00").compareTo(getBd(doc, "taxAmt")));
    assertEquals(0, new BigDecimal("1210.00").compareTo(getBd(doc, "totalAmt")));
  }

  // ---- Currency conversion (ETP-4899) ---------------------------------------

  /**
   * ETP-4899 / ETP-6618: with a currencyId in the filter, every amount column is converted, and
   * NOT rounded per line: the SQL multiplies by the invoice-specific rate, falling back to
   * C_CURRENCY_RATE, so the aggregates can be rounded once in Java. The conversion keeps the
   * shortcuts of the old C_CURRENCY_CONVERT_RATE call: a zero or NULL amount, or an invoice
   * already in the target currency, is returned untouched and looks up no rate (so none can be
   * missing for it). The target currency and the client are bound once, in the cv derived table.
   */
  @Test
  void testCurrencyIdConvertsAllThreeAmountColumnsWithoutRounding() throws Exception {
    mockResultSetRows(0);
    JSONObject body = buildValidBody("P", false, false);
    body.put("currencyId", "curr-001");

    assertEquals(200, handler.handle(buildPostContext(body)).getHttpStatus());

    String sql = captureSql();
    for (String col : new String[] { "it.taxbaseamt", "it.taxamt", "i.grandtotal" }) {
      assertTrue(sql.contains("CASE WHEN COALESCE(" + col + ", 0) = 0 OR i.c_currency_id = cv.cur_to "
              + "THEN " + col + " ELSE " + col + " * COALESCE(crd.rate, "
              + "C_CURRENCY_RATE(i.c_currency_id, cv.cur_to, i.dateacct, NULL, cv.client_id, '0')) END"),
          col + " must be converted exactly, preferring the invoice-specific rate: " + sql);
    }
    assertEquals(CONVERTED_AMOUNT_COLUMNS, countOccurrences(sql, "C_CURRENCY_RATE("),
        "exactly three amount columns are converted");
    assertFalse(sql.contains("C_CURRENCY_CONVERT_RATE"), "the per-line rounding function is gone");
    assertFalse(sql.toUpperCase().contains("ROUND("), "nothing is rounded in SQL");
    assertEquals(1, countOccurrences(sql, "CROSS JOIN (SELECT CAST(? AS VARCHAR) AS cur_to, "
            + "CAST(? AS VARCHAR) AS client_id) cv"),
        "the target currency and the client are bound once, by one cv join");
  }

  /**
   * Regression for ETP-4899: the invoice-specific rate join must be present and constrained
   * to the exact currency pair, so it can never fan out and duplicate an invoice.
   */
  @Test
  void testCurrencyIdAddsConversionRateDocumentJoin() throws Exception {
    mockResultSetRows(0);
    JSONObject body = buildValidBody("P", false, false);
    body.put("currencyId", "curr-001");

    assertEquals(200, handler.handle(buildPostContext(body)).getHttpStatus());

    String sql = captureSql();
    assertTrue(sql.contains("LEFT JOIN c_conversion_rate_document crd"),
        "the invoice-specific rate join must be present");
    assertTrue(sql.contains("crd.c_invoice_id      = i.c_invoice_id"),
        "join must be scoped to the invoice");
    assertTrue(sql.contains("crd.c_currency_id     = i.c_currency_id"),
        "join must be scoped to the source currency");
    assertTrue(sql.contains("crd.c_currency_id_to  = cv.cur_to"),
        "join must be scoped to the target currency");
    assertTrue(sql.contains("crd.isactive          = 'Y'"),
        "join must ignore inactive rates");
  }

  /**
   * Regression for ETP-4899, narrowed by the currency-default fix: raw columns are only
   * emitted when there is truly no currency to fall back to — i.e. the client itself has none
   * (only the System client). C_CURRENCY_CONVERT_RATE returns NULL when the target currency
   * is NULL, so converting unconditionally would blank out every amount in the report.
   */
  @Test
  void testWithoutCurrencyIdRawAmountColumnsAreUsedWhenClientHasNoCurrency() throws Exception {
    when(client.getCurrency()).thenReturn(null);
    mockResultSetRows(0);
    JSONObject body = buildValidBody("P", false, false);

    assertEquals(200, handler.handle(buildPostContext(body)).getHttpStatus());

    String sql = captureSql();
    assertFalse(sql.contains("C_CURRENCY_RATE"),
        "no conversion without a target currency");
    assertFalse(sql.contains("AS cur_to"), "no cv join without a target currency");
    assertFalse(sql.contains("c_conversion_rate_document"),
        "no rate join without a target currency");
    assertTrue(sql.contains("it.taxbaseamt    AS tax_base_amt"), "raw tax base column");
    assertTrue(sql.contains("it.taxamt    AS tax_amt"), "raw tax amount column");
    assertTrue(sql.contains("i.grandtotal    AS total_amt"), "raw total column");
  }

  /**
   * Same guard as above, for an explicitly empty currencyId (what the frontend sends when
   * the currency filter is cleared) — still falls back to the client's currency, and here too
   * only stays raw because the client itself has none.
   */
  @Test
  void testEmptyCurrencyIdRawAmountColumnsAreUsedWhenClientHasNoCurrency() throws Exception {
    when(client.getCurrency()).thenReturn(null);
    mockResultSetRows(0);
    JSONObject body = buildValidBody("P", false, false);
    body.put("currencyId", "");

    assertEquals(200, handler.handle(buildPostContext(body)).getHttpStatus());

    String sql = captureSql();
    assertFalse(sql.contains("C_CURRENCY_RATE"),
        "an empty currencyId must behave like no currency at all");
    assertFalse(sql.contains("AS cur_to"), "an empty currencyId must not add the cv join");
    assertFalse(sql.contains("c_conversion_rate_document"),
        "an empty currencyId must not add the rate join");
  }

  // ---- Currency default fallback to the client's own currency --------------

  /**
   * Regression for the currencyId-fallback fix: when the caller omits currencyId entirely
   * (the MCP case — the SPA always sends one), the report must NOT sum amounts raw across
   * mismatched document currencies; it must fall back to converting to the client's own
   * currency ({@code AD_Client.C_Currency_ID}), same as {@link #resolveDefaultCurrencyId}
   * documents. This exercises that fallback's second step — the org GL/accounting-schema
   * lookup ({@link #resolveOrgAcctSchemaCurrency}) resolves nothing here (neither
   * {@code obDal.get(Organization.class, ...)} nor {@code obDal.createQuery(...)} is stubbed, so
   * both default to {@code null}), so resolution falls through to the client. The org-currency-
   * wins case is covered separately below.
   */
  @Test
  void testWithoutCurrencyIdFallsBackToClientCurrency() throws Exception {
    org.openbravo.model.common.currency.Currency clientCurrency =
        mock(org.openbravo.model.common.currency.Currency.class);
    when(clientCurrency.getId()).thenReturn("client-curr");
    when(client.getCurrency()).thenReturn(clientCurrency);
    mockResultSetRows(0);
    JSONObject body = buildValidBody("P", false, false);

    NeoResponse response = handler.handle(buildPostContext(body));
    assertEquals(200, response.getHttpStatus());

    String sql = captureSql();
    assertEquals(CONVERTED_AMOUNT_COLUMNS, countOccurrences(sql, "C_CURRENCY_RATE("),
        "amounts must be converted to the client's default currency");
    assertTrue(sql.contains("LEFT JOIN c_conversion_rate_document crd"),
        "the invoice-specific rate join must be present");

    List<Object> binds = captureBinds();
    assertEquals("client-curr", binds.get(0), "target currency bound is the client's own");

    String metaCurrencyId = response.getBody().getJSONObject("response")
        .getJSONObject("meta").getString("currencyId");
    assertEquals("client-curr", metaCurrencyId,
        "meta.currencyId must report the currency actually converted to");
  }

  /**
   * Same fallback, for an explicitly empty currencyId (what the frontend sends when the
   * currency filter is cleared) — must also resolve to the client's currency, not stay raw.
   */
  @Test
  void testEmptyCurrencyIdFallsBackToClientCurrency() throws Exception {
    org.openbravo.model.common.currency.Currency clientCurrency =
        mock(org.openbravo.model.common.currency.Currency.class);
    when(clientCurrency.getId()).thenReturn("client-curr");
    when(client.getCurrency()).thenReturn(clientCurrency);
    mockResultSetRows(0);
    JSONObject body = buildValidBody("P", false, false);
    body.put("currencyId", "");

    NeoResponse response = handler.handle(buildPostContext(body));
    assertEquals(200, response.getHttpStatus());

    String sql = captureSql();
    assertEquals(CONVERTED_AMOUNT_COLUMNS, countOccurrences(sql, "C_CURRENCY_RATE("),
        "amounts must be converted to the client's default currency");

    List<Object> binds = captureBinds();
    assertEquals("client-curr", binds.get(0), "target currency bound is the client's own");

    String metaCurrencyId = response.getBody().getJSONObject("response")
        .getJSONObject("meta").getString("currencyId");
    assertEquals("client-curr", metaCurrencyId);
  }

  /**
   * An explicit currencyId in the body must win over the client's own currency — the caller's
   * choice is never silently overridden by the default.
   */
  @Test
  void testExplicitCurrencyIdWinsOverClientCurrency() throws Exception {
    org.openbravo.model.common.currency.Currency clientCurrency =
        mock(org.openbravo.model.common.currency.Currency.class);
    when(clientCurrency.getId()).thenReturn("client-curr");
    when(client.getCurrency()).thenReturn(clientCurrency);
    mockResultSetRows(0);
    JSONObject body = buildValidBody("P", false, false);
    body.put("currencyId", "curr-001");

    NeoResponse response = handler.handle(buildPostContext(body));
    assertEquals(200, response.getHttpStatus());

    List<Object> binds = captureBinds();
    assertEquals("curr-001", binds.get(0),
        "the explicit currencyId must be bound, not the client's own");

    String metaCurrencyId = response.getBody().getJSONObject("response")
        .getJSONObject("meta").getString("currencyId");
    assertEquals("curr-001", metaCurrencyId);
  }

  // ---- Currency default: organization's general-ledger currency (ETP-5483 follow-up) --------

  /**
   * The report is org-scoped (p.orgId), so the default currency must follow the organization's
   * own accounting-schema currency (via its general-ledger FK — same precedence as
   * {@code AgingReportHandler#resolveAcctSchemaForOrg}, ETP-4918), not just the client's base
   * currency: a multi-org tenant can have an org whose GL is booked in a different currency
   * than {@code AD_Client.C_Currency_ID}.
   */
  @Test
  void testOrgGeneralLedgerCurrencyWinsOverClientCurrency() throws Exception {
    Currency clientCurrency = mock(Currency.class);
    when(clientCurrency.getId()).thenReturn("client-curr");
    when(client.getCurrency()).thenReturn(clientCurrency);

    Organization targetOrg = mock(Organization.class);
    when(targetOrg.getClient()).thenReturn(client);
    when(obDal.get(Organization.class, "test-org-id")).thenReturn(targetOrg);
    AcctSchema ledger = mock(AcctSchema.class);
    Currency orgCurrency = mock(Currency.class);
    when(orgCurrency.getId()).thenReturn("org-gl-curr");
    when(ledger.getCurrency()).thenReturn(orgCurrency);
    when(targetOrg.getGeneralLedger()).thenReturn(ledger);

    mockResultSetRows(0);
    JSONObject body = buildValidBody("P", false, false);

    NeoResponse response = handler.handle(buildPostContext(body));
    assertEquals(200, response.getHttpStatus());

    List<Object> binds = captureBinds();
    assertEquals("org-gl-curr", binds.get(0),
        "target currency bound must be the org's general-ledger currency, not the client's");

    String metaCurrencyId = response.getBody().getJSONObject("response")
        .getJSONObject("meta").getString("currencyId");
    assertEquals("org-gl-curr", metaCurrencyId);
  }

  /**
   * When the org's FK ({@code getGeneralLedger()}) carries no currency, resolution falls back
   * to the {@code OrganizationAcctSchema} link table — same fallback as
   * {@code AgingReportHandler#resolveAcctSchemaForOrg} — before ever reaching the client.
   */
  @Test
  void testOrgAcctSchemaLinkTableWinsOverClientCurrencyWhenLedgerFkHasNone() throws Exception {
    Currency clientCurrency = mock(Currency.class);
    when(clientCurrency.getId()).thenReturn("client-curr");
    when(client.getCurrency()).thenReturn(clientCurrency);

    Organization targetOrg = mock(Organization.class);
    when(targetOrg.getClient()).thenReturn(client);
    when(obDal.get(Organization.class, "test-org-id")).thenReturn(targetOrg);
    when(targetOrg.getGeneralLedger()).thenReturn(null);

    @SuppressWarnings("unchecked")
    OBQuery<AcctSchema> schemaQuery = mock(OBQuery.class);
    when(obDal.createQuery(eq(AcctSchema.class), anyString())).thenReturn(schemaQuery);
    when(schemaQuery.setNamedParameter(anyString(), anyString())).thenReturn(schemaQuery);
    when(schemaQuery.setMaxResult(1)).thenReturn(schemaQuery);
    AcctSchema linkedSchema = mock(AcctSchema.class);
    Currency orgCurrency = mock(Currency.class);
    when(orgCurrency.getId()).thenReturn("org-schema-curr");
    when(linkedSchema.getCurrency()).thenReturn(orgCurrency);
    when(schemaQuery.uniqueResult()).thenReturn(linkedSchema);

    mockResultSetRows(0);
    JSONObject body = buildValidBody("P", false, false);

    NeoResponse response = handler.handle(buildPostContext(body));
    assertEquals(200, response.getHttpStatus());

    List<Object> binds = captureBinds();
    assertEquals("org-schema-curr", binds.get(0),
        "target currency bound must be the OrganizationAcctSchema-linked currency");

    // ETP-5794: OBQuery hands a bare `this` to PostgreSQL untranslated, which aborted the
    // transaction and turned the report into a 500. The root must carry an explicit alias.
    ArgumentCaptor<String> hql = ArgumentCaptor.forClass(String.class);
    verify(obDal).createQuery(eq(AcctSchema.class), hql.capture());
    assertTrue(hql.getValue().startsWith("as s where "), hql.getValue());
    assertTrue(hql.getValue().contains("oas.accountingSchema = s "), hql.getValue());
    assertTrue(hql.getValue().endsWith("and s.active = true order by s.id"), hql.getValue());
    assertFalse(hql.getValue().matches("(?s).*\\bthis\\b.*"), hql.getValue());
  }

  /**
   * When the org has neither a general-ledger FK nor an active {@code OrganizationAcctSchema}
   * link — the org resolves, but nothing usable comes back — the default must still fall back
   * to the client's currency rather than raising or leaving amounts unconverted.
   */
  @Test
  void testOrgWithoutGlOrSchemaFallsBackToClientCurrency() throws Exception {
    Currency clientCurrency = mock(Currency.class);
    when(clientCurrency.getId()).thenReturn("client-curr");
    when(client.getCurrency()).thenReturn(clientCurrency);

    Organization targetOrg = mock(Organization.class);
    when(targetOrg.getClient()).thenReturn(client);
    when(obDal.get(Organization.class, "test-org-id")).thenReturn(targetOrg);
    when(targetOrg.getGeneralLedger()).thenReturn(null);

    @SuppressWarnings("unchecked")
    OBQuery<AcctSchema> schemaQuery = mock(OBQuery.class);
    when(obDal.createQuery(eq(AcctSchema.class), anyString())).thenReturn(schemaQuery);
    when(schemaQuery.setNamedParameter(anyString(), anyString())).thenReturn(schemaQuery);
    when(schemaQuery.setMaxResult(1)).thenReturn(schemaQuery);
    when(schemaQuery.uniqueResult()).thenReturn(null);

    mockResultSetRows(0);
    JSONObject body = buildValidBody("P", false, false);

    NeoResponse response = handler.handle(buildPostContext(body));
    assertEquals(200, response.getHttpStatus());

    List<Object> binds = captureBinds();
    assertEquals("client-curr", binds.get(0),
        "no org GL/schema currency resolved, must fall back to the client's currency");
  }

  /**
   * Neither the org nor the client has a currency (only the System client, in practice): the
   * report must stay raw, exactly like the client-only case already covered by
   * {@link #testWithoutCurrencyIdRawAmountColumnsAreUsedWhenClientHasNoCurrency}.
   */
  @Test
  void testNeitherOrgNorClientCurrencyLeavesAmountsRaw() throws Exception {
    when(client.getCurrency()).thenReturn(null);
    // obDal.get(Organization.class, "test-org-id") is left unstubbed -> null -> org resolution
    // finds nothing, matching resolveOrgAcctSchemaCurrency's own null-safety.
    mockResultSetRows(0);
    JSONObject body = buildValidBody("P", false, false);

    NeoResponse response = handler.handle(buildPostContext(body));
    assertEquals(200, response.getHttpStatus());

    String sql = captureSql();
    assertFalse(sql.contains("C_CURRENCY_RATE"),
        "no conversion when neither the org nor the client has a currency");
  }

  /**
   * An explicit currencyId in the body must win over BOTH the org's general-ledger currency and
   * the client's — the caller's choice is never silently overridden by either default.
   */
  @Test
  void testExplicitCurrencyIdWinsOverOrgGeneralLedgerCurrency() throws Exception {
    Organization targetOrg = mock(Organization.class);
    when(targetOrg.getClient()).thenReturn(client);
    when(obDal.get(Organization.class, "test-org-id")).thenReturn(targetOrg);
    AcctSchema ledger = mock(AcctSchema.class);
    Currency orgCurrency = mock(Currency.class);
    when(orgCurrency.getId()).thenReturn("org-gl-curr");
    when(ledger.getCurrency()).thenReturn(orgCurrency);
    when(targetOrg.getGeneralLedger()).thenReturn(ledger);

    mockResultSetRows(0);
    JSONObject body = buildValidBody("P", false, false);
    body.put("currencyId", "curr-001");

    NeoResponse response = handler.handle(buildPostContext(body));
    assertEquals(200, response.getHttpStatus());

    List<Object> binds = captureBinds();
    assertEquals("curr-001", binds.get(0),
        "the explicit currencyId must be bound, not the org's general-ledger currency");
  }

  /**
   * Regression for ETP-4899, re-pinned by ETP-6618: placeholders are positional, and the conversion
   * ones live in the FROM clause (the cv derived table), before the WHERE. Binding them in any
   * other order silently shifts every filter value into the wrong slot. The target currency and
   * the client are bound ONCE (not per converted column any more).
   */
  @Test
  void testConversionBindsComeBeforeWhereBinds() throws Exception {
    mockResultSetRows(0);
    JSONObject body = buildValidBody("P", false, false);
    body.put("currencyId", "curr-001");

    assertEquals(200, handler.handle(buildPostContext(body)).getHttpStatus());

    List<Object> binds = captureBinds();
    assertEquals(9, binds.size(),
        "cv (currency + client) + 2 language binds (ETP-5013) + 5 WHERE binds");

    // cv derived table: target currency, then client, once.
    assertEquals("curr-001", binds.get(0));
    assertEquals("test-client-id", binds.get(1));
    // ETP-5013: c_country_trl and ad_ref_list_trl language binds, right after the
    // conversion params and before the WHERE ones.
    assertEquals("en_US", binds.get(2), "c_country_trl language");
    assertEquals("en_US", binds.get(3), "ad_ref_list_trl language");
    // WHERE, unchanged.
    assertEquals("N", binds.get(4), "isSOTrx for the purchase query");
    assertEquals("test-client-id", binds.get(5));
    assertEquals("test-org-id", binds.get(6));
    assertEquals("2025-01-01", binds.get(7));
    assertEquals("2025-12-31", binds.get(8));
  }

  /**
   * Without a currency the bind list must stay exactly as it was before the fix.
   */
  @Test
  void testWithoutCurrencyIdOnlyWhereBindsArePresent() throws Exception {
    mockResultSetRows(0);
    JSONObject body = buildValidBody("S", false, false);

    assertEquals(200, handler.handle(buildPostContext(body)).getHttpStatus());

    List<Object> binds = captureBinds();
    assertEquals(7, binds.size(), "2 language binds (ETP-5013) + the WHERE binds");
    assertEquals("en_US", binds.get(0), "c_country_trl language");
    assertEquals("en_US", binds.get(1), "ad_ref_list_trl language");
    assertEquals("Y", binds.get(2), "isSOTrx for the sales query");
    assertEquals("test-client-id", binds.get(3));
    assertEquals("test-org-id", binds.get(4));
    assertEquals("2025-01-01", binds.get(5));
    assertEquals("2025-12-31", binds.get(6));
  }

  /**
   * The number of positional placeholders in the SQL must match the number of bound values,
   * with the currency conversion active. A mismatch is an immediate SQLException in
   * production but is invisible to a mocked PreparedStatement.
   */
  @Test
  void testPlaceholderCountMatchesBindCountWithCurrency() throws Exception {
    mockResultSetRows(0);
    JSONObject body = buildValidBody("P", false, false);
    body.put("currencyId", "curr-001");
    body.put("taxId", "specific-tax-id");
    body.put("bPartnerId", "bp-001,bp-002");

    assertEquals(200, handler.handle(buildPostContext(body)).getHttpStatus());

    assertEquals(countOccurrences(captureSql(), "?"), captureBinds().size(),
        "every placeholder must have exactly one bound value");
  }

  /**
   * Same invariant with no currency selected.
   */
  @Test
  void testPlaceholderCountMatchesBindCountWithoutCurrency() throws Exception {
    mockResultSetRows(0);
    JSONObject body = buildValidBody("P", false, false);
    body.put("taxId", "specific-tax-id");
    body.put("bPartnerId", "bp-001,bp-002");

    assertEquals(200, handler.handle(buildPostContext(body)).getHttpStatus());

    assertEquals(countOccurrences(captureSql(), "?"), captureBinds().size(),
        "every placeholder must have exactly one bound value");
  }

  // ---- Rounding once per aggregate (ETP-6618) ---------------------------------

  /**
   * Two lines of one 21 % tax converted to the report currency (19.5555 and 33.6061, exact): the
   * group total is the sum of the exact amounts rounded ONCE (53.1616 -> 53.16), while each detail
   * row is shown rounded on its own (19.56 and 33.61), so rows and total may differ by a cent by
   * design. The target currency's precision drives it (0, 2 and 3 decimals), and with no target
   * currency nothing is rounded at all.
   */
  @ParameterizedTest
  @MethodSource("roundingCases")
  void testGroupTotalIsRoundedOnceWhileRowsShowRoundedAmounts(String currencyId, Long precision,
      String row1, String row2, String total) throws Exception {
    mockResultSetRows(2);
    when(resultSet.getString("tax_id")).thenReturn("tax-001", "tax-001");
    when(resultSet.getBigDecimal("tax_amt")).thenReturn(new BigDecimal("19.5555"),
        new BigDecimal("33.6061"));
    JSONObject body = buildValidBody("P", true, false);
    if (currencyId != null) {
      Currency target = mock(Currency.class);
      when(target.getStandardPrecision()).thenReturn(precision);
      when(target.getSymbol()).thenReturn("$");
      when(obDal.get(Currency.class, currencyId)).thenReturn(target);
      body.put("currencyId", currencyId);
    }

    NeoResponse response = handler.handle(buildPostContext(body));

    assertEquals(200, response.getHttpStatus());
    JSONObject group = response.getBody().getJSONObject("response").getJSONObject("data")
        .getJSONObject("purchase").getJSONArray("detail").getJSONObject(0);
    JSONArray docs = group.getJSONArray("docs");
    assertEquals(2, docs.length());
    assertEquals(row1, getBd(docs.getJSONObject(0), "taxAmt").toPlainString());
    assertEquals(row2, getBd(docs.getJSONObject(1), "taxAmt").toPlainString());
    assertEquals(total, getBd(group, "taxAmt").toPlainString());
  }

  private static Stream<Arguments> roundingCases() {
    return Stream.of(
        Arguments.of("curr-2dp", 2L, "19.56", "33.61", "53.16"),
        Arguments.of("curr-0dp", 0L, "20", "34", "53"),
        Arguments.of("curr-3dp", 3L, "19.556", "33.606", "53.162"),
        Arguments.of(null, null, "19.5555", "33.6061", "53.1616"));
  }

  /**
   * The rounding helper behind every row and total: HALF_UP (away from zero, so a negative
   * rectificative rounds symmetrically), applied only to an amount with MORE decimals than the
   * currency's — an amount already in that currency keeps its exact stored scale — and a no-currency
   * report ({@link TaxReportHandler.TaxRow#NO_ROUNDING}) is left untouched.
   */
  @ParameterizedTest
  @CsvSource({
      "19.5555, 2, 19.56",
      "2.345, 2, 2.35",
      "-2.345, 2, -2.35",
      "0.5, 0, 1",
      "1210.00, 2, 1210.00",
      "1.5, 2, 1.5",
      "5, 2, 5",
      "19.5555, 2147483647, 19.5555"
  })
  void testRoundOnceRoundsHalfUpOnlyBeyondTheCurrencyPrecision(String amount, int scale,
      String expected) {
    assertEquals(expected,
        TaxReportHandler.TaxRow.roundOnce(new BigDecimal(amount), scale).toPlainString());
  }

  /**
   * The dynamic view rounds like the classic sections: side and group totals and the tax KPI are
   * the exact sum rounded once (19.5555 + 33.6061 -> 53.16; bases 100.0001 + 200.0002 -> 300.00),
   * and each invoice line is shown rounded on its own.
   */
  @Test
  void testViewTotalsAreRoundedOnceAndInvoiceLinesShowRoundedAmounts() throws Exception {
    List<TaxReportHandler.TaxRow> rows = List.of(
        viewRow("inv-1", "A-1", "100.0001", "19.5555"),
        viewRow("inv-2", "B-2", "200.0002", "33.6061"));
    TaxReportView.Options options = TaxReportView.Options.parse(new JSONObject(), "acct", "P");

    JSONObject view = TaxReportView.build(rows, null, options, (sales, rectificative) -> "Factura");

    JSONObject side = view.getJSONArray("sides").getJSONObject(0);
    assertEquals("53.16", getBd(side, "taxAmt").toPlainString());
    assertEquals("300.00", getBd(side, "taxBaseAmt").toPlainString());
    JSONObject group = side.getJSONArray("groups").getJSONObject(0);
    assertEquals("53.16", getBd(group, "taxAmt").toPlainString());
    JSONArray invoices = group.getJSONArray("invoices");
    assertEquals("19.56", getBd(invoices.getJSONObject(0), "taxAmt").toPlainString());
    assertEquals("33.61", getBd(invoices.getJSONObject(1), "taxAmt").toPlainString());
    JSONArray kpis = view.getJSONArray("kpis");
    JSONObject inputTax = null;
    for (int i = 0; i < kpis.length(); i++) {
      if (TaxReportView.KPI_INPUT_TAX.equals(kpis.getJSONObject(i).getString("id"))) {
        inputTax = kpis.getJSONObject(i);
      }
    }
    assertNotNull(inputTax);
    assertEquals("53.16", getBd(inputTax, "value").toPlainString());
  }

  /**
   * Sorting invoice lines by amount orders by the amount AS SHOWN: bases 10.0049 and 10.0041 both
   * read 10.00, so they tie and fall to the document number (A-1 first), instead of the exact
   * values putting B-2 first and making the list look unsorted.
   */
  @Test
  void testViewSortByAmountOrdersByTheRoundedBase() throws Exception {
    List<TaxReportHandler.TaxRow> rows = new ArrayList<>(List.of(
        viewRow("inv-2", "B-2", "10.0041", "1"), viewRow("inv-1", "A-1", "10.0049", "1")));
    TaxReportView.Options options =
        TaxReportView.Options.parse(new JSONObject().put("sort", "amount"), "acct", "P");

    rows.sort(TaxReportView.invoiceOrder(options));

    assertEquals("A-1", rows.get(0).docNo);
    assertEquals("B-2", rows.get(1).docNo);
  }

  /** A side with no row totals an exact zero: no 0.00 is invented for it. */
  @Test
  void testViewKpiOfAnEmptySideIsAPlainZero() throws Exception {
    JSONArray kpis = TaxReportView.buildKpis(List.of(), List.of(), "S");

    assertEquals(BigDecimal.ZERO, kpis.getJSONObject(0).get("value"));
  }

  private static TaxReportHandler.TaxRow viewRow(String invoiceId, String docNo, String base,
      String tax) {
    TaxReportHandler.TaxRow row = new TaxReportHandler.TaxRow();
    row.taxId = "tax-001";
    row.taxName = "VAT 21%";
    row.rate = new BigDecimal("21");
    row.bPartnerId = "bp-001";
    row.bPartner = "Acme Corp";
    row.invoiceId = invoiceId;
    row.docNo = docNo;
    row.taxBaseAmt = new BigDecimal(base);
    row.taxAmt = new BigDecimal(tax);
    row.totalAmt = new BigDecimal(base).add(new BigDecimal(tax));
    row.scale = 2;
    return row;
  }

  // ---- Private helpers -------------------------------------------------------

  /** Amount columns the handler converts: tax base, tax amount, document total. */
  private static final int CONVERTED_AMOUNT_COLUMNS = 3;

  /**
   * Captures the single SQL statement prepared during the request.
   */
  private String captureSql() throws SQLException {
    ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
    verify(connection).prepareStatement(sqlCaptor.capture());
    return sqlCaptor.getValue();
  }

  /**
   * Captures the positional values bound to the prepared statement, in bind order.
   */
  private List<Object> captureBinds() throws SQLException {
    ArgumentCaptor<Object> valueCaptor = ArgumentCaptor.forClass(Object.class);
    verify(preparedStatement, atLeastOnce()).setObject(anyInt(), valueCaptor.capture());
    return valueCaptor.getAllValues();
  }

  /** The keys of a Jettison object in insertion order (it is backed by a LinkedHashMap). */
  private static List<String> metaKeys(JSONObject meta) {
    List<String> keys = new ArrayList<>();
    Iterator<?> it = meta.keys();
    while (it.hasNext()) {
      keys.add(it.next().toString());
    }
    return keys;
  }

  private static int countOccurrences(String haystack, String needle) {
    int count = 0;
    int idx = haystack.indexOf(needle);
    while (idx >= 0) {
      count++;
      idx = haystack.indexOf(needle, idx + needle.length());
    }
    return count;
  }

  /**
   * Extracts a BigDecimal from a Jettison JSONObject (which lacks getBigDecimal).
   */
  private static BigDecimal getBd(JSONObject obj, String key) throws Exception {
    Object val = obj.get(key);
    if (val instanceof BigDecimal) {
      return (BigDecimal) val;
    }
    return new BigDecimal(val.toString());
  }
}
