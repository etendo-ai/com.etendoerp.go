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

package com.etendoerp.go.schemaforge.ocr;

import static com.etendoerp.go.schemaforge.ocr.InboxDocument.A_UNKNOWN;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.D_FOUND;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.D_NONE;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.D_UNKNOWN;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_ADDRESS_STATE;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_CHECK;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_CURRENCY_ID;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_CURRENCY_RAW;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_CURRENCY_SOURCE;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_CURRENCY_UNAVAILABLE;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.CURRENCY_DEFAULT;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.CURRENCY_PRINTED;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.N_CURRENCY_SYMBOL_AMBIGUOUS;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_DISCOUNT;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_DOCUMENT_NO;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_DUPLICATE;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_EXTRACTED;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_HEADER;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_ID;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_INVOICES;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_INVOICE_DATE;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_INVOICE_DATE_RAW;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_LINES;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_LOCATION_ID;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_NAME;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_NOTICES;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_ORG_TAX_ID;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_RECEIVER;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_STATE;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_TAX_ID;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_TOTAL_AMOUNT;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_TOTAL_SOURCE;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_VENDOR;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_VERSION;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.S_LINKED;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.S_NONE;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.TOTAL_LINES;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.TOTAL_PRINTED;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.VERSION;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.common.GoAccountResolver;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.Address;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.AddressState;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.Duplicate;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.Duplicates;
import com.etendoerp.go.schemaforge.util.AddressLineSplitter;
import com.etendoerp.go.schemaforge.util.StructuredAddressComposer;

/**
 * Builds the {@code CURRENT_DATA} document of the invoice inbox from a sanitized extraction
 * (ETP-6048): vendor, lines, duplicate, receiver, date and total, all matched without asking anyone.
 * It reads through {@link OcrLookups} only, so it names no document type; the caller binds the
 * lookups of the type. The validation block is not written here ({@code InvoiceInboxValidator}).
 *
 * <p>A document addressed to another company ({@link ReceiverTaxIdCheck.Status#MISMATCH}) is not
 * matched at all: only what was read is kept, with the receiver block that explains why.</p>
 */
public final class InboxMatcher {

  private static final int TWO_DECIMALS = 2;
  /** Decimals of a discount percent (as a line's). */
  private static final int DISCOUNT_SCALE = 4;

  private static final String K_ADDRESS = "address";
  private static final String K_POSTAL_CODE = "postalCode";
  private static final String K_CITY = "city";
  private static final String K_BUILDING_NUMBER = "buildingNumber";
  private static final String K_BUILDING_NAME = "buildingName";

  private final OcrLookups lookups;
  private final String organizationId;
  private final BooleanSupplier structuredAddress;

  /**
   * Creates the matcher for the session's current organization.
   *
   * @param lookups the lookups of the document type
   */
  public InboxMatcher(OcrLookups lookups) {
    this(lookups, null);
  }

  /**
   * Creates the matcher.
   *
   * @param lookups        the lookups of the document type
   * @param organizationId the organization of the document, which decides the default category of a
   *                       new product ({@code null}: the session's current one)
   */
  public InboxMatcher(OcrLookups lookups, String organizationId) {
    this(lookups, organizationId, InboxMatcher::structuredAddressOfCurrentAccount);
  }

  /**
   * Creates the matcher with an explicit structured-address decision (tests).
   *
   * @param lookups           the lookups of the document type
   * @param organizationId    see {@link #InboxMatcher(OcrLookups, String)}
   * @param structuredAddress whether a new vendor's address line is split into street, number and
   *                          building name, asked once per {@link #build}
   */
  InboxMatcher(OcrLookups lookups, String organizationId, BooleanSupplier structuredAddress) {
    this.lookups = lookups;
    this.organizationId = organizationId;
    this.structuredAddress = structuredAddress;
  }

  /**
   * Whether this matcher splits a new vendor's address line (the structured-address decision).
   *
   * @return {@code true} when the line is split into street, number and building name
   */
  public boolean structuredAddress() {
    return structuredAddress.getAsBoolean();
  }

