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

/**
 * The shape of the {@code CURRENT_DATA} document of the invoice inbox (ETP-6048): header, lines and
 * the states of their matching, as one JSON object. These names are the contract between the worker
 * that builds it ({@link InboxMatcher}), the validator and the review panel that edits it later.
 *
 * <p>Everything read from the document is untrusted text kept as data; the document carries codes
 * (states, {@code missing}, {@code notices}), never sentences, and the UI translates them.</p>
 */
public final class InboxDocument {

  /** Version of the document layout. */
  public static final int VERSION = 1;

  public static final String K_VERSION = "version";
  public static final String K_HEADER = "header";
  public static final String K_LINES = "lines";
  public static final String K_VALIDATION = "validation";
  public static final String K_NOTICES = "notices";

  public static final String K_VENDOR = "vendor";
  public static final String K_STATE = "state";
  public static final String K_MATCHED_BY = "matchedBy";
  public static final String K_ID = "id";
  public static final String K_NAME = "name";
  public static final String K_CANDIDATES = "candidates";
  public static final String K_EXTRACTED = "extracted";
  public static final String K_ADDRESS_STATE = "addressState";
  public static final String K_LOCATION_ID = "locationId";
  /**
   * ETP-6843 CP-01: the address a linked vendor that has no active location at all would be created
   * with at confirm, as the keys of {@code vendor.extracted} (address, address2, postalCode, city,
   * country, countryName, region, regionName, buildingNumber, buildingName); present only while
   * the vendor has none, edited by the {@code linkedVendorAddress} operation.
   */
  public static final String K_ADDRESS_DRAFT = "addressDraft";
  /** Read-time only (never stored): whether a linked vendor's address can be created at confirm. */
  public static final String K_ADDRESS_CREATABLE = "addressCreatable";
  /** Read-time only (never stored): why a linked vendor has no usable address, see {@code A_KIND_*}. */
  public static final String K_ADDRESS_MISSING_KIND = "addressMissingKind";
  /** {@code addressMissingKind}: the vendor has no active location at all. */
  public static final String A_KIND_NO_LOCATION = "noLocation";
  /** {@code addressMissingKind}: the vendor has active locations but none is a bill-to one. */
  public static final String A_KIND_NOT_BILL_TO = "notBillTo";
  public static final String K_TAX_ID = "taxId";

  public static final String K_DOCUMENT_NO = "documentNo";
  public static final String K_INVOICE_DATE = "invoiceDate";
  public static final String K_INVOICE_DATE_RAW = "invoiceDateRaw";
  public static final String K_TOTAL_AMOUNT = "totalAmount";
  public static final String K_TOTAL_SOURCE = "totalSource";
  public static final String K_DUPLICATE = "duplicate";
  public static final String K_INVOICES = "invoices";
  public static final String K_INBOX = "inbox";
  public static final String K_RECEIVER = "receiver";
  public static final String K_CHECK = "check";
  public static final String K_ORG_TAX_ID = "orgTaxId";

