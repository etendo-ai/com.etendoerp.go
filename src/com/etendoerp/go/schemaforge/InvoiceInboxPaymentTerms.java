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

import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_HEADER;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_ID;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_INVOICE_DATE;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_VENDOR;
import static com.etendoerp.go.schemaforge.ocr.InvoiceInboxPaymentEvidence.parseDate;

import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Types;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Objects;

import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.financialmgmt.payment.PaymentTerm;

import com.etendoerp.go.schemaforge.data.IncomingDocument;
import com.etendoerp.go.schemaforge.handlers.PaymentTermCreateDefaults;
import com.etendoerp.go.schemaforge.handlers.PaymentTermHandler;
import com.etendoerp.go.schemaforge.ocr.InvoiceInboxPaymentEvidence;
import com.etendoerp.go.schemaforge.util.NeoDateFormat;

/**
 * Resolves the single scheduled due date of an inbox document using the purchase invoice's native
 * date calculation ({@code c_paymentduedate}, with the vendor's fixed purchase pay days).
 *
 * <p>A term is identified by its days (ETP-6360 decisions D3-D6): a due date reuses an existing
 * simple term (days only, no fixed day, no month offset, no installments) of the client with those
 * days, whatever its next-business-day setting, and the date shown is the one native Etendo will
 * generate. A term that does not exist is created at confirmation through the payment-term
 * customization ({@link PaymentTermHandler}), never by a second set of rules here; an inactive one
 * is reactivated.</p>
 */
final class InvoiceInboxPaymentTerms {
  static final String PAYMENT_TERMS = "paymentTerms";
  static final String PROPOSED = "proposedPaymentTerms";
  static final String DUE = "dueDate";
  static final String TERM_ID = "paymentTermId";
  static final String NEW_DAYS = "newPaymentTermDays";
  static final String PRINTED_DUE = "printedDueDate";
  static final String MIXED = "mixedPaymentSchedule";
  static final String PRINTED_TERMS = "printedPaymentTerms";
  /** The due date the user typed, kept to explain a shown date that differs from it (or null). */
  static final String REQUESTED_DUE = "requestedDueDate";
  /**
   * Whether the shown due date differs from the requested one (typed, else printed) only because
   * the term moves a non-business day to the next business day.
   */
  static final String SHIFTED = "dueDateShifted";
  /**
   * Set at initialization when the printed due date was NOT used because the supplier's fixed pay
   * days cannot produce it (decision D22): the supplier's chain applied instead. Any explicit
   * payment edit or a vendor change clears it.
   */
  static final String PRINTED_UNREACHABLE = "printedDueUnreachable";
  /** Marks a proposal that an inactive term will satisfy: confirmation reactivates it (D24). */
  static final String REACTIVATE = "reactivate";
  /** Read-only: why a stored proposal can no longer be created (an out-of-organization term). */
  static final String PAYMENT_ERROR = "paymentError";
  /** What the AI proposed (term and due date), kept so the history is original versus final. */
  static final String ORIGINAL = "originalPayment";
  /** Why the supplier's own term was not used ({@link #NOTICE_SUPPLIER_INSTALLMENTS}), or null. */
  static final String NOTICE = "paymentNotice";
  static final String NOTICE_SUPPLIER_INSTALLMENTS = "supplierTermInstallments";
  /** The append-only log of the first implementation: no longer written, dropped when found. */
  private static final String LEGACY_HISTORY = "paymentHistory";
  private static final String NAME = "name";
  private static final String DAYS = "days";
  static final String BY_ID = " and pt.c_paymentterm_id = ?";
  static final String NO_LINES = """
      not exists (select 1 from c_paymenttermline ptl where ptl.c_paymentterm_id = pt.c_paymentterm_id)
      """;
  static final String SIMPLE_BY_DAYS =
      " and pt.isduefixed = 'N' and coalesce(pt.fixmonthoffset, 0) = 0 and pt.netdays = ? and "
          + NO_LINES;
  private static final String SELECTABLE_DEFAULT =
      " and pt.isdefault = 'Y' and pt.isactive = 'Y' and " + NO_LINES;
  private static final String BY_NAME = " and lower(pt.name) = lower(?)";
  private static final String SQL_DUE = """
      cast(c_paymentduedate(?, 'N',
          case when pt.isduefixed = 'Y' then pt.fixmonthday end,
          case when pt.isduefixed = 'Y' then pt.fixmonthday2 end,
          case when pt.isduefixed = 'Y' then pt.fixmonthday3 end,
          pt.netdays, pt.fixmonthoffset, pt.netday, pt.isnextbusinessday, cast(? as timestamp)) as date)
      """;
  private static final String SQL_TERMS = """
      select pt.c_paymentterm_id, pt.name, pt.netdays, calculated.due, pt.isactive = 'Y',
             exists (select 1 from c_paymenttermline ptl
                     where ptl.c_paymentterm_id = pt.c_paymentterm_id),
             pt.isnextbusinessday = 'Y'
      from c_paymentterm pt
      cross join lateral (select %s as due) calculated
      where pt.ad_client_id = ?
        and ad_isorgincluded(?, pt.ad_org_id, pt.ad_client_id) <> -1
      """.formatted(SQL_DUE);
  /** The due date of a simple days term that does not exist yet, as a create would define it. */
  private static final String SQL_NEW_DUE = """
      select cast(c_paymentduedate(?, 'N', cast(null as numeric), cast(null as numeric),
          cast(null as numeric), cast(? as numeric), 0, '%', ?, cast(? as timestamp)) as date)
      """;
  private static final String SQL_FIXED_PAY_DAYS = """
      select po_fixmonthday is not null from c_bpartner where c_bpartner_id = ? and ad_client_id = ?
      """;
  private static final String SQL_SUPPLIER_TERM = """
      select po_paymentterm_id from c_bpartner where c_bpartner_id = ? and ad_client_id = ?
      """;

