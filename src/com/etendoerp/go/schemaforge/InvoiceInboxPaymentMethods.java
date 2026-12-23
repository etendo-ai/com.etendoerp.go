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
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_PAYMENT_METHOD;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_PAYMENT_METHOD_CANDIDATES;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_PAYMENT_METHOD_CLEARED;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_PAYMENT_METHOD_RAW;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_PAYMENT_METHOD_SIMILARITY;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_PAYMENT_METHOD_SOURCE;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_PAYMENT_METHOD_SUGGESTIONS;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_STATE;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_VENDOR;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.PM_MANUAL;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.PM_PRINTED;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.PM_SIMILAR;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.S_LINKED;

import java.util.Optional;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.financialmgmt.payment.FIN_PaymentMethod;

import com.etendoerp.go.schemaforge.data.IncomingDocument;
import com.etendoerp.go.schemaforge.ocr.InvoiceInboxPaymentEvidence;
import com.etendoerp.go.schemaforge.ocr.PaymentMethodResolver;
import com.etendoerp.go.schemaforge.ocr.PaymentMethodResolver.Method;
import com.etendoerp.go.schemaforge.ocr.PaymentMethodResolver.Resolution;

/**
 * The payment METHOD of an inbox document (ETP-6890): initialization from the document, the
 * vendor's history and card and the system default ({@link PaymentMethodResolver}), the manual edit
 * ({@code setHeader.paymentMethodId}), what a vendor change does to it, and the confirmation.
 *
 * <p>The method and the payment term are independent: neither overwrites the other, and editing one
 * never touches the other.</p>
 */
final class InvoiceInboxPaymentMethods {
  /** The {@code setHeader} key that sets the method (an id, or {@code null} to clear it). */
  static final String METHOD_ID = "paymentMethodId";
  /** The missing code of an empty (mandatory) method. */
  static final String MISSING = K_PAYMENT_METHOD;

  private InvoiceInboxPaymentMethods() {
  }

  /** Decorates a document that has no method keys yet; the presence of the key records the result. */
  static void initialize(JSONObject document, IncomingDocument row) throws JSONException {
    JSONObject header = document.optJSONObject(K_HEADER);
    if (header == null) {
      return;
    }
    sanitizeStored(header);
    if (header.has(K_PAYMENT_METHOD)) {
      refreshRaw(header, row);
      return;
    }
    if (row.getInvoice() != null) {
      var method = row.getInvoice().getPaymentMethod();
      write(header, method == null ? new Resolution(null, null, null, java.util.List.of())
          : new Resolution(new Method(method.getId(), method.getName()), null, null,
              java.util.List.of()), false);
      return;
    }
    InvoiceInboxPaymentEvidence evidence = InvoiceInboxPaymentEvidence.read(extracted(row), null);
    write(header, resolve(row, linkedVendorId(header), evidence.methodRaw(), evidence.raw()),
        false);
  }

  private static final String NAME = "name";
  private static final String SIMILARITY = "similarity";
  private static final int MAX_LISTED = 10;
  private static final int MAX_PERCENT = 100;

  /**
   * The stored similarity and lists are echoed to the client, so they are held to their shape when
   * read: the similarity is an integer 0..100 (else null); the suggestions and candidates are lists
   * of at most 10 objects with a string id and name (and, for suggestions, an integer similarity),
   * anything else is dropped. Never throws: a document stored by a version that wrote something else
   * simply loses the malformed part.
   */
  static void sanitizeStored(JSONObject header) {
    try {
      Object similarity = header.opt(K_PAYMENT_METHOD_SIMILARITY);
      if (similarity != null && !JSONObject.NULL.equals(similarity)
          && !(similarity instanceof Number number && number.doubleValue() == number.intValue()
              && number.intValue() >= 0 && number.intValue() <= MAX_PERCENT)) {
        header.put(K_PAYMENT_METHOD_SIMILARITY, JSONObject.NULL);
      }
      if (header.has(K_PAYMENT_METHOD_SUGGESTIONS)) {
        header.put(K_PAYMENT_METHOD_SUGGESTIONS,
            cleanList(header.opt(K_PAYMENT_METHOD_SUGGESTIONS), true));
      }
      if (header.has(K_PAYMENT_METHOD_CANDIDATES)) {
        header.put(K_PAYMENT_METHOD_CANDIDATES,
            cleanList(header.opt(K_PAYMENT_METHOD_CANDIDATES), false));
      }
    } catch (JSONException | RuntimeException e) {
      // a malformed stored value never breaks the review
    }
  }

  private static JSONArray cleanList(Object stored, boolean withSimilarity) throws JSONException {
    JSONArray clean = new JSONArray();
    if (!(stored instanceof JSONArray list)) {
      return clean;
    }
    for (int i = 0; i < list.length() && clean.length() < MAX_LISTED; i++) {
      JSONObject item = list.optJSONObject(i);
      if (validItem(item, withSimilarity)) {
        JSONObject out = new JSONObject().put(K_ID, item.get(K_ID)).put(NAME, item.get(NAME));
        if (withSimilarity) {
          out.put(SIMILARITY, item.getInt(SIMILARITY));
        }
        clean.put(out);
      }
    }
    return clean;
  }

