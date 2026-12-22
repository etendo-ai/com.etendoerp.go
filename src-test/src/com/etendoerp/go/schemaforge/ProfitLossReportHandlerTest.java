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
 * All portions are Copyright © 2021–2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */
package com.etendoerp.go.schemaforge;

import static org.mockito.Mockito.when;
import static com.etendoerp.go.schemaforge.AbstractAccountTreeReportHandlerTest.rawNode;
import static com.etendoerp.go.schemaforge.AbstractAccountTreeReportHandlerTest.amountOf;
import static com.etendoerp.go.schemaforge.AbstractAccountTreeReportHandlerTest.describeFailure;
import static com.etendoerp.go.schemaforge.AbstractAccountTreeReportHandlerTest.stubHappyPathObContextAndDal;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;

import java.util.Collections;
import java.util.List;

import javax.inject.Named;

import org.codehaus.jettison.json.JSONObject;
import org.hibernate.query.NativeQuery;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;

import com.etendoerp.go.schemaforge.util.NeoAccessHelper;
import com.etendoerp.go.schemaforge.util.NeoReportParam;

/**
 * Unit tests for {@link ProfitLossReportHandler} (ETP-5483 slice 5) — the MCP report tool
 * {@code generate_profit_loss}, a faithful Java port of {@code
 * artifacts/profit-loss/report-contract.json}'s {@code sql.query}/{@code sql.operandsQuery} plus
 * {@link AccountReportTree} (reused UNCHANGED from {@link BalanceSheetReportHandler}; its own
 * roll-up/formula rules are covered by {@code AccountReportTreeTest}, not here). What it inherits
 * from {@link AbstractAccountTreeReportHandler} is covered by
 * {@code AbstractAccountTreeReportHandlerTest}.
 *
 * @covers com.etendoerp.go.schemaforge.ProfitLossReportHandler
 * @covers com.etendoerp.go.schemaforge.AccountTreeBreakdown
 */
class ProfitLossReportHandlerTest {

  private final ProfitLossReportHandler handler = new ProfitLossReportHandler();

  private static NeoContext context(String method, JSONObject body) {
    return NeoContext.builder().specName("report").entityName("report").httpMethod(method)
        .requestBody(body).build();
  }

  // -------------------------------------------------------------------------
  // @Named qualifier
  // -------------------------------------------------------------------------

  @Test
  @DisplayName("carries its own @Named qualifier")
  void carriesOwnNamedQualifier() {
    Named named = ProfitLossReportHandler.class.getAnnotation(Named.class);
    assertNotNull(named);
    assertEquals("profitLossReportHandler", named.value());
  }

  // -------------------------------------------------------------------------
  // reportParameters
  // -------------------------------------------------------------------------

  @Test
  @DisplayName("declares no required parameter: yearId may be replaced by dateFrom + dateTo")
  void reportParametersDeclareNothingRequired() {
    List<NeoReportParam> params = handler.reportParameters().orElseThrow();

    assertEquals(0, params.stream().filter(NeoReportParam::isRequired).count(),
        "yearId is conditionally required (no dateFrom + dateTo) and referenceYearId too "
            + "(compareTo), which the schema cannot express");
  }

  @Test
  @DisplayName("declares breakdown as a closed none/month/quarter set")
  void reportParametersDeclareBreakdownEnum() {
    NeoReportParam breakdown = handler.reportParameters().orElseThrow().stream()
        .filter(p -> "breakdown".equals(p.getName())).findFirst().orElseThrow();

    assertEquals(List.of("none", "month", "quarter"), breakdown.getAllowedValues());
  }

