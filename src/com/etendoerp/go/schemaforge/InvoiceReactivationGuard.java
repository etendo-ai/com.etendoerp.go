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

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.common.invoice.Invoice;
import org.openbravo.module.remittance.RemittanceLine;

import com.etendoerp.go.schemaforge.util.NeoActionContract;

/**
 * Refuses to reactivate ({@code documentAction=RE}) a Sales/Purchase Invoice that has BOTH been
 * accepted by a fiscal system (SII, TicketBAI or Verifactu) AND is already rectified by at least
 * one completed (DocStatus {@code CO}) rectificativa (ETP-5745).
 *
 * <p><b>Why.</b> Reactivating a fiscally-accepted invoice that a rectificativa already corrects
 * would let the user edit and re-complete a document whose figures the rectificativa was built
 * against — the rectificativa would then silently correct a version of the original invoice that
 * no longer exists. None of today's guards cover {@code RE}: {@link CompletedInvoiceWriteFence}
 * only fences a {@code PATCH}/{@code PUT} field-by-field, and {@link InvoicePostingGate} only
 * covers {@code unpost}.</p>
 *
 * <p><b>Second reason, "remittance" (ETP-6247 CP-43).</b> Independent of the fiscal one and
 * evaluated only when the fiscal one does not apply: an invoice whose payment-schedule detail is
 * held by a live remittance cannot be reactivated either (today the SPA un-posts, then {@code RE}
 * dies on the {@code rem_remline_finpayschdet} foreign key, or Classic answers "invoice has related
 * payments"). Refusing it up front, before anything is touched, is the same PM rule as ETP-5745:
 * "if it can't reactivate, it must not do anything". The condition is a data fact, so it applies
 * with or without the {@code sepa-remittances} flag, and to sales and purchase invoices alike. A
 * remittance line whose payment was voided (a return, {@code RPVOID}) holds nothing, so a returned
 * line does not count here; lines with no payment yet (a draft remittance) still do.</p>
 *
 * <p><b>Third reason, "voidedPayments" (ETP-6247 CP-61).</b> Evaluated last: the invoice's
 * payment-schedule details link to receipts/payments that were voided or returned
 * ({@code RPVOID}, prepayments aside). Classic refuses the reactivation of any invoice linked to a
 * payment ("The invoice has related payments"); a return voids the receipt but keeps the canceled
 * detail linked, so the invoice looks pending again yet cannot be reactivated. Refusing up front,
 * with the payments named, replaces a misleading "collected in the remittance" and keeps the SPA
 * from un-posting first. Only voided payments are covered: an invoice with a live payment and no
 * remittance still reaches Classic as before.</p>
 *
 * <p><b>Fourth reason, "tbaiSent" (ETP-6759).</b> Evaluated right after the fiscal one: the
 * invoice was sent to TicketBAI ({@code EM_TBAI_ISSENT = 'Y'}). The TicketBAI module's own
 * {@code TBAI_REACTIVATE_INV} extension point refuses that reactivation in the database
 * ({@code @TBAI_ReactivateInvoice@}), so the SPA offered "Reactivar", un-posted a posted invoice
 * first and then failed. Same PM rule: refused up front, with its own reason, nothing touched. The
 * condition is exactly the database one: the stored "sent" flag of this invoice, whatever its
 * TicketBAI status (a rejected invoice keeps the flag off and stays reactivatable).</p>
 *
 * <p><b>Fails OPEN on a read error</b> (mirrors {@link InvoicePostingGate#checkUnpost}): this
 * guard's own failure to read the invoice or its rectificativas must never block a legitimate
 * reactivation — the risk of wrongly blocking a valid user action outweighs the risk of this rare
 * edge case silently passing through once, and the normal document-action flow is unaffected
 * either way (it has no opinion about rectificativas).</p>
 *
 * <p><b>Placement.</b> Invoice-specific, not shared NEO code: wired from each subclass's
 * {@code handle()} ({@link SalesInvoiceHeaderHandler}, {@link PurchaseInvoiceHeaderHandler}),
 * immediately before {@link NeoHeaderActionRouter#dispatch}, mirroring the placement of
 * {@link AbstractInvoiceHeaderHandler#completeInvoiceIfNeeded}.</p>
 */
