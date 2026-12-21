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

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;

import org.apache.commons.lang3.StringUtils;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.common.GoAccountResolver;
import com.etendoerp.go.schemaforge.util.AddressLineSplitter;
import com.etendoerp.go.schemaforge.util.StructuredAddressComposer;

/**
 * What a NEW vendor is created with when an inbox document is confirmed (ETP-6051): the Java twin of
 * the single-invoice OCR flow's seed, which the SPA builds in {@code buildOcrContactSeed} and
 * {@code buildOcrContactAddressSeed} ({@code CreateContactModalAdapter.jsx}) from the keys of
 * {@code createPrefilledFrom} ({@code ocrDocTypes.js}) and resolves the country of with
 * {@code lib/defaultCountry.js}. Pure: no database, so the mapping is pinned by a backend-only JSON fixture
 * ({@code invoice-inbox-vendor-seed.json}); the SPA repo has no copy of it.
 *
 * <p>The rules, those of the popup: the header carries the trimmed {@code name}, and only when
 * present {@code taxID}, {@code etgoEmail} and {@code etgoPhone}; the unique {@code Proveedor}
 * category is always seeded (the caller resolves it) and, when the {@code contact-category-type} flag
 * is off, {@code vendor = true} is sent too, exactly as the popup does; {@code customer} is never
 * sent. The address carries the
 * trimmed {@code address}, {@code postalCode} and {@code city} and the country by NAME: a blank
 * printed country is Spain (the aliases {@code España} / {@code Spain}); a printed one is matched to
 * the country list by ISO code, name or translated name, accents and case ignored, and when nothing
 * matches there is no country: <b>never a guess</b>, because a wrong country nobody sees is worse
 * than none. The region (a {@code C_Region} id the person chose, ETP-6361) is seeded when set and,
 * checked by the caller against the country, never otherwise. A vendor whose document prints none of
 * address, postal code, city or country has no usable address and none is invented.</p>
 */
final class InvoiceInboxConfirmSeeds {

  static final String K_ADDRESS = "address";
  /**
   * The optional second address line (ETP-6361), typed in the review only while the
   * {@code structured-address-for-sepa} flag is off; sent as {@code addressLine2}. With the flag on
   * the second line is composed from the building number and name, so this key is ignored.
   */
  static final String K_ADDRESS2 = "address2";
  static final String K_POSTAL_CODE = "postalCode";
  static final String K_CITY = "city";
  static final String K_COUNTRY = "country";
  /** The country the person typed in the review (by name); wins over the one the reader printed. */
  static final String K_COUNTRY_NAME = "countryName";
  static final String K_BUILDING_NUMBER = "buildingNumber";
  static final String K_BUILDING_NAME = "buildingName";
  /** The {@code C_Region} id chosen for the address (ETP-6361). */
  static final String K_REGION = "region";
  /** The region's display name, stored with {@link #K_REGION} so the picker shows it after a reload. */
  static final String K_REGION_NAME = "regionName";
  static final String K_EMAIL = "email";
  static final String K_PHONE = "phone";

  /** The labels that identify the default country, as {@code DEFAULT_COUNTRY_LABEL_ALIASES}. */
  private static final List<String> DEFAULT_COUNTRY_ALIASES = List.of("espana", "spain");

  private InvoiceInboxConfirmSeeds() {
  }

  /** A country of the list a printed one is matched against. */
  static final class CountryRow {
    private final String id;
    private final String isoCode;
    private final String name;

    CountryRow(String id, String isoCode, String name) {
      this.id = id;
      this.isoCode = isoCode;
      this.name = name;
    }
  }

  /**
   * The body of the {@code contacts/businessPartner} create.
   *
   * @param extracted    the {@code vendor.extracted} block of the document
   * @param categoryType whether the {@code contact-category-type} flag is on
   * @param categoryId   the id of the unique {@code Proveedor} category, {@code null} when none
   * @return the body
   * @throws JSONException when the object cannot be built
   */
  static JSONObject vendorBody(JSONObject extracted, boolean categoryType, String categoryId)
      throws JSONException {
    JSONObject body = new JSONObject().put("name", text(extracted, "name"));
    putIfPresent(body, "taxID", text(extracted, "taxId"));
    putIfPresent(body, "etgoEmail", text(extracted, K_EMAIL));
    putIfPresent(body, "etgoPhone", text(extracted, K_PHONE));
    // As the SPA's popup: the category of a purchase document is ALWAYS seeded
    // (resolveContactCategorySeed); with the flag off the seed also carries vendor = true
    // (seedDocumentType), with it on the type comes from the category alone.
    putIfPresent(body, "businessPartnerCategory", categoryId);
    if (!categoryType) {
      body.put("vendor", true);
    }
    return body;
  }

