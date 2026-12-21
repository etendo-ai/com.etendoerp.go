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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * What a reprocess keeps of the user's edits: the stored document is compared with the baseline
 * (what the matcher builds from the previous reading), and only the differences are laid over the
 * new reading. Pure JSON: no database.
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxReprocessMerge
 */
class InvoiceInboxReprocessMergeTest {

  // ---------------------------------------------------------------- fixtures

  private static JSONObject vendor(String state, String id, String matchedBy, String name)
      throws JSONException {
    JSONObject vendor = new JSONObject().put("state", state)
        .put("extracted", new JSONObject().put("name", name).put("taxId", "B1"));
    if (id != null) {
      vendor.put("id", id);
    }
    if (matchedBy != null) {
      vendor.put("matchedBy", matchedBy);
    }
    return vendor;
  }

  private static JSONObject line(int index, String description, double quantity, double price,
      double rate) throws JSONException {
    return new JSONObject().put("index", index).put("description", description)
        .put("quantity", quantity).put("unitPrice", price).put("taxRate", rate)
        .put("product", new JSONObject().put("state", "linked").put("id", "P" + index)
            .put("matchedBy", "suggested"))
        .put("tax", new JSONObject().put("state", "resolved").put("id", "T" + (int) rate));
  }

  /** A document as the matcher builds it: vendor, number, date, two lines. */
  private static JSONObject document(String documentNo, String date, JSONObject vendor)
      throws JSONException {
    return new JSONObject().put("version", 1)
        .put("header", new JSONObject().put("vendor", vendor).put("documentNo", documentNo)
            .put("invoiceDate", date).put("totalAmount", 100)
            .put("receiver", new JSONObject().put("check", "match")))
        .put("lines", new JSONArray().put(line(0, "Widget", 2, 50, 21))
            .put(line(1, "Gadget", 1, 10, 10)))
        .put("notices", new JSONArray());
  }

  private static JSONObject baseline() throws JSONException {
    return document("F-1", "2026-10-30", vendor("linked", "V1", "taxId", "Acme"));
  }

  /** What the new reading gives: another number and one more cent in a price. */
  private static JSONObject fresh() throws JSONException {
    JSONObject fresh = document("F-2", "2026-10-31", vendor("linked", "V2", "taxId", "Acme"));
    fresh.getJSONArray("lines").getJSONObject(0).put("unitPrice", 51);
    return fresh;
  }

  private static JSONObject header(InvoiceInboxReprocessMerge.Result result) throws JSONException {
    return result.document().getJSONObject("header");
  }

  private static JSONObject lineOf(InvoiceInboxReprocessMerge.Result result, int position)
      throws JSONException {
    return result.document().getJSONArray("lines").getJSONObject(position);
  }

  private static InvoiceInboxReprocessMerge.Result merge(JSONObject current) throws Exception {
    return InvoiceInboxReprocessMerge.merge(current, baseline(), fresh());
  }

  // ---------------------------------------------------------------- nothing edited

  @Test
  @DisplayName("a document nobody edited takes the new reading entirely")
  void anUneditedDocumentIsTheNewReading() throws Exception {
    InvoiceInboxReprocessMerge.Result result = merge(baseline());

    assertEquals(fresh().toString(), result.document().toString());
    assertFalse(result.anyEdit());
    assertFalse(result.vendorCarried());
    assertTrue(result.rateEditedLines().isEmpty());
  }

  @Test
  @DisplayName("without a stored document, or with a previous reading that cannot be rebuilt, there is nothing to carry")
  void noCurrentOrUnrebuildableBaseline() throws Exception {
    assertEquals(fresh().toString(),
        InvoiceInboxReprocessMerge.merge(null, baseline(), fresh()).document().toString());
    // A null baseline means the previous reading exists but could not be rebuilt: no edit can be told.
    assertEquals(fresh().toString(),
        InvoiceInboxReprocessMerge.merge(baseline(), null, fresh()).document().toString());
    assertFalse(InvoiceInboxReprocessMerge.merge(null, null, fresh()).anyEdit());
  }

