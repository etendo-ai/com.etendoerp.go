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
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Date;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.model.ad.access.User;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.common.enterprise.Organization;

import com.etendoerp.go.auth.EnvironmentAuthOutcome;
import com.etendoerp.go.auth.EnvironmentRequestAuthenticator;
import com.etendoerp.go.auth.SurfacePolicy;
import com.etendoerp.go.common.GoAccountResolver;
import com.etendoerp.go.common.ConfigPropertyReader;
import com.etendoerp.go.common.EtendoGoCorsServlet;
import com.etendoerp.go.common.ProtocolErrorAdapters;
import com.etendoerp.go.payment.EnvironmentAccessPolicy;
import com.etendoerp.go.payment.TenantEnvironmentLifecycleService;
import com.etendoerp.go.schemaforge.data.SupportConversation;
import com.etendoerp.go.schemaforge.data.SupportMessage;

/**
 * Support Chat REST API servlet.
 *
 * Mapped to /sws/support/* via AD_MODEL_OBJECT_MAPPING.
 *
 * Endpoints (all require the `__Host-` cookie session, or a Bearer JWT as fallback):
 *   GET  /sws/support/conversations                          — List conversations for the user
 *   POST /sws/support/conversations                          — Start a new conversation
 *   GET  /sws/support/conversations/:id/messages             — Load message history
 *   POST /sws/support/conversations/:id/messages             — Send a message
 *   POST /sws/support/conversations/:id/rating               — Submit satisfaction rating
 *   POST /sws/support/conversations/:chatId/escalate         — Copilot native support: create and
 *                                                              escalate the Jira ticket (flag-gated)
 *   POST /sws/support/diagnostics                            — Copilot native support: roadmap, open
 *                                                              issues, known errors and server log (flag-gated)
 *   POST /sws/support/roadmap                                — Copilot native support: roadmap lookup of
 *                                                              one topic (flag support-roadmap-tool)
 *   POST /sws/support/code-search                            — Copilot native support: read-only code search
 *                                                              of the org, for internal use (flag support-code-search)
 *   POST /sws/support/features                               — Copilot native support: the state of the product flags
 *                                                              for the caller's account (flag support-user-features)
 *   GET  /sws/support/tickets[?key=]                          — Copilot native support: the caller's own support
 *                                                              tickets, or one with the team's replies
 *                                                              (flag support-ticket-followup)
 *   POST /sws/support/tickets/:key/comments                   — Copilot native support: add to one of the caller's
 *                                                              open tickets (flag support-ticket-followup)
 *
 * Conversations and messages are persisted through a {@link SupportConversationStore}
 * ({@link DalSupportConversationStore}: OBDal) against the AD-registered entities
 * {@link SupportConversation}/{@link SupportMessage} (module com.etendoerp.go, DataAccessLevel
 * Client/Organization). Every new row is tagged with a real ad_client_id/ad_org_id resolved
 * from the JWT's client/organization claims (same claims NeoServletSupport already reads
 * elsewhere in this module), instead of being untenanted.
 *
 * Outbound ADK/Jira integration lives in {@link SupportIntegrationClient}; inbound Jira
 * webhook parsing lives in {@link SupportJiraWebhookHandler}. This class owns the HTTP
 * request/response contract and conversation persistence.
 */
public class SupportConversationsServlet extends EtendoGoCorsServlet {

  private static final Logger log = LogManager.getLogger(SupportConversationsServlet.class);

  private static final String CONTENT_TYPE_JSON = "application/json";
  /** Package-visible so tests can swap the database-backed role lookups for a fake (ETP-5270:
   * a legacy JWT's role is now checked against {@code AD_User_Roles} on every request). */
  static EnvironmentRequestAuthenticator authenticator = new EnvironmentRequestAuthenticator();
  private static final String CHARSET_UTF8      = "UTF-8";
  static final String FIELD_MESSAGE     = "message";
  static final String FIELD_MESSAGES    = "messages";
  private static final String FIELD_CONVERSATIONS = "conversations";
  private static final String FIELD_CONVERSATION  = "conversation";
  static final String FIELD_CONVERSATION_ID = "conversationId";
  static final String FIELD_STATUS      = "status";
  static final String FIELD_ERROR       = "error";
  static final String FIELD_SUBJECT     = "subject";
  static final String FIELD_UNREAD      = "unread";
  static final String FIELD_RATED       = "rated";
  static final String FIELD_ATTACHMENTS = "attachments";
  static final String FIELD_LOCALE      = "locale";
  static final String MSG_INTERNAL_ERROR = "Internal error";
  static final String MSG_CONVERSATION_NOT_FOUND = "Conversation not found";
  private static final String MSG_ATTACHMENT_NOT_FOUND = "Attachment not found";
  static final String MSG_UNKNOWN_ENDPOINT = "Unknown endpoint: ";

  /** Package-private and swappable so tests can force these fire-and-forget Jira calls
   * (real HTTP POSTs to whatever {@code support.jira.*} credentials happen to be configured
   * on the machine running the suite — see {@link SupportIntegrationClient#postJiraComment})
   * onto the SAME thread as a {@code MockedStatic<SupportIntegrationClient>} block. Mockito's
   * static mocks are thread-local: a real {@code new Thread(...).start()} escapes them
   * entirely, so without this seam a test can silently spam a real, unrelated Jira ticket
   * under the developer's own credentials whenever they're configured locally (confirmed
   * incident: SUP-5 received months of "hola" / fake CSAT comments from unmocked runs of
   * this exact class). Tests MUST reset this to a same-thread runner before exercising
   * {@link #handleSendMessage}'s human-takeover branch or {@link #handleSubmitRating}. */
  static java.util.function.BiConsumer<String, Runnable> backgroundTaskRunner =
      (threadName, task) -> new Thread(task, threadName).start();
  /** Package-private: also used by {@link SupportAttachmentHelpers}. */
  static final String FIELD_MIME_TYPE   = "mimeType";
  /** Package-private: also used by {@link SupportAttachmentHelpers}. */
  static final String DEFAULT_MIME_TYPE = "application/octet-stream";
  static final String FIELD_JIRA_TICKET_KEY = "jiraTicketKey";

