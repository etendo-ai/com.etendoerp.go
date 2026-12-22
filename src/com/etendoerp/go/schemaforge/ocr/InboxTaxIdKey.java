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

import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.schemaforge.util.TaxIdKeySuggester;

/**
 * The vendor's tax id key ({@code C_BPartner.EM_OBTIK_Tax_ID_Key}, public name {@code taxIdKey}) of a
 * document's {@code vendor.extracted} block (ETP-6843): seeded by the matcher with
 * {@link TaxIdKeySuggester}, edited by the person with {@code newVendor}, sent at confirm as
 * {@code oBTIKTaxIDKey}. A document stored before the key existed has none: it is read as the suggestion.
 */
public final class InboxTaxIdKey {

  /** The key of the value in {@code vendor.extracted}. */
  public static final String KEY = "taxIdKey";

  private static final String K_COUNTRY = "country";
  private static final String K_COUNTRY_NAME = "countryName";
  private static final String K_TAX_ID = "taxId";

  private InboxTaxIdKey() {
  }

  /**
   * The suggestion for a vendor block: its country (the typed {@code countryName}, else the printed
   * {@code country}) and its tax id.
   *
   * @param lookups   the lookups that resolve the country, may be {@code null}
   * @param extracted the {@code vendor.extracted} block, may be {@code null}
   * @return the suggested key
   */
  public static String suggested(OcrLookups lookups, JSONObject extracted) {
    String typed = extracted == null ? "" : extracted.optString(K_COUNTRY_NAME, "").trim();
    String printed = typed.isEmpty() && extracted != null
        ? extracted.optString(K_COUNTRY, "").trim() : typed;
    String taxId = extracted == null ? "" : extracted.optString(K_TAX_ID, "");
    OcrLookups.CountryFacts facts = printed.isEmpty() || lookups == null ? null
        : lookups.countryFactsByPrinted(printed).orElse(null);
    return TaxIdKeySuggester.suggest(facts == null ? null : facts.isoCode(),
        facts != null && facts.euCountry(), taxId);
  }

  /**
   * The key the vendor is created with: the stored one when it is a valid one, else the suggestion.
   *
   * @param lookups   the lookups that resolve the country, may be {@code null}
   * @param extracted the {@code vendor.extracted} block
   * @return the key, {@code "1"} to {@code "7"}
   */
  public static String effective(OcrLookups lookups, JSONObject extracted) {
    String stored = extracted == null ? "" : extracted.optString(KEY, "");
    return TaxIdKeySuggester.isValid(stored) ? stored : suggested(lookups, extracted);
  }

  /**
   * Seeds the key of a block that has none.
   *
   * @param lookups   the lookups that resolve the country, may be {@code null}
   * @param extracted the {@code vendor.extracted} block, written here
   * @throws JSONException when the block cannot be written
   */
  public static void seed(OcrLookups lookups, JSONObject extracted) throws JSONException {
    extracted.put(KEY, suggested(lookups, extracted));
  }
}
