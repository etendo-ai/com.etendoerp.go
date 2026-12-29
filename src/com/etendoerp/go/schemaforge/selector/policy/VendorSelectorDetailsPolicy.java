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
 * All portions are Copyright (C) 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */

package com.etendoerp.go.schemaforge.selector.policy;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.service.OBDal;
import org.openbravo.dal.service.OBQuery;
import org.openbravo.model.common.businesspartner.BusinessPartner;

import com.etendoerp.go.schemaforge.NeoResponse;
import com.etendoerp.go.schemaforge.PurchaseInvoiceOcrLookups;
import com.etendoerp.go.schemaforge.selector.meta.SelectorMeta;

/**
 * ETP-6361: the vendor selector also answers {@code taxId} and {@code city} for each option, so a
 * picker can show "tax id - city" under the name (the invoice inbox's vendor search). Applies to the
 * business-partner selector asked for vendors ({@code isVendor=Y}); the rows keep their {@code id}
 * and {@code label} and only gain the two keys, so no other consumer of the selector changes.
 *
 * <p>The tax id is the partner's {@code taxID}; the city is the one of its first (oldest) active
 * address, as the inbox's vendor details (same code). One query for the page's partners and one
 * for their addresses, never one per row. A failure leaves the response untouched.</p>
 */
public final class VendorSelectorDetailsPolicy implements SelectorEnrichmentPolicy {

  private static final Logger log = LogManager.getLogger(VendorSelectorDetailsPolicy.class);
  private static final String ENTITY_BUSINESS_PARTNER = "BusinessPartner";
  private static final String K_ITEMS = "items";
  private static final String K_ID = "id";

  public VendorSelectorDetailsPolicy() {
    // Stateless policy; public constructor supports registry composition without CDI.
  }

  @Override
  public boolean supports(SelectorMeta meta, Map<String, String> contextParams) {
    return meta != null && ENTITY_BUSINESS_PARTNER.equals(meta.entityName)
        && contextParams != null && "Y".equalsIgnoreCase(contextParams.get("isVendor"));
  }

  @Override
  public NeoResponse enrich(NeoResponse response, SelectorMeta meta,
      Map<String, String> contextParams) {
    JSONObject body = response == null ? null : response.getBody();
    JSONArray items = body == null ? null : body.optJSONArray(K_ITEMS);
    if (items == null || items.length() == 0) {
      return response;
    }
    try {
      Set<String> ids = new LinkedHashSet<>();
      for (int i = 0; i < items.length(); i++) {
        JSONObject item = items.optJSONObject(i);
        String id = item == null ? "" : item.optString(K_ID, "");
        if (!id.isEmpty()) {
          ids.add(id);
        }
      }
      put(items, details(ids));
    } catch (JSONException | RuntimeException e) {
      log.warn("Vendor selector details failed: {}", e.getClass().getSimpleName());
    }
    return response;
  }

  /** The partners of the page with their tax id and city, as {@code id -> [taxId, city]}. */
  private static Map<String, String[]> details(Set<String> ids) {
    Map<String, String[]> out = new java.util.HashMap<>();
    if (ids.isEmpty()) {
      return out;
    }
    OBQuery<BusinessPartner> query = OBDal.getInstance().createQuery(BusinessPartner.class,
        "as bp where bp.id in (:ids)");
    query.setNamedParameter("ids", ids);
    List<BusinessPartner> partners = new ArrayList<>(query.list());
    Map<String, String> cities = PurchaseInvoiceOcrLookups.firstCities(partners);
    for (BusinessPartner partner : partners) {
      out.put(partner.getId(), new String[] { StringUtils.trimToEmpty(partner.getTaxID()),
          cities.getOrDefault(partner.getId(), "") });
    }
    return out;
  }

  private static void put(JSONArray items, Map<String, String[]> details) throws JSONException {
    for (int i = 0; i < items.length(); i++) {
      JSONObject item = items.optJSONObject(i);
      String[] found = item == null ? null : details.get(item.optString(K_ID, ""));
      if (found != null) {
        item.put("taxId", found[0]).put("city", found[1]);
      }
    }
  }
}
