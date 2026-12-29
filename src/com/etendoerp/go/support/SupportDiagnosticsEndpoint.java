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
 * {@code POST /sws/support/diagnostics} — what the Copilot gets beyond the manual when it answers
 * support itself (Epic ETP-3504, fusion Copilot + ValerIA, phase F3): the product roadmap and the open
 * issues (known failures), the known-errors catalogue and the server log of the failed requests. Only
 * with {@link SupportFeatureFlags#copilotNativeSupport} on (else 404, as if the endpoint did not exist).
 * Body: {@code {question, context?}} ({@code question}: the user's last message; {@code context}: the
 * app context, validated like the escalation's; {@code skipRoadmap}: with the roadmap-tool flag on, the
 * roadmap and the open issues are not looked up). Answer: {@code 200 {roadmap:[{titulo, estado}],
 * issues:[{titulo}], knownErrors:[{explicacion, queHacer?}], serverLog?: "text"}}, everything
 * already filtered and masked. Fail-soft: a part that fails or is slow comes back empty (the three run
 * in parallel inside {@link SupportDiagnostics#TOTAL_BUDGET}), so a healthy call is always a 200.
 * See {@link SupportDiagnostics}.
 */
final class SupportDiagnosticsEndpoint {

  private static final Logger log = LogManager.getLogger(SupportDiagnosticsEndpoint.class);

  private static final String FIELD_QUESTION = "question";
  private static final String FIELD_SKIP_ROADMAP = "skipRoadmap";
  /** Longest question looked at; a longer one is cut. */
  static final int MAX_DIAGNOSTICS_QUESTION = 1000;

  private SupportDiagnosticsEndpoint() {
  }

  /** Whether the native support flag is on for the request's account and tenant. */
  private static boolean nativeSupportEnabled(SupportConversationStore store,
      SupportConversationsServlet.AuthContext ctx) {
    OBContext previous = store.enterTenantAdminMode(ctx.userId, ctx.roleId, ctx.clientId, ctx.orgId);
    try {
      return SupportFeatureFlags.copilotNativeSupport(GoAccountResolver.currentAccountEmail(), ctx.clientId);
    } finally {
      store.restoreTenantContext(previous);
    }
  }

  /** Whether the roadmap tool flag is on for the request's account and tenant. */
  private static boolean roadmapToolEnabled(SupportConversationStore store,
      SupportConversationsServlet.AuthContext ctx) {
    OBContext previous = store.enterTenantAdminMode(ctx.userId, ctx.roleId, ctx.clientId, ctx.orgId);
    try {
      return SupportFeatureFlags.supportRoadmapTool(GoAccountResolver.currentAccountEmail(), ctx.clientId);
    } finally {
      store.restoreTenantContext(previous);
    }
  }

  /**
   * Handles the diagnostics request.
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
      if (!nativeSupportEnabled(store, ctx)) {
        SupportConversationsServlet.writeError(response, HttpServletResponse.SC_NOT_FOUND,
            SupportConversationsServlet.MSG_UNKNOWN_ENDPOINT + "/diagnostics");
        return;
      }
      // Each call spends GitHub and Datadog quota: a few per minute per user, in memory.
      if (!SupportDiagnostics.allowCall(ctx.userId)) {
        response.setHeader("Retry-After", String.valueOf(SupportDiagnostics.RATE_WINDOW.toSeconds()));
        SupportConversationsServlet.writeError(response, 429, "Too many requests");
        return;
      }
      JSONObject body = SupportRequestBody.parse(request, response);
      if (body == null) return;
      String question = SupportAppContext.cleanStr(body.opt(FIELD_QUESTION), MAX_DIAGNOSTICS_QUESTION);
      JSONObject context = SupportAppContext.sanitize(body.optJSONObject(SupportAppContext.FIELD_CONTEXT));
      String environment = SupportIntegrationClient.resolveEnvironment(request.getServerName());
      // The Copilot that has the check_roadmap tool (flag support-roadmap-tool) asks GitHub through it, and
      // says so with skipRoadmap; honoured only then, so the old behaviour cannot be switched by a body field.
      boolean skipRoadmap = body.optBoolean(FIELD_SKIP_ROADMAP, false) && roadmapToolEnabled(store, ctx);
      // Outside the tenant context on purpose: this waits on GitHub and Datadog, not on the database.
      SupportConversationsServlet.writeJson(store, response, HttpServletResponse.SC_OK,
          SupportDiagnostics.run(question == null ? "" : question, context, environment, !skipRoadmap));
    } catch (Exception e) {
      log.error("Error building the support diagnostics", e);
      SupportConversationsServlet.writeError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
          SupportConversationsServlet.MSG_INTERNAL_ERROR);
    }
  }
}
