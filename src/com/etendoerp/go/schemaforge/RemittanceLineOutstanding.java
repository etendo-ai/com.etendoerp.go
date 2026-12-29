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
 * All portions are Copyright © 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */

package com.etendoerp.go.schemaforge;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.LinkedHashSet;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.module.remittance.Remittance;
import org.openbravo.module.remittance.RemittanceLine;

/**
 * ETP-6247 — the remittance lines' «Pendiente» ({@value #KEY_DUE_OUTSTANDING}) once the remittance
 * is no longer pending.
 *
 * <p><b>The problem.</b> The field is a path field, {@code paymentScheduleDetail.amount}: the
 * detail the line points to. While the remittance is pending ({@value #STATUS_PENDING}) that detail
 * IS the free part of the due, and it is the {@code maxField}/{@code resetToField} of «A remesar».
 * When the remittance is processed, Classic splits the due's detail into the remitted part (linked
 * to the {@code REM_SENT} payment the line points to) and a new free part, so the line keeps
 * showing the remitted amount while the invoice still has the rest not remitted (its header pill
 * already says so).
 *
 * <p><b>The rule.</b> For a remittance NOT in {@value #STATUS_PENDING}, {@value #KEY_DUE_OUTSTANDING}
 * is the due's free amount: the sum of the details of the line's invoice due with no payment, the
 * {@code payable} value the invoice's payment plan already reads
 * ({@link InvoicePaymentPlanHandler#amountsOf}; not a second definition). A due remitted in full
 * and collected is 0; one remitted in part is the unremitted rest. A pending remittance is left
 * untouched.
 *
 * <p><b>Why an {@code afterHandle} override and not a column.</b> This is a deliberate, documented
 * exception to the rule «no synthetic field injected from {@code afterHandle()} to feed a list
 * column»: the lines grid is not filterable or sortable by this column (nobody searches the lines
 * of a remittance by what is left to remit; the window's filters are on the header), and the value
 * OVERRIDES an existing path field of the same name rather than adding an unbacked one, so there
 * is no filter or sort that could silently disagree with the grid. The computation is one batched
 * query pair per page (lines to dues, dues to free amounts), tenant-filtered by the readable
 * clients. It is fail-safe: on any error the original value is kept and the error is logged.
 */
final class RemittanceLineOutstanding {

  private static final Logger log = LogManager.getLogger(RemittanceLineOutstanding.class);

  static final String KEY_DUE_OUTSTANDING = "dueOutstanding";
  /** {@code REM_REMITTANCE.REMITTANCE_STATUS} of a remittance still being edited. */
  static final String STATUS_PENDING = "PE";

  private RemittanceLineOutstanding() {
  }

  /**
   * Overrides {@value #KEY_DUE_OUTSTANDING} on the rows of a lines response whose remittance is not
   * pending. Total: never throws, a failure leaves the rows as they came.
   *
   * @param rows the response's data rows, mutated in place
   */
  static void apply(JSONArray rows) {
    try {
      List<String> ids = idsWithOutstanding(rows);
      if (ids.isEmpty()) {
        return;
      }
      Map<String, String> dueByLine = dueOfNonPendingLines(ids);
      if (dueByLine.isEmpty()) {
        return;
      }
      Map<String, BigDecimal[]> amounts =
          InvoicePaymentPlanHandler.amountsOf(new LinkedHashSet<>(dueByLine.values()));
      overrideOutstanding(rows, dueByLine, amounts);
    } catch (Exception e) {
      log.error("Could not compute the lines' Pendiente from the free part of their dues; "
          + "keeping the stored amounts", e);
    }
  }

  /** Ids of the rows that carry the field this class may override. */
  private static List<String> idsWithOutstanding(JSONArray rows) {
    List<String> ids = new ArrayList<>();
    for (int i = 0; i < rows.length(); i++) {
      JSONObject row = rows.optJSONObject(i);
      String id = row != null ? row.optString("id", null) : null;
      if (id != null && !id.isEmpty() && row.has(KEY_DUE_OUTSTANDING)) {
        ids.add(id);
      }
    }
    return ids;
  }

  /** Writes the due's free amount over the stored value of each row that has a due. */
  private static void overrideOutstanding(JSONArray rows, Map<String, String> dueByLine,
      Map<String, BigDecimal[]> amounts) throws JSONException {
    for (int i = 0; i < rows.length(); i++) {
      JSONObject row = rows.optJSONObject(i);
      String due = row == null ? null : dueByLine.get(row.optString("id", null));
      BigDecimal[] pair = due == null ? null : amounts.get(due);
      if (pair != null) {
        row.put(KEY_DUE_OUTSTANDING, pair[0]);
      }
    }
  }

  /** Line id to due (invoice payment schedule) id, for the lines of a non-pending remittance. */
  static Map<String, String> dueOfNonPendingLines(List<String> lineIds) {
    Map<String, String> due = new HashMap<>();
    OBContext.setAdminMode(true);
    try {
      List<Object[]> found = OBDal.getInstance().getSession().createQuery(
          "select rl.id, rl.remittance." + Remittance.PROPERTY_REMITTANCESTATUS
              + ", rl.paymentScheduleDetail.invoicePaymentSchedule.id from "
              + RemittanceLine.ENTITY_NAME + " as rl where rl.id in (:ids)"
              + " and rl.client.id in (:clients)"
              + " and rl.paymentScheduleDetail.invoicePaymentSchedule is not null",
          Object[].class)
          .setParameterList("ids", lineIds)
          .setParameterList("clients", clientsOf(OBContext.getOBContext().getReadableClients()))
          .list();
      for (Object[] row : found) {
        if (isNotPending((String) row[1])) {
          due.put((String) row[0], (String) row[2]);
        }
      }
    } finally {
      OBContext.restorePreviousMode();
    }
    return due;
  }

  /** A pending remittance, or one with no status, keeps the stored amount. */
  static boolean isNotPending(String status) {
    return status != null && !status.isEmpty() && !STATUS_PENDING.equals(status);
  }

  private static Set<String> clientsOf(String[] readable) {
    Set<String> clients = new LinkedHashSet<>();
    if (readable != null) {
      Collections.addAll(clients, readable);
    }
    if (clients.isEmpty()) {
      clients.add("-");
    }
    return clients;
  }
}
