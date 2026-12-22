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

import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_CURRENCY_UNAVAILABLE;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.A_MISSING;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_ADDRESS_DRAFT;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_ADDRESS_STATE;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_CURRENCY_ID;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_EXTRACTED;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_HEADER;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_ID;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_INVOICE_DATE;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_STATE;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_VENDOR;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.S_LINKED;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.S_NEW;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.service.OBDal;
import org.openbravo.erpCommon.utility.OBCurrencyUtils;
import org.openbravo.model.common.currency.Currency;

import com.etendoerp.go.schemaforge.data.IncomingDocument;
import com.etendoerp.go.schemaforge.ocr.OcrLookups;

/**
 * The validation of an inbox document that needs the database (ETP-6051), run on top of the pure
 * {@link InvoiceInboxValidator}: what would stop the invoice from being created, told BEFORE the user
 * confirms, as codes of the {@code missing} list of the verdict:
 * <ul>
 *   <li>{@value #VENDOR_ADDRESS}: the vendor has no usable address. A linked vendor whose stored
 *   {@code addressState} is {@code MISSING}; a new one whose document prints no address data, or
 *   prints a country that matches none (the address is never invented, and the country never
 *   guessed).</li>
 *   <li>{@value #EXCHANGE_RATE}: the document is in a currency other than its organization's and no
 *   rate is valid on the invoice date ({@code C_Conversion_Rate}), the same lookup the invoice
 *   itself runs.</li>
 * </ul>
 * Both are total: a lookup that cannot be made adds nothing (the confirm judges them again, with the
 * database, and refuses with its own code).
 */
final class InvoiceInboxLiveChecks {

  /** Missing code: the vendor has no usable address. */
  static final String VENDOR_ADDRESS = "vendorAddress";
  /** Missing code: no exchange rate is valid on the invoice date. */
  static final String EXCHANGE_RATE = "exchangeRate";

  private static final Logger log = LogManager.getLogger(InvoiceInboxLiveChecks.class);
  private static final String COUNTRIES_SQL = "SELECT c_country_id, countrycode, name FROM"
      + " c_country WHERE isactive = 'Y' UNION ALL SELECT t.c_country_id, c.countrycode, t.name"
      + " FROM c_country_trl t JOIN c_country c ON c.c_country_id = t.c_country_id"
      + " WHERE t.isactive = 'Y' AND c.isactive = 'Y'";

  private InvoiceInboxLiveChecks() {
  }

  /**
   * The verdict of a stored document: the pure one plus the live codes.
   *
   * @param document the {@code CURRENT_DATA} object
   * @param row      the inbox row (organization, client, target type)
   * @return the verdict
   */
  static InvoiceInboxValidator.Result verdict(JSONObject document, IncomingDocument row) {
    try {
      InvoiceInboxPaymentTerms.initialize(document, row);
    } catch (JSONException e) {
      throw new IllegalStateException("Could not read invoice inbox payment terms", e);
    }
    Live live = live(document, row);
    return InvoiceInboxValidator.validate(document, live.missing, live.details);
  }

  /** The live missing codes and the details of those that have any. */
  private static final class Live {
    private final List<String> missing = new ArrayList<>();
    private final JSONObject details = new JSONObject();
  }

  /**
   * The live missing codes of a document, in order: vendor address, exchange rate.
   *
   * @param document the {@code CURRENT_DATA} object
   * @param row      the inbox row
   * @return the codes, empty when nothing is missing or nothing could be asked
   */
  static List<String> extraMissing(JSONObject document, IncomingDocument row) {
    return live(document, row).missing;
  }

  private static Live live(JSONObject document, IncomingDocument row) {
    Live live = new Live();
    JSONObject header = document == null ? null : document.optJSONObject(K_HEADER);
    if (header == null) {
      return live;
    }
    if (InvoiceInboxPaymentTerms.isMissing(header)) {
      live.missing.add(InvoiceInboxPaymentTerms.PAYMENT_TERMS);
    }
    if (InvoiceInboxPaymentMethods.needsChoice(header, row)) {
      live.missing.add(InvoiceInboxPaymentMethods.MISSING);
    }
    try {
      addVendorAddress(header.optJSONObject(K_VENDOR), live, row);
      if (StringUtils.isNotBlank(header.optString(K_CURRENCY_UNAVAILABLE, ""))
          || rateMissing(header, row)) {
        live.missing.add(EXCHANGE_RATE);
      }
    } catch (RuntimeException e) {
      log.warn("Invoice inbox live checks failed: {}", e.getClass().getSimpleName());
    }
    return live;
  }