  /**
   * A term and the due date the native calculation gives it. {@code id} is null for a proposal.
   *
   * @param active       whether the term is active
   * @param installments whether the term has installment lines (not supported by the inbox)
   * @param nextBusinessDay whether the term moves a non-business due date to the next business day
   * @param reactivate   whether this proposal is satisfied by reactivating an inactive term
   */
  record Choice(String id, String name, Long days, LocalDate due, boolean active,
      boolean installments, boolean nextBusinessDay, boolean reactivate) {
    Choice(String id, String name, Long days, LocalDate due) {
      this(id, name, days, due, true, false, false, false);
    }

    Choice(String id, String name, Long days, LocalDate due, boolean active,
        boolean installments, boolean nextBusinessDay) {
      this(id, name, days, due, active, installments, nextBusinessDay, false);
    }

    /** A selectable term: active and without installments. */
    boolean usable() {
      return active && !installments;
    }
  }

  private InvoiceInboxPaymentTerms() {
  }

  /**
   * Decorates old rows lazily: the payment terms and, independently, the payment method
   * ({@link InvoiceInboxPaymentMethods}).
   */
  static void initialize(JSONObject document, IncomingDocument row) throws JSONException {
    initializeTerms(document, row);
    InvoiceInboxPaymentMethods.initialize(document, row);
  }