  /** A stored list item: a non-blank string id, a string name and, when asked, a whole percent. */
  private static boolean validItem(JSONObject item, boolean withSimilarity) {
    if (item == null) {
      return false;
    }
    boolean named = item.opt(K_ID) instanceof String id && !id.isBlank()
        && item.opt(NAME) instanceof String;
    return named && (!withSimilarity || isWholeNumber(item.opt(SIMILARITY)));
  }

  private static boolean isWholeNumber(Object value) {
    return value instanceof Number number && number.doubleValue() == number.intValue();
  }

  /**
   * A method carried over a reprocess (the person's choice) comes without the printed text, which
   * belongs to the new reading: it is read again from the extraction.
   */
  private static void refreshRaw(JSONObject header, IncomingDocument row) throws JSONException {
    if (header.has(K_PAYMENT_METHOD_RAW) || row.getInvoice() != null) {
      return;
    }
    InvoiceInboxPaymentEvidence evidence = InvoiceInboxPaymentEvidence.read(extracted(row), null);
    String printed = PaymentMethodResolver.printedText(evidence.methodRaw(), evidence.raw());
    header.put(K_PAYMENT_METHOD_RAW, printed == null ? JSONObject.NULL
        : PaymentMethodResolver.echo(printed));
  }

  private static Resolution resolve(IncomingDocument row, String vendorId, String printed,
      String printedTerms) {
    if (row.getClient() == null || row.getOrganization() == null) {
      return new Resolution(null, null, printed == null || printed.isBlank() ? null : printed,
          java.util.List.of());
    }
    String org = row.getOrganization().getId();
    return PaymentMethodResolver.resolve(row.getClient().getId(), org, vendorId, printed,
        printedTerms, () -> Optional.ofNullable(InvoiceInboxHeaderTermDefault.methodId(org)));
  }

  private static JSONObject extracted(IncomingDocument row) {
    String data = row.getExtractedData();
    try {
      return data == null ? null : new JSONObject(data);
    } catch (JSONException invalid) {
      return null;
    }
  }

  /** The id of the linked vendor, {@code null} for a new, ambiguous or absent one. */
  static String linkedVendorId(JSONObject header) {
    JSONObject vendor = header.optJSONObject(K_VENDOR);
    if (vendor == null || !S_LINKED.equals(vendor.optString(K_STATE, ""))) {
      return null;
    }
    String id = vendor.optString(K_ID, "");
    return id.isBlank() || "null".equals(id) ? null : id;
  }

  /**
   * {@code setHeader.paymentMethodId}: the user picks one of the active purchase methods of the
   * client (or clears it). Choosing the shown value changes nothing and never marks, except that a
   * value the user had not chosen yet becomes theirs ({@code manual}).
   */
  static void edit(InvoiceInboxApply.Edit edit, JSONObject op) throws JSONException {
    if (!op.has(METHOD_ID)) {
      return;
    }
    JSONObject header = edit.header();
    String current = idOf(header);
    if (op.isNull(METHOD_ID)) {
      if (current == null && header.optBoolean(K_PAYMENT_METHOD_CLEARED, false)) {
        return;
      }
      JSONArray kept = header.optJSONArray(K_PAYMENT_METHOD_SUGGESTIONS);
      write(header, new Resolution(null, null, textOrNull(header, K_PAYMENT_METHOD_RAW),
          java.util.List.of()), true);
      if (kept != null) {
        // The suggestions stay available for the selector after a clear.
        header.put(K_PAYMENT_METHOD_SUGGESTIONS, kept);
      }
      edit.changed(InvoiceInboxAdjustedPolicy.valueEdit(current != null));
      return;
    }
    String id = op.optString(METHOD_ID, "");
    Method method = edit.row.getClient() == null || edit.row.getOrganization() == null ? null
        : PaymentMethodResolver.usable(edit.row.getClient().getId(),
            edit.row.getOrganization().getId(), id);
    if (method == null) {
      throw InvoiceInboxApplyValues.invalidValue(METHOD_ID, null);
    }
    boolean same = id.equals(current);
    boolean manual = PM_MANUAL.equals(header.optString(K_PAYMENT_METHOD_SOURCE, ""));
    if (same && manual) {
      return;
    }
    write(header, new Resolution(method, PM_MANUAL, textOrNull(header, K_PAYMENT_METHOD_RAW),
        java.util.List.of()), false);
    // Owner decision of 2026-11-17: a mandatory value the reading could not define does not count
    // as adjusted when the person fills it (from empty or among candidates). Replacing a value
    // the document showed does.
    edit.changed(InvoiceInboxAdjustedPolicy.valueEdit(!same && current != null));
  }