  /**
   * The same matcher with the structured-address decision fixed. A reprocess uses it to build the
   * previous reading in both layouts, so a stored vendor of either shape is told from an edit
   * ({@code InvoiceInboxReprocessMerge}).
   *
   * @param on whether the address line is split
   * @return a matcher over the same lookups and organization
   */
  public InboxMatcher withStructuredAddress(boolean on) {
    return new InboxMatcher(lookups, organizationId, () -> on);
  }

  /**
   * Whether the {@code structured-address-for-sepa} flag is on for the account of the user whose
   * context the worker runs in ({@code InvoiceInboxProcessor} sets the context of the user who owns
   * the document before it matches). The same account the review form resolves the flag for, in the
   * usual case of one person reviewing their own inbox; the flag is evaluated per account, so it
   * needs no request. Any failure is off: the address then stays as the single line it was read.
   */
  private static boolean structuredAddressOfCurrentAccount() {
    try {
      return StructuredAddressComposer.isEnabled(GoAccountResolver.currentAccountEmail());
    } catch (RuntimeException e) {
      return false;
    }
  }

  /**
   * Builds the document.
   *
   * @param extraction the sanitized payload of the extraction
   * @return the inbox document, version {@value InboxDocument#VERSION}
   * @throws JSONException when an object cannot be built
   */
  public JSONObject build(JSONObject extraction) throws JSONException {
    List<String> notices = new ArrayList<>();
    JSONObject header = new JSONObject();
    JSONObject extracted = extractedVendor(extraction);
    ReceiverTaxIdCheck.Result receiver = checkReceiver(extraction);
    header.put(K_RECEIVER, receiverJson(receiver, notices));
    JSONArray lines = new JSONArray();
    if (receiver.getStatus() == ReceiverTaxIdCheck.Status.MISMATCH) {
      header.put(K_VENDOR, new JSONObject().put(K_STATE, S_NONE).put(K_EXTRACTED, extracted));
    } else {
      lines = matchBody(extraction, extracted, header, notices);
    }
    putHeaderScalars(header, extraction, lines, notices);
    return new JSONObject().put(K_VERSION, VERSION).put(K_HEADER, header).put(K_LINES, lines)
        .put(K_NOTICES, new JSONArray(notices));
  }

  private JSONArray matchBody(JSONObject extraction, JSONObject extracted, JSONObject header,
      List<String> notices) throws JSONException {
    JSONObject vendor = new InboxVendorMatcher(lookups).match(OcrJson.str(extracted, K_NAME),
        OcrJson.str(extracted, K_TAX_ID));
    vendor.put(K_EXTRACTED, extracted);
    String locationId = addressOf(vendor, notices);
    header.put(K_VENDOR, vendor);
    String documentNo = OcrJson.str(extraction, "document_no");
    header.put(K_DUPLICATE, duplicate(vendor, documentNo, notices));
    String date = isoDate(extraction);
    String vendorId = S_LINKED.equals(vendor.optString(K_STATE)) ? vendor.optString(K_ID) : null;
    return new InboxLineMatcher(lookups, organizationId)
        .review(extraction.optJSONArray(OcrDocType.LINES_KEY), vendorId, locationId, date);
  }

  private JSONObject extractedVendor(JSONObject extraction) throws JSONException {
    JSONObject issuer = extraction.optJSONObject("issuer");
    String name = OcrJson.str(extraction, "vendor_name");
    String taxId = OcrJson.str(issuer, "tax_id_raw");
    JSONObject vendor = new JSONObject().put(K_NAME, OcrJson.filled(name) ? name : OcrJson.str(issuer, K_NAME))
        .put(K_TAX_ID, OcrJson.filled(taxId) ? taxId : OcrJson.str(extraction, "tax_id"))
        .put("address", OcrJson.str(extraction, "vendor_address"))
        .put("postalCode", OcrJson.str(extraction, "vendor_postal_code"))
        .put("city", OcrJson.str(extraction, "vendor_city"))
        .put("country", OcrJson.str(extraction, "vendor_country"))
        .put("email", OcrJson.str(extraction, "vendor_email"))
        .put("phone", OcrJson.str(extraction, "vendor_phone"));
    if (structuredAddress.getAsBoolean()) {
      splitStructuredAddress(vendor);
    }
    InboxTaxIdKey.seed(lookups, vendor);
    return vendor;
  }