  /**
   * Unlike {@link BalanceSheetReportHandler}, dateFrom/fromReferenceDate DO have effect here —
   * P&L is a period-activity report, not a cumulative snapshot. The descriptions must NOT contain
   * the "NO EFFECT" disclaimer Balance Sheet's own descriptor carries for the same two params.
   */
  @Test
  @DisplayName("documents dateFrom and fromReferenceDate as having a real effect, unlike balance sheet")
  void reportParametersDocumentsDateFromHasEffect() {
    List<NeoReportParam> params = handler.reportParameters().orElseThrow();

    NeoReportParam dateFrom = params.stream().filter(p -> "dateFrom".equals(p.getName()))
        .findFirst().orElseThrow();
    NeoReportParam fromReferenceDate = params.stream()
        .filter(p -> "fromReferenceDate".equals(p.getName())).findFirst().orElseThrow();

    assertFalse(dateFrom.getDescription().contains("NO EFFECT"));
    assertFalse(fromReferenceDate.getDescription().contains("NO EFFECT"));
  }

  // -------------------------------------------------------------------------
  // GET — describe
  // -------------------------------------------------------------------------

  @Test
  @DisplayName("GET with the grant returns the descriptor")
  void getWithGrantReturnsDescriptor() throws Exception {
    try (MockedStatic<NeoAccessHelper> accessMock = mockStatic(NeoAccessHelper.class)) {
      accessMock.when(() -> NeoAccessHelper.hasWindowAccess(anyString())).thenReturn(true);

      NeoResponse response = handler.handle(context("GET", null));

      assertEquals(200, response.getHttpStatus());
      assertEquals("Profit & Loss", response.getBody().getString("name"));
      assertTrue(response.getBody().getJSONArray("parameters").length() > 0);
    }
  }

  // -------------------------------------------------------------------------
  // Validation — 400s, all reachable without touching the DB (pure input checks first)
  // -------------------------------------------------------------------------

  @Test
  @DisplayName("POST without yearId and with only one date is still refused with 400")
  void postWithoutYearIdAndOneDateIsRefused() throws Exception {
    try (MockedStatic<NeoAccessHelper> accessMock = mockStatic(NeoAccessHelper.class)) {
      accessMock.when(() -> NeoAccessHelper.hasWindowAccess(anyString())).thenReturn(true);

      NeoResponse response = handler.handle(context("POST",
          new JSONObject().put("dateFrom", "2026-07-01")));

      assertEquals(400, response.getHttpStatus());
      assertEquals("year_id_required", response.getBody().getString("error"));
    }
  }

  @Test
  @DisplayName("POST without yearId but with dateFrom and dateTo runs on the dates alone")
  void postWithDatesOnlyRunsWithoutYearBind() throws Exception {
    try (MockedStatic<NeoAccessHelper> accessMock = mockStatic(NeoAccessHelper.class);
         MockedStatic<OBContext> contextMock = mockStatic(OBContext.class);
         MockedStatic<OBDal> obDalMock = mockStatic(OBDal.class)) {
      accessMock.when(() -> NeoAccessHelper.hasWindowAccess(anyString())).thenReturn(true);
      NativeQuery<Object[]> query = stubHappyPathObContextAndDal(contextMock, obDalMock,
          Collections.emptyList());

      NeoResponse response = handler.handle(context("POST",
          new JSONObject().put("dateFrom", "2026-07-01").put("dateTo", "2026-09-30")));

      assertEquals(200, response.getHttpStatus(), () -> describeFailure(response));
      ArgumentCaptor<String> nameCaptor = ArgumentCaptor.forClass(String.class);
      verify(query, atLeastOnce()).setParameter(nameCaptor.capture(), any());
      assertFalse(nameCaptor.getAllValues().contains("yearId"),
          "with no yearId the query must not bind one (the SQL has no year bound then)");
      assertTrue(nameCaptor.getAllValues().contains("dateTo"));
    }
  }

  @Test
  @DisplayName("POST with an unknown breakdown is refused with 400")
  void postWithInvalidBreakdownIsRefused() throws Exception {
    try (MockedStatic<NeoAccessHelper> accessMock = mockStatic(NeoAccessHelper.class)) {
      accessMock.when(() -> NeoAccessHelper.hasWindowAccess(anyString())).thenReturn(true);

      NeoResponse response = handler.handle(context("POST",
          new JSONObject().put("yearId", "year1").put("breakdown", "week")));

      assertEquals(400, response.getHttpStatus());
      assertEquals("breakdown_invalid", response.getBody().getString("error"));
    }
  }

