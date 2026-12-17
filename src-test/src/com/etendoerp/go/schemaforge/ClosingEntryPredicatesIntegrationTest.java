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
import static org.junit.Assert.assertTrue;

import java.math.BigDecimal;
import java.sql.Date;
import java.util.LinkedHashMap;
import java.util.Map;

import org.hibernate.query.NativeQuery;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.openbravo.dal.service.OBDal;
import org.openbravo.test.base.OBBaseTest;

/**
 * Evaluates the closing-entry predicates of the trial balance and the balance sheet against a
 * real PostgreSQL over synthetic {@code (factaccttype, dateacct)} rows, so the semantics are
 * proven, not just the SQL text that {@link TrialBalanceReportHandlerTest} and {@link
 * BalanceSheetReportHandlerTest} assert. Read-only: nothing is written.
 *
 * <p>The general ledger needs no counterpart here: it applies no {@code factaccttype} predicate
 * at all, which {@link GeneralLedgerReportHandlerTest} asserts on the generated SQL.
 *
 * @covers com.etendoerp.go.schemaforge.TrialBalanceReportHandler
 * @covers com.etendoerp.go.schemaforge.BalanceSheetReportHandler
 */
public class ClosingEntryPredicatesIntegrationTest extends OBBaseTest {

  private static final String FROM = "2026-01-01";
  private static final String TO = "2026-12-31";

  @Before
  public void context() {
    setQAAdminContext();
  }

  @After
  public void rollBack() {
    OBDal.getInstance().rollbackAndClose();
  }

  // ---------------------------------------------------------------- trial balance

  @Test
  public void openingCountsEverythingBeforeDateFromAndOpeningEntryOnDateFromOnlyWhenToggleOn() {
    String p = TrialBalanceReportHandler.OPENING_PREDICATE;
    assertTrue(tb(p, "R", "2025-12-31", true, false));
    assertTrue(tb(p, "C", "2025-12-31", true, false));
    assertTrue(tb(p, "O", "2025-06-01", true, false));
    assertTrue(tb(p, "O", FROM, true, false));
    assertEquals(false, tb(p, "O", FROM, false, false));
    assertEquals(false, tb(p, "N", FROM, true, false));
    assertEquals(false, tb(p, "R", "2026-06-01", true, false));
  }

  @Test
  public void activityExcludesRegularizationAndClosingByDefault() {
    String p = TrialBalanceReportHandler.ACTIVITY_PREDICATE;
    assertTrue(tb(p, "N", "2026-06-01", true, false));
    assertEquals(false, tb(p, "R", "2026-06-01", true, false));
    assertEquals(false, tb(p, "C", "2026-06-01", true, false));
    assertEquals("an O inside the range (not on dateFrom) is not a movement", false,
        tb(p, "O", "2026-06-01", true, false));
    assertEquals("the O on dateFrom is already counted as opening", false,
        tb(p, "O", FROM, true, false));
    assertTrue("with the toggle off the O on dateFrom is a movement",
        tb(p, "O", FROM, false, false));
    assertEquals("outside the range", false, tb(p, "N", "2027-01-01", true, false));
  }

  @Test
  public void activityWithIncludeClosingEntriesCountsRCOInsideTheRange() {
    String p = TrialBalanceReportHandler.ACTIVITY_PREDICATE;
    assertTrue(tb(p, "R", "2026-06-01", true, true));
    assertTrue(tb(p, "C", "2026-06-01", true, true));
    assertTrue(tb(p, "O", "2026-06-01", true, true));
    assertTrue("R dated on dateTo counts (the closing of the period itself)",
        tb(p, "R", TO, true, true));
    assertTrue("C dated on dateTo counts", tb(p, "C", TO, true, true));
    assertTrue("a normal entry on dateTo still counts", tb(p, "N", TO, true, true));
  }

  // ---------------------------------------------------------------- balance sheet

  @Test
  public void balanceSheetCountsClosingEntriesOnlyBeforeTheEndDate() {
    String yearEnd = yearEnd();
    String before = shift(yearEnd, -1);
    // up to the year end, no dateTo: R/C on the last day are excluded, earlier ones counted
    String noTo = new BalanceSheetReportHandler().amountCase("y", false, null, false, null);
    assertEquals(0, bs(noTo, "C", yearEnd, null).signum());
    assertEquals(0, bs(noTo, "R", yearEnd, null).signum());
    assertEquals(100, bs(noTo, "N", yearEnd, null).intValue());
    assertEquals(100, bs(noTo, "C", before, null).intValue());
    // with dateTo: nothing after dateTo, and R/C only strictly before it
    String withTo = new BalanceSheetReportHandler().amountCase("y", false, null, true, "dateTo");
    assertEquals(0, bs(withTo, "C", before, before).signum());
    assertEquals(100, bs(withTo, "C", shift(before, -1), before).intValue());
    assertEquals(100, bs(withTo, "N", before, before).intValue());
    assertEquals(0, bs(withTo, "N", yearEnd, before).signum());
  }

  // ---------------------------------------------------------------- helpers

  private boolean tb(String predicate, String type, String date, boolean openingEntryAmount,
      boolean includeClosing) {
    Map<String, Object> params = new LinkedHashMap<>();
    params.put("dateFrom", Date.valueOf(FROM));
    params.put("dateTo", Date.valueOf(TO));
    params.put("openingEntryAmount", openingEntryAmount);
    params.put("includeClosingEntries", includeClosing);
    Object r = single("SELECT CASE WHEN " + predicate + " THEN 1 ELSE 0 END FROM (VALUES ('" + type
        + "', CAST('" + date + "' AS date))) fa(factaccttype, dateacct)", params);
    return ((Number) r).intValue() == 1;
  }

  private BigDecimal bs(String amountCase, String type, String date, String dateTo) {
    Map<String, Object> params = new LinkedHashMap<>();
    params.put("y", yearId());
    if (dateTo != null) {
      params.put("dateTo", Date.valueOf(dateTo));
    }
    Object r = single("SELECT " + amountCase + " FROM (VALUES ('" + type + "', CAST('" + date
        + "' AS date), CAST(100 AS numeric), CAST(0 AS numeric))) "
        + "fa(factaccttype, dateacct, amtacctdr, amtacctcr)", params);
    return new BigDecimal(r.toString());
  }

  private String yearId() {
    return (String) single("SELECT c_year_id FROM c_period WHERE ad_client_id = '"
        + QA_TEST_CLIENT_ID + "' GROUP BY c_year_id ORDER BY max(enddate) DESC LIMIT 1",
        new LinkedHashMap<>());
  }

  private String yearEnd() {
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("y", yearId());
    return single("SELECT CAST(max(enddate) AS varchar) FROM c_period WHERE c_year_id = :y", p)
        .toString().substring(0, 10);
  }

  private static String shift(String date, int days) {
    return Date.valueOf(date).toLocalDate().plusDays(days).toString();
  }

  private Object single(String sql, Map<String, Object> params) {
    NativeQuery<?> q = OBDal.getInstance().getSession().createNativeQuery(sql);
    params.forEach((k, v) -> {
      if (sql.contains(":" + k)) {
        q.setParameter(k, v);
      }
    });
    return q.uniqueResult();
  }
}