public final class InvoiceReactivationGuard {

  private static final Logger log = LogManager.getLogger(InvoiceReactivationGuard.class);

  private static final String FIELD_DOCUMENT_ACTION = "documentAction";
  private static final String DOC_ACTION_REACTIVATE = "RE";
  private static final String STATUS_COMPLETED = "CO";

  /** SII ({@code EM_Aeatsii_Estado}): accepted values are Right/Correcto and Accepted-with-errors. */
  private static final String SII_ACCEPTED_CORRECT = "CO";
  private static final String SII_ACCEPTED_WITH_ERRORS = "AE";

  /** Verifactu ({@code EM_Etvfac_Invoice_Status}): accepted values are Aceptada / Aceptada con Errores. */
  private static final String VERIFACTU_ACCEPTED = "AC";
  private static final String VERIFACTU_ACCEPTED_WITH_ERRORS = "AE";

  /** TicketBAI ({@code EM_ETGO_Tbai_Status}, stored computed): only "Recibido" counts as accepted. */
  private static final String TBAI_ACCEPTED_RECEIVED = "Recibido";

  /** Stable identity sent in messageKeys — a plain string, not an AD_MESSAGE (ETP-5692 precedent). */
  static final String MSG_REACTIVATE_FISCAL_RECTIFIED = "ETGO_InvoiceReactivateFiscalRectified";

  /** Same convention, for the "invoice is in a remittance" refusal (ETP-6247 CP-43). */
  static final String MSG_REACTIVATE_IN_REMITTANCE = "ETGO_InvoiceReactivateInRemittance";

  /** Same convention, for the "invoice has voided/returned payments" refusal (ETP-6247 CP-61). */
  static final String MSG_REACTIVATE_VOIDED_PAYMENTS = "ETGO_InvoiceReactivateVoidedPayments";

  /** Same convention, for the "invoice was sent to TicketBAI" refusal (ETP-6759). */
  static final String MSG_REACTIVATE_TBAI_SENT = "ETGO_InvoiceReactivateTbaiSent";

  /** {@link Block#reason} / GET {@code reactivationBlockedReason} values. */
  static final String REASON_FISCAL = "fiscal";
  static final String REASON_TBAI_SENT = "tbaiSent";
  static final String REASON_REMITTANCE = "remittance";
  static final String REASON_VOIDED_PAYMENTS = "voidedPayments";

  /** A remittance in this status has been annulled: its lines hold nothing. */
  private static final String REMITTANCE_STATUS_ANNULLED = "AN";

  /** A voided payment, e.g. a receipt a remittance return undid. */
  private static final String PAYMENT_STATUS_VOID = "RPVOID";

  private static final String Q_INVOICE = "invoice";
  private static final String Q_CLIENT = "client";

  /**
   * The remittances holding a payment-schedule detail of the invoice, by either path a line can
   * point to it: {@code FIN_Payment_ScheduleDetail_ID} (a draft remittance, status PE, the line
   * still carries the schedule detail) or {@code FIN_Payment_ID} (a processed one, the line carries
   * the payment, whose payment details link back to the invoice's schedule details). Lines are
   * active only; an annulled remittance holds nothing. One row per remittance, by documentNo.
   *
   * <p>Driven from the invoice side (ETP-6247): each path first resolves the (few) schedule
   * details / payments of the invoice and only then matches lines on them, so
   * {@code rem_remitline_payment} can be used instead of scanning every line; the tenant
   * restriction {@code rl.client.id = :client} keeps the scan off other tenants' lines.</p>
   *
   * <p>A line whose payment is voided ({@value #PAYMENT_STATUS_VOID}: a return undid it) holds
   * nothing and is ignored; the invoice is then refused through {@link #REASON_VOIDED_PAYMENTS}
   * instead. A line with no payment (a draft remittance) stays in, hence the {@code left join}.</p>
   */
  private static final String REMITTANCES_HOLDING_INVOICE_HQL = "select distinct r.id,"
      + " r.documentNo, r.remittanceStatus from " + RemittanceLine.ENTITY_NAME + " as rl"
      + " join rl.remittance as r left join rl.payment as lp"
      + " where rl.client.id = :" + Q_CLIENT
      + " and rl.active = true and r.remittanceStatus <> '" + REMITTANCE_STATUS_ANNULLED + "'"
      + " and (lp is null or lp.status <> '" + PAYMENT_STATUS_VOID + "')"
      + " and (rl.paymentScheduleDetail.id in (select psd.id from FIN_Payment_ScheduleDetail as psd"
      + "   join psd.invoicePaymentSchedule as ips where ips.invoice.id = :" + Q_INVOICE + ")"
      + " or rl.payment.id in (select pd.finPayment.id from FIN_Payment_Detail as pd"
      + "   join pd.fINPaymentScheduleDetailList as psd2"
      + "   join psd2.invoicePaymentSchedule as ips2 where ips2.invoice.id = :" + Q_INVOICE + "))"
      + " order by r.documentNo";

