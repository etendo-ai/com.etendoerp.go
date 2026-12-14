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

import static com.etendoerp.go.schemaforge.InvoiceInboxConfirmSeeds.K_ADDRESS;
import static com.etendoerp.go.schemaforge.InvoiceInboxConfirmSeeds.K_CITY;
import static com.etendoerp.go.schemaforge.InvoiceInboxConfirmSeeds.K_COUNTRY_NAME;
import static com.etendoerp.go.schemaforge.InvoiceInboxConfirmSeeds.K_POSTAL_CODE;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import org.apache.commons.lang3.StringUtils;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

/**
 * What a NEW vendor still lacks to get an address on confirm (ETP-6361), judged with exactly the rule
 * the confirm enforces, so the review panel can tell it BEFORE the user presses Confirm:
 * <ul>
 *   <li>{@code structured-address-for-sepa} ON: street ({@code address}), {@code city} and the country
 *   are required together ({@code ContactsLocationAddressHandler} refuses {@code streetName},
 *   {@code cityName} or {@code country} otherwise). The country is the typed or printed one, Spain
 *   when none; a printed one that matches no country is what is missing, never a guessed one. The
 *   building number is NOT required: a blank one becomes {@code s/n}.</li>
 *   <li>Flag OFF: as before the flag, any of address, postal code, city or country is enough, and a
 *   printed country must match one.</li>
 * </ul>
 * Only the structured gap is ever told to a client ({@code missingDetail}, {@code
 * vendor_address_incomplete}); the flat one only decides whether {@code vendorAddress} is missing, so the
 * API with the flag off is what it was before ETP-6361.
 *
 * <p>The fields are named as the keys of {@code vendor.extracted} (and of the {@code newVendor.fields}
 * patch), not as the {@code C_Location} payload: {@code address}, {@code postalCode}, {@code city},
 * {@code countryName}.
 */
final class InvoiceInboxAddressGap {

  /** The key of the {@code validation} block that carries the details by missing code. */
  static final String MISSING_DETAIL = "missingDetail";
  /** {@link #toJson}: every field of the list is required. */
  static final String REQUIRE_ALL = "all";
  /** {@link #toJson}: one field of the list is enough. */
  static final String REQUIRE_ANY = "any";

  private final boolean structured;
  private final boolean requireAll;
  private final List<String> fields;

  private InvoiceInboxAddressGap(boolean structured, boolean requireAll, List<String> fields) {
    this.structured = structured;
    this.requireAll = requireAll;
    this.fields = List.copyOf(fields);
  }

  /** The fields still to fill, in a stable order; never empty. */
  List<String> fields() {
    return fields;
  }

  /** Whether the {@code structured-address-for-sepa} flag decided the rule. */
  boolean structured() {
    return structured;
  }

  /** Whether every field of {@link #fields()} is required, or one of them is enough. */
  boolean requireAll() {
    return requireAll;
  }

  /**
   * The gap of a new vendor.
   *
   * @param extracted  the {@code vendor.extracted} block, may be {@code null}
   * @param structured whether the structured-address flag is on for the account
   * @param countries  the countries to match the printed one against, asked only when needed
   * @return the gap, {@code null} when the address is usable
   */
  static InvoiceInboxAddressGap of(JSONObject extracted, boolean structured,
      Supplier<List<InvoiceInboxConfirmSeeds.CountryRow>> countries) {
    return structured ? structuredGap(extracted, countries) : flatGap(extracted, countries);
  }

  private static InvoiceInboxAddressGap structuredGap(JSONObject extracted,
      Supplier<List<InvoiceInboxConfirmSeeds.CountryRow>> countries) {
    List<String> missing = new ArrayList<>();
    if (StringUtils.isBlank(text(extracted, K_ADDRESS))) {
      missing.add(K_ADDRESS);
    }
    if (StringUtils.isBlank(text(extracted, K_CITY))) {
      missing.add(K_CITY);
    }
    if (InvoiceInboxConfirmSeeds.countryId(InvoiceInboxConfirmSeeds.printedCountry(extracted),
        countries.get()) == null) {
      missing.add(K_COUNTRY_NAME);
    }
    return missing.isEmpty() ? null : new InvoiceInboxAddressGap(true, true, missing);
  }

