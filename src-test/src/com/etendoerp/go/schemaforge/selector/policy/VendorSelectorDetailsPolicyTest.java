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

package com.etendoerp.go.schemaforge.selector.policy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.openbravo.dal.service.OBDal;
import org.openbravo.dal.service.OBQuery;
import org.openbravo.model.common.businesspartner.BusinessPartner;

import com.etendoerp.go.schemaforge.NeoResponse;
import com.etendoerp.go.schemaforge.PurchaseInvoiceOcrLookups;
import com.etendoerp.go.schemaforge.selector.meta.SelectorMeta;

/**
 * The vendor selector answers the tax id and the city of each option (ETP-6361).
 *
 * @covers com.etendoerp.go.schemaforge.selector.policy.VendorSelectorDetailsPolicy
 */
class VendorSelectorDetailsPolicyTest {

  private final VendorSelectorDetailsPolicy policy = new VendorSelectorDetailsPolicy();

  private static SelectorMeta partnerMeta() {
    return new SelectorMeta("BusinessPartner", "name", null);
  }

  @Test
  @DisplayName("it supports the business partner selector asked for vendors and nothing else")
  void supportsOnlyVendorPartners() {
    assertTrue(policy.supports(partnerMeta(), Map.of("isVendor", "Y")));
    assertTrue(policy.supports(partnerMeta(), Map.of("isVendor", "y")));
    assertFalse(policy.supports(partnerMeta(), Map.of("isVendor", "N")));
    assertFalse(policy.supports(partnerMeta(), Map.of("isCustomer", "Y")));
    assertFalse(policy.supports(partnerMeta(), null));
    assertFalse(policy.supports(new SelectorMeta("Product", "name", null), Map.of("isVendor", "Y")));
    assertFalse(policy.supports(null, Map.of("isVendor", "Y")));
  }

  @Test
  @DisplayName("each option gains taxId and city with one partner query; id and label are kept")
  @SuppressWarnings("unchecked")
  void addsTaxIdAndCity() throws JSONException {
    BusinessPartner first = mock(BusinessPartner.class);
    when(first.getId()).thenReturn("BP1");
    when(first.getTaxID()).thenReturn(" B12345678 ");
    BusinessPartner second = mock(BusinessPartner.class);
    when(second.getId()).thenReturn("BP2");
    when(second.getTaxID()).thenReturn(null);
    OBDal dal = mock(OBDal.class);
    OBQuery<BusinessPartner> query = mock(OBQuery.class);
    when(dal.createQuery(eq(BusinessPartner.class), anyString())).thenReturn(query);
    when(query.list()).thenReturn(List.of(first, second));
    NeoResponse response = response("BP1", "BP2", "BP3");

    try (MockedStatic<OBDal> dalStatic = mockStatic(OBDal.class);
        MockedStatic<PurchaseInvoiceOcrLookups> lookups = mockStatic(PurchaseInvoiceOcrLookups.class)) {
      dalStatic.when(OBDal::getInstance).thenReturn(dal);
      lookups.when(() -> PurchaseInvoiceOcrLookups.firstCities(any())).thenReturn(Map.of("BP1", "Madrid"));

      NeoResponse enriched = policy.enrich(response, partnerMeta(), Map.of("isVendor", "Y"));

      assertSame(response, enriched);
    }

    JSONArray items = response.getBody().getJSONArray("items");
    assertEquals("B12345678", items.getJSONObject(0).getString("taxId"));
    assertEquals("Madrid", items.getJSONObject(0).getString("city"));
    assertEquals("", items.getJSONObject(1).getString("taxId"));
    assertEquals("", items.getJSONObject(1).getString("city"));
    assertFalse(items.getJSONObject(2).has("taxId"), "a partner that was not found is left as it was");
    assertEquals("BP1", items.getJSONObject(0).getString("id"));
    assertEquals("Name BP1", items.getJSONObject(0).getString("label"));
    verify(dal, times(1)).createQuery(eq(BusinessPartner.class), anyString());
  }

  @Test
  @DisplayName("an empty page, or one without items, is returned untouched and queries nothing")
  void emptyPageQueriesNothing() throws JSONException {
    OBDal dal = mock(OBDal.class);
    NeoResponse empty = NeoResponse.ok(new JSONObject().put("items", new JSONArray()));
    NeoResponse none = NeoResponse.ok(new JSONObject());

    try (MockedStatic<OBDal> dalStatic = mockStatic(OBDal.class)) {
      dalStatic.when(OBDal::getInstance).thenReturn(dal);

      assertSame(empty, policy.enrich(empty, partnerMeta(), Map.of("isVendor", "Y")));
      assertSame(none, policy.enrich(none, partnerMeta(), Map.of("isVendor", "Y")));
    }

    verify(dal, times(0)).createQuery(eq(BusinessPartner.class), anyString());
  }

  @Test
  @DisplayName("a failing lookup leaves the answer as the selector built it")
  void aFailureLeavesTheResponse() throws JSONException {
    OBDal dal = mock(OBDal.class);
    when(dal.createQuery(eq(BusinessPartner.class), anyString()))
        .thenThrow(new IllegalStateException("db"));
    NeoResponse response = response("BP1");

    try (MockedStatic<OBDal> dalStatic = mockStatic(OBDal.class)) {
      dalStatic.when(OBDal::getInstance).thenReturn(dal);

      assertSame(response, policy.enrich(response, partnerMeta(), Map.of("isVendor", "Y")));
    }

    assertFalse(response.getBody().getJSONArray("items").getJSONObject(0).has("taxId"));
  }

  private static NeoResponse response(String... ids) throws JSONException {
    JSONArray items = new JSONArray();
    for (String id : ids) {
      items.put(new JSONObject().put("id", id).put("label", "Name " + id));
    }
    return NeoResponse.ok(new JSONObject().put("items", items));
  }
}
