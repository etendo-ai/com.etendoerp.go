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

import static com.etendoerp.go.schemaforge.InvoiceInboxApplyValues.cleanText;
import static com.etendoerp.go.schemaforge.InvoiceInboxApplyValues.invalidValue;
import static com.etendoerp.go.schemaforge.InvoiceInboxApplyValues.text;

import java.util.Iterator;
import java.util.Map;

import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.common.GoAccountResolver;
import com.etendoerp.go.schemaforge.ocr.InboxTaxIdKey;
import com.etendoerp.go.schemaforge.ocr.OcrLookups;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.RegionRef;
import com.etendoerp.go.schemaforge.util.StructuredAddressComposer;
import com.etendoerp.go.schemaforge.util.TaxIdKeySuggester;

/**
 * The address keys of the {@code newVendor} patch that go beyond the flat address (ETP-6361):
 * {@code buildingNumber}, {@code buildingName} and {@code region}.
 *
 * <p>{@code buildingNumber} and {@code buildingName} are honored only while the
 * {@code structured-address-for-sepa} flag is on for the account: with it off they are ignored
 * silently and never stored. Their length is bounded by {@link StructuredAddressComposer}; the flat
 * {@code address}, {@code city} and {@code postalCode} are bounded by their {@code C_Location}
 * columns (60, 60, 10). The optional {@code address2} (the flat layout's second line, ETP-6361) is
 * bounded by {@code C_Location.ADDRESS2} (60); it is stored whatever the flag but only sent to the
 * location when the flag is off.
 * {@code region} (a {@code C_Region} id, {@code null} or blank to clear) is honored with and without
 * the flag; it must exist, be active and readable, and belong to the country the vendor's
 * {@code countryName} resolves to; its display name is stored next to it as {@code regionName} so the
 * picker can show it after a reload. A change of country drops a stored region of another country.</p>
 */
final class InvoiceInboxApplyVendorAddress {

  /**
   * The length of the {@code C_Location} columns the flat address fields end in: {@code ADDRESS1}
   * (also the street, whose own cap is the same 60), {@code ADDRESS2}, {@code CITY} and {@code POSTAL}. A longer value
   * is refused here with {@code invalid_value} instead of failing only at confirm.
   */
  private static final Map<String, Integer> ADDRESS_MAX_LENGTH = Map.of(
      InvoiceInboxConfirmSeeds.K_ADDRESS, 60, InvoiceInboxConfirmSeeds.K_ADDRESS2, 60,
      InvoiceInboxConfirmSeeds.K_CITY, 60,
      InvoiceInboxConfirmSeeds.K_POSTAL_CODE, 10);

  private InvoiceInboxApplyVendorAddress() {
  }

  /** Whether a key is one of the two structured-address text keys. */
  static boolean isStructuredKey(String key) {
    return InvoiceInboxConfirmSeeds.K_BUILDING_NUMBER.equals(key)
        || InvoiceInboxConfirmSeeds.K_BUILDING_NAME.equals(key);
  }

  /** Whether the structured-address flag is on for the account of the request. */
  static boolean structuredEnabled() {
    return StructuredAddressComposer.isEnabled(GoAccountResolver.currentAccountEmail());
  }

  /**
   * The cleaned value of a structured key, within the length the column holds.
   *
   * @param value the raw value of the patch
   * @param key   {@code buildingNumber} or {@code buildingName}
   * @return the cleaned text, empty to clear
   */
  static String cleanedStructured(Object value, String key) {
    String cleaned = cleanText(value, key, null);
    int max = InvoiceInboxConfirmSeeds.K_BUILDING_NUMBER.equals(key)
        ? StructuredAddressComposer.buildingNumberMaxLength()
        : StructuredAddressComposer.buildingNameMaxLength();
    if (cleaned.length() > max) {
      throw invalidValue(key, null);
    }
    return cleaned;
  }

  /**
   * Merges the text keys of a {@code newVendor} patch into the extracted block being built, the
   * structured ones only while the flag is on; the {@code region} is {@link #applyRegion}'s.
   *
   * @param fields    the patch fields, may be {@code null}
   * @param extracted the stored extracted block, before the patch
   * @param merged    the extracted block being built; written here
   * @return whether any value differs from the stored one
   * @throws JSONException when the block cannot be written
   */
  static boolean mergeFields(JSONObject fields, JSONObject extracted, JSONObject merged)
      throws JSONException {
    boolean differs = false;
    Boolean structured = null;
    Iterator<?> keys = fields == null ? new JSONObject().keys() : fields.keys();
    while (keys.hasNext()) {
      String key = (String) keys.next();
      if (isStructuredKey(key) && structured == null) {
        structured = structuredEnabled();
      }
      boolean honored = !InvoiceInboxConfirmSeeds.K_REGION.equals(key)
          && (!isStructuredKey(key) || Boolean.TRUE.equals(structured));
      differs |= honored && mergeField(fields, extracted, merged, key);
    }
    return differs;
  }

