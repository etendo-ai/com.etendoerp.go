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

import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_CHECK;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_CURRENCY_ID;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_CURRENCY_SOURCE;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_DESCRIPTION;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_DISCOUNT;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_DOCUMENT_NO;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_EXTRACTED;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_HEADER;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_INDEX;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_INVOICE_DATE;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_LINES;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_MANUAL;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_MATCHED_BY;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_NAME;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_NEW;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_PRODUCT;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_QUANTITY;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_RECEIVER;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_STATE;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_TAX;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_TAX_RATE;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_UNIT_PRICE;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_VENDOR;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.A_MISSING;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_ADDRESS_DRAFT;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_ADDRESS_STATE;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_ID;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.S_LINKED;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.CURRENCY_MANUAL;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.MATCHED_MANUAL;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.S_NEW;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.schemaforge.ocr.InboxAddressDraft;
import com.etendoerp.go.schemaforge.ocr.InboxDocument;
import com.etendoerp.go.schemaforge.ocr.InboxTaxIdKey;
import com.etendoerp.go.schemaforge.ocr.ReceiverTaxIdCheck;

/**
 * What a reprocess of an inbox document keeps of the user's edits (ETP-6361). Pure JSON, no database.
 *
 * <p>A reprocess reads the file again and matches it again, which would throw away what the person
 * changed in the review panel. The edits are found by comparing the stored {@code CURRENT_DATA}
 * ({@code current}) with the {@code baseline}: the document the matcher builds from the PREVIOUS
 * extraction ({@code InboxMatcher.build(previous EXTRACTED_DATA)}), i.e. what the document would be
 * without any edit. Whatever differs is the person's, and is laid over the new result
 * ({@code fresh}). Nothing else is taken from {@code current}: the new reading, matching, notices,
 * duplicates and validation stand.</p>
 *
 * <p><b>What counts as an edit.</b></p>
 * <ul>
 *   <li>Header scalars ({@code documentNo}, {@code invoiceDate}, the global {@code discount}): any
 *       difference with the baseline, including removing the discount.</li>
 *   <li>The vendor: one the person chose ({@code matchedBy = manual}), or one they decided to create
 *       or edited ({@code state = new} carrying the {@code userCreated} marker of the {@code
 *       newVendor} operation, or with another {@code extracted} than the baseline's, in either
 *       structured-address layout: a vendor stored as the single address line, or as the split,
 *       before the flag changed is the matcher's own, not an edit). A
 *       {@code new} state only the matcher produced at the previous reading is NOT an edit: the
 *       vendor may exist in the catalog by now, and the new reading decides. Neither is an
 *       automatic match that merely differs from what the matcher would give today.</li>
 *   <li>The currency, only when the person chose it ({@code currencySource = manual}).</li>
 *   <li>The payment terms group, when the shown term / due date differ from the proposal the
 *       document stored when it was first opened ({@code originalPayment}).</li>
 *   <li>Lines are paired by their stable {@code index}. Per line: {@code description},
 *       {@code quantity}, {@code unitPrice}, {@code taxRate}, {@code discount} when they differ from
 *       the baseline line; the product when the person chose or created it (the {@code userCreated}
 *       marker of {@code newProduct}; a matcher-made {@code new} is not an edit); the tax when the person
 *       chose it. A line the person removed stays removed. A line they added ({@code manual}) is
 *       kept. A line the new reading no longer has is kept only when the person had edited it.</li>
 * </ul>
 *
 * <p>A document addressed to another company (the new reading's receiver does not match) is never
 * merged: the person can only discard it.</p>
 */
final class InvoiceInboxReprocessMerge {

