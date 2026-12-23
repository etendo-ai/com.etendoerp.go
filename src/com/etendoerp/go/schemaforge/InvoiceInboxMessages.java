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

import java.util.Map;

import org.apache.commons.lang3.StringUtils;
import org.openbravo.erpCommon.utility.OBMessageUtils;

import com.etendoerp.go.schemaforge.util.NeoLanguage;

/**
 * ETP-6047 — the texts the invoice inbox upload (and, ETP-6049, the discard action) answer with. Each one is an {@code AD_MESSAGE}
 * (key below) translated through {@link OBMessageUtils#messageBD(String)}, with the English text
 * of the AD row as the fallback so an answer is never a bare key when the row is not installed yet.
 * The ETP-6049 discard keys and the ETP-6050 review, apply and mark-reviewed keys have no AD row on purpose: they resolve to
 * the English default here and the SPA translates by {@code error.code}.
 * The Spanish text of the keys listed in {@code messages/neo_hints_es.properties} (ETP-6360) wins over the
 * {@code AD_MESSAGE} text when the request language is Spanish.
 * {@code @name@} placeholders are replaced from the given values.
 */
final class InvoiceInboxMessages {

  static final String DISABLED = "ETGO_InvoiceInboxDisabled";
  static final String NOT_MULTIPART = "ETGO_InvoiceInboxNotMultipart";
  static final String NO_FILES = "ETGO_InvoiceInboxNoFiles";
  static final String TOO_MANY_FILES = "ETGO_InvoiceInboxTooManyFiles";
  static final String REQUEST_TOO_LARGE = "ETGO_InvoiceInboxRequestTooLarge";
  static final String UNSUPPORTED_TYPE = "ETGO_InvoiceInboxUnsupportedType";
  static final String EMPTY_FILE = "ETGO_InvoiceInboxEmptyFile";
  static final String STORE_FAILED = "ETGO_InvoiceInboxStoreFailed";
  private static final String FILE_NAME_PARAM = "fileName";
  static final String ORG_NOT_ALLOWED = "ETGO_InvoiceInboxOrgNotAllowed";
  static final String NOT_FOUND = "ETGO_InvoiceInboxNotFound";
  static final String NOT_DISCARDABLE = "ETGO_InvoiceInboxNotDiscardable";
  static final String DISCARD_ORG_NOT_ALLOWED = "ETGO_InvoiceInboxDiscardOrgNotAllowed";
  static final String PROCESSING = "ETGO_InvoiceInboxProcessing";
  static final String INVALID_REQUEST = "ETGO_InvoiceInboxInvalidRequest";
  static final String MISSING_UPDATED = "ETGO_InvoiceInboxMissingUpdated";
  static final String ACCESS_DENIED = "ETGO_InvoiceInboxAccessDenied";
  static final String NOT_EDITABLE = "ETGO_InvoiceInboxNotEditable";
  static final String NOT_REVIEWABLE = "ETGO_InvoiceInboxNotReviewable";
  static final String STALE_DOCUMENT = "ETGO_InvoiceInboxStaleDocument";
  static final String APPLY_TOO_LARGE = "ETGO_InvoiceInboxApplyTooLarge";
  static final String DOCUMENT_TOO_LARGE = "ETGO_InvoiceInboxDocumentTooLarge";
  static final String INVALID_VALUE = "ETGO_InvoiceInboxInvalidValue";
  static final String LINE_NOT_FOUND = "ETGO_InvoiceInboxLineNotFound";
  static final String TOO_MANY_LINES = "ETGO_InvoiceInboxTooManyLines";
  static final String UNKNOWN_VENDOR = "ETGO_InvoiceInboxUnknownVendor";
  static final String UNKNOWN_PRODUCT = "ETGO_InvoiceInboxUnknownProduct";
  static final String UNKNOWN_CATEGORY = "ETGO_InvoiceInboxUnknownCategory";
  static final String UNKNOWN_UOM = "ETGO_InvoiceInboxUnknownUom";
  static final String UNKNOWN_TAX = "ETGO_InvoiceInboxUnknownTax";
  static final String UNKNOWN_REGION = "ETGO_InvoiceInboxUnknownRegion";
  static final String ADDRESS_NOT_EDITABLE = "ETGO_InvoiceInboxAddressNotEditable";
  static final String VENDOR_ADDRESS_NOT_BILL_TO = "ETGO_InvoiceInboxVendorAddressNotBillTo";
  static final String REGION_COUNTRY_MISMATCH = "ETGO_InvoiceInboxRegionCountryMismatch";
  static final String INVALID_CURRENCY = "ETGO_InvoiceInboxInvalidCurrency";
  static final String NOT_VALID = "ETGO_InvoiceInboxNotValid";
  static final String NOT_CONFIRMABLE = "ETGO_InvoiceInboxNotConfirmable";
  static final String DUPLICATE_INVOICE = "ETGO_InvoiceInboxDuplicateInvoice";
  static final String MISSING_EXCHANGE_RATE = "ETGO_InvoiceInboxMissingExchangeRate";
  static final String VENDOR_ADDRESS_MISSING = "ETGO_InvoiceInboxVendorAddressMissing";
  static final String VENDOR_ADDRESS_INCOMPLETE = "ETGO_InvoiceInboxVendorAddressIncomplete";
  static final String VENDOR_ADDRESS_TOO_LONG = "ETGO_InvoiceInboxVendorAddressTooLong";
  static final String VENDOR_EXISTS = "ETGO_InvoiceInboxVendorExists";
  static final String PRODUCT_EXISTS = "ETGO_InvoiceInboxProductExists";
  static final String CONFIRM_FAILED = "ETGO_InvoiceInboxConfirmFailed";
  static final String CONFIRM_ATTACH_FAILED = "ETGO_InvoiceInboxConfirmAttachFailed";
  static final String CONFIRM_TOTAL_MISMATCH = "ETGO_InvoiceInboxConfirmTotalMismatch";
  static final String CONFIRM_CURRENCY_MISMATCH = "ETGO_InvoiceInboxConfirmCurrencyMismatch";
  static final String CONFIRM_NO_FILE = "ETGO_InvoiceInboxConfirmNoFile";
  static final String PRICE_LIST_TAX_INCLUDED = "ETGO_InvoiceInboxPriceListTaxIncluded";
  static final String CONFIRM_NO_CATEGORY = "ETGO_InvoiceInboxConfirmNoVendorCategory";
  static final String CONFIRM_COMPLETION_ERROR = "ETGO_InvoiceInboxConfirmCompletionError";
  static final String CONFIRM_SEARCH_KEY_EXISTS = "ETGO_InvoiceInboxConfirmSearchKeyExists";
  static final String CONFIRM_PAYMENT_TERM_MISMATCH = "ETGO_InvoiceInboxConfirmPaymentTermMismatch";
  static final String CONFIRM_PAYMENT_METHOD_UNUSABLE = "ETGO_InvoiceInboxConfirmPaymentMethodUnusable";
  static final String DUE_DATE_UNREACHABLE = "ETGO_InvoiceInboxDueDateUnreachable";
  static final String PAYMENT_TERM_INSTALLMENTS = "ETGO_InvoiceInboxPaymentTermInstallments";
  static final String PAYMENT_TERM_OUT_OF_ORG = "ETGO_InvoiceInboxPaymentTermOutOfOrg";
  static final String PAYMENT_NOTE_MIXED = "ETGO_InvoiceInboxPaymentNoteMixed";
  static final String PAYMENT_NOTE_EARLIEST = "ETGO_InvoiceInboxPaymentNoteEarliest";
  static final String PAYMENT_NOTE_APPLIED = "ETGO_InvoiceInboxPaymentNoteApplied";
  static final String INVALID_DISCOUNT = "ETGO_InvoiceInboxInvalidDiscount";
  static final String REPROCESS_INVALID_REQUEST = "ETGO_InvoiceInboxReprocessInvalidRequest";
  static final String REPROCESS_TOO_MANY = "ETGO_InvoiceInboxReprocessTooMany";
  static final String REVIEW_TIME_INVALID_REQUEST = "ETGO_InvoiceInboxReviewTimeInvalidRequest";