  @Test
  @DisplayName("a document that never had a reading (the empty skeleton as baseline) keeps everything typed by hand")
  void handTypedDataOnTheSkeletonIsKept() throws Exception {
    JSONObject skeleton = InvoiceInboxReview.skeleton();
    JSONObject current = InvoiceInboxReview.skeleton();
    JSONObject typed = current.getJSONObject("header");
    typed.put("documentNo", "MINE-9").put("invoiceDate", "2026-11-02").put("discount", 7.5)
        .put("vendor", vendor("linked", "V9", "manual", "Mine"));
    current.getJSONArray("lines").put(line(0, "Typed line", 3, 20, 21).put("manual", true));

    InvoiceInboxReprocessMerge.Result result = InvoiceInboxReprocessMerge.merge(current, skeleton,
        fresh());

    assertEquals("MINE-9", header(result).getString("documentNo"));
    assertEquals("2026-11-02", header(result).getString("invoiceDate"));
    assertEquals(7.5, header(result).getDouble("discount"), 0.0001);
    assertEquals("V9", header(result).getJSONObject("vendor").getString("id"));
    assertTrue(result.docNoCarried());
    assertTrue(result.dateCarried());
    assertTrue(result.vendorCarried());
    assertTrue(result.anyEdit());
    JSONArray lines = result.document().getJSONArray("lines");
    assertEquals(3, lines.length(), "the two lines of the new reading plus the one typed by hand");
    assertEquals("Typed line", lines.getJSONObject(2).getString("description"));
  }

  @Test
  @DisplayName("an untouched skeleton takes the new reading entirely")
  void anUntouchedSkeletonIsTheNewReading() throws Exception {
    InvoiceInboxReprocessMerge.Result result = InvoiceInboxReprocessMerge.merge(
        InvoiceInboxReview.skeleton(), InvoiceInboxReview.skeleton(), fresh());

    assertEquals(fresh().toString(), result.document().toString());
    assertFalse(result.anyEdit());
  }

  @Test
  @DisplayName("the arguments are not modified")
  void argumentsAreNotModified() throws Exception {
    JSONObject current = baseline();
    current.getJSONObject("header").put("documentNo", "EDITED");
    String before = current.toString();
    JSONObject fresh = fresh();
    String freshBefore = fresh.toString();

    InvoiceInboxReprocessMerge.merge(current, baseline(), fresh);

    assertEquals(before, current.toString());
    assertEquals(freshBefore, fresh.toString());
  }

  // ---------------------------------------------------------------- header scalars

  @Test
  @DisplayName("an edited document number and date are carried, an untouched one is not")
  void editedHeaderScalarsAreCarried() throws Exception {
    JSONObject current = baseline();
    current.getJSONObject("header").put("documentNo", "MINE-9");

    InvoiceInboxReprocessMerge.Result result = merge(current);

    assertEquals("MINE-9", header(result).getString("documentNo"));
    assertEquals("2026-10-31", header(result).getString("invoiceDate"), "the date was not edited");
    assertTrue(result.docNoCarried());
    assertFalse(result.dateCarried());
    assertTrue(result.anyEdit());

    JSONObject dated = baseline();
    dated.getJSONObject("header").put("invoiceDate", "2026-01-02");
    InvoiceInboxReprocessMerge.Result byDate = merge(dated);
    assertEquals("2026-01-02", header(byDate).getString("invoiceDate"));
    assertTrue(byDate.dateCarried());
    assertEquals("F-2", header(byDate).getString("documentNo"));
  }

  @Test
  @DisplayName("a global discount typed by the user is carried, and so is removing the printed one")
  void theGlobalDiscountIsCarried() throws Exception {
    JSONObject baseline = baseline();
    baseline.getJSONObject("header").put("discount", 5);
    JSONObject fresh = fresh();
    fresh.getJSONObject("header").put("discount", 5);

    JSONObject typed = new JSONObject(baseline.toString());
    typed.getJSONObject("header").put("discount", 12.5);
    assertEquals(12.5, InvoiceInboxReprocessMerge.merge(typed, baseline, fresh).document()
        .getJSONObject("header").getDouble("discount"), 0.0);

    JSONObject removed = new JSONObject(baseline.toString());
    removed.getJSONObject("header").remove("discount");
    InvoiceInboxReprocessMerge.Result result = InvoiceInboxReprocessMerge.merge(removed, baseline,
        fresh);
    assertFalse(result.document().getJSONObject("header").has("discount"));
    assertTrue(result.anyEdit());
  }