  /**
   * The document numbers of the voided payments ({@value #PAYMENT_STATUS_VOID}) the invoice's
   * payment-schedule details link to through their payment details, prepayments excluded (the
   * Classic condition of {@code APRM_GEN_PAYMENTSCHEDULE_INV}, limited to voided payments).
   * Scoped by the invoice id alone: the action and GET paths already check the invoice's ownership.
   */
  private static final String VOIDED_PAYMENTS_OF_INVOICE_HQL = "select distinct p.documentNo"
      + " from FIN_Payment_Detail as pd join pd.finPayment as p"
      + " join pd.fINPaymentScheduleDetailList as psd join psd.invoicePaymentSchedule as ips"
      + " where ips.invoice.id = :" + Q_INVOICE + " and p.status = '" + PAYMENT_STATUS_VOID + "'"
      + " and pd.isprepayment = false order by p.documentNo";

  private InvoiceReactivationGuard() {
  }

  /**
   * Refuses the reactivation when the invoice was fiscally accepted AND already rectified by a
   * completed rectificativa; otherwise returns {@code null} so the normal {@code RE} document
   * action flow runs unchanged (including the core's own refusal of a non-reactivatable invoice).
   *
   * @param context the current request
   * @return a 422 naming the fiscal system and the rectificativa document number(s), or
   *     {@code null} to let the reactivation proceed
   */
  public static NeoResponse checkReactivation(NeoContext context) {
    if (!isReactivateAction(context)) {
      return null;
    }
    String invoiceId = context.getRecordId();
    if (StringUtils.isBlank(invoiceId)) {
      return null;
    }
    try {
      Block block = computeBlock(invoiceId);
      if (block == null) {
        return null;
      }
      return rejection(block);
    } catch (JSONException e) {
      log.warn("Could not evaluate the reactivation guard for invoice {}: {}", invoiceId,
          e.getMessage());
      return null;
    }
  }

  /** The 422 of the block's reason. */
  private static NeoResponse rejection(Block block) throws JSONException {
    switch (block.reason) {
      case REASON_REMITTANCE:
        return rejectInRemittance(block.remittances);
      case REASON_VOIDED_PAYMENTS:
        return rejectVoidedPayments(block.voidedPayments);
      case REASON_TBAI_SENT:
        return rejectTbaiSent();
      default:
        return reject(block.fiscalSystems, block.rectificativaDocNos);
    }
  }

  /**
   * The same refusal condition {@link #checkReactivation} enforces, computed once so it can also
   * be surfaced read-only on GET (ETP-5745 follow-up) — the SPA's "Reactivar" button first
   * un-posts a posted invoice before attempting the document action; without this, a reactivation
   * that is doomed to fail still left the invoice un-posted as a visible side effect. Reading this
   * from the GET response lets the button skip the un-post step entirely when it already knows
   * the action would be refused (PM decision, ETP-5745: "if it can't reactivate, it must not do
   * anything").
   *
   * @return the blocking fiscal system + completed rectificativa document numbers, or
   *     {@code null} when the invoice is not blocked (including: not completed, read failure)
   */
  static Block computeBlock(String invoiceId) {
    if (StringUtils.isBlank(invoiceId)) {
      return null;
    }
    try {
      Invoice invoice = readInvoice(invoiceId);
      if (invoice == null || !Boolean.TRUE.equals(invoice.isProcessed())) {
        return null;
      }
      Block fiscal = fiscalBlock(invoice, invoiceId);
      if (fiscal != null) {
        return fiscal;
      }
      if (Boolean.TRUE.equals(invoice.isTbaiIssent())) {
        return Block.tbaiSent();
      }
      Block remittance = remittanceBlock(invoice, invoiceId);
      return remittance != null ? remittance : voidedPaymentsBlock(invoiceId);
    } catch (RuntimeException e) {
      log.warn("Could not evaluate the reactivation guard for invoice {}: {}", invoiceId,
          e.getMessage());
      return null;
    }
  }

