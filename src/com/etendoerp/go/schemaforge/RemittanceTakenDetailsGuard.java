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

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.openbravo.dal.service.OBDal;
import org.openbravo.module.remittance.Remittance;
import org.openbravo.module.remittance.RemittanceLine;

import com.etendoerp.go.schemaforge.util.NeoActionContract;

/**
 * The taken-detail guard of «Seleccionar desde factura» ({@link RemittanceDueItems}, CP-16 of
 * ETP-6247): after Classic's selection wrote the lines, none may point to a schedule detail that is
 * already paid or held by another unprocessed remittance. Split out of {@link RemittanceDueItems}
 * to keep that class small; stateless, plain static utility.
 */
final class RemittanceTakenDetailsGuard {

  /** The 422 message key; {0} = the invoice numbers. */
  static final String MSG_DETAIL_TAKEN = "ETGO_RemittanceDueDetailAlreadyTaken";

  // Same logger as before the split, so existing log routing and filters keep matching.
  private static final Logger log = LogManager.getLogger(RemittanceDueItems.class);
  /** HQL parameter of the remittance id. */
  private static final String Q_REMITTANCE = "remittance";

  private RemittanceTakenDetailsGuard() {
  }

  /**
   * CP-16 guard (ETP-6247), independent of the REM version: after Classic's
   * {@code REMSelectInvoicesAndOrders} wrote the lines, every line of {@code remittance} must point
   * to a FREE schedule detail: not linked to a payment ({@code paymentDetails is null}) and not
   * held by another unprocessed remittance. Up to REM 5.2.0, {@code addPaymentsToDetail} took every
   * detail of the due when the amount asked equalled the due's pending amount, including the part
   * already remitted and confirmed elsewhere (REM fixed it in 5.2.1, ETP-5827); a GO candidate
   * check alone cannot see that, since it runs before REM picks the details. A taken detail rolls
   * the whole operation back and answers 422 {@value #MSG_DETAIL_TAKEN}, {0} = the invoices.
   *
   * @param remittance the remittance the selection wrote to
   * @return the 422, or {@code null} when every line points to a free detail
   */
  static NeoResponse refuse(Remittance remittance) {
    OBDal.getInstance().flush();
    List<Object[]> taken = takenLines(remittance);
    if (taken.isEmpty()) {
      return null;
    }
    Set<String> documents = new TreeSet<>();
    List<String> lineIds = new ArrayList<>();
    for (Object[] row : taken) {
      lineIds.add((String) row[0]);
      if (row[1] != null) {
        documents.add((String) row[1]);
      }
    }
    log.warn("remittance {}: lines {} point to schedule details already paid or in another draft"
        + " remittance (REM older than 5.2.1?); rolled back", remittance.getId(), lineIds);
    RemittanceDueItems.rollback();
    return NeoMessageText.error(NeoActionContract.SC_UNPROCESSABLE, MSG_DETAIL_TAKEN,
        documents.isEmpty() ? "-" : String.join(", ", documents));
  }

  /**
   * @return {@code {lineId, invoice documentNo}} of each line of {@code remittance} whose schedule
   *     detail is linked to a payment or is in another unprocessed remittance
   */
  static List<Object[]> takenLines(Remittance remittance) {
    return OBDal.getInstance().getSession().createQuery("select rl.id, inv.documentNo from "
        + RemittanceLine.ENTITY_NAME + " as rl join rl.paymentScheduleDetail as psd"
        + " left join psd.invoicePaymentSchedule as ips left join ips.invoice as inv"
        + " where rl.remittance.id = :remittance and (psd.paymentDetails is not null"
        + " or exists (select 1 from " + RemittanceLine.ENTITY_NAME + " as other"
        + " where other.paymentScheduleDetail.id = psd.id and other.remittance.id <> :remittance"
        + " and other.remittance.processed = false))", Object[].class)
        .setParameter(Q_REMITTANCE, remittance.getId())
        .list();
  }

}