  @Test
  @DisplayName("numbers compare by value: 21 and 21.0 are the same, so no edit")
  void numbersCompareByValue() throws Exception {
    JSONObject current = baseline();
    current.getJSONArray("lines").getJSONObject(0).put("quantity", 2.0).put("taxRate", 21.00);

    assertFalse(merge(current).anyEdit());
    assertTrue(InvoiceInboxReprocessMerge.same(2, 2.0));
    assertTrue(InvoiceInboxReprocessMerge.same(JSONObject.NULL, null));
    assertFalse(InvoiceInboxReprocessMerge.same("a", null));
  }

  // ---------------------------------------------------------------- vendor and currency

  @Test
  @DisplayName("a vendor the user chose is carried; the new reading's own match is not overridden by an automatic one")
  void aChosenVendorIsCarried() throws Exception {
    JSONObject current = baseline();
    current.getJSONObject("header").put("vendor", vendor("linked", "V9", "manual", "Acme"));

    InvoiceInboxReprocessMerge.Result result = merge(current);

    assertEquals("V9", header(result).getJSONObject("vendor").getString("id"));
    assertTrue(result.vendorCarried());

    JSONObject automatic = baseline();
    automatic.getJSONObject("header").put("vendor", vendor("linked", "V7", "taxId", "Acme"));
    InvoiceInboxReprocessMerge.Result other = merge(automatic);
    assertEquals("V2", header(other).getJSONObject("vendor").getString("id"));
    assertFalse(other.vendorCarried());
  }

  @Test
  @DisplayName("a vendor the user decided to create is carried with the user's data")
  void aVendorToCreateIsCarried() throws Exception {
    JSONObject current = baseline();
    JSONObject created = vendor("new", null, null, "My Vendor S.L.");
    current.getJSONObject("header").put("vendor", created);

    InvoiceInboxReprocessMerge.Result result = merge(current);

    JSONObject vendor = header(result).getJSONObject("vendor");
    assertEquals("new", vendor.getString("state"));
    assertEquals("My Vendor S.L.", vendor.getJSONObject("extracted").getString("name"));
    assertTrue(result.vendorCarried());
  }

  @Test
  @DisplayName("a vendor the matcher left as new at the previous reading is re-matched when it exists by now")
  void aStaleMatcherNewVendorTakesTheNewMatch() throws Exception {
    // The baseline is built with today's catalog (the vendor exists: linked); the stored document was
    // built when it did not (new, no marker, same extracted block).
    JSONObject current = baseline();
    JSONObject stale = vendor("new", null, null, "Acme");
    stale.put("candidates", new JSONArray());
    current.getJSONObject("header").put("vendor", stale);

    InvoiceInboxReprocessMerge.Result result = merge(current);

    JSONObject vendor = header(result).getJSONObject("vendor");
    assertEquals("linked", vendor.getString("state"));
    assertEquals("V2", vendor.getString("id"));
    assertFalse(result.vendorCarried());
    assertFalse(result.anyEdit());
  }

  @Test
  @DisplayName("a new vendor the user asked for (marker) is kept even with the extracted block untouched")
  void aMarkedNewVendorIsKept() throws Exception {
    JSONObject current = baseline();
    current.getJSONObject("header").put("vendor",
        vendor("new", null, null, "Acme").put(InvoiceInboxApplyResolution.USER_CREATED, true));

    InvoiceInboxReprocessMerge.Result result = merge(current);

    assertEquals("new", header(result).getJSONObject("vendor").getString("state"));
    assertTrue(result.vendorCarried());
  }