  /** The scalar keys of a line the person can type. */
  private static final String[] LINE_VALUES = { K_DESCRIPTION, K_QUANTITY, K_UNIT_PRICE,
      K_TAX_RATE, K_DISCOUNT };
  /** The header keys of the payment-terms group (ETP-6360), carried together. */
  private static final String[] PAYMENT_KEYS = { InvoiceInboxPaymentTerms.PAYMENT_TERMS,
      InvoiceInboxPaymentTerms.PROPOSED, InvoiceInboxPaymentTerms.DUE,
      InvoiceInboxPaymentTerms.PRINTED_DUE, InvoiceInboxPaymentTerms.MIXED,
      InvoiceInboxPaymentTerms.PRINTED_TERMS, InvoiceInboxPaymentTerms.REQUESTED_DUE,
      InvoiceInboxPaymentTerms.SHIFTED, InvoiceInboxPaymentTerms.PRINTED_UNREACHABLE,
      InvoiceInboxPaymentTerms.REACTIVATE, InvoiceInboxPaymentTerms.PAYMENT_ERROR,
      InvoiceInboxPaymentTerms.ORIGINAL, InvoiceInboxPaymentTerms.NOTICE };

  /**
   * The header keys of the payment method (ETP-6890), carried together when the person chose it or
   * cleared it. The printed text ({@code paymentMethodRaw}) is NOT carried: it belongs to the new
   * reading and is read again from it.
   */
  private static final String[] PAYMENT_METHOD_KEYS = { InboxDocument.K_PAYMENT_METHOD,
      InboxDocument.K_PAYMENT_METHOD_SOURCE, InboxDocument.K_PAYMENT_METHOD_CANDIDATES,
      InboxDocument.K_PAYMENT_METHOD_CLEARED };

  private InvoiceInboxReprocessMerge() {
  }

  /** What the merge carried, so the caller recomputes only what depends on it. */
  static final class Result {
    private final JSONObject document;
    private boolean vendorCarried;
    private boolean dateCarried;
    private boolean docNoCarried;
    private final TreeSet<Integer> rateEditedLines = new TreeSet<>();
    private boolean anyEdit;

    Result(JSONObject document) {
      this.document = document;
    }

    /** The merged document: the new reading with the edits laid over it. */
    JSONObject document() {
      return document;
    }

    /** Whether the person's vendor choice was carried. */
    boolean vendorCarried() {
      return vendorCarried;
    }

    /** Whether the person's invoice date was carried. */
    boolean dateCarried() {
      return dateCarried;
    }

    /** Whether the person's document number was carried. */
    boolean docNoCarried() {
      return docNoCarried;
    }

    /** The indexes of the lines whose typed tax rate was carried (their tax must be resolved again). */
    List<Integer> rateEditedLines() {
      return new ArrayList<>(rateEditedLines);
    }

    /** Whether anything at all was carried. */
    boolean anyEdit() {
      return anyEdit;
    }
  }

  /**
   * Lays the person's edits over the new reading.
   *
   * @param current  the stored {@code CURRENT_DATA}, edits included; may be {@code null}
   * @param baseline what the matcher builds from the previous extraction (no edits); may be
   *                 {@code null}, then no edit can be told
   * @param fresh    the matcher's result for the new extraction
   * @return the merged document (a new object; the arguments are not modified)
   * @throws JSONException when a block cannot be copied
   */
  static Result merge(JSONObject current, JSONObject baseline, JSONObject fresh)
      throws JSONException {
    return merge(current, baseline, null, fresh);
  }

  /**
   * As {@link #merge(JSONObject, JSONObject, JSONObject)}, with the baseline also built in the
   * opposite structured-address layout (single address line vs street / number / building name). A
   * stored new vendor whose {@code extracted} equals either baseline is untouched: it only has the
   * shape the matcher gave it before the flag changed, and the new reading replaces it.
   *
   * @param current           the stored {@code CURRENT_DATA}, edits included; may be {@code null}
   * @param baseline          what the matcher builds from the previous extraction, in today's layout
   * @param otherLayoutBase   the same in the opposite layout; may be {@code null}
   * @param fresh             the matcher's result for the new extraction
   * @return the merged document
   * @throws JSONException when a block cannot be copied
   */
  static Result merge(JSONObject current, JSONObject baseline, JSONObject otherLayoutBase,
      JSONObject fresh) throws JSONException {
    Result out = new Result(new JSONObject(fresh.toString()));
    JSONObject curHeader = current == null ? null : current.optJSONObject(K_HEADER);
    JSONObject baseHeader = baseline == null ? null : baseline.optJSONObject(K_HEADER);
    JSONObject header = out.document.optJSONObject(K_HEADER);
    if (curHeader == null || baseHeader == null || header == null || foreign(header)) {
      return out;
    }
    JSONObject otherHeader = otherLayoutBase == null ? null : otherLayoutBase.optJSONObject(K_HEADER);
    mergeHeader(out, curHeader, baseHeader, otherHeader, header);
    mergeLines(out, current.optJSONArray(K_LINES), baseline.optJSONArray(K_LINES));
    return out;
  }