  /** Decorates old rows lazily. Presence of both keys also records a deliberate clear. */
  private static void initializeTerms(JSONObject document, IncomingDocument row)
      throws JSONException {
    document.remove(LEGACY_HISTORY);
    JSONObject header = document.optJSONObject(K_HEADER);
    if (header == null || header.has(PAYMENT_TERMS)) {
      return;
    }
    LocalDate date = date(header, K_INVOICE_DATE);
    InvoiceInboxPaymentEvidence evidence = InvoiceInboxPaymentEvidence.read(
        extracted(row), date);
    header.put(PRINTED_DUE, json(evidence.dueDate()))
        .put(MIXED, evidence.mixed()).put(PRINTED_TERMS, evidence.raw());
    if (row.getInvoice() != null) {
      var invoice = row.getInvoice();
      var term = invoice.getPaymentTerms();
      var schedule = invoice.getFINPaymentScheduleList().stream()
          .map(item -> item.getDueDate()).filter(Objects::nonNull)
          .min(java.util.Date::compareTo).orElse(null);
      LocalDate due = schedule == null ? null : new Date(schedule.getTime()).toLocalDate();
      write(header, term == null ? null
          : new Choice(term.getId(), term.getName(), term.getOverduePaymentDaysRule(), due), row);
      return;
    }
    Choice initial = evidence.dueDate() == null
        ? initialWithoutDate(header, row, evidence, date)
        : choiceForDue(header, row, date, evidence.dueDate(), false);
    boolean unreachable = false;
    if (isUnreachable(header, row, initial, evidence.dueDate())) {
      // The supplier's fixed pay days cannot produce the printed date: no new term is proposed for
      // it (decision D22). The supplier's chain applies, and the header says what happened.
      initial = supplierChoice(header, row, date);
      unreachable = initial != null && initial.due() != null
          && !initial.due().equals(evidence.dueDate());
    }
    header.put(PRINTED_UNREACHABLE, unreachable);
    write(header, initial, row);
    InvoiceInboxDueDateExplanation.store(header, null, initial,
        unreachable ? null : evidence.dueDate());
    header.put(ORIGINAL, new JSONObject(payment(header).toString()));
  }

  /**
   * A stored proposal ("create this term") may have been overtaken. Whenever a review is READ the
   * proposal is resolved again, with the same lookup and scope as the edits:
   * <ul>
   *   <li>an existing active simple term of those days now matches: the view switches to it and
   *   recomputes the native due date;</li>
   *   <li>such a term exists in the client but outside the document's organization tree (decision
   *   D13): the proposal is dropped and {@code paymentError} carries the same out-of-organization
   *   refusal an edit gets, so the review stops saying the term will be created;</li>
   *   <li>nobody has created it, or only an inactive term matches: the proposal stays.</li>
   * </ul>
   * This is not a user edit: it never marks the document Adjusted and writes no history (decision
   * D9), and the stored document is not rewritten.
   *
   * <p>Confirmation does not call this method but accepts the same outcome: see
   * {@link #resolveForConfirmation}.</p>
   *
   * @param document the stored {@code CURRENT_DATA} object, updated in place
   * @param row      the inbox row
   * @throws JSONException when the header cannot be written
   */
  static void refreshProposal(JSONObject document, IncomingDocument row) throws JSONException {
    JSONObject header = document == null ? null : document.optJSONObject(K_HEADER);
    JSONObject proposed = header == null ? null : header.optJSONObject(PROPOSED);
    if (proposed == null || !proposed.has(DAYS) || row.getInvoice() != null
        || !PaymentTermHandler.isInRange(proposed.optLong(DAYS))) {
      return;
    }
    long days = proposed.optLong(DAYS);
    Choice now = lookup(header, row, date(header, K_INVOICE_DATE), SIMPLE_BY_DAYS, days);
    if (now == null) {
      String[] outside = InvoiceInboxPaymentTermProposal.outsideTheTree(row, days);
      if (outside.length > 0) {
        header.put(PROPOSED, JSONObject.NULL).put(PAYMENT_ERROR, new JSONObject()
            .put("code", "payment_term_out_of_org").put("termName", outside[0])
            .put("orgName", outside[1]));
      }
      return;
    }
    if (!now.usable()) {
      // Only an inactive term matches: confirmation reactivates it (decision D24)
      proposed.put(NAME, now.name()).put(REACTIVATE, true);
      return;
    }
    boolean explained = header.optBoolean(SHIFTED);
    write(header, now, row);
    if (explained) {
      header.put(SHIFTED, InvoiceInboxDueDateExplanation.shifted(now,
          InvoiceInboxDueDateExplanation.reference(header)));
    }
  }