  @Test
  @DisplayName("an automatic link that no longer matches is the new reading's to decide")
  void aStaleAutomaticLinkIsNotCarried() throws Exception {
    JSONObject current = baseline();
    JSONObject fresh = fresh();
    fresh.getJSONObject("header").put("vendor", vendor("new", null, null, "Acme"));

    InvoiceInboxReprocessMerge.Result result = InvoiceInboxReprocessMerge.merge(current,
        baseline(), fresh);

    assertEquals("new", header(result).getJSONObject("vendor").getString("state"));
    assertFalse(result.vendorCarried());
  }

  @Test
  @DisplayName("a product the matcher left as new is re-matched; one the user asked for is kept")
  void productNewStates() throws Exception {
    JSONObject current = baseline();
    current.getJSONArray("lines").getJSONObject(0).put("product",
        new JSONObject().put("state", "new").put("id", JSONObject.NULL));
    InvoiceInboxReprocessMerge.Result stale = merge(current);
    assertEquals("linked", lineOf(stale, 0).getJSONObject("product").getString("state"));

    current.getJSONArray("lines").getJSONObject(0).put("product",
        new JSONObject().put("state", "new").put("id", JSONObject.NULL)
            .put("new", new JSONObject().put("name", "Mine"))
            .put(InvoiceInboxApplyResolution.USER_CREATED, true));
    InvoiceInboxReprocessMerge.Result kept = merge(current);
    assertEquals("new", lineOf(kept, 0).getJSONObject("product").getString("state"));
    assertTrue(kept.anyEdit());
  }

  @Test
  @DisplayName("a chosen vendor keeps the new reading's extracted block")
  void aChosenVendorTakesTheNewExtractedBlock() throws Exception {
    JSONObject current = baseline();
    current.getJSONObject("header").put("vendor", vendor("linked", "V9", "manual", "OLD NAME"));
    JSONObject fresh = fresh();
    fresh.getJSONObject("header").getJSONObject("vendor").getJSONObject("extracted")
        .put("name", "NEW NAME");

    JSONObject vendor = InvoiceInboxReprocessMerge.merge(current, baseline(), fresh).document()
        .getJSONObject("header").getJSONObject("vendor");

    assertEquals("V9", vendor.getString("id"));
    assertEquals("NEW NAME", vendor.getJSONObject("extracted").getString("name"));
  }

  @Test
  @DisplayName("a currency the user chose is carried; a printed or default one is the new reading's")
  void aChosenCurrencyIsCarried() throws Exception {
    JSONObject current = baseline();
    current.getJSONObject("header").put("currencyId", "USD").put("currencySource", "manual");
    JSONObject fresh = fresh();
    fresh.getJSONObject("header").put("currencyId", "EUR").put("currencySource", "printed");

    JSONObject carried = InvoiceInboxReprocessMerge.merge(current, baseline(), fresh).document()
        .getJSONObject("header");
    assertEquals("USD", carried.getString("currencyId"));
    assertEquals("manual", carried.getString("currencySource"));

    JSONObject printed = baseline();
    printed.getJSONObject("header").put("currencyId", "GBP").put("currencySource", "printed");
    assertEquals("EUR", InvoiceInboxReprocessMerge.merge(printed, baseline(), fresh).document()
        .getJSONObject("header").getString("currencyId"));
  }

  @Test
  @DisplayName("the payment terms the user changed are carried as a group")
  void changedPaymentTermsAreCarried() throws Exception {
    JSONObject current = baseline();
    current.getJSONObject("header").put("paymentTerms", "NET60").put("dueDate", "2026-12-30")
        .put("originalPayment", new JSONObject().put("paymentTerms", "NET30")
            .put("dueDate", "2026-11-29"));
    JSONObject fresh = fresh();
    fresh.getJSONObject("header").put("paymentTerms", "NET30").put("dueDate", "2026-11-30");

    JSONObject header = InvoiceInboxReprocessMerge.merge(current, baseline(), fresh).document()
        .getJSONObject("header");

    assertEquals("NET60", header.getString("paymentTerms"));
    assertEquals("2026-12-30", header.getString("dueDate"));
  }

