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
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.financialmgmt.payment.FIN_PaymentSchedule;
import org.openbravo.model.financialmgmt.payment.FIN_PaymentScheduleDetail;
import org.openbravo.module.remittance.Remittance;
import org.openbravo.module.remittance.RemittanceLine;

import com.etendoerp.go.schemaforge.RemittanceDueItems.Criteria;
import com.etendoerp.go.schemaforge.RemittanceDueItems.IncludedDue;
import com.etendoerp.go.schemaforge.util.NeoActionContract;
import com.etendoerp.go.schemaforge.util.NeoActionContract.Param;

/**
 * ETP-6516 — «Actualizar línea» ({@value #ACTION}): re-links a remittance line to the free part of
 * its invoice due. A declared action of the remittance header ({@link RemittanceHeaderHandler});
 * the record id is the remittance.
 *
 * <p><b>Why.</b> A line points at one payment schedule detail. When a payment is registered on the
 * invoice after the line was added, Etendo splits the due's detail: the paid part keeps the line,
 * the rest is a new free detail. The line then points at a detail that is already paid:
 * {@link RemittanceFileLineCheck#freeAmount} is 0, Classic refuses to process it ({@code Out of
 * range payment amount}) and the free part cannot be remitted. {@code syncDueItems} cannot fix it
 * either: when the amount stays the same it leaves the line alone.
 *
 * <p><b>What it does</b>, in one transaction: takes the amount the due has in this remittance
 * (all its lines), caps it at the free part of the due (the candidate rules of
 * {@link RemittanceDueItems#outstandingOf}, so a part held by another unprocessed remittance is not
 * counted), removes those lines and adds the due back through Classic's own selection handler
 * ({@link RemittanceDueSelection}) with that amount, which spreads it over the due's free details.
 * The new lines go to the end of the remittance. A refusal by REM, or a line that still points at a
 * taken detail ({@link RemittanceTakenDetailsGuard}), rolls everything back.
 *
 * <p>Refused with 422: {@value #MSG_NOT_FOUND} (the line is not in this remittance),
 * {@value #MSG_NO_DUE} (a line with no invoice due) and {@value #MSG_NOTHING_FREE} (nothing of the
 * due is left to remit: the line can only be removed). A processed remittance is refused by the
 * header's action router before this class runs.
 */
final class RemittanceLineRefresh {

  private static final Logger log = LogManager.getLogger(RemittanceLineRefresh.class);

  static final String ACTION = "refreshLine";
  static final String P_LINE_ID = "lineId";

  static final String MSG_NOT_FOUND = "ETGO_RemittanceLineRefreshNotFound";
  static final String MSG_NO_DUE = "ETGO_RemittanceLineRefreshNoDue";
  static final String MSG_NOTHING_FREE = "ETGO_RemittanceLineRefreshNothingFree";

  private RemittanceLineRefresh() {
  }

  static void addContract(Map<String, NeoActionContract> contracts) {
    contracts.put(ACTION, NeoActionContract.write(ACTION,
        "Re-links a remittance line to the free part of its invoice due, for a line whose detail "
            + "received a payment after it was added to the remittance (the file check reports it "
            + "as ETGO_RemittanceFileLineDueSettled). Removes the lines the due has in this "
            + "remittance and adds the due back with the amount they had, capped at what is still "
            + "free; in one transaction. Not available on a processed remittance. Refused with "
            + "ETGO_RemittanceLineRefreshNotFound (the line is not in this remittance), "
            + "ETGO_RemittanceLineRefreshNoDue (a line with no invoice due) or "
            + "ETGO_RemittanceLineRefreshNothingFree (nothing of the due is left to remit). "
            + "Returns refreshed (true), amount (what the due now has in the remittance) and "
            + "message.",
        Param.required(P_LINE_ID, NeoActionContract.TYPE_STRING,
            "Id of the line to refresh, as the file check reports it (problems[].lineId)."))
        .withIdDescription("the id of the remittance"));
  }

  static boolean serves(String action) {
    return ACTION.equals(action);
  }

