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

import javax.servlet.http.HttpServletRequest;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.common.RequestTimingFilter;

/**
 * Summary of an MCP call for the slow-request log line (ETP-6560): the JSON-RPC method and, for
 * {@code tools/call}, the tool and its spec. Never the arguments, record ids or caller data.
 */
final class McpSlowRequestDetail {

  private static final Logger log = LogManager.getLogger(McpSlowRequestDetail.class);

  /** Longest client-supplied value (method, tool, spec) echoed into the slow-request line. */
  private static final int MAX_VALUE = 64;
  private static final String TOOLS_CALL = "tools/call";
  private static final String ARGUMENTS = "arguments";

  private McpSlowRequestDetail() {
  }

  /** Observability only: a failure here must never change the answer of the call. */
  static void publish(HttpServletRequest request, String method, String toolName,
      JSONObject params) {
    try {
      request.setAttribute(RequestTimingFilter.SLOW_REQUEST_DETAIL_ATTRIBUTE,
          describe(method, toolName, params));
    } catch (RuntimeException e) {
      log.debug("Could not publish the slow-request detail", e);
    }
  }

  static String describe(String method, String toolName, JSONObject params) {
    StringBuilder detail = new StringBuilder("mcp method=").append(sanitize(method));
    if (TOOLS_CALL.equals(method) && StringUtils.isNotBlank(toolName)) {
      detail.append(" tool=").append(sanitize(toolName));
      String spec = null;
      try {
        spec = ToolRegistry.resolveSpecName(toolName,
            params == null ? null : params.optJSONObject(ARGUMENTS));
      } catch (RuntimeException e) {
        log.debug("Could not resolve the spec of tool '{}' for the slow-request detail", toolName);
      }
      if (StringUtils.isNotBlank(spec)) {
        detail.append(" spec=").append(sanitize(spec));
      }
    }
    return detail.toString();
  }

  /** Whitelist {@code [A-Za-z0-9/_.:-]}, anything else becomes {@code ?}; bounded; null-safe. */
  static String sanitize(String value) {
    if (value == null) {
      return "";
    }
    String clean = value.replaceAll("[^A-Za-z0-9/_.:-]", "?");
    return clean.length() <= MAX_VALUE ? clean : clean.substring(0, MAX_VALUE);
  }
}