  @Test
  @DisplayName("payment terms equal to the stored proposal are not an edit")
  void unchangedPaymentTermsAreNotCarried() throws Exception {
    JSONObject current = baseline();
    current.getJSONObject("header").put("paymentTerms", "NET30").put("dueDate", "2026-11-29")
        .put("originalPayment", new JSONObject().put("paymentTerms", "NET30")
            .put("dueDate", "2026-11-29"));
    JSONObject fresh = fresh();
    fresh.getJSONObject("header").put("paymentTerms", "NET45").put("dueDate", "2026-12-14");

    assertEquals("NET45", InvoiceInboxReprocessMerge.merge(current, baseline(), fresh).document()
        .getJSONObject("header").getString("paymentTerms"));
  }

  // ---------------------------------------------------------------- lines

  @Test
  @DisplayName("an edited line value is carried onto the same line of the new reading; the others are the new reading's")
  void editedLineValuesAreCarried() throws Exception {
    JSONObject current = baseline();
    current.getJSONArray("lines").getJSONObject(0).put("description", "My widget")
        .put("quantity", 5);

    InvoiceInboxReprocessMerge.Result result = merge(current);

    assertEquals("My widget", lineOf(result, 0).getString("description"));
    assertEquals(5, lineOf(result, 0).getDouble("quantity"), 0.0);
    assertEquals(51, lineOf(result, 0).getDouble("unitPrice"), 0.0, "the price was not edited");
    assertEquals("Gadget", lineOf(result, 1).getString("description"));
    assertTrue(result.anyEdit());
    assertTrue(result.rateEditedLines().isEmpty());
  }

  @Test
  @DisplayName("an edited tax rate is carried and the line is reported so its tax is resolved again")
  void anEditedRateIsReported() throws Exception {
    JSONObject current = baseline();
    current.getJSONArray("lines").getJSONObject(1).put("taxRate", 4);

    InvoiceInboxReprocessMerge.Result result = merge(current);

    assertEquals(4, lineOf(result, 1).getDouble("taxRate"), 0.0);
    assertEquals(List.of(1), result.rateEditedLines());
  }

  @Test
  @DisplayName("a tax the user chose is carried with its rate and is not re-resolved")
  void aChosenTaxIsCarried() throws Exception {
    JSONObject current = baseline();
    current.getJSONArray("lines").getJSONObject(0).put("taxRate", 4).put("tax",
        new JSONObject().put("state", "resolved").put("id", "T4").put("matchedBy", "manual"));

    InvoiceInboxReprocessMerge.Result result = merge(current);

    assertEquals("T4", lineOf(result, 0).getJSONObject("tax").getString("id"));
    assertEquals(4, lineOf(result, 0).getDouble("taxRate"), 0.0);
    assertTrue(result.rateEditedLines().isEmpty());
  }

  @Test
  @DisplayName("a product the user chose or decided to create is carried")
  void aChosenProductIsCarried() throws Exception {
    JSONObject current = baseline();
    current.getJSONArray("lines").getJSONObject(0).put("product",
        new JSONObject().put("state", "linked").put("id", "PX").put("matchedBy", "manual"));
    current.getJSONArray("lines").getJSONObject(1).put("product",
        new JSONObject().put("state", "new").put("new", new JSONObject().put("name", "Mine")));

    InvoiceInboxReprocessMerge.Result result = merge(current);

    assertEquals("PX", lineOf(result, 0).getJSONObject("product").getString("id"));
    assertEquals("new", lineOf(result, 1).getJSONObject("product").getString("state"));
    assertEquals("Mine", lineOf(result, 1).getJSONObject("product").getJSONObject("new")
        .getString("name"));
  }

  private static JSONObject similarHistory(String id) throws JSONException {
    return new JSONObject().put("state", "linked").put("id", id).put("matchedBy", "history")
        .put("historyMatch", "similar");
  }