  /**
   * After a vendor selection or creation: a method the user chose or the document printed (even
   * when it could not be matched) stays; one that came from the vendor's history or card or from the
   * default is worked out again for the new vendor. Never marks the document Adjusted.
   */
  static void onVendorChange(InvoiceInboxApply.Edit edit, boolean vendorChanged)
      throws JSONException {
    if (!vendorChanged) {
      return;
    }
    JSONObject header = edit.header();
    String source = header.optString(K_PAYMENT_METHOD_SOURCE, "");
    if (PM_MANUAL.equals(source) || PM_PRINTED.equals(source)
        || header.optBoolean(K_PAYMENT_METHOD_CLEARED, false)
        || textOrNull(header, K_PAYMENT_METHOD_RAW) != null) {
      return;
    }
    String before = header.opt(K_PAYMENT_METHOD) + "|" + header.opt(K_PAYMENT_METHOD_SOURCE);
    write(header, resolve(edit.row, linkedVendorId(header), null, null), false);
    if (!before.equals(header.opt(K_PAYMENT_METHOD) + "|" + header.opt(K_PAYMENT_METHOD_SOURCE))) {
      edit.changed(false);
    }
  }

  /** Whether the document still has no method: the mandatory field is empty. */
  static boolean isMissing(JSONObject header) {
    return idOf(header) == null;
  }

  /**
   * Whether the document needs a method the person has to choose: none is set, or the one set is
   * no longer usable (deactivated, no longer able to pay, outside the client or organization tree)
   * since it was shown. A lookup that cannot be made says usable: the confirmation asks again.
   */
  static boolean needsChoice(JSONObject header, IncomingDocument row) {
    String id = idOf(header);
    if (id == null) {
      return true;
    }
    if (row.getInvoice() != null || row.getClient() == null || row.getOrganization() == null) {
      return false;
    }
    try {
      return PaymentMethodResolver.usable(row.getClient().getId(), row.getOrganization().getId(),
          id) == null;
    } catch (RuntimeException e) {
      return false;
    }
  }

  /**
   * The method of the invoice, checked again against the database inside the confirmation.
   *
   * @throws InvoiceInboxConfirmWork.Stop when none is set or it is no longer usable
   */
  static FIN_PaymentMethod resolveForConfirmation(JSONObject header, IncomingDocument row) {
    String id = idOf(header);
    Method method = id == null || row.getClient() == null || row.getOrganization() == null ? null
        : PaymentMethodResolver.usable(row.getClient().getId(), row.getOrganization().getId(), id);
    if (method == null) {
      throw new InvoiceInboxConfirmWork.Stop(
          InvoiceInboxFailureDetail.of(InvoiceInboxFailureDetail.PAYMENT_METHOD_UNUSABLE));
    }
    return OBDal.getInstance().get(FIN_PaymentMethod.class, method.id());
  }

  /** Whether a vendor created by the confirmation keeps this method on its card. */
  static boolean savesOnNewVendor(JSONObject header) {
    String source = header.optString(K_PAYMENT_METHOD_SOURCE, "");
    return PM_PRINTED.equals(source) || PM_SIMILAR.equals(source) || PM_MANUAL.equals(source);
  }

  private static String idOf(JSONObject header) {
    JSONObject method = header.optJSONObject(K_PAYMENT_METHOD);
    String id = method == null ? "" : method.optString(K_ID, "");
    return id.isBlank() ? null : id;
  }

  private static String textOrNull(JSONObject header, String key) {
    String text = header.isNull(key) ? "" : header.optString(key, "");
    return text.isBlank() ? null : text;
  }

  private static void write(JSONObject header, Resolution resolution, boolean cleared)
      throws JSONException {
    JSONArray candidates = new JSONArray();
    for (Method candidate : resolution.candidates()) {
      candidates.put(json(candidate));
    }
    header.put(K_PAYMENT_METHOD, resolution.method() == null ? JSONObject.NULL
        : json(resolution.method()))
        .put(K_PAYMENT_METHOD_SOURCE, resolution.source() == null ? JSONObject.NULL
            : resolution.source())
        .put(K_PAYMENT_METHOD_RAW, resolution.raw() == null ? JSONObject.NULL : resolution.raw())
        .put(K_PAYMENT_METHOD_CANDIDATES, candidates)
        .put(K_PAYMENT_METHOD_SIMILARITY, resolution.similarity() == null ? JSONObject.NULL
            : resolution.similarity());
    JSONArray suggestions = new JSONArray();
    if (resolution.suggestions() != null) {
      for (PaymentMethodResolver.Suggestion suggestion : resolution.suggestions()) {
        suggestions.put(new JSONObject().put(K_ID, suggestion.id()).put(NAME, suggestion.name())
            .put(SIMILARITY, suggestion.similarity()));
      }
    }
    header.put(K_PAYMENT_METHOD_SUGGESTIONS, suggestions);
    if (cleared) {
      header.put(K_PAYMENT_METHOD_CLEARED, true);
    } else {
      header.remove(K_PAYMENT_METHOD_CLEARED);
    }
  }

  private static JSONObject json(Method method) throws JSONException {
    return new JSONObject().put(K_ID, method.id()).put(NAME, method.name());
  }
}
