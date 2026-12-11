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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

/**
 * {@code InvoiceInboxHeaderHandler.afterHandle} (ETP-6361): the vendor state is added only to a CRUD LIST read.
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxHeaderHandler
 */
class InvoiceInboxHeaderHandlerAfterHandleTest {

  private final InvoiceInboxHeaderHandler handler = new InvoiceInboxHeaderHandler();

  private static JSONObject page() throws JSONException {
    JSONArray data = new JSONArray().put(new JSONObject().put("id", "D1").put("status", "READY")
        .put("businessPartner", "BP1"));
    return new JSONObject().put("response", new JSONObject().put("data", data));
  }

  private static NeoContext context(NeoEndpointType type, String recordId, String method, JSONObject body) {
    NeoContext context = mock(NeoContext.class);
    when(context.getEndpointType()).thenReturn(type);
    when(context.getRecordId()).thenReturn(recordId);
    when(context.getHttpMethod()).thenReturn(method);
    when(context.getPreviousResult()).thenReturn(NeoResponse.ok(body));
    return context;
  }

  @Test
  @DisplayName("an ACTION request is left alone")
  void skipsActions() throws JSONException {
    try (MockedStatic<InvoiceInboxVendorState> state = Mockito.mockStatic(InvoiceInboxVendorState.class)) {
      assertNull(handler.afterHandle(context(NeoEndpointType.ACTION, null, "GET", page())));
      state.verifyNoInteractions();
    }
  }

  @Test
  @DisplayName("a single record (with a record id) is left alone")
  void skipsASingleRecord() throws JSONException {
    try (MockedStatic<InvoiceInboxVendorState> state = Mockito.mockStatic(InvoiceInboxVendorState.class)) {
      assertNull(handler.afterHandle(context(NeoEndpointType.CRUD, "D1", "GET", page())));
      state.verifyNoInteractions();
    }
  }

  @Test
  @DisplayName("any non-CRUD sub-endpoint (selector, defaults, callout, display) is left alone")
  void skipsNonCrudEndpoints() throws JSONException {
    try (MockedStatic<InvoiceInboxVendorState> state = Mockito.mockStatic(InvoiceInboxVendorState.class)) {
      for (NeoEndpointType type : NeoEndpointType.values()) {
        if (type != NeoEndpointType.CRUD) {
          assertNull(handler.afterHandle(context(type, null, "GET", page())), type.name());
        }
      }
      state.verifyNoInteractions();
    }
  }

  @Test
  @DisplayName("a non-GET read or an empty page is left alone")
  void skipsNonGetAndEmptyPages() throws JSONException {
    try (MockedStatic<InvoiceInboxVendorState> state = Mockito.mockStatic(InvoiceInboxVendorState.class)) {
      assertNull(handler.afterHandle(context(NeoEndpointType.CRUD, null, "POST", page())));
      JSONObject empty = new JSONObject().put("response", new JSONObject().put("data", new JSONArray()));
      assertNull(handler.afterHandle(context(NeoEndpointType.CRUD, null, "GET", empty)));
      state.verifyNoInteractions();
    }
  }

  @Test
  @DisplayName("a CRUD list read is enriched and answered with the same body")
  void enrichesAListPage() throws JSONException {
    JSONObject body = page();
    try (MockedStatic<InvoiceInboxVendorState> state = Mockito.mockStatic(InvoiceInboxVendorState.class)) {
      state.when(() -> InvoiceInboxVendorState.enrich(Mockito.any(JSONArray.class))).thenAnswer(invocation -> {
        ((JSONArray) invocation.getArgument(0)).getJSONObject(0).put("vendorState", "linked");
        return null;
      });

      NeoResponse response = handler.afterHandle(context(NeoEndpointType.CRUD, null, "GET", body));

      assertNotNull(response);
      assertSame(body, response.getBody());
      assertEquals("linked", body.getJSONObject("response").getJSONArray("data").getJSONObject(0).getString("vendorState"));
    }
  }

  @Test
  @DisplayName("the real enrichment of a page whose rows need no read adds the state without touching the database")
  void enrichesWithTheRealState() throws JSONException {
    JSONObject body = page();

    NeoResponse response = handler.afterHandle(context(NeoEndpointType.CRUD, null, "GET", body));

    assertNotNull(response);
    assertEquals("linked", body.getJSONObject("response").getJSONArray("data").getJSONObject(0).getString("vendorState"));
  }
}