  private static Choice initialWithoutDate(JSONObject header, IncomingDocument row,
      InvoiceInboxPaymentEvidence evidence, LocalDate date) throws JSONException {
    if (!evidence.raw().isBlank()) {
      Choice printed = lookup(header, row, date, BY_NAME, evidence.raw());
      return printed != null && printed.usable() ? printed : null;
    }
    return evidence.mixed() ? null : supplierChoice(header, row, date);
  }

  private static JSONObject extracted(IncomingDocument row) {
    String data = row.getExtractedData();
    try {
      return data == null ? null : new JSONObject(data);
    } catch (JSONException invalid) {
      return null;
    }
  }

  static void validateShape(JSONObject op) {
    int fields = (op.has(TERM_ID) ? 1 : 0) + (op.has(DUE) ? 1 : 0)
        + (op.has(NEW_DAYS) ? 1 : 0);
    if (fields > 1) {
      throw InvoiceInboxApplyValues.invalidValue(PAYMENT_TERMS, null);
    }
  }

  /**
   * Applies what an operation means for the payment fields. Only an explicit payment operation (a
   * term, a due date or a number of days) marks the document Adjusted; recalculating because the
   * invoice date or the vendor changed saves the new values without marking (decision D9).
   */
  static void edit(InvoiceInboxApply.Edit edit, JSONObject op, boolean dateChanged,
      boolean vendorChanged) throws JSONException {
    JSONObject header = edit.header();
    LocalDate invoiceDate = date(header, K_INVOICE_DATE);
    boolean explicit = op.has(TERM_ID) || op.has(DUE) || op.has(NEW_DAYS);
    if (!explicit && !dateChanged && !vendorChanged) {
      return;
    }
    JSONObject before = state(header);
    String explained = InvoiceInboxDueDateExplanation.summary(header);
    if (explicit || vendorChanged) {
      header.put(PRINTED_UNREACHABLE, false);
    }
    Choice choice;
    if (vendorChanged) {
      choice = onVendorChange(header, edit.row, invoiceDate);
    } else if (explicit) {
      header.put(NOTICE, JSONObject.NULL);
      choice = explicitChoice(header, edit.row, invoiceDate, op);
    } else {
      choice = recalculate(header, edit.row, invoiceDate);
    }
    write(header, choice, edit.row);
    LocalDate typed = explicit && op.has(DUE) ? parseDate(InvoiceInboxApplyValues.isoDate(
        op.opt(DUE), DUE)) : null;
    InvoiceInboxDueDateExplanation.store(header, typed, choice, typed);
    if (!before.toString().equals(state(header).toString())) {
      edit.changed(explicit);
    } else if (!explained.equals(InvoiceInboxDueDateExplanation.summary(header))) {
      edit.changed(false);
    }
  }

  /**
   * A document that carried printed payment data keeps its term and due date when the vendor
   * changes (only the native due date is recomputed for the new vendor); one that carried none
   * takes the new vendor's own term, or the native default (decision D1).
   */
  private static Choice onVendorChange(JSONObject header, IncomingDocument row, LocalDate date)
      throws JSONException {
    return hasPrintedEvidence(header) ? recalculate(header, row, date)
        : supplierChoice(header, row, date);
  }

  private static Choice explicitChoice(JSONObject header, IncomingDocument row, LocalDate date,
      JSONObject op) {
    if (op.has(TERM_ID)) {
      return selected(header, row, date, op);
    }
    if (op.has(DUE)) {
      LocalDate due = parseDate(InvoiceInboxApplyValues.isoDate(op.opt(DUE), DUE));
      Choice choice = choiceForDue(header, row, date, due, true);
      if (due != null && choice == null) {
        throw InvoiceInboxApplyValues.invalidValue(DUE, null);
      }
      return reachable(header, row, choice, due);
    }
    return requestedDays(header, row, date, op);
  }