  /**
   * ETP-6361: with the structured-address flag on, the form of a new vendor has a street, a building
   * number and a building name field, while the OCR reads one printed line. The line is split here, once,
   * when the document is built, so the form already shows (and the person can edit) what will be
   * saved. The number and the floor/door fragment are seeded only when the split finds them; a line it
   * cannot split stays whole in the street. The postal code and city read separately are stripped from
   * the end of the line when they repeat there. See {@link AddressLineSplitter}.
   */
  private static void splitStructuredAddress(JSONObject vendor) throws JSONException {
    String line = vendor.optString(K_ADDRESS, "");
    if (!OcrJson.filled(line)) {
      return;
    }
    AddressLineSplitter.Parts parts = AddressLineSplitter.split(line,
        vendor.optString(K_POSTAL_CODE, ""), vendor.optString(K_CITY, ""));
    vendor.put(K_ADDRESS, parts.street());
    if (!parts.number().isEmpty()) {
      vendor.put(K_BUILDING_NUMBER, parts.number());
    }
    if (!parts.detail().isEmpty()) {
      vendor.put(K_BUILDING_NAME, parts.detail());
    }
  }

  /** Address of a linked vendor; writes its state into the vendor block and returns the location. */
  private String addressOf(JSONObject vendor, List<String> notices) throws JSONException {
    if (!S_LINKED.equals(vendor.optString(K_STATE))) {
      vendor.put(K_ADDRESS_STATE, A_UNKNOWN).put(K_LOCATION_ID, JSONObject.NULL);
      return null;
    }
    Address address = lookups.vendorAddress(vendor.getString(K_ID));
    vendor.put(K_ADDRESS_STATE, address.state().name());
    boolean present = address.state() == AddressState.PRESENT;
    vendor.put(K_LOCATION_ID, present ? address.locationId() : JSONObject.NULL);
    if (address.state() == AddressState.MISSING) {
      notices.add("vendor_address_missing");
      offerAddressDraft(vendor);
    }
    return present ? address.locationId() : null;
  }

  /**
   * ETP-6843 CP-01: a linked vendor with no active location at all gets, when the document prints an
   * address, the draft the confirmation would create it with (see {@link InboxAddressDraft}); a vendor that
   * has locations, none of them a bill-to one, or one whose organization the user cannot write, gets none:
   * nothing is created for it.
   */
  private void offerAddressDraft(JSONObject vendor) throws JSONException {
    JSONObject extracted = vendor.optJSONObject(K_EXTRACTED);
    if (InboxAddressDraft.usable(extracted)
        && !lookups.vendorHasActiveLocation(vendor.optString(K_ID))
        && lookups.vendorOrganizationWritable(vendor.optString(K_ID))) {
      vendor.put(InboxDocument.K_ADDRESS_DRAFT,
          InboxAddressDraft.from(extracted, structuredAddress.getAsBoolean()));
    }
  }

  private JSONObject duplicate(JSONObject vendor, String documentNo, List<String> notices)
      throws JSONException {
    JSONObject out = new JSONObject().put(K_INVOICES, new JSONArray());
    if (!S_LINKED.equals(vendor.optString(K_STATE)) || !OcrJson.filled(documentNo)) {
      return out.put(K_STATE, D_NONE);
    }
    Duplicates found = lookups.duplicates(vendor.getString(K_ID), documentNo);
    if (!found.known()) {
      notices.add("duplicate_check_unknown");
      return out.put(K_STATE, D_UNKNOWN);
    }
    JSONArray invoices = new JSONArray();
    for (Duplicate document : found.documents()) {
      invoices.put(new JSONObject().put(K_ID, document.id())
          .put(K_DOCUMENT_NO, document.documentNo() == null ? "" : document.documentNo()));
    }
    return out.put(K_STATE, invoices.length() > 0 ? D_FOUND : D_NONE).put(K_INVOICES, invoices);
  }

