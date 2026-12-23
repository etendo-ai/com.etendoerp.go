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
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.commons.lang3.StringUtils;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.common.GoAccountResolver;
import com.etendoerp.go.schemaforge.ocr.InboxTaxIdKey;
import com.etendoerp.go.schemaforge.util.AddressLineSplitter;
import com.etendoerp.go.schemaforge.util.StructuredAddressComposer;
import com.etendoerp.go.schemaforge.util.TaxIdKeySuggester;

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
  /** The Contacts field of the tax id key (public name {@code taxIdKey}). */
  static final String KEY_TAX_ID_KEY = "oBTIKTaxIDKey";

  static JSONObject vendorBody(JSONObject extracted, boolean categoryType, String categoryId)
      throws JSONException {
    JSONObject body = new JSONObject().put("name", text(extracted, "name"));
    putIfPresent(body, "taxID", text(extracted, "taxId"));
    putIfPresent(body, "etgoEmail", text(extracted, K_EMAIL));
    putIfPresent(body, "etgoPhone", text(extracted, K_PHONE));
    // ETP-6843: the tax id key the review shows; without it the handler would validate a foreign tax id
    // as a Spanish NIF (the default key "1"). A block stored before the key existed sends none here:
    // the confirmation adds the suggestion (InvoiceInboxConfirmWork)
    String taxIdKey = text(extracted, InboxTaxIdKey.KEY);
    if (TaxIdKeySuggester.isValid(taxIdKey)) {
      body.put(KEY_TAX_ID_KEY, taxIdKey);
    }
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

  /** The ISO code of the country of that id in the list, {@code null} when it is not there. */
  static String isoOf(String countryId, List<CountryRow> countries) {
    for (CountryRow row : countries) {
      if (row.id.equals(countryId)) {
        return row.isoCode;
      }
    }
    return null;
  }

  /**
   * The country id of the address: Spain when the document prints none, the matching one when it
   * prints one (by ISO code, by the printed alias {@code UK}/{@code EL}, by name or label, or by the explicit marker {@code id:<c_country_id>} with the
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
    String aliased = idOfCodeAlias(wanted, countries);
    return aliased != null ? aliased : relaxedCountryId(printed, countries);
  }

  /**
   * Codes people print that are not the ISO 3166-1 alpha-2 code of the country: the European {@code UK}
   * (Great Britain, {@code GB}) and {@code EL} (Greece, {@code GR}). Lowercase keys, the twin of
   * {@code CODE_ALIASES} of the SPA ({@code invoiceInboxCountry.js}): keep both in step.
   */
  private static final java.util.Map<String, String> CODE_ALIASES = java.util.Map.of("uk", "GB",
      "el", "GR");

  /**
   * The id of the country a printed code alias stands for, tried only once the exact ISO code / name
   * matched nothing, so no other input changes. Dots are ignored ({@code "U.K."} is {@code "UK"}); the
   * text must be the code alone, never the end of a longer one. {@code null} when it is no alias or the
   * tenant has no country with that ISO code.
   */
  private static String idOfCodeAlias(String folded, List<CountryRow> countries) {
    String iso = CODE_ALIASES.get(StringUtils.remove(folded, '.'));
    if (iso == null) {
      return null;
    }
    for (CountryRow row : countries) {
      if (iso.equalsIgnoreCase(row.isoCode)) {
        return row.id;
      }
    }
    return null;
  }

  /** The connectors after a country word, longest first, the empty one last; declared BEFORE the prefixes that use it. */
  private static final List<String> COUNTRY_CONNECTORS = List.of(" de la", " de los", " de las",
      " del", " de", "");

  /**
   * The leading words that dress a country's name on a document without being part of it: "República
   * [Federal|Oriental|Bolivariana|Islámica] [de|del|de la|de los|de las]", "Rep.", "Republic of [the]",
   * "Reino de...", "Kingdom of [the]". Matched on the folded text (lower case, no accents); "República
   * Argentina" has no connector, so it is optional. The twin of {@code COUNTRY_PREFIX} of the SPA
   * ({@code invoiceInboxCountry.js}), which is the reference: keep both in step. Every candidate ends with
   * the blank that must follow it and they are listed in the order the SPA's regular expression prefers
   * them (a longer variant first, the bare word last); the first one the key starts with wins.
   */
  private static final List<String> COUNTRY_PREFIXES = countryPrefixes();

  private static List<String> countryPrefixes() {
    List<String> out = new ArrayList<>();
    for (String lead : List.of("republica federal", "republica oriental", "republica bolivariana",
        "republica islamica", "republica", "rep.", "rep")) {
      for (String connector : COUNTRY_CONNECTORS) {
        out.add(lead + connector + " ");
      }
    }
    out.add("republic of the ");
    out.add("republic of ");
    for (String connector : COUNTRY_CONNECTORS.subList(0, COUNTRY_CONNECTORS.size() - 1)) {
      out.add("reino" + connector + " "); // the connector is required here
    }
    out.add("kingdom of the ");
    out.add("kingdom of ");
    return List.copyOf(out);
  }

  /** Names whose prefix-stripped form is ANOTHER country: "Republic of China" is Taiwan, stripped it would read China. */
  private static final Set<String> NEVER_STRIPPED = Set.of("republica de china", "republic of china",
      "rep. de china", "rep de china");

  /** The separators between the segments of a printed line that carries a city before the country. */
  private static final String COUNTRY_SEGMENT_SEPARATORS = ",\u00B7";

  /** What a printed line leaves after a name and is not part of it. */
  private static final String TRAILING_PUNCTUATION = " .,;:";

  private static final int MIN_NAME_LENGTH = 3;
  /** A run of control characters (line breaks, tabs) with the blanks around it. */
  private static final java.util.regex.Pattern CONTROL_RUNS =
      java.util.regex.Pattern.compile("\\s*\\p{Cntrl}[\\p{Cntrl}\\s]*");
  /** Length of {@code C_BPartner_Location.NAME} (NVARCHAR(60)), as {@code ContactAddressName.NAME_MAX_LENGTH}. */
  private static final int LOCATION_NAME_MAX_LENGTH = 60;
  /**
   * What a cut may leave dangling at the end of a name: blanks, comma, semicolon, colon, period and the
   * hyphen or dashes (the {@code " - "} the composed Address1 puts between street, number and building
   * name). Only the cut of a name longer than 60 strips them, a name that fits is kept as it is.
   */
  private static final String TRAILING_SEPARATORS = " ,;:.-\u2013\u2014\t\n\r\f";

  /**
   * The fallback of {@link #countryId} once the exact ISO code / folded name matched nothing, the twin of
   * {@code tolerantCountryIso} of the SPA ({@code invoiceInboxCountry.js}). Over the whole text and then
   * over its LAST segment (after a comma or {@code ·}, a line that carries a city before the country): the
   * name without its leading {@code República de...} / {@code Reino de...} dressing, then the text as it
   * is, each of them only as a NAME (case and accents ignored, trailing punctuation dropped, at least 3
   * characters: never a bare two-letter code, {@code "Rep. ES"} and {@code "Buenos Aires, BA"} are not
   * countries). A name that dressing would turn into another country ({@code Republic of China}) is not
   * stripped. Accepted only when exactly ONE active country results (counted by id), never by
   * similarity. A real name such as {@code República Dominicana} never gets here, it matches exactly
   * first.
   *
   * @param printed   the country as printed, not blank
   * @param countries the countries to match against
   * @return the id, or {@code null} when nothing or more than one country matches
   */
  private static String relaxedCountryId(String printed, List<CountryRow> countries) {
    List<String> candidates = new ArrayList<>();
    candidates.add(printed);
    String[] segments = StringUtils.split(printed, COUNTRY_SEGMENT_SEPARATORS);
    if (segments != null && segments.length > 1) {
      candidates.add(segments[segments.length - 1]);
    }
    for (String candidate : candidates) {
      String key = StringUtils.stripEnd(StringUtils.normalizeSpace(fold(candidate)),
          TRAILING_PUNCTUATION);
      String stripped = withoutCountryPrefix(key);
      String found = stripped == null ? null : uniqueCountryByName(stripped, countries);
      if (found == null) {
        found = uniqueCountryByName(key, countries);
      }
      if (found != null) {
        return found;
      }
    }
    return null;
  }

  /** The key without its leading dressing, {@code null} when it has none, must keep it or nothing is left. */
  private static String withoutCountryPrefix(String key) {
    if (NEVER_STRIPPED.contains(key)) {
      return null;
    }
    for (String prefix : COUNTRY_PREFIXES) {
      if (key.startsWith(prefix)) {
        String rest = key.substring(prefix.length()).trim();
        return rest.isEmpty() ? null : rest;
      }
    }
    return null;
  }

  /**
   * The id of the only country whose folded NAME is {@code key} (never an ISO code), else {@code null}:
   * two countries with the same name, a name of fewer than 3 characters or none at all.
   */
  private static String uniqueCountryByName(String key, List<CountryRow> countries) {
    if (key.length() < MIN_NAME_LENGTH) {
      return null;
    }
    if (DEFAULT_COUNTRY_ALIASES.contains(key)) {
      // "España" and "Spain" are Spain whatever the translation the tenant's country list carries
      return firstByNames(countries, DEFAULT_COUNTRY_ALIASES);
    }
    String found = null;
    for (CountryRow row : countries) {
      if (key.equals(fold(row.name))) {
        if (found != null && !found.equals(row.id)) {
          return null;
        }
        found = row.id;
      }
    }
    return found;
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
    String addressLine = line(extracted, K_ADDRESS);
    putIfPresent(body, "addressLine1", addressLine);
    boolean structured = StructuredAddressComposer.isEnabled(GoAccountResolver.currentAccountEmail());
    if (!structured) {
      // Flat layout only: with the flag on, Address2 is composed from the building number and name.
      putIfPresent(body, "addressLine2", line(extracted, K_ADDRESS2));
    }
    putIfPresent(body, K_POSTAL_CODE, line(extracted, K_POSTAL_CODE));
    putIfPresent(body, "cityName", line(extracted, K_CITY));
    putIfPresent(body, K_REGION, regionId);
    if (structured) {
      StructuredLines lines = structuredLines(extracted, addressLine);
      putIfPresent(body, "streetName", lines.street);
      putIfPresent(body, K_BUILDING_NUMBER, lines.number);
      putIfPresent(body, K_BUILDING_NAME, lines.buildingName);
      addressLine = StructuredAddressComposer.composeAddressLines(lines.street, lines.number,
          lines.buildingName).getAddress1();
    }
    String name = locationName(line(extracted, K_CITY), addressLine);
    if (!hasLetterOrDigit(name)) {
      // nothing to name the address by (no street, no city, or only punctuation): the vendor's name, so the
      // Contacts handler never stores its default "." (which the core trigger turns into ".,")
      name = locationName("", line(extracted, "name"));
    }
    putIfPresent(body, "name", hasLetterOrDigit(name) ? name : "");
    return body;
  }

  /** The street, building number and building name an address is written with while the flag is on. */
  private static final class StructuredLines {
    private final String street;
    private final String number;
    private final String buildingName;

    private StructuredLines(String street, String number, String buildingName) {
      this.street = street;
      this.number = number;
      this.buildingName = buildingName;
    }
  }

  /**
   * The structured lines of an address, the one rule for {@link #addressBody} and
   * {@link #overflowingAddressFields}: an explicit number (typed or seeded) is never split again, and
   * with none the printed line is split as the OCR does ({@link AddressLineSplitter}); a typed or
   * seeded building name always wins over the one the split finds.
   */
  private static StructuredLines structuredLines(JSONObject extracted, String addressLine) {
    String number = line(extracted, K_BUILDING_NUMBER);
    String buildingName = line(extracted, K_BUILDING_NAME);
    String street = addressLine;
    if (number.isEmpty()) {
      // A document read while the flag was off, or a number the OCR line did not carry: the same
      // split the OCR applies when the flag is on (InboxMatcher), so the result is what the form
      // would have shown.
      AddressLineSplitter.Parts parts = AddressLineSplitter.split(addressLine,
          line(extracted, K_POSTAL_CODE), line(extracted, K_CITY));
      street = parts.street();
      number = parts.number();
      if (buildingName.isEmpty()) {
        buildingName = parts.detail();
      }
    }
    return new StructuredLines(street, number, buildingName);
  }

  /**
   * The fields of the address the confirmation would create from {@code extracted} that do not fit the
   * column (street 60, number 16, building name 35), named as the review names them:
   * {@code address}, {@code buildingNumber}, {@code buildingName}, in that order. Judged on exactly the
   * values {@link #addressBody} sends while the {@code structured-address-for-sepa} flag is on, so the
   * confirmation can refuse BEFORE creating anything, instead of the address handler's raw
   * {@code Field(s) exceed maximum length} after the vendor was planned. Only meaningful with the flag
   * on (with it off the address is not split and this is not asked).
   *
   * @param extracted the {@code vendor.extracted} block, or the draft of a linked vendor's address
   * @return the review keys of the overflowing fields; empty when the address fits
   */
  static List<String> overflowingAddressFields(JSONObject extracted) {
    StructuredLines lines = structuredLines(extracted, line(extracted, K_ADDRESS));
    List<String> fields = new ArrayList<>();
    for (String payloadKey : StructuredAddressComposer.fieldsExceedingMaxLength(lines.street,
        lines.number, lines.buildingName)) {
      fields.add("streetName".equals(payloadKey) ? K_ADDRESS : payloadKey);
    }
    return fields;
  }

  /** The cap of a review address field named by {@link #overflowingAddressFields}. */
  static int addressFieldMaxLength(String reviewKey) {
    switch (reviewKey) {
      case K_BUILDING_NUMBER:
        return StructuredAddressComposer.buildingNumberMaxLength();
      case K_BUILDING_NAME:
        return StructuredAddressComposer.buildingNameMaxLength();
      default:
        return StructuredAddressComposer.streetNameMaxLength();
    }
  }

  /**
   * The value of a key as ONE line: every control or line-break character ({@code \r}, {@code \n},
   * {@code \t}, ...) and the blanks around a run of them become a single space, then trimmed. A printed
   * address often carries the line breaks of the document; stored raw they end up in
   * {@code C_Location.ADDRESS1} and in the location name (ETP-6843).
   */
  private static String line(JSONObject extracted, String key) {
    return singleLine(text(extracted, key));
  }

  /** As {@link #line}, for a text. */
  static String singleLine(String value) {
    return value == null ? "" : CONTROL_RUNS.matcher(value).replaceAll(" ").trim();
  }

  /** A name part: one line, or empty when it holds no letter or digit (a lone {@code ","} is nothing). */
  private static String namePart(String value) {
    String one = singleLine(value);
    return hasLetterOrDigit(one) ? one : "";
  }

  private static boolean hasLetterOrDigit(String value) {
    return value != null && value.codePoints().anyMatch(Character::isLetterOrDigit);
  }

  /**
   * The name of the new address, as the app's address editor builds it: {@code "city, address line 1"},
   * each part only when present. Sent explicitly because without a name the Contacts handler stores
   * the AD default {@code "."}, and the core trigger on {@code C_BPartner_Location} rewrites a name
   * that starts with a dot into {@code "." + location name}, a name that reads as a leading dot in
   * the lists (ETP-6843 CP-30). Control characters and line breaks of the parts become one space, and a part
   * with no letter or digit (a lone comma) is left out. Blank when
   * there is neither city nor line (nothing to name it by; {@link #addressBody} then uses the vendor's name),
   * never starts with a dot and never exceeds 60 characters (see {@link #shortened}).
   *
   * @param city        the printed city, may be blank
   * @param addressLine the first address line as saved, may be {@code null}
   * @return the name, or blank when there is nothing to build it from
   */
  static String locationName(String city, String addressLine) {
    String cityPart = namePart(city);
    String linePart = namePart(addressLine);
    String joined = Stream.of(cityPart, linePart).filter(StringUtils::isNotBlank)
        .collect(Collectors.joining(", "));
    String name = joined.length() <= LOCATION_NAME_MAX_LENGTH ? joined
        : shortened(cityPart, linePart);
    return StringUtils.stripStart(name, ". ");
  }

  /**
   * The rule when {@code "<city>, <line>"} exceeds the 60 characters of {@code C_BPartner_Location.NAME}
   * (NVARCHAR(60)): the city is kept and the address line is cut to what is left after {@code ", "}, then
   * the separators and spaces a cut leaves at its end (see {@link #TRAILING_SEPARATORS}) are dropped; a line that leaves nothing is
   * dropped with its separator; a city that alone fills the column ({@code >= 58} characters) is cut to 60
   * the same way. Mirrored by the app's editor ({@code purchaseInvoiceDescriptor.js}).
   */
  private static String shortened(String city, String line) {
    if (city.isEmpty()) {
      return StringUtils.stripEnd(StringUtils.left(line, LOCATION_NAME_MAX_LENGTH), TRAILING_SEPARATORS);
    }
    int room = LOCATION_NAME_MAX_LENGTH - city.length() - 2;
    if (room <= 0) {
      return StringUtils.stripEnd(StringUtils.left(city, LOCATION_NAME_MAX_LENGTH),
          TRAILING_SEPARATORS);
    }
    String cut = StringUtils.stripEnd(StringUtils.left(line, room), TRAILING_SEPARATORS);
    return cut.isEmpty() ? city : city + ", " + cut;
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
