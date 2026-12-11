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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.util.List;

import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.openbravo.model.ad.ui.Window;

import com.etendoerp.go.common.PublicUrlResolver;
import com.etendoerp.go.schemaforge.NeoMessageText;
import com.etendoerp.go.schemaforge.data.SFSpec;

/**
 * ETP-6609 — a window spec the app shows inside a page of another name declares that page in the
 * {@code window} section of its {@code MCP_CONFIG}, and {@code etendo_discover} links and names
 * that page instead of {@code {base}/{spec name}}, which the app does not serve.
 *
 * @covers com.etendoerp.go.mcp.McpWindowSection
 * @covers com.etendoerp.go.mcp.McpDiscoverTool
 * @covers com.etendoerp.go.mcp.McpToolTitles
 */
class McpWindowSectionTest {

  private static final String BASE = "https://go.example.com";
  private static final String NAME_KEY = "ETGO_FiscalConfigWindowName";
  private static final String FISCAL_CONFIG = "{\"window\":{\"path\":\"fiscal-config\","
      + "\"name\":\"" + NAME_KEY + "\",\"reason\":\"shown inside Fiscal Configuration\"}}";

  private static int seq;

  @BeforeEach
  void setUp() {
    McpConfigSections.resetForTests();
    McpConfigCache.invalidateAll();
  }

  @AfterEach
  void tearDown() {
    McpConfigCache.invalidateAll();
  }

  private static SFSpec spec(String name, String mcpConfig) {
    SFSpec spec = mock(SFSpec.class);
    when(spec.getId()).thenReturn("spec-" + (++seq));
    when(spec.getName()).thenReturn(name);
    when(spec.getSpecType()).thenReturn("W");
    when(spec.get(McpEntityConfig.PROPERTY_MCP_CONFIG)).thenReturn(mcpConfig);
    return spec;
  }

  /** The discover row of a W spec, with the app base URL configured. */
  private static JSONObject discoverRow(SFSpec spec) throws Exception {
    JSONObject row = new JSONObject();
    try (MockedStatic<PublicUrlResolver> urls =
        mockStatic(PublicUrlResolver.class, CALLS_REAL_METHODS)) {
      urls.when(PublicUrlResolver::resolveConfiguredAppBaseUrl).thenReturn(BASE);
      McpDiscoverTool.addWindowLinks(row, spec, "W", null);
    }
    return row;
  }

  @Test
  @DisplayName("a spec declaring its page is linked and named as that page, not by its spec name")
  void declaredPageIsLinkedAndNamed() throws Exception {
    SFSpec spec = spec("sii-config", FISCAL_CONFIG);
    try (MockedStatic<NeoMessageText> text = mockStatic(NeoMessageText.class)) {
      text.when(() -> NeoMessageText.text(NAME_KEY)).thenReturn("Configuración Fiscal");
      JSONObject row = discoverRow(spec);

      assertEquals(BASE + "/fiscal-config", row.getString(McpRecordUrls.KEY_WINDOW_URL));
      assertEquals("Configuración Fiscal", row.getString(McpToolTitles.KEY_WINDOW_NAME));
      assertEquals("{baseUrl}/fiscal-config/{id}",
          row.getString(McpRecordUrls.KEY_RECORD_URL_TEMPLATE));
    }
  }

  @Test
  @DisplayName("a page that opens no record by id keeps its window link and says recordLinks:false")
  void pageWithoutRecordsKeepsItsWindowLinkOnly() throws Exception {
    SFSpec spec = spec("sii-config", "{\"window\":{\"path\":\"fiscal-config\",\"records\":false,"
        + "\"reason\":\"shown inside Fiscal Configuration, which ignores the id\"}}");

    JSONObject row = discoverRow(spec);

    assertEquals(BASE + "/fiscal-config", row.getString(McpRecordUrls.KEY_WINDOW_URL));
    assertFalse(row.getBoolean(McpRecordUrls.KEY_RECORD_LINKS));
    assertFalse(row.has(McpRecordUrls.KEY_RECORD_URL_TEMPLATE));
    assertNull(McpWindowSection.recordPath(spec));
  }