  /** The ETP-5745 reason: fiscally accepted AND rectified by a completed rectificativa. */
  private static Block fiscalBlock(Invoice invoice, String invoiceId) {
    List<String> fiscalSystems = fiscallyAcceptedSystems(invoice);
    if (fiscalSystems.isEmpty()) {
      return null;
    }
    List<String> rectificativaDocNos = completedRectificativaDocNos(invoiceId);
    return rectificativaDocNos.isEmpty() ? null : new Block(fiscalSystems, rectificativaDocNos);
  }

  /**
   * The ETP-6247 reason: a live remittance holds the invoice. Fails OPEN on its own, so a read
   * error here never blocks a legitimate reactivation.
   */
  private static Block remittanceBlock(Invoice invoice, String invoiceId) {
    List<RemittanceRef> remittances = remittancesHolding(invoiceId, invoice.getClient().getId());
    return remittances.isEmpty() ? null : Block.inRemittances(remittances);
  }

  /**
   * The ETP-6247 CP-61 reason: the invoice links to voided or returned payments. Fails OPEN on its
   * own, so a read error here never blocks a legitimate reactivation.
   */
  private static Block voidedPaymentsBlock(String invoiceId) {
    List<String> docNos = voidedPaymentDocNos(invoiceId);
    return docNos.isEmpty() ? null : Block.withVoidedPayments(docNos);
  }

  /**
   * The document numbers of the voided payments the invoice's schedule details link to, distinct
   * and ordered; empty when none or when the read fails (fail open).
   *
   * @param invoiceId the invoice
   */
  static List<String> voidedPaymentDocNos(String invoiceId) {
    List<String> docNos = new ArrayList<>();
    OBContext.setAdminMode(true);
    try {
      docNos.addAll(OBDal.getInstance().getSession()
          .createQuery(VOIDED_PAYMENTS_OF_INVOICE_HQL, String.class)
          .setParameter(Q_INVOICE, invoiceId)
          .list());
    } catch (RuntimeException e) {
      log.warn("Could not resolve the voided payments of invoice {}: {}", invoiceId,
          e.getMessage());
      docNos.clear();
    } finally {
      OBContext.restorePreviousMode();
    }
    return docNos;
  }

  /**
   * The remittances (not annulled, active lines) that hold a payment-schedule detail of the
   * invoice, ordered by document number; empty when none or when the read fails (fail open).
   *
   * @param invoiceId the invoice
   * @param clientId  the invoice's client, restricting the remittance lines scanned to its tenant
   */
  static List<RemittanceRef> remittancesHolding(String invoiceId, String clientId) {
    List<RemittanceRef> refs = new ArrayList<>();
    OBContext.setAdminMode(true);
    try {
      List<Object[]> rows = OBDal.getInstance().getSession()
          .createQuery(REMITTANCES_HOLDING_INVOICE_HQL, Object[].class)
          .setParameter(Q_INVOICE, invoiceId)
          .setParameter(Q_CLIENT, clientId)
          .list();
      for (Object[] row : rows) {
        refs.add(new RemittanceRef((String) row[0], (String) row[1], (String) row[2]));
      }
    } catch (RuntimeException e) {
      log.warn("Could not resolve the remittances holding invoice {}: {}", invoiceId,
          e.getMessage());
      refs.clear();
    } finally {
      OBContext.restorePreviousMode();
    }
    return refs;
  }