  private static boolean foreign(JSONObject header) {
    JSONObject receiver = header.optJSONObject(K_RECEIVER);
    return receiver != null && ReceiverTaxIdCheck.Status.MISMATCH.code()
        .equals(receiver.optString(K_CHECK, ""));
  }

  // ── Header ───────────────────────────────────────────────────────────────────────────────────

  private static void mergeHeader(Result out, JSONObject cur, JSONObject base,
      JSONObject otherBase, JSONObject header) throws JSONException {
    if (carryScalar(cur, base, header, K_DOCUMENT_NO)) {
      out.docNoCarried = true;
    }
    if (carryScalar(cur, base, header, K_INVOICE_DATE)) {
      out.dateCarried = true;
    }
    carryScalar(cur, base, header, K_DISCOUNT);
    out.anyEdit = out.docNoCarried || out.dateCarried
        || !same(cur.opt(K_DISCOUNT), base.opt(K_DISCOUNT));
    mergeVendor(out, cur.optJSONObject(K_VENDOR), base.optJSONObject(K_VENDOR),
        otherBase == null ? null : otherBase.optJSONObject(K_VENDOR), header);
    carryCurrency(out, cur, header);
    carryPaymentMethod(out, cur, header);
    if (paymentEdited(cur)) {
      for (String key : PAYMENT_KEYS) {
        if (cur.has(key)) {
          header.put(key, cur.get(key));
        } else {
          header.remove(key);
        }
      }
      out.anyEdit = true;
    }
  }

  private static void carryCurrency(Result out, JSONObject cur, JSONObject header)
      throws JSONException {
    if (CURRENCY_MANUAL.equals(cur.optString(K_CURRENCY_SOURCE, "")) && cur.has(K_CURRENCY_ID)) {
      header.put(K_CURRENCY_ID, cur.get(K_CURRENCY_ID)).put(K_CURRENCY_SOURCE, CURRENCY_MANUAL);
      out.anyEdit = true;
    }
  }

  /**
   * The payment method the person chose or cleared (ETP-6890), independent of the payment terms
   * group.
   */
  private static void carryPaymentMethod(Result out, JSONObject cur, JSONObject header)
      throws JSONException {
    boolean edited = InboxDocument.PM_MANUAL.equals(
        cur.optString(InboxDocument.K_PAYMENT_METHOD_SOURCE, ""))
        || cur.optBoolean(InboxDocument.K_PAYMENT_METHOD_CLEARED, false);
    if (!edited || !cur.has(InboxDocument.K_PAYMENT_METHOD)) {
      return;
    }
    for (String key : PAYMENT_METHOD_KEYS) {
      if (cur.has(key)) {
        header.put(key, cur.get(key));
      }
    }
    out.anyEdit = true;
  }

  /**
   * Copies {@code key} from the edited header when it differs from the baseline's.
   *
   * @return whether it was carried
   */
  private static boolean carryScalar(JSONObject cur, JSONObject base, JSONObject header, String key)
      throws JSONException {
    if (same(cur.opt(key), base.opt(key))) {
      return false;
    }
    if (cur.has(key)) {
      header.put(key, cur.get(key));
    } else {
      header.remove(key);
    }
    return true;
  }