  private static final Map<String, String> DEFAULTS = Map.ofEntries(
      Map.entry(DISABLED, "The invoice inbox is not enabled for this user."),
      Map.entry(NOT_MULTIPART,
          "The request must be multipart/form-data with the files in the 'files' part."),
      Map.entry(NO_FILES,
          "No files were uploaded. Send between 1 and @max@ files in the 'files' part."),
      Map.entry(TOO_MANY_FILES, "Too many files: @count@ were sent and the maximum is @max@ per "
          + "upload. Nothing was uploaded."),
      Map.entry(REQUEST_TOO_LARGE, "The upload is too large. Each file can be at most @maxFileMB@ "
          + "MB and the whole upload at most @maxRequestMB@ MB."),
      Map.entry(UNSUPPORTED_TYPE,
          "'@fileName@' is not supported. Accepted types: PDF, JPG, JPEG and PNG."),
      Map.entry(EMPTY_FILE, "'@fileName@' is empty."),
      Map.entry(STORE_FAILED, "'@fileName@' could not be stored. Try again."),
      Map.entry(ORG_NOT_ALLOWED, "Documents cannot be uploaded to the current organization. "
          + "Select an organization you can write to."),
      Map.entry(NOT_FOUND, "The document was not found."),
      Map.entry(NOT_DISCARDABLE, "The document cannot be discarded in status @status@. Only "
          + "documents pending review, with errors or ready to confirm can be discarded."),
      Map.entry(DISCARD_ORG_NOT_ALLOWED,
          "The document belongs to an organization you cannot write to."),
      Map.entry(PROCESSING, "The document is still being read and cannot be opened yet."),
      Map.entry(INVALID_REQUEST, "The request is not valid: it must carry the 'updated' token "
          + "and between 1 and @max@ known operations."),
      Map.entry(MISSING_UPDATED, "The 'updated' token of the document is required."),
      Map.entry(ACCESS_DENIED, "You do not have write access to the invoice inbox."),
      Map.entry(NOT_EDITABLE, "The document cannot be edited in status @status@."),
      Map.entry(NOT_REVIEWABLE, "The document cannot be marked as reviewed in status @status@."),
      Map.entry(STALE_DOCUMENT,
          "The document was changed by someone else. Reload it and try again."),
      Map.entry(APPLY_TOO_LARGE, "The request is too large."),
      Map.entry(DOCUMENT_TOO_LARGE, "The document would be too large to store."),
      Map.entry(INVALID_VALUE, "The value of '@field@' is not valid."),
      Map.entry(LINE_NOT_FOUND, "The line does not exist."),
      Map.entry(TOO_MANY_LINES, "A document can have at most @max@ lines."),
      Map.entry(UNKNOWN_VENDOR, "The vendor does not exist or cannot be used."),
      Map.entry(UNKNOWN_PRODUCT, "The product does not exist or cannot be used."),
      Map.entry(UNKNOWN_CATEGORY, "The product category does not exist or cannot be used."),
      Map.entry(UNKNOWN_UOM, "The unit of measure does not exist or cannot be used."),
      Map.entry(UNKNOWN_TAX, "The tax does not exist or cannot be used on this document."),
      Map.entry(UNKNOWN_REGION, "The region does not exist or cannot be used."),
      Map.entry(ADDRESS_NOT_EDITABLE, "The address can only be completed for a linked vendor that "
          + "has no address at all."),
      Map.entry(VENDOR_ADDRESS_NOT_BILL_TO, "The vendor has addresses, but none is marked as an "
          + "invoice address. Mark one as the invoice address in the vendor and confirm again."),
      Map.entry(REGION_COUNTRY_MISMATCH, "The region does not belong to the country of the vendor."),
      Map.entry(INVALID_CURRENCY, "The currency does not exist or cannot be used on this "
          + "document: choose one of the currencies registered for the organization."),
      Map.entry(NOT_VALID, "The document is not complete: @missing@."),
      Map.entry(NOT_CONFIRMABLE, "The document cannot be confirmed in status @status@. Only "
          + "documents pending review or ready to confirm can be confirmed, or one whose last "
          + "confirmation failed."),
      Map.entry(DUPLICATE_INVOICE, "A purchase invoice @documentNo@ with the same number from "
          + "this vendor already exists."),
      Map.entry(MISSING_EXCHANGE_RATE, "There is no exchange rate from @to@ to @from@ valid on "
          + "the invoice date. Add it and confirm again."),
      Map.entry(VENDOR_ADDRESS_MISSING, "The vendor has no usable address. Choose a vendor that "
          + "has one, or add the address to the vendor, and confirm again."),
      Map.entry(VENDOR_EXISTS, "The vendor of this document already exists in the system. Review "
          + "the vendor of the document and confirm again."),
      Map.entry(PRODUCT_EXISTS, "A new product of the document matches several products that already "
          + "exist in the system. Review the products, choose the right one in the line and "
          + "confirm again."),
      Map.entry(VENDOR_ADDRESS_INCOMPLETE, "The address of the new vendor is incomplete. Fill in the "
          + "missing address fields of the vendor and confirm again."),
      Map.entry(VENDOR_ADDRESS_TOO_LONG, "The address of the new vendor is too long for the "
          + "address fields. Shorten the street, number or building name of the vendor and confirm "
          + "again."),
      Map.entry(CONFIRM_FAILED, "The invoice could not be created: @reason@"),
      Map.entry(CONFIRM_ATTACH_FAILED, "The original file could not be attached to the invoice."),
      Map.entry(CONFIRM_TOTAL_MISMATCH, "Internal totals divergence: the invoice total (@invoice@) "
          + "differs from the total computed from the lines (@document@). Nothing was created."),
      Map.entry(CONFIRM_CURRENCY_MISMATCH, "The invoice currency does not match the document "
          + "currency."),
      Map.entry(CONFIRM_NO_FILE, "The original file of the document is no longer available."),
      Map.entry(PRICE_LIST_TAX_INCLUDED, "The purchase price list of this invoice (the vendor's, or the "
          + "default one when the vendor has none) includes tax, which the invoice inbox does not "
          + "support: use a price list without tax included."),
      Map.entry(CONFIRM_NO_CATEGORY, "The contact category 'Proveedor' does not exist exactly "
          + "once for this company, so the new vendor cannot be created as a supplier. Fix the "
          + "contact categories and confirm again."),
      Map.entry(CONFIRM_COMPLETION_ERROR, "The invoice could not be completed because of a "
          + "technical error. Nothing was created; try again and, if it persists, contact support."),
      Map.entry(CONFIRM_SEARCH_KEY_EXISTS, "the search key already exists"),
      Map.entry(CONFIRM_PAYMENT_TERM_MISMATCH,
          "The payment term does not generate the selected due date."),
      Map.entry(CONFIRM_PAYMENT_METHOD_UNUSABLE, "The payment method is not available any more "
          + "(it was deactivated or cannot be used for purchases). Choose another payment method."),
      Map.entry(DUE_DATE_UNREACHABLE, "The vendor has fixed payment days, so the due date "
          + "@requested@ cannot be reached: the invoice would fall due on @applied@."),
      Map.entry(PAYMENT_TERM_INSTALLMENTS, "The payment term has installments, which the invoice "
          + "inbox does not support: choose a payment term without installments."),
      Map.entry(PAYMENT_TERM_OUT_OF_ORG, "The payment term @name@ with these days already exists in "
          + "organization @org@, which this document cannot use. Ask for it to be made available to "
          + "the document's organization, or choose another date."),
      Map.entry(PAYMENT_NOTE_MIXED, "The document shows multiple due dates. The inbox supports one "
          + "due date."),
      Map.entry(PAYMENT_NOTE_EARLIEST, "Earliest due date: @date@."),
      Map.entry(PAYMENT_NOTE_APPLIED, "Applied due date: @date@."),
      Map.entry(INVALID_DISCOUNT, "The discount must be between 0 and 100 %."),
      Map.entry(REPROCESS_INVALID_REQUEST, "The request must carry between 1 and @max@ document "
          + "ids in the ids list."),
      Map.entry(REPROCESS_TOO_MANY, "At most @max@ documents can be reprocessed at once; @count@ "
          + "were sent. Nothing was reprocessed."),
      Map.entry(REVIEW_TIME_INVALID_REQUEST, "The request must carry between 1 and @max@ entries, "
          + "each with a document id, a non-negative number of milliseconds and a source of panel "
          + "or upload."));

