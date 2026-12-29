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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

/**
 * Unit tests for {@link FinancialAccountListSummary#load(NeoListAggregateQuery)}: row mapping,
 * null handling and the deterministic ordering of the grouped result.
 *
 * @covers com.etendoerp.go.schemaforge.FinancialAccountListSummary
 */
public class FinancialAccountListSummaryTest {

  private static NeoListAggregateQuery queryReturning(List<Object[]> rows) {
    NeoListAggregateQuery query = mock(NeoListAggregateQuery.class);
    when(query.groupBy(anyString(), anyString())).thenReturn(rows);
    return query;
  }

  private static Object[] row(String id, String iso, BigDecimal sum, Number pending) {
    return new Object[] { id, iso, sum, pending };
  }

  @Test
  public void loadRunsTheGroupedQueryWithTheDeclaredSelectAndGroupBy() {
    NeoListAggregateQuery query = queryReturning(Collections.emptyList());

    FinancialAccountListSummary.load(query);

    verify(query).groupBy(FinancialAccountListSummary.SELECT, FinancialAccountListSummary.GROUP_BY);
  }

  @Test
  public void loadMapsEachRowToAGroup() {
    List<FinancialAccountListSummary.Group> groups = FinancialAccountListSummary.load(
        queryReturning(Collections.singletonList(row("102", "EUR", new BigDecimal("12.50"), 3L))));

    assertEquals(1, groups.size());
    FinancialAccountListSummary.Group g = groups.get(0);
    assertEquals("102", g.currencyId);
    assertEquals("EUR", g.currencyIso);
    assertEquals(0, new BigDecimal("12.50").compareTo(g.balance));
    assertEquals(3L, g.pendingAccounts);
  }

  @Test
  public void loadOrdersByBalanceDescendingThenIso() {
    List<FinancialAccountListSummary.Group> groups = FinancialAccountListSummary.load(
        queryReturning(Arrays.asList(
            row("3", "USD", new BigDecimal("50"), 0L),
            row("1", "CHF", new BigDecimal("500"), 0L),
            row("2", "GBP", new BigDecimal("50"), 0L),
            row("4", "EUR", new BigDecimal("-10"), 0L))));

    assertEquals("CHF", groups.get(0).currencyIso);
    assertEquals("GBP", groups.get(1).currencyIso);
    assertEquals("USD", groups.get(2).currencyIso);
    assertEquals("EUR", groups.get(3).currencyIso);
  }

  @Test
  public void loadTreatsANullSumAsZero() {
    List<FinancialAccountListSummary.Group> groups = FinancialAccountListSummary.load(
        queryReturning(Collections.singletonList(row("102", "EUR", null, 1L))));

    assertEquals(0, BigDecimal.ZERO.compareTo(groups.get(0).balance));
  }

  @Test
  public void loadTreatsANullPendingCountAsZero() {
    List<FinancialAccountListSummary.Group> groups = FinancialAccountListSummary.load(
        queryReturning(Collections.singletonList(row("102", "EUR", BigDecimal.TEN, null))));

    assertEquals(0L, groups.get(0).pendingAccounts);
  }

  @Test
  public void loadOfAnEmptyResultIsAnEmptyList() {
    assertTrue(FinancialAccountListSummary.load(queryReturning(Collections.emptyList())).isEmpty());
  }

  @Test
  public void loadOfAnEmptyResultFoldsIntoAZeroSummaryWithNoCurrencies() throws Exception {
    FinancialAccountsPageHandler handler = new FinancialAccountsPageHandler();

    org.codehaus.jettison.json.JSONObject summary = handler.buildSummaryFromGroups(
        FinancialAccountListSummary.load(queryReturning(Collections.emptyList())), null);

    assertEquals(0, BigDecimal.ZERO.compareTo(new BigDecimal(summary.getString("totalBalance"))));
    assertEquals(0, summary.getJSONArray("byCurrency").length());
  }
}