  @Test
  @DisplayName("POST with a breakdown and compareTo is refused with 400")
  void postWithBreakdownAndCompareToIsRefused() throws Exception {
    try (MockedStatic<NeoAccessHelper> accessMock = mockStatic(NeoAccessHelper.class)) {
      accessMock.when(() -> NeoAccessHelper.hasWindowAccess(anyString())).thenReturn(true);

      NeoResponse response = handler.handle(context("POST", new JSONObject()
          .put("yearId", "year1").put("breakdown", "month").put("compareTo", true)
          .put("referenceYearId", "year2")));

      assertEquals(400, response.getHttpStatus());
      assertEquals("breakdown_with_compare", response.getBody().getString("error"));
    }
  }

  @Test
  @DisplayName("a breakdown longer than 24 periods is refused with 400")
  void breakdownWithTooManyPeriodsIsRefused() throws Exception {
    try (MockedStatic<NeoAccessHelper> accessMock = mockStatic(NeoAccessHelper.class);
         MockedStatic<OBContext> contextMock = mockStatic(OBContext.class);
         MockedStatic<OBDal> obDalMock = mockStatic(OBDal.class)) {
      accessMock.when(() -> NeoAccessHelper.hasWindowAccess(anyString())).thenReturn(true);
      stubHappyPathObContextAndDal(contextMock, obDalMock, Collections.emptyList());

      NeoResponse response = handler.handle(context("POST", new JSONObject()
          .put("dateFrom", "2024-01-01").put("dateTo", "2026-06-30").put("breakdown", "month")));

      assertEquals(400, response.getHttpStatus());
      assertEquals("breakdown_too_many_periods", response.getBody().getString("error"));
    }
  }

  @Test
  @DisplayName("a quarter breakdown lists its columns from the range's first month in meta")
  void quarterBreakdownListsPeriodsInMeta() throws Exception {
    try (MockedStatic<NeoAccessHelper> accessMock = mockStatic(NeoAccessHelper.class);
         MockedStatic<OBContext> contextMock = mockStatic(OBContext.class);
         MockedStatic<OBDal> obDalMock = mockStatic(OBDal.class)) {
      accessMock.when(() -> NeoAccessHelper.hasWindowAccess(anyString())).thenReturn(true);
      stubHappyPathObContextAndDal(contextMock, obDalMock, Collections.emptyList());

      NeoResponse response = handler.handle(context("POST", new JSONObject()
          .put("dateFrom", "2026-07-01").put("dateTo", "2027-06-30").put("breakdown", "quarter")));

      assertEquals(200, response.getHttpStatus(), () -> describeFailure(response));
      JSONObject meta = response.getBody().getJSONObject("response").getJSONObject("meta");
      assertEquals("quarter", meta.getString("breakdown"));
      assertEquals(4, meta.getJSONArray("periods").length());
      assertEquals("2026-07/2026-09", meta.getJSONArray("periods").getJSONObject(0)
          .getString("key"));
      assertEquals("2027-04/2027-06", meta.getJSONArray("periods").getJSONObject(3)
          .getString("key"));
    }
  }

  @Test
  @DisplayName("a month breakdown of a mid-month range clips its first and last slices")
  void monthSlicesAreClippedToTheRange() {
    List<java.time.LocalDate[]> slices = AccountTreeBreakdown.slices(
        java.time.LocalDate.of(2026, 7, 15), java.time.LocalDate.of(2026, 9, 10), 1);

    assertEquals(3, slices.size());
    assertEquals(java.time.LocalDate.of(2026, 7, 15), slices.get(0)[0]);
    assertEquals(java.time.LocalDate.of(2026, 7, 31), slices.get(0)[1]);
    assertEquals(java.time.LocalDate.of(2026, 9, 1), slices.get(2)[0]);
    assertEquals(java.time.LocalDate.of(2026, 9, 10), slices.get(2)[1]);
    assertEquals("2026-08", AccountTreeBreakdown.sliceKey(slices.get(1)));
  }