  private static void addVendorAddress(JSONObject vendor, Live live, IncomingDocument row) {
    String state = vendor == null ? "" : vendor.optString(K_STATE, "");
    if (S_LINKED.equals(state)) {
      addLinkedVendorAddress(vendor, live, row);
      return;
    }
    InvoiceInboxAddressGap gap = newVendorGap(vendor);
    if (gap != null) {
      live.missing.add(VENDOR_ADDRESS);
      if (gap.structured()) {
        // Only the structured rule is detailed: with the flag off the API is exactly what it was
        // (the bare code, and vendor_address_missing at confirm).
        try {
          live.details.put(VENDOR_ADDRESS, gap.toJson());
        } catch (JSONException e) {
          throw new IllegalStateException("Could not build the vendor address detail", e);
        }
      }
    }
  }

  /**
   * A LINKED vendor's address NOW (ETP-6843 CP-01): the bill-to address is read from the database each
   * time, so one added in Contacts after the document was read unblocks it without re-picking the
   * vendor. The stored {@code addressState} is only the answer when the address cannot be read (no
   * lookups, a failure).
   *
   * <p>A vendor with no active location at all whose document carries an address draft
   * ({@code vendor.addressDraft}) is judged like a NEW vendor's address ({@link InvoiceInboxAddressGap}:
   * the confirmation creates it): it lacks the code only when the draft is complete, and, with the
   * structured flag on, a gap carries its detail. Any other vendor without a bill-to address (no draft,
   * or locations that are none a bill-to one) is the bare code.</p>
   */
  private static void addLinkedVendorAddress(JSONObject vendor, Live live, IncomingDocument row) {
    boolean stored = A_MISSING.equals(vendor.optString(K_ADDRESS_STATE, ""));
    Optional<OcrLookups> lookups = lookupsOf(row);
    String vendorId = vendor.optString(K_ID, "");
    OcrLookups.Address now = InvoiceInboxVendorAddressRefresh.live(vendorId, lookups);
    boolean unknown = now.state() == OcrLookups.AddressState.UNKNOWN;
    if (unknown ? !stored : now.state() != OcrLookups.AddressState.MISSING) {
      return;
    }
    JSONObject draft = vendor.optJSONObject(K_ADDRESS_DRAFT);
    if (unknown || draft == null
        || InvoiceInboxVendorAddressRefresh.hasActiveLocation(vendorId, lookups)
        || !InvoiceInboxVendorAddressRefresh.creatable(vendorId, lookups)) {
      live.missing.add(VENDOR_ADDRESS);
      return;
    }
    InvoiceInboxAddressGap gap = InvoiceInboxAddressGap.of(draft, structuredEnabled(),
        InvoiceInboxLiveChecks::countries);
    if (gap == null) {
      return;
    }
    live.missing.add(VENDOR_ADDRESS);
    if (gap.structured()) {
      try {
        live.details.put(VENDOR_ADDRESS, gap.toJson());
      } catch (JSONException e) {
        throw new IllegalStateException("Could not build the vendor address detail", e);
      }
    }
  }

  /** The lookups of the row's document type; empty when there is no row or they cannot be had. */
  private static Optional<OcrLookups> lookupsOf(IncomingDocument row) {
    try {
      return row == null ? Optional.empty() : InvoiceInboxReview.lookupsFor(row.getTargetType());
    } catch (RuntimeException e) {
      return Optional.empty();
    }
  }

  /**
   * Whether the vendor of the document can carry an invoice address. Intentionally test-visible:
   * production reads {@link #newVendorGap} through the verdict; this is the boolean the unit tests pin.
   */
  static boolean vendorAddressUsable(JSONObject vendor) {
    String state = vendor == null ? "" : vendor.optString(K_STATE, "");
    if (S_LINKED.equals(state)) {
      return !A_MISSING.equals(vendor.optString(K_ADDRESS_STATE, ""));
    }
    return newVendorGap(vendor) == null;
  }

  /**
   * What a NEW vendor still lacks to get an address (ETP-6361); {@code null} when it lacks nothing or
   * the vendor is not a new one.
   */
  static InvoiceInboxAddressGap newVendorGap(JSONObject vendor) {
    String state = vendor == null ? "" : vendor.optString(K_STATE, "");
    if (!S_NEW.equals(state)) {
      return null;
    }
    return InvoiceInboxAddressGap.of(vendor.optJSONObject(K_EXTRACTED), structuredEnabled(),
        InvoiceInboxLiveChecks::countries);
  }

  /**
   * Whether the structured-address flag is on for the account of the request; total, so a context with
   * no resolvable account (a background reader) reads it as off, the rule before the flag.
   */
  static boolean structuredEnabled() {
    try {
      return InvoiceInboxApplyVendorAddress.structuredEnabled();
    } catch (RuntimeException e) {
      log.warn("Invoice inbox structured address flag unavailable: {}",
          e.getClass().getSimpleName());
      return false;
    }
  }

