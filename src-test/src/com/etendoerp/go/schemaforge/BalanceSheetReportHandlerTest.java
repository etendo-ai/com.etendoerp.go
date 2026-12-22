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

import org.codehaus.jettison.json.JSONArray;
import java.math.BigDecimal;
import static com.etendoerp.go.schemaforge.AbstractAccountTreeReportHandlerTest.rawNode;
import static com.etendoerp.go.schemaforge.AbstractAccountTreeReportHandlerTest.amountOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;

import javax.inject.Named;

import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.hibernate.Session;
import org.hibernate.query.NativeQuery;
import org.mockito.MockedStatic;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;

import com.etendoerp.go.schemaforge.AbstractAccountTreeReportHandler.Period;
import com.etendoerp.go.schemaforge.util.NeoAccessHelper;
import com.etendoerp.go.schemaforge.util.NeoReportParam;

/**
 * Unit tests for {@link BalanceSheetReportHandler} (ETP-5483 slice 4) — the MCP report tool
 * {@code generate_balance_sheet}, a faithful Java port of {@code
 * artifacts/balance-sheet/report-contract.json}'s {@code sql.query}/{@code sql.operandsQuery} plus
 * {@link AccountReportTree} (whose own roll-up/formula rules are covered by
 * {@code AccountReportTreeTest}, not here). What it inherits from
 * {@link AbstractAccountTreeReportHandler} is covered by {@code AbstractAccountTreeReportHandlerTest}.
 *
 * @covers com.etendoerp.go.schemaforge.BalanceSheetReportHandler
 */
class BalanceSheetReportHandlerTest {