  @Test
  @DisplayName("POST with a malformed dateFrom is refused with 400")
  void postWithMalformedDateFromIsRefused() throws Exception {
    try (MockedStatic<NeoAccessHelper> accessMock = mockStatic(NeoAccessHelper.class)) {
      accessMock.when(() -> NeoAccessHelper.hasWindowAccess(anyString())).thenReturn(true);

      JSONObject body = new JSONObject();
      body.put("yearId", "year1");
      body.put("dateFrom", "24/09/2026");

      NeoResponse response = handler.handle(context("POST", body));

      assertEquals(400, response.getHttpStatus());
      assertEquals("dateFrom_invalid", response.getBody().getString("error"));
    }
  }

  // -------------------------------------------------------------------------
  // Period filter — dateFrom has a real effect here
  // -------------------------------------------------------------------------

  @Test
  @DisplayName("dateFrom, when given, is bound as a real query parameter")
  void dateFromIsBoundAsQueryParameter() throws Exception {
    try (MockedStatic<NeoAccessHelper> accessMock = mockStatic(NeoAccessHelper.class);
         MockedStatic<OBContext> contextMock = mockStatic(OBContext.class);
         MockedStatic<OBDal> obDalMock = mockStatic(OBDal.class)) {
      accessMock.when(() -> NeoAccessHelper.hasWindowAccess(anyString())).thenReturn(true);
      NativeQuery<Object[]> query = stubHappyPathObContextAndDal(contextMock, obDalMock,
          Collections.emptyList());

      JSONObject body = new JSONObject();
      body.put("yearId", "year1");
      body.put("dateFrom", "2026-01-01");

      NeoResponse response = handler.handle(context("POST", body));

      assertEquals(200, response.getHttpStatus(), () -> describeFailure(response));

      ArgumentCaptor<String> nameCaptor = ArgumentCaptor.forClass(String.class);
      verify(query, atLeastOnce()).setParameter(nameCaptor.capture(), any());
      assertTrue(nameCaptor.getAllValues().contains("dateFrom"),
          "dateFrom must reach the query as a bound parameter — unlike balance sheet, it has a "
              + "real effect on the P&L period-activity filter");
    }
  }

  // -------------------------------------------------------------------------
  // ShowValueCond columns (ETP-5662)
  // -------------------------------------------------------------------------

  @Test
  @DisplayName("node SQL selects showvaluecond/issummary AFTER own_amt_ref")
  void selectsShowValueCondColumnsAfterOwnAmtRef() {
    String cols = handler.ownAmountColumns();
    assertTrue(cols.indexOf("own_amt_ref") < cols.indexOf("ev.showvaluecond"),
        "positional COL_* mapping relies on these coming last");
    assertTrue(cols.indexOf("ev.showvaluecond") < cols.indexOf("ev.issummary"));
  }

  // -------------------------------------------------------------------------
  // facts period bound (ETP-6147)
  // -------------------------------------------------------------------------

  /** The WHERE of the {@code facts} CTE: between the schema filter and the GROUP BY. */
  private static String factsWhere(String sql) {
    int from = sql.indexOf("fa.c_acctschema_id = :acctSchemaId", sql.indexOf("facts AS"));
    return sql.substring(from, sql.indexOf("GROUP BY fa.account_id", from));
  }

  private static final String MAIN_YEAR = "fa.dateacct BETWEEN (SELECT MIN(p.startdate) "
      + "FROM c_period p WHERE p.c_year_id = :yearId) AND "
      + "(SELECT MAX(p.enddate) FROM c_period p WHERE p.c_year_id = :yearId)";

  @Test
  @DisplayName("facts is MATERIALIZED")
  void factsIsMaterialized() {
    String sql = handler.factsCtes(handler.amountCase("yearId", false, null, false, null), "0", "");

    assertTrue(sql.startsWith("facts AS MATERIALIZED ("), sql);
    assertFalse(sql.contains("facts AS ("), sql);
  }