  /**
   * The reason a reactivation would be refused: which fiscal system(s) accepted the invoice —
   * every one of them (ETP-5745 CP-9), raw in {@link #fiscalSystems} and also comma-joined in
   * {@link #fiscalSystem} for the GET-only {@code reactivationBlockedFiscalSystem} signal
   * ({@link #enrichReactivationBlock}) — and which rectificativa(s).
   *
   * <p>{@code reject()} uses the raw list, not the joined string: {@code messageParams.fiscalSystem}
   * must stay a real array (like {@code rectificativas} already is) so the frontend can apply a
   * locale-aware conjunction ("SII y TicketBAI") instead of a flat comma join — see
   * {@code translateInvoiceReactivateFiscalRectified} in {@code backendErrors.js}.
   */
  static final class Block {
    final String reason;
    final String fiscalSystem;
    final List<String> fiscalSystems;
    final List<String> rectificativaDocNos;
    final List<RemittanceRef> remittances;
    final List<String> voidedPayments;

    Block(List<String> fiscalSystems, List<String> rectificativaDocNos) {
      this(REASON_FISCAL, fiscalSystems, rectificativaDocNos, List.of(), List.of());
    }

    private Block(String reason, List<String> fiscalSystems, List<String> rectificativaDocNos,
        List<RemittanceRef> remittances, List<String> voidedPayments) {
      this.reason = reason;
      this.fiscalSystems = fiscalSystems;
      this.fiscalSystem = String.join(", ", fiscalSystems);
      this.rectificativaDocNos = rectificativaDocNos;
      this.remittances = remittances;
      this.voidedPayments = voidedPayments;
    }

    /** A block because a live remittance holds the invoice; {@code remittances} not empty. */
    static Block inRemittances(List<RemittanceRef> remittances) {
      return new Block(REASON_REMITTANCE, List.of(), List.of(), remittances, List.of());
    }

    /** A block because the invoice was sent to TicketBAI (ETP-6759). */
    static Block tbaiSent() {
      return new Block(REASON_TBAI_SENT, List.of(), List.of(), List.of(), List.of());
    }

    /** A block because the invoice links to voided payments; {@code docNos} not empty. */
    static Block withVoidedPayments(List<String> docNos) {
      return new Block(REASON_VOIDED_PAYMENTS, List.of(), List.of(), List.of(), docNos);
    }

    /** "remittance 1000028 (PE)" / "remittances A (CP), B (PE)": each with its own status. */
    String remittanceSummary() {
      if (remittances.size() == 1) {
        return "remittance " + remittances.get(0).documentNo + " (" + remittances.get(0).status
            + ")";
      }
      List<String> parts = new ArrayList<>();
      for (RemittanceRef ref : remittances) {
        parts.add(ref.documentNo + " (" + ref.status + ")");
      }
      return "remittances " + String.join(", ", parts);
    }

    /**
     * The closing advice of the English messages, chosen by the status of the FIRST remittance
     * (the one the SPA opens), mirroring the SPA wording: a draft (PE, or any status not listed)
     * can have the invoice removed; a processed / sent one must be reactivated first; a collected
     * or paid one (CT, PT, CP, PP) offers no way out, so no removal is suggested.
     */
    String remittanceHint() {
      boolean several = remittances.size() > 1;
      String where = several ? "the first remittance" : "that remittance";
      switch (String.valueOf(remittances.get(0).status)) {
        case "PR":
        case "SB":
          return "Reactivate the remittance and remove the invoice from it to edit it.";
        case "CT":
        case "CP":
          return "The invoice is already collected in " + where + " and cannot be edited.";
        case "PT":
        case "PP":
          return "The invoice is already paid in " + where + " and cannot be edited.";
        default:
          return "Remove it from the remittance to edit it.";
      }
    }

    /** The document numbers of {@link #remittances}, in order. */
    List<String> remittanceDocNos() {
      List<String> docNos = new ArrayList<>();
      for (RemittanceRef ref : remittances) {
        docNos.add(ref.documentNo);
      }
      return docNos;
    }
  }

  /** A remittance holding the invoice: id, document number and status code. */
  static final class RemittanceRef {
    final String id;
    final String documentNo;
    final String status;

    RemittanceRef(String id, String documentNo, String status) {
      this.id = id;
      this.documentNo = documentNo;
      this.status = status;
    }

    JSONObject toJson() throws JSONException {
      return new JSONObject().put("id", id).put("documentNo", documentNo).put("status", status);
    }
  }

