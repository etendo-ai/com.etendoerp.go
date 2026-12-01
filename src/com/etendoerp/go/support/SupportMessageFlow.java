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

import java.util.List;

import javax.servlet.http.HttpServletRequest;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.common.GoAccountResolver;
import com.etendoerp.go.schemaforge.data.SupportConversation;

/**
 * The two ways {@link SupportConversationsServlet} answers a user's message in an open conversation:
 * forwarding it to the person handling the Jira ticket (human takeover), or sending it to the ADK
 * (ValerIA) with the reliable text markers that keep its session state in line with the database.
 */
final class SupportMessageFlow {

  private SupportMessageFlow() {
  }

  /**
   * Human agent is handling the conversation: forwards the user message to Jira, with no AI reply.
   * An attachment-only message (no text) needs a descriptive fallback: Jira rejects a blank comment
   * body, so without this the message would silently never reach the ticket.
   *
   * @param store the conversation store
   * @param conv the conversation under human takeover
   * @param ctx the authenticated identity
   * @param text the user's message text (may be empty)
   * @param attachments the message's attachments, or {@code null}
   */
  static void forwardToHuman(SupportConversationStore store, SupportConversation conv,
      SupportConversationsServlet.AuthContext ctx, String text, JSONArray attachments) {
    final String finalKey = conv.getJiraTicketKey();
    final String finalText = text.isEmpty()
        ? SupportIntegrationClient.describeAttachments(attachments)
        : text;
    // Public: the customer will see this reflected in the portal, same as any other reply
    // they post there directly — this is just their own message, forwarded.
    SupportConversationsServlet.backgroundTaskRunner.accept("jira-comment",
        () -> SupportIntegrationClient.postJiraComment(finalKey, finalText, false));
    boolean hasAttachments = attachments != null && attachments.length() > 0;
    // Native Copilot support (F4): the files go to the ticket too, not only a note that they exist.
    if (hasAttachments
        && SupportFeatureFlags.copilotNativeSupport(GoAccountResolver.currentAccountEmail(), ctx.clientId)) {
      List<SupportJiraAttachments.FileToUpload> files = SupportJiraAttachments.select(attachments);
      if (!files.isEmpty()) {
        // First and in this request (the DAL session is the request's): Etendo keeps the files
        // whatever Jira does afterwards.
        SupportEscalationEndpoint.storeFilesInEtendo(conv, ctx, files);
        SupportConversationsServlet.backgroundTaskRunner.accept("jira-attachments",
            () -> SupportJiraEscalation.uploadToTicket(finalKey, files));
      }
    }
  }

  /**
   * Sends the user's message to the ADK and returns its reply.
   *
   * @param store the conversation store
   * @param request the request (for the environment)
   * @param ctx the authenticated identity
   * @param conv the conversation
   * @param body the parsed request body
   * @param convId the conversation id as it came in the path
   * @param text the user's message text (may be empty)
   * @return the reply text, or the stub reply when the ADK did not answer
   */
  static String askAdk(SupportConversationStore store, HttpServletRequest request,
      SupportConversationsServlet.AuthContext ctx, SupportConversation conv, JSONObject body,
      String convId, String text) {
    JSONArray attachments = body.optJSONArray(SupportConversationsServlet.FIELD_ATTACHMENTS);
    // Not under human takeover right now (DB is the source of truth) — always assert that to
    // the ADK via the reliable text-marker channel, since stateDelta can't be trusted for this
    // field either (see HUMAN_TAKEOVER_SYNC_MARKER's javadoc). Idempotent when it was already
    // false, so it's safe to prepend on every turn rather than only right after a reset.
    // Only with the unified help and support flag (Epic ETP-3504); off: the text as before.
    final boolean unified = SupportFeatureFlags.unifiedSupportCopilot(
        GoAccountResolver.currentAccountEmail(), ctx.clientId);
    String textForAdk = buildAdkText(conv, body, ctx, request, text, unified);
    // An old conversation may have lost its ADK session (404 on /run): recreate it, as the
    // create-conversation handler does, and the client retries the send once.
    final String sessionLocale = body.optString(SupportConversationsServlet.FIELD_LOCALE, "es");
    final String sessionAccountEmail = GoAccountResolver.currentAccountEmail();
    final String sessionClientId = ctx.clientId;
    final String sessionEnvironment = SupportIntegrationClient.resolveEnvironment(request.getServerName());
    final String userId = ctx.userId;
    Runnable recreateSession = () -> SupportIntegrationClient.createAdkSession(userId, convId,
        sessionLocale, SupportIntegrationClient.getUserEmail(store, userId), sessionClientId,
        sessionEnvironment, SupportFeatureFlags.valeriaFlags(sessionAccountEmail, sessionClientId));
    // Only with the unified help and support (Epic ETP-3504); off: no recreate, as before.
    String aiReplyText = SupportIntegrationClient.sendToAdk(userId, convId, textForAdk, attachments,
        null, unified ? recreateSession : null);
    return aiReplyText == null ? SupportConversationsServlet.AI_STUB_REPLY : aiReplyText;
  }

  /**
   * The text sent to the ADK: the user's text (scrubbed of the context-block delimiters) preceded by
   * the app context block and the VALERIA_* markers that carry the DB state.
   */
  private static String buildAdkText(SupportConversation conv, JSONObject body,
      SupportConversationsServlet.AuthContext ctx, HttpServletRequest request, String text,
      boolean unified) {
    // App context block (see SupportAppContext) goes AFTER every VALERIA_* marker and right
    // before the user's text: the ADK strips the markers first (each anchored at the start),
    // then the context block. The user's own text is scrubbed of the block delimiters.
    String contextBlock = unified
        ? SupportAppContext.buildBlock(body.optJSONObject(SupportAppContext.FIELD_CONTEXT),
            SupportAppContext.resolveAccount(ctx.clientId, ctx.roleId,
                SupportIntegrationClient.resolveEnvironment(request.getServerName()),
                body.optString(SupportConversationsServlet.FIELD_LOCALE, null)))
        : "";
    String textForAdk = SupportConversationsServlet.HUMAN_TAKEOVER_SYNC_MARKER + contextBlock
        + SupportAppContext.scrubUserText(text);
    // Conversation was reopened and no new ticket has been created yet (the ADK's own session
    // state still has the OLD, already-resolved ticket key cached — it has no idea the DB-side
    // link was cleared). Reset ALL of the ticket-lifecycle state via the text marker (not
    // stateDelta — see RESET_TICKET_CONTEXT_MARKER_FORMAT's javadoc) so jira_before_agent
    // creates a fresh ticket on THIS SAME turn instead of continuing to comment on the resolved
    // one, same as it would for a brand-new conversation. Self-limiting: once the ADK creates
    // the new ticket it calls back into /internal/set-ticket, which sets conv.jiraTicketKey
    // again — so this branch stops applying after the first turn.
    if (conv.getJiraTicketKey() == null && conv.getPreviousJiraTicketKey() != null) {
      return String.format(SupportConversationsServlet.RESET_TICKET_CONTEXT_MARKER_FORMAT,
          conv.getPreviousJiraTicketKey()) + textForAdk;
    }
    if (conv.getJiraTicketKey() != null) {
      // Already linked to a ticket — assert it via the same reliable channel (see
      // JIRA_TICKET_SYNC_MARKER_FORMAT's javadoc) instead of trusting the ADK's own session
      // state, which a background-task-created ticket key does not reliably persist into.
      return String.format(SupportConversationsServlet.JIRA_TICKET_SYNC_MARKER_FORMAT,
          conv.getJiraTicketKey()) + textForAdk;
    }
    return textForAdk;
  }
}