  /**
   * Whether the document prints something to build an address from: any of the address, the postal
   * code, the city or the country (the rule of {@code buildOcrContactAddressSeed}).
   *
   * @param extracted the {@code vendor.extracted} block
   * @return {@code true} when there is a usable address
   */
  static boolean hasUsableAddress(JSONObject extracted) {
    return StringUtils.isNotBlank(text(extracted, K_ADDRESS))
        || StringUtils.isNotBlank(text(extracted, K_POSTAL_CODE))
        || StringUtils.isNotBlank(text(extracted, K_CITY))
        || StringUtils.isNotBlank(printedCountry(extracted));
  }

  /**
   * The country of the vendor as text: the one typed in the review ({@code countryName}) else the
   * one the reader printed ({@code country}); blank when neither.
   *
   * @param extracted the {@code vendor.extracted} block, may be {@code null}
   * @return the country text, trimmed
   */
  static String printedCountry(JSONObject extracted) {
    String typed = text(extracted, K_COUNTRY_NAME);
    return typed.isEmpty() ? text(extracted, K_COUNTRY) : typed;
  }

  /**
   * The country id of the address: Spain when the document prints none, the matching one when it
   * prints one (by ISO code, by name or label, or by the explicit marker {@code id:<c_country_id>} with the
   * exact id of an active country, which the SPA stores for a country whose label maps to no ISO code; a
   * bare id is not matched), {@code null} when it prints one that matches nothing.
   *
   * @param printed   the country as printed, may be blank
   * @param countries the countries to match against
   * @return the id, or {@code null}
   */
  static String countryId(String printed, List<CountryRow> countries) {
    String wanted = fold(printed);
    if (wanted.isEmpty()) {
      return firstByNames(countries, DEFAULT_COUNTRY_ALIASES);
    }
    if (DEFAULT_COUNTRY_ALIASES.contains(wanted)) {
      // "España" and "Spain" are Spain whatever the translation the tenant's country list carries
      // (the popup's DEFAULT_COUNTRY_LABEL_ALIASES): a local DB can list Spain as "Spain" in es_ES.
      return firstByNames(countries, DEFAULT_COUNTRY_ALIASES);
    }
    String marked = idMarked(printed);
    if (marked != null) {
      for (CountryRow row : countries) {
        if (marked.equals(row.id)) {
          return row.id;
        }
      }
      return null;
    }
    for (CountryRow row : countries) {
      if (wanted.equalsIgnoreCase(row.isoCode) || wanted.equals(fold(row.name))) {
        return row.id;
      }
    }
    return null;
  }

  /**
   * The explicit id marker of a country: {@code id:<c_country_id>} (the SPA stores it for a country
   * whose label maps to no ISO code).
   */
  static final String COUNTRY_ID_MARKER = "id:";

  /**
   * The id inside a {@code id:<c_country_id>} marker: the value is trimmed, the prefix is exactly
   * {@code id:} (case-sensitive) and what follows is taken as it is, so {@code ID:100} or {@code id: 100}
   * are no marker. {@code null} when the value is not a marker. A bare number such as {@code 106} is NOT
   * an id: the core ids are numeric and an OCR-read number must never become a country.
   */
  private static String idMarked(String printed) {
    String trimmed = StringUtils.trimToEmpty(printed);
    // the marker, an ISO code and a name can never clash: an ISO code has no colon, a name never starts with "id:"
    return trimmed.startsWith(COUNTRY_ID_MARKER) ? trimmed.substring(COUNTRY_ID_MARKER.length())
        : null;
  }

  private static String firstByNames(List<CountryRow> countries, List<String> aliases) {
    for (String alias : aliases) {
      for (CountryRow row : countries) {
        if (alias.equals(fold(row.name))) {
          return row.id;
        }
      }
    }
    return null;
  }