  private ReceiverTaxIdCheck.Result checkReceiver(JSONObject extraction) {
    String receiverId = OcrJson.str(extraction.optJSONObject("receiver"), "tax_id_raw");
    String org = ReceiverTaxIdCheck.clean(receiverId).isEmpty() ? null
        : lookups.organizationTaxId();
    return ReceiverTaxIdCheck.check(extraction, org);
  }

  private static JSONObject receiverJson(ReceiverTaxIdCheck.Result receiver, List<String> notices)
      throws JSONException {
    if (receiver.getStatus() == ReceiverTaxIdCheck.Status.ABSENT) {
      notices.add("receiver_tax_id_absent");
    } else if (receiver.getStatus() == ReceiverTaxIdCheck.Status.NO_ORG_TAX_ID) {
      notices.add("org_tax_id_missing");
    }
    return new JSONObject().put(K_CHECK, receiver.getStatus().code())
        .put(K_TAX_ID, receiver.getReceiverTaxId()).put(K_ORG_TAX_ID, receiver.getOrgTaxId());
  }

  private static String isoDate(JSONObject extraction) {
    String raw = OcrJson.str(extraction, "invoice_date");
    String iso = OcrJson.filled(raw) ? OcrJson.toIsoDate(raw) : "";
    try {
      return iso.isEmpty() ? null : java.time.LocalDate.parse(iso).toString();
    } catch (java.time.format.DateTimeParseException e) {
      return null;
    }
  }

  private void putHeaderScalars(JSONObject header, JSONObject extraction, JSONArray lines,
      List<String> notices) throws JSONException {
    BigDecimal printed = OcrJson.decimal(extraction, "total_amount");
    // A printed total is any non-zero number, whatever its sign: a purchase invoice can be a credit
    // document. Zero or absent means the document printed none.
    boolean usePrinted = printed != null && printed.signum() != 0;
    InboxTaxModes.stamp(lines, lookups);
    JSONObject vendor = header.optJSONObject(K_VENDOR);
    String vendorId = vendor != null && S_LINKED.equals(vendor.optString(K_STATE))
        ? vendor.optString(K_ID) : null;
    Optional<OcrLookups.DocCurrency> currency = documentCurrency(header, extraction, vendorId,
        notices);
    int scale = currency.map(OcrLookups.DocCurrency::scale).orElse(TWO_DECIMALS);
    if (currency.isPresent()) {
      header.put(K_CURRENCY_ID, currency.get().id());
    }
    BigDecimal discount = globalDiscount(extraction, lines, scale);
    BigDecimal total = usePrinted ? printed : totalOfLines(lines, scale, discount);
    BigDecimal storedTotal = total;
    if (total != null && !usePrinted) {
      storedTotal = total.setScale(scale, RoundingMode.HALF_UP);
    }
    String date = isoDate(extraction);
    header.put(K_DOCUMENT_NO, OcrJson.str(extraction, "document_no"))
        .put(K_INVOICE_DATE, date == null ? JSONObject.NULL : date)
        .put(K_INVOICE_DATE_RAW, OcrJson.str(extraction, "invoice_date"))
        // The PRINTED total is kept exactly as read (a mismatch with the lines is shown, not hidden by
        // rounding); only the computed one is rounded to the currency's scale.
        .put(K_TOTAL_AMOUNT, InboxLineMatcher.number(storedTotal))
        .put(K_TOTAL_SOURCE, usePrinted ? TOTAL_PRINTED : TOTAL_LINES);
    if (discount != null) {
      header.put(K_DISCOUNT, discount.doubleValue());
    }
    if (!header.has(K_DUPLICATE)) {
      header.put(K_DUPLICATE, new JSONObject().put(K_STATE, D_NONE)
          .put(K_INVOICES, new JSONArray()));
    }
  }

