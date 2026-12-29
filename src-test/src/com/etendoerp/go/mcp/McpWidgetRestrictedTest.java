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
package com.etendoerp.go.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import com.etendoerp.go.schemaforge.NeoContext;
import com.etendoerp.go.schemaforge.NeoHandler;
import com.etendoerp.go.schemaforge.NeoResponse;
import com.etendoerp.go.schemaforge.WidgetAccessPolicy;
import com.etendoerp.go.schemaforge.data.SFEntity;
import com.etendoerp.go.schemaforge.data.SFSpec;
import com.etendoerp.go.schemaforge.util.NeoHandlerLookup;

/**
 * ETP-5850: a widget the role may not see answers the dashboard an empty list flagged
 * {@code restricted}. Through the MCP that empty list read as "no data in the period", so
 * {@code etendo_widget} answers the role's 403 instead; an empty list of a granted widget is still
 * "no data" and passes through.
 *
 * <p>ETP-6712: the forwarded {@code params} pass the NEO query-parameter guard, because the widget
 * handler is called directly and no servlet gate sees them. Mockito only: the live-CDI widget test
 * skips without a running Etendo.
 *
 * @covers com.etendoerp.go.mcp.McpWidgetHandler
 */
class McpWidgetRestrictedTest {

  private static JSONObject widgetBody(boolean restricted) throws Exception {
    JSONObject response = new JSONObject().put("data", new JSONArray()).put("count", 0);
    if (restricted) {
      response.put(WidgetAccessPolicy.KEY_RESTRICTED, true);
    }
    return new JSONObject().put("response", response);
  }

  @Test
  @DisplayName("a denied widget is refused with 403, naming the widget, not answered empty")
  void deniedWidgetIsForbidden() throws Exception {
    JSONObject refusal = McpWidgetHandler.refusalIfRestricted(widgetBody(true), "revenue-trend");

    assertEquals(McpConstants.STATUS_FORBIDDEN, refusal.getInt(McpConstants.KEY_STATUS));
    assertEquals(McpConstants.ERROR_FORBIDDEN, refusal.getString(McpConstants.KEY_ERROR));
    assertTrue(refusal.getString(McpConstants.KEY_DETAIL).contains("revenue-trend"));
    assertEquals(McpConstants.TOOL_NEO_WIDGET, refusal.getString("tool"));
  }

  @Test
  @DisplayName("an empty widget the role may see is still 'no data', not a refusal")
  void grantedEmptyWidgetPassesThrough() throws Exception {
    assertNull(McpWidgetHandler.refusalIfRestricted(widgetBody(false), "revenue-trend"));
  }

  /**
   * Runs {@code etendo_widget} for {@code kpis} with {@code params}, the spec, entity and handler
   * lookups stubbed. Returns the handler so the test can see whether it ran.
   */
  private static NeoHandler runWidget(JSONObject params,
      java.util.function.Consumer<NeoHandler> then) throws Exception {
    NeoHandler handler = mock(NeoHandler.class);
    SFSpec spec = mock(SFSpec.class);
    when(spec.getId()).thenReturn("spec-1");
    try (MockedStatic<McpToolRouterSupport> support = mockStatic(McpToolRouterSupport.class);
        MockedStatic<NeoHandlerLookup> lookup = mockStatic(NeoHandlerLookup.class)) {
      support.when(() -> McpToolRouterSupport.findActiveSpecByName(any())).thenReturn(spec);
      support.when(() -> McpToolRouterSupport.findIncludedEntity(any(), any()))
          .thenReturn(mock(SFEntity.class));
      lookup.when(() -> NeoHandlerLookup.forEntity(any())).thenReturn(handler);
      when(handler.handle(any())).thenReturn(NeoResponse.ok(widgetBody(false)));
      JSONObject args = new JSONObject().put(McpConstants.PARAM_WIDGET, McpConstants.WIDGET_KPIS);
      if (params != null) {
        args.put(McpConstants.PARAM_PARAMS, params);
      }
      try {
        McpWidgetHandler.handle(args);
      } finally {
        then.accept(handler);
      }
    }
    return handler;
  }

  @Test
  @DisplayName("ETP-6712: a refused forwarded params value is a 422 and the handler never runs")
  void aRefusedForwardedParameterIsA422AndTheHandlerIsNotCalled() throws Exception {
    JSONObject[] refused = {
        new JSONObject().put("_sortBy", "fn(name)"),
        new JSONObject().put("range", "last30d").put("_orderBy", "fn(name)"),
        new JSONObject().put("criteria", "[{\"operator\":\"exists\",\"existsQuery\":\"x\"}]"),
        new JSONObject().put("_summary", "{\"amount\":\"fn\"}") };
    for (JSONObject params : refused) {
      NeoHandler[] seen = new NeoHandler[1];
      McpRoutingException e = assertThrows(McpRoutingException.class,
          () -> runWidget(params, h -> seen[0] = h));
      assertEquals(McpConstants.ERROR_VALIDATION, e.getErrorCode());
      JSONObject envelope = new JSONObject(
          McpToolResponses.buildRoutingErrorBody(e, McpConstants.TOOL_NEO_WIDGET));
      assertEquals(McpConstants.STATUS_UNPROCESSABLE, envelope.getInt(McpConstants.KEY_STATUS));
      assertTrue(params.has(e.getField()), params + " vs " + e.getField());
      verify(seen[0], never()).handle(any());
    }
  }

  @Test
  @DisplayName("ETP-6712: a plain range still reaches the handler as a query param")
  void aPlainRangeStillWorks() throws Exception {
    NeoHandler[] seen = new NeoHandler[1];

    runWidget(new JSONObject().put("range", "last30d"), h -> seen[0] = h);

    ArgumentCaptor<NeoContext> context = ArgumentCaptor.forClass(NeoContext.class);
    verify(seen[0]).handle(context.capture());
    assertEquals("last30d", context.getValue().getQueryParams().get("range"));
  }
}