  /**
   * The body of the {@code contacts/locationAddress} create; the {@code businessPartner} is the
   * parent of the operation.
   *
   * <p>ETP-5806 follow-up: the {@code structured-address-for-sepa} flag mandates {@code
   * streetName}, {@code buildingNumber} and {@code cityName} on every new {@code C_Location}, but
   * only for the accounts where it is enabled, see {@link
   * ContactsLocationAddressHandler#rejectUnusableCreatePayload}. When the flag is off for the
   * current account, that validation does not run, so the original {@code addressLine1}-only body
   * is still valid and the street/number split below is skipped on purpose, not just unneeded:
   * sending those extra fields to an account whose handler does not expect them would be wrong.
   * When the flag is on and the person gave an explicit {@code buildingNumber} in the review
   * (ETP-6361), the address line is the street as it is and the number is used directly; an explicit
   * {@code buildingName} is always sent as it is. Otherwise (the OCR only ever prints one combined
   * free-text line, also when only a building name was typed) it is split into street and number the way a person reading the invoice would; a blank
   * {@code buildingNumber} is left for {@link StructuredAddressComposer#effectiveBuildingNumber}'s
   * own {@code "s/n"} fallback rather than invented here. With the flag off, the optional
   * {@code address2} typed in the review is sent as {@code addressLine2}; with it on it is ignored
   * silently (the composer builds Address2).</p>
   *
   * <p>This form seeds no region; see {@link #addressBody(JSONObject, String, String)}.</p>
   *
   * @param extracted the {@code vendor.extracted} block
   * @param countryId the resolved country (see {@link #countryId})
   * @return the body
   * @throws JSONException when the object cannot be built
   */
  static JSONObject addressBody(JSONObject extracted, String countryId) throws JSONException {
    return addressBody(extracted, countryId, null);
  }

  /**
   * As {@link #addressBody(JSONObject, String)}, with the checked region ({@code null} for none).
   * The {@code region} goes with and without the structured-address flag; the caller has checked
   * that it exists and belongs to the country.
   *
   * @param extracted the {@code vendor.extracted} block
   * @param countryId the resolved country (see {@link #countryId})
   * @param regionId  the checked region id, {@code null} for none
   * @return the body
   * @throws JSONException when the object cannot be built
   */
  static JSONObject addressBody(JSONObject extracted, String countryId, String regionId)
      throws JSONException {
    JSONObject body = new JSONObject().put(K_COUNTRY, countryId);
    String addressLine = text(extracted, K_ADDRESS);
    putIfPresent(body, "addressLine1", addressLine);
    boolean structured = StructuredAddressComposer.isEnabled(GoAccountResolver.currentAccountEmail());
    if (!structured) {
      // Flat layout only: with the flag on, Address2 is composed from the building number and name.
      putIfPresent(body, "addressLine2", text(extracted, K_ADDRESS2));
    }
    putIfPresent(body, K_POSTAL_CODE, text(extracted, K_POSTAL_CODE));
    putIfPresent(body, "cityName", text(extracted, K_CITY));
    putIfPresent(body, K_REGION, regionId);
    if (structured) {
      String number = text(extracted, K_BUILDING_NUMBER);
      String buildingName = text(extracted, K_BUILDING_NAME);
      String street = addressLine;
      if (number.isEmpty()) {
        // A document read while the flag was off, or a number the OCR line did not carry: the same
        // split the OCR applies when the flag is on (InboxMatcher), so the result is what the form
        // would have shown. An explicit number (typed or seeded) is never split again.
        AddressLineSplitter.Parts parts = AddressLineSplitter.split(addressLine,
            text(extracted, K_POSTAL_CODE), text(extracted, K_CITY));
        street = parts.street();
        number = parts.number();
        if (buildingName.isEmpty()) {
          buildingName = parts.detail();
        }
      }
      putIfPresent(body, "streetName", street);
      putIfPresent(body, K_BUILDING_NUMBER, number);
      putIfPresent(body, K_BUILDING_NAME, buildingName);
    }
    return body;
  }

  /**
   * The street and the building number of a free-text OCR address line (ETP-5806 follow-up): the first
   * two parts of {@link AddressLineSplitter#split(String)}, which holds the rules. A floor/door
   * fragment the splitter recognises is not part of this result; {@link #addressBody} uses the full
   * result.
   *
   * @param addressLine the raw, possibly blank, printed address line
   * @return a 2-element array: {@code [streetName, buildingNumber]}, each possibly blank, never
   *     {@code null}
   */
  static String[] splitStreetAndNumber(String addressLine) {
    AddressLineSplitter.Parts parts = AddressLineSplitter.split(addressLine);
    return new String[] {parts.street(), parts.number()};
  }

  /** Lowercase with the accents removed, trimmed: the comparison of a printed country. */
  static String fold(String value) {
    String decomposed = Normalizer.normalize(StringUtils.defaultString(value).trim(),
        Normalizer.Form.NFD);
    return decomposed.replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT);
  }

  private static void putIfPresent(JSONObject body, String key, String value)
      throws JSONException {
    if (StringUtils.isNotBlank(value)) {
      body.put(key, value);
    }
  }

  private static String text(JSONObject object, String key) {
    Object value = object == null ? null : object.opt(key);
    return value instanceof String ? ((String) value).trim() : "";
  }
}
