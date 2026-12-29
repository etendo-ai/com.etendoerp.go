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

package com.etendoerp.go.schemaforge.util;

import java.util.Locale;
import java.util.Set;

/**
 * The suggested value of the vendor's tax id key ({@code C_BPartner.EM_OBTIK_Tax_ID_Key}, "Clave NIF
 * Pais Residencia") for a vendor the invoice inbox is about to create (ETP-6843). Pure: no database, no
 * lookup; the caller resolves the country.
 *
 * <p>The contacts handler validates the tax id as a Spanish NIF only when the key is {@code "1"} (the
 * default when it is omitted), a passport when it is {@code "3"}, and accepts anything for the others,
 * so a foreign vendor created with the default key is refused for its tax id. Rules, in order:</p>
 * <ol>
 *   <li>The country is Spain, or blank or unknown: {@code "1"}, unless the tax id starts with the VAT
 *       prefix of another EU country ({@link #EU_VAT_PREFIXES}), which says the vendor is a community
 *       one: {@code "2"}.</li>
 *   <li>An EU country other than Spain ({@code C_Country.EM_Eucntry_IsEuCountry}): {@code "2"}.</li>
 *   <li>Any other country: {@code "4"}.</li>
 * </ol>
 * <p>No VIES check, no check digit: the suggestion is only a seed the person can change.</p>
 */
public final class TaxIdKeySuggester {

  /** The key of a Spanish NIF (the handler's default). */
  public static final String KEY_SPANISH = "1";
  /** The key of a community (EU, not Spanish) operator. */
  public static final String KEY_EU = "2";
  /** The key of any other foreign id. */
  public static final String KEY_OTHER = "4";
  /** The lowest and highest allowed key. */
  public static final int KEY_MIN = 1;
  public static final int KEY_MAX = 7;

  private static final String SPAIN = "ES";
  private static final int PREFIX_LENGTH = 2;

  /**
   * The VAT prefixes of the EU countries other than Spain. Greece is {@code EL} in VAT ids (its ISO
   * code is {@code GR}, accepted too as the spelling some documents use).
   */
  static final Set<String> EU_VAT_PREFIXES = Set.of("AT", "BE", "BG", "CY", "CZ", "DE", "DK", "EE",
      "EL", "GR", "FI", "FR", "HR", "HU", "IE", "IT", "LT", "LU", "LV", "MT", "NL", "PL", "PT", "RO",
      "SE", "SI", "SK");

  private TaxIdKeySuggester() {
  }

  /**
   * The suggested key.
   *
   * @param countryIso the ISO code of the vendor's country, {@code null} or blank when the document
   *                   prints none or it could not be resolved
   * @param euCountry  whether that country is an EU one (ignored when there is no country)
   * @param taxId      the tax id as printed, may be {@code null}
   * @return {@code "1"}, {@code "2"} or {@code "4"}
   */
  public static String suggest(String countryIso, boolean euCountry, String taxId) {
    String iso = countryIso == null ? "" : countryIso.trim().toUpperCase(Locale.ROOT);
    if (iso.isEmpty() || SPAIN.equals(iso)) {
      return startsWithEuVatPrefix(taxId) ? KEY_EU : KEY_SPANISH;
    }
    return euCountry ? KEY_EU : KEY_OTHER;
  }

  /**
   * Whether a stored or sent key is one of the allowed ones.
   *
   * @param key the key
   * @return {@code true} for {@code "1"} to {@code "7"}
   */
  public static boolean isValid(String key) {
    return key != null && key.length() == 1 && key.charAt(0) >= '0' + KEY_MIN
        && key.charAt(0) <= '0' + KEY_MAX;
  }

  /** Two letters of an EU country other than Spain followed by the rest of the id (cleaned first). */
  static boolean startsWithEuVatPrefix(String taxId) {
    if (taxId == null) {
      return false;
    }
    String clean = taxId.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "");
    return clean.length() > PREFIX_LENGTH && EU_VAT_PREFIXES.contains(clean.substring(0, PREFIX_LENGTH));
  }
}
