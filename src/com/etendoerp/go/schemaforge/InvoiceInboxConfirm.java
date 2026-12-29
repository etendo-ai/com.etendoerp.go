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
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.common.invoice.Invoice;

import com.etendoerp.go.schemaforge.data.IncomingDocument;
import com.etendoerp.go.schemaforge.ocr.OcrLookups;
import com.etendoerp.go.schemaforge.util.NeoDateFormat;

/**
 * ETP-6051 — the {@code confirm} action of the invoice inbox: {@code POST
 * /sws/neo/invoice-inbox/header/{id}/action/confirm} turns ONE reviewed document into a COMPLETED
 * purchase invoice with the original file attached, creating the vendor and the products the
 * document needs, all or nothing. A batch is the SPA sending one request per document.
 *
 * <p>The request body is optional and only carries {@code {"updated": "<token>", "timing":
 * {"shareMs": n}}}: the token the panel read (a stale one is refused 409 {@code stale_document}) and,
 * ETP-6615, the share of the confirm dialog's time this document gets in a batch (clamped to
 * {@value InvoiceInboxTiming#MAX_SHARE_MS} ms; a malformed {@code timing} is ignored, never refused).
 * Right after the commit the processing time of the document is frozen
 * ({@link InvoiceInboxTiming#freezeAtConfirm}) and sent with the event. The flow, each step a class of its
 * own: {@link InvoiceInboxConfirmClaim} (guards, row lock, idempotency),
 * {@link InvoiceInboxConfirmChecks} (validation, duplicates, address, rate, on the stored document),
 * {@link InvoiceInboxConfirmWork} (the unit of work, one commit: the completion), and on a failure
 * {@link InvoiceInboxConfirmFailure} (the row becomes {@code ERROR} / {@code CONFIRM_FAILED} in a new
 * transaction, the answer is 422 {@code confirm_failed}).</p>
 *
 * <p>The confirm NEVER writes {@code ADJUSTED}: the KPI reads the flag the document carries when it
 * first becomes {@code CONFIRMED}. After the commit, and only on that first transition, it sends
 * {@code backend_invoice_inbox_document_confirmed} ({@link InvoiceInboxTelemetry}); a document that is
 * already confirmed answers {@code alreadyConfirmed: true} and emits nothing.</p>
 *
 * <p>Answers: 200 {@code {id, status, invoice {id, documentNo, identifier}, adjusted, createdVendor,
 * createdProducts, alreadyConfirmed, totalMismatch, matching, linkedAtConfirm?}} (ETP-6520:
 * {@code matching}, the per-line links to receipts and orders, see {@link PurchaseInvoiceMatchingReport};
 * always present on a success; ETP-6843: {@code linkedAtConfirm}, only when the confirmation linked the
 * document to a vendor or products another document had created meanwhile); after the commit of a
 * document that created a vendor, its pending siblings are re-linked ({@link InvoiceInboxSiblingRelink});
 * refusals 403 {@code access_denied} / {@code org_not_allowed} /
 * {@code QUOTA_EXCEEDED}, 404 {@code not_found}, 409 {@code not_confirmable} / {@code stale_document},
 * 422 {@code not_valid} / {@code duplicate_invoice} / {@code missing_exchange_rate} /
 * {@code price_list_tax_included} / {@code vendor_address_missing} /
 * {@code vendor_address_incomplete} / {@code vendor_address_too_long} (ETP-6843: the street, number or
 * building name of the address to create overflow their columns; {@code error.fields} is a list of
 * {@code {field, max}}) / {@code confirm_failed}; 409 {@code vendor_exists} /
 * {@code product_exists} (ETP-6843: see {@link InvoiceInboxConfirmRematch}).</p>
 */
final class InvoiceInboxConfirm {

