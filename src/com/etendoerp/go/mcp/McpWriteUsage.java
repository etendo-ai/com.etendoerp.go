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
 * All portions are Copyright (C) 2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */

package com.etendoerp.go.mcp;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.schemaforge.NeoWriteUsage;

/**
 * ETP-6557 — the business write event ({@link NeoWriteUsage}) of a single MCP write: an
 * {@code etendo_create}, {@code etendo_update}, {@code etendo_delete}, {@code etendo_action}, and
 * each document of {@code etendo_action_batch}. Wrapped around the handler in
 * {@code McpToolRouter}, so a routine step, which routes through the same router, is recorded too.
 * {@code etendo_batch} is not wrapped: its operations are recorded one by one by
 * {@code BatchService} on the {@code mcp_batch} channel.
 *
 * <p>The outcome is the tool result's error flag (a refusal is an error envelope, not an
 * exception); a handler that throws is recorded as {@link McpConstants#ERROR_SERVER} and the
 * exception propagates unchanged.</p>
 */
final class McpWriteUsage {

  private static final Logger log = LogManager.getLogger(McpWriteUsage.class);

  /** A tool handler that writes. */
  @FunctionalInterface
  interface WriteCall {
    // Mirrors the router's handlers, which declare the checked exceptions of the DAL and of
    // NeoButtonActionHelper.
    JSONObject run() throws Exception; // NOSONAR java:S112
  }

  private McpWriteUsage() {
  }

  /**
   * Runs one MCP write and records it.
   *
   * @param specName the spec the call addresses
   * @param args     the tool arguments ({@code entity}, {@code id})
   * @param action   the {@link NeoWriteUsage} action
   * @param call     the handler
   * @return what the handler returned
   * @throws Exception whatever the handler threw
   */
  static JSONObject recordCall(String specName, JSONObject args, String action, WriteCall call)
      throws Exception { // NOSONAR java:S112 — see WriteCall
    long startedAt = System.nanoTime();
    JSONObject result = null;
    try {
      result = call.run();
      return result;
    } finally {
      NeoWriteUsage.recordWrite(write(specName, args, action, result,
          Math.max(0L, (System.nanoTime() - startedAt) / 1_000_000L)));
    }
  }

  /**
   * The write a tool call made, read from its arguments and result. Never throws.
   *
   * @param result the tool result, or null when the handler threw
   */
  static NeoWriteUsage.Write write(String specName, JSONObject args, String action,
      JSONObject result, long durationMs) {
    boolean ok = result != null && !McpUsageTelemetry.isError(result);
    String errorCode = null;
    if (!ok) {
      errorCode = result == null ? McpConstants.ERROR_SERVER
          : StringUtils.defaultIfBlank(McpUsageTelemetry.errorCodeFrom(result),
              McpConstants.ERROR_SERVER);
    }
    String entity = args != null ? args.optString(McpConstants.PARAM_ENTITY, null) : null;
    String recordId = args != null
        ? StringUtils.trimToNull(args.optString(McpConstants.PARAM_ID, null))
        : null;
    if (recordId == null && ok) {
      recordId = createdId(result);
    }
    return new NeoWriteUsage.Write(specName, entity, action, ok, errorCode, recordId, durationMs);
  }

  /**
   * The id of the record a create answered with: {@code data.id}, or a root {@code id}, of the
   * result's JSON text.
   */
  static String createdId(JSONObject result) {
    try {
      JSONArray content = result != null ? result.optJSONArray("content") : null;
      JSONObject first = content != null && content.length() > 0 ? content.optJSONObject(0) : null;
      String text = first != null ? StringUtils.trimToNull(first.optString("text", null)) : null;
      if (text == null || !text.startsWith("{")) {
        return null;
      }
      JSONObject body = new JSONObject(text);
      JSONObject data = body.optJSONObject("data");
      String id = data != null ? data.optString(McpConstants.PARAM_ID, null) : null;
      return StringUtils.trimToNull(id != null ? id : body.optString(McpConstants.PARAM_ID, null));
    } catch (Exception e) {
      log.debug("Could not read the created record id off an MCP tool result.", e);
      return null;
    }
  }
}
