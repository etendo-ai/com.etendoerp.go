/*
 *************************************************************************
 * The contents of this file are subject to the Etendo License
 * (the "License"), you may not use this file except in compliance
 * with the License.
 * You may obtain a copy of the License at
 * https://github.com/etendosoftware/etendo_core/blob/main/legal/Etendo_license.txt
 * Software distributed under the License is distributed on an
 * "AS IS" basis, WITHOUT WARRANTY OF ANY KIND, either express or
 * implied. See the License for the specific language governing rights
 * and limitations under the License.
 * All portions are Copyright (C) 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 *************************************************************************
 */

package com.etendoerp.go.schemaforge.ocr;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.etendoerp.go.schemaforge.ocr.OcrLookups.Address;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.AddressState;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.Candidate;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.Duplicate;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.Duplicates;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.Party;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.Tax;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.TaxAnswer;

/**
 * The document the inbox worker stores as {@code CURRENT_DATA}: header (vendor, number, date, total,
 * duplicate, receiver), lines and notices, built from a sanitized extraction through the lookups
 * alone. A document addressed to another company is not matched at all.
 *
 * @covers com.etendoerp.go.schemaforge.ocr.InboxMatcher
 * @covers com.etendoerp.go.schemaforge.ocr.InboxDocument
 * @covers com.etendoerp.go.schemaforge.ocr.InvoiceInboxPaymentEvidence
 * @covers com.etendoerp.go.schemaforge.ocr.InboxTaxIdKey
 */
class InboxMatcherTest {

  private static final String HEADER = "header";
  private static final String VENDOR = "vendor";
  private static final String STATE = "state";
  private static final String RECEIVER = "receiver";
  private static final String DUPLICATE = "duplicate";
  private static final String TAX_ID_RAW = "tax_id_raw";
  private static final String DOCUMENT_NO = "document_no";
  private static final String INVOICE_DATE = "invoice_date";
  private static final String TOTAL = "total_amount";
  private static final String TOTAL_AMOUNT = "totalAmount";
  private static final String LINE_ITEMS = "line_items";
  private static final String VENDOR_TAX_ID = "B81639719";
  private static final String ORG_TAX_ID = "A28000727";

  private InboxFakeLookups lookups;

  @BeforeEach
  void setUp() {
    lookups = new InboxFakeLookups();
    lookups.byTaxId.put(VENDOR_TAX_ID, List.of(new Party("V1", "Acme S.L.")));
    lookups.products = List.of(List.of(new Candidate("P1", "Widget", "99", "99", "fuzzy")));
    lookups.taxByRate.put("21", new TaxAnswer(true, new Tax("T21", "IVA 21%", new BigDecimal("21")),
        List.of()));
  }

  private static JSONObject line(String description, Object quantity, Object price, Object rate)
      throws JSONException {
    return new JSONObject().put("description", description).put("quantity", quantity)
        .put("unit_price", price).put("tax_rate", rate).put("tax_label", "IVA");
  }

  /** A readable invoice to the organization, from a vendor the lookups know. */
  private static JSONObject extraction() throws JSONException {
    return new JSONObject().put("vendor_name", "Acme S.L.").put("tax_id", "")
        .put(DOCUMENT_NO, "F-1").put(INVOICE_DATE, "30/10/2026").put(TOTAL, 121.0)
        .put("vendor_address", "Calle 1").put("vendor_postal_code", "28001")
        .put("vendor_city", "Madrid").put("vendor_country", "ES")
        .put("vendor_email", "a@acme.es").put("vendor_phone", "600")
        .put("issuer", new JSONObject().put("name", "Acme S.L.").put(TAX_ID_RAW, VENDOR_TAX_ID))
        .put(RECEIVER, new JSONObject().put(TAX_ID_RAW, ORG_TAX_ID))
        .put(LINE_ITEMS, new JSONArray().put(line("Widget", 2, 50, 21)));
  }

  private JSONObject build(JSONObject extraction) throws Exception {
    return new InboxMatcher(lookups, null, () -> false).build(extraction);
  }

  private static JSONObject header(JSONObject document) throws JSONException {
    return document.getJSONObject(HEADER);
  }

  private static List<String> notices(JSONObject document) throws JSONException {
    JSONArray array = document.getJSONArray("notices");
    List<String> out = new ArrayList<>();
    for (int i = 0; i < array.length(); i++) {
      out.add(array.getString(i));
    }
    return out;
  }

  @Test
  void choosesTheEarliestPrintedDeadlineRegardlessOfOcrOrder() throws JSONException {
    JSONObject extraction = new JSONObject().put("payment_terms_raw", "Two installments")
        .put("payment_deadlines", new JSONArray()
            .put(new JSONObject().put("date", "2026-12-29"))
            .put(new JSONObject().put("date", "2026-11-29")));
    var evidence = InvoiceInboxPaymentEvidence.read(extraction, LocalDate.of(2026, 10, 30));

    assertEquals("Two installments", evidence.raw());
    assertEquals(LocalDate.of(2026, 11, 29), evidence.dueDate());
    assertTrue(evidence.mixed());
  }

  @Test
  void explicitDateWinsOverConflictingRelativeDaysOnTheSameDeadline() throws JSONException {
    JSONObject extraction = new JSONObject().put("payment_deadlines", new JSONArray()
        .put(new JSONObject().put("date", "2026-11-30").put("days", 10)));
    var evidence = InvoiceInboxPaymentEvidence.read(extraction, LocalDate.of(2026, 10, 30));

    assertEquals(LocalDate.of(2026, 11, 30), evidence.dueDate());
    assertFalse(evidence.mixed());
  }

  @Test
  void resolvesRelativeInstallmentsAgainstTheInvoiceDate() throws JSONException {
    JSONObject extraction = new JSONObject().put("payment_deadlines", new JSONArray()
        .put(new JSONObject().put("days", 60))
        .put(new JSONObject().put("days", 30)));
    var evidence = InvoiceInboxPaymentEvidence.read(extraction, LocalDate.of(2026, 10, 30));

    assertEquals(LocalDate.of(2026, 11, 29), evidence.dueDate());
    assertTrue(evidence.mixed());
  }

  @Test
  void aPrintedAndARelativeInstallmentAreAMixedScheduleWhateverTheirExpression()
      throws JSONException {
    // 2026-10-31 + 60 days is 2026-12-30: the dated entry is the earliest, the 60-day one is kept
    JSONObject extraction = new JSONObject().put("payment_deadlines", new JSONArray()
        .put(new JSONObject().put("date", "2026-11-30").put("days", 30))
        .put(new JSONObject().put("days", 60)));
    var evidence = InvoiceInboxPaymentEvidence.read(extraction, LocalDate.of(2026, 10, 31));

    assertTrue(evidence.mixed());
    assertEquals(LocalDate.of(2026, 11, 30), evidence.dueDate());
  }

  @Test
  void theEarliestDeadlineIsChosenAcrossPrintedAndRelativeInstallments() throws JSONException {
    JSONObject extraction = new JSONObject().put("payment_deadlines", new JSONArray()
        .put(new JSONObject().put("date", "2026-12-31"))
        .put(new JSONObject().put("days", 30)));
    var evidence = InvoiceInboxPaymentEvidence.read(extraction, LocalDate.of(2026, 10, 31));

    assertTrue(evidence.mixed());
    assertEquals(LocalDate.of(2026, 11, 30), evidence.dueDate());
  }