  @Test
  @DisplayName("an API-only window spec gets no window link and recordLinks:false")
  void apiOnlyWindowSaysNoRecordLinks() throws Exception {
    SFSpec spec = spec("bp-location", null);
    Window inactive = mock(Window.class);
    when(inactive.getId()).thenReturn("121");
    when(inactive.isActive()).thenReturn(false);
    when(spec.getADWindow()).thenReturn(inactive);

    JSONObject row = discoverRow(spec);

    assertFalse(row.has(McpRecordUrls.KEY_WINDOW_URL));
    assertFalse(row.getBoolean(McpRecordUrls.KEY_RECORD_LINKS));
  }

  @Test
  @DisplayName("a spec without the section keeps {base}/{spec name} and its AD window name")
  void undeclaredSpecKeepsItsName() throws Exception {
    SFSpec spec = spec("price-list", null);
    Window window = mock(Window.class);
    when(window.getId()).thenReturn("146");
    when(window.isActive()).thenReturn(true);
    when(window.get(Window.PROPERTY_NAME, null, "146")).thenReturn("Price List");
    when(spec.getADWindow()).thenReturn(window);

    JSONObject row = discoverRow(spec);

    assertEquals(BASE + "/price-list", row.getString(McpRecordUrls.KEY_WINDOW_URL));
    assertEquals("Price List", row.getString(McpToolTitles.KEY_WINDOW_NAME));
  }

  @Test
  @DisplayName("an unusable MCP_CONFIG yields no windowUrl rather than the spec-name guess")
  void unusableConfigYieldsNoLink() throws Exception {
    SFSpec spec = spec("sii-config", "{\"window\":{\"path\":\"/fiscal-config\",\"reason\":\"r\"}}");

    JSONObject row = discoverRow(spec);

    assertFalse(row.has(McpRecordUrls.KEY_WINDOW_URL));
    assertNull(McpWindowSection.appPath(spec("sii-config", "{not json")));
  }

  @Test
  @DisplayName("a name key no source resolves is dropped, so the AD window name stays")
  void unresolvedNameKeyFallsBackToTheAdName() {
    SFSpec spec = spec("sii-config", FISCAL_CONFIG);
    Window window = mock(Window.class);
    when(window.getId()).thenReturn("W1");
    when(window.get(Window.PROPERTY_NAME, null, "W1")).thenReturn("SII Configuration");
    when(spec.getADWindow()).thenReturn(window);
    try (MockedStatic<NeoMessageText> text = mockStatic(NeoMessageText.class)) {
      text.when(() -> NeoMessageText.text(NAME_KEY)).thenReturn(NAME_KEY);

      assertNull(McpWindowSection.declaredName(spec));
      assertEquals("SII Configuration", McpToolTitles.windowNameForSpec(spec, null));
    }
  }

  @Test
  @DisplayName("a path-only section moves the link and keeps the AD window name")
  void pathOnlySectionKeepsTheAdName() {
    SFSpec spec = spec("sii-monitor",
        "{\"window\":{\"path\":\"fiscal-monitor\",\"reason\":\"shown inside Fiscal Monitor\"}}");

    assertEquals("fiscal-monitor", McpWindowSection.appPath(spec));
    assertNull(McpWindowSection.declaredName(spec));
  }

  @Test
  @DisplayName("a complete body validates")
  void validBodyHasNoProblems() throws Exception {
    assertEquals(List.of(), McpWindowSection.validate(
        new JSONObject(FISCAL_CONFIG).getJSONObject(McpWindowSection.NAME)));
    assertEquals(List.of(), McpWindowSection.validate(
        new JSONObject("{\"records\":false,\"reason\":\"page ignores the id\"}")));
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "{\"reason\":\"r\"}",
      "{\"path\":\"fiscal-config\"}",
      "{\"path\":\"/fiscal-config\",\"reason\":\"r\"}",
      "{\"path\":\"https://evil.example.com/x\",\"reason\":\"r\"}",
      "{\"path\":\"a//b\",\"reason\":\"r\"}",
      "{\"path\":3,\"reason\":\"r\"}",
      "{\"name\":\" \",\"reason\":\"r\"}",
      "{\"name\":true,\"reason\":\"r\"}",
      "{\"records\":\"no\",\"reason\":\"r\"}"
  })
  @DisplayName("a body without path, name or records, with a malformed one, or without reason is "
      + "refused")
  void invalidBodiesAreRefused(String body) throws Exception {
    assertFalse(McpWindowSection.validate(new JSONObject(body)).isEmpty(), body);
  }
}
