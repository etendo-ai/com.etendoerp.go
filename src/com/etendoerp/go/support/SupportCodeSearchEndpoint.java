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
import java.util.ArrayList;
import java.util.List;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.core.OBContext;

import com.etendoerp.go.common.GoAccountResolver;

/**
 * {@code POST /sws/support/code-search} — the lookup behind the Copilot's internal {@code search_code} tool
 * (Epic ETP-3504, 12-14). Only with {@link SupportFeatureFlags#supportCodeSearch} on (else 404, as if the
 * endpoint did not exist), and only for the AI BFF ({@link SupportBffAuth}: shared secret header; 404 when the secret is not
 * configured, 403 when it is missing or wrong). Same authentication and per-user rate limit as {@code /roadmap}
 * ({@link SupportDiagnostics#allowCall}). Body: {@code {terms:[...], area?}} (2 to 4 technical terms and an optional area hint) or, as before, {@code {query}}. Answer: {@code 200 {status, results}}, see
 * {@link SupportCodeSearch#search}; a healthy call is always a 200 (a refusal or failure of GitHub reads
 * {@code status: "unavailable"}).
 */
final class SupportCodeSearchEndpoint {

  private static final Logger log = LogManager.getLogger(SupportCodeSearchEndpoint.class);

  private static final String FIELD_QUERY = "query";
  private static final String FIELD_TERMS = "terms";
  private static final String FIELD_AREA = "area";
  private static final int MAX_AREA = 20;
  private static final int MAX_TERM = 40;

  private SupportCodeSearchEndpoint() {
  }

  /** The structured terms of the body: at most {@link SupportCodeTerms#MAX_TERMS} short strings; anything else is ignored. */
  static List<String> terms(JSONArray raw) {
    List<String> out = new ArrayList<>();
    for (int i = 0; raw != null && i < raw.length() && out.size() < SupportCodeTerms.MAX_TERMS; i++) {
      String t = SupportAppContext.cleanStr(raw.opt(i), MAX_TERM);
      if (t != null) {
        out.add(t);
      }
    }
    return out;
  }

  private static boolean enabled(SupportConversationStore store, SupportConversationsServlet.AuthContext ctx) {
    OBContext previous = store.enterTenantAdminMode(ctx.userId, ctx.roleId, ctx.clientId, ctx.orgId);
    try {
      return SupportFeatureFlags.supportCodeSearch(GoAccountResolver.currentAccountEmail(), ctx.clientId);
    } finally {
      store.restoreTenantContext(previous);
    }
  }

  /**
   * Handles the code search request.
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
            SupportConversationsServlet.MSG_UNKNOWN_ENDPOINT + "/code-search");
        return;
      }
      // Only the AI BFF may call it (shared secret the browser never has), not any customer with the flag.
      if (!SupportBffAuth.allow(request, response, SupportDiagnostics.configSource.get(), "/code-search")) {
        return;
      }
      if (!SupportDiagnostics.allowCall(ctx.userId)) {
        response.setHeader("Retry-After", String.valueOf(SupportDiagnostics.RATE_WINDOW.toSeconds()));
        SupportConversationsServlet.writeError(response, 429, "Too many requests");
        return;
      }
      JSONObject body = SupportRequestBody.parse(request, response);
      if (body == null) return;
      String query = SupportAppContext.cleanStr(body.opt(FIELD_QUERY), SupportCodeSearch.MAX_QUERY);
      List<String> terms = terms(body.optJSONArray(FIELD_TERMS));
      if (query == null && terms.isEmpty()) {
        SupportConversationsServlet.writeError(response, HttpServletResponse.SC_BAD_REQUEST,
            "Missing required field: terms (or query)");
        return;
      }
      String area = SupportAppContext.cleanStr(body.opt(FIELD_AREA), MAX_AREA);
      // Outside the tenant context on purpose: this waits on GitHub, not on the database.
      SupportConversationsServlet.writeJson(store, response, HttpServletResponse.SC_OK,
          SupportCodeSearch.search(terms, area, query, SupportDiagnostics.configSource.get()));
    } catch (Exception e) {
      log.error("Error searching the code", e);
      SupportConversationsServlet.writeError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
          SupportConversationsServlet.MSG_INTERNAL_ERROR);
    }
  }
}