  @Test
  void aPrintedAndARelativeEntryThatResolveToTheSameDateAreOneInstallment() throws JSONException {
    JSONObject extraction = new JSONObject().put("payment_deadlines", new JSONArray()
        .put(new JSONObject().put("date", "2026-11-30"))
        .put(new JSONObject().put("days", 30)));
    var evidence = InvoiceInboxPaymentEvidence.read(extraction, LocalDate.of(2026, 10, 31));

    assertFalse(evidence.mixed());
    assertEquals(LocalDate.of(2026, 11, 30), evidence.dueDate());
  }

  @Test
  void anInstallmentThatCannotBeResolvedStillMakesTheScheduleMixed() throws JSONException {
    // no invoice date: the 30-day entry cannot be dated, but it is a second installment
    JSONObject extraction = new JSONObject().put("payment_deadlines", new JSONArray()
        .put(new JSONObject().put("date", "2026-11-30"))
        .put(new JSONObject().put("days", 30)));
    var evidence = InvoiceInboxPaymentEvidence.read(extraction, null);

    assertTrue(evidence.mixed());
    assertEquals(LocalDate.of(2026, 11, 30), evidence.dueDate());
  }

  @Test
  void preservesMixedEvidenceEvenWhenDeadlinesCannotBeResolved() throws JSONException {
    JSONObject extraction = new JSONObject().put("mixed_payment_schedule", true)
        .put("payment_deadlines", new JSONArray()
            .put(new JSONObject().put("date", "2026-02-30"))
            .put(new JSONObject().put("days", 30)));
    var evidence = InvoiceInboxPaymentEvidence.read(extraction, null);

    assertNull(evidence.dueDate());
    assertTrue(evidence.mixed());
  }

  @Test
  void absentPaymentEvidenceDoesNotInferAnyDeadline() throws JSONException {
    var evidence = InvoiceInboxPaymentEvidence.read(new JSONObject(), LocalDate.of(2026, 10, 30));

    assertNull(evidence.dueDate());
    assertFalse(evidence.mixed());
  }

  // ---------------------------------------------------------------- new-product defaults (ETP-6051)

  @Test
  @DisplayName("a line that is a new product is pre-filled, with the organization of the row")
  void aNewProductLineIsPreFilledWithTheOrganizationOfTheRow() throws Exception {
    lookups.products = List.of(List.of());
    lookups.unitsByPrinted.put("kg", new Party("U-KG", "Kilogramo"));
    lookups.defaultCategory = java.util.Optional.of(new Party("C-DEF", "General"));
    JSONObject extraction = extraction();
    extraction.getJSONArray(LINE_ITEMS).getJSONObject(0).put("unit", "kg");

    JSONObject document = new InboxMatcher(lookups, "ROW-ORG", () -> false).build(extraction);

    JSONObject line = document.getJSONArray("lines").getJSONObject(0);
    assertEquals("kg", line.getString("unitPrinted"));
    JSONObject draft = line.getJSONObject("product").getJSONObject("new");
    assertEquals("U-KG", draft.getString("uomId"));
    assertEquals("ocr", draft.getString("uomSource"));
    assertEquals("C-DEF", draft.getString("categoryId"));
    assertEquals(List.of("ROW-ORG"), lookups.categoryOrganizations);
  }

  @Test
  @DisplayName("a document from an extraction without the unit key still builds (the old shape)")
  void anExtractionWithoutTheUnitKeyStillBuilds() throws Exception {
    JSONObject line = build(extraction()).getJSONArray("lines").getJSONObject(0);

    assertFalse(line.has("unitPrinted"));
    assertEquals("linked", line.getJSONObject("product").getString(STATE));
  }

  // ---------------------------------------------------------------- the happy path

  @Test
  @DisplayName("a readable invoice becomes version 1 of the document: linked vendor, header, one line, no notices")
  void aReadableInvoiceIsBuilt() throws Exception {
    JSONObject document = build(extraction());

    assertEquals(1, document.getInt("version"));
    assertTrue(notices(document).isEmpty());
    assertFalse(document.has("validation"), "the validator writes that block, not the matcher");
    JSONObject header = header(document);
    assertEquals("linked", header.getJSONObject(VENDOR).getString(STATE));
    assertEquals("V1", header.getJSONObject(VENDOR).getString("id"));
    assertEquals("PRESENT", header.getJSONObject(VENDOR).getString("addressState"));
    assertEquals("LOC1", header.getJSONObject(VENDOR).getString("locationId"));
    assertEquals("F-1", header.getString("documentNo"));
    assertEquals("2026-10-30", header.getString("invoiceDate"));
    assertEquals("30/10/2026", header.getString("invoiceDateRaw"));
    assertEquals(121.0, header.getDouble(TOTAL_AMOUNT), 0.0);
    assertEquals("printed", header.getString("totalSource"));
    assertEquals("none", header.getJSONObject(DUPLICATE).getString(STATE));
    assertEquals("match", header.getJSONObject(RECEIVER).getString("check"));
    assertEquals(ORG_TAX_ID, header.getJSONObject(RECEIVER).getString("orgTaxId"));
    JSONArray lines = document.getJSONArray("lines");
    assertEquals(1, lines.length());
    assertEquals("linked", lines.getJSONObject(0).getJSONObject("product").getString(STATE));
    assertEquals("resolved", lines.getJSONObject(0).getJSONObject("tax").getString(STATE));
  }

  @Test
  @DisplayName("the extracted vendor keeps everything read: name, tax id, address, contact")
  void theExtractedVendorKeepsWhatWasRead() throws Exception {
    JSONObject extracted = header(build(extraction())).getJSONObject(VENDOR)
        .getJSONObject("extracted");

    assertEquals("Acme S.L.", extracted.getString("name"));
    assertEquals(VENDOR_TAX_ID, extracted.getString("taxId"));
    assertEquals("Calle 1", extracted.getString("address"));
    assertEquals("28001", extracted.getString("postalCode"));
    assertEquals("Madrid", extracted.getString("city"));
    assertEquals("ES", extracted.getString("country"));
    assertEquals("a@acme.es", extracted.getString("email"));
    assertEquals("600", extracted.getString("phone"));
    assertEquals("1", extracted.getString("taxIdKey"), "a Spanish vendor is seeded with the NIF key");
  }

  @Test
  @DisplayName("the extracted vendor is seeded with the tax id key the country and the tax id suggest")
  void theExtractedVendorIsSeededWithTheTaxIdKey() throws Exception {
    lookups.countryFacts.put("ES", new OcrLookups.CountryFacts("ES", true));
    lookups.countryFacts.put("AR", new OcrLookups.CountryFacts("AR", false));
    lookups.countryFacts.put("FR", new OcrLookups.CountryFacts("FR", true));
    lookups.countryFacts.put("Francia", new OcrLookups.CountryFacts("FR", true));

    assertEquals("1", seededKey(extraction()), "a Spanish vendor");
    assertEquals("4", seededKey(extraction().put("vendor_country", "AR")), "a non-EU country");
    assertEquals("2", seededKey(extraction().put("vendor_country", "FR")), "another EU country");
    assertEquals("2", seededKey(extraction().put("vendor_country", "Francia")), "a country printed by name");
    assertEquals("1", seededKey(extraction().put("vendor_country", "Narnia")),
        "an unresolved country is the default one");
    assertEquals("1", seededKey(extraction().put("vendor_country", "")), "no country");
  }