  /**
   * Re-links the line to the free part of its due.
   *
   * @param remittance the (unprocessed) remittance
   * @param params     {@value #P_LINE_ID}
   * @return {@code {refreshed, amount, message}}, or the 422
   * @throws JSONException if the answer cannot be built
   */
  static NeoResponse refresh(Remittance remittance, JSONObject params) throws JSONException {
    Criteria criteria = Criteria.of(remittance);
    if (criteria == null) {
      return NeoMessageText.error(NeoActionContract.SC_UNPROCESSABLE,
          RemittanceDueItems.MSG_TYPE_OR_ACCOUNT_MISSING);
    }
    RemittanceLine line = lineOf(remittance, StringUtils.trimToNull(params.optString(P_LINE_ID,
        null)));
    if (line == null) {
      return NeoMessageText.error(NeoActionContract.SC_UNPROCESSABLE, MSG_NOT_FOUND);
    }
    FIN_PaymentScheduleDetail psd = line.getPaymentScheduleDetail();
    FIN_PaymentSchedule due = psd != null ? psd.getInvoicePaymentSchedule() : null;
    if (due == null) {
      return NeoMessageText.error(NeoActionContract.SC_UNPROCESSABLE, MSG_NO_DUE);
    }
    String dueId = due.getId();
    BigDecimal free = RemittanceDueItems.outstandingOf(criteria, Set.of(dueId)).get(dueId);
    if (free == null || free.signum() == 0) {
      return NeoMessageText.error(NeoActionContract.SC_UNPROCESSABLE, MSG_NOTHING_FREE,
          due.getInvoice() != null ? due.getInvoice().getDocumentNo() : "-");
    }
    IncludedDue included = RemittanceDueItems.includedDues(remittance).get(dueId);
    BigDecimal amount = cappedAmount(included != null ? included.amount : line.getAmount(), free);
    return apply(remittance, included != null ? included.lineIds : List.of(line.getId()), dueId,
        amount, free);
  }

  /**
   * The amount the refreshed due takes: what its lines held, never more than the free part, and
   * the free part itself when the lines' amount is missing, zero or of the other sign.
   *
   * @param current what the due's lines hold, may be {@code null}
   * @param free    the free part of the due, not zero
   * @return the amount to remit
   */
  static BigDecimal cappedAmount(BigDecimal current, BigDecimal free) {
    boolean usable = current != null && current.signum() == free.signum()
        && current.abs().compareTo(free.abs()) <= 0;
    return usable ? current : free;
  }

  private static NeoResponse apply(Remittance remittance, List<String> lineIds, String dueId,
      BigDecimal amount, BigDecimal free) throws JSONException {
    RemittanceDueItems.deleteLines(remittance, lineIds);
    OBDal.getInstance().flush();
    JSONArray selection = new JSONArray().put(RemittanceDueSelection.row(dueId, amount, free));
    NeoResponse result = RemittanceDueSelection.run(RemittanceDueSelection.params(remittance,
        selection));
    String failure = RemittanceDueSelection.failureText(result);
    if (failure != null) {
      log.warn("refreshLine on remittance {} refused by REM: {}", remittance.getId(), failure);
      RemittanceDueItems.rollback();
      return NeoMessageText.error(NeoActionContract.SC_UNPROCESSABLE,
          RemittanceDueItems.MSG_SELECTION_FAILED, failure);
    }
    NeoResponse taken = RemittanceTakenDetailsGuard.refuse(remittance);
    if (taken != null) {
      return taken;
    }
    JSONObject body = new JSONObject();
    body.put("refreshed", true);
    body.put(RemittanceDueItems.P_AMOUNT, amount);
    body.put("message", RemittanceDueSelection.successText(result, 1L));
    return NeoResponse.ok(body);
  }

  /**
   * Seam: the line, when it belongs to {@code remittance}.
   *
   * @param remittance the remittance
   * @param lineId     the line id, may be blank
   * @return the line, or {@code null}
   */
  static RemittanceLine lineOf(Remittance remittance, String lineId) {
    if (lineId == null) {
      return null;
    }
    RemittanceLine line = OBDal.getInstance().get(RemittanceLine.class, lineId);
    return line != null && line.getRemittance() != null
        && remittance.getId().equals(line.getRemittance().getId()) ? line : null;
  }
}