  private static final String SENDER_AI    = "ai";
  private static final String SENDER_USER  = "user";
  /** A support person's reply. Package-private: stored by {@link SupportJiraWebhookHandler}. */
  static final String SENDER_HUMAN = "human";
  static final String STATUS_OPEN  = "open";
  static final String STATUS_CLOSED = "closed";
  private static final String AI_AGENT_NAME = "ValerIA";
  static final String AI_STUB_REPLY =
      "Hola, soy ValerIA. En este momento no puedo conectarme con el servicio de IA. Por favor intenta de nuevo en un momento.";

  /** Prepended to the outgoing message text (stripped by the ADK before it ever reaches a model
   * or gets echoed anywhere — never persisted, never shown) on the first turn after a
   * conversation is reopened, so the ADK resets ALL of its turn-scoped ticket/escalation state
   * (pending_escalation, human_takeover, jira_ticket_key, previous_jira_ticket_key,
   * ticket_turn_count, description_updated, ticket_priority) for THIS SAME turn — see the
   * {@code justReopened} block in {@link #handleSendMessage}. {@code stateDelta} sent alongside
   * a {@code /run} call is NOT reliably visible to that same turn's ADK callbacks (verified —
   * see {@link SupportIntegrationClient#createAdkSession}'s docstring: a first attempt at this
   * reset relied on stateDelta for jira_ticket_key alone, and no new ticket ever got created on
   * reopen because of it — same lag). A marker in the message text IS reliably visible
   * immediately, since it travels as real message content rather than through the session-state
   * layer. {@code %s} is the previous (now-superseded) Jira ticket key, so the new ticket's
   * description/link can reference it. Must match {@code _RESET_MARKER_RE} in the ADK's
   * {@code agent/callbacks.py}. */
  static final String RESET_TICKET_CONTEXT_MARKER_FORMAT = " VALERIA_RESET_TICKET_CONTEXT(%s) ";

  /** Same rationale and delivery mechanism as {@link #RESET_TICKET_CONTEXT_MARKER_FORMAT} above,
   * but for a narrower case: a human agent handed the Jira ticket back to the bot (via
   * {@code SupportJiraWebhookHandler#handleAssigneeReset} or the internal reset-human-takeover
   * webhook) while the conversation stays open — NOT a full reopen, so the ticket/escalation
   * state must NOT be wiped, only {@code human_takeover}. Prepended on every non-human-takeover
   * turn (idempotent — forcing an already-false value to false is a no-op) so the DB's
   * {@code conv.isHumanTakeover() == false} is always reliably reflected in ADK session state,
   * instead of via {@code stateDelta}, which the same ADK-version gap documented above also
   * affects for this field. Must match {@code _HUMAN_TAKEOVER_SYNC_MARKER_RE} in the ADK's
   * {@code agent/callbacks.py}. */
  static final String HUMAN_TAKEOVER_SYNC_MARKER = " VALERIA_SYNC_HUMAN_TAKEOVER_FALSE ";

  /** Same rationale and delivery mechanism as the two markers above, for a third field of the
   * same class of gap: a ticket created via {@code jira_before_agent}'s background asyncio task
   * (fired from a search/complex turn, awaited only much later by a DIFFERENT callback) sets
   * {@code state["jira_ticket_key"]} from outside that turn's own callback frame — empirically
   * confirmed (via the ADK's session event log) that this mutation is NOT captured in any
   * turn's persisted state_delta, unlike a plain synchronous callback state write. The DB's
   * {@code conv.getJiraTicketKey()} (set reliably by that same task's OTHER effect,
   * {@code _notify_servlet_ticket}) is therefore the only trustworthy source — assert it on
   * every turn once linked. Concretely, this fixes: a user creates a ticket via a search
   * question, then immediately asks to escalate — escalate_before_agent's own
   * {@code state.get("jira_ticket_key")} read still sees nothing, so it created a SECOND,
   * duplicate ticket for the same conversation. {@code %s} is the existing key. Must match
   * {@code _JIRA_TICKET_SYNC_MARKER_RE} in the ADK's {@code agent/callbacks.py}. */
  static final String JIRA_TICKET_SYNC_MARKER_FORMAT = " VALERIA_SYNC_JIRA_TICKET_KEY(%s) ";

  /** Package-private and not final so tests can set it; the real one is read once from the settings. */
  static String webhookSecret = ConfigPropertyReader.readConfigValue(
      "support.webhook.secret", "ETGO_SUPPORT_WEBHOOK_SECRET", "");

  /** {@code AD_User_ID} used as {@code createdBy}/{@code updatedBy} for system-triggered
   * inserts that have no authenticated requester (inbound Jira webhook).
   * Package-private: also used by {@link SupportJiraWebhookHandler}. */
  static final String SYSTEM_USER_ID = "0";

  private final SupportConversationStore store;

  /** Servlet container entry point: persists through the DAL. */
  public SupportConversationsServlet() {
    this(new DalSupportConversationStore());
  }

  /** Package-private: tests hand in a stub store instead of the DAL. */
  SupportConversationsServlet(SupportConversationStore store) {
    this.store = store;
  }

  // --- HTTP dispatchers ---

  @Override
  public void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
    AuthContext ctx = authenticate(request, response);
    if (ctx == null) return;

    String pathInfo = request.getPathInfo();
    if (pathInfo == null) pathInfo = "/";

    if ("/conversations".equals(pathInfo) || "/conversations/".equals(pathInfo)) {
      handleListConversations(response, ctx);
      return;
    }
    if ("/capabilities".equals(pathInfo)) {
      handleCapabilities(response, ctx);
      return;
    }
    if ("/tickets".equals(pathInfo)) {
      SupportTicketsEndpoint.handleList(store, request, response, ctx);
      return;
    }

    String[] parts = pathInfo.split("/");
    if (parts.length == 4 && FIELD_CONVERSATIONS.equals(parts[1]) && FIELD_MESSAGES.equals(parts[3])) {
      handleGetMessages(response, ctx, parts[2]);
      return;
    }
    if (parts.length == 3 && FIELD_ATTACHMENTS.equals(parts[1])) {
      handleGetAttachment(response, ctx, parts[2]);
      return;
    }