  @Test
  @DisplayName("without a country a printed EU VAT prefix seeds the community key; a Spanish id does not")
  void aVatPrefixWithoutCountrySeedsTheCommunityKey() throws Exception {
    JSONObject german = extraction().put("vendor_country", "");
    german.getJSONObject("issuer").put(TAX_ID_RAW, "DE 811128135");
    JSONObject twoLetters = extraction().put("vendor_country", "");
    twoLetters.getJSONObject("issuer").put(TAX_ID_RAW, "DE");

    assertEquals("2", seededKey(german));
    assertEquals("1", seededKey(twoLetters), "a prefix alone is no VAT id");
    assertEquals("1", seededKey(extraction().put("vendor_country", "")), "a Spanish CIF");
  }

  @Test
  @DisplayName("the key seeded for a document read with the structured flag on is the same")
  void theTaxIdKeyIsSeededWithTheStructuredFlagToo() throws Exception {
    lookups.countryFacts.put("AR", new OcrLookups.CountryFacts("AR", false));

    JSONObject extracted = extractedWith(true, "Calle Mayor 10", "5507", "Agrelo");
    assertEquals("1", extracted.getString("taxIdKey"));
    JSONObject document = new InboxMatcher(lookups, "ROW-ORG", () -> true)
        .build(extraction().put("vendor_country", "AR"));
    assertEquals("4", header(document).getJSONObject(VENDOR).getJSONObject("extracted")
        .getString("taxIdKey"));
  }

  @Test
  @DisplayName("the effective key is the stored valid one, else the suggestion; the typed country wins over the printed one")
  void theEffectiveTaxIdKeyIsTheStoredOneElseTheSuggestion() throws Exception {
    lookups.countryFacts.put("AR", new OcrLookups.CountryFacts("AR", false));
    lookups.countryFacts.put("Francia", new OcrLookups.CountryFacts("FR", true));

    assertEquals("3", InboxTaxIdKey.effective(lookups,
        new JSONObject().put("country", "AR").put("taxIdKey", "3")), "a person's pick is kept");
    assertEquals("4", InboxTaxIdKey.effective(lookups,
        new JSONObject().put("country", "AR").put("taxIdKey", "9")), "an invalid stored key is re-suggested");
    assertEquals("4", InboxTaxIdKey.effective(lookups, new JSONObject().put("country", "AR")),
        "a legacy block has none");
    assertEquals("2", InboxTaxIdKey.suggested(lookups,
        new JSONObject().put("country", "AR").put("countryName", "Francia")), "the typed country wins");
    assertEquals("1", InboxTaxIdKey.effective(null, null), "no lookups, no block");
  }

  private String seededKey(JSONObject extraction) throws Exception {
    return header(build(extraction)).getJSONObject(VENDOR).getJSONObject("extracted")
        .getString("taxIdKey");
  }

  @Test
  @DisplayName("the vendor name falls back to the issuer's, the tax id to the legacy field")
  void vendorFieldsFallBack() throws Exception {
    JSONObject extraction = extraction();
    extraction.put("vendor_name", "").put("issuer", new JSONObject().put("name", "Issuer Name")
        .put(TAX_ID_RAW, "")).put("tax_id", "Q1234567J");

    JSONObject extracted = header(build(extraction)).getJSONObject(VENDOR)
        .getJSONObject("extracted");

    assertEquals("Issuer Name", extracted.getString("name"));
    assertEquals("Q1234567J", extracted.getString("taxId"));
  }

  // ---------------------------------------------------------------- receiver

  @Test
  @DisplayName("a document addressed to another company is not matched: nothing is looked up, only what was read is kept")
  void aForeignReceiverIsNotMatched() throws Exception {
    JSONObject extraction = extraction();
    extraction.put(RECEIVER, new JSONObject().put(TAX_ID_RAW, "X9999999A"));

    JSONObject document = build(extraction);

    JSONObject header = header(document);
    assertEquals("mismatch", header.getJSONObject(RECEIVER).getString("check"));
    assertEquals("none", header.getJSONObject(VENDOR).getString(STATE));
    assertEquals(VENDOR_TAX_ID, header.getJSONObject(VENDOR).getJSONObject("extracted")
        .getString("taxId"));
    assertEquals(0, document.getJSONArray("lines").length());
    assertTrue(lookups.taxIdSearches.isEmpty() && lookups.nameSearches.isEmpty());
    assertTrue(lookups.addressAsks.isEmpty() && lookups.duplicateAsks.isEmpty());
    assertTrue(lookups.productAsks.isEmpty() && lookups.taxAsks.isEmpty());
    assertEquals("F-1", header.getString("documentNo"), "the number read is still kept");
    assertEquals("none", header.getJSONObject(DUPLICATE).getString(STATE));
  }

  @Test
  @DisplayName("a receiver that prints no tax id is a notice, not an error, and the organization is not asked")
  void anAbsentReceiverIsANotice() throws Exception {
    JSONObject extraction = extraction();
    extraction.put(RECEIVER, new JSONObject().put(TAX_ID_RAW, ""));

    JSONObject document = build(extraction);

    assertEquals(List.of("receiver_tax_id_absent"), notices(document));
    assertEquals("absent", header(document).getJSONObject(RECEIVER).getString("check"));
    assertEquals(0, lookups.orgTaxIdAsks);
    assertEquals("linked", header(document).getJSONObject(VENDOR).getString(STATE));
  }

  @Test
  @DisplayName("an organization without a tax id is a notice: the receiver cannot be checked")
  void anOrganizationWithoutTaxIdIsANotice() throws Exception {
    lookups.orgTaxId = "";

    JSONObject document = build(extraction());

    assertEquals(List.of("org_tax_id_missing"), notices(document));
    assertEquals("no-org-tax-id", header(document).getJSONObject(RECEIVER).getString("check"));
  }

  @Test
  @DisplayName("a receiver id equal to the issuer's (the two blocks confused) concludes nothing and is not foreign")
  void aReceiverSameAsIssuerIsNotForeign() throws Exception {
    JSONObject extraction = extraction();
    extraction.put(RECEIVER, new JSONObject().put(TAX_ID_RAW, "ES" + VENDOR_TAX_ID));

    JSONObject document = build(extraction);

    assertEquals("same-as-issuer", header(document).getJSONObject(RECEIVER).getString("check"));
    assertEquals("linked", header(document).getJSONObject(VENDOR).getString(STATE));
    assertTrue(notices(document).isEmpty());
  }

  // ---------------------------------------------------------------- vendor address

  @Test
  @DisplayName("a linked vendor without an address is a notice, and every line waits for it")
  void aMissingAddressLeavesTaxesPending() throws Exception {
    lookups.address = new Address(AddressState.MISSING, null);

    JSONObject document = build(extraction());

    assertEquals(List.of("vendor_address_missing"), notices(document));
    JSONObject vendor = header(document).getJSONObject(VENDOR);
    assertEquals("MISSING", vendor.getString("addressState"));
    assertTrue(vendor.isNull("locationId"));
    assertEquals("pending_vendor", document.getJSONArray("lines").getJSONObject(0)
        .getJSONObject("tax").getString(STATE));
    assertTrue(lookups.taxAsks.isEmpty());
  }