  static final String ACTION = "confirm";
  static final String CODE_NOT_CONFIRMABLE = "not_confirmable";
  static final String CODE_DUPLICATE_INVOICE = "duplicate_invoice";
  static final String CODE_PRICE_LIST_TAX_INCLUDED = "price_list_tax_included";
  static final String CODE_MISSING_EXCHANGE_RATE = "missing_exchange_rate";
  static final String CODE_VENDOR_ADDRESS_MISSING = "vendor_address_missing";
  /** 422: a NEW vendor's address lacks fields the confirm requires; {@code error.fields} names them. */
  static final String CODE_VENDOR_ADDRESS_INCOMPLETE = "vendor_address_incomplete";
  /**
   * 422 (ETP-6843): the address a NEW vendor (or a linked vendor without any location) would be created
   * with does not fit the columns while {@code structured-address-for-sepa} is on; refused before
   * anything is written and without touching the row. {@code error.fields} is a list of
   * {@code {field, max}} with the review keys {@code address}, {@code buildingNumber},
   * {@code buildingName}.
   */
  static final String CODE_VENDOR_ADDRESS_TOO_LONG = "vendor_address_too_long";
  /**
   * 409: the vendor of the document exists already (ETP-6843: another document of the same supplier
   * created it, or several vendors share the tax id); the document was corrected and stored, or the
   * candidates are listed, and it must be reviewed and confirmed again.
   */
  static final String CODE_VENDOR_EXISTS = "vendor_exists";
  /** 422: the linked vendor has addresses but none is an invoice (bill-to) one (ETP-6843 CP-01). */
  static final String CODE_VENDOR_ADDRESS_NOT_BILL_TO = "vendor_address_not_bill_to";
  /** 409: a product the document would create exists already (ETP-6843); same handling as the vendor. */
  static final String CODE_PRODUCT_EXISTS = "product_exists";
  static final String CODE_CONFIRM_FAILED = "confirm_failed";
  /** The {@code ERROR_CODE} a row carries after a failed confirmation. */
  static final String CONFIRM_FAILED = "CONFIRM_FAILED";

  private static final Logger log = LogManager.getLogger(InvoiceInboxConfirm.class);
  private static final String KEY_UPDATED = "updated";
  private static final String KEY_TIMING = "timing";
  private static final String KEY_SHARE_MS = "shareMs";
  /** The per-line result of the purchase auto-matching (ETP-6520); always present on a success. */
  static final String KEY_MATCHING = "matching";
  /**
   * ETP-6843: present only when the confirmation linked the document to a vendor or products that
   * another document had created meanwhile: {@code {vendor: boolean, products: n}}.
   */
  static final String KEY_LINKED_AT_CONFIRM = "linkedAtConfirm";
  private static final String KEY_ERROR = "error";

  private InvoiceInboxConfirm() {
  }

  /**
   * Confirms the document.
   *
   * @param recordId the id of the {@code ETGO_INCOMING_DOCUMENT} row
   * @param body     the request body {@code {updated?}}, may be {@code null}
   * @return the answer described on the class
   */
  static NeoResponse confirm(String recordId, JSONObject body) {
    long startedNanos = System.nanoTime();
    Request request;
    try {
      request = parse(body);
    } catch (IllegalArgumentException refusal) {
      return InvoiceInboxEditGate.refuse(400, InvoiceInboxEditGate.CODE_INVALID_REQUEST,
          InvoiceInboxMessages.INVALID_REQUEST, null, "max", "0");
    }
    InvoiceInboxConfirmClaim.Opened opened = InvoiceInboxConfirmClaim.open(recordId, request.token);
    if (opened.response() != null) {
      return opened.response();
    }
    try {
      return opened.alreadyConfirmed() ? answerAlready(opened.row())
          : confirmRow(opened.row(), request.shareMs, startedNanos);
    } catch (JSONException e) {
      throw new IllegalStateException("Could not build the confirm answer", e);
    }
  }