  private static Choice selected(JSONObject header, IncomingDocument row, LocalDate date,
      JSONObject op) {
    if (op.isNull(TERM_ID)) {
      return null;
    }
    Object id = op.opt(TERM_ID);
    if (!(id instanceof String selectedId) || selectedId.isBlank()) {
      throw InvoiceInboxApplyValues.invalidValue(TERM_ID, null);
    }
    Choice term = lookup(header, row, date, BY_ID, selectedId);
    if (term == null || !term.active()) {
      throw InvoiceInboxApplyValues.invalidValue(TERM_ID, null);
    }
    if (term.installments()) {
      throw InvoiceInboxApplyValues.paymentTermInstallments(TERM_ID);
    }
    return term;
  }

  private static Choice requestedDays(JSONObject header, IncomingDocument row, LocalDate date,
      JSONObject op) {
    Object value = op.opt(NEW_DAYS);
    double days = value instanceof Number number ? number.doubleValue() : -1;
    if (date == null || days < 0 || days > PaymentTermHandler.MAX_DAYS || days != Math.floor(days)) {
      throw InvoiceInboxApplyValues.invalidValue(DUE, null);
    }
    Choice choice = choiceForDays(header, row, date, (long) days, true);
    if (choice == null) {
      throw InvoiceInboxApplyValues.invalidValue(DUE, null);
    }
    return reachable(header, row, choice, date.plusDays((long) days));
  }

  /**
   * A vendor with fixed purchase pay days overrides the term's days: an "N days" term then cannot
   * produce the date asked for, and the user is told now, on the due date (decision D7). A date
   * that only moves because of the next business day is accepted: that is what native generates.
   */
  private static Choice reachable(JSONObject header, IncomingDocument row, Choice choice,
      LocalDate requested) {
    if (isUnreachable(header, row, choice, requested)) {
      throw InvoiceInboxApplyValues.dueDateUnreachable(requested.toString(),
          choice.due() == null ? "" : choice.due().toString());
    }
    return choice;
  }

  /** Whether the supplier's fixed pay days stop {@code choice} from producing {@code requested}. */
  private static boolean isUnreachable(JSONObject header, IncomingDocument row, Choice choice,
      LocalDate requested) {
    return choice != null && requested != null && !requested.equals(choice.due())
        && hasFixedPayDays(header, row);
  }

  private static Choice recalculate(JSONObject header, IncomingDocument row, LocalDate date) {
    JSONObject term = header.optJSONObject(PAYMENT_TERMS);
    if (term != null) {
      return lookup(header, row, date, BY_ID, term.optString(K_ID));
    }
    JSONObject proposed = header.optJSONObject(PROPOSED);
    if (proposed != null) {
      // Re-resolved, not rebuilt: the date moved, so the existing (or inactive) term of those days
      // has its own next-business-day setting, and its native date is the one confirmation checks.
      return choiceForDays(header, row, date, proposed.optLong(DAYS), false);
    }
    return null;
  }

  /**
   * The vendor's purchase term, else the native default of the client and organization. A new or
   * absent vendor has none (decision D2). A vendor term with installments is skipped, and the
   * header says so (decision D8).
   */
  private static Choice supplierChoice(JSONObject header, IncomingDocument row, LocalDate date)
      throws JSONException {
    String vendor = vendorId(header);
    header.put(NOTICE, JSONObject.NULL);
    if (vendor == null || row.getClient() == null || row.getOrganization() == null) {
      return null;
    }
    String client = row.getClient().getId();
    String termId = OBDal.getInstance().getSession().doReturningWork(c -> {
      try (PreparedStatement statement = c.prepareStatement(SQL_SUPPLIER_TERM)) {
        statement.setString(1, vendor);
        statement.setString(2, client);
        try (ResultSet result = statement.executeQuery()) {
          return result.next() ? result.getString(1) : null;
        }
      }
    });
    Choice term = termId == null ? null : lookup(header, row, date, BY_ID, termId);
    if (term != null && term.usable()) {
      return term;
    }
    if (term != null && term.installments()) {
      header.put(NOTICE, NOTICE_SUPPLIER_INSTALLMENTS);
    }
    Choice standard = lookup(header, row, date, SELECTABLE_DEFAULT, null);
    return standard != null ? standard : headerDefault(header, row, date);
  }