  /** Merges one honored text key; whether it differs from the stored value. */
  private static boolean mergeField(JSONObject fields, JSONObject extracted, JSONObject merged,
      String key) throws JSONException {
    String cleaned = isStructuredKey(key) ? cleanedStructured(fields.get(key), key)
        : cleanText(fields.get(key), key, null);
    if (InboxTaxIdKey.KEY.equals(key) && !TaxIdKeySuggester.isValid(cleaned)) {
      // ETP-6843: the tax id key is one of the codes 1 to 7, never blank
      throw invalidValue(key, null);
    }
    if (cleaned.equals(text(extracted, key))) {
      // resending an untouched (possibly OCR-long) value is a no-op, never refused
      return false;
    }
    Integer max = ADDRESS_MAX_LENGTH.get(key);
    if (max != null && cleaned.length() > max) {
      throw invalidValue(key, null);
    }
    merged.put(key, cleaned);
    return true;
  }

  /**
   * Applies the {@code region} of the patch, and the drop of a stale one, to the merged extracted
   * block.
   *
   * @param edit      the edit (its lookups validate the region)
   * @param fields    the patch fields, may be {@code null}
   * @param extracted the stored extracted block, before the patch
   * @param merged    the extracted block being built; written here
   * @return whether the region differs from the stored one
   * @throws JSONException when the block cannot be written
   */
  static boolean applyRegion(InvoiceInboxApply.Edit edit, JSONObject fields, JSONObject extracted,
      JSONObject merged) throws JSONException {
    if (fields != null && fields.has(InvoiceInboxConfirmSeeds.K_REGION)) {
      String id = cleanText(fields.get(InvoiceInboxConfirmSeeds.K_REGION),
          InvoiceInboxConfirmSeeds.K_REGION, null);
      if (id.isEmpty()) {
        return clear(extracted, merged);
      }
      RegionRef region = checked(edit.lookups, id, InvoiceInboxConfirmSeeds.printedCountry(merged));
      merged.put(InvoiceInboxConfirmSeeds.K_REGION, region.id())
          .put(InvoiceInboxConfirmSeeds.K_REGION_NAME, region.name());
      return !region.id().equals(text(extracted, InvoiceInboxConfirmSeeds.K_REGION));
    }
    boolean countryChanged = !InvoiceInboxConfirmSeeds.printedCountry(extracted)
        .equals(InvoiceInboxConfirmSeeds.printedCountry(merged));
    return countryChanged && clear(extracted, merged);
  }

  private static boolean clear(JSONObject extracted, JSONObject merged) {
    merged.remove(InvoiceInboxConfirmSeeds.K_REGION);
    merged.remove(InvoiceInboxConfirmSeeds.K_REGION_NAME);
    return !text(extracted, InvoiceInboxConfirmSeeds.K_REGION).isEmpty();
  }

  private static RegionRef checked(OcrLookups lookups, String id, String printedCountry) {
    RegionRef region = lookups == null ? null : lookups.regionById(id).orElse(null);
    if (region == null) {
      throw refusal(InvoiceInboxApply.CODE_UNKNOWN_REGION, InvoiceInboxMessages.UNKNOWN_REGION);
    }
    boolean sameCountry = lookups.countryIdByPrinted(printedCountry)
        .filter(region.countryId()::equals).isPresent();
    if (!sameCountry) {
      throw refusal(InvoiceInboxApply.CODE_REGION_COUNTRY_MISMATCH,
          InvoiceInboxMessages.REGION_COUNTRY_MISMATCH);
    }
    return region;
  }

  private static InvoiceInboxApply.Refusal refusal(String code, String messageKey) {
    return new InvoiceInboxApply.Refusal(InvoiceInboxEditGate.refuse(422, code, messageKey,
        InvoiceInboxEditGate.details("field", InvoiceInboxConfirmSeeds.K_REGION)));
  }
}