  @Test
  @DisplayName("ETP-6364: an automatic near-history product nobody edited takes the new reading's product whole; no stale historyMatch leaks, a new one is carried intact")
  void anAutomaticSimilarHistoryProductFollowsTheNewReading() throws Exception {
    JSONObject current = baseline();
    current.getJSONArray("lines").getJSONObject(0).put("product", similarHistory("OLD0"));
    current.getJSONArray("lines").getJSONObject(1).put("product", similarHistory("OLD1"));
    JSONObject fresh = fresh();
    fresh.getJSONArray("lines").getJSONObject(1).put("product", similarHistory("NEW1"));

    InvoiceInboxReprocessMerge.Result result = InvoiceInboxReprocessMerge.merge(current,
        baseline(), fresh);

    JSONObject identical = lineOf(result, 0).getJSONObject("product");
    assertEquals("P0", identical.getString("id"));
    assertFalse(identical.has("historyMatch"));
    JSONObject near = lineOf(result, 1).getJSONObject("product");
    assertEquals(similarHistory("NEW1").toString(), near.toString());
    assertFalse(result.anyEdit());
  }

  @Test
  @DisplayName("ETP-6364: a manual product is carried exactly as stored (extra keys and all), and a near-history one the user did not touch is not an edit")
  void aManualProductIsCarriedUntouched() throws Exception {
    JSONObject manual = new JSONObject().put("state", "linked").put("id", "PX")
        .put("name", "Mine").put("matchedBy", "manual")
        .put("candidates", new JSONArray().put(new JSONObject().put("id", "P3")));
    JSONObject current = baseline();
    current.getJSONArray("lines").getJSONObject(0).put("product", new JSONObject(manual.toString()));
    current.getJSONArray("lines").getJSONObject(1).put("product", similarHistory("OLD1"));

    InvoiceInboxReprocessMerge.Result result = merge(current);

    assertEquals(manual.toString(), lineOf(result, 0).getJSONObject("product").toString());
    assertFalse(lineOf(result, 1).getJSONObject("product").has("historyMatch"));
    assertTrue(result.anyEdit());
  }

  @Test
  @DisplayName("a line the user removed stays removed")
  void aRemovedLineStaysRemoved() throws Exception {
    JSONObject current = baseline();
    JSONArray lines = new JSONArray().put(current.getJSONArray("lines").getJSONObject(1));
    current.put("lines", lines);

    InvoiceInboxReprocessMerge.Result result = merge(current);

    assertEquals(1, result.document().getJSONArray("lines").length());
    assertEquals("Gadget", lineOf(result, 0).getString("description"));
    assertTrue(result.anyEdit());
  }

  @Test
  @DisplayName("a line the user added by hand is kept after the lines of the new reading")
  void aManualLineIsKept() throws Exception {
    JSONObject current = baseline();
    current.getJSONArray("lines").put(new JSONObject().put("index", 7).put("manual", true)
        .put("description", "Freight").put("quantity", 1).put("unitPrice", 12));

    InvoiceInboxReprocessMerge.Result result = merge(current);

    JSONArray lines = result.document().getJSONArray("lines");
    assertEquals(3, lines.length());
    assertEquals("Freight", lines.getJSONObject(2).getString("description"));
    assertTrue(lines.getJSONObject(2).getBoolean("manual"));
    assertEquals(2, lines.getJSONObject(2).getInt("index"), "renumbered after the new reading's lines");
  }

  @Test
  @DisplayName("a line the new reading no longer has is kept only when the user had edited it")
  void anEditedLineTheNewReadingLostIsKept() throws Exception {
    JSONObject current = baseline();
    current.getJSONArray("lines").getJSONObject(1).put("description", "Edited gadget");
    JSONObject fresh = fresh();
    fresh.put("lines", new JSONArray().put(fresh.getJSONArray("lines").getJSONObject(0)));

    JSONArray lines = InvoiceInboxReprocessMerge.merge(current, baseline(), fresh).document()
        .getJSONArray("lines");

    assertEquals(2, lines.length());
    assertEquals("Edited gadget", lines.getJSONObject(1).getString("description"));

    JSONObject untouched = baseline();
    assertEquals(1, InvoiceInboxReprocessMerge.merge(untouched, baseline(), fresh).document()
        .getJSONArray("lines").length(), "an unedited line the new reading lost is dropped");
  }

  // ---------------------------------------------------------------- other company