  /**
   * The term the purchase invoice header would show for a record of this organization when the
   * supplier has none and the client has no default term (its {@code /defaults} chain, see
   * {@link InvoiceInboxHeaderTermDefault}). The inbox only takes it when it is usable here: in the
   * client and the organization tree, active, and without installments. When the header's first
   * option is a term the inbox cannot offer, the field stays empty and confirmation asks for one,
   * rather than silently showing a different term than the purchase invoice window does.
   */
  private static Choice headerDefault(JSONObject header, IncomingDocument row, LocalDate date) {
    String id = InvoiceInboxHeaderTermDefault.termId(row);
    Choice term = id == null ? null : lookup(header, row, date, BY_ID, id);
    return term != null && term.usable() ? term : null;
  }

  /** The choice for a due date; initialization and the explicit edits differ in {@code refuseOutOfOrg}. */
  static Choice choiceForDue(JSONObject header, IncomingDocument row, LocalDate date, LocalDate due,
      boolean refuseOutOfOrg) {
    if (due == null || date == null || due.isBefore(date)) {
      return null;
    }
    long days = ChronoUnit.DAYS.between(date, due);
    return choiceForDays(header, row, date, days, refuseOutOfOrg);
  }

  /**
   * An existing simple term of the client with these days, or a proposal to create one. The due
   * date is always the native one. An inactive match is proposed rather than selected: it is
   * reactivated, not duplicated, when the document is confirmed.
   */
  private static Choice choiceForDays(JSONObject header, IncomingDocument row, LocalDate date,
      long days, boolean refuseOutOfOrg) {
    if (date == null || !PaymentTermHandler.isInRange(days)) {
      return null;
    }
    Choice existing = lookup(header, row, date, SIMPLE_BY_DAYS, days);
    if (existing != null && existing.active()) {
      return existing;
    }
    if (existing != null) {
      return new Choice(null, existing.name(), days, existing.due(), true, false,
          existing.nextBusinessDay(), true);
    }
    if (refuseOutOfOrg) {
      InvoiceInboxPaymentTermProposal.refuseIfOutsideTheTree(row, days);
    }
    return new Choice(null, PaymentTermCreateDefaults.deriveName(days), days,
        nativeDue(header, date, days), true, false,
        PaymentTermCreateDefaults.defaultNextBusinessDay(days));
  }

