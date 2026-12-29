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

import static com.etendoerp.go.schemaforge.InvoiceInboxPaymentTerms.BY_ID;
import static com.etendoerp.go.schemaforge.InvoiceInboxPaymentTerms.DUE;
import static com.etendoerp.go.schemaforge.InvoiceInboxPaymentTerms.NO_LINES;
import static com.etendoerp.go.schemaforge.InvoiceInboxPaymentTerms.SIMPLE_BY_DAYS;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDate;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.financialmgmt.payment.PaymentTerm;

import com.etendoerp.go.schemaforge.InvoiceInboxPaymentTerms.Choice;
import com.etendoerp.go.schemaforge.data.IncomingDocument;
import com.etendoerp.go.schemaforge.handlers.PaymentTermHandler;

/**
 * The payment term an inbox document proposes to create (ETP-6360, decisions D5, D6, D13): finding
 * or creating it at confirmation under a per-client lock, and the sibling-organization check that
 * keeps a creation the payment-term rules would refuse from ever being proposed.
 */
final class InvoiceInboxPaymentTermProposal {
  private static final Logger log = LogManager.getLogger(InvoiceInboxPaymentTermProposal.class);
  private static final String SPEC_PAYMENT_TERM = "payment-term";
  private static final String ENTITY_HEADER = "header";
  private static final String ORGANIZATION = "organization";
  private static final String SQL_LOCK = """
      select cast(pg_advisory_xact_lock(hashtext(?)) as text)
      """;
  /** A simple term of the client with these days in ANY organization, active first (name, org name). */
  private static final String SQL_CLIENT_WIDE =
      "select pt.name, o.name from c_paymentterm pt join ad_org o on o.ad_org_id = pt.ad_org_id"
          + " where pt.ad_client_id = ? and pt.isduefixed = 'N'"
          + " and coalesce(pt.fixmonthoffset, 0) = 0 and pt.netdays = ? and " + NO_LINES
          + " order by pt.isactive desc, pt.name, pt.c_paymentterm_id limit 1";

  private InvoiceInboxPaymentTermProposal() {
  }

  /**
   * A simple term of those days that exists in the client but outside the document's organization
   * tree: it cannot be reused, and creating another would be refused by the payment-term rules (one
   * per client and days). Reuse stays scoped to the organization tree.
   *
   * @param row  the inbox row
   * @param days the days of the proposal
   * @return the term name and its organization name, or an empty array when there is none
   */
  static String[] outsideTheTree(IncomingDocument row, long days) {
    if (row.getClient() == null) {
      return new String[0];
    }
    String client = row.getClient().getId();
    return OBDal.getInstance().getSession().doReturningWork(connection -> {
      try (PreparedStatement statement = connection.prepareStatement(SQL_CLIENT_WIDE)) {
        statement.setString(1, client);
        statement.setLong(2, days);
        try (ResultSet result = statement.executeQuery()) {
          return result.next() ? new String[] { result.getString(1), result.getString(2) } : new String[0];
        }
      }
    });
  }

  /**
   * Refuses an edit whose days belong to a term outside the organization tree, naming the term and
   * its organization, so no creation is ever proposed for it (decision D13).
   *
   * @param row  the inbox row
   * @param days the days of the proposal
   */
  static void refuseIfOutsideTheTree(IncomingDocument row, long days) {
    String[] outside = outsideTheTree(row, days);
    if (outside.length > 0) {
      throw InvoiceInboxApplyValues.paymentTermOutOfOrg(DUE, outside[0], outside[1]);
    }
  }

  /**
   * The simple term of the proposed days inside the invoice transaction, with serialized creation:
   * reused, reactivated when inactive, or created through the payment-term customization.
   *
   * @return the term, or {@code null} when the days are out of range or the creation answered none
   * @throws JSONException when the creation operation cannot be built
   */
  static Choice resolve(JSONObject header, IncomingDocument row, LocalDate invoiceDate, long days)
      throws JSONException {
    if (!PaymentTermHandler.isInRange(days)) {
      return null;
    }
    lockCreation(row, days);
    Choice existing = InvoiceInboxPaymentTerms.lookup(header, row, invoiceDate, SIMPLE_BY_DAYS,
        days);
    if (existing == null) {
      return createTerm(header, row, invoiceDate, days);
    }
    if (!existing.active()) {
      PaymentTerm term = OBDal.getInstance().get(PaymentTerm.class, existing.id());
      term.setActive(true);
      OBDal.getInstance().save(term);
      OBDal.getInstance().flush();
      log.info("Invoice inbox reactivated the inactive payment term {} of document {}",
          existing.id(), row.getId());
    }
    return existing;
  }

  private static void lockCreation(IncomingDocument row, long days) {
    String key = "invoice-inbox:payment-term:" + row.getClient().getId() + ":" + days;
    OBDal.getInstance().getSession().doWork(connection -> {
      try (PreparedStatement statement = connection.prepareStatement(SQL_LOCK)) {
        statement.setString(1, key);
        statement.execute();
      }
    });
  }

  /**
   * Creates the term through the {@code payment-term} spec, so its name, search key, next business
   * day and the duplicate and range checks are the ones of the regular payment-term creation
   * ({@link PaymentTermHandler}); a refusal fails the confirmation at the {@code paymentTerm} step.
   */
  private static Choice createTerm(JSONObject header, IncomingDocument row, LocalDate invoiceDate,
      long days) throws JSONException {
    JSONObject body = new JSONObject().put(PaymentTerm.PROPERTY_OVERDUEPAYMENTDAYSRULE, days)
        .put(ORGANIZATION, row.getOrganization().getId());
    JSONArray ops = new JSONArray().put(InvoiceInboxConfirmWork.op(
        InvoiceInboxConfirmWork.OP_TERM, SPEC_PAYMENT_TERM, ENTITY_HEADER, null, body));
    String id = InvoiceInboxConfirmWork.runOps(ops).get(InvoiceInboxConfirmWork.OP_TERM);
    return id == null ? null
        : InvoiceInboxPaymentTerms.lookup(header, row, invoiceDate, BY_ID, id);
  }
}