  @Test
  @DisplayName("a document the new reading finds addressed to another company is never merged")
  void aForeignDocumentIsNotMerged() throws Exception {
    JSONObject current = baseline();
    current.getJSONObject("header").put("documentNo", "MINE-9");
    JSONObject fresh = fresh();
    fresh.getJSONObject("header").put("receiver", new JSONObject().put("check", "mismatch"));

    InvoiceInboxReprocessMerge.Result result = InvoiceInboxReprocessMerge.merge(current,
        baseline(), fresh);

    assertEquals("F-2", header(result).getString("documentNo"));
    assertFalse(result.anyEdit());
  }

  // ---------------------------------------------------------------- ETP-6361: both address layouts

  private static JSONObject flatAddress() throws JSONException {
    return new JSONObject().put("name", "Acme").put("taxId", "B1").put("address", "Calle Mayor 10");
  }

  private static JSONObject splitAddress() throws JSONException {
    return new JSONObject().put("name", "Acme").put("taxId", "B1").put("address", "Calle Mayor")
        .put("buildingNumber", "10");
  }

  private static JSONObject newVendorWith(JSONObject extracted) throws JSONException {
    return new JSONObject().put("state", "new").put("extracted", extracted);
  }

  private static JSONObject docWith(JSONObject vendor) throws JSONException {
    return document("F-1", "2026-10-30", vendor);
  }

  @Test
  @DisplayName("ETP-6361: a stored flat vendor equal to the other-layout baseline is untouched: the fresh split replaces it")
  void aStoredFlatVendorIsReplacedWhenItMatchesTheOtherLayoutBaseline() throws Exception {
    JSONObject fresh = docWith(newVendorWith(splitAddress()));

    InvoiceInboxReprocessMerge.Result result = InvoiceInboxReprocessMerge.merge(
        docWith(newVendorWith(flatAddress())), docWith(newVendorWith(splitAddress())),
        docWith(newVendorWith(flatAddress())), fresh);

    assertEquals(splitAddress().toString(),
        header(result).getJSONObject("vendor").getJSONObject("extracted").toString());
    assertFalse(result.vendorCarried());
    assertFalse(result.anyEdit());
  }

  @Test
  @DisplayName("ETP-6361: the mirror: a stored split vendor, flat baseline, split other layout: the fresh flat replaces it")
  void aStoredSplitVendorIsReplacedWhenItMatchesTheOtherLayoutBaseline() throws Exception {
    JSONObject fresh = docWith(newVendorWith(flatAddress()));

    InvoiceInboxReprocessMerge.Result result = InvoiceInboxReprocessMerge.merge(
        docWith(newVendorWith(splitAddress())), docWith(newVendorWith(flatAddress())),
        docWith(newVendorWith(splitAddress())), fresh);

    assertEquals(flatAddress().toString(),
        header(result).getJSONObject("vendor").getJSONObject("extracted").toString());
    assertFalse(result.vendorCarried());
    assertFalse(result.anyEdit());
  }

  @Test
  @DisplayName("ETP-6361: an address the person edited (equal to neither baseline) is carried")
  void aUserEditedAddressIsCarried() throws Exception {
    JSONObject edited = new JSONObject().put("name", "Acme").put("taxId", "B1")
        .put("address", "Avenida del Sol 3");

    InvoiceInboxReprocessMerge.Result result = InvoiceInboxReprocessMerge.merge(
        docWith(newVendorWith(edited)), docWith(newVendorWith(splitAddress())),
        docWith(newVendorWith(flatAddress())), docWith(newVendorWith(splitAddress())));

    assertEquals("Avenida del Sol 3",
        header(result).getJSONObject("vendor").getJSONObject("extracted").getString("address"));
    assertTrue(result.vendorCarried());
    assertTrue(result.anyEdit());
  }

