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

import java.util.concurrent.Callable;

import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.common.NeoRequestLogContext;

/**
 * ETP-6278: runs an MCP tool call inside the log route of the call (neo_spec / neo_entity), so every
 * log line it produces, a write failure included, carries it; the previous values come back on
 * close, also when the call throws.
 */
final class McpLogRoute {

  private McpLogRoute() {
  }

  /** Runs {@code call} with the route of {@code specName} and the {@code entity} argument. */
  static JSONObject call(String specName, JSONObject arguments, Callable<JSONObject> call)
      throws Exception {
    String entity = arguments == null ? null : arguments.optString(McpConstants.PARAM_ENTITY, null);
    try (NeoRequestLogContext.Scope routeScope = NeoRequestLogContext.route(specName, entity)) {
      return call.call();
    }
  }
}