  public static final String K_INDEX = "index";
  public static final String K_DESCRIPTION = "description";
  public static final String K_QUANTITY = "quantity";
  /**
   * Line key (ETP-6051): {@code true} on a line the user added with {@code addLine}, never on a
   * line the OCR read. Written only by the server; a line without it (every legacy document, every
   * OCR line) is an OCR line. It selects the lines whose product is priced from the price list.
   */
  public static final String K_MANUAL = "manual";
  public static final String K_UNIT_PRICE = "unitPrice";
  public static final String K_TAX_RATE = "taxRate";
  public static final String K_TAX_LABEL = "taxLabel";
  public static final String K_PRODUCT = "product";
  public static final String K_TAX = "tax";
  public static final String K_SIMILARITY = "similarity";
  /**
   * Product key (ETP-6364): {@code "similar"} when the history link was made through a NEAR booked text,
   * not an identical one (history by proximity). Absent for every other link. The MCP review renders the
   * same key and value.
   */
  public static final String K_HISTORY_MATCH = "historyMatch";
  public static final String HISTORY_MATCH_SIMILAR = "similar";
  public static final String K_RATE = "rate";
  /** Line key (ETP-6050): the discount of the line, percent 0-100; absent means 0. */
  public static final String K_DISCOUNT = "discount";
  /** Tax key (ETP-6050): {@code D} (tax on the sum per rate) or {@code L} (tax per line), as {@code C_Tax.DocTaxAmount}. */
  public static final String K_DOC_TAX_AMOUNT = "docTaxAmount";
  /** Header key (ETP-6050): the id of the document currency. */
  public static final String K_CURRENCY_ID = "currencyId";
  /**
   * Header key (ETP-6051): where the currency came from, one of {@link #CURRENCY_PRINTED},
   * {@link #CURRENCY_MANUAL} or {@link #CURRENCY_DEFAULT}.
   */
  public static final String K_CURRENCY_SOURCE = "currencySource";
  /**
   * Header key (ETP-6051): the currency exactly as printed on the document (symbol or code),
   * display only.
   */
  public static final String K_CURRENCY_RAW = "currencyRaw";
  /**
   * Header key (ETP-6051): the ISO code the document printed that is not an active currency of
   * the tenant.
   */
  public static final String K_CURRENCY_UNAVAILABLE = "currencyUnavailable";
  /** Currency source: the currency the document printed. */
  public static final String CURRENCY_PRINTED = "printed";
  /** Currency source: chosen by the user in the review panel. */
  public static final String CURRENCY_MANUAL = "manual";
  /** Currency source: the organization / client default. */
  public static final String CURRENCY_DEFAULT = "default";
  /** Header key (ETP-6890): the payment method of the invoice, {@code {id, name}} or null. */
  public static final String K_PAYMENT_METHOD = "paymentMethod";
  /**
   * Header key (ETP-6890): where the payment method came from, one of the {@code PM_*} values; null
   * when the document has no method.
   */
  public static final String K_PAYMENT_METHOD_SOURCE = "paymentMethodSource";
  /** Header key (ETP-6890): the method text read from the document, display only. */
  public static final String K_PAYMENT_METHOD_RAW = "paymentMethodRaw";
  /** Header key (ETP-6890): the methods the printed text matched when it matched several. */
  public static final String K_PAYMENT_METHOD_CANDIDATES = "paymentMethodCandidates";
  /**
   * Header marker (ETP-6890): the person cleared the method on purpose. Present only while the
   * method stays cleared; it keeps the chain from refilling it (reprocess, vendor change).
   */
  public static final String K_PAYMENT_METHOD_CLEARED = "paymentMethodCleared";
  /** Payment method source: the method the document printed. */
  public static final String PM_PRINTED = "printed";
  /** Payment method source: the last three confirmed purchase invoices of the vendor share it. */
  public static final String PM_HISTORY = "history";
  /** Payment method source: the vendor card. */
  public static final String PM_VENDOR = "vendor";
  /** Payment method source: the system default of the purchase invoice. */
  public static final String PM_DEFAULT = "default";
  /** Payment method source: a guess by whole-text similarity to one method name (ETP-6890). */
  public static final String PM_SIMILAR = "similar";
  /** Header key (ETP-6890): the whole-text similarity percent of a method chosen by similarity. */
  public static final String K_PAYMENT_METHOD_SIMILARITY = "paymentMethodSimilarity";
  /** Header key (ETP-6890): {@code [{id, name, similarity}]}, best first, for the one selector. */
  public static final String K_PAYMENT_METHOD_SUGGESTIONS = "paymentMethodSuggestions";
  /** Payment method source: chosen (or cleared) by the user in the review panel. */
  public static final String PM_MANUAL = "manual";
  /** Notice code (ETP-6051): the printed currency symbol matches none or several currencies. */
  public static final String N_CURRENCY_SYMBOL_AMBIGUOUS = "currency_symbol_ambiguous";
  /** Product key (ETP-6050): the data of the product to create, {@code state = new}. */
  public static final String K_NEW = "new";
  public static final String K_CATEGORY_ID = "categoryId";
  public static final String K_CATEGORY = "category";
  public static final String K_UOM_ID = "uomId";
  public static final String K_UOM = "uom";
  /**
   * Line key (ETP-6051): the unit of measure the line printed, exactly as the OCR read it (raw,
   * display only); absent when the line printed none. {@code EXTRACTED_DATA} keeps it as
   * {@code unit}; this copy lets a later {@code newProduct} pre-fill the unit without the extraction.
   */
  public static final String K_UNIT_PRINTED = "unitPrinted";
  /** {@code new} key (ETP-6051): where {@code categoryId} came from, one of the {@code SRC_*} values. */
  public static final String K_CATEGORY_SOURCE = "categorySource";
  /** {@code new} key (ETP-6051): where {@code uomId} came from, one of the {@code SRC_*} values. */
  public static final String K_UOM_SOURCE = "uomSource";
  /** Source of a pre-filled value of a new product: the unit printed on the line. */
  public static final String SRC_OCR = "ocr";
  /** Source of a pre-filled value of a new product: the tenant's default (unit or category). */
  public static final String SRC_DEFAULT = "default";
  /** Source of a value of a new product: chosen by the user. */
  public static final String SRC_MANUAL = "manual";

