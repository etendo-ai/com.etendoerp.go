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

import java.util.LinkedHashSet;
import java.util.Set;

import javax.servlet.http.HttpServletRequest;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.common.RequestTimingFilter;
import com.etendoerp.go.schemaforge.BatchJobService;

/**
 * Summary of an MCP call for the slow-request log line (ETP-6560): the JSON-RPC method and, for
 * {@code tools/call}, the tool and its spec. Never the arguments, record ids or caller data.
 *
 * <p>{@code etendo_batch} carries its specs per operation or step, so its detail names the number of
 * operations (or steps), whether it is asynchronous and the distinct, bounded and sanitized specs
 * (ETP-6698). Never a body, an operation id or a record id.</p>
 */
final class McpSlowRequestDetail {

  private static final Logger log = LogManager.getLogger(McpSlowRequestDetail.class);

  /** Longest client-supplied value (method, tool, spec) echoed into the slow-request line. */
  private static final int MAX_VALUE = 64;
  private static final String ARGUMENTS = "arguments";
  /** Most distinct specs listed for an {@code etendo_batch} call; more are cut with {@code +...}. */
  private static final int MAX_BATCH_SPECS = 5;
  private static final String SPEC = "spec";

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
    if (McpServlet.TOOLS_CALL.equals(method) && StringUtils.isNotBlank(toolName)) {
      detail.append(" tool=").append(sanitize(toolName));
      JSONObject arguments = params == null ? null : params.optJSONObject(ARGUMENTS);
      String spec = null;
      try {
        spec = ToolRegistry.resolveSpecName(toolName, arguments);
      } catch (RuntimeException e) {
        log.debug("Could not resolve the spec of tool '{}' for the slow-request detail", toolName);
      }
      if (StringUtils.isNotBlank(spec)) {
        detail.append(" spec=").append(sanitize(spec));
      }
      if (McpConstants.TOOL_NEO_BATCH.equals(toolName)) {
        appendBatchSummary(detail, arguments);
      }
    }
    return detail.toString();
  }

  /**
   * Adds {@code ops=<n> async=<bool> specs=a+b} (or {@code steps=<n> specs=a+b}) for an
   * {@code etendo_batch} call. Reads only counts, the async flag and spec strings, with no database
   * access; on malformed arguments it appends nothing.
   */
  private static void appendBatchSummary(StringBuilder detail, JSONObject arguments) {
    if (arguments == null) {
      return;
    }
    try {
      StringBuilder summary = new StringBuilder();
      Set<String> specs = new LinkedHashSet<>();
      JSONArray steps = arguments.optJSONArray(McpBatchSteps.PARAM_STEPS);
      if (steps != null) {
        summary.append(" steps=").append(steps.length());
        // follow-up: Per-step timing for the etendo_batch steps form
        for (int i = 0; i < steps.length(); i++) {
          JSONObject step = steps.optJSONObject(i);
          JSONObject args = step == null ? null : step.optJSONObject(McpRoutineSteps.STEP_ARGS);
          Object spec = args == null ? null : args.opt(SPEC);
          if (spec instanceof String && !((String) spec).startsWith("$")) {
            specs.add(sanitize((String) spec));
          }
        }
      } else {
        JSONArray operations = arguments.optJSONArray("operations");
        if (operations == null) {
          return;
        }
        summary.append(" ops=").append(operations.length()).append(" async=")
            .append(arguments.optBoolean(BatchJobService.PARAM_ASYNC, true));
        for (int i = 0; i < operations.length(); i++) {
          JSONObject op = operations.optJSONObject(i);
          Object spec = op == null ? null : op.opt(SPEC);
          if (spec instanceof String && StringUtils.isNotBlank((String) spec)) {
            specs.add(sanitize((String) spec));
          }
        }
      }
      if (!specs.isEmpty()) {
        summary.append(" specs=");
        int shown = 0;
        for (String spec : specs) {
          if (shown == MAX_BATCH_SPECS) {
            summary.append("+...");
            break;
          }
          if (shown > 0) {
            summary.append('+');
          }
          summary.append(spec);
          shown++;
        }
      }
      detail.append(summary);
    } catch (RuntimeException e) {
      log.debug("Could not summarize the etendo_batch arguments for the slow-request detail");
    }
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