  private InvoiceInboxMessages() {
  }

  /**
   * The text of a message.
   *
   * @param key    the {@code AD_MESSAGE.VALUE}, one of the constants of this class
   * @param params placeholder name (without the {@code @}) and value pairs, as alternating
   *               arguments
   * @return the translated text with the placeholders replaced; never {@code null}
   */
  static String text(String key, String... params) {
    String text = catalogText(key);
    try {
      if (text == null) {
        text = OBMessageUtils.messageBD(key);
      }
    } catch (RuntimeException e) {
      // no usable session or message cache: fall back to the English text
    }
    if (StringUtils.isBlank(text) || key.equals(text)) {
      text = DEFAULTS.get(key);
    }
    for (int i = 0; i + 1 < params.length; i += 2) {
      text = StringUtils.replace(text, "@" + params[i] + "@", neutralize(params[i + 1]));
    }
    return text;
  }

  /**
   * The text of {@code key} in the versioned {@code messages/neo_hints_<lang>.properties} catalog
   * of the request language, or {@code null} when the catalog has none (always so for English,
   * whose text is the {@code AD_MESSAGE} row). {@code com.etendoerp.go} is not a translation
   * module, so its {@code AD_MESSAGE_TRL} rows are never exported: the Spanish text lives in the
   * catalog (see {@link NeoMessageText}). The {@code @name@} placeholders are kept for
   * {@link #text}; catalog entries therefore carry no single quote (MessageFormat).
   */
  private static String catalogText(String key) {
    // A key with no catalog entry must not touch the request language at all (flag-off paths
    // answer without a session), so the cheap language-free probe comes first.
    if (!inCatalog(key)) {
      return null;
    }
    try {
      String language = NeoLanguage.requestCode();
      if (language == null) {
        language = NeoLanguage.currentCode();
      }
      return NeoHints.catalogText(key, language);
    } catch (RuntimeException e) {
      return null;
    }
  }

  /** Whether any shipped catalog language ({@code es}; {@code en} has none) carries {@code key}. */
  private static boolean inCatalog(String key) {
    return NeoHints.catalogText(key, "es") != null || NeoHints.catalogText(key, "en") != null;
  }

  /**
   * Values (file names are user input) never carry the {@code @} placeholder delimiter into a
   * message, so {@code @ETGO_X@.pdf} can not be read as an {@code AD_MESSAGE} token by whatever
   * translates the answer later. The delimiter becomes the full-width commercial at (U+FF20).
   */
  static String neutralize(String value) {
    return StringUtils.replace(StringUtils.defaultString(value), "@", "\uFF20");
  }

  static String unsupportedType(String fileName) {
    return text(UNSUPPORTED_TYPE, FILE_NAME_PARAM, fileName);
  }

  static String emptyFile(String fileName) {
    return text(EMPTY_FILE, FILE_NAME_PARAM, fileName);
  }

  static String storeFailed(String fileName) {
    return text(STORE_FAILED, FILE_NAME_PARAM, fileName);
  }
}