  // ---------------------------------------------------------------- ETP-6843 CP-01: the address draft

  @Test
  @DisplayName("a linked vendor with no location at all gets the draft of the printed address")
  void aLocationlessVendorGetsTheAddressDraft() throws Exception {
    lookups.address = new Address(AddressState.MISSING, null);
    lookups.hasActiveLocation = false;

    JSONObject vendor = header(build(extraction())).getJSONObject(VENDOR);

    JSONObject draft = vendor.getJSONObject("addressDraft");
    assertEquals("Calle 1", draft.getString("address"));
    assertEquals("28001", draft.getString("postalCode"));
    assertEquals("Madrid", draft.getString("city"));
    assertFalse(draft.has("buildingNumber"), "flag off: the line stays whole");
  }

  @Test
  @DisplayName("with the structured-address flag on the draft carries the split line")
  void theDraftFollowsTheStructuredFlag() throws Exception {
    lookups.address = new Address(AddressState.MISSING, null);
    lookups.hasActiveLocation = false;

    JSONObject vendor = header(new InboxMatcher(lookups, null, () -> true).build(extraction()))
        .getJSONObject(VENDOR);

    JSONObject draft = vendor.getJSONObject("addressDraft");
    assertEquals("Calle", draft.getString("address"));
    assertEquals("1", draft.getString("buildingNumber"));
  }

  @Test
  @DisplayName("a vendor that has locations, none bill-to, gets no draft: nothing is created for it")
  void aVendorWithLocationsGetsNoDraft() throws Exception {
    lookups.address = new Address(AddressState.MISSING, null);
    lookups.hasActiveLocation = true;

    JSONObject vendor = header(build(extraction())).getJSONObject(VENDOR);

    assertFalse(vendor.has("addressDraft"));
    assertEquals("MISSING", vendor.getString("addressState"));
  }

  @Test
  @DisplayName("a locationless vendor of an organization the user cannot write gets no draft, and its address stays MISSING")
  void anUnwritableVendorOrganizationGetsNoDraft() throws Exception {
    lookups.address = new Address(AddressState.MISSING, null);
    lookups.hasActiveLocation = false;
    lookups.organizationWritable = false;

    JSONObject vendor = header(build(extraction())).getJSONObject(VENDOR);

    assertFalse(vendor.has("addressDraft"));
    assertEquals("MISSING", vendor.getString("addressState"));
    assertTrue(vendor.isNull("locationId"));
  }

  @Test
  @DisplayName("a document that prints no address offers no draft")
  void noPrintedAddressNoDraft() throws Exception {
    lookups.address = new Address(AddressState.MISSING, null);
    lookups.hasActiveLocation = false;
    JSONObject extraction = extraction();
    for (String key : new String[] { "vendor_address", "vendor_postal_code", "vendor_city",
        "vendor_country" }) {
      extraction.put(key, "");
    }

    JSONObject vendor = header(build(extraction)).getJSONObject(VENDOR);

    assertFalse(vendor.has("addressDraft"));
  }

  @Test
  @DisplayName("a vendor that has its address, or a new one, never carries a draft")
  void presentOrNewVendorsHaveNoDraft() throws Exception {
    lookups.hasActiveLocation = false;

    JSONObject present = header(build(extraction())).getJSONObject(VENDOR);
    lookups.byTaxId.clear();
    JSONObject newVendor = header(build(extraction())).getJSONObject(VENDOR);

    assertFalse(present.has("addressDraft"));
    assertEquals("new", newVendor.getString(STATE));
    assertFalse(newVendor.has("addressDraft"));
  }

  @Test
  @DisplayName("an address lookup that failed is UNKNOWN without a notice")
  void anUnknownAddressIsNotANotice() throws Exception {
    lookups.address = new Address(AddressState.UNKNOWN, null);

    JSONObject document = build(extraction());

    assertTrue(notices(document).isEmpty());
    assertEquals("UNKNOWN", header(document).getJSONObject(VENDOR).getString("addressState"));
  }

  @Test
  @DisplayName("a vendor that is not linked has no address, no duplicate check and pending taxes")
  void anUnlinkedVendorAsksNothingAboutAddressOrDuplicates() throws Exception {
    lookups.byTaxId.clear();
    lookups.byName = List.of();

    JSONObject document = build(extraction());

    JSONObject vendor = header(document).getJSONObject(VENDOR);
    assertEquals("new", vendor.getString(STATE));
    assertEquals("UNKNOWN", vendor.getString("addressState"));
    assertTrue(vendor.isNull("locationId"));
    assertTrue(lookups.addressAsks.isEmpty());
    assertTrue(lookups.duplicateAsks.isEmpty());
    assertEquals("none", header(document).getJSONObject(DUPLICATE).getString(STATE));
    assertEquals("pending_vendor", document.getJSONArray("lines").getJSONObject(0)
        .getJSONObject("tax").getString(STATE));
  }

  // ---------------------------------------------------------------- duplicates

  @Test
  @DisplayName("an existing invoice of the same vendor and number is found and listed")
  void aDuplicateIsFound() throws Exception {
    lookups.duplicates = new Duplicates(true, List.of(new Duplicate("INV1", "1000007"),
        new Duplicate("INV2", null)));

    JSONObject duplicate = header(build(extraction())).getJSONObject(DUPLICATE);

    assertEquals("found", duplicate.getString(STATE));
    assertEquals(List.of("V1|F-1"), lookups.duplicateAsks);
    JSONArray invoices = duplicate.getJSONArray("invoices");
    assertEquals("INV1", invoices.getJSONObject(0).getString("id"));
    assertEquals("1000007", invoices.getJSONObject(0).getString("documentNo"));
    assertEquals("", invoices.getJSONObject(1).getString("documentNo"));
  }

  @Test
  @DisplayName("a duplicate lookup that could not be made is unknown, with a notice")
  void anUnknownDuplicateCheckIsANotice() throws Exception {
    lookups.duplicates = new Duplicates(false, List.of());

    JSONObject document = build(extraction());

    assertEquals("unknown", header(document).getJSONObject(DUPLICATE).getString(STATE));
    assertEquals(List.of("duplicate_check_unknown"), notices(document));
  }

  @Test
  @DisplayName("without a document number no duplicate is asked")
  void noNumberNoDuplicateCheck() throws Exception {
    JSONObject extraction = extraction();
    extraction.put(DOCUMENT_NO, "  ");

    JSONObject document = build(extraction);

    assertTrue(lookups.duplicateAsks.isEmpty());
    assertEquals("none", header(document).getJSONObject(DUPLICATE).getString(STATE));
  }

  // ---------------------------------------------------------------- total

  @Test
  @DisplayName("the printed total is used when it is above zero")
  void thePrintedTotalWins() throws Exception {
    JSONObject extraction = extraction();
    extraction.put(TOTAL, 999.99);

    JSONObject header = header(build(extraction));

    assertEquals(999.99, header.getDouble(TOTAL_AMOUNT), 0.0);
    assertEquals("printed", header.getString("totalSource"));
  }