  /**
   * Resolves the effective selection inside the invoice transaction, with serialized creation: the
   * selected term, or the simple term of the proposed days (reactivated when inactive, created
   * through the payment-term customization when missing).
   *
   * <p>A stored real term keeps being compared with the date the user last saw, so a date that moved
   * since is refused ({@code payment_term_mismatch}). A stored PROPOSAL gets the same outcome the
   * review read shows ({@link #refreshProposal}): when the term it resolves to already exists, its
   * own native date is the one the user saw, and the proposal's stored date is accepted as
   * equivalent to it. Any other stored date is still refused.</p>
   */
  static PaymentTerm resolveForConfirmation(JSONObject header, IncomingDocument row)
      throws JSONException {
    LocalDate invoiceDate = date(header, K_INVOICE_DATE);
    LocalDate due = date(header, DUE);
    JSONObject selected = header.optJSONObject(PAYMENT_TERMS);
    JSONObject proposed = header.optJSONObject(PROPOSED);
    Choice term = null;
    if (selected != null) {
      term = lookup(header, row, invoiceDate, BY_ID, selected.optString(K_ID));
      term = term != null && term.usable() ? term : null;
    } else if (proposed != null && invoiceDate != null) {
      long days = proposed.optLong(DAYS);
      term = InvoiceInboxPaymentTermProposal.resolve(header, row, invoiceDate, days);
      if (term != null && due != null && due.equals(nativeDue(header, invoiceDate, days))) {
        due = term.due();
      }
    }
    if (term == null || due == null || !due.equals(term.due())) {
      throw new InvoiceInboxConfirmWork.Stop(
          InvoiceInboxFailureDetail.of(InvoiceInboxFailureDetail.PAYMENT_TERM_MISMATCH));
    }
    write(header, term, row);
    return OBDal.getInstance().get(PaymentTerm.class, term.id());
  }

  /** The note appended to the invoice description under a mixed schedule. */
  static String mixedScheduleNote(JSONObject header) {
    if (!header.optBoolean(MIXED)) {
      return "";
    }
    LocalDate original = parseDate(text(header, PRINTED_DUE));
    String note = InvoiceInboxMessages.text(InvoiceInboxMessages.PAYMENT_NOTE_MIXED);
    if (original != null) {
      note += " " + InvoiceInboxMessages.text(InvoiceInboxMessages.PAYMENT_NOTE_EARLIEST,
          "date", NeoDateFormat.formatUiDate(original));
    }
    // The dates are written in the instance's configured display format, not ISO (decision D26)
    LocalDate applied = parseDate(text(header, DUE));
    return note + " " + InvoiceInboxMessages.text(InvoiceInboxMessages.PAYMENT_NOTE_APPLIED,
        "date", applied == null ? text(header, DUE) : NeoDateFormat.formatUiDate(applied));
  }

  static Choice lookup(JSONObject header, IncomingDocument row, LocalDate date,
      String predicate, Object value) {
    if (row.getClient() == null || row.getOrganization() == null) {
      return null;
    }
    String org = row.getOrganization().getId();
    String client = row.getClient().getId();
    return OBDal.getInstance().getSession().doReturningWork(connection -> {
      String sql = SQL_TERMS + predicate
          + " order by pt.isactive desc, (pt.ad_org_id = ?) desc, pt.isdefault desc, pt.name,"
          + " pt.c_paymentterm_id limit 1";
      try (PreparedStatement statement = connection.prepareStatement(sql)) {
        statement.setString(1, vendorId(header));
        if (date == null) {
          statement.setNull(2, Types.DATE);
        } else {
          statement.setDate(2, Date.valueOf(date));
        }
        statement.setString(3, client);
        statement.setString(4, org);
        int next = 5;
        if (value instanceof Long days) {
          statement.setLong(next++, days);
        } else if (value instanceof String id) {
          statement.setString(next++, id);
        }
        statement.setString(next, org);
        try (ResultSet result = statement.executeQuery()) {
          if (!result.next()) {
            return null;
          }
          Date due = result.getDate(4);
          return new Choice(result.getString(1), result.getString(2), result.getLong(3),
              due == null ? null : due.toLocalDate(), result.getBoolean(5), result.getBoolean(6),
              result.getBoolean(7));
        }
      }
    });
  }

  /** The due date native Etendo gives a new simple days term (the create's defaults) for the vendor. */
  private static LocalDate nativeDue(JSONObject header, LocalDate date, long days) {
    if (date == null) {
      return null;
    }
    String vendor = vendorId(header);
    return OBDal.getInstance().getSession().doReturningWork(connection -> {
      try (PreparedStatement statement = connection.prepareStatement(SQL_NEW_DUE)) {
        statement.setString(1, vendor);
        statement.setLong(2, days);
        statement.setString(3, PaymentTermCreateDefaults.defaultNextBusinessDay(days) ? "Y" : "N");
        statement.setDate(4, Date.valueOf(date));
        try (ResultSet result = statement.executeQuery()) {
          Date due = result.next() ? result.getDate(1) : null;
          return due == null ? null : due.toLocalDate();
        }
      }
    });
  }