  private final BalanceSheetReportHandler handler = new BalanceSheetReportHandler();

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
    Named named = BalanceSheetReportHandler.class.getAnnotation(Named.class);
    assertNotNull(named);
    assertEquals("balanceSheetReportHandler", named.value());
  }

  // -------------------------------------------------------------------------
  // reportParameters
  // -------------------------------------------------------------------------

  @Test
  @DisplayName("declares only yearId as required")
  void reportParametersDeclaresOnlyYearIdRequired() {
    List<NeoReportParam> params = handler.reportParameters().orElseThrow();

    NeoReportParam yearId = params.stream().filter(p -> "yearId".equals(p.getName()))
        .findFirst().orElseThrow();
    assertTrue(yearId.isRequired());

    long otherRequiredCount = params.stream()
        .filter(p -> !"yearId".equals(p.getName()))
        .filter(NeoReportParam::isRequired)
        .count();
    assertEquals(0, otherRequiredCount, "only yearId may be required (balance sheet has no "
        + "date-only run, unlike profit and loss); referenceYearId is conditionally required "
        + "(compareTo), which the schema cannot express");
  }

  @Test
  @DisplayName("declares dateFrom and fromReferenceDate as accepted but documents they have no effect")
  void reportParametersDocumentsUnusedDateParams() {
    List<NeoReportParam> params = handler.reportParameters().orElseThrow();

    NeoReportParam dateFrom = params.stream().filter(p -> "dateFrom".equals(p.getName()))
        .findFirst().orElseThrow();
    NeoReportParam fromReferenceDate = params.stream()
        .filter(p -> "fromReferenceDate".equals(p.getName())).findFirst().orElseThrow();

    assertTrue(dateFrom.getDescription().contains("NO EFFECT"));
    assertTrue(fromReferenceDate.getDescription().contains("NO EFFECT"));
  }

  @Test
  @DisplayName("declares breakdown as a closed none/month/quarter set (ETP-6292)")
  void reportParametersDeclaresBreakdown() {
    NeoReportParam breakdown = handler.reportParameters().orElseThrow().stream()
        .filter(p -> "breakdown".equals(p.getName())).findFirst().orElseThrow();

    assertEquals(List.of("none", "month", "quarter"), breakdown.getAllowedValues());
    assertFalse(breakdown.isRequired());
  }

  // -------------------------------------------------------------------------
  // breakdown (ETP-6292)
  // -------------------------------------------------------------------------

  private static Object[] year(String id, String start, String end) {
    return new Object[] { id, start, end };
  }

  /** Runs {@code slicePeriods} for {@code slice} against a calendar holding {@code years}. */
  private Period slicePeriodOf(List<Object[]> years, LocalDate... slice) {
    try (MockedStatic<OBDal> obDalMock = mockStatic(OBDal.class)) {
      Session session = mock(Session.class);
      @SuppressWarnings("unchecked")
      NativeQuery<Object[]> query = mock(NativeQuery.class);
      when(session.createNativeQuery(contains("c_year"))).thenReturn(query);
      when(query.setParameter(anyString(), any())).thenReturn(query);
      when(query.list()).thenReturn((List) years);
      OBDal dal = mock(OBDal.class);
      when(dal.getSession()).thenReturn(session);
      obDalMock.when(OBDal::getInstance).thenReturn(dal);

      Function<LocalDate[], Period> fn = handler.slicePeriods(new AbstractAccountTreeReportHandler
          .TreeQuery("c", "o", "s", new Period("yearId", "dateFrom", "dateTo", "yearA", null, null),
              false, null));
      Period result = fn.apply(slice);

      verify(query).setParameter("yearId", "yearA");
      return result;
    }
  }

  private static final List<Object[]> TWO_YEARS = List.of(
      year("yearA", "2025-01-01", "2025-12-31"), year("yearB", "2026-01-01", "2026-12-31"));

  @Test
  @DisplayName("slicePeriods picks the year holding the slice end, across a year end")
  void slicePeriodsPicksYearHoldingSliceEnd() {
    Period dec = slicePeriodOf(TWO_YEARS, LocalDate.of(2025, 12, 1), LocalDate.of(2025, 12, 31));
    Period jan = slicePeriodOf(TWO_YEARS, LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 31));

    assertEquals("yearA", dec.yearId);
    assertEquals("yearB", jan.yearId);
    assertEquals("yearId", jan.yearParam);
    assertNull(jan.from);
    assertEquals(LocalDate.of(2026, 1, 31), jan.to);
    assertEquals(LocalDate.of(2025, 12, 31), dec.to);
  }

  @Test
  @DisplayName("slicePeriods returns null when no year of the calendar holds the slice end")
  void slicePeriodsIsNullWithoutAFiscalYear() {
    assertNull(slicePeriodOf(TWO_YEARS, LocalDate.of(2027, 1, 1), LocalDate.of(2027, 1, 31)));
    assertNull(slicePeriodOf(Collections.emptyList(), LocalDate.of(2026, 1, 1),
        LocalDate.of(2026, 1, 31)));
  }

  /** POSTs {@code body} on the happy-path wiring and returns the response. */
  private NeoResponse postWithBreakdownWiring(JSONObject body) throws Exception {
    try (MockedStatic<NeoAccessHelper> accessMock = mockStatic(NeoAccessHelper.class);
         MockedStatic<OBContext> contextMock = mockStatic(OBContext.class);
         MockedStatic<OBDal> obDalMock = mockStatic(OBDal.class)) {
      accessMock.when(() -> NeoAccessHelper.hasWindowAccess(anyString())).thenReturn(true);
      AbstractAccountTreeReportHandlerTest.stubHappyPathObContextAndDal(contextMock, obDalMock,
          Collections.emptyList());
      return handler.handle(context("POST", body));
    }
  }

  private void assertRefused(JSONObject body, String error) throws Exception {
    NeoResponse response = postWithBreakdownWiring(body);
    assertEquals(400, response.getHttpStatus());
    assertEquals(error, response.getBody().getString("error"));
  }

  @Test
  @DisplayName("breakdown with compareTo is refused with 400")
  void breakdownWithCompareIsRefused() throws Exception {
    assertRefused(new JSONObject().put("yearId", "year1").put("breakdown", "month")
        .put("compareTo", true).put("referenceYearId", "year2"), "breakdown_with_compare");
  }

  @Test
  @DisplayName("an unknown breakdown is refused with 400")
  void unknownBreakdownIsRefused() throws Exception {
    assertRefused(new JSONObject().put("yearId", "year1").put("breakdown", "week"),
        "breakdown_invalid");
  }

  @Test
  @DisplayName("an invalid dateFrom is refused with a breakdown and ignored without one")
  void invalidDateFromOnlyMattersWithBreakdown() throws Exception {
    assertRefused(new JSONObject().put("yearId", "year1").put("breakdown", "month")
        .put("dateFrom", "nope"), "dateFrom_invalid");

    NeoResponse response = postWithBreakdownWiring(
        new JSONObject().put("yearId", "year1").put("dateFrom", "nope"));
    assertEquals(200, response.getHttpStatus(),
        () -> AbstractAccountTreeReportHandlerTest.describeFailure(response));
  }

  @Test
  @DisplayName("a breakdown slice with no fiscal year is refused with 400")
  void breakdownSliceWithoutFiscalYearIsRefused() throws Exception {
    // the mocked session returns no rows for the calendar years query, so no year holds any slice
    assertRefused(new JSONObject().put("yearId", "year1").put("breakdown", "month")
        .put("dateFrom", "2026-01-01").put("dateTo", "2026-03-31"), "breakdown_no_fiscal_year");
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
      assertEquals("Balance Sheet", response.getBody().getString("name"));
      assertTrue(response.getBody().getJSONArray("parameters").length() > 0);
    }
  }

  // -------------------------------------------------------------------------
  // ShowValueCond columns (ETP-5662)
  // -------------------------------------------------------------------------

  @Test
  @DisplayName("node SQL selects showvaluecond/issummary AFTER own_amt_ref and groups by them")
  void selectsShowValueCondColumnsAfterOwnAmtRef() {
    String cols = handler.ownAmountColumns();
    assertTrue(cols.indexOf("own_amt_ref") < cols.indexOf("ev.showvaluecond"),
        "positional COL_* mapping relies on these coming last");
    assertTrue(cols.indexOf("ev.showvaluecond") < cols.indexOf("ev.issummary"));
    String groupBy = handler.outerGroupBy();
    assertTrue(groupBy.contains("ev.showvaluecond") && groupBy.contains("ev.issummary"),
        "aggregated query must group by the new columns");
  }

  @Test
  @DisplayName("amountCase counts R/C/D entries only before each end date (closing-aware)")
  void amountCaseIsClosingAware() {
    String sql = handler.amountCase("yearId", false, null, true, "dateTo");

    assertTrue(sql.contains("fa.factaccttype NOT IN ('R', 'C', 'D') OR fa.dateacct < (SELECT MAX("),
        "year end bound: " + sql);
    assertTrue(sql.contains("fa.factaccttype NOT IN ('R', 'C', 'D') OR fa.dateacct < :dateTo"),
        "dateTo bound: " + sql);
  }

  @Test
  @DisplayName("amountCase without dateTo only applies the year-end closing predicate")
  void amountCaseWithoutDateToHasOnlyYearEndPredicate() {
    String sql = handler.amountCase("yearId", false, null, false, null);

    assertTrue(sql.contains("OR fa.dateacct < (SELECT MAX("));
    assertFalse(sql.contains(":dateTo"));
  }

  @Test
  @DisplayName("facts CTEs no longer exclude R/C globally")
  void factsCtesDoNotExcludeClosingEntriesGlobally() {
    String sql = handler.factsCtes("1", "0", "");

    assertFalse(sql.contains("NOT IN ('R', 'C'"));
  }

  // -------------------------------------------------------------------------
  // facts CTE (ETP-6147)
  // -------------------------------------------------------------------------

  @Test
  @DisplayName("facts is MATERIALIZED and carries no period bound (the report is cumulative)")
  void factsIsMaterializedWithoutPeriodBound() {
    String sql = handler.factsCtes("1", "0", "");

    assertTrue(sql.contains("facts AS MATERIALIZED ("), sql);
    assertFalse(sql.contains("facts AS ("), sql);
  }

  // -------------------------------------------------------------------------
  // retained earnings split (ETP-6405)
  // -------------------------------------------------------------------------

  private static final String YEAR_START =
      "(SELECT MIN(p.startdate) FROM c_period p WHERE p.c_year_id = :yearId)";
  private static final String REF_YEAR_START =
      "(SELECT MIN(p.startdate) FROM c_period p WHERE p.c_year_id = :referenceYearId)";

  @Test
  @DisplayName("retained CTE is the retained-earnings account, falling back to income summary")
  void retainedCteFallsBackToIncomeSummary() {
    String sql = handler.factsCtes("1", "0", "").replaceAll("\\s+", " ");

    assertTrue(sql.contains("retained AS ( SELECT COALESCE((SELECT vc.account_id FROM c_acctschema_gl gl"
        + " JOIN c_validcombination vc ON vc.c_validcombination_id = gl.retainedearning_acct"), sql);
    assertTrue(sql.contains("(SELECT node_id FROM income_summary)) AS node_id"), sql);
  }

  @Test
  @DisplayName("net_income splits the current year from the earlier years by the year start")
  void netIncomeSplitsCurrentAndPriorYears() {
    String sql = handler.factsCtes("MAIN", "0", "");

    assertTrue(sql.contains("SUM(CASE WHEN fa.dateacct < " + YEAR_START
        + " THEN 0 ELSE MAIN END) AS dr_minus_cr"), sql);
    assertTrue(sql.contains("SUM(CASE WHEN fa.dateacct < " + YEAR_START
        + " THEN MAIN ELSE 0 END) AS prior_dr_minus_cr"), sql);
  }

  @Test
  @DisplayName("facts unions posted, the income summary row (current) and the retained row (prior)")
  void factsUnionsIncomeSummaryAndRetainedRows() {
    String sql = handler.factsCtes("1", "0", "").replaceAll("\\s+", " ");

    assertTrue(sql.contains("SELECT (SELECT node_id FROM income_summary), "
        + "(SELECT dr_minus_cr FROM net_income), (SELECT dr_minus_cr_ref FROM net_income)"), sql);
    assertTrue(sql.contains("SELECT (SELECT node_id FROM retained), "
        + "(SELECT prior_dr_minus_cr FROM net_income), "
        + "(SELECT prior_dr_minus_cr_ref FROM net_income)"), sql);
    assertTrue(sql.contains("facts AS MATERIALIZED ("), sql);
  }

  @Test
  @DisplayName("without comparison the reference columns stay 0 and referenceYearId is not used")
  void withoutComparisonReferenceYearIsNotReferenced() {
    String sql = handler.factsCtes("1", AbstractAccountTreeReportHandler.NO_REFERENCE_AMOUNT, "");

    assertFalse(sql.contains(":referenceYearId"), sql);
    assertTrue(sql.contains("SUM(0) AS dr_minus_cr_ref"), sql);
    assertTrue(sql.contains("SUM(0) AS prior_dr_minus_cr_ref"), sql);
  }

  @Test
  @DisplayName("with comparison the reference columns split on the reference year start")
  void withComparisonReferenceColumnsUseReferenceYearStart() {
    String sql = handler.factsCtes("MAIN", "REF", "");

    assertTrue(sql.contains("SUM(CASE WHEN fa.dateacct < " + REF_YEAR_START
        + " THEN 0 ELSE REF END) AS dr_minus_cr_ref"), sql);
    assertTrue(sql.contains("SUM(CASE WHEN fa.dateacct < " + REF_YEAR_START
        + " THEN REF ELSE 0 END) AS prior_dr_minus_cr_ref"), sql);
  }

  @Test
  @DisplayName("generated SQL has no Postgres :: cast (Hibernate named-parameter parsing)")
  void generatedSqlHasNoPostgresCasts() {
    assertFalse(handler.factsCtes("1", "0", "").contains("::"));
    assertFalse(handler.factsCtes("MAIN", "REF", "").contains("::"));
    assertFalse(handler.amountCase("yearId", false, null, true, "dateTo").contains("::"));
  }

  private static Object[] account(String id, String amount) {
    return rawNode(id, "R", "0." + id, "S", amount, null, 'N');
  }

  private static Object[] root() {
    return rawNode("R", null, "0", "E", "0", null, 'Y');
  }

  @Test
  @DisplayName("a row zero at the range end but not at a month end is listed; all-zero is dropped")
  void breakdownListsRowsWithAValueInSomeColumnOnly() throws Exception {
    try (MockedStatic<NeoAccessHelper> accessMock = mockStatic(NeoAccessHelper.class);
         MockedStatic<OBContext> contextMock = mockStatic(OBContext.class);
         MockedStatic<OBDal> obDalMock = mockStatic(OBDal.class)) {
      accessMock.when(() -> NeoAccessHelper.hasWindowAccess(anyString())).thenReturn(true);
      NativeQuery<Object[]> nodes = AbstractAccountTreeReportHandlerTest
          .stubHappyPathObContextAndDal(contextMock, obDalMock, Collections.emptyList(),
              Collections.emptyList());
      // the range, then January and February
      when(nodes.list()).thenReturn(
          List.of(root(), account("1", "0"), account("2", "0")),
          List.of(root(), account("1", "100"), account("2", "0")),
          List.of(root(), account("1", "0"), account("2", "0")));
      @SuppressWarnings("unchecked")
      NativeQuery<Object[]> calendar = mock(NativeQuery.class);
      when(OBDal.getInstance().getSession().createNativeQuery(contains("y.c_calendar_id")))
          .thenReturn(calendar);
      when(calendar.setParameter(anyString(), any())).thenReturn(calendar);
      when(calendar.list()).thenReturn((List) Collections.singletonList(
          year("year1", "2026-01-01", "2026-12-31")));

      NeoResponse response = handler.handle(context("POST", new JSONObject().put("yearId", "year1")
          .put("dateFrom", "2026-01-01").put("dateTo", "2026-02-28").put("breakdown", "month").put("accountLevel", "S")));

      assertEquals(200, response.getHttpStatus(),
          () -> AbstractAccountTreeReportHandlerTest.describeFailure(response));
      JSONArray data = response.getBody().getJSONObject("response").getJSONArray("data");
      assertEquals(1, data.length(), data.toString());
      assertEquals(0, BigDecimal.ZERO.compareTo(amountOf(data, "1")));
      JSONObject byPeriod = data.getJSONObject(0).getJSONObject("byPeriod");
      assertEquals(0, new BigDecimal("100").compareTo(new BigDecimal(
          byPeriod.getString("2026-01"))));
      assertEquals(0, BigDecimal.ZERO.compareTo(new BigDecimal(byPeriod.getString("2026-02"))));
    }
  }
}