  /**
   * The person's vendor: chosen by them, or created / edited by them. A chosen one keeps the new
   * reading's {@code extracted}; a created one keeps the person's own.
   */
  private static void mergeVendor(Result out, JSONObject cur, JSONObject base,
      JSONObject otherBase, JSONObject header) throws JSONException {
    if (cur == null) {
      return;
    }
    boolean chosen = MATCHED_MANUAL.equals(cur.optString(K_MATCHED_BY, ""));
    boolean created = S_NEW.equals(cur.optString(K_STATE, "")) && (base == null
        || cur.optBoolean(InvoiceInboxApplyResolution.USER_CREATED, false)
        || (!sameExtracted(cur.opt(K_EXTRACTED), base.opt(K_EXTRACTED))
            && (otherBase == null
                || !sameExtracted(cur.opt(K_EXTRACTED), otherBase.opt(K_EXTRACTED)))));
    if (!chosen && !created) {
      carryEditedDraft(out, cur, header.optJSONObject(K_VENDOR));
      return;
    }
    JSONObject carried = new JSONObject(cur.toString());
    JSONObject freshVendor = header.optJSONObject(K_VENDOR);
    if (chosen && freshVendor != null && freshVendor.optJSONObject(K_EXTRACTED) != null) {
      carried.put(K_EXTRACTED, freshVendor.get(K_EXTRACTED));
    }
    if (carried.has(K_ADDRESS_DRAFT) && !draftEdited(cur)) {
      // ETP-6843 CP-01: an untouched draft belongs to the previous reading; the new one derives its own
      carried.remove(K_ADDRESS_DRAFT);
    }
    header.put(K_VENDOR, carried);
    out.vendorCarried = true;
    out.anyEdit = true;
  }

  /**
   * Two {@code vendor.extracted} blocks compared for an edit, without the tax id key when the stored
   * one has none: a document stored before the key existed is not an edited one because the baseline,
   * built now, carries the seeded key (ETP-6843). A key the person changed comes with the
   * {@code userCreated} marker of {@code newVendor}, which is an edit by itself.
   */
  private static boolean sameExtracted(Object current, Object baseline) throws JSONException {
    if (current instanceof JSONObject && baseline instanceof JSONObject
        && !((JSONObject) current).has(InboxTaxIdKey.KEY)) {
      JSONObject trimmed = new JSONObject(baseline.toString());
      trimmed.remove(InboxTaxIdKey.KEY);
      return same(current, trimmed);
    }
    return same(current, baseline);
  }

  /**
   * ETP-6843 CP-01: the matcher's own vendor replaces the stored one, but the address draft the person
   * EDITED for a linked vendor ({@code linkedVendorAddress}) is theirs and is laid over the new
   * reading's vendor, when that is linked to the same vendor and still has no bill-to address; an
   * untouched draft is not carried, the new reading derives its own ({@code InboxAddressDraft}).
   */
  private static void carryEditedDraft(Result out, JSONObject cur, JSONObject fresh)
      throws JSONException {
    if (fresh == null || !S_LINKED.equals(cur.optString(K_STATE, "")) || !draftEdited(cur)
        || !S_LINKED.equals(fresh.optString(K_STATE, ""))
        || !cur.optString(K_ID, "").equals(fresh.optString(K_ID, ""))
        || !A_MISSING.equals(fresh.optString(K_ADDRESS_STATE, ""))) {
      return;
    }
    fresh.put(K_ADDRESS_DRAFT, new JSONObject(cur.getJSONObject(K_ADDRESS_DRAFT).toString()));
    out.anyEdit = true;
  }

  /**
   * Whether the stored {@code addressDraft} of a vendor is not what the matcher derives from the
   * vendor's stored extraction, in either structured-address layout (the flag may have changed since):
   * the person edited it. No draft is no edit; a draft with no extraction to derive from is kept.
   */
  static boolean draftEdited(JSONObject vendor) throws JSONException {
    JSONObject draft = vendor.optJSONObject(K_ADDRESS_DRAFT);
    if (draft == null) {
      return false;
    }
    JSONObject extracted = vendor.optJSONObject(K_EXTRACTED);
    return extracted == null || !(same(draft, InboxAddressDraft.from(extracted, true))
        || same(draft, InboxAddressDraft.from(extracted, false)));
  }

