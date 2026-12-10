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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.Test;

/**
 * Tool annotations (MCP 2025-03-26): every tool declares all four hints, and the read-only set is
 * pinned so a new tool must take an explicit position instead of inheriting a default.
 *
 * @covers com.etendoerp.go.mcp.McpToolAnnotations
 * @covers com.etendoerp.go.mcp.McpServlet
 */
class McpToolAnnotationsTest {

  /** Every fixed tool ToolRegistry publishes; keep in step with McpToolTitlesTest.FIXED_TOOLS. */
  private static final List<String> FIXED_TOOLS = List.of("etendo_discover", "etendo_list", "etendo_get",
      "etendo_create", "etendo_update", "etendo_delete", "etendo_selectors", "etendo_defaults", "etendo_schema",
      "etendo_batch", "etendo_action", "etendo_action_batch", "etendo_widget", "etendo_vector_search", "etendo_upload_image",
      "etendo_request_image_upload", "etendo_get_image_upload", "etendo_request_attachment_upload",
      "etendo_list_attachments", "etendo_delete_attachment", "etendo_get_document_pdf",
      "etendo_send_document_email", "etendo_request_document_extraction_upload",
      "etendo_extract_invoice_document", "etendo_generate_amortization_plan", "etendo_feedback", "docs",
      "etendo_job_status", "etendo_job_cancel", "etendo_whoami", "etendo_how_to", "etendo_routine",
      // ETP-6568: the consolidated report and upload tools.
      "etendo_report", "etendo_request_upload", "etendo_get_upload");

  @Test
  void readOnlySetIsPinned() {
    assertEquals(Set.of("etendo_list", "etendo_get", "etendo_schema", "etendo_discover", "etendo_selectors",
        "etendo_defaults", "docs", "etendo_widget", "etendo_vector_search", "etendo_get_image_upload",
        "etendo_list_attachments", "etendo_job_status", "etendo_whoami", "etendo_how_to",
        "etendo_report", "etendo_get_upload"),
        McpToolAnnotations.READ_ONLY);
    assertEquals(Set.of("etendo_send_document_email", "etendo_extract_invoice_document"),
        McpToolAnnotations.OPEN_WORLD);
  }

  @Test
  void batchIsOpenWorldOnlyWithItsStepsFlag() throws Exception {
    // ETP-6567: a step of the 'steps' form may send an email; without the flag the tool only creates.
    assertFalse(McpToolAnnotations.of("etendo_batch", false).getBoolean("openWorldHint"));
    JSONObject on = McpToolAnnotations.of("etendo_batch", true);
    assertTrue(on.getBoolean("openWorldHint"));
    assertTrue(on.getBoolean("destructiveHint"));
    assertFalse(McpToolAnnotations.of("etendo_create", true).getBoolean("openWorldHint"));
  }

  @Test
  void everyFixedToolTakesAnExplicitPosition() {
    Set<String> classified = new HashSet<>();
    for (Set<String> group : List.of(McpToolAnnotations.READ_ONLY, McpToolAnnotations.ADDITIVE,
        McpToolAnnotations.DELETE, McpToolAnnotations.MODIFYING)) {
      for (String tool : group) {
        assertTrue(classified.add(tool), tool + " is classified twice");
      }
    }
    for (String tool : FIXED_TOOLS) {
      assertTrue(classified.contains(tool), tool + " has no explicit annotation class");
    }
    for (String tool : McpConstants.TOOLS_RENAMED_FROM_NEO) {
      assertTrue(classified.contains(tool), tool + " has no explicit annotation class");
    }
  }