  @Test
  @DisplayName("without a printed total (null or zero) it is computed from the lines with their tax")
  void theTotalFallsBackToTheLines() throws Exception {
    for (Object printed : new Object[] { JSONObject.NULL, 0 }) {
      JSONObject extraction = extraction();
      extraction.put(TOTAL, printed);
      extraction.put(LINE_ITEMS, new JSONArray().put(line("Widget", 2, 50, 21))
          .put(line("Other", 1, 10, JSONObject.NULL)).put(line("No price", 3, JSONObject.NULL, 21)));
      lookups.products = List.of(List.of(), List.of(), List.of());

      JSONObject header = header(build(extraction));

      assertEquals(131.0, header.getDouble(TOTAL_AMOUNT), 0.0, String.valueOf(printed));
      assertEquals("lines", header.getString("totalSource"));
    }
  }

  @Test
  @DisplayName("ETP-6050: a printed NEGATIVE total is honoured (a credit document), whatever the lines add up to")
  void aPrintedNegativeTotalIsKept() throws Exception {
    JSONObject extraction = extraction();
    extraction.put(TOTAL, -4.0);

    JSONObject header = header(build(extraction));

    assertEquals(-4.0, header.getDouble(TOTAL_AMOUNT), 0.0);
    assertEquals("printed", header.getString("totalSource"));
  }

  @Test
  @DisplayName("the computed total is rounded half up to cents")
  void theComputedTotalIsRounded() throws Exception {
    JSONObject extraction = extraction();
    extraction.put(TOTAL, JSONObject.NULL);
    extraction.put(LINE_ITEMS, new JSONArray().put(line("Widget", 1, 10.005, JSONObject.NULL)));

    assertEquals(10.01, header(build(extraction)).getDouble(TOTAL_AMOUNT), 0.0);
  }

  @Test
  @DisplayName("ETP-6050: the computed total applies the line discount (percent read, amount converted)")
  void theTotalAppliesTheLineDiscount() throws Exception {
    JSONObject extraction = extraction();
    extraction.put(TOTAL, JSONObject.NULL);
    extraction.put(LINE_ITEMS, new JSONArray().put(line("Widget", 2, 50, 21)
        .put("discount_percent", 10).put("discount_amount", JSONObject.NULL)));

    JSONObject document = build(extraction);

    // 2 x 50 less 10 % = 90.00, tax 21 % = 18.90
    assertEquals(108.9, header(document).getDouble(TOTAL_AMOUNT), 0.0);
    assertEquals(10.0, document.getJSONArray("lines").getJSONObject(0).getDouble("discount"), 0.0);

    JSONObject byAmount = extraction();
    byAmount.put(TOTAL, JSONObject.NULL);
    byAmount.put(LINE_ITEMS, new JSONArray().put(line("Widget", 2, 50, 21)
        .put("discount_percent", JSONObject.NULL).put("discount_amount", 10)));
    assertEquals(108.9, header(build(byAmount)).getDouble(TOTAL_AMOUNT), 0.0);
  }

  @Test
  @DisplayName("ETP-6050: a printed total is kept as printed whatever the discount")
  void aPrintedTotalIgnoresTheDiscount() throws Exception {
    JSONObject extraction = extraction();
    extraction.put(LINE_ITEMS, new JSONArray().put(line("Widget", 2, 50, 21)
        .put("discount_percent", 10)));

    JSONObject header = header(build(extraction));

    assertEquals(121.0, header.getDouble(TOTAL_AMOUNT), 0.0);
    assertEquals("printed", header.getString("totalSource"));
  }

  @Test
  @DisplayName("ETP-6050: the total rounds twice, like GO: the price after the discount to six decimals, then the line to cents")
  void theTotalRoundsInTwoSteps() throws Exception {
    JSONObject extraction = extraction();
    extraction.put(TOTAL, JSONObject.NULL);
    extraction.put(LINE_ITEMS, new JSONArray().put(line("Widget", 48324, 0.2771, 0)
        .put("discount_percent", 77.1721)));
    lookups.taxByRate.put("0", new TaxAnswer(true, new Tax("T0", "IVA 0%", BigDecimal.ZERO),
        List.of()));

    // rounded once the product would be 3056.79
    assertEquals(3056.78, header(build(extraction)).getDouble(TOTAL_AMOUNT), 0.0);
  }

  @Test
  @DisplayName("ETP-6050: the tax is rounded per rate on the sum of the nets, not per line")
  void theTaxIsRoundedPerRate() throws Exception {
    JSONObject extraction = extraction();
    extraction.put(TOTAL, JSONObject.NULL);
    extraction.put(LINE_ITEMS, new JSONArray().put(line("A", 1, 0.05, 10)).put(line("B", 1, 0.05, 10)));
    lookups.products = List.of(List.of(), List.of());

    // base 0.10, tax 0.01 (per line 0.005 would round to 0.01 twice = 0.02)
    assertEquals(0.11, header(build(extraction)).getDouble(TOTAL_AMOUNT), 0.0);
  }

  @Test
  @DisplayName("no printed total and nothing to add up leaves the total null, sourced from the lines")
  void noTotalAtAll() throws Exception {
    JSONObject extraction = extraction();
    extraction.put(TOTAL, JSONObject.NULL);
    extraction.remove(LINE_ITEMS);

    JSONObject document = build(extraction);

    assertTrue(header(document).isNull(TOTAL_AMOUNT));
    assertEquals("lines", header(document).getString("totalSource"));
    assertEquals(0, document.getJSONArray("lines").length());
    assertEquals("linked", header(document).getJSONObject(VENDOR).getString(STATE),
        "the vendor is still matched without lines");
  }

  // ---------------------------------------------------------------- currency, scale, rounding mode

  private JSONObject withoutPrintedTotal(JSONObject extraction, JSONObject... lines)
      throws Exception {
    extraction.put(TOTAL, JSONObject.NULL);
    JSONArray array = new JSONArray();
    for (JSONObject line : lines) {
      array.put(line);
    }
    extraction.put(LINE_ITEMS, array);
    return extraction;
  }

  @Test
  @DisplayName("ETP-6050: the header stores the default currency and the computed total follows its decimals (3)")
  void theComputedTotalFollowsTheScaleOfTheDefaultCurrency() throws Exception {
    lookups.currency = java.util.Optional.of(new OcrLookups.DocCurrency("KWD", "KWD", "K", 3));

    JSONObject header = header(build(withoutPrintedTotal(extraction(),
        line("Widget", 1, 0.12345, 21))));

    assertEquals("KWD", header.getString("currencyId"));
    assertEquals(List.of("V1"), lookups.currencyAsks, "asked once; the vendor is only passed along");
    // net 0.123, tax 21 % = 0.026
    assertEquals(0.149, header.getDouble(TOTAL_AMOUNT), 0.0);
  }