  private static NeoResponse confirmRow(IncomingDocument row, long shareMs, long startedNanos)
      throws JSONException {
    JSONObject document = document(row);
    Optional<OcrLookups> lookups = InvoiceInboxReview.lookupsFor(row.getTargetType());
    String rowId = row.getId();
    String clientId = row.getClient().getId();
    // ETP-6843: before anything is judged or created, ask again whether the vendor and the products
    // the document calls new still are (another document of the same supplier may have created them).
    InvoiceInboxConfirmRematch.Outcome rematch;
    try {
      // ETP-6843: before ANY write of this confirmation (see the method): the address of an existing vendor
      InvoiceInboxVendorAddressRefresh.lockIfAddressless(row, document, lookups);
      rematch = InvoiceInboxConfirmRematch.run(row, document, lookups);
    } catch (RuntimeException e) {
      OBDal.getInstance().rollbackAndClose();
      return failed(rowId, refusalOf(
          NeoErrorResponses.fromException(e, "POST", "Inbox confirm " + rowId, null)));
    }
    if (rematch.refusal() != null) {
      return rematch.refusal();
    }
    if (rematch.linkedAnything()) {
      // the links are stored on the row: judge and create from the corrected document
      document = document(row);
    }
    // ETP-6843: the vendor's address is asked again before judging; the stored stamp follows it
    boolean addressRefreshed = InvoiceInboxVendorAddressRefresh.refreshLocked(row);
    if (addressRefreshed) {
      document = document(row);
    }
    NeoResponse refusal = InvoiceInboxConfirmChecks.preflight(row, document, lookups);
    if (refusal != null) {
      return rematch.linkedAnything() || addressRefreshed ? withStoredToken(refusal, row) : refusal;
    }
    InvoiceInboxConfirmWork.Done done;
    try {
      done = InvoiceInboxConfirmWork.run(row, document, lookups);
    } catch (NeoQuotaCreateCheck.Refused e) {
      // toResponse() rolls the transaction back itself (unless a batch owns it): once only.
      return e.toResponse();
    } catch (InvoiceInboxConfirmWork.Stop stop) {
      OBDal.getInstance().rollbackAndClose();
      return stop.refusal() != null ? stop.refusal() : failed(rowId, stop.detail());
    } catch (InvoiceSifPreset.Refused e) {
      OBDal.getInstance().rollbackAndClose();
      return failed(rowId, refusalOf(e.toResponse()));
    } catch (Exception e) {
      // Classified and sanitized as any NEO failure: no SQL, paths or stack frames reach the row.
      return failed(rowId, refusalOf(
          NeoErrorResponses.fromException(e, "POST", "Inbox confirm " + rowId, null)));
    }
    // The invoice is completed and committed: from here nothing may answer a failure.
    InvoiceInboxTiming.Times times = InvoiceInboxTiming.freezeAtConfirm(rowId,
        shareSeconds(shareMs, startedNanos));
    InvoiceInboxTelemetry.documentConfirmed(done.adjusted, clientId, times);
    if (rematch.linkedAnything()) {
      done = done.withLinked(rematch.toJson());
    }
    // ETP-6843: the pending documents of the same new supplier now have a vendor to link to
    InvoiceInboxSiblingRelink.afterConfirm(rowId, clientId, done.vendorId);
    return answerDone(rowId, done);
  }

  /**
   * A refusal answered after the re-check stored links on the row (ETP-6843): the row moved, so the
   * answer carries the NEW {@code updated} token and the row status, as the 409 of the re-check does,
   * and the panel's next save is not refused as stale. A refusal that already names its token (the
   * {@code not_valid} one) keeps it.
   */
  private static NeoResponse withStoredToken(NeoResponse refusal, IncomingDocument row)
      throws JSONException {
    JSONObject error = refusal.getBody() == null ? null : refusal.getBody().optJSONObject(KEY_ERROR);
    if (error != null && !error.has(KEY_UPDATED)) {
      error.put(KEY_UPDATED, NeoDateFormat.toAuditToken(row.getUpdated()))
          .put(InvoiceInboxEditGate.KEY_DOCUMENT_STATUS, row.getStatus());
    }
    return refusal;
  }