  @Test
  void hintsFollowTheClassification() throws Exception {
    assertHints("etendo_list", true, false, true);
    assertHints("generate_balance_sheet", true, false, true);
    assertHints("etendo_create", false, false, false);
    assertHints("etendo_feedback", false, false, false);
    assertHints("etendo_delete", false, true, true);
    assertHints("etendo_update", false, true, false);
    assertHints("etendo_batch", false, true, false);
    assertHints("etendo_action_batch", false, true, false);
    assertHints("etendo_job_status", true, false, true);
    // etendo-ai#53: reads the session context and nothing else; asking twice gives the same answer.
    assertHints("etendo_whoami", true, false, true);
    // ETP-6421: a fixed text; asking twice gives the same answer.
    assertHints("etendo_how_to", true, false, true);
    assertHints("etendo_job_cancel", false, true, false);
    assertHints("etendo_generate_amortization_plan", false, true, false);
    // ETP-5715: listing reads; the upload link is NOT additive because main:true replaces the
    // previous main file; deleting an attachment is the removal class.
    assertHints("etendo_list_attachments", true, false, true);
    // ETP-6583: renders and stores the PDF when it is missing or stale (ETP-6013) — a persisted
    // artifact, so not read-only; it removes nothing.
    assertHints("etendo_get_document_pdf", false, false, false);
    // ETP-5715: sending an email is neither read-only nor idempotent: a second call is a second
    // email (or a DUPLICATE refusal), and what was delivered cannot be taken back.
    assertHints("etendo_send_document_email", false, true, false);
    assertHints("etendo_request_attachment_upload", false, true, false);
    // ETP-6568: one report tool, read-only like every generate_* it replaced; the ticket lookup
    // reads. etendo_request_upload is NOT additive: purpose:"attachment", main:true replaces the
    // previous main file, the same reason etendo_request_attachment_upload is not.
    assertHints("etendo_report", true, false, true);
    assertHints("etendo_get_upload", true, false, true);
    assertHints("etendo_request_upload", false, true, false);
    // ETP-5715: staging a PDF adds a temporary file and a link and replaces nothing.
    assertHints("etendo_request_document_extraction_upload", false, false, false);
    // ETP-6583: caches its reading on a staged file (not read-only) and sends the PDF to an
    // external paid model (open-world); it changes nothing in the ERP.
    assertHints("etendo_extract_invoice_document", false, false, false);
    assertTrue(McpToolAnnotations.of("etendo_extract_invoice_document").getBoolean("openWorldHint"));
    assertHints("etendo_delete_attachment", false, true, true);
    assertHints("complete_order", false, true, false);
  }

  @Test
  void toolsListEntryCarriesTheFourHints() throws Exception {
    McpToolDefinition tool = new McpToolDefinition("etendo_get", "Get a record",
        Map.of("type", "object"));

    JSONObject entry = new McpServlet().describeTool(tool, "en_US");

    JSONObject annotations = entry.getJSONObject("annotations");
    assertEquals(4, annotations.length());
    assertTrue(annotations.getBoolean("readOnlyHint"));
    assertFalse(annotations.getBoolean("openWorldHint"));
  }

  @Test
  void onlyHowToAsksClaudeCodeToLoadItUpFront() throws Exception {
    McpServlet servlet = new McpServlet();
    JSONObject howTo = servlet.describeTool(McpHowToTool.definition(false), "en_US");
    assertTrue(howTo.getJSONObject("_meta").getBoolean("anthropic/alwaysLoad"));
    JSONObject get = servlet.describeTool(new McpToolDefinition("etendo_get", "Get a record",
        Map.of("type", "object")), "en_US");
    assertFalse(get.has("_meta"));
  }

  private static void assertHints(String tool, boolean readOnly, boolean destructive,
      boolean idempotent) throws Exception {
    JSONObject hints = McpToolAnnotations.of(tool, false);
    assertEquals(readOnly, hints.getBoolean("readOnlyHint"), tool);
    assertEquals(destructive, hints.getBoolean("destructiveHint"), tool);
    assertEquals(idempotent, hints.getBoolean("idempotentHint"), tool);
    // Only the tools that reach outside the ERP are open-world (ETP-5715): the email send (third
    // parties) and the document extraction (an external AI model); the attachment tools hand links
    // to the user and reach nobody else.
    assertEquals("etendo_send_document_email".equals(tool)
        || "etendo_extract_invoice_document".equals(tool),
        hints.getBoolean("openWorldHint"), tool);
  }
}
