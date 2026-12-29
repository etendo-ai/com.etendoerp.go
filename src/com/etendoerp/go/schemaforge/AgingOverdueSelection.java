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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

/**
 * Overdue-only projection and contact selection (visible/expanded) for the aging reports
 * (ETP-6741), shared by {@link AgingReportHandler} and its payables subclass.
 *
 * <p>Pure functions over the report JSON: no CDI, no DAO access, no entity knowledge. The
 * supplied contact ids can only select from the authorized rows already returned by AgingDao.</p>
 */
final class AgingOverdueSelection {

  static final String PARAM_VISIBLE_IDS = "visibleContactIds";
  static final String PARAM_EXPANDED_IDS = "expandedContactIds";

  private static final String[] OVERDUE_COLUMNS = {
      AgingReportHandler.COL_DAYS30, AgingReportHandler.COL_DAYS60, AgingReportHandler.COL_DAYS90,
      AgingReportHandler.COL_DAYS120, AgingReportHandler.COL_DAYS150PLUS };

  private AgingOverdueSelection() {
  }

  /** True when a contact selection is present but is not a JSON array. */
  static boolean hasInvalidSelection(JSONObject body) {
    return (body.has(PARAM_VISIBLE_IDS) && body.optJSONArray(PARAM_VISIBLE_IDS) == null)
        || (body.has(PARAM_EXPANDED_IDS) && body.optJSONArray(PARAM_EXPANDED_IDS) == null);
  }

  static boolean hasVisibleIds(JSONObject body) {
    return body.has(PARAM_VISIBLE_IDS);
  }

  static JSONArray visibleIds(JSONObject body) {
    return body.optJSONArray(PARAM_VISIBLE_IDS);
  }

  /** The expanded contact ids, or {@code null} when the request carries no expanded selection. */
  static Set<String> expandedFilter(JSONObject body) {
    JSONArray expanded = body.optJSONArray(PARAM_EXPANDED_IDS);
    return expanded == null ? null : contactIds(expanded);
  }

  /**
   * Whether detail documents are wanted: the legacy {@code showDetails} flag when no expanded
   * selection is sent, otherwise only when one of the returned rows is expanded.
   */
  static boolean wantsDetails(JSONObject body, JSONArray rows) throws JSONException {
    Set<String> expandedIds = expandedFilter(body);
    return expandedIds == null
        ? body.optBoolean("showDetails", false)
        : hasExpandedContact(rows, expandedIds);
  }

  /**
   * Projects the overdue balances and honors the screen's visible contact order for exports.
   * The supplied IDs can only select from the authorized rows already returned by AgingDao.
   */
  static JSONArray selectSummaryRows(JSONArray rows, boolean overdueOnly, JSONArray visibleIds)
      throws JSONException {
    JSONArray selected = overdueOnly ? overdueSummaryRows(rows) : rows;
    if (visibleIds == null) {
      return selected;
    }
    Map<String, JSONObject> byContact = new LinkedHashMap<>();
    for (int i = 0; i < selected.length(); i++) {
      JSONObject row = selected.getJSONObject(i);
      byContact.put(row.getString(AgingReportHandler.PARAM_BP_ID), row);
    }
    JSONArray ordered = new JSONArray();
    for (String id : contactIds(visibleIds)) {
      JSONObject row = byContact.get(id);
      if (row != null) {
        ordered.put(row);
      }
    }
    return ordered;
  }

  private static JSONArray overdueSummaryRows(JSONArray rows) throws JSONException {
    JSONArray overdue = new JSONArray();
    for (int i = 0; i < rows.length(); i++) {
      JSONObject row = rows.getJSONObject(i);
      BigDecimal total = overdueAmount(row);
      if (total.signum() > 0) {
        row.put(AgingReportHandler.COL_CURRENT, BigDecimal.ZERO);
        row.put(AgingReportHandler.COL_TOTAL, total);
        row.put(AgingReportHandler.COL_NET, total.subtract(AgingReportHandler.toBigDecimal(row.optString(AgingReportHandler.COL_CREDITS, "0"))));
        overdue.put(row);
      }
    }
    return overdue;
  }

  private static BigDecimal overdueAmount(JSONObject row) {
    BigDecimal total = BigDecimal.ZERO;
    for (String column : OVERDUE_COLUMNS) {
      total = total.add(AgingReportHandler.toBigDecimal(row.optString(column, "0")));
    }
    return total;
  }

  private static Set<String> contactIds(JSONArray ids) {
    Set<String> ordered = new LinkedHashSet<>();
    for (int i = 0; ids != null && i < ids.length(); i++) {
      if (ids.opt(i) instanceof String id) {
        ordered.add(id);
      }
    }
    return ordered;
  }

  private static boolean hasExpandedContact(JSONArray rows, Set<String> expandedIds)
      throws JSONException {
    for (int i = 0; i < rows.length(); i++) {
      if (expandedIds.contains(rows.getJSONObject(i).getString(AgingReportHandler.PARAM_BP_ID))) {
        return true;
      }
    }
    return false;
  }

  /** The amount columns of a summary row, in display order. */
  private static final String[] AMOUNT_COLUMNS =
      { AgingReportHandler.COL_CURRENT, AgingReportHandler.COL_DAYS30, AgingReportHandler.COL_DAYS60, AgingReportHandler.COL_DAYS90, AgingReportHandler.COL_DAYS120, AgingReportHandler.COL_DAYS150PLUS, AgingReportHandler.COL_TOTAL,
          AgingReportHandler.COL_CREDITS, AgingReportHandler.COL_NET };

  /** ETP-5852 (M-36): the sum of every amount column over the partner rows. */
  static JSONObject sumColumns(JSONArray rows) throws JSONException {
    JSONObject totals = new JSONObject();
    for (String column : AMOUNT_COLUMNS) {
      BigDecimal sum = BigDecimal.ZERO;
      for (int i = 0; i < rows.length(); i++) {
        sum = sum.add(AgingReportHandler.toBigDecimal(rows.getJSONObject(i).optString(column, "0")));
      }
      totals.put(column, sum);
    }
    totals.put("partners", rows.length());
    return totals;
  }

  static void attachSelectedDetails(JSONArray rows, Map<String, JSONArray> docsByBp,
      boolean overdueOnly, Set<String> expandedIds) throws JSONException {
    for (int i = 0; i < rows.length(); i++) {
      JSONObject row = rows.getJSONObject(i);
      String bpId = row.optString(AgingReportHandler.PARAM_BP_ID, "");
      if (expandedIds == null || expandedIds.contains(bpId)) {
        JSONArray docs = docsByBp.getOrDefault(bpId, new JSONArray());
        row.put("docs", overdueOnly ? overdueDocuments(docs) : docs);
      }
    }
  }

  private static JSONArray overdueDocuments(JSONArray docs) throws JSONException {
    JSONArray overdue = new JSONArray();
    for (int i = 0; i < docs.length(); i++) {
      JSONObject doc = docs.getJSONObject(i);
      if (overdueAmount(doc).signum() != 0) {
        doc.put(AgingReportHandler.COL_CURRENT, BigDecimal.ZERO);
        overdue.put(doc);
      }
    }
    return overdue;
  }
}