  /** The answer of a committed confirmation; a failure building it answers the idempotent shape. */
  private static NeoResponse answerDone(String rowId, InvoiceInboxConfirmWork.Done done) {
    try {
      return success(rowId, done);
    } catch (JSONException | RuntimeException e) {
      log.warn("Inbox confirm {}: the invoice {} is completed but its answer failed: {}", rowId,
          done.invoiceId, e.getMessage());
      return NeoResponse.ok(new JSONObject(Map.of("id", rowId, "status",
          InvoiceInboxConfirmClaim.STATUS_CONFIRMED, "invoice",
          new JSONObject(Map.of("id", done.invoiceId)), "adjusted", done.adjusted,
          "createdVendor", done.createdVendor, "createdProducts", done.createdProducts,
          "alreadyConfirmed", true, "totalMismatch", done.totalMismatch,
          KEY_MATCHING, done.matchingOrRead())));
    }
  }

  /** The reason to record for an error response: its message and the AD message keys it named. */
  private static InvoiceInboxFailureDetail.Detail refusalOf(NeoResponse response) {
    return InvoiceInboxFailureDetail.ofRefusal(messageOf(response), messageKeysOf(response));
  }

  /** The AD message keys of an error response ({@code error.messageKeys}); empty when none. */
  private static List<String> messageKeysOf(NeoResponse response) {
    JSONObject error = response.getBody() == null ? null : response.getBody().optJSONObject(KEY_ERROR);
    return InvoiceInboxFailureDetail.messageKeysOf(
        error == null ? null : error.optJSONArray("messageKeys"));
  }

  /** The English message of an error response, empty when it has none. */
  private static String messageOf(NeoResponse response) {
    JSONObject error = response.getBody() == null ? null : response.getBody().optJSONObject(KEY_ERROR);
    return error == null ? "" : error.optString("message", "");
  }

  /** The refusal after a failed unit: the failure is recorded in a new transaction first. */
  private static NeoResponse failed(String rowId, InvoiceInboxFailureDetail.Detail reason) {
    InvoiceInboxConfirmFailure.recordFailure(rowId, reason);
    // error.code is the envelope's own ("confirm_failed"), so the identifier travels as
    // detailCode / detailParams next to the English detail.
    JSONObject details = InvoiceInboxEditGate.details("detail", reason.text());
    try {
      details.put("detailCode", reason.code()).put("detailParams", reason.paramsJson());
    } catch (JSONException e) {
      throw new IllegalStateException("Could not build the confirm failure details", e);
    }
    return InvoiceInboxEditGate.refuse(422, CODE_CONFIRM_FAILED,
        InvoiceInboxMessages.CONFIRM_FAILED, details, "reason", reason.text());
  }

  private static NeoResponse success(String rowId, InvoiceInboxConfirmWork.Done done)
      throws JSONException {
    Invoice invoice = OBDal.getInstance().get(Invoice.class, done.invoiceId);
    JSONObject body = answer(rowId, invoice, done.adjusted, done.createdVendor,
        done.createdProducts, false, done.totalMismatch, done.matchingOrRead(),
        done.linkedAtConfirm);
    if (done.createdVendorAddress) {
      body.put("createdVendorAddress", true);
    }
    return NeoResponse.ok(body);
  }

  private static NeoResponse answerAlready(IncomingDocument row) throws JSONException {
    return NeoResponse.ok(answer(row.getId(), row.getInvoice(),
        Boolean.TRUE.equals(row.isAdjusted()), false, 0, true,
        totalMismatchOf(row), alreadyMatching(row), null));
  }

  /** The matching of the confirmed invoice, for the replay; empty when the row has no invoice. */
  private static JSONArray alreadyMatching(IncomingDocument row) {
    return row.getInvoice() == null ? new JSONArray()
        : PurchaseInvoiceMatchingReport.forInvoiceOrEmpty(row.getInvoice().getId());
  }

  private static boolean totalMismatchOf(IncomingDocument row) throws JSONException {
    JSONObject document = document(row);
    return InvoiceInboxSummary.totalMismatch(document,
        InvoiceInboxLiveChecks.documentCurrency(document, row));
  }

