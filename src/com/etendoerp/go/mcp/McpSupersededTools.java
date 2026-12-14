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

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

/**
 * The redirect note of the tools ETP-6568 replaced.
 *
 * <p>The nine {@code generate_<report>} tools and the five upload tools are no longer published in
 * {@code tools/list}, but a call to one still runs exactly as before (prompts and test suites outside
 * this module name them). Its answer then carries a second content item,
 * {@code {"supersededBy":{"tool":…,"arguments":{…},"hint":…}}}, so an agent that reads it moves to
 * the new tool.</p>
 *
 * <p>The note is appended as a separate item and the first item is never touched: its text is the
 * handler's own answer, and parsing and re-serialising it would rewrite numbers (see the class
 * javadoc of {@link McpResponseSanitizer}).</p>
 */
final class McpSupersededTools {

  private static final String KEY_SUPERSEDED_BY = "supersededBy";

  private McpSupersededTools() {
  }

  /**
   * Whether a tool name is one ETP-6568 replaced.
   *
   * @param toolName the called tool
   * @return true for a {@code generate_*} report name or one of {@link McpConstants#SUPERSEDED_TOOLS}
   */
  static boolean isSuperseded(String toolName) {
    return toolName != null && (toolName.startsWith(McpConstants.GENERATE_PREFIX)
        || McpConstants.SUPERSEDED_TOOLS.containsKey(toolName));
  }

  /**
   * Adds the redirect note to the result of an old-name call.
   *
   * @param mcpResult the handler's MCP result (success or {@code isError}); {@code null} is returned as is
   * @param oldName   the tool name the caller used
   * @param args      the call arguments, only read to say which {@code spec} to pass
   * @return {@code mcpResult} with one more {@code text} content item; unchanged when the name is
   *         not a superseded one or the result has no content array
   */
  static JSONObject annotate(JSONObject mcpResult, String oldName, JSONObject args) {
    if (mcpResult == null || !isSuperseded(oldName)) {
      return mcpResult;
    }
    JSONArray content = mcpResult.optJSONArray("content");
    if (content == null) {
      return mcpResult;
    }
    try {
      JSONObject note = new JSONObject();
      JSONObject redirect = new JSONObject();
      redirect.put("tool", replacement(oldName));
      redirect.put("arguments", replacementArguments(oldName, args));
      redirect.put(McpConstants.KEY_HINT, "'" + oldName + "' still works but is no longer listed. "
          + "Call " + replacement(oldName) + " with these arguments from now on.");
      note.put(KEY_SUPERSEDED_BY, redirect);
      JSONObject item = new JSONObject();
      item.put("type", "text");
      item.put("text", note.toString());
      content.put(item);
      return mcpResult;
    } catch (JSONException e) {
      throw new McpToolException("Error building the supersededBy note", e);
    }
  }

  /** The tool an old name was replaced by. */
  static String replacement(String oldName) {
    String fixed = McpConstants.SUPERSEDED_TOOLS.get(oldName);
    return fixed != null ? fixed : McpConstants.TOOL_NEO_REPORT;
  }

  private static JSONObject replacementArguments(String oldName, JSONObject args)
      throws JSONException {
    JSONObject out = new JSONObject();
    switch (oldName) {
      case McpConstants.TOOL_NEO_REQUEST_IMAGE_UPLOAD:
      case McpConstants.TOOL_NEO_UPLOAD_IMAGE:
        out.put(McpConstants.PARAM_PURPOSE, McpConstants.PURPOSE_IMAGE);
        break;
      case McpConstants.TOOL_NEO_REQUEST_ATTACHMENT_UPLOAD:
        out.put(McpConstants.PARAM_PURPOSE, McpConstants.PURPOSE_ATTACHMENT);
        break;
      case McpConstants.TOOL_NEO_REQUEST_DOCUMENT_EXTRACTION_UPLOAD:
        out.put(McpConstants.PARAM_PURPOSE, McpConstants.PURPOSE_INVOICE_EXTRACTION);
        break;
      case McpConstants.TOOL_NEO_GET_IMAGE_UPLOAD:
        out.put(McpImageTools.PARAM_TOKEN,
            args != null ? args.optString(McpImageTools.PARAM_TOKEN, "<the token>") : "<the token>");
        break;
      default:
        // generate_<snake spec>: the report is now a `spec` argument.
        out.put(McpConstants.PARAM_SPEC, ToolRegistry.resolveSpecName(oldName, args));
        break;
    }
    return out;
  }

  /**
   * Runs one of the three image tools ETP-6568 replaced and annotates its answer.
   *
   * @param toolName  the old image tool name
   * @param arguments the call arguments
   * @return the handler's result with the {@code supersededBy} note
   * @throws JSONException when the result cannot be built
   */
  static JSONObject runImageTool(String toolName, JSONObject arguments)
      throws JSONException {
    JSONObject result;
    if (McpConstants.TOOL_NEO_REQUEST_IMAGE_UPLOAD.equals(toolName)) {
      result = McpImageTools.requestUpload(arguments);
    } else if (McpConstants.TOOL_NEO_UPLOAD_IMAGE.equals(toolName)) {
      result = McpImageTools.uploadImage(arguments);
    } else {
      result = McpImageTools.getUpload(arguments);
    }
    return annotate(McpToolResponses.imageToolResult(result), toolName, arguments);
  }
}
