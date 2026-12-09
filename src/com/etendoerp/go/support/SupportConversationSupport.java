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

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Date;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.schemaforge.data.SupportConversation;
import com.etendoerp.go.schemaforge.data.SupportMessage;

/**
 * JSON rendering of conversations and messages, and the reopen state of a case, shared by
 * {@link SupportConversationsServlet} and its endpoint helpers.
 */
final class SupportConversationSupport {

  private static final DateTimeFormatter ISO_NO_ZONE =
      DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS");

  private SupportConversationSupport() {
  }

  /**
   * The conversation as the summary object the frontend lists.
   *
   * @param conv the conversation
   * @return its summary JSON
   * @throws JSONException if the JSON cannot be built
   */
  static JSONObject toConvSummaryJson(SupportConversation conv) throws JSONException {
    JSONObject obj = new JSONObject();
    obj.put("id",           conv.getId());
    obj.put(SupportConversationsServlet.FIELD_SUBJECT,  conv.getSubject());
    obj.put(SupportConversationsServlet.FIELD_STATUS,   conv.getStatus());
    obj.put("lastActivity", toIso(conv.getLastActivity()));
    obj.put("lastMessage",  conv.getLastMessage() != null ? conv.getLastMessage() : "");
    obj.put(SupportConversationsServlet.FIELD_UNREAD,   Boolean.TRUE.equals(conv.isUnread()));
    obj.put(SupportConversationsServlet.FIELD_RATED,    Boolean.TRUE.equals(conv.isRated()));
    // Customers now receive this key via the JSM ticket-notification email, so they may search
    // for a conversation by it — see MensajesTab's search filter in SupportChatWidget.jsx.
    obj.put(SupportConversationsServlet.FIELD_JIRA_TICKET_KEY,
        conv.getJiraTicketKey() != null ? conv.getJiraTicketKey() : "");
    // Drives ConversationView's escalate-button visibility (isHuman) and header label — was
    // missing entirely, so the frontend's `conversation?.assigneeKind === 'human'` check always
    // read undefined and the "talk to a human" bar never hid once a ticket was actually escalated.
    obj.put("assigneeKind", Boolean.TRUE.equals(conv.isHumanTakeover()) ? "human" : "ai");
    // The entity's real audit timestamp — bumped by EVERY server-side save() on this row,
    // including the async /internal/set-human-takeover flip, which has no other effect on
    // lastActivity/lastMessage. The frontend uses this to arbitrate which of two
    // out-of-order network responses (the 15s poll vs. a slow sendMessage/close/rating
    // round trip) actually reflects newer server state, instead of trusting arrival
    // order — see SupportChatContext's UPDATE_CONVERSATION/MERGE_CONVERSATIONS reducers.
    obj.put("updatedAt", toIso(conv.getUpdated()));
    return obj;
  }

  /**
   * The messages of a conversation as the JSON array the frontend renders.
   *
   * @param store the conversation store
   * @param convId the conversation id
   * @return the messages, oldest first
   * @throws JSONException if the JSON cannot be built
   */
  static JSONArray buildMessageArray(SupportConversationStore store, String convId) throws JSONException {
    // The session flush mode is COMMIT (not AUTO), so a criteria query run in the same
    // transaction as an earlier saveMessage() would not see it without an explicit flush first.
    store.flush();
    JSONArray arr = new JSONArray();
    for (SupportMessage msg : store.listMessages(convId)) {
      JSONObject json = new JSONObject();
      json.put("id",             msg.getId());
      json.put(SupportConversationsServlet.FIELD_CONVERSATION_ID, convId);
      json.put("sender",         msg.getSender());
      json.put("senderName",     msg.getSenderName());
      json.put("text",           msg.getText());
      json.put("timestamp",      toIso(msg.getMessageDate()));
      json.put(SupportConversationsServlet.FIELD_ATTACHMENTS,
          SupportAttachmentHelpers.parseAttachments(msg.getAttachments()));
      arr.put(json);
    }
    return arr;
  }

  /** Formats a naive local-time {@link Date} (columns are TIMESTAMP WITHOUT TIME ZONE) as
   * millisecond-precision ISO-8601 with no zone suffix, matching the JSON contract the frontend
   * already parses as a wall-clock value. */
  private static String toIso(Date date) {
    if (date == null) return null;
    return date.toInstant().atZone(ZoneId.systemDefault()).format(ISO_NO_ZONE);
  }

  /**
   * Reopen state of a case. Same chat thread and ADK session on purpose — the agent keeps the full
   * conversation history for free (it's the same session state, never reset). But the OLD Jira
   * ticket was already resolved/closed, so we must not keep commenting on it: unlink it here
   * (preserved as previousJiraTicketKey for traceability/context) and let the ADK create a fresh
   * ticket on the next real turn, same as it does for a brand-new conversation (see
   * jira_before_agent in the ADK, which only creates a ticket when state has none). The Copilot's
   * native escalation ({@link SupportEscalationEndpoint}) does the same, and links the new ticket to the old.
   *
   * @param conv the case to reopen
   * @param now the reopen timestamp
   * @param resetRating whether the CSAT rating is reset too
   */
  static void applyReopenState(SupportConversation conv, Date now, boolean resetRating) {
    conv.setStatus(SupportConversationsServlet.STATUS_OPEN);
    conv.setLastActivity(now);
    String oldJiraKey = conv.getJiraTicketKey();
    if (oldJiraKey != null && !oldJiraKey.isEmpty()) {
      conv.setPreviousJiraTicketKey(oldJiraKey);
      conv.setJiraTicketKey(null);
    }
    conv.setHumanTakeover(false);
    if (resetRating) {
      // Reset the CSAT rating: the previous rating was already posted to the old Jira ticket
      // (internal comment + csat-N label, see handleSubmitRating), so nothing is lost, and the
      // next ticket must get its own satisfaction survey. Only with the unified help and support.
      conv.setRated(false);
      conv.setRatingScore(null);
      conv.setRatingComment(null);
    }
  }
}