  @Test
  @DisplayName("ETP-6361: an edited building number or building name is carried")
  void anEditedBuildingNumberOrNameIsCarried() throws Exception {
    JSONObject number = splitAddress().put("buildingNumber", "12");
    JSONObject name = splitAddress().put("buildingName", "Torre Norte");

    for (JSONObject edited : new JSONObject[] {number, name}) {
      InvoiceInboxReprocessMerge.Result result = InvoiceInboxReprocessMerge.merge(
          docWith(newVendorWith(edited)), docWith(newVendorWith(splitAddress())),
          docWith(newVendorWith(flatAddress())), docWith(newVendorWith(splitAddress())));

      assertEquals(edited.toString(),
          header(result).getJSONObject("vendor").getJSONObject("extracted").toString());
      assertTrue(result.vendorCarried());
    }
  }

  @Test
  @DisplayName("ETP-6361: the userCreated marker carries the vendor even if its extracted equals a baseline")
  void theUserCreatedMarkerIsCarriedEvenWhenItEqualsABaseline() throws Exception {
    JSONObject created = newVendorWith(flatAddress()).put(InvoiceInboxApplyResolution.USER_CREATED, true);

    InvoiceInboxReprocessMerge.Result result = InvoiceInboxReprocessMerge.merge(
        docWith(created), docWith(newVendorWith(splitAddress())),
        docWith(newVendorWith(flatAddress())), docWith(newVendorWith(splitAddress())));

    assertTrue(header(result).getJSONObject("vendor").getBoolean(InvoiceInboxApplyResolution.USER_CREATED));
    assertEquals(flatAddress().toString(),
        header(result).getJSONObject("vendor").getJSONObject("extracted").toString());
    assertTrue(result.vendorCarried());
  }

  @Test
  @DisplayName("ETP-6361: a manual vendor choice is carried with the fresh extracted, whatever the baselines")
  void aManualVendorChoiceIsCarriedWithTheFreshExtracted() throws Exception {
    JSONObject chosen = vendor("linked", "V7", "manual", "Mine");

    InvoiceInboxReprocessMerge.Result result = InvoiceInboxReprocessMerge.merge(
        docWith(chosen), docWith(newVendorWith(splitAddress())),
        docWith(newVendorWith(flatAddress())), docWith(newVendorWith(splitAddress())));

    JSONObject merged = header(result).getJSONObject("vendor");
    assertEquals("V7", merged.getString("id"));
    assertEquals(splitAddress().toString(), merged.getJSONObject("extracted").toString());
    assertTrue(result.vendorCarried());
  }

  @Test
  @DisplayName("ETP-6361: no other-layout baseline, or two equal baselines, behave as before")
  void withoutADistinctOtherLayoutBaselineTheOldBehaviourHolds() throws Exception {
    JSONObject stored = docWith(newVendorWith(flatAddress()));
    JSONObject base = docWith(newVendorWith(splitAddress()));
    JSONObject fresh = docWith(newVendorWith(splitAddress()));

    InvoiceInboxReprocessMerge.Result threeArg = InvoiceInboxReprocessMerge.merge(stored, base, fresh);
    InvoiceInboxReprocessMerge.Result nullOther = InvoiceInboxReprocessMerge.merge(stored, base, null, fresh);
    InvoiceInboxReprocessMerge.Result sameOther = InvoiceInboxReprocessMerge.merge(stored, base,
        docWith(newVendorWith(splitAddress())), fresh);

    // The stored flat vendor differs from the only baseline: an edit, carried.
    for (InvoiceInboxReprocessMerge.Result result : List.of(threeArg, nullOther, sameOther)) {
      assertTrue(result.vendorCarried());
      assertEquals(flatAddress().toString(),
          header(result).getJSONObject("vendor").getJSONObject("extracted").toString());
    }
    assertEquals(threeArg.document().toString(), nullOther.document().toString());
    assertEquals(threeArg.document().toString(), sameOther.document().toString());

    // And a stored vendor equal to the baseline is untouched in all three.
    JSONObject untouched = docWith(newVendorWith(splitAddress()));
    assertFalse(InvoiceInboxReprocessMerge.merge(untouched, base, fresh).vendorCarried());
    assertFalse(InvoiceInboxReprocessMerge.merge(untouched, base, null, fresh).vendorCarried());
    assertFalse(InvoiceInboxReprocessMerge.merge(untouched, base,
        docWith(newVendorWith(splitAddress())), fresh).vendorCarried());
  }
}