  private static boolean hasFixedPayDays(JSONObject header, IncomingDocument row) {
    String vendor = vendorId(header);
    if (vendor == null || row.getClient() == null) {
      return false;
    }
    String client = row.getClient().getId();
    return Boolean.TRUE.equals(OBDal.getInstance().getSession().doReturningWork(connection -> {
      try (PreparedStatement statement = connection.prepareStatement(SQL_FIXED_PAY_DAYS)) {
        statement.setString(1, vendor);
        statement.setString(2, client);
        try (ResultSet result = statement.executeQuery()) {
          return result.next() && result.getBoolean(1);
        }
      }
    }));
  }

  private static String vendorId(JSONObject header) {
    JSONObject supplier = header.optJSONObject(K_VENDOR);
    String id = supplier == null ? "" : supplier.optString(K_ID, "");
    return id.isBlank() || "null".equals(id) ? null : id;
  }

  /** A header string, empty when absent or JSON null. */
  static String text(JSONObject header, String field) {
    return header.isNull(field) ? "" : header.optString(field, "");
  }

  /** Whether the document printed anything about payment: a due date, terms or a mixed schedule. */
  private static boolean hasPrintedEvidence(JSONObject header) {
    return parseDate(text(header, PRINTED_DUE)) != null
        || !text(header, PRINTED_TERMS).isBlank() || header.optBoolean(MIXED);
  }

  static LocalDate date(JSONObject header, String field) {
    return parseDate(header.optString(field, ""));
  }

  static boolean isMissing(JSONObject header) {
    LocalDate invoiceDate = date(header, K_INVOICE_DATE);
    LocalDate due = date(header, DUE);
    return (header.optJSONObject(PAYMENT_TERMS) == null && header.optJSONObject(PROPOSED) == null)
        || invoiceDate != null && (due == null || due.isBefore(invoiceDate));
  }

  static Object json(LocalDate date) {
    return date == null ? JSONObject.NULL : date.toString();
  }

  static void write(JSONObject header, Choice choice, IncomingDocument row) throws JSONException {
    JSONObject selected = null;
    JSONObject proposed = null;
    if (choice != null && choice.id() != null) {
      selected = new JSONObject().put(K_ID, choice.id()).put(NAME, choice.name())
          .put(DAYS, choice.days());
    } else if (choice != null) {
      proposed = new JSONObject().put(NAME, choice.name()).put(DAYS, choice.days())
          .put("scopeKey", row.getClient().getId() + ":" + row.getOrganization().getId());
      if (choice.reactivate()) {
        proposed.put(REACTIVATE, true);
      }
    }
    header.put(PAYMENT_TERMS, selected == null ? JSONObject.NULL : selected)
        .put(PROPOSED, proposed == null ? JSONObject.NULL : proposed)
        .put(DUE, json(choice == null ? null : choice.due()));
  }

  /** The term, the proposal and the due date: what the AI proposed and what the user ends with. */
  private static JSONObject payment(JSONObject header) throws JSONException {
    return new JSONObject().put(PAYMENT_TERMS, header.opt(PAYMENT_TERMS))
        .put(PROPOSED, header.opt(PROPOSED)).put(DUE, header.opt(DUE));
  }

  /** The payment values plus the notice: whatever changing any of them makes the document dirty. */
  private static JSONObject state(JSONObject header) throws JSONException {
    return payment(header).put(NOTICE, header.opt(NOTICE))
        .put(PRINTED_UNREACHABLE, header.optBoolean(PRINTED_UNREACHABLE));
  }
}