  /** The 200 body; the id is the inbox row's, as the other actions of the inbox answer. */
  private static JSONObject answer(String rowId, Invoice invoice, boolean adjusted,
      boolean createdVendor, int createdProducts, boolean already, boolean totalMismatch,
      JSONArray matching, JSONObject linkedAtConfirm) throws JSONException {
    JSONObject answer = new JSONObject().put("id", rowId)
        .put("status", InvoiceInboxConfirmClaim.STATUS_CONFIRMED)
        .put("invoice", invoice == null ? JSONObject.NULL
            : new JSONObject().put("id", invoice.getId())
                .put("documentNo", StringUtils.defaultString(invoice.getDocumentNo()))
                .put("identifier", invoice.getIdentifier()))
        .put("adjusted", adjusted).put("createdVendor", createdVendor)
        .put("createdProducts", createdProducts).put("alreadyConfirmed", already)
        .put("totalMismatch", totalMismatch).put(KEY_MATCHING, matching);
    if (linkedAtConfirm != null) {
      answer.put(KEY_LINKED_AT_CONFIRM, linkedAtConfirm);
    }
    return answer;
  }

  /** What a request carries: the stale-check token and the dialog share of the batch, in ms. */
  private static final class Request {
    private final String token;
    private final long shareMs;

    private Request(String token, long shareMs) {
      this.token = token;
      this.shareMs = shareMs;
    }
  }

  /**
   * The token (empty when it has none or there is no body) and the dialog share of a body that
   * carries nothing else than {@code updated} and {@code timing}.
   */
  private static Request parse(JSONObject body) {
    if (body == null) {
      return new Request("", 0L);
    }
    Iterator<?> keys = body.keys();
    while (keys.hasNext()) {
      Object key = keys.next();
      if (!KEY_UPDATED.equals(key) && !KEY_TIMING.equals(key)) {
        throw new IllegalArgumentException("unknown key");
      }
    }
    Object updated = body.opt(KEY_UPDATED);
    if (updated != null && !JSONObject.NULL.equals(updated) && !(updated instanceof String)) {
      throw new IllegalArgumentException("updated must be a string");
    }
    return new Request(updated instanceof String ? ((String) updated).trim() : "",
        shareMsOf(body.opt(KEY_TIMING)));
  }

  /**
   * The dialog share of a {@code timing} value, clamped; 0 for anything malformed (not an object,
   * {@code shareMs} missing, not a number, not finite or negative): the time is a measure, never a
   * reason to refuse a confirmation.
   */
  private static long shareMsOf(Object timing) {
    if (!(timing instanceof JSONObject)) {
      return 0L;
    }
    Object share = ((JSONObject) timing).opt(KEY_SHARE_MS);
    if (!(share instanceof Number)) {
      return 0L;
    }
    double value = ((Number) share).doubleValue();
    if (!Double.isFinite(value) || value < 0) {
      return 0L;
    }
    return (long) Math.min(value, InvoiceInboxTiming.MAX_SHARE_MS);
  }

  /** The dialog share plus the server's own measure of this confirm (entry to after the commit). */
  private static BigDecimal shareSeconds(long shareMs, long startedNanos) {
    double serverSeconds = Math.min((System.nanoTime() - startedNanos) / 1_000_000_000d,
        InvoiceInboxTiming.MAX_SERVER_CONFIRM_SECONDS);
    return InvoiceInboxTiming.secondsOfMillis(shareMs)
        .add(InvoiceInboxTiming.measuredSeconds(Math.max(serverSeconds, 0d)));
  }

  /** The stored document, the empty skeleton when it cannot be read: judged as an empty one. */
  private static JSONObject document(IncomingDocument row) throws JSONException {
    if (!StringUtils.isBlank(row.getCurrentData())) {
      try {
        return new JSONObject(row.getCurrentData());
      } catch (JSONException e) {
        // an unreadable document is judged as an empty one: it is not valid
      }
    }
    return InvoiceInboxReview.skeleton();
  }
}