  /**
   * Injects {@code reactivationBlocked} (boolean) and, when {@code true},
   * {@code reactivationBlockedFiscalSystem} / {@code reactivationBlockedRectificativas} into the
   * GET response — the read-only signal {@link #computeBlock} computes, so the SPA's "Reactivar"
   * button can skip its pre-unpost step entirely instead of un-posting a reactivation it already
   * knows will be refused.
   *
   * <p>{@code reactivationBlockedFiscalSystem} is a real {@code JSONArray} (ETP-5745, matching
   * {@code reject()}'s own {@code messageParams.fiscalSystem}), NOT the comma-joined
   * {@link Block#fiscalSystem} — both of this field's SPA consumers
   * ({@code DetailMoreActionsMenu.jsx}'s pre-unpost check, {@code useInvoiceWindow.js}'s bulk-bar
   * row preview) build the SAME translated sentence the live 422 shows, and need the identical
   * locale-aware conjunction join ({@code joinWithConjunction} in {@code backendErrors.js}) to stay
   * consistent with it — a backend-side comma join can't know the SPA's active locale.
   *
   * <p>ETP-6247 CP-43: also {@code reactivationBlockedReason} ({@value #REASON_FISCAL} |
   * {@value #REASON_REMITTANCE} | {@value #REASON_VOIDED_PAYMENTS} | {@value #REASON_TBAI_SENT})
   * when blocked; for
   * {@value #REASON_REMITTANCE} the fiscal fields are absent and {@code reactivationBlockedRemittances} is {@code [{id, documentNo, status}]}.
   * {@code reactivationBlocked} stays {@code true} for any reason.</p>
   *
   * <p>ETP-6759: for {@value #REASON_TBAI_SENT} only {@code reactivationBlockedReason} is added.</p>
   *
   * <p>ETP-6247 CP-61: for {@value #REASON_VOIDED_PAYMENTS} the fiscal fields are absent too and
   * {@code reactivationBlockedPayments} is the document numbers of the voided or returned payments,
   * a {@code JSONArray} of strings, ordered.</p>
   *
   * @param rec the invoice record JSON object; modified in-place
   * @param invoiceId the primary key of the invoice being enriched
   */
  static void enrichReactivationBlock(JSONObject rec, String invoiceId) throws JSONException {
    Block block = computeBlock(invoiceId);
    rec.put("reactivationBlocked", block != null);
    if (block == null) {
      return;
    }
    rec.put("reactivationBlockedReason", block.reason);
    if (REASON_REMITTANCE.equals(block.reason)) {
      JSONArray remittances = new JSONArray();
      for (RemittanceRef ref : block.remittances) {
        remittances.put(ref.toJson());
      }
      rec.put("reactivationBlockedRemittances", remittances);
    } else if (REASON_VOIDED_PAYMENTS.equals(block.reason)) {
      rec.put("reactivationBlockedPayments", new JSONArray(block.voidedPayments));
    } else if (REASON_FISCAL.equals(block.reason)) {
      rec.put("reactivationBlockedFiscalSystem", new JSONArray(block.fiscalSystems));
      rec.put("reactivationBlockedRectificativas", new JSONArray(block.rectificativaDocNos));
    }
  }

  /**
   * {@code true} for a {@code documentAction=RE} request on the ACTION endpoint — same shape as
   * {@link GlJournalHeaderHandler}'s own {@code resolveDocAction}: the body carries the action
   * either at the root ({@code docAction}/{@code documentAction}) or nested under
   * {@code fieldValues} as sent by the draft-mode confirm button.
   */
  static boolean isReactivateAction(NeoContext context) {
    if (context == null || !NeoEndpointType.ACTION.equals(context.getEndpointType())
        || !FIELD_DOCUMENT_ACTION.equals(context.getFieldName())) {
      return false;
    }
    JSONObject body = context.getRequestBody();
    if (body == null) {
      return false;
    }
    JSONObject fieldValues = body.optJSONObject("fieldValues");
    String docAction = fieldValues != null
        ? fieldValues.optString(FIELD_DOCUMENT_ACTION, "")
        : body.optString("docAction", body.optString(FIELD_DOCUMENT_ACTION, ""));
    return DOC_ACTION_REACTIVATE.equals(docAction);
  }