  @Test
  @DisplayName("ETP-6050: a currency without decimals rounds the computed total to whole units")
  void aCurrencyWithoutDecimalsRoundsTheComputedTotalToUnits() throws Exception {
    lookups.currency = java.util.Optional.of(new OcrLookups.DocCurrency("JPY", "JPY", "Y", 0));

    JSONObject header = header(build(withoutPrintedTotal(extraction(),
        line("Widget", 3, 0.5, 21))));

    // net 1.5 -> 2, tax round0(0.42) = 0
    assertEquals(2.0, header.getDouble(TOTAL_AMOUNT), 0.0);
    assertEquals("JPY", header.getString("currencyId"));
  }

  @Test
  @DisplayName("ETP-6050: a currency that cannot be established leaves no currencyId and rounds to cents")
  void withoutACurrencyTheTotalIsInCentsAndNoCurrencyIsStored() throws Exception {
    JSONObject header = header(build(withoutPrintedTotal(extraction(),
        line("Widget", 1, 10.005, JSONObject.NULL))));

    assertFalse(header.has("currencyId"));
    assertEquals(10.01, header.getDouble(TOTAL_AMOUNT), 0.0);
  }

  @Test
  @DisplayName("ETP-6050: a vendor that is not linked still asks the default currency, with no vendor")
  void anUnlinkedVendorStillAsksTheDefaultCurrencyWithoutAVendor() throws Exception {
    lookups.byTaxId.clear();
    lookups.byName = List.of();

    build(extraction());

    assertEquals(1, lookups.currencyAsks.size());
    assertNull(lookups.currencyAsks.get(0));
  }

  @Test
  @DisplayName("the default currency is asked with the matcher's organization, for a linked vendor")
  void theDefaultCurrencyIsAskedWithTheMatchersOrganizationForALinkedVendor() throws Exception {
    new InboxMatcher(lookups, "ROW-ORG", () -> false).build(extraction());

    assertEquals(List.of(java.util.Arrays.asList("V1", "ROW-ORG")), lookups.currencyOrgAsks);
  }

  @Test
  @DisplayName("the default currency is asked with the matcher's organization, for an unlinked vendor")
  void theDefaultCurrencyIsAskedWithTheMatchersOrganizationForAnUnlinkedVendor()
      throws Exception {
    lookups.byTaxId.clear();
    lookups.byName = List.of();

    new InboxMatcher(lookups, "ROW-ORG", () -> false).build(extraction());

    assertEquals(List.of(java.util.Arrays.asList(null, "ROW-ORG")), lookups.currencyOrgAsks);
  }

  @Test
  @DisplayName("a printed currency that resolves never asks the default, whatever the organization")
  void aResolvedPrintedCurrencyNeverAsksTheDefaultWithAnOrganization() throws Exception {
    lookups.currenciesByCode.put("USD", USD);
    JSONObject extraction = extraction();
    extraction.put("currency", "USD").put("currency_raw", "US$");

    new InboxMatcher(lookups, "ROW-ORG", () -> false).build(extraction);

    assertTrue(lookups.currencyOrgAsks.isEmpty());
  }

  @Test
  @DisplayName("ETP-6050: a printed total is kept at its own cents, at the default scale")
  void aPrintedTotalKeepsItsCentsAtTheDefaultScale() throws Exception {
    JSONObject extraction = extraction();
    extraction.put(TOTAL, 121.55);

    JSONObject header = header(build(extraction));

    assertEquals(121.55, header.getDouble(TOTAL_AMOUNT), 0.0);
    assertEquals("printed", header.getString("totalSource"));
  }

  @Test
  @DisplayName("ETP-6050: a printed total is never touched by the currency (its decimals are the document's, not the currency's)")
  void aPrintedTotalIsNotRoundedToTheScaleOfTheCurrency() throws Exception {
    lookups.currency = java.util.Optional.of(new OcrLookups.DocCurrency("JPY", "JPY", "Y", 0));
    JSONObject extraction = extraction();
    extraction.put(TOTAL, 121.55);

    JSONObject header = header(build(extraction));

    assertEquals(121.55, header.getDouble(TOTAL_AMOUNT), 0.0);
  }

  @Test
  @DisplayName("ETP-6050: the lines carry the rounding mode of their tax and the computed total follows it")
  void theLinesAreStampedAndTheTotalFollowsALineBasedTax() throws Exception {
    lookups.taxModes.put("T21", "L");
    // Two lines of net 0.13 (0.125 rounded half up) at 21 %. Per line the tax is 0.0273, which
    // rounds to 0.03, so the lines add up to 0.06. On the sum, 0.26 at 21 % is 0.0546, which rounds
    // to 0.05.
    lookups.products = List.of(List.of(), List.of());

    JSONObject document = build(withoutPrintedTotal(extraction(),
        line("A", 1, 0.125, 21), line("B", 1, 0.125, 21)));

    JSONArray lines = document.getJSONArray("lines");
    assertEquals("L", lines.getJSONObject(0).getJSONObject("tax").getString("docTaxAmount"));
    assertEquals("L", lines.getJSONObject(1).getJSONObject("tax").getString("docTaxAmount"));
    assertEquals(0.32, header(document).getDouble(TOTAL_AMOUNT), 0.0);
    assertEquals(1, lookups.taxModeAsks.size(), "one lookup for the whole document");
  }

  @Test
  @DisplayName("ETP-6050: a tax with no known mode is document based and a pending tax is not stamped")
  void anUnknownModeIsDocumentBasedAndAPendingTaxIsNotStamped() throws Exception {
    lookups.products = List.of(List.of(), List.of());
    lookups.taxByRate.put("7", new TaxAnswer(true, null, List.of()));

    JSONObject document = build(withoutPrintedTotal(extraction(),
        line("A", 1, 0.125, 21), line("B", 1, 10, 7)));

    JSONArray lines = document.getJSONArray("lines");
    assertEquals("D", lines.getJSONObject(0).getJSONObject("tax").getString("docTaxAmount"));
    assertFalse(lines.getJSONObject(1).getJSONObject("tax").has("docTaxAmount"));
  }

  @Test
  @DisplayName("ETP-6050: negative quantities and prices are kept as read and add up as a credit")
  void negativeQuantitiesAndPricesAreKeptAndAddedUp() throws Exception {
    lookups.products = List.of(List.of(), List.of());

    JSONObject document = build(withoutPrintedTotal(extraction(),
        line("Credit", -2, 50, 21), line("Refund", 1, -10, 21)));

    JSONArray lines = document.getJSONArray("lines");
    assertEquals(-2.0, lines.getJSONObject(0).getDouble("quantity"), 0.0);
    assertEquals(-10.0, lines.getJSONObject(1).getDouble("unitPrice"), 0.0);
    // net -110.00, tax -23.10
    assertEquals(-133.1, header(document).getDouble(TOTAL_AMOUNT), 0.0);
    assertEquals("lines", header(document).getString("totalSource"));
  }

  @Test
  @DisplayName("ETP-6050: a zero quantity is a line of zero, so the total is 0 and not null")
  void aZeroQuantityLineGivesATotalOfZero() throws Exception {
    JSONObject header = header(build(withoutPrintedTotal(extraction(),
        line("Free", 0, 50, 21))));

    assertEquals(0.0, header.getDouble(TOTAL_AMOUNT), 0.0);
  }

  // ---------------------------------------------------------------- date