  @Test
  @DisplayName("without compareTo the facts WHERE is bounded by the main period only")
  void factsWhereIsBoundedByMainPeriod() throws Exception {
    String where = factsWhere(AbstractAccountTreeReportHandlerTest.run(handler,
        new JSONObject().put("yearId", "year1")).nodeSql());

    assertTrue(where.contains("AND (" + MAIN_YEAR + ")"), where);
    assertFalse(where.contains("referenceYearId"), where);
  }

  @Test
  @DisplayName("with compareTo the facts WHERE accepts the main OR the reference period")
  void factsWhereIsBoundedByMainOrReferencePeriod() throws Exception {
    String where = factsWhere(AbstractAccountTreeReportHandlerTest.run(handler, new JSONObject()
        .put("yearId", "year1").put("compareTo", true).put("referenceYearId", "year2")).nodeSql());

    assertTrue(where.contains("AND ((" + MAIN_YEAR + ") OR ("), where);
    assertTrue(where.contains("c_period p WHERE p.c_year_id = :referenceYearId"), where);
  }

  @Test
  @DisplayName("with dates only the facts WHERE is bounded by the date binds")
  void factsWhereIsBoundedByDatesOnly() throws Exception {
    String where = factsWhere(AbstractAccountTreeReportHandlerTest.run(handler, new JSONObject()
        .put("dateFrom", "2026-07-01").put("dateTo", "2026-09-30")).nodeSql());

    assertTrue(where.contains("AND (fa.dateacct >= :dateFrom AND fa.dateacct <= :dateTo)"), where);
    assertFalse(where.contains("c_period"), where);
  }

  @Test
  @DisplayName("a breakdown slice is bounded by its own date binds in the facts WHERE")
  void factsWhereOfABreakdownSliceIsBoundedByDates() throws Exception {
    AbstractAccountTreeReportHandlerTest.Captured c = AbstractAccountTreeReportHandlerTest.run(
        handler, new JSONObject().put("dateFrom", "2026-07-01").put("dateTo", "2026-08-31")
            .put("breakdown", "month"));

    String where = factsWhere(c.nodeSql());
    assertTrue(where.matches("(?s).*AND \\(fa\\.dateacct >= :\\w+ AND fa\\.dateacct <= :\\w+\\) .*"),
        where);
  }

  @Test
  @DisplayName("invalidError accepts none, month and quarter and refuses anything else with 400")
  void invalidErrorOnlyRefusesUnknownBreakdowns() throws Exception {
    assertNull(AccountTreeBreakdown.invalidError("none"));
    assertNull(AccountTreeBreakdown.invalidError("month"));
    assertNull(AccountTreeBreakdown.invalidError("quarter"));
    NeoResponse refused = AccountTreeBreakdown.invalidError("week");
    assertEquals(400, refused.getHttpStatus());
    assertEquals("breakdown_invalid", refused.getBody().getString("error"));
  }

  @Test
  @DisplayName("slicesFor gives no slices for none, clipped months and 3-month quarters")
  void slicesForFollowsTheBreakdown() {
    java.time.LocalDate from = java.time.LocalDate.of(2026, 1, 15);
    java.time.LocalDate to = java.time.LocalDate.of(2026, 3, 10);

    assertTrue(AccountTreeBreakdown.slicesFor("none", from, to).isEmpty());
    List<java.time.LocalDate[]> months = AccountTreeBreakdown.slicesFor("month", from, to);
    assertEquals(3, months.size());
    assertEquals(from, months.get(0)[0]);
    assertEquals(to, months.get(2)[1]);
    List<java.time.LocalDate[]> quarters = AccountTreeBreakdown.slicesFor("quarter", from, to);
    assertEquals(1, quarters.size());
    assertEquals("2026-01/2026-03", AccountTreeBreakdown.sliceKey(quarters.get(0)));
    assertEquals(4, AccountTreeBreakdown.slicesFor("quarter", from,
        java.time.LocalDate.of(2026, 12, 31)).size());
  }

