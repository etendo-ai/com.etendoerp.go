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
 * {@code POST /sws/support/roadmap} — the lookup behind the Copilot's {@code check_roadmap} tool (Epic
 * ETP-3504, 12-14). Only with {@link SupportFeatureFlags#supportRoadmapTool} on (else 404, as if the
 * endpoint did not exist), and only for the AI BFF ({@link SupportBffAuth}: shared secret header; 404 when the secret is not
 * configured, 403 when it is missing or wrong). Same authentication and the same per-user rate limit as {@code /diagnostics}
 * ({@link SupportDiagnostics#allowCall}). Body: {@code {topic}}: the feature the user asks about, in the
 * model's own words. Answer: {@code 200 {status, items, issues}}, see {@link SupportRoadmap#lookup}; a
 * healthy call is always a 200 (a failure of GitHub reads {@code status: "unavailable"}).
 */
final class SupportRoadmapEndpoint {

  private static final Logger log = LogManager.getLogger(SupportRoadmapEndpoint.class);

  private static final String FIELD_TOPIC = "topic";

  private SupportRoadmapEndpoint() {
  }

  private static boolean enabled(SupportConversationStore store, SupportConversationsServlet.AuthContext ctx) {
    OBContext previous = store.enterTenantAdminMode(ctx.userId, ctx.roleId, ctx.clientId, ctx.orgId);
    try {
      return SupportFeatureFlags.supportRoadmapTool(GoAccountResolver.currentAccountEmail(), ctx.clientId);
    } finally {
      store.restoreTenantContext(previous);
    }
  }

  /**
   * Flag {@code support-user-features}: each item that is matched to a product flag says which one and whether it is on
   * for the user ({@link SupportUserFeatures#annotate}). Off, the answer is not touched. Never fails the request.
   */
  private static void annotateWithUserFeatures(SupportConversationStore store, JSONObject answer,
      SupportConversationsServlet.AuthContext ctx) {
    OBContext previous = store.enterTenantAdminMode(ctx.userId, ctx.roleId, ctx.clientId, ctx.orgId);
    try {
      String email = GoAccountResolver.currentAccountEmail();
      if (SupportFeatureFlags.supportUserFeatures(email, ctx.clientId)) {
        SupportUserFeatures.annotate(answer.optJSONArray("items"), SupportUserFeatures.forAccount(email, ctx.clientId));
      }
    } catch (RuntimeException e) {
      log.warn("Could not add the user's features to the roadmap answer: {}", e.toString());
    } finally {
      store.restoreTenantContext(previous);
    }
  }

  /**
   * Handles the roadmap request.
   *
   * @param store the conversation store
   * @param request the request
   * @param response the response
   * @param ctx the authenticated identity
   * @throws IOException if an error response cannot be written
   */
  static void handle(SupportConversationStore store, HttpServletRequest request,
      HttpServletResponse response, SupportConversationsServlet.AuthContext ctx) throws IOException {
    try {
      if (!enabled(store, ctx)) {
        SupportConversationsServlet.writeError(response, HttpServletResponse.SC_NOT_FOUND,
            SupportConversationsServlet.MSG_UNKNOWN_ENDPOINT + "/roadmap");
        return;
      }
      // Only the AI BFF may call it (shared secret the browser never has), not any customer with the flag.
      if (!SupportBffAuth.allow(request, response, SupportDiagnostics.configSource.get(), "/roadmap")) {
        return;
      }
      if (!SupportDiagnostics.allowCall(ctx.userId)) {
        response.setHeader("Retry-After", String.valueOf(SupportDiagnostics.RATE_WINDOW.toSeconds()));
        SupportConversationsServlet.writeError(response, 429, "Too many requests");
        return;
      }
      JSONObject body = SupportRequestBody.parse(request, response);
      if (body == null) return;
      String topic = SupportAppContext.cleanStr(body.opt(FIELD_TOPIC), SupportRoadmap.MAX_TOPIC);
      if (topic == null) {
        SupportConversationsServlet.writeError(response, HttpServletResponse.SC_BAD_REQUEST,
            "Missing required field: topic");
        return;
      }
      // Outside the tenant context on purpose: this waits on GitHub, not on the database.
      JSONObject answer = SupportRoadmap.lookup(topic, SupportDiagnostics.configSource.get());
      annotateWithUserFeatures(store, answer, ctx);
      SupportConversationsServlet.writeJson(store, response, HttpServletResponse.SC_OK, answer);
    } catch (Exception e) {
      log.error("Error looking up the roadmap", e);
      SupportConversationsServlet.writeError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
          SupportConversationsServlet.MSG_INTERNAL_ERROR);
    }
  }
}
