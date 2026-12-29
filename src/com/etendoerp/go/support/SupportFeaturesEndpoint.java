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

package com.etendoerp.go.support;

import java.io.IOException;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.core.OBContext;

import com.etendoerp.go.common.GoAccountResolver;

/**
 * {@code POST /sws/support/features} — what the Copilot's {@code my_features} tool asks (Epic ETP-3504, 12-15): the
 * state, for the caller's account and tenant, of every product flag ({@link SupportUserFeatures#list}). Only with
 * {@link SupportFeatureFlags#supportUserFeatures} on (else 404, as if the endpoint did not exist), and only for the AI
 * BFF ({@link SupportBffAuth}: shared secret header; 404 when none is configured, 403 when it is missing or wrong).
 * Same authentication and per-user rate limit as {@code /roadmap}. No body is read. Answer:
 * {@code 200 {features:[{key, enabled, jira?, title}]}}; nothing else leaves the core.
 */
final class SupportFeaturesEndpoint {

  private static final Logger log = LogManager.getLogger(SupportFeaturesEndpoint.class);

  private SupportFeaturesEndpoint() {
  }

  /**
   * Handles the features request.
   *
   * @param store the conversation store
   * @param request the request
   * @param response the response
   * @param ctx the authenticated identity
   * @throws IOException if an error response cannot be written
   */
  static void handle(SupportConversationStore store, HttpServletRequest request,
      HttpServletResponse response, SupportConversationsServlet.AuthContext ctx) throws IOException {
    OBContext previous = store.enterTenantAdminMode(ctx.userId, ctx.roleId, ctx.clientId, ctx.orgId);
    try {
      String email = GoAccountResolver.currentAccountEmail();
      if (!SupportFeatureFlags.supportUserFeatures(email, ctx.clientId)) {
        SupportConversationsServlet.writeError(response, HttpServletResponse.SC_NOT_FOUND,
            SupportConversationsServlet.MSG_UNKNOWN_ENDPOINT + "/features");
        return;
      }
      // Only the AI BFF may call it (shared secret the browser never has), not any customer with the flag.
      if (!SupportBffAuth.allow(request, response, SupportDiagnostics.configSource.get(), "/features")) {
        return;
      }
      if (!SupportDiagnostics.allowCall(ctx.userId)) {
        response.setHeader("Retry-After", String.valueOf(SupportDiagnostics.RATE_WINDOW.toSeconds()));
        SupportConversationsServlet.writeError(response, 429, "Too many requests");
        return;
      }
      JSONObject out = new JSONObject().put("features", SupportUserFeatures.list(SupportUserFeatures.forAccount(email, ctx.clientId)));
      SupportConversationsServlet.writeJson(store, response, HttpServletResponse.SC_OK, out);
    } catch (Exception e) {
      log.error("Error listing the product features", e);
      SupportConversationsServlet.writeError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
          SupportConversationsServlet.MSG_INTERNAL_ERROR);
    } finally {
      store.restoreTenantContext(previous);
    }
  }
}