  /** Whether the shown payment term / due date are not the proposal the document stored first. */
  private static boolean paymentEdited(JSONObject cur) throws JSONException {
    JSONObject original = cur.optJSONObject(InvoiceInboxPaymentTerms.ORIGINAL);
    if (!cur.has(InvoiceInboxPaymentTerms.PAYMENT_TERMS) || original == null) {
      return false;
    }
    return !same(cur.opt(InvoiceInboxPaymentTerms.PAYMENT_TERMS),
        original.opt(InvoiceInboxPaymentTerms.PAYMENT_TERMS))
        || !same(cur.opt(InvoiceInboxPaymentTerms.PROPOSED),
            original.opt(InvoiceInboxPaymentTerms.PROPOSED))
        || !same(cur.opt(InvoiceInboxPaymentTerms.DUE),
            original.opt(InvoiceInboxPaymentTerms.DUE));
  }

  // ── Lines ────────────────────────────────────────────────────────────────────────────────────

  private static void mergeLines(Result out, JSONArray current, JSONArray baseline)
      throws JSONException {
    Map<Integer, JSONObject> cur = byIndex(current, false);
    Map<Integer, JSONObject> base = byIndex(baseline, false);
    JSONArray freshLines = out.document.optJSONArray(K_LINES);
    JSONArray merged = new JSONArray();
    List<Integer> used = new ArrayList<>();
    for (int i = 0; freshLines != null && i < freshLines.length(); i++) {
      JSONObject line = freshLines.optJSONObject(i);
      int index = line == null ? -1 : line.optInt(K_INDEX, i);
      boolean removed = base.containsKey(index) && !cur.containsKey(index);
      if (removed) {
        out.anyEdit = true;
        continue;
      }
      if (line != null && cur.containsKey(index)) {
        mergeLine(out, line, cur.get(index), base.get(index), index);
      }
      merged.put(line);
      used.add(index);
    }
    appendKeptLines(out, merged, current, cur, base, used);
    out.document.put(K_LINES, merged);
  }

  /** Lines of the edited document the new reading has no counterpart for: added by hand, or edited. */
  private static void appendKeptLines(Result out, JSONArray merged, JSONArray current,
      Map<Integer, JSONObject> cur, Map<Integer, JSONObject> base, List<Integer> used)
      throws JSONException {
    int next = used.stream().mapToInt(Integer::intValue).max().orElse(-1) + 1;
    for (int i = 0; current != null && i < current.length(); i++) {
      JSONObject line = current.optJSONObject(i);
      if (line == null) {
        continue;
      }
      boolean manual = line.optBoolean(K_MANUAL, false);
      int index = line.optInt(K_INDEX, -1);
      boolean paired = !manual && used.contains(index);
      boolean editedOrphan = !manual && !paired && cur.containsKey(index)
          && base.containsKey(index) && lineEdited(line, base.get(index));
      if (manual || editedOrphan) {
        JSONObject kept = new JSONObject(line.toString());
        kept.put(K_INDEX, next++);
        merged.put(kept);
        out.anyEdit = true;
      }
    }
  }

  private static void mergeLine(Result out, JSONObject line, JSONObject cur, JSONObject base,
      int index) throws JSONException {
    JSONObject reference = base == null ? new JSONObject() : base;
    boolean taxChosen = isChosen(cur.optJSONObject(K_TAX));
    for (String key : LINE_VALUES) {
      boolean skipRate = K_TAX_RATE.equals(key) && taxChosen;
      if (skipRate || same(cur.opt(key), reference.opt(key))) {
        continue;
      }
      if (cur.has(key)) {
        line.put(key, cur.get(key));
      } else {
        line.remove(key);
      }
      out.anyEdit = true;
      if (K_TAX_RATE.equals(key)) {
        out.rateEditedLines.add(index);
      }
    }
    if (productEdited(cur, reference)) {
      line.put(K_PRODUCT, new JSONObject(cur.getJSONObject(K_PRODUCT).toString()));
      out.anyEdit = true;
    }
    if (taxChosen) {
      line.put(K_TAX, new JSONObject(cur.getJSONObject(K_TAX).toString()));
      line.put(K_TAX_RATE, cur.opt(K_TAX_RATE));
      out.anyEdit = true;
    }
  }