  /**
   * The document-level discount as the percent GO stores (ETP-6361), computed here and never by the
   * model: the printed percent when the document printed one, else the printed amount converted
   * ({@code amount / (net of the lines before this discount) x 100}, scale 4, HALF_UP). Zero or
   * absent is no discount ({@code null}); an amount with no net to compare to is ignored. A value
   * outside 0-100 (a percent above 100, a negative one, an amount over the net) is KEPT as read:
   * the validator sends the document to {@code ERROR} so a person looks at it.
   *
   * @param extraction the sanitized extraction
   * @param lines      the matched lines (their net, before the discount, is the base of an amount)
   * @param scale      the decimals of the document currency
   * @return the percent, {@code null} for none
   */
  private static BigDecimal globalDiscount(JSONObject extraction, JSONArray lines, int scale) {
    BigDecimal percent = OcrJson.decimal(extraction, "global_discount_percent");
    if (percent != null && percent.signum() != 0) {
      return percent.setScale(DISCOUNT_SCALE, RoundingMode.HALF_UP);
    }
    BigDecimal amount = OcrJson.decimal(extraction, "global_discount_amount");
    if (amount == null || amount.signum() == 0) {
      return null;
    }
    InvoiceInboxTotals.Totals before = InvoiceInboxTotals.totals(lines, scale);
    if (before == null || before.base().signum() == 0) {
      return null;
    }
    BigDecimal derived = amount.multiply(BigDecimal.valueOf(100)).divide(before.base(),
        DISCOUNT_SCALE, RoundingMode.HALF_UP);
    return derived.signum() == 0 ? null : derived;
  }

  /**
   * The currency of the document (ETP-6051), stamping {@code currencySource}, {@code currencyRaw}
   * and, when the printed ISO code is not a currency of the tenant, {@code currencyUnavailable}.
   * Precedence: (a) the printed ISO code when it is an active currency of the tenant; (b) the
   * printed symbol when exactly one currency the document can use carries it (none or several
   * add the {@value InboxDocument#N_CURRENCY_SYMBOL_AMBIGUOUS} notice); (c) the organization / client
   * default (the vendor infers nothing). A printed code that does not resolve keeps the default currency, flagged.
   */
  private Optional<OcrLookups.DocCurrency> documentCurrency(JSONObject header,
      JSONObject extraction, String vendorId, List<String> notices) throws JSONException {
    String code = OcrJson.str(extraction, "currency").toUpperCase(java.util.Locale.ROOT);
    String raw = OcrJson.str(extraction, "currency_raw");
    if (OcrJson.filled(raw)) {
      header.put(K_CURRENCY_RAW, raw);
    }
    Optional<OcrLookups.DocCurrency> printed = Optional.empty();
    if (OcrJson.filled(code)) {
      printed = lookups.currencyByCode(code);
      if (printed.isEmpty()) {
        header.put(K_CURRENCY_UNAVAILABLE, code);
      }
    } else if (OcrJson.filled(raw)) {
      List<OcrLookups.DocCurrency> bySymbol = lookups.currenciesBySymbol(raw, organizationId);
      if (bySymbol.size() == 1) {
        printed = Optional.of(bySymbol.get(0));
      } else {
        notices.add(N_CURRENCY_SYMBOL_AMBIGUOUS);
      }
    }
    header.put(K_CURRENCY_SOURCE, printed.isPresent() ? CURRENCY_PRINTED : CURRENCY_DEFAULT);
    return printed.isPresent() ? printed : lookups.documentCurrency(vendorId, organizationId);
  }

  /**
   * The total of the lines with the rule of GO's own invoice line ({@link InvoiceInboxTotals}: the
   * discount, the two roundings, tax per rate, and the document's global discount); {@code null} when no
   * line carries quantity and price.
   */
  private static BigDecimal totalOfLines(JSONArray lines, int scale, BigDecimal discount) {
    InvoiceInboxTotals.Totals totals = InvoiceInboxTotals.totals(lines, scale, discount);
    return totals == null ? null : totals.total();
  }
}
