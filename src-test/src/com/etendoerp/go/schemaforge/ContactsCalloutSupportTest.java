/*
 *************************************************************************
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
 *************************************************************************
 */
package com.etendoerp.go.schemaforge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.stream.Stream;

import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Unit tests for the callout strip of the contacts {@code C_BPartner} entities without a legacy
 * handler: the non-column {@code ismulticurrencyenabled} key that core's Payment Method callout
 * returns is dropped on CALLOUT, and every other surface is left to the default service.
 * {@code BusinessPartnerHandlerTest} covers the same strip for {@code businessPartner}.
 *
 * @covers com.etendoerp.go.schemaforge.ContactsCalloutSupport
 * @covers com.etendoerp.go.schemaforge.ContactsCustomerHandler
 * @covers com.etendoerp.go.schemaforge.ContactsVendorCreditorHandler
 */
class ContactsCalloutSupportTest {

  static Stream<NeoHandler> handlers() {
    return Stream.of(new ContactsCustomerHandler(), new ContactsVendorCreditorHandler());
  }

  private static NeoContext context(NeoEndpointType type, NeoResponse previous) {
    NeoContext ctx = mock(NeoContext.class);
    when(ctx.getEndpointType()).thenReturn(type);
    when(ctx.getHttpMethod()).thenReturn("POST");
    when(ctx.getPreviousResult()).thenReturn(previous);
    return ctx;
  }

  private static JSONObject calloutBody() throws Exception {
    JSONObject body = new JSONObject();
    body.put("updates", new JSONObject()
        .put("ismulticurrencyenabled", new JSONObject().put("value", "N"))
        .put("account", new JSONObject().put("value", "ACC_ID")));
    body.put("combos", new JSONObject()
        .put("ismulticurrencyenabled", new JSONObject().put("selected", "N")));
    return body;
  }

  @ParameterizedTest
  @MethodSource("handlers")
  void calloutDropsNonColumnKeyAndKeepsRealUpdates(NeoHandler handler) throws Exception {
    JSONObject body = calloutBody();
    NeoResponse previous = NeoResponse.ok(body);

    NeoResponse result = handler.afterHandle(context(NeoEndpointType.CALLOUT, previous));

    assertSame(previous, result);
    assertFalse(body.getJSONObject("updates").has("ismulticurrencyenabled"));
    assertFalse(body.getJSONObject("combos").has("ismulticurrencyenabled"));
    assertEquals("ACC_ID",
        body.getJSONObject("updates").getJSONObject("account").getString("value"));
  }

  @ParameterizedTest
  @MethodSource("handlers")
  void calloutWithoutNonColumnKeyKeepsResponse(NeoHandler handler) throws Exception {
    JSONObject body = new JSONObject()
        .put("updates", new JSONObject().put("account", new JSONObject().put("value", "ACC_ID")));

    assertNull(handler.afterHandle(context(NeoEndpointType.CALLOUT, NeoResponse.ok(body))));
    assertTrue(body.getJSONObject("updates").has("account"));
  }

  @ParameterizedTest
  @MethodSource("handlers")
  void nonCalloutSurfacesFallThrough(NeoHandler handler) throws Exception {
    JSONObject body = calloutBody();
    NeoContext crud = context(NeoEndpointType.CRUD, NeoResponse.ok(body));

    assertNull(handler.handle(crud));
    assertNull(handler.afterHandle(crud));
    assertTrue(body.getJSONObject("updates").has("ismulticurrencyenabled"));
  }

  @ParameterizedTest
  @MethodSource("handlers")
  void calloutWithoutPreviousResultIsIgnored(NeoHandler handler) {
    assertNull(handler.afterHandle(context(NeoEndpointType.CALLOUT, null)));
  }
}