  private static boolean lineEdited(JSONObject cur, JSONObject base) {
    for (String key : LINE_VALUES) {
      if (!same(cur.opt(key), base.opt(key))) {
        return true;
      }
    }
    return productEdited(cur, base) || isChosen(cur.optJSONObject(K_TAX));
  }

  /** The product the person chose, or the one they decided to create / edited. */
  private static boolean productEdited(JSONObject cur, JSONObject base) {
    JSONObject product = cur.optJSONObject(K_PRODUCT);
    if (product == null) {
      return false;
    }
    if (MATCHED_MANUAL.equals(product.optString(K_MATCHED_BY, ""))) {
      return true;
    }
    JSONObject baseProduct = base.optJSONObject(K_PRODUCT);
    // A "new" state only the matcher produced is NOT an edit: the product may exist by now. The
    // person's one carries the userCreated marker, or a draft with a name (the matcher's draft never has).
    JSONObject draft = product.optJSONObject(K_NEW);
    return S_NEW.equals(product.optString(K_STATE, "")) && (baseProduct == null
        || product.optBoolean(InvoiceInboxApplyResolution.USER_CREATED, false)
        || (draft != null && draft.has(K_NAME)));
  }

  private static boolean isChosen(JSONObject tax) {
    return tax != null && MATCHED_MANUAL.equals(tax.optString(K_MATCHED_BY, ""));
  }

  /** The lines by stable index; lines added by hand are left out unless {@code withManual}. */
  private static Map<Integer, JSONObject> byIndex(JSONArray lines, boolean withManual) {
    Map<Integer, JSONObject> map = new LinkedHashMap<>();
    for (int i = 0; lines != null && i < lines.length(); i++) {
      JSONObject line = lines.optJSONObject(i);
      if (line != null && (withManual || !line.optBoolean(K_MANUAL, false))) {
        map.put(line.optInt(K_INDEX, i), line);
      }
    }
    return map;
  }

  // ── Comparison ───────────────────────────────────────────────────────────────────────────────

  /** Deep equality of two JSON values: numbers by value, {@code null} and absent alike, any key order. */
  static boolean same(Object a, Object b) {
    Object x = JSONObject.NULL.equals(a) ? null : a;
    Object y = JSONObject.NULL.equals(b) ? null : b;
    if (x == null || y == null) {
      return x == y;
    }
    if (x instanceof Number && y instanceof Number) {
      return new BigDecimal(x.toString()).compareTo(new BigDecimal(y.toString())) == 0;
    }
    if (x instanceof JSONObject && y instanceof JSONObject) {
      return sameObjects((JSONObject) x, (JSONObject) y);
    }
    if (x instanceof JSONArray && y instanceof JSONArray) {
      return sameArrays((JSONArray) x, (JSONArray) y);
    }
    return x.equals(y);
  }

  /** Two arrays are the same when they have the same length and the same values in the same order. */
  private static boolean sameArrays(JSONArray left, JSONArray right) {
    if (left.length() != right.length()) {
      return false;
    }
    for (int i = 0; i < left.length(); i++) {
      if (!same(left.opt(i), right.opt(i))) {
        return false;
      }
    }
    return true;
  }

  private static boolean sameObjects(JSONObject left, JSONObject right) {
    TreeSet<String> keys = new TreeSet<>();
    for (Iterator<?> it = left.keys(); it.hasNext();) {
      keys.add((String) it.next());
    }
    for (Iterator<?> it = right.keys(); it.hasNext();) {
      keys.add((String) it.next());
    }
    for (String key : keys) {
      if (!same(left.opt(key), right.opt(key))) {
        return false;
      }
    }
    return true;
  }
}