  @Test
  @DisplayName("dates are read as ISO, d/M/yyyy and d-M-yy; the raw text is always kept")
  void datesAreParsed() throws Exception {
    String[][] cases = { { "2026-10-30", "2026-10-30" }, { "30/10/2026", "2026-10-30" },
        { "5-3-26", "2026-03-05" }, { "  30/10/2026 ", "2026-10-30" } };
    for (String[] c : cases) {
      JSONObject extraction = extraction();
      extraction.put(INVOICE_DATE, c[0]);

      JSONObject header = header(build(extraction));

      assertEquals(c[1], header.getString("invoiceDate"), c[0]);
      assertEquals(c[0].trim(), header.getString("invoiceDateRaw"));
    }
  }

  @Test
  @DisplayName("a date that does not exist or is not a date is null, never a guess")
  void unparseableDatesAreNull() throws Exception {
    for (Object raw : new Object[] { "31/02/2026", "next Tuesday", "", "2026-13-45", JSONObject.NULL }) {
      JSONObject extraction = extraction();
      extraction.put(INVOICE_DATE, raw);

      JSONObject header = header(build(extraction));

      assertTrue(header.isNull("invoiceDate"), String.valueOf(raw));
    }
  }

  @Test
  @DisplayName("the invoice date is handed to the tax lookup, and null when it could not be read")
  void theDateReachesTheTaxLookup() throws Exception {
    build(extraction());
    JSONObject undated = extraction();
    undated.put(INVOICE_DATE, "someday");
    build(undated);

    assertEquals("2026-10-30", lookups.taxDates.get(0));
    assertNull(lookups.taxDates.get(1));
  }

  // ---------------------------------------------------------------- printed currency (ETP-6051)

  private static final OcrLookups.DocCurrency EUR = new OcrLookups.DocCurrency("EUR-ID", "EUR", "€", 2);
  private static final OcrLookups.DocCurrency USD = new OcrLookups.DocCurrency("USD-ID", "USD", "$", 2);
  private static final OcrLookups.DocCurrency CAD = new OcrLookups.DocCurrency("CAD-ID", "CAD", "$", 2);

  private JSONObject withCurrency(Object code, Object raw) throws Exception {
    JSONObject extraction = extraction();
    if (code != null) {
      extraction.put("currency", code);
    }
    if (raw != null) {
      extraction.put("currency_raw", raw);
    }
    lookups.currency = java.util.Optional.of(EUR);
    return header(new InboxMatcher(lookups, "ROW-ORG", () -> false).build(extraction));
  }

  @Test
  @DisplayName("a printed ISO code that resolves is the currency, source printed, vendor default not used")
  void aPrintedResolvedCodeWins() throws Exception {
    lookups.currenciesByCode.put("USD", USD);

    JSONObject header = withCurrency("usd", "US$");

    assertEquals("USD-ID", header.getString("currencyId"));
    assertEquals("printed", header.getString("currencySource"));
    assertEquals("US$", header.getString("currencyRaw"));
    assertFalse(header.has("currencyUnavailable"));
    assertEquals(List.of("USD"), lookups.codeAsks);
    assertTrue(lookups.currencyAsks.isEmpty(), "the vendor default was not needed");
  }

  @Test
  @DisplayName("a printed ISO code that is not a tenant currency keeps the default, flagged unavailable")
  void anUnresolvedCodeFallsBackAndIsFlagged() throws Exception {
    JSONObject header = withCurrency("CHF", "CHF");

    assertEquals("EUR-ID", header.getString("currencyId"));
    assertEquals("default", header.getString("currencySource"));
    assertEquals("CHF", header.getString("currencyUnavailable"));
  }

  @Test
  @DisplayName("an unresolved code wins over the symbol: the symbol is never asked")
  void anUnresolvedCodeIsNotRescuedByTheSymbol() throws Exception {
    lookups.currenciesBySymbolMap.put("$", List.of(USD));

    JSONObject header = withCurrency("CHF", "$");

    assertEquals("CHF", header.getString("currencyUnavailable"));
    assertEquals("default", header.getString("currencySource"));
    assertEquals("EUR-ID", header.getString("currencyId"));
    assertTrue(lookups.symbolAsks.isEmpty());
    assertFalse(notices(new InboxMatcher(lookups, null, () -> false).build(extractionWith("CHF", "$")))
        .contains("currency_symbol_ambiguous"));
  }

  private JSONObject extractionWith(String code, String raw) throws Exception {
    return extraction().put("currency", code).put("currency_raw", raw);
  }

  @Test
  @DisplayName("code and symbol both printed: the code wins and the symbol is not looked up")
  void theCodeWinsOverTheSymbol() throws Exception {
    lookups.currenciesByCode.put("USD", USD);
    lookups.currenciesBySymbolMap.put("€", List.of(EUR));

    JSONObject header = withCurrency("USD", "€");

    assertEquals("USD-ID", header.getString("currencyId"));
    assertEquals("€", header.getString("currencyRaw"));
    assertTrue(lookups.symbolAsks.isEmpty());
  }

  @Test
  @DisplayName("a symbol only: one match is printed, with the row organization asked")
  void aUniqueSymbolIsPrinted() throws Exception {
    lookups.currenciesBySymbolMap.put("$", List.of(USD));

    JSONObject header = withCurrency(null, "$");

    assertEquals("USD-ID", header.getString("currencyId"));
    assertEquals("printed", header.getString("currencySource"));
    assertEquals(List.of("ROW-ORG"), lookups.symbolOrganizations);
    assertTrue(lookups.codeAsks.isEmpty());
  }

  @Test
  @DisplayName("a symbol with several or no matches: notice, default currency, source default")
  void anAmbiguousOrUnknownSymbolFallsBackWithANotice() throws Exception {
    lookups.currenciesBySymbolMap.put("$", List.of(USD, CAD));
    lookups.currency = java.util.Optional.of(EUR);
    for (String symbol : new String[] { "$", "kr" }) {
      JSONObject extraction = extraction().put("currency_raw", symbol);
      JSONObject document = new InboxMatcher(lookups, null, () -> false).build(extraction);

      assertTrue(notices(document).contains("currency_symbol_ambiguous"), symbol);
      assertEquals("EUR-ID", header(document).getString("currencyId"));
      assertEquals("default", header(document).getString("currencySource"));
      assertEquals(symbol, header(document).getString("currencyRaw"));
    }
  }

  @Test
  @DisplayName("no printed currency: source default, no raw, no notice, nothing asked")
  void noPrintedCurrencyIsTheDefault() throws Exception {
    JSONObject extraction = extraction();
    lookups.currency = java.util.Optional.of(EUR);
    JSONObject document = new InboxMatcher(lookups, null, () -> false).build(extraction);

    JSONObject header = header(document);
    assertEquals("default", header.getString("currencySource"));
    assertFalse(header.has("currencyRaw"));
    assertFalse(header.has("currencyUnavailable"));
    assertFalse(notices(document).contains("currency_symbol_ambiguous"));
    assertTrue(lookups.codeAsks.isEmpty());
    assertTrue(lookups.symbolAsks.isEmpty());
  }

  // ---------------------------------------------------------------- the global discount (ETP-6361)

  private JSONObject withDiscount(Object percent, Object amount) throws Exception {
    JSONObject extraction = extraction().put(TOTAL, JSONObject.NULL);
    extraction.put("global_discount_percent", percent).put("global_discount_amount", amount);
    return build(extraction);
  }

