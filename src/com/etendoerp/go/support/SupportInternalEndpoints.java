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
import java.util.List;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.schemaforge.data.SupportConversation;

/**
 * The unauthenticated {@code /internal/*} endpoints of {@link SupportConversationsServlet} (ticket
 * linking and human takeover), called by the ADK with the shared {@code X-Internal-Secret}.
 */
final class SupportInternalEndpoints {

  private static final Logger log = LogManager.getLogger(SupportInternalEndpoints.class);

  private static final String HEADER_INTERNAL_SECRET = "X-Internal-Secret";
  private static final String MSG_INVALID_SECRET = "Invalid secret";

  private SupportInternalEndpoints() {
  }

  private static boolean isInvalidWebhookSecret(HttpServletRequest request) {
    return !SupportConversationsServlet.secretMatches(SupportConversationsServlet.webhookSecret,
        request.getHeader(HEADER_INTERNAL_SECRET));
  }

  /**
   * {@code POST /internal/set-ticket}: links a conversation to the Jira ticket the ADK created.
   *
   * @param store the conversation store
   * @param request the request
   * @param response the response
   * @throws IOException if the response cannot be written
   */
  static void handleSetTicket(SupportConversationStore store, HttpServletRequest request,
      HttpServletResponse response) throws IOException {
    if (isInvalidWebhookSecret(request)) {
      SupportConversationsServlet.writeError(response, HttpServletResponse.SC_UNAUTHORIZED, MSG_INVALID_SECRET);
      return;
    }
    JSONObject body = SupportRequestBody.parse(request, response);
    if (body == null) return;
    String convId      = body.optString(SupportConversationsServlet.FIELD_CONVERSATION_ID, "");
    String jiraKey     = body.optString(SupportConversationsServlet.FIELD_JIRA_TICKET_KEY, "");
    // Optional: the reporter's Jira accountId, resolved once at ticket-creation time (see
    // jira_client.get_reporter_account_id on the ADK side). accountId is always present in a
    // webhook payload regardless of the account's profile-privacy settings, unlike emailAddress
    // (which Jira Cloud omits for private-profile accounts — confirmed true for both our own
    // bot account AND real customer accounts in production). This is what lets
    // SupportJiraWebhookHandler#storeJiraWebhookComment recognize "the reporter replied via
    // email/portal to their own ticket" and display it as their own chat message (sender=
    // "user") instead of a different human agent's reply — never filtered/skipped.
    String reporterAccountId = body.optString("reporterAccountId", "");
    if (convId.isEmpty() || jiraKey.isEmpty()) {
      SupportConversationsServlet.writeError(response, HttpServletResponse.SC_BAD_REQUEST,
          "conversationId and jiraTicketKey required");
      return;
    }
    try {
      store.enterAdminMode();
      try {
        SupportConversation conv = store.findConversation(convId);
        if (conv == null) {
          SupportConversationsServlet.writeError(response, HttpServletResponse.SC_NOT_FOUND,
              SupportConversationsServlet.MSG_CONVERSATION_NOT_FOUND);
          return;
        }
        String existingKey = conv.getJiraTicketKey();
        // Guard against silently overwriting an already-linked ticket with a DIFFERENT one —
        // the DB link is the reliable source of truth JIRA_TICKET_SYNC_MARKER_FORMAT relies on
        // to prevent duplicate ticket creation on the ADK side; if a duplicate still slips
        // through (a second call here with a different key), don't compound it by silently
        // repointing the conversation to the newer/wrong ticket. Same key twice is a no-op.
        if (existingKey != null && !existingKey.isEmpty() && !existingKey.equals(jiraKey)) {
          log.warn("set-ticket for conversation {} ignored — already linked to {} (incoming: {})",
              convId, existingKey, jiraKey);
          SupportConversationsServlet.writeJson(store, response, HttpServletResponse.SC_OK,
              new JSONObject().put(SupportConversationsServlet.FIELD_STATUS, "ignored_already_linked")
                  .put("existingKey", existingKey));
          return;
        }
        conv.setJiraTicketKey(jiraKey);
        if (!reporterAccountId.isEmpty()) {
          conv.setJiraReporterAccountId(reporterAccountId);
        }
        store.saveConversation(conv);
        log.info("Linked conversation {} to Jira ticket {}", convId, jiraKey);
        SupportConversationsServlet.writeJson(store, response, HttpServletResponse.SC_OK,
            new JSONObject().put(SupportConversationsServlet.FIELD_STATUS, "ok"));
      } finally {
        store.restorePreviousMode();
      }
    } catch (Exception e) {
      log.error("Error in set-ticket", e);
      SupportConversationsServlet.writeError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
          SupportConversationsServlet.MSG_INTERNAL_ERROR);
    }
  }

  /**
   * {@code POST /internal/set-human-takeover}: puts a conversation under human takeover.
   *
   * @param store the conversation store
   * @param request the request
   * @param response the response
   * @throws IOException if the response cannot be written
   */
  static void handleSetHumanTakeover(SupportConversationStore store, HttpServletRequest request,
      HttpServletResponse response) throws IOException {
    if (isInvalidWebhookSecret(request)) {
      SupportConversationsServlet.writeError(response, HttpServletResponse.SC_UNAUTHORIZED, MSG_INVALID_SECRET);
      return;
    }
    JSONObject body = SupportRequestBody.parse(request, response);
    if (body == null) return;
    String convId = body.optString(SupportConversationsServlet.FIELD_CONVERSATION_ID, "");
    if (convId.isEmpty()) {
      SupportConversationsServlet.writeError(response, HttpServletResponse.SC_BAD_REQUEST,
          "conversationId required");
      return;
    }
    try {
      store.enterAdminMode();
      try {
        SupportConversation conv = store.findConversation(convId);
        if (conv == null) {
          SupportConversationsServlet.writeError(response, HttpServletResponse.SC_NOT_FOUND,
              SupportConversationsServlet.MSG_CONVERSATION_NOT_FOUND);
          return;
        }
        conv.setHumanTakeover(true);
        store.saveConversation(conv);
        log.info("Human takeover set for conversation {}", convId);
        SupportConversationsServlet.writeJson(store, response, HttpServletResponse.SC_OK,
            new JSONObject().put(SupportConversationsServlet.FIELD_STATUS, "ok"));
      } finally {
        store.restorePreviousMode();
      }
    } catch (Exception e) {
      log.error("Error in set-human-takeover", e);
      SupportConversationsServlet.writeError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
          SupportConversationsServlet.MSG_INTERNAL_ERROR);
    }
  }

  /**
   * {@code POST /internal/reset-human-takeover}: hands a conversation (or every conversation of a
   * Jira ticket) back to the bot.
   *
   * @param store the conversation store
   * @param request the request
   * @param response the response
   * @throws IOException if the response cannot be written
   */
  static void handleResetHumanTakeover(SupportConversationStore store, HttpServletRequest request,
      HttpServletResponse response) throws IOException {
    if (isInvalidWebhookSecret(request)) {
      SupportConversationsServlet.writeError(response, HttpServletResponse.SC_UNAUTHORIZED, MSG_INVALID_SECRET);
      return;
    }
    JSONObject body = SupportRequestBody.parse(request, response);
    if (body == null) return;
    String convId  = body.optString(SupportConversationsServlet.FIELD_CONVERSATION_ID, "");
    String jiraKey = body.optString(SupportConversationsServlet.FIELD_JIRA_TICKET_KEY, "");
    if (convId.isEmpty() && jiraKey.isEmpty()) {
      SupportConversationsServlet.writeError(response, HttpServletResponse.SC_BAD_REQUEST,
          "conversationId or jiraTicketKey required");
      return;
    }
    try {
      store.enterAdminMode();
      try {
        List<SupportConversation> matches;
        if (!convId.isEmpty()) {
          SupportConversation conv = store.findConversation(convId);
          matches = conv == null ? List.of() : List.of(conv);
        } else {
          // System/webhook call with no per-request tenant to scope to — must see every client's
          // conversations to resolve the Jira ticket key.
          matches = store.listConversationsByJiraKey(jiraKey);
        }
        if (matches.isEmpty()) {
          SupportConversationsServlet.writeError(response, HttpServletResponse.SC_NOT_FOUND,
              SupportConversationsServlet.MSG_CONVERSATION_NOT_FOUND);
          return;
        }
        for (SupportConversation conv : matches) {
          conv.setHumanTakeover(false);
          store.saveConversation(conv);
        }
        log.info("Human takeover reset for conversation '{}' / jira '{}'", convId, jiraKey);
        SupportConversationsServlet.writeJson(store, response, HttpServletResponse.SC_OK,
            new JSONObject().put(SupportConversationsServlet.FIELD_STATUS, "ok"));
      } finally {
        store.restorePreviousMode();
      }
    } catch (Exception e) {
      log.error("Error in reset-human-takeover", e);
      SupportConversationsServlet.writeError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
          SupportConversationsServlet.MSG_INTERNAL_ERROR);
    }
  }
}
