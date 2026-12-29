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

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.service.OBDal;

/**
 * The pure parts of an account report's month / quarter breakdown (ETP-5850, ETP-6292, ETP-6293):
 * the range, its slices and their keys, the refusals, and writing {@code byPeriod} / {@code
 * meta.periods}. The queries per slice stay in the handlers ({@link
 * AbstractAccountTreeReportHandler}, {@link TrialBalanceReportHandler}).
 */
final class AccountTreeBreakdown {

  private static final DateTimeFormatter MONTH_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM");

  /** Where a breakdown is written: the tree rows, their JSON rows (same order) and the meta. */
  static final class Output {
    final List<AccountReportTree.OutputRow> tree;
    final JSONArray data;
    final JSONObject meta;

    Output(List<AccountReportTree.OutputRow> tree, JSONArray data, JSONObject meta) {
      this.tree = tree;
      this.data = data;
      this.meta = meta;
    }
  }

  /** What the columns hold: their dates, their amounts and the nodes with a value in any of them. */
  static final class Columns {
    final List<LocalDate[]> slices = new ArrayList<>();
    final List<Map<String, BigDecimal>> amounts = new ArrayList<>();
    final Set<String> nodesWithValue = new HashSet<>();

    /** Adds the next slice's report, run with every row kept. */
    void add(List<AccountReportTree.OutputRow> sliceTree) {
      Map<String, BigDecimal> byRow = new HashMap<>();
      for (AccountReportTree.OutputRow row : sliceTree) {
        byRow.put(rowKey(row), row.amount);
        if (AccountReportTree.hasValue(row.amount, BigDecimal.ZERO)) {
          nodesWithValue.add(row.nodeId);
        }
      }
      amounts.add(byRow);
    }
  }

  private AccountTreeBreakdown() {
  }

  /**
   * The range to split: from {@code dateFrom} (the period's own lower bound for a period report,
   * the request's for a snapshot) to {@code dateTo}, a missing end taken from the year's bounds.
   */
  static LocalDate[] range(AbstractAccountTreeReportHandler.TreeQuery q, LocalDate rangeFrom) {
    LocalDate[] yearBounds = rangeFrom == null || q.period.to == null
        ? queryYearBounds(q.period.yearId) : new LocalDate[2];
    return new LocalDate[] { rangeFrom != null ? rangeFrom : yearBounds[0],
        q.period.to != null ? q.period.to : yearBounds[1] };
  }

  /** A 400 when {@code breakdown} is not none, month or quarter, {@code null} otherwise. */
  static NeoResponse invalidError(String breakdown) {
    if (AbstractAccountTreeReportHandler.BREAKDOWNS.contains(breakdown)) {
      return null;
    }
    return AbstractSqlReportHandler.actionableError(400, "breakdown_invalid",
        "breakdown '" + breakdown + "' is not one of none, month, quarter.",
        "Use none (one total column), month or quarter.");
  }

  /** The slices of a month / quarter breakdown of {@code from..to}; none for {@code none}. */
  static List<LocalDate[]> slicesFor(String breakdown, LocalDate from, LocalDate to) {
    if (AbstractAccountTreeReportHandler.BREAKDOWN_NONE.equals(breakdown)) {
      return List.of();
    }
    return slices(from, to,
        AbstractAccountTreeReportHandler.BREAKDOWN_MONTH.equals(breakdown) ? 1 : 3);
  }

  /** A 400 when the range is empty or inverted, {@code null} otherwise. */
  static NeoResponse rangeError(LocalDate from, LocalDate to) {
    if (from != null && to != null && !from.isAfter(to)) {
      return null;
    }
    return AbstractSqlReportHandler.actionableError(400, "breakdown_range_invalid",
        "The report range " + format(from) + " to " + format(to)
            + " cannot be split into periods.",
        "Pass dateFrom on or before dateTo, or a yearId whose periods exist.");
  }

  /** A 400 when {@code count} slices exceed {@code max}, {@code null} otherwise. */
  static NeoResponse countError(LocalDate[] range, String breakdown, int count, int max) {
    if (count <= max) {
      return null;
    }
    return AbstractSqlReportHandler.actionableError(400, "breakdown_too_many_periods",
        "A " + breakdown + " breakdown of " + format(range[0]) + " to " + format(range[1])
            + " has " + count + " periods; at most " + max + " are allowed.",
        "Narrow dateFrom/dateTo, or use quarter instead of month.");
  }