  @Test
  @DisplayName("a printed global discount percent is stored in the header and the total follows it")
  void aPrintedPercentIsStored() throws Exception {
    JSONObject document = withDiscount(10, JSONObject.NULL);

    assertEquals(10.0, header(document).getDouble("discount"), 0.0);
    assertEquals(108.9, header(document).getDouble(TOTAL_AMOUNT), 0.0, "100 - 10 + 21 % of 90");
  }

  @Test
  @DisplayName("a printed global discount amount becomes a percent of the net of the lines")
  void aPrintedAmountBecomesAPercent() throws Exception {
    JSONObject document = withDiscount(JSONObject.NULL, 12.5);

    assertEquals(12.5, header(document).getDouble("discount"), 0.0001, "12.5 of a net of 100");
  }

  @Test
  @DisplayName("the percent wins when the document printed both, and four decimals are kept")
  void thePercentWinsAndKeepsFourDecimals() throws Exception {
    assertEquals(7.0, header(withDiscount(7, 50)).getDouble("discount"), 0.0);
    assertEquals(33.3333, header(withDiscount(JSONObject.NULL, 33.33333)).getDouble("discount"),
        0.00001);
  }

  @Test
  @DisplayName("no discount, a zero one, or an amount with no lines to compare to stores nothing")
  void noDiscountStoresNothing() throws Exception {
    assertFalse(header(withDiscount(JSONObject.NULL, JSONObject.NULL)).has("discount"));
    assertFalse(header(withDiscount(0, 0)).has("discount"));

    JSONObject noLines = extraction().put(TOTAL, JSONObject.NULL)
        .put(LINE_ITEMS, new JSONArray()).put("global_discount_amount", 10);
    assertFalse(header(build(noLines)).has("discount"));
  }

  @Test
  @DisplayName("a discount out of range is kept as read so a person looks at it")
  void anOutOfRangeDiscountIsKept() throws Exception {
    assertEquals(150.0, header(withDiscount(150, JSONObject.NULL)).getDouble("discount"), 0.0);
    assertEquals(-5.0, header(withDiscount(-5, JSONObject.NULL)).getDouble("discount"), 0.0);
  }

  @Test
  @DisplayName("a printed total stays as printed even when a discount is stored")
  void aPrintedTotalIsNotRecomputed() throws Exception {
    JSONObject extraction = extraction().put("global_discount_percent", 10);

    JSONObject document = build(extraction);

    assertEquals(121.0, header(document).getDouble(TOTAL_AMOUNT), 0.0);
    assertEquals(10.0, header(document).getDouble("discount"), 0.0);
  }

  // ---------------------------------------------------------------- structured address (ETP-6361)

  private JSONObject extractedWith(boolean structured, String address, String postal, String city)
      throws Exception {
    JSONObject extraction = extraction().put("vendor_address", address)
        .put("vendor_postal_code", postal).put("vendor_city", city);
    JSONObject document = new InboxMatcher(lookups, "ROW-ORG", () -> structured).build(extraction);
    return header(document).getJSONObject(VENDOR).getJSONObject("extracted");
  }

  @Test
  @DisplayName("structured address ON: the OCR line is split into street, number and building name")
  void theStructuredFlagSplitsTheOcrAddress() throws Exception {
    JSONObject extracted = extractedWith(true, "Calle Mayor 10, 2ºB", "28001", "Madrid");

    assertEquals("Calle Mayor", extracted.getString("address"));
    assertEquals("10", extracted.getString("buildingNumber"));
    assertEquals("2ºB", extracted.getString("buildingName"));
    assertEquals("28001", extracted.getString("postalCode"));
    assertEquals("Madrid", extracted.getString("city"));
  }

  @Test
  @DisplayName("structured address ON: a plain street and number seeds no building name; locality is stripped")
  void theStructuredFlagSeedsOnlyWhatTheSplitFinds() throws Exception {
    JSONObject plain = extractedWith(true, "Calle Alcalá 120, 28009 Madrid", "28009", "Madrid");
    JSONObject noNumber = extractedWith(true, "Polígono Industrial Norte", "28001", "Madrid");

    assertEquals("Calle Alcalá", plain.getString("address"));
    assertEquals("120", plain.getString("buildingNumber"));
    assertFalse(plain.has("buildingName"));
    assertEquals("Polígono Industrial Norte", noNumber.getString("address"));
    assertFalse(noNumber.has("buildingNumber"));
    assertFalse(noNumber.has("buildingName"));
  }

  @Test
  @DisplayName("ETP-6843 CP-19: a kilometre line seeds no building number, with the structured flag on or off")
  void aKilometreLineSeedsNoBuildingNumber() throws Exception {
    for (boolean structured : new boolean[] { true, false }) {
      JSONObject extracted = extractedWith(structured, "Ruta Provincial 15 km 29,5", "5507", "Agrelo");

      assertEquals("Ruta Provincial 15 km 29,5", extracted.getString("address"), "flag " + structured);
      assertFalse(extracted.has("buildingNumber"), "flag " + structured);
      assertFalse(extracted.has("buildingName"), "flag " + structured);
    }
  }

  @Test
  @DisplayName("structured address ON with a blank line: nothing is split or seeded")
  void aBlankAddressIsNotSplit() throws Exception {
    JSONObject extracted = extractedWith(true, "", "28001", "Madrid");

    assertEquals("", extracted.getString("address"));
    assertFalse(extracted.has("buildingNumber"));
    assertFalse(extracted.has("buildingName"));
  }

  @Test
  @DisplayName("structured address OFF: the OCR line stays as it was read")
  void theFlatLayoutKeepsTheSingleLine() throws Exception {
    JSONObject extracted = extractedWith(false, "Calle Mayor 10, 2ºB", "28001", "Madrid");

    assertEquals("Calle Mayor 10, 2ºB", extracted.getString("address"));
    assertFalse(extracted.has("buildingNumber"));
    assertFalse(extracted.has("buildingName"));
  }

  @Test
  @DisplayName("withStructuredAddress fixes the decision whatever the original supplier says")
  void withStructuredAddressFixesTheDecision() throws Exception {
    InboxMatcher flagOff = new InboxMatcher(lookups, "ROW-ORG", () -> false);
    InboxMatcher flagOn = new InboxMatcher(lookups, "ROW-ORG", () -> true);

    assertFalse(flagOff.structuredAddress());
    assertTrue(flagOn.structuredAddress());
    assertTrue(flagOff.withStructuredAddress(true).structuredAddress());
    assertFalse(flagOn.withStructuredAddress(false).structuredAddress());

    JSONObject split = header(flagOff.withStructuredAddress(true).build(extraction().put("vendor_address",
        "Calle Mayor 10"))).getJSONObject(VENDOR).getJSONObject("extracted");
    JSONObject flat = header(flagOn.withStructuredAddress(false).build(extraction().put("vendor_address",
        "Calle Mayor 10"))).getJSONObject(VENDOR).getJSONObject("extracted");
    assertEquals("Calle Mayor", split.getString("address"));
    assertEquals("10", split.getString("buildingNumber"));
    assertEquals("Calle Mayor 10", flat.getString("address"));
  }
}