  public static final String K_VALID = "valid";
  public static final String K_MISSING = "missing";

  /** {@code matchedBy} value of a vendor or product the user chose (ETP-6050). */
  public static final String MATCHED_MANUAL = "manual";

  /**
   * {@code matchedBy} value of a product the OCR picked as the best of several doubtful candidates
   * (ETP-6051): it is linked, so the line is complete, but the user did not choose it. Choosing
   * another candidate replaces it (and marks the document adjusted); choosing the same one changes
   * nothing.
   */
  public static final String MATCHED_SUGGESTED = "suggested";
  public static final String MATCHED_HISTORY = "history";
  /** {@code matchedBy} value of a product whose name is the description's own (accents and case aside). */
  public static final String MATCHED_EXACT = "exact";
  /**
   * {@code matchedBy} value of a VENDOR the matcher linked by whole-name similarity (ETP-6361): the best
   * candidate from 70 %. Never produced for a product (those are {@code exact}, {@code suggested},
   * {@code history} or {@code manual}).
   */
  public static final String MATCHED_SIMILARITY = "similarity";

  /** Notice code: the document carries a number already in another inbox document. */
  public static final String N_DUPLICATE_IN_INBOX = "duplicate_in_inbox";
  /** Notice code: the duplicate lookup could not be made. */
  public static final String N_DUPLICATE_CHECK_UNKNOWN = "duplicate_check_unknown";
  /** Notice code: the linked vendor has no address. */
  public static final String N_VENDOR_ADDRESS_MISSING = "vendor_address_missing";

  /**
   * Most candidate vendors the matcher keeps for an {@code ambiguous} vendor. A stored count equal to it means
   * "at least this many" (the list shows "10+ Coincidencias", ETP-6361).
   */
  public static final int VENDOR_CANDIDATE_LIMIT = 10;

  /** Matching state: matched with certainty to an existing record. */
  public static final String S_LINKED = "linked";
  /** Matching state: several or doubtful records, the user decides. */
  public static final String S_AMBIGUOUS = "ambiguous";
  /** Matching state: nothing matches, a record would be created. */
  public static final String S_NEW = "new";
  /** Matching state: nothing to match with (no name, no id). */
  public static final String S_NONE = "none";

  /** Tax state: a tax of the printed rate was found for the vendor's address. */
  public static final String T_RESOLVED = "resolved";
  /** Tax state: depends on a vendor address that is not known yet. */
  public static final String T_PENDING_VENDOR = "pending_vendor";
  /** Tax state: the address is known but no purchase tax has the rate. */
  public static final String T_NO_TAX_AT_RATE = "no_tax_at_rate";
  /** Tax state: the lookup could not be made. */
  public static final String T_UNKNOWN = "unknown";

  /** Duplicate state: no existing document with the same vendor and number. */
  public static final String D_NONE = "none";
  /** Duplicate state: at least one existing document. */
  public static final String D_FOUND = "found";
  /** Duplicate state: the lookup could not be made. */
  public static final String D_UNKNOWN = "unknown";

  /** Address state: the matched vendor has an address. */
  public static final String A_PRESENT = "PRESENT";
  /** Address state: the matched vendor has no address. */
  public static final String A_MISSING = "MISSING";
  /** Address state: no vendor matched, or the lookup could not be made. */
  public static final String A_UNKNOWN = "UNKNOWN";

  /** Source of the total: printed on the document. */
  public static final String TOTAL_PRINTED = "printed";
  /** Source of the total: computed from the lines. */
  public static final String TOTAL_LINES = "lines";

  /** Most characters of a document number the target column holds. */
  public static final int MAX_DOCUMENT_NO = 20;

  private InboxDocument() {
  }
}