  @Test
  @DisplayName("the list-keyed write puts byPeriod on each row in order, 0 for a missing key")
  void listKeyedWriteFillsByPeriodWithZeroDefaults() throws Exception {
    List<java.time.LocalDate[]> slices = AccountTreeBreakdown.slicesFor("month",
        java.time.LocalDate.of(2026, 1, 1), java.time.LocalDate.of(2026, 2, 28));
    org.codehaus.jettison.json.JSONArray data = new org.codehaus.jettison.json.JSONArray()
        .put(new JSONObject()).put(new JSONObject());
    JSONObject meta = new JSONObject();

    AccountTreeBreakdown.write(List.of("k1", "k2"), data, meta, "month", slices, List.of(
        java.util.Map.of("k1", new java.math.BigDecimal("5"), "k2", new java.math.BigDecimal("7")),
        java.util.Map.of("k2", new java.math.BigDecimal("9"))));

    JSONObject first = data.getJSONObject(0).getJSONObject("byPeriod");
    JSONObject second = data.getJSONObject(1).getJSONObject("byPeriod");
    assertEquals(0, new java.math.BigDecimal("5").compareTo(new java.math.BigDecimal(
        first.getString("2026-01"))));
    assertEquals(0, java.math.BigDecimal.ZERO.compareTo(new java.math.BigDecimal(
        first.getString("2026-02"))));
    assertEquals(0, new java.math.BigDecimal("7").compareTo(new java.math.BigDecimal(
        second.getString("2026-01"))));
    assertEquals(0, new java.math.BigDecimal("9").compareTo(new java.math.BigDecimal(
        second.getString("2026-02"))));
    assertEquals("month", meta.getString("breakdown"));
    assertEquals(2, meta.getJSONArray("periods").length());
    assertEquals("2026-01-31", meta.getJSONArray("periods").getJSONObject(0).getString("dateTo"));
  }

  @Test
  @DisplayName("months that cancel out leave the row listed with total 0 and both values")
  void breakdownListsARowWhoseMonthsCancelOut() throws Exception {
    try (MockedStatic<NeoAccessHelper> accessMock = mockStatic(NeoAccessHelper.class);
         MockedStatic<OBContext> contextMock = mockStatic(OBContext.class);
         MockedStatic<OBDal> obDalMock = mockStatic(OBDal.class)) {
      accessMock.when(() -> NeoAccessHelper.hasWindowAccess(anyString())).thenReturn(true);
      NativeQuery<Object[]> nodes = stubHappyPathObContextAndDal(contextMock, obDalMock,
          Collections.emptyList(), Collections.emptyList());
      // the range, then January and February
      when(nodes.list()).thenReturn(
          List.of(
              rawNode("R", null, "0", "E", "0", null, 'Y'),
              rawNode("1", "R", "0.1", "S", "0", null, 'N')),
          List.of(
              rawNode("R", null, "0", "E", "0", null, 'Y'),
              rawNode("1", "R", "0.1", "S", "100", null, 'N')),
          List.of(
              rawNode("R", null, "0", "E", "0", null, 'Y'),
              rawNode("1", "R", "0.1", "S", "-100", null, 'N')));

      NeoResponse response = handler.handle(context("POST", new JSONObject()
          .put("dateFrom", "2026-01-01").put("dateTo", "2026-02-28").put("breakdown", "month").put("accountLevel", "S")));

      assertEquals(200, response.getHttpStatus(), () -> describeFailure(response));
      org.codehaus.jettison.json.JSONArray data = response.getBody().getJSONObject("response")
          .getJSONArray("data");
      assertEquals(1, data.length(), data.toString());
      assertEquals(0, java.math.BigDecimal.ZERO.compareTo(amountOf(data, "1")));
      JSONObject byPeriod = data.getJSONObject(0).getJSONObject("byPeriod");
      assertEquals(0, new java.math.BigDecimal("100").compareTo(new java.math.BigDecimal(
          byPeriod.getString("2026-01"))));
      assertEquals(0, new java.math.BigDecimal("-100").compareTo(new java.math.BigDecimal(
          byPeriod.getString("2026-02"))));
    }
  }
}
