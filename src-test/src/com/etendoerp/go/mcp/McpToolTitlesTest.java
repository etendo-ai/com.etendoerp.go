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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.openbravo.dal.core.OBContext;
import org.openbravo.model.ad.system.Language;
import org.openbravo.model.ad.ui.Process;
import org.openbravo.model.ad.ui.Window;

import com.etendoerp.go.schemaforge.NeoHandler;
import com.etendoerp.go.schemaforge.data.SFEntity;
import com.etendoerp.go.schemaforge.data.SFSpec;
import com.etendoerp.go.schemaforge.util.NeoHandlerLookup;

/**
 * Unit tests for {@link McpToolTitles}.
 *
 * @covers com.etendoerp.go.mcp.McpToolTitles
 */
class McpToolTitlesTest {

  private static final String[] FIXED_TOOLS = { "etendo_discover", "etendo_list", "etendo_get",
      "etendo_create", "etendo_update", "etendo_delete", "etendo_selectors", "etendo_defaults", "etendo_schema",
      "etendo_batch", "etendo_action", "etendo_action_batch", "etendo_widget", "etendo_vector_search", "etendo_upload_image",
      "etendo_request_image_upload", "etendo_get_image_upload", "etendo_request_attachment_upload",
      "etendo_list_attachments", "etendo_delete_attachment", "etendo_get_document_pdf",
      "etendo_send_document_email", "etendo_request_document_extraction_upload",
      "etendo_extract_invoice_document", "etendo_generate_amortization_plan", "etendo_feedback", "docs",
      "etendo_job_status", "etendo_job_cancel", "etendo_whoami", "etendo_how_to", "etendo_routine",
      // ETP-6568: the consolidated report and upload tools.
      "etendo_report", "etendo_request_upload", "etendo_get_upload" };

  @Test
  @DisplayName("Fixed tools resolve from the catalog in the user's language")
  void fixedToolsAreLocalized() {
    assertEquals("List records", McpToolTitles.of(McpConstants.TOOL_NEO_LIST, "en_US"));
    assertEquals("Listar registros", McpToolTitles.of(McpConstants.TOOL_NEO_LIST, "es_ES"));
    assertEquals("Buscar en la documentación", McpToolTitles.of(McpConstants.TOOL_DOCS, "es_ES"));
  }

  @Test
  @DisplayName("Every Spanish variant is served by the es catalog")
  void spanishVariantsShareTheCatalog() {
    assertEquals("Listar registros", McpToolTitles.of(McpConstants.TOOL_NEO_LIST, "es_AR"));
  }

  @Test
  @DisplayName("An unknown or blank language falls back to English")
  void unknownLanguageFallsBackToEnglish() {
    assertEquals("List records", McpToolTitles.of(McpConstants.TOOL_NEO_LIST, "pt_BR"));
    assertEquals("List records", McpToolTitles.of(McpConstants.TOOL_NEO_LIST, null));
    assertEquals("List records", McpToolTitles.of(McpConstants.TOOL_NEO_LIST, " "));
  }

  @ParameterizedTest
  @ValueSource(strings = { "en_US", "es_ES" })
  @DisplayName("Every fixed tool has a catalog title and none exposes the tool-name prefix")
  void everyFixedToolHasANeoFreeTitle(String language) {
    for (String tool : FIXED_TOOLS) {
      String title = McpToolTitles.of(tool, language);
      assertFalse(title.toLowerCase().contains("neo"), tool + " -> " + title);
      assertFalse(title.contains("_"), tool + " is not in the catalog: " + title);
    }
  }

  @Test
  @DisplayName("Tools missing from the catalog are humanized, dropping the etendo_ prefix")
  void uncatalogedToolsAreHumanized() {
    assertEquals("Complete order", McpToolTitles.of("complete_order", "es_ES"));
    assertEquals("Generate tax report", McpToolTitles.of("generate_tax_report", "en_US"));
    assertEquals("Some new tool", McpToolTitles.of("etendo_some_new_tool", "en_US"));
  }

  @Test
  @DisplayName("Null, blank and degenerate names do not throw")
  void degenerateNamesAreSafe() {
    assertEquals("", McpToolTitles.of(null, "es_ES"));
    assertEquals("", McpToolTitles.of("  ", "es_ES"));
    assertEquals("etendo_", McpToolTitles.of("etendo_", "es_ES"));
  }

  @Test
  @DisplayName("An explicit title on the definition wins over the catalog")
  void explicitTitleWins() {
    McpToolDefinition withTitle = new McpToolDefinition("complete_order", "d", null,
        "Completar pedido");
    McpToolDefinition withoutTitle = new McpToolDefinition(McpConstants.TOOL_NEO_GET, "d", null);
    assertEquals("Completar pedido", McpToolTitles.resolve(withTitle, "en_US"));
    assertEquals("Obtener registro", McpToolTitles.resolve(withoutTitle, "es_ES"));
  }