  /** The 400 for a slice whose end date is in no fiscal year of the request's calendar. */
  static NeoResponse noFiscalYearError(LocalDate[] slice) {
    return AbstractSqlReportHandler.actionableError(400, "breakdown_no_fiscal_year",
        "No fiscal year of yearId's calendar holds " + format(slice[1])
            + ", so the " + sliceKey(slice) + " column has no balance to report.",
        "Narrow dateFrom/dateTo to dates inside the calendar's open years.");
  }

  /**
   * Splits {@code from..to} (both inclusive) into consecutive slices of {@code months} calendar
   * months, counted from {@code from}'s month: a quarter breakdown of a July-June year gives
   * July-September first. The first and last slices are clipped to the range.
   */
  static List<LocalDate[]> slices(LocalDate from, LocalDate to, int months) {
    List<LocalDate[]> slices = new ArrayList<>();
    LocalDate blockStart = from.withDayOfMonth(1);
    while (!blockStart.isAfter(to)) {
      LocalDate blockEnd = blockStart.plusMonths(months).minusDays(1);
      slices.add(new LocalDate[] { blockStart.isBefore(from) ? from : blockStart,
          blockEnd.isAfter(to) ? to : blockEnd });
      blockStart = blockStart.plusMonths(months);
    }
    return slices;
  }

  /** {@code 2026-07} for a slice within one month, {@code 2026-07/2026-09} otherwise. */
  static String sliceKey(LocalDate[] slice) {
    String start = slice[0].format(MONTH_FORMATTER);
    String end = slice[1].format(MONTH_FORMATTER);
    return start.equals(end) ? start : start + "/" + end;
  }

  /** Identifies a row across the total and the slices: node, group and formula flag. */
  static String rowKey(AccountReportTree.OutputRow row) {
    return row.nodeId + '\u0000' + (row.group == null ? "" : row.group) + '\u0000'
        + row.isFormula;
  }

  /**
   * Writes {@code byPeriod} (column key -> amount, 0 where a slice lacks the row) on every row of
   * {@code out.data} and {@code breakdown} / {@code periods} ({@code key}, dates) on its meta.
   */
  static void write(Output out, String breakdown, List<LocalDate[]> slices,
      List<Map<String, BigDecimal>> amounts) throws JSONException {
    List<String> keys = new ArrayList<>();
    for (AccountReportTree.OutputRow row : out.tree) {
      keys.add(rowKey(row));
    }
    write(keys, out.data, out.meta, breakdown, slices, amounts);
  }

  /**
   * The same for any report: {@code rowKeys.get(i)} identifies {@code data}'s row {@code i} in the
   * per-slice {@code amounts} (the Trial Balance keys by account and dimension, ETP-6293).
   */
  static void write(List<String> rowKeys, JSONArray data, JSONObject meta, String breakdown,
      List<LocalDate[]> slices, List<Map<String, BigDecimal>> amounts) throws JSONException {
    JSONArray periods = new JSONArray();
    for (LocalDate[] slice : slices) {
      periods.put(new JSONObject().put("key", sliceKey(slice))
          .put(AbstractSqlReportHandler.PARAM_DATE_FROM, format(slice[0]))
          .put(AbstractSqlReportHandler.PARAM_DATE_TO, format(slice[1])));
    }
    for (int i = 0; i < rowKeys.size(); i++) {
      JSONObject byPeriod = new JSONObject();
      for (int s = 0; s < slices.size(); s++) {
        byPeriod.put(sliceKey(slices.get(s)),
            amounts.get(s).getOrDefault(rowKeys.get(i), BigDecimal.ZERO));
      }
      data.getJSONObject(i).put("byPeriod", byPeriod);
    }
    meta.put(AbstractAccountTreeReportHandler.PARAM_BREAKDOWN, breakdown);
    meta.put("periods", periods);
  }

  private static LocalDate[] queryYearBounds(String yearId) {
    Object[] bounds = (Object[]) OBDal.getInstance().getSession()
        .createNativeQuery("SELECT MIN(p.startdate), MAX(p.enddate) FROM c_period p "
            + "WHERE p.c_year_id = :yearId")
        .setParameter(AbstractAccountTreeReportHandler.PARAM_YEAR_ID, yearId)
        .uniqueResult();
    return new LocalDate[] {
        AbstractAccountTreeReportHandler.toLocalDate(bounds == null ? null : bounds[0]),
        AbstractAccountTreeReportHandler.toLocalDate(bounds == null ? null : bounds[1]) };
  }

  private static String format(LocalDate date) {
    return date == null ? "" : date.format(AbstractSqlReportHandler.DATE_FORMATTER);
  }
}