  private static final String EU_COLUMN_SQL = "SELECT count(*) FROM information_schema.columns"
      + " WHERE table_schema = current_schema() AND table_name = 'c_country'"
      + " AND column_name = 'em_eucntry_iseucountry'";
  private static final String EU_FLAG_SQL = "SELECT em_eucntry_iseucountry FROM c_country"
      + " WHERE c_country_id = :id";
  private static volatile Boolean euColumnPresent;

  /**
   * Whether a country is flagged as an EU one ({@code C_Country.EM_Eucntry_IsEuCountry}, the flag the
   * Contacts address handler reads for its tax key rule). {@code false} when the column does not exist in
   * this database (asked first: a failed query would abort the transaction) or the country is unknown.
   *
   * @param countryId the country id, may be {@code null}
   * @return the flag
   */
  static boolean isEuCountry(String countryId) {
    if (countryId == null) {
      return false;
    }
    if (euColumnPresent == null) {
      Object count = OBDal.getInstance().getSession().createNativeQuery(EU_COLUMN_SQL)
          .uniqueResult();
      euColumnPresent = count != null && ((Number) count).intValue() > 0;
    }
    if (!euColumnPresent) {
      return false;
    }
    Object flag = OBDal.getInstance().getSession().createNativeQuery(EU_FLAG_SQL)
        .setParameter("id", countryId).uniqueResult();
    return "Y".equalsIgnoreCase(String.valueOf(flag));
  }

  /** The active countries and their translated names, for {@link InvoiceInboxConfirmSeeds}. */
  @SuppressWarnings("unchecked")
  static List<InvoiceInboxConfirmSeeds.CountryRow> countries() {
    List<Object[]> rows = OBDal.getInstance().getSession().createNativeQuery(COUNTRIES_SQL)
        .list();
    List<InvoiceInboxConfirmSeeds.CountryRow> out = new ArrayList<>();
    for (Object[] row : rows) {
      out.add(new InvoiceInboxConfirmSeeds.CountryRow((String) row[0], (String) row[1],
          (String) row[2]));
    }
    return out;
  }

  private static boolean rateMissing(JSONObject header, IncomingDocument row) {
    LocalDate date = dateOf(header.optString(K_INVOICE_DATE, ""));
    String orgId = row.getOrganization() == null ? null : row.getOrganization().getId();
    String clientId = row.getClient() == null ? null : row.getClient().getId();
    String currencyId = documentCurrencyId(header, row, orgId);
    if (date == null || orgId == null || currencyId == null) {
      return false;
    }
    String orgCurrencyId = OBCurrencyUtils.getOrgCurrency(orgId);
    return orgCurrencyId != null && !orgCurrencyId.equals(currencyId)
        && DocumentCurrencyRate.lookupRate(orgCurrencyId, currencyId, date, orgId, clientId)
            == null;
  }

  /** The currency stored in the header, else the one derived now; {@code null} when unknown. */
  static String documentCurrencyId(JSONObject header, IncomingDocument row, String orgId) {
    String stored = header.optString(K_CURRENCY_ID, "");
    if (!stored.isEmpty()) {
      return stored;
    }
    Optional<OcrLookups> lookups = InvoiceInboxReview.lookupsFor(row.getTargetType());
    if (lookups.isEmpty()) {
      return null;
    }
    JSONObject vendor = header.optJSONObject(K_VENDOR);
    String vendorId = vendor != null && S_LINKED.equals(vendor.optString(K_STATE, ""))
        ? vendor.optString(K_ID, null) : null;
    return lookups.get().documentCurrency(vendorId, orgId).map(OcrLookups.DocCurrency::id)
        .orElse(null);
  }

  /**
   * The currency of the document: the one stored in the header, else the one derived now (organization,
   * then client; the vendor and its price list infer nothing: what the worker, the SPA and
   * {@code PurchaseInvoiceOcrLookups#documentCurrency} agree on), so the column, the review answer and
   * the SPA banner use the same decimals. Total: {@code null} when it cannot be known.
   *
   * @param document the {@code CURRENT_DATA} object
   * @param row      the inbox row
   * @return the currency, or {@code null}
   */
  static Currency documentCurrency(JSONObject document, IncomingDocument row) {
    try {
      JSONObject header = document == null ? null : document.optJSONObject(K_HEADER);
      String orgId = row.getOrganization() == null ? null : row.getOrganization().getId();
      String id = header == null ? null : documentCurrencyId(header, row, orgId);
      return id == null ? null : OBDal.getInstance().get(Currency.class, id);
    } catch (RuntimeException e) {
      log.warn("Invoice inbox document currency lookup failed: {}", e.getClass().getSimpleName());
      return null;
    }
  }

  private static LocalDate dateOf(String iso) {
    try {
      return iso.isEmpty() ? null : LocalDate.parse(iso);
    } catch (DateTimeParseException e) {
      return null;
    }
  }
}