  @Test
  @DisplayName("A spec title is the translated AD_Process name, else the AD_Window name")
  void specTitleComesFromTheTranslatedAdName() {
    Language language = mock(Language.class);

    Process process = mock(Process.class);
    when(process.getId()).thenReturn("P1");
    when(process.get(Process.PROPERTY_NAME, language, "P1")).thenReturn(" Completar pedido ");
    SFSpec processSpec = mock(SFSpec.class);
    when(processSpec.getProcess()).thenReturn(process);
    assertEquals("Completar pedido", McpToolTitles.fromSpec(processSpec, language));

    Window window = mock(Window.class);
    when(window.getId()).thenReturn("W1");
    when(window.get(Window.PROPERTY_NAME, language, "W1")).thenReturn("Informe de impuestos");
    SFSpec windowSpec = mock(SFSpec.class);
    when(windowSpec.getADWindow()).thenReturn(window);
    assertEquals("Informe de impuestos", McpToolTitles.fromSpec(windowSpec, language));
  }

  @Test
  @DisplayName("A spec with no AD process or window, or a blank name, yields no title")
  void specWithoutAdNameYieldsNull() {
    assertNull(McpToolTitles.fromSpec(mock(SFSpec.class), null));

    Process process = mock(Process.class);
    when(process.getId()).thenReturn("P1");
    when(process.get(Process.PROPERTY_NAME, null, "P1")).thenReturn("  ");
    SFSpec spec = mock(SFSpec.class);
    when(spec.getProcess()).thenReturn(process);
    assertNull(McpToolTitles.fromSpec(spec, null));
  }

  @Test
  @DisplayName("windowNameForSpec returns the window name, never the process, and is total")
  void windowNameForSpecReturnsTheWindowName() {
    Window window = mock(Window.class);
    when(window.getId()).thenReturn("W1");
    when(window.get(Window.PROPERTY_NAME, null, "W1")).thenReturn(" Price List ");
    Process process = mock(Process.class);
    when(process.getId()).thenReturn("P1");
    when(process.get(Process.PROPERTY_NAME, null, "P1")).thenReturn("Process name");
    SFSpec spec = mock(SFSpec.class);
    when(spec.getADWindow()).thenReturn(window);
    when(spec.getProcess()).thenReturn(process);
    assertEquals("Price List", McpToolTitles.windowNameForSpec(spec));

    assertNull(McpToolTitles.windowNameForSpec(mock(SFSpec.class)));

    SFSpec failing = mock(SFSpec.class);
    when(failing.getADWindow()).thenThrow(new IllegalStateException("boom"));
    assertNull(McpToolTitles.windowNameForSpec(failing));
  }

  @Test
  @DisplayName("windowNameForSpec names the window in the token user's language (es_ES: Tarifa)")
  void windowNameForSpecUsesTheUsersLanguage() {
    Language spanish = mock(Language.class);
    OBContext context = mock(OBContext.class);
    when(context.getLanguage()).thenReturn(spanish);
    Window window = mock(Window.class);
    when(window.getId()).thenReturn("W1");
    when(window.get(Window.PROPERTY_NAME, null, "W1")).thenReturn("Price List");
    when(window.get(Window.PROPERTY_NAME, spanish, "W1")).thenReturn("Tarifa");
    SFSpec spec = mock(SFSpec.class);
    when(spec.getADWindow()).thenReturn(window);
    try (MockedStatic<OBContext> obContext = mockStatic(OBContext.class)) {
      obContext.when(OBContext::getOBContext).thenReturn(context);
      assertEquals("Tarifa", McpToolTitles.windowNameForSpec(spec));
    }
  }
  @Test
  @DisplayName("windowNameForSpec prefers the header customization's name (ETP-6365), else the AD one")
  void windowNameForSpecPrefersTheCustomizationName() {
    Window window = mock(Window.class);
    when(window.getId()).thenReturn("116");
    when(window.get(Window.PROPERTY_NAME, null, "116")).thenReturn("Rangos de conversión");
    SFSpec spec = mock(SFSpec.class);
    when(spec.getADWindow()).thenReturn(window);
    SFEntity header = mock(SFEntity.class);
    NeoHandler renamed = mock(NeoHandler.class);
    when(renamed.windowDisplayName()).thenReturn(Optional.of(" Conversión de divisas "));
    NeoHandler plain = mock(NeoHandler.class);
    when(plain.windowDisplayName()).thenReturn(Optional.empty());
    try (MockedStatic<NeoHandlerLookup> lookup = mockStatic(NeoHandlerLookup.class)) {
      lookup.when(() -> NeoHandlerLookup.forEntityQuietly(header)).thenReturn(renamed);
      assertEquals("Conversión de divisas", McpToolTitles.windowNameForSpec(spec, header));

      lookup.when(() -> NeoHandlerLookup.forEntityQuietly(header)).thenReturn(plain);
      assertEquals("Rangos de conversión", McpToolTitles.windowNameForSpec(spec, header));

      lookup.when(() -> NeoHandlerLookup.forEntityQuietly(header)).thenReturn(null);
      assertEquals("Rangos de conversión", McpToolTitles.windowNameForSpec(spec, header));

      lookup.when(() -> NeoHandlerLookup.forEntityQuietly(header))
          .thenThrow(new IllegalStateException("boom"));
      assertEquals("Rangos de conversión", McpToolTitles.windowNameForSpec(spec, header));
    }
    assertEquals("Rangos de conversión", McpToolTitles.windowNameForSpec(spec, null));
  }
}