  private static InvoiceInboxAddressGap flatGap(JSONObject extracted,
      Supplier<List<InvoiceInboxConfirmSeeds.CountryRow>> countries) {
    if (!InvoiceInboxConfirmSeeds.hasUsableAddress(extracted)) {
      return new InvoiceInboxAddressGap(false, false,
          List.of(K_ADDRESS, K_POSTAL_CODE, K_CITY, K_COUNTRY_NAME));
    }
    String printed = InvoiceInboxConfirmSeeds.printedCountry(extracted);
    boolean unmatched = StringUtils.isNotBlank(printed)
        && InvoiceInboxConfirmSeeds.countryId(printed, countries.get()) == null;
    return unmatched ? new InvoiceInboxAddressGap(false, true, List.of(K_COUNTRY_NAME)) : null;
  }

  /**
   * The detail as the SPA reads it (only the structured gap is exposed): {@code {"structured": bool, "require": "all"|"any", "fields":
   * [...]}}.
   *
   * @return the object
   */
  JSONObject toJson() {
    try {
      return new JSONObject().put("structured", structured)
          .put("require", requireAll ? REQUIRE_ALL : REQUIRE_ANY).put("fields", new JSONArray(fields));
    } catch (JSONException e) {
      throw new IllegalStateException("Could not build the vendor address detail", e);
    }
  }

  /** The failure to record when the confirm finds this gap. */
  InvoiceInboxFailureDetail.Detail failure() {
    return InvoiceInboxFailureDetail.of(InvoiceInboxFailureDetail.VENDOR_ADDRESS_INCOMPLETE,
        InvoiceInboxFailureDetail.P_FIELDS, fields, InvoiceInboxFailureDetail.P_REQUIRE,
        requireAll ? REQUIRE_ALL : REQUIRE_ANY);
  }

  /**
   * The failure when the address handler refused required fields, named as its payload keys
   * ({@code streetName}, {@code cityName}, {@code country}): the same detail as {@link #failure()},
   * with the fields as the review names them. A key it does not know is kept as it is.
   *
   * @param payloadKeys the fields the handler reported
   * @return the failure
   */
  static InvoiceInboxFailureDetail.Detail incomplete(List<String> payloadKeys) {
    List<String> fields = new ArrayList<>();
    for (String key : payloadKeys) {
      fields.add(reviewKey(key));
    }
    return InvoiceInboxFailureDetail.of(InvoiceInboxFailureDetail.VENDOR_ADDRESS_INCOMPLETE,
        InvoiceInboxFailureDetail.P_FIELDS, fields, InvoiceInboxFailureDetail.P_REQUIRE,
        REQUIRE_ALL);
  }

  /**
   * The fields named by the address handler's {@code Missing required field(s): a, b} text; empty
   * when the reason is anything else.
   *
   * @param reason the reason of the failed operation
   * @return the field names, in order
   */
  static List<String> requiredIn(String reason) {
    String prefix = "Missing required field(s):";
    List<String> names = new ArrayList<>();
    if (reason != null && reason.startsWith(prefix)) {
      for (String name : reason.substring(prefix.length()).split(",")) {
        if (!name.isBlank()) {
          names.add(name.trim());
        }
      }
    }
    return names;
  }

  private static String reviewKey(String payloadKey) {
    switch (payloadKey) {
      case "streetName":
        return K_ADDRESS;
      case "cityName":
        return K_CITY;
      case "country":
        return K_COUNTRY_NAME;
      default:
        return payloadKey;
    }
  }

  private static String text(JSONObject object, String key) {
    Object value = object == null ? null : object.opt(key);
    return value instanceof String ? ((String) value).trim() : "";
  }
}
