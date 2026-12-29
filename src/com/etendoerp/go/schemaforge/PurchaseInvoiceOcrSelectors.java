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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.schemaforge.data.SFSpec;

/**
 * How the purchase-invoice OCR lookups ask the invoice header's own selectors ({@code C_BPartner_ID},
 * {@code C_BPartner_Location_ID}): the context the form hands them and the call itself, which never
 * throws. Used by {@link PurchaseInvoiceOcrLookups}.
 */
final class PurchaseInvoiceOcrSelectors {

  private static final Logger log = LogManager.getLogger(PurchaseInvoiceOcrLookups.class);
  private static final String SPEC = "purchase-invoice";
  private static final String HEADER = "header";
  private static final String KEY_ID = "id";

  private PurchaseInvoiceOcrSelectors() {
  }

  /** What the invoice form hands the vendor selectors. */
  static Map<String, String> vendorContext() {
    return new HashMap<>(Map.of("isSOTrx", "N", "isVendor", "Y"));
  }

  static List<JSONObject> selectorItems(String column, String search, int limit,
      Map<String, String> context) {
    List<JSONObject> out = new ArrayList<>();
    NeoResponse response = selector(column, search, limit, context);
    JSONArray items = response == null || response.getBody() == null ? null
        : response.getBody().optJSONArray("items");
    for (int i = 0; items != null && i < items.length(); i++) {
      JSONObject item = items.optJSONObject(i);
      if (item != null && !StringUtils.isBlank(item.optString(KEY_ID, ""))) {
        out.add(item);
      }
    }
    return out;
  }

  /**
   * The invoice header's own selector, or {@code null} when it cannot be asked or answers a failure.
   * Every failure is logged with its kind only (spec missing, HTTP status, exception class): never
   * document text, names or ids.
   */
  static NeoResponse selector(String column, String search, int limit,
      Map<String, String> context) {
    try {
      SFSpec spec = NeoServletSupport.findSpec(SPEC);
      if (spec == null) {
        log.warn("OCR selector {} not asked: spec {} not found", column, SPEC);
        return null;
      }
      NeoResponse response = NeoSelectorService.querySelector(spec.getId(), HEADER, column, search,
          limit, 0, context);
      if (response.getHttpStatus() >= 400) {
        log.warn("OCR selector {} answered HTTP {}", column, response.getHttpStatus());
        return null;
      }
      return response;
    } catch (RuntimeException e) {
      log.warn("OCR selector {} lookup failed: {}", column, e.getClass().getSimpleName());
      return null;
    }
  }
}