    writeError(response, HttpServletResponse.SC_NOT_FOUND, MSG_UNKNOWN_ENDPOINT + pathInfo);
  }

  @Override
  public void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
    String pathInfo = request.getPathInfo();
    if (pathInfo == null) pathInfo = "/";

    if (dispatchInternalRoute(pathInfo, request, response)) return;

    AuthContext ctx = authenticate(request, response);
    if (ctx == null) return;

    if ("/conversations".equals(pathInfo) || "/conversations/".equals(pathInfo)) {
      handleCreateConversation(request, response, ctx);
      return;
    }

    if ("/diagnostics".equals(pathInfo)) {
      SupportDiagnosticsEndpoint.handle(store, request, response, ctx);
      return;
    }

    if ("/roadmap".equals(pathInfo)) {
      SupportRoadmapEndpoint.handle(store, request, response, ctx);
      return;
    }

    if ("/code-search".equals(pathInfo)) {
      SupportCodeSearchEndpoint.handle(store, request, response, ctx);
      return;
    }

    if ("/features".equals(pathInfo)) {
      SupportFeaturesEndpoint.handle(store, request, response, ctx);
      return;
    }

    String[] ticketParts = pathInfo.split("/");
    if (ticketParts.length == 4 && "tickets".equals(ticketParts[1]) && "comments".equals(ticketParts[3])) {
      SupportTicketsEndpoint.handleComment(store, request, response, ctx, ticketParts[2]);
      return;
    }

    if (dispatchConversationAction(pathInfo, request, response, ctx)) return;

    writeError(response, HttpServletResponse.SC_NOT_FOUND, MSG_UNKNOWN_ENDPOINT + pathInfo);
  }

  /** Unauthenticated internal / webhook endpoints. Returns true if the request was handled. */
  private boolean dispatchInternalRoute(String pathInfo, HttpServletRequest request, HttpServletResponse response)
      throws IOException {
    if ("/jira-webhook".equals(pathInfo)) {
      SupportJiraWebhookHandler.handle(store, request, response);
      return true;
    }
    if ("/internal/set-ticket".equals(pathInfo)) {
      SupportInternalEndpoints.handleSetTicket(store, request, response);
      return true;
    }
    if ("/internal/set-human-takeover".equals(pathInfo)) {
      SupportInternalEndpoints.handleSetHumanTakeover(store, request, response);
      return true;
    }
    if ("/internal/reset-human-takeover".equals(pathInfo)) {
      SupportInternalEndpoints.handleResetHumanTakeover(store, request, response);
      return true;
    }
    return false;
  }

  /** Routes /conversations/:id/{messages,rating,close,reopen,rename,delete}. Returns true if handled. */
  private boolean dispatchConversationAction(String pathInfo, HttpServletRequest request,
      HttpServletResponse response, AuthContext ctx) throws IOException {
    String[] parts = pathInfo.split("/");
    if (parts.length < 4 || !FIELD_CONVERSATIONS.equals(parts[1])) return false;
    String convId = parts[2];
    String action = parts[3];
    if (FIELD_MESSAGES.equals(action)) {
      handleSendMessage(request, response, ctx, convId);
      return true;
    }
    if ("rating".equals(action)) {
      handleSubmitRating(request, response, ctx, convId);
      return true;
    }
    if ("close".equals(action)) {
      handleCloseConversation(response, ctx, convId);
      return true;
    }
    if ("reopen".equals(action)) {
      handleReopenConversation(response, ctx, convId);
      return true;
    }
    if (("rename".equals(action) || "delete".equals(action)) && !unifiedSupportOn(ctx)) {
      // Part of the unified help and support (Epic ETP-3504): off, it is as if the route did not exist.
      writeError(response, HttpServletResponse.SC_NOT_FOUND, MSG_UNKNOWN_ENDPOINT + pathInfo);
      return true;
    }
    if ("rename".equals(action)) {
      handleRenameConversation(request, response, ctx, convId);
      return true;
    }
    if ("delete".equals(action)) {
      handleDeleteConversation(response, ctx, convId);
      return true;
    }
    if ("escalate".equals(action)) {
      new SupportEscalationEndpoint(store, request, response, ctx).handle(convId);
      return true;
    }
    return false;
  }

  // --- Endpoint handlers ---

  /** The unified help and support flag for this request's account and tenant. Never throws (false). */
  private boolean unifiedSupportOn(AuthContext ctx) {
    OBContext previous = enterTenantAdminMode(ctx);
    try {
      return SupportFeatureFlags.unifiedSupportCopilot(GoAccountResolver.currentAccountEmail(), ctx.clientId);
    } catch (RuntimeException e) {
      log.warn("Support: could not evaluate the unified support flag: {}", e.toString());
      return false;
    } finally {
      restoreTenantContext(previous);
    }
  }

  private void handleListConversations(HttpServletResponse response, AuthContext ctx)
      throws IOException {
    OBContext previous = enterTenantAdminMode(ctx);
    try {
      User user = store.findUser(ctx.userId);
      JSONArray arr = new JSONArray();
      for (SupportConversation conv : store.listConversationsOfUser(user)) {
        arr.put(SupportConversationSupport.toConvSummaryJson(conv));
      }
      JSONObject result = new JSONObject();
      result.put(FIELD_CONVERSATIONS, arr);
      writeJson(store, response, HttpServletResponse.SC_OK, result);
    } catch (Exception e) {
      log.error("Error listing conversations for user {}", ctx.userId, e);
      writeError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, MSG_INTERNAL_ERROR);
    } finally {
      restoreTenantContext(previous);
    }
  }

  private void handleCreateConversation(HttpServletRequest request, HttpServletResponse response,
      AuthContext ctx) throws IOException {
    String userId = ctx.userId;
    JSONObject body = SupportRequestBody.parse(request, response, MAX_BODY_CHARS_WITH_FILES);
    if (body == null) return;

    String firstMessage = body.optString(FIELD_MESSAGE, "").trim();
    JSONArray attachments = body.optJSONArray(FIELD_ATTACHMENTS);
    boolean hasAttachments = attachments != null && attachments.length() > 0;
    if (firstMessage.isEmpty() && !hasAttachments) {
      writeError(response, HttpServletResponse.SC_BAD_REQUEST,
          "Message must have text or at least one attachment");
      return;
    }

    OBContext previous = enterTenantAdminMode(ctx);
    try {
      User user = store.findUser(userId);
      Client client = store.findClient(ctx.clientId);
      Organization org = store.findOrganization(ctx.orgId);
      String subject = firstMessage.length() > 60
          ? firstMessage.substring(0, 60) + "…" : firstMessage;
      Date now = new Date();

      SupportConversation conv = store.newConversation();
      conv.setNewOBObject(true);
      // The Copilot's chat id is honoured only with the unified help and support switched on.
      String accountEmail = GoAccountResolver.currentAccountEmail();
      boolean unified = SupportFeatureFlags.unifiedSupportCopilot(accountEmail, ctx.clientId);
      String requestedId = unified
          ? requestedConversationId(body.optString(FIELD_CONVERSATION_ID, null)) : null;
      // Only the id of the user's OWN Copilot chat (ETCOP_CONVERSATION.EXTERNAL_ID): a made-up id, or
      // somebody else's, is not honoured (the case gets a fresh one), so nobody can squat a chat id.
      if (requestedId != null && !SupportCopilotTranscript.chatBelongsToUser(requestedId, userId)) {
        log.info("Support case: requested id {} is not a Copilot chat of user {}; using a fresh id",
            requestedId, userId);
        requestedId = null;
      }
      conv.setId(requestedId != null
          && store.findConversation(requestedId) == null
          ? requestedId : newId());
      conv.setClient(client);
      conv.setOrganization(org);
      conv.setUser(user);
      conv.setSubject(subject);
      conv.setStatus(STATUS_OPEN);
      conv.setLastActivity(now);
      store.saveConversation(conv);

      // Insert user message
      saveMessage(conv, SENDER_USER, "Tú", firstMessage, now, user, attachments);

      // Commit before calling ADK so background set-ticket can see the new conversation row
      // (the ADK's callback arrives via a separate HTTP request/transaction). Uses
      // SessionHandler directly (not a raw JDBC commit) so the Hibernate Transaction stays in
      // sync and the messages saved afterwards are actually committed at end of request.
      store.commitAndStart();

      // AI reply
      String locale = body.optString(FIELD_LOCALE, "es");
      String userEmail = SupportIntegrationClient.getUserEmail(store, userId);
      String environment = SupportIntegrationClient.resolveEnvironment(request.getServerName());
      SupportIntegrationClient.createAdkSession(userId, conv.getId(), locale, userEmail, ctx.clientId,
          environment, SupportFeatureFlags.valeriaFlags(accountEmail, ctx.clientId));
      // App context for ValerIA (see SupportAppContext): screen/record/actions/errors from the
      // front plus server-side account facts, prepended to the text as a delimited block.
      // Only with the unified help and support flag (Epic ETP-3504); off: the text as before.
      String contextBlock = unified
          ? SupportAppContext.buildBlock(body.optJSONObject(SupportAppContext.FIELD_CONTEXT),
              SupportAppContext.resolveAccount(ctx.clientId, ctx.roleId, environment, locale))
          : "";
      String aiReplyText = SupportIntegrationClient.sendToAdk(userId, conv.getId(),
          contextBlock + SupportAppContext.scrubUserText(firstMessage), attachments);
      if (aiReplyText == null) aiReplyText = AI_STUB_REPLY;

      Date aiNow = new Date();
      saveMessage(conv, SENDER_AI, AI_AGENT_NAME, aiReplyText, aiNow, user, null);
      updateConvSummary(store, conv.getId(), aiReplyText, aiNow);

      JSONObject result = new JSONObject();
      result.put(FIELD_CONVERSATION, SupportConversationSupport.toConvSummaryJson(conv));
      result.put(FIELD_MESSAGES, SupportConversationSupport.buildMessageArray(store, conv.getId()));
      writeJson(store, response, HttpServletResponse.SC_CREATED, result);
    } catch (Exception e) {
      log.error("Error creating conversation for user {}", userId, e);
      writeError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, MSG_INTERNAL_ERROR);
    } finally {
      restoreTenantContext(previous);
    }
  }

  private void handleGetMessages(HttpServletResponse response, AuthContext ctx, String convId)
      throws IOException {
    OBContext previous = enterTenantAdminMode(ctx);
    try {
      SupportConversation conv = store.findConversation(convId);
      if (!belongsToUser(conv, ctx.userId)) {
        writeError(response, HttpServletResponse.SC_NOT_FOUND, MSG_CONVERSATION_NOT_FOUND);
        return;
      }
      conv.setUnread(false);
      store.saveConversation(conv);
      JSONObject result = new JSONObject();
      result.put(FIELD_MESSAGES, SupportConversationSupport.buildMessageArray(store, convId));
      writeJson(store, response, HttpServletResponse.SC_OK, result);
    } catch (Exception e) {
      log.error("Error loading messages for conversation {}", convId, e);
      writeError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, MSG_INTERNAL_ERROR);
    } finally {
      restoreTenantContext(previous);
    }
  }

  /**
   * Authenticated proxy for a Jira attachment's raw content ({@code GET
   * /sws/support/attachments/:jiraAttachmentId}). Authorization mirrors every other
   * conversation-scoped endpoint in this servlet: the attachment id must appear in some
   * {@link SupportMessage#getAttachments()} row, and that message's conversation must belong to
   * the requesting user ({@link #belongsToUser}) — otherwise this returns 404, same as a
   * not-found conversation, so the endpoint does not leak whether the id exists at all.
   * <p>
   * The lookup itself runs in admin mode across every client (like the Jira webhook's own
   * lookups) because the caller's JWT tenant may not be the same tenant the message was stamped
   * with when the human agent's reply was ingested; ownership is enforced afterwards by the
   * explicit {@code belongsToUser} check, not by client scoping.
   */
  private void handleGetAttachment(HttpServletResponse response, AuthContext ctx, String jiraAttachmentId)
      throws IOException {
    store.enterAdminMode();
    try {
      SupportMessage msg = SupportAttachmentHelpers.findMessageByAttachmentId(store, jiraAttachmentId);
      if (msg == null || !belongsToUser(msg.getConversation(), ctx.userId)) {
        writeError(response, HttpServletResponse.SC_NOT_FOUND, MSG_ATTACHMENT_NOT_FOUND);
        return;
      }
      JSONObject meta = SupportAttachmentHelpers.findAttachmentMeta(msg, jiraAttachmentId);
      String filename = meta != null ? meta.optString("filename", jiraAttachmentId) : jiraAttachmentId;
      String mimeType = meta != null ? meta.optString(FIELD_MIME_TYPE, DEFAULT_MIME_TYPE)
          : DEFAULT_MIME_TYPE;
      SupportAttachmentHelpers.streamJiraAttachment(response, jiraAttachmentId, filename, mimeType);
    } catch (Exception e) {
      log.error("Error proxying Jira attachment {}", jiraAttachmentId, e);
      writeError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, MSG_INTERNAL_ERROR);
    } finally {
      store.restorePreviousMode();
    }
  }

  private void handleSendMessage(HttpServletRequest request, HttpServletResponse response,
      AuthContext ctx, String convId) throws IOException {
    JSONObject body = SupportRequestBody.parse(request, response, MAX_BODY_CHARS_WITH_FILES);
    if (body == null) return;

    String text = body.optString("text", "").trim();
    JSONArray attachments = body.optJSONArray(FIELD_ATTACHMENTS);
    boolean hasAttachments = attachments != null && attachments.length() > 0;
    if (text.isEmpty() && !hasAttachments) {
      writeError(response, HttpServletResponse.SC_BAD_REQUEST,
          "Message must have text or at least one attachment");
      return;
    }

    String userId = ctx.userId;
    OBContext previous = enterTenantAdminMode(ctx);
    try {
      SupportConversation conv = store.findConversation(convId);
      if (!belongsToUser(conv, userId)) {
        writeError(response, HttpServletResponse.SC_NOT_FOUND, MSG_CONVERSATION_NOT_FOUND);
        return;
      }
      if (STATUS_CLOSED.equals(conv.getStatus())) {
        writeError(response, HttpServletResponse.SC_BAD_REQUEST, "Conversation is closed");
        return;
      }

      User user = conv.getUser();
      Date now = new Date();
      saveMessage(conv, SENDER_USER, "Tú", text, now, user, attachments);

      // Live re-check, BOTH directions: neither the assignee-reset webhook (bot ← human) nor
      // any webhook at all (bot → human: a support agent who reassigns the ticket directly in
      // Jira, bypassing our own "quiero hablar con un agente" flow entirely, never notifies us)
      // is a reliable way to learn the ticket's real current owner — the reset webhook depends
      // on a Jira Automation rule that isn't always configured/reachable (confirmed gap), and
      // there is no forward-direction webhook at all today. Poll the real assignee on every
      // message that has a linked ticket so both kinds of manual reassignment are caught on the
      // very next message regardless of what Jira Automation is or isn't wired up to do.
      syncHumanTakeoverFromJira(conv, ctx);

      // If ticket is assigned to a human agent, block AI response
      if (Boolean.TRUE.equals(conv.isHumanTakeover())) {
        // Human agent is handling this — forward user message to Jira, send no AI reply.
        SupportMessageFlow.forwardToHuman(conv, ctx, text, attachments);
      } else {
        String aiReplyText = SupportMessageFlow.askAdk(store, request, ctx, conv, body, convId, text);
        Date aiNow = new Date();
        saveMessage(conv, SENDER_AI, AI_AGENT_NAME, aiReplyText, aiNow, user, null);
        updateConvSummary(store, convId, aiReplyText, aiNow);
      }

      JSONObject result = new JSONObject();
      result.put(FIELD_MESSAGES,     SupportConversationSupport.buildMessageArray(store, convId));
      result.put(FIELD_CONVERSATION, SupportConversationSupport.toConvSummaryJson(conv));
      writeJson(store, response, HttpServletResponse.SC_OK, result);
    } catch (Exception e) {
      log.error("Error sending message to conversation {}", convId, e);
      writeError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, MSG_INTERNAL_ERROR);
    } finally {
      restoreTenantContext(previous);
    }
  }

  /**
   * Polls the linked Jira ticket's real current assignee and reconciles {@code humanTakeover}
   * against it, in either direction — see the call site in {@link #handleSendMessage} for why
   * this can't rely on webhooks alone. No-op when there is no linked ticket. With flag
   * {@code support-human-turns} a ticket still on the bot does not end a takeover once a person has
   * replied on it, see {@link SupportJiraWebhookHandler#personHasReplied}.
   */
  private void syncHumanTakeoverFromJira(SupportConversation conv, AuthContext ctx) {
    String jiraKey = conv.getJiraTicketKey();
    if (jiraKey == null || jiraKey.isEmpty()) return;

    String[] assignee = SupportIntegrationClient.getTicketAssignee(jiraKey);
    boolean assigneeKnown = assignee[0] != null || assignee[1] != null;
    boolean assigneeIsBot = SupportJiraWebhookHandler.isBotIdentity(assignee[0], assignee[1]);
    if (Boolean.TRUE.equals(conv.isHumanTakeover())) {
      if (assigneeIsBot && !SupportJiraWebhookHandler.personHasReplied(store, conv,
          GoAccountResolver.currentAccountEmail(), ctx.clientId)) {
        conv.setHumanTakeover(false);
        store.saveConversation(conv);
      }
    } else if (assigneeKnown && !assigneeIsBot) {
      conv.setHumanTakeover(true);
      store.saveConversation(conv);
    }
  }

  private void handleSubmitRating(HttpServletRequest request, HttpServletResponse response,
      AuthContext ctx, String convId) throws IOException {
    JSONObject body = SupportRequestBody.parse(request, response);
    if (body == null) return;

    int score;
    try {
      score = body.getInt("score");
    } catch (JSONException e) {
      writeError(response, HttpServletResponse.SC_BAD_REQUEST, "Missing required field: score");
      return;
    }
    if (score < 1 || score > 5) {
      writeError(response, HttpServletResponse.SC_BAD_REQUEST, "Field score must be between 1 and 5");
      return;
    }

    OBContext previous = enterTenantAdminMode(ctx);
    try {
      SupportConversation conv = store.findConversation(convId);
      if (!belongsToUser(conv, ctx.userId)) {
        writeError(response, HttpServletResponse.SC_NOT_FOUND, MSG_CONVERSATION_NOT_FOUND);
        return;
      }
      String comment = body.optString("comment", "").trim();
      conv.setRated(true);
      conv.setRatingScore((long) score);
      conv.setRatingComment(comment);
      store.saveConversation(conv);

      final String finalJiraKey = conv.getJiraTicketKey();
      final int finalScore = score;
      final String finalComment = comment;
      backgroundTaskRunner.accept("jira-csat-feedback", () -> {
        // Internal: the CSAT rating/comment is for the support team, never customer-facing.
        SupportIntegrationClient.postJiraComment(finalJiraKey,
            SupportIntegrationClient.buildFeedbackComment(finalScore, finalComment), true);
        SupportIntegrationClient.postJiraCsatLabel(finalJiraKey, finalScore);
      });

      JSONObject result = new JSONObject();
      result.put(FIELD_STATUS, "success");
      writeJson(store, response, HttpServletResponse.SC_OK, result);
    } catch (Exception e) {
      log.error("Error submitting rating for conversation {}", convId, e);
      writeError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, MSG_INTERNAL_ERROR);
    } finally {
      restoreTenantContext(previous);
    }
  }

  private void handleCloseConversation(HttpServletResponse response, AuthContext ctx, String convId)
      throws IOException {
    OBContext previous = enterTenantAdminMode(ctx);
    try {
      SupportConversation conv = store.findConversation(convId);
      if (!belongsToUser(conv, ctx.userId)) {
        writeError(response, HttpServletResponse.SC_NOT_FOUND, MSG_CONVERSATION_NOT_FOUND);
        return;
      }
      conv.setStatus(STATUS_CLOSED);
      store.saveConversation(conv);
      JSONObject result = new JSONObject();
      result.put(FIELD_CONVERSATION, SupportConversationSupport.toConvSummaryJson(conv));
      writeJson(store, response, HttpServletResponse.SC_OK, result);
    } catch (Exception e) {
      log.error("Error closing conversation {}", convId, e);
      writeError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, MSG_INTERNAL_ERROR);
    } finally {
      restoreTenantContext(previous);
    }
  }

  /** Renames a case (same 60-char limit as the subject minted on create). */
  private void handleRenameConversation(HttpServletRequest request, HttpServletResponse response,
      AuthContext ctx, String convId) throws IOException {
    JSONObject body = SupportRequestBody.parse(request, response);
    if (body == null) return;
    String subject = body.optString(FIELD_SUBJECT, "").trim();
    if (subject.isEmpty()) {
      writeError(response, HttpServletResponse.SC_BAD_REQUEST, "Subject must not be empty");
      return;
    }
    if (subject.length() > 60) subject = subject.substring(0, 60);
    OBContext previous = enterTenantAdminMode(ctx);
    try {
      SupportConversation conv = store.findConversation(convId);
      if (!belongsToUser(conv, ctx.userId)) {
        writeError(response, HttpServletResponse.SC_NOT_FOUND, MSG_CONVERSATION_NOT_FOUND);
        return;
      }
      conv.setSubject(subject);
      store.saveConversation(conv);
      JSONObject result = new JSONObject();
      result.put(FIELD_CONVERSATION, SupportConversationSupport.toConvSummaryJson(conv));
      writeJson(store, response, HttpServletResponse.SC_OK, result);
    } catch (Exception e) {
      log.error("Error renaming conversation {}", convId, e);
      writeError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, MSG_INTERNAL_ERROR);
    } finally {
      restoreTenantContext(previous);
    }
  }

  /** Soft delete (inactive rows drop out of the list). Refused while a person is handling it. */
  private void handleDeleteConversation(HttpServletResponse response, AuthContext ctx, String convId)
      throws IOException {
    OBContext previous = enterTenantAdminMode(ctx);
    try {
      SupportConversation conv = store.findConversation(convId);
      if (!belongsToUser(conv, ctx.userId)) {
        writeError(response, HttpServletResponse.SC_NOT_FOUND, MSG_CONVERSATION_NOT_FOUND);
        return;
      }
      if (Boolean.TRUE.equals(conv.isHumanTakeover()) && STATUS_OPEN.equals(conv.getStatus())) {
        writeError(response, HttpServletResponse.SC_CONFLICT, "Conversation is being handled by a person");
        return;
      }
      conv.setActive(false);
      store.saveConversation(conv);
      JSONObject result = new JSONObject();
      result.put("success", true);
      writeJson(store, response, HttpServletResponse.SC_OK, result);
    } catch (Exception e) {
      log.error("Error deleting conversation {}", convId, e);
      writeError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, MSG_INTERNAL_ERROR);
    } finally {
      restoreTenantContext(previous);
    }
  }

  private void handleReopenConversation(HttpServletResponse response, AuthContext ctx, String convId)
      throws IOException {
    OBContext previous = enterTenantAdminMode(ctx);
    try {
      SupportConversation conv = store.findConversation(convId);
      if (!belongsToUser(conv, ctx.userId)) {
        writeError(response, HttpServletResponse.SC_NOT_FOUND, MSG_CONVERSATION_NOT_FOUND);
        return;
      }
      Date now = new Date();
      // The rating reset is part of the unified help and support (Epic ETP-3504); off: as before.
      SupportConversationSupport.applyReopenState(conv, now, SupportFeatureFlags.unifiedSupportCopilot(
          GoAccountResolver.currentAccountEmail(), ctx.clientId));
      store.saveConversation(conv);
      // System message to mark reopen in the thread
      saveMessage(conv, SENDER_AI, AI_AGENT_NAME,
          "La conversación ha sido reabierta. ¿En qué más puedo ayudarte?", now, conv.getUser(), null);
      JSONObject result = new JSONObject();
      result.put(FIELD_CONVERSATION, SupportConversationSupport.toConvSummaryJson(conv));
      result.put(FIELD_MESSAGES, SupportConversationSupport.buildMessageArray(store, convId));
      writeJson(store, response, HttpServletResponse.SC_OK, result);
    } catch (Exception e) {
      log.error("Error reopening conversation {}", convId, e);
      writeError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, MSG_INTERNAL_ERROR);
    } finally {
      restoreTenantContext(previous);
    }
  }

  // --- Copilot native support: escalate to a person (see SupportEscalationEndpoint) ---

  private static final int ESCALATION_LOCK_STRIPES = 256;
  private static final ReentrantLock[] ESCALATION_LOCKS = Stream.generate(ReentrantLock::new)
      .limit(ESCALATION_LOCK_STRIPES).toArray(ReentrantLock[]::new);
  /** How long a second escalation of the same chat waits for the first; a field so tests can shorten it. */
  static long escalationLockWaitMs = 30_000;

  /** The lock of a chat: striped, so it needs no clean-up (two chats may share one, which only serializes them). */
  static ReentrantLock escalationLock(String chatId) {
    return ESCALATION_LOCKS[(chatId.hashCode() & Integer.MAX_VALUE) % ESCALATION_LOCK_STRIPES];
  }

  // --- Auth ---

  /** JWT-derived identity for a request: the AD_User plus the client/org used both to stamp new
   * rows and to switch the ambient {@code OBContext} (same claims
   * {@link com.etendoerp.go.schemaforge.NeoServletSupport} uses to build a real context). */
  static final class AuthContext {
    final String userId;
    final String roleId;
    final String clientId;
    final String orgId;

    AuthContext(String userId, String roleId, String clientId, String orgId) {
      this.userId = userId;
      this.roleId = roleId;
      this.clientId = clientId;
      this.orgId = orgId;
    }
  }

  /** Switches the ambient {@code OBContext} to the request's user/role/client/org and enters admin
   * mode on top — see {@link DalSupportConversationStore#enterTenantAdminMode} for why the
   * request's real role (not System Administrator) matters. */
  private OBContext enterTenantAdminMode(AuthContext ctx) {
    return store.enterTenantAdminMode(ctx.userId, ctx.roleId, ctx.clientId, ctx.orgId);
  }

  private void restoreTenantContext(OBContext previous) {
    store.restoreTenantContext(previous);
  }

  /**
   * ETP-5455 — the shared environment pipeline under {@link SurfacePolicy#NEO_AUXILIARY}: support
   * is exactly what a commercially blocked customer still needs, so no access check applies, and
   * the cookie / Bearer / kill-switch rules are the ones every other environment surface uses.
   * {@code identify} rather than {@code authenticate} because this servlet installs its own
   * per-operation tenant context from the identity ({@code setTenantContext}).
   */
  private AuthContext authenticate(HttpServletRequest request, HttpServletResponse response)
      throws IOException {
    EnvironmentAuthOutcome outcome = authenticator.identify(request, SurfacePolicy.NEO_AUXILIARY);
    if (!outcome.isAuthenticated()) {
      log.warn("Support chat: refused ({}): {}", outcome.getHttpStatus(), outcome.getMessage());
      writeError(response, outcome.getHttpStatus(), outcome.getMessage());
      return null;
    }
    return new AuthContext(outcome.getUserId(), outcome.getRoleId(), outcome.getClientId(),
        outcome.getOrgId());
  }

  // --- Internal webhook endpoints (ticket linking / human takeover) ---

  /**
   * Whether the presented secret is the configured one. Fails closed: with no secret configured nothing
   * matches (an empty setting used to let every caller in), and the comparison does not stop at the first
   * different byte ({@link MessageDigest#isEqual}). Package-private: also used by {@link SupportJiraWebhookHandler}.
   */
  static boolean secretMatches(String configured, String presented) {
    if (configured == null || configured.isEmpty() || presented == null) {
      return false;
    }
    return MessageDigest.isEqual(configured.getBytes(StandardCharsets.UTF_8),
        presented.getBytes(StandardCharsets.UTF_8));
  }

  // --- DB helpers ---

  static boolean belongsToUser(SupportConversation conv, String userId) {
    return conv != null && conv.getUser() != null && userId.equals(conv.getUser().getId());
  }

  /** Persists a message, including the sender's own outgoing
   * attachments (request wire format {@code [{name, mimeType, data}]}) as the {@code [{filename,
   * mimeType}]} shape the frontend's {@code AttachmentItem} already renders for Jira-sourced
   * attachments — no {@code id}, since there is no fetchable Jira attachment id for the user's
   * own just-sent message. Mirrors {@link SupportJiraWebhookHandler#insertJiraMessage}'s
   * null-vs-empty convention: the column is left {@code null} (never an empty-array string) when
   * {@code attachments} is null/empty/all-malformed. */
  private void saveMessage(SupportConversation conv, String sender, String senderName,
      String text, Date timestamp, User createdBy, JSONArray attachments) {
    SupportMessage msg = store.newMessage();
    msg.setNewOBObject(true);
    msg.setId(newId());
    msg.setClient(conv.getClient());
    msg.setOrganization(conv.getOrganization());
    msg.setCreatedBy(createdBy);
    msg.setUpdatedBy(createdBy);
    msg.setConversation(conv);
    msg.setSender(sender);
    msg.setSenderName(senderName);
    msg.setText(text);
    msg.setMessageDate(timestamp);
    String attachmentsJson = SupportAttachmentHelpers.buildOutgoingAttachmentsJson(attachments);
    if (attachmentsJson != null) {
      msg.setAttachments(attachmentsJson);
    }
    store.saveMessage(msg);
  }

  /** Package-private: also used by {@link SupportJiraWebhookHandler} when storing an inbound Jira comment. */
  static void updateConvSummary(SupportConversationStore store, String convId, String lastMsg, Date ts) {
    SupportConversation conv = store.findConversation(convId);
    conv.setLastMessage(lastMsg.length() > 120 ? lastMsg.substring(0, 120) + "…" : lastMsg);
    conv.setLastActivity(ts);
    store.saveConversation(conv);
  }

  /** Package-private: also used by {@link SupportJiraWebhookHandler} to mint message/comment ids. */
  /**
   * {@code GET /sws/support/capabilities} — what this account has switched on, evaluated here (Epic
   * ETP-3504, 11-26). Read by the AI BFF with the user's own credential, so the BFF never trusts
   * the browser's verdict on a feature flag.
   */
  private void handleCapabilities(HttpServletResponse response, AuthContext ctx) throws IOException {
    OBContext previous = enterTenantAdminMode(ctx);
    try {
      String accountEmail = GoAccountResolver.currentAccountEmail();
      JSONObject result = new JSONObject();
      result.put(SupportFeatureFlags.CAPABILITY_UNIFIED_SUPPORT_COPILOT,
          SupportFeatureFlags.unifiedSupportCopilot(accountEmail, ctx.clientId));
      result.put(SupportFeatureFlags.CAPABILITY_COPILOT_NATIVE_SUPPORT,
          SupportFeatureFlags.copilotNativeSupport(accountEmail, ctx.clientId));
      result.put(SupportFeatureFlags.CAPABILITY_SUPPORT_ROADMAP_TOOL,
          SupportFeatureFlags.supportRoadmapTool(accountEmail, ctx.clientId));
      result.put(SupportFeatureFlags.CAPABILITY_SUPPORT_ANSWER_QUALITY,
          SupportFeatureFlags.supportAnswerQuality(accountEmail, ctx.clientId));
      result.put(SupportFeatureFlags.CAPABILITY_SUPPORT_TURN_LOGGING,
          SupportFeatureFlags.supportTurnLogging(accountEmail, ctx.clientId));
      result.put(SupportFeatureFlags.CAPABILITY_SUPPORT_STRONG_MODEL,
          SupportFeatureFlags.supportStrongModel(accountEmail, ctx.clientId));
      result.put(SupportFeatureFlags.CAPABILITY_SUPPORT_CODE_SEARCH,
          SupportFeatureFlags.supportCodeSearch(accountEmail, ctx.clientId));
      result.put(SupportFeatureFlags.CAPABILITY_SUPPORT_USER_FEATURES,
          SupportFeatureFlags.supportUserFeatures(accountEmail, ctx.clientId));
      // Usage limits of the AI BFF (ETP-6785): who the counters belong to, and whether the tenant is a trial.
      putTrial(result, ctx.clientId);
      result.put(SupportFeatureFlags.CAPABILITY_ACCOUNT, ctx.userId);
      result.put(SupportFeatureFlags.CAPABILITY_TENANT, ctx.clientId);
      result.put(SupportFeatureFlags.CAPABILITY_SUPPORT_TICKET_FOLLOWUP,
          SupportFeatureFlags.supportTicketFollowup(accountEmail, ctx.clientId));
      result.put(SupportFeatureFlags.CAPABILITY_SUPPORT_HUMAN_TURNS,
          SupportFeatureFlags.supportHumanTurns(accountEmail, ctx.clientId));
      writeJson(store, response, HttpServletResponse.SC_OK, result);
    } catch (Exception e) {
      log.error("Error resolving support capabilities", e);
      writeError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, MSG_INTERNAL_ERROR);
    } finally {
      restoreTenantContext(previous);
    }
  }

  /** Adds `trial`; when the environment cannot be resolved it is left out (the BFF then applies the trial limits) and the other capabilities are still published. */
  private void putTrial(JSONObject result, String clientId) {
    try {
      result.put(SupportFeatureFlags.CAPABILITY_TRIAL, isTrialTenant(clientId));
    } catch (Exception e) {
      log.warn("Could not resolve the environment type for the trial capability", e);
    }
  }

  /** True when the tenant's environment is a demo (trial); an unresolved environment is not a trial. */
  static boolean isTrialTenant(String clientId) {
    TenantEnvironmentLifecycleService.EnvironmentSnapshot snapshot =
        new TenantEnvironmentLifecycleService().resolve(clientId);
    return snapshot != null && snapshot.getType() == EnvironmentAccessPolicy.EnvironmentType.DEMO;
  }

  static String newId() {
    return java.util.UUID.randomUUID().toString().replace("-", "");
  }

  /**
   * Unified Copilot + ValerIA (11-26): the Copilot opens the support case of one of its chats with
   * that chat's own id (its UUID without dashes), so the chat and its case are the same conversation
   * for the user — no link to store anywhere. Only an id with exactly the shape {@link #newId()}
   * produces is accepted; anything else (or an id already in use) gets a fresh one.
   */
  static String requestedConversationId(String raw) {
    if (raw == null) return null;
    // Stored ids are upper case (Openbravo convention): the lookups that follow compare exactly.
    String id = raw.trim().toUpperCase(java.util.Locale.ROOT);
    return id.matches("[0-9A-F]{32}") ? id : null;
  }

  // --- HTTP utilities ---

  /** Largest body of a route that carries no files (rating, rename, diagnostics, webhooks...), in characters. */
  static final int MAX_BODY_CHARS = 1_000_000;
  /**
   * Largest body of a route that carries files in base64 (create case, send message, escalate): ten
   * files of 10 MB are about 134 MB of base64, so this is a cap on the request, and
   * {@link SupportJiraAttachments} still limits the files themselves.
   */
  static final int MAX_BODY_CHARS_WITH_FILES = 30_000_000;

  /** Parse request body without writing an error response on failure (returns null on parse error or a body past {@link #MAX_BODY_CHARS}). */
  static JSONObject parseBodySilent(HttpServletRequest request) {
    return SupportRequestBody.parseSilent(request);
  }

  /** Package-private: also used by {@link SupportJiraWebhookHandler} to write raw webhook acks. */
  static void writeRaw(HttpServletResponse response, int status, String json) throws IOException {
    response.setStatus(status);
    response.setContentType(CONTENT_TYPE_JSON);
    response.setCharacterEncoding(CHARSET_UTF8);
    response.getWriter().write(json);
  }

  /** Package-private: also used by {@link SupportJiraWebhookHandler}. */
  static void writeJson(SupportConversationStore store, HttpServletResponse response, int status,
      JSONObject body) throws IOException {
    // The session flush mode is COMMIT (not AUTO); flushing here — instead of trusting the
    // end-of-request auto-commit — is what makes pending saves in this response durable.
    store.flush();
    response.setStatus(status);
    response.setContentType(CONTENT_TYPE_JSON);
    response.setCharacterEncoding(CHARSET_UTF8);
    try (PrintWriter writer = response.getWriter()) {
      writer.write(body.toString());
    }
  }

  /** Package-private: also used by {@link SupportJiraWebhookHandler}. */
  static void writeError(HttpServletResponse response, int status, String message)
      throws IOException {
    ProtocolErrorAdapters.writeRestError(response, status, message,
        FIELD_MESSAGE, FIELD_STATUS, FIELD_ERROR);
  }
}