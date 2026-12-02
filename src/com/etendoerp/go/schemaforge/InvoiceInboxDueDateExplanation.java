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

import static com.etendoerp.go.schemaforge.InvoiceInboxPaymentTerms.PRINTED_DUE;
import static com.etendoerp.go.schemaforge.InvoiceInboxPaymentTerms.REQUESTED_DUE;
import static com.etendoerp.go.schemaforge.InvoiceInboxPaymentTerms.SHIFTED;
import static com.etendoerp.go.schemaforge.ocr.InvoiceInboxPaymentEvidence.parseDate;

import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDate;

import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.service.OBDal;

/**
 * Why the shown due date may differ from the one asked for (ETP-6360): the date the user typed and
 * whether the term's next-business-day shift is the only difference, so the review can say so.
 * The header carries {@code requestedDueDate} and {@code dueDateShifted}.
 */
final class InvoiceInboxDueDateExplanation {
  /** Native business-day logic: {@code c_paymentduedate} skips ISO weekdays 6 and 7 only. */
  private static final String SQL_NON_BUSINESS_DAY = """
      select c_get_isoweek_day(cast(? as timestamp)) >= 6
      """;

  private InvoiceInboxDueDateExplanation() {
  }

  /**
   * Records the explanation: the date the user typed (cleared by any other edit) and whether the
   * term's next-business-day shift explains the difference. The reference is the typed date, else
   * the printed one at initialization; every other recalculation clears the flag, as the shown
   * date then moved for another reason.
   *
   * @param header    the review header, updated in place
   * @param typed     the date the user typed, or {@code null}
   * @param choice    the term and native due date now in the header, or {@code null}
   * @param reference the date the shown one is compared with, or {@code null}
   * @throws JSONException when the header cannot be written
   */
  static void store(JSONObject header, LocalDate typed, InvoiceInboxPaymentTerms.Choice choice,
      LocalDate reference) throws JSONException {
    header.put(REQUESTED_DUE, InvoiceInboxPaymentTerms.json(typed))
        .put(SHIFTED, shifted(choice, reference));
  }

  /** What the explanation says: the requested date and whether the shift explains the difference. */
  static String summary(JSONObject header) {
    return InvoiceInboxPaymentTerms.text(header, REQUESTED_DUE) + "|" + header.optBoolean(SHIFTED);
  }

  /** The date the shown due date is compared with: the typed one, else the printed one. */
  static LocalDate reference(JSONObject header) {
    LocalDate typed = parseDate(InvoiceInboxPaymentTerms.text(header, REQUESTED_DUE));
    return typed != null ? typed : parseDate(InvoiceInboxPaymentTerms.text(header, PRINTED_DUE));
  }

  /**
   * Whether the due date of {@code choice} differs from {@code requested} only because the term
   * moves a non-business day to the next business day. The weekday test is the native
   * calculation's own ({@code c_get_isoweek_day}, as {@code c_paymentduedate} applies it).
   */
  static boolean shifted(InvoiceInboxPaymentTerms.Choice choice, LocalDate requested) {
    return choice != null && requested != null && choice.nextBusinessDay()
        && choice.due() != null && !requested.equals(choice.due()) && isNonBusinessDay(requested);
  }

  private static boolean isNonBusinessDay(LocalDate day) {
    return Boolean.TRUE.equals(OBDal.getInstance().getSession().doReturningWork(connection -> {
      try (PreparedStatement statement = connection.prepareStatement(SQL_NON_BUSINESS_DAY)) {
        statement.setDate(1, Date.valueOf(day));
        try (ResultSet result = statement.executeQuery()) {
          return result.next() && result.getBoolean(1);
        }
      }
    }));
  }
}