  private static Invoice readInvoice(String invoiceId) {
    OBContext.setAdminMode(true);
    try {
      return OBDal.getInstance().get(Invoice.class, invoiceId);
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /**
   * EVERY fiscal system that accepted this invoice, in a stable order (SII, Verifactu,
   * TicketBAI), or an empty list when none has an accepted status. Reading all three stored
   * columns is cheap and harmless even for a system the org never configured (the column then
   * simply stays blank).
   *
   * <p><b>ETP-5745 CP-9 fix:</b> an invoice accepted by more than one fiscal system at once (an
   * org migrating between systems, or one simply running two in parallel) used to be reported as
   * accepted by SII alone — the former if/else-if chain stopped at the first match, so a user
   * reactivating an invoice that both SII AND TicketBAI had accepted only ever saw "SII" in the
   * refusal message. Every accepted system is now collected and joined (see {@link #reject}).
   */
  private static List<String> fiscallyAcceptedSystems(Invoice invoice) {
    List<String> systems = new ArrayList<>();
    String sii = invoice.getAeatsiiEstado();
    if (SII_ACCEPTED_CORRECT.equals(sii) || SII_ACCEPTED_WITH_ERRORS.equals(sii)) {
      systems.add("SII");
    }
    String verifactu = invoice.getEtvfacInvoiceStatus();
    if (VERIFACTU_ACCEPTED.equals(verifactu) || VERIFACTU_ACCEPTED_WITH_ERRORS.equals(verifactu)) {
      systems.add("Verifactu");
    }
    String tbai = invoice.getETGOTbaiStatus();
    if (TBAI_ACCEPTED_RECEIVED.equals(tbai)) {
      systems.add("TicketBAI");
    }
    return systems;
  }

  /**
   * The document numbers of every COMPLETED rectificativa linked back to {@code invoiceId} via
   * {@code C_Invoice_Reverse} — the same table {@link InvoiceRectificationLinkSupport#enrichOriginInvoice}
   * reads, in the opposite direction: here {@code invoiceId} is the ORIGIN
   * ({@code reversed_c_invoice_id}), and the rows returned are its rectificativa(s)
   * ({@code c_invoice_id}). A rectificativa still in draft is deliberately excluded by the
   * {@code docstatus = 'CO'} filter — it must not block reactivation (explicit "no regression"
   * case in the ticket).
   */
  @SuppressWarnings("java:S2077")
  private static List<String> completedRectificativaDocNos(String invoiceId) {
    List<String> docNos = new ArrayList<>();
    String sql = "SELECT inv.documentno "
        + "FROM c_invoice_reverse r "
        + "JOIN c_invoice inv ON inv.c_invoice_id = r.c_invoice_id "
        + "WHERE r.reversed_c_invoice_id = ? AND r.isactive = 'Y' AND inv.docstatus = ? "
        + "ORDER BY inv.documentno";
    OBContext.setAdminMode(true);
    try {
      Connection conn = OBDal.getInstance().getConnection();
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setString(1, invoiceId);
        ps.setString(2, STATUS_COMPLETED);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            docNos.add(rs.getString(1));
          }
        }
      }
    } catch (Exception e) {
      log.warn("Could not resolve completed rectificativas for invoice {}: {}", invoiceId,
          e.getMessage());
    } finally {
      OBContext.restorePreviousMode();
    }
    return docNos;
  }

  /**
   * The 422 refusal, in the same flat {@code success:false}/{@code message}/{@code messageKeys}/
   * {@code messageParams} shape {@link InvoicePostingGate#checkUnpost} answers with — this guard
   * also protects an ACTION-endpoint document action, not a CRUD field update (which is
   * {@link CompletedInvoiceWriteFence}'s {@code error}-wrapped shape instead).
   */
  private static NeoResponse reject(List<String> fiscalSystems, List<String> rectificativaDocNos)
      throws JSONException {
    // Plain English fallback only (never shown when the SPA's locale-aware translation runs) —
    // a straight comma join is fine here, there is no template/locale concern for this one string.
    String fiscalSystemList = String.join(", ", fiscalSystems);
    String rectificativaList = String.join(", ", rectificativaDocNos);
    String plural = rectificativaDocNos.size() > 1 ? "invoices" : "invoice";
    String message = "This invoice cannot be reactivated because it has already been accepted by "
        + fiscalSystemList + " and is rectified by " + plural + " " + rectificativaList + ".";

    JSONObject body = new JSONObject();
    body.put(NeoProcessService.SUCCESS, false);
    body.put(NeoProcessService.MESSAGE, message);
    body.put(NeoProcessService.MESSAGE_KEYS,
        new JSONArray(List.of(MSG_REACTIVATE_FISCAL_RECTIFIED)));
    JSONObject messageParams = new JSONObject();
    // A real JSONArray, not pre-joined — ETP-5745: lets the frontend apply a locale-aware
    // conjunction ("SII y TicketBAI") instead of the generic comma join every other array-valued
    // messageParam gets (see translateInvoiceReactivateFiscalRectified in backendErrors.js).
    messageParams.put("fiscalSystem", new JSONArray(fiscalSystems));
    messageParams.put("rectificativas", new JSONArray(rectificativaDocNos));
    body.put(NeoProcessService.MESSAGE_PARAMS, messageParams);
    return NeoResponse.error(NeoActionContract.SC_UNPROCESSABLE, body);
  }

  /**
   * The 422 for an invoice held by a remittance (ETP-6247 CP-43), same flat shape as
   * {@link #reject}. {@code messageParams}: {@code remittances} (document numbers),
   * {@code remittanceStatuses} (status of each, same order), {@code remittanceStatus} and {@code remittanceId} (of the first, which the SPA opens).
   */
  private static NeoResponse rejectInRemittance(List<RemittanceRef> remittances)
      throws JSONException {
    RemittanceRef first = remittances.get(0);
    Block block = Block.inRemittances(remittances);
    List<String> docNos = block.remittanceDocNos();
    JSONObject body = new JSONObject();
    body.put(NeoProcessService.SUCCESS, false);
    body.put(NeoProcessService.MESSAGE, "Invoice is in " + block.remittanceSummary() + ". "
        + block.remittanceHint());
    body.put(NeoProcessService.MESSAGE_KEYS, new JSONArray(List.of(MSG_REACTIVATE_IN_REMITTANCE)));
    JSONObject messageParams = new JSONObject();
    messageParams.put("remittances", new JSONArray(docNos));
    List<String> statuses = new ArrayList<>();
    for (RemittanceRef ref : remittances) {
      statuses.add(ref.status);
    }
    messageParams.put("remittanceStatuses", new JSONArray(statuses));
    messageParams.put("remittanceStatus", first.status);
    messageParams.put("remittanceId", first.id);
    body.put(NeoProcessService.MESSAGE_PARAMS, messageParams);
    return NeoResponse.error(NeoActionContract.SC_UNPROCESSABLE, body);
  }

  /**
   * The 422 for an invoice already sent to TicketBAI (ETP-6759), same flat shape as
   * {@link #reject}; no {@code messageParams}.
   */
  private static NeoResponse rejectTbaiSent() throws JSONException {
    JSONObject body = new JSONObject();
    body.put(NeoProcessService.SUCCESS, false);
    body.put(NeoProcessService.MESSAGE,
        "This invoice cannot be reactivated because it has already been sent to TicketBAI.");
    body.put(NeoProcessService.MESSAGE_KEYS, new JSONArray(List.of(MSG_REACTIVATE_TBAI_SENT)));
    return NeoResponse.error(NeoActionContract.SC_UNPROCESSABLE, body);
  }

  /**
   * The 422 for an invoice linked to voided or returned payments (ETP-6247 CP-61), same flat shape
   * as {@link #reject}. {@code messageParams.payments}: the document numbers, ordered.
   */
  private static NeoResponse rejectVoidedPayments(List<String> docNos) throws JSONException {
    JSONObject body = new JSONObject();
    body.put(NeoProcessService.SUCCESS, false);
    body.put(NeoProcessService.MESSAGE,
        "The invoice has voided or returned payments (" + String.join(", ", docNos)
            + ") and cannot be reactivated.");
    body.put(NeoProcessService.MESSAGE_KEYS,
        new JSONArray(List.of(MSG_REACTIVATE_VOIDED_PAYMENTS)));
    JSONObject messageParams = new JSONObject();
    messageParams.put("payments", new JSONArray(docNos));
    body.put(NeoProcessService.MESSAGE_PARAMS, messageParams);
    return NeoResponse.error(NeoActionContract.SC_UNPROCESSABLE, body);
  }
}
