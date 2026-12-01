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

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Date;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.hibernate.criterion.Restrictions;
import org.openbravo.base.provider.OBProvider;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.core.SessionHandler;
import org.openbravo.dal.service.OBCriteria;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.access.User;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.common.enterprise.Organization;

import com.etendoerp.go.auth.EnvironmentAuthOutcome;
import com.etendoerp.go.auth.EnvironmentRequestAuthenticator;
import com.etendoerp.go.auth.SurfacePolicy;
import com.etendoerp.go.common.BoundedJsonParser;
import com.etendoerp.go.common.GoAccountResolver;
import com.etendoerp.go.common.ConfigPropertyReader;
import com.etendoerp.go.common.EtendoGoCorsServlet;
import com.etendoerp.go.common.ProtocolErrorAdapters;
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
 *
 * Conversations and messages are persisted via OBDal against the AD-registered entities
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
  private static final String FIELD_MESSAGE     = "message";
  private static final String FIELD_MESSAGES    = "messages";
  private static final String FIELD_CONVERSATIONS = "conversations";
  private static final String FIELD_CONVERSATION  = "conversation";
  private static final String FIELD_CONVERSATION_ID = "conversationId";
  private static final String FIELD_STATUS      = "status";
  private static final String FIELD_ERROR       = "error";
  private static final String FIELD_SUBJECT     = "subject";
  private static final String FIELD_UNREAD      = "unread";
  private static final String FIELD_RATED       = "rated";
  private static final String FIELD_ATTACHMENTS = "attachments";
  private static final String MSG_INTERNAL_ERROR = "Internal error";
  private static final String MSG_CONVERSATION_NOT_FOUND = "Conversation not found";
  private static final String MSG_ATTACHMENT_NOT_FOUND = "Attachment not found";
  private static final String HEADER_INTERNAL_SECRET = "X-Internal-Secret";
  private static final String MSG_INVALID_SECRET = "Invalid secret";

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
  private static final String FIELD_JIRA_TICKET_KEY = "jiraTicketKey";

  private static final String SENDER_AI    = "ai";
  private static final String SENDER_USER  = "user";
  private static final String STATUS_OPEN  = "open";
  private static final String STATUS_CLOSED = "closed";
  private static final String AI_AGENT_NAME = "ValerIA";
  private static final String AI_STUB_REPLY =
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

  private static final DateTimeFormatter ISO_NO_ZONE =
      DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS");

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

    String[] parts = pathInfo.split("/");
    if (parts.length == 4 && FIELD_CONVERSATIONS.equals(parts[1]) && FIELD_MESSAGES.equals(parts[3])) {
      handleGetMessages(response, ctx, parts[2]);
      return;
    }
    if (parts.length == 3 && FIELD_ATTACHMENTS.equals(parts[1])) {
      handleGetAttachment(response, ctx, parts[2]);
      return;
    }

    writeError(response, HttpServletResponse.SC_NOT_FOUND, "Unknown endpoint: " + pathInfo);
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
      handleDiagnostics(request, response, ctx);
      return;
    }

    if (dispatchConversationAction(pathInfo, request, response, ctx)) return;

    writeError(response, HttpServletResponse.SC_NOT_FOUND, "Unknown endpoint: " + pathInfo);
  }

  /** Unauthenticated internal / webhook endpoints. Returns true if the request was handled. */
  private boolean dispatchInternalRoute(String pathInfo, HttpServletRequest request, HttpServletResponse response)
      throws IOException {
    if ("/jira-webhook".equals(pathInfo)) {
      SupportJiraWebhookHandler.handle(request, response);
      return true;
    }
    if ("/internal/set-ticket".equals(pathInfo)) {
      handleSetTicket(request, response);
      return true;
    }
    if ("/internal/set-human-takeover".equals(pathInfo)) {
      handleSetHumanTakeover(request, response);
      return true;
    }
    if ("/internal/reset-human-takeover".equals(pathInfo)) {
      handleResetHumanTakeover(request, response);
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
      writeError(response, HttpServletResponse.SC_NOT_FOUND, "Unknown endpoint: " + pathInfo);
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
      handleEscalate(request, response, ctx, convId);
      return true;
    }
    return false;
  }

  // --- Endpoint handlers ---

  /** The unified help and support flag for this request's account and tenant. Never throws (false). */
  private static boolean unifiedSupportOn(AuthContext ctx) {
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
      User user = OBDal.getInstance().get(User.class, ctx.userId);
      OBCriteria<SupportConversation> crit = OBDal.getInstance().createCriteria(SupportConversation.class);
      crit.add(Restrictions.eq(SupportConversation.PROPERTY_USER, user));
      crit.addOrderBy(SupportConversation.PROPERTY_LASTACTIVITY, false);
      JSONArray arr = new JSONArray();
      for (SupportConversation conv : crit.list()) {
        arr.put(toConvSummaryJson(conv));
      }
      JSONObject result = new JSONObject();
      result.put(FIELD_CONVERSATIONS, arr);
      writeJson(response, HttpServletResponse.SC_OK, result);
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
    JSONObject body = parseBody(request, response, MAX_BODY_CHARS_WITH_FILES);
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
      User user = OBDal.getInstance().get(User.class, userId);
      Client client = OBDal.getInstance().get(Client.class, ctx.clientId);
      Organization org = OBDal.getInstance().get(Organization.class, ctx.orgId);
      String subject = firstMessage.length() > 60
          ? firstMessage.substring(0, 60) + "…" : firstMessage;
      Date now = new Date();

      SupportConversation conv = OBProvider.getInstance().get(SupportConversation.class);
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
          && OBDal.getInstance().get(SupportConversation.class, requestedId) == null
          ? requestedId : newId());
      conv.setClient(client);
      conv.setOrganization(org);
      conv.setUser(user);
      conv.setSubject(subject);
      conv.setStatus(STATUS_OPEN);
      conv.setLastActivity(now);
      OBDal.getInstance().save(conv);

      // Insert user message
      saveMessage(conv, SENDER_USER, "Tú", firstMessage, now, user, attachments);

      // Commit before calling ADK so background set-ticket can see the new conversation row
      // (the ADK's callback arrives via a separate HTTP request/transaction). Uses
      // SessionHandler directly (not a raw JDBC commit) so the Hibernate Transaction stays in
      // sync and the messages saved afterwards are actually committed at end of request.
      SessionHandler.getInstance().commitAndStart();

      // AI reply
      String locale = body.optString("locale", "es");
      String userEmail = SupportIntegrationClient.getUserEmail(userId);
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
      saveMessage(conv, SENDER_AI, AI_AGENT_NAME, aiReplyText, aiNow, user);
      updateConvSummary(conv.getId(), aiReplyText, aiNow);

      JSONObject result = new JSONObject();
      result.put(FIELD_CONVERSATION, toConvSummaryJson(conv));
      result.put(FIELD_MESSAGES, buildMessageArray(conv.getId()));
      writeJson(response, HttpServletResponse.SC_CREATED, result);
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
      SupportConversation conv = OBDal.getInstance().get(SupportConversation.class, convId);
      if (!belongsToUser(conv, ctx.userId)) {
        writeError(response, HttpServletResponse.SC_NOT_FOUND, MSG_CONVERSATION_NOT_FOUND);
        return;
      }
      conv.setUnread(false);
      OBDal.getInstance().save(conv);
      JSONObject result = new JSONObject();
      result.put(FIELD_MESSAGES, buildMessageArray(convId));
      writeJson(response, HttpServletResponse.SC_OK, result);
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
    OBContext.setAdminMode(true);
    try {
      SupportMessage msg = SupportAttachmentHelpers.findMessageByAttachmentId(jiraAttachmentId);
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
      OBContext.restorePreviousMode();
    }
  }

  private void handleSendMessage(HttpServletRequest request, HttpServletResponse response,
      AuthContext ctx, String convId) throws IOException {
    JSONObject body = parseBody(request, response, MAX_BODY_CHARS_WITH_FILES);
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
      SupportConversation conv = OBDal.getInstance().get(SupportConversation.class, convId);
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
      syncHumanTakeoverFromJira(conv);

      // If ticket is assigned to a human agent, block AI response
      if (Boolean.TRUE.equals(conv.isHumanTakeover())) {
        // Human agent is handling this — forward user message to Jira, send no AI reply.
        // An attachment-only message (no text) needs a descriptive fallback: Jira rejects a
        // blank comment body, so without this the message would silently never reach the ticket.
        final String finalKey = conv.getJiraTicketKey();
        final String finalText = text.isEmpty()
            ? SupportIntegrationClient.describeAttachments(attachments)
            : text;
        // Public: the customer will see this reflected in the portal, same as any other reply
        // they post there directly — this is just their own message, forwarded.
        backgroundTaskRunner.accept("jira-comment",
            () -> SupportIntegrationClient.postJiraComment(finalKey, finalText, false));
        // Native Copilot support (F4): the files go to the ticket too, not only a note that they exist.
        if (hasAttachments
            && SupportFeatureFlags.copilotNativeSupport(GoAccountResolver.currentAccountEmail(), ctx.clientId)) {
          List<SupportJiraAttachments.FileToUpload> files = SupportJiraAttachments.select(attachments);
          if (!files.isEmpty()) {
            // First and in this request (the DAL session is the request's): Etendo keeps the files
            // whatever Jira does afterwards.
            storeFilesInEtendo(conv, ctx, files);
            backgroundTaskRunner.accept("jira-attachments",
                () -> SupportJiraEscalation.uploadToTicket(finalKey, files));
          }
        }
        JSONObject result = new JSONObject();
        result.put(FIELD_MESSAGES,     buildMessageArray(convId));
        result.put(FIELD_CONVERSATION, toConvSummaryJson(conv));
        writeJson(response, HttpServletResponse.SC_OK, result);
        return;
      }

      // Not under human takeover right now (DB is the source of truth) — always assert that to
      // the ADK via the reliable text-marker channel, since stateDelta can't be trusted for this
      // field either (see HUMAN_TAKEOVER_SYNC_MARKER's javadoc). Idempotent when it was already
      // false, so it's safe to prepend on every turn rather than only right after a reset.
      // App context block (see SupportAppContext) goes AFTER every VALERIA_* marker and right
      // before the user's text: the ADK strips the markers first (each anchored at the start),
      // then the context block. The user's own text is scrubbed of the block delimiters.
      // Only with the unified help and support flag (Epic ETP-3504); off: the text as before.
      final boolean unified = SupportFeatureFlags.unifiedSupportCopilot(
          GoAccountResolver.currentAccountEmail(), ctx.clientId);
      String contextBlock = unified
          ? SupportAppContext.buildBlock(body.optJSONObject(SupportAppContext.FIELD_CONTEXT),
              SupportAppContext.resolveAccount(ctx.clientId, ctx.roleId,
                  SupportIntegrationClient.resolveEnvironment(request.getServerName()),
                  body.optString("locale", null)))
          : "";
      String textForAdk = HUMAN_TAKEOVER_SYNC_MARKER + contextBlock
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
        textForAdk = String.format(RESET_TICKET_CONTEXT_MARKER_FORMAT, conv.getPreviousJiraTicketKey())
            + textForAdk;
      } else if (conv.getJiraTicketKey() != null) {
        // Already linked to a ticket — assert it via the same reliable channel (see
        // JIRA_TICKET_SYNC_MARKER_FORMAT's javadoc) instead of trusting the ADK's own session
        // state, which a background-task-created ticket key does not reliably persist into.
        textForAdk = String.format(JIRA_TICKET_SYNC_MARKER_FORMAT, conv.getJiraTicketKey())
            + textForAdk;
      }
      // An old conversation may have lost its ADK session (404 on /run): recreate it, as the
      // create-conversation handler does, and the client retries the send once.
      final String sessionLocale = body.optString("locale", "es");
      final String sessionAccountEmail = GoAccountResolver.currentAccountEmail();
      final String sessionClientId = ctx.clientId;
      final String sessionEnvironment = SupportIntegrationClient.resolveEnvironment(request.getServerName());
      Runnable recreateSession = () -> SupportIntegrationClient.createAdkSession(userId, convId,
          sessionLocale, SupportIntegrationClient.getUserEmail(userId), sessionClientId,
          sessionEnvironment, SupportFeatureFlags.valeriaFlags(sessionAccountEmail, sessionClientId));
      // Only with the unified help and support (Epic ETP-3504); off: no recreate, as before.
      String aiReplyText = SupportIntegrationClient.sendToAdk(userId, convId, textForAdk, attachments,
          null, unified ? recreateSession : null);
      if (aiReplyText == null) aiReplyText = AI_STUB_REPLY;

      Date aiNow = new Date();
      saveMessage(conv, SENDER_AI, AI_AGENT_NAME, aiReplyText, aiNow, user);
      updateConvSummary(convId, aiReplyText, aiNow);

      JSONObject result = new JSONObject();
      result.put(FIELD_MESSAGES,     buildMessageArray(convId));
      result.put(FIELD_CONVERSATION, toConvSummaryJson(conv));
      writeJson(response, HttpServletResponse.SC_OK, result);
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
   * this can't rely on webhooks alone. No-op when there is no linked ticket.
   */
  private void syncHumanTakeoverFromJira(SupportConversation conv) {
    String jiraKey = conv.getJiraTicketKey();
    if (jiraKey == null || jiraKey.isEmpty()) return;

    String[] assignee = SupportIntegrationClient.getTicketAssignee(jiraKey);
    boolean assigneeKnown = assignee[0] != null || assignee[1] != null;
    boolean assigneeIsBot = SupportJiraWebhookHandler.isBotIdentity(assignee[0], assignee[1]);
    if (Boolean.TRUE.equals(conv.isHumanTakeover())) {
      if (assigneeIsBot) {
        conv.setHumanTakeover(false);
        OBDal.getInstance().save(conv);
      }
    } else if (assigneeKnown && !assigneeIsBot) {
      conv.setHumanTakeover(true);
      OBDal.getInstance().save(conv);
    }
  }

  private void handleSubmitRating(HttpServletRequest request, HttpServletResponse response,
      AuthContext ctx, String convId) throws IOException {
    JSONObject body = parseBody(request, response);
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
      SupportConversation conv = OBDal.getInstance().get(SupportConversation.class, convId);
      if (!belongsToUser(conv, ctx.userId)) {
        writeError(response, HttpServletResponse.SC_NOT_FOUND, MSG_CONVERSATION_NOT_FOUND);
        return;
      }
      String comment = body.optString("comment", "").trim();
      conv.setRated(true);
      conv.setRatingScore((long) score);
      conv.setRatingComment(comment);
      OBDal.getInstance().save(conv);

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
      writeJson(response, HttpServletResponse.SC_OK, result);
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
      SupportConversation conv = OBDal.getInstance().get(SupportConversation.class, convId);
      if (!belongsToUser(conv, ctx.userId)) {
        writeError(response, HttpServletResponse.SC_NOT_FOUND, MSG_CONVERSATION_NOT_FOUND);
        return;
      }
      conv.setStatus(STATUS_CLOSED);
      OBDal.getInstance().save(conv);
      JSONObject result = new JSONObject();
      result.put(FIELD_CONVERSATION, toConvSummaryJson(conv));
      writeJson(response, HttpServletResponse.SC_OK, result);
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
    JSONObject body = parseBody(request, response);
    if (body == null) return;
    String subject = body.optString(FIELD_SUBJECT, "").trim();
    if (subject.isEmpty()) {
      writeError(response, HttpServletResponse.SC_BAD_REQUEST, "Subject must not be empty");
      return;
    }
    if (subject.length() > 60) subject = subject.substring(0, 60);
    OBContext previous = enterTenantAdminMode(ctx);
    try {
      SupportConversation conv = OBDal.getInstance().get(SupportConversation.class, convId);
      if (!belongsToUser(conv, ctx.userId)) {
        writeError(response, HttpServletResponse.SC_NOT_FOUND, MSG_CONVERSATION_NOT_FOUND);
        return;
      }
      conv.setSubject(subject);
      OBDal.getInstance().save(conv);
      JSONObject result = new JSONObject();
      result.put(FIELD_CONVERSATION, toConvSummaryJson(conv));
      writeJson(response, HttpServletResponse.SC_OK, result);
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
      SupportConversation conv = OBDal.getInstance().get(SupportConversation.class, convId);
      if (!belongsToUser(conv, ctx.userId)) {
        writeError(response, HttpServletResponse.SC_NOT_FOUND, MSG_CONVERSATION_NOT_FOUND);
        return;
      }
      if (Boolean.TRUE.equals(conv.isHumanTakeover()) && STATUS_OPEN.equals(conv.getStatus())) {
        writeError(response, HttpServletResponse.SC_CONFLICT, "Conversation is being handled by a person");
        return;
      }
      conv.setActive(false);
      OBDal.getInstance().save(conv);
      JSONObject result = new JSONObject();
      result.put("success", true);
      writeJson(response, HttpServletResponse.SC_OK, result);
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
      SupportConversation conv = OBDal.getInstance().get(SupportConversation.class, convId);
      if (!belongsToUser(conv, ctx.userId)) {
        writeError(response, HttpServletResponse.SC_NOT_FOUND, MSG_CONVERSATION_NOT_FOUND);
        return;
      }
      Date now = new Date();
      // The rating reset is part of the unified help and support (Epic ETP-3504); off: as before.
      applyReopenState(conv, now, SupportFeatureFlags.unifiedSupportCopilot(
          GoAccountResolver.currentAccountEmail(), ctx.clientId));
      OBDal.getInstance().save(conv);
      // System message to mark reopen in the thread
      saveMessage(conv, SENDER_AI, AI_AGENT_NAME,
          "La conversación ha sido reabierta. ¿En qué más puedo ayudarte?", now, conv.getUser());
      JSONObject result = new JSONObject();
      result.put(FIELD_CONVERSATION, toConvSummaryJson(conv));
      result.put(FIELD_MESSAGES, buildMessageArray(convId));
      writeJson(response, HttpServletResponse.SC_OK, result);
    } catch (Exception e) {
      log.error("Error reopening conversation {}", convId, e);
      writeError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, MSG_INTERNAL_ERROR);
    } finally {
      restoreTenantContext(previous);
    }
  }

  // --- Copilot native support: escalate to a person ---

  /** Longest reason accepted for an escalation; a longer one is cut. */
  static final int MAX_ESCALATION_REASON = 500;
  private static final String FIELD_REASON = "reason";
  private static final String FIELD_KIND = "kind";
  private static final String FIELD_TICKET = "ticket";
  private static final String FIELD_ALREADY_ESCALATED = "alreadyEscalated";
  private static final String ERROR_NOT_A_SYSTEM_FAILURE = "not_a_system_failure";
  private static final String ERROR_TICKET_UNAVAILABLE = "ticket_unavailable";

  /**
   * {@code POST /sws/support/conversations/:chatId/escalate} — the Copilot hands the user to a person
   * (Epic ETP-3504, fusion Copilot + ValerIA, phase F2). The core creates the Jira ticket itself and
   * escalates it, so the Copilot needs one call. Only with {@link SupportFeatureFlags#copilotNativeSupport}
   * on (else 404, as if the endpoint did not exist). Body: {@code {reason, kind?: "person" |
   * "system_failure", context?, findings?, attachments?}}.
   * <ul>
   * <li>{@code chatId}: the Copilot chat's id as the support case id (see {@link #requestedConversationId});
   * the case is loaded or created for the user, without calling the ADK.</li>
   * <li>Already escalated (ticket, human takeover, open): {@code 200 {ticket, alreadyEscalated:true}}.</li>
   * <li>{@code system_failure} needs a real error in the context ({@link SupportJiraEscalation#systemFailureAllowed}),
   * else {@code 400 {error:"not_a_system_failure"}}.</li>
   * <li>The ticket cannot be created (Jira off or failing): {@code 503 {error:"ticket_unavailable"}} and
   * NOTHING changes in the case — in particular no human takeover without a ticket.</li>
   * <li>Otherwise the ticket is created (linked to the previous one of a reopened case), the Copilot
   * conversation and an internal note posted, moved to "Work in progress" and assigned; the case keeps
   * the ticket, the reporter and the takeover: {@code 200 {ticket, alreadyEscalated:false}}. A failure
   * of any step after the creation is only logged.</li>
   * <li>{@code attachments} (optional, {@code [{name, mimeType, data(base64)}]}, the chat's files): uploaded to
   * the ticket last, within the same budget ({@link SupportJiraAttachments}: 10 files of 10 MB, images,
   * PDF, Word, Excel, CSV, text; the rest is skipped and logged, never an error). They are also kept in
   * Etendo as attachments of the case in the internal support panel ({@link SupportAttachmentStore}),
   * whether or not the Jira upload works.</li>
   * </ul>
   * A case that has a ticket but is not under takeover (handed back to the bot) reuses its ticket instead
   * of opening a second one; a closed case is reopened first.
   */
  private void handleEscalate(HttpServletRequest request, HttpServletResponse response, AuthContext ctx,
      String rawChatId) throws IOException {
    OBContext previous = enterTenantAdminMode(ctx);
    try {
      String accountEmail = GoAccountResolver.currentAccountEmail();
      if (!SupportFeatureFlags.copilotNativeSupport(accountEmail, ctx.clientId)) {
        writeError(response, HttpServletResponse.SC_NOT_FOUND, "Unknown endpoint: /conversations/escalate");
        return;
      }
      String chatId = requestedConversationId(rawChatId);
      if (chatId == null) {
        writeError(response, HttpServletResponse.SC_BAD_REQUEST,
            "chatId must be the Copilot chat id (32 hex characters)");
        return;
      }
      JSONObject body = parseBody(request, response, MAX_BODY_CHARS_WITH_FILES);
      if (body == null) return;
      String reason = SupportAppContext.cleanStr(body.opt(FIELD_REASON), MAX_ESCALATION_REASON);
      if (reason == null) {
        writeError(response, HttpServletResponse.SC_BAD_REQUEST, "Missing required field: reason");
        return;
      }
      String kind = body.optString(FIELD_KIND, SupportJiraEscalation.KIND_PERSON).trim();
      if (!SupportJiraEscalation.KIND_PERSON.equals(kind)
          && !SupportJiraEscalation.KIND_SYSTEM_FAILURE.equals(kind)) {
        writeError(response, HttpServletResponse.SC_BAD_REQUEST,
            "Field kind must be \"person\" or \"system_failure\"");
        return;
      }

      // One escalation per chat at a time: two parallel requests for the same chat would both see "no
      // ticket" and open two tickets (or collide on the case's primary key). The second one waits, then
      // finds the first one's committed ticket and answers alreadyEscalated.
      ReentrantLock lock = escalationLock(chatId);
      boolean locked;
      try {
        locked = lock.tryLock(escalationLockWaitMs, TimeUnit.MILLISECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        locked = false;
      }
      if (!locked) {
        writeJson(response, HttpServletResponse.SC_CONFLICT,
            new JSONObject().put(FIELD_ERROR, ERROR_ESCALATION_IN_PROGRESS));
        return;
      }
      try {
        escalateLocked(request, response, ctx, chatId, body, reason, kind);
      } finally {
        lock.unlock();
      }
    } catch (Exception e) {
      log.error("Error escalating conversation {}", rawChatId, e);
      writeError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, MSG_INTERNAL_ERROR);
    } finally {
      restoreTenantContext(previous);
    }
  }

  private static final String ERROR_ESCALATION_IN_PROGRESS = "escalation_in_progress";
  private static final int ESCALATION_LOCK_STRIPES = 256;
  private static final ReentrantLock[] ESCALATION_LOCKS = newLocks();
  /** How long a second escalation of the same chat waits for the first; a field so tests can shorten it. */
  static long escalationLockWaitMs = 30_000;

  private static ReentrantLock[] newLocks() {
    ReentrantLock[] locks = new ReentrantLock[ESCALATION_LOCK_STRIPES];
    for (int i = 0; i < locks.length; i++) {
      locks[i] = new ReentrantLock();
    }
    return locks;
  }

  /** The lock of a chat: striped, so it needs no clean-up (two chats may share one, which only serializes them). */
  static ReentrantLock escalationLock(String chatId) {
    return ESCALATION_LOCKS[(chatId.hashCode() & Integer.MAX_VALUE) % ESCALATION_LOCK_STRIPES];
  }

  /** The escalation proper, with the chat's lock held. */
  private void escalateLocked(HttpServletRequest request, HttpServletResponse response, AuthContext ctx,
      String chatId, JSONObject body, String reason, String kind) throws Exception {
    SupportConversation conv = OBDal.getInstance().get(SupportConversation.class, chatId);
    if (conv != null && !belongsToUser(conv, ctx.userId)) {
      writeError(response, HttpServletResponse.SC_NOT_FOUND, MSG_CONVERSATION_NOT_FOUND);
      return;
    }
    // The files the user attached in the chat (F4): validated here, uploaded to the ticket by the escalation.
    List<SupportJiraAttachments.FileToUpload> files = SupportJiraAttachments.select(
        body.optJSONArray(FIELD_ATTACHMENTS));
    if (isEscalatedToPerson(conv)) {
      // Nothing to escalate, but files that arrive now still belong in Etendo (first: it does not
      // depend on Jira) and on the ticket (both fail-soft).
      if (storeFilesInEtendo(conv, ctx, files) > 0) {
        SessionHandler.getInstance().commitAndStart();
      }
      SupportJiraEscalation.uploadToTicket(conv.getJiraTicketKey(), files);
      writeJson(response, HttpServletResponse.SC_OK, escalationResult(conv.getJiraTicketKey(), true));
      return;
    }

    String environment = SupportIntegrationClient.resolveEnvironment(request.getServerName());
    JSONObject frontContext = body.optJSONObject(SupportAppContext.FIELD_CONTEXT);
    JSONObject merged = frontContext == null ? new JSONObject() : new JSONObject(frontContext.toString());
    JSONArray findings = body.optJSONArray("findings");
    if (findings != null) {
      merged.put("findings", findings);
    }
    JSONObject appContext = SupportAppContext.sanitizeWithAccount(merged,
        SupportAppContext.resolveAccount(ctx.clientId, ctx.roleId, environment,
            body.optString("locale", null)));
    if (SupportJiraEscalation.KIND_SYSTEM_FAILURE.equals(kind)
        && !SupportJiraEscalation.systemFailureAllowed(appContext)) {
      writeJson(response, HttpServletResponse.SC_BAD_REQUEST,
          new JSONObject().put(FIELD_ERROR, ERROR_NOT_A_SYSTEM_FAILURE));
      return;
    }
    String userEmail = SupportIntegrationClient.getUserEmail(ctx.userId);
    if (userEmail == null || userEmail.isEmpty()) {
      // ValerIA refuses these too: a ticket without the customer as reporter reaches nobody.
      log.warn("Escalation of {} refused: user {} has no email (set one in the user record)", chatId, ctx.userId);
      writeError(response, HttpServletResponse.SC_BAD_REQUEST, "The user has no email to open a ticket with");
      return;
    }

    SupportJiraEscalation.Request req = buildEscalationRequest(conv, chatId, ctx, reason, kind, userEmail,
        appContext);
    req.attachments = files;
    // Right after the ticket exists, before comments, transition, assignment and files: the case holds
    // the key and it is COMMITTED. Jira's webhooks about our own comments arrive within moments and look
    // the case up by key; until then they would find nothing and be dropped.
    final SupportConversation[] caseHolder = { conv };
    final boolean[] linkedEarly = { false };
    req.onTicketCreated = key -> {
      caseHolder[0] = linkCaseToTicket(caseHolder[0], ctx, chatId, reason, key, null, new Date());
      linkedEarly[0] = true;
      SessionHandler.getInstance().commitAndStart();
    };
    SupportJiraEscalation.Result result = SupportJiraEscalation.escalate(req);
    if (result == null) {
      writeJson(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
          new JSONObject().put(FIELD_ERROR, ERROR_TICKET_UNAVAILABLE));
      return;
    }

    if (linkedEarly[0]) {
      // Already linked and committed; only what the escalation learned afterwards is left.
      if (result.reporterAccountId != null) {
        caseHolder[0].setJiraReporterAccountId(result.reporterAccountId);
        OBDal.getInstance().save(caseHolder[0]);
      }
    } else {
      // An existing ticket was reused: this is the only link.
      caseHolder[0] = linkCaseToTicket(caseHolder[0], ctx, chatId, reason, result.ticketKey,
          result.reporterAccountId, new Date());
    }
    // Committed before the lock is released: a second escalation of this chat must see it escalated.
    SessionHandler.getInstance().commitAndStart();
    // After the ticket work, so the Jira time budget is untouched; whatever Jira did with the files,
    // Etendo keeps them (the case is committed above, so a storage problem cannot undo the escalation).
    if (storeFilesInEtendo(caseHolder[0], ctx, files) > 0) {
      SessionHandler.getInstance().commitAndStart();
    }
    log.info("Support case {} escalated to a person: ticket {} ({})", chatId, result.ticketKey, kind);
    writeJson(response, HttpServletResponse.SC_OK, escalationResult(result.ticketKey, false));
  }

  /**
   * Keeps the files the user attached in Etendo, as standard attachments of the case's record in the
   * internal support panel ({@link SupportAttachmentStore}). Only called with the native support flag
   * on. Never throws; the caller commits.
   *
   * @return how many files were stored
   */
  private static int storeFilesInEtendo(SupportConversation conv, AuthContext ctx,
      List<SupportJiraAttachments.FileToUpload> files) {
    if (files.isEmpty() || conv == null) {
      return 0;
    }
    try {
      String orgId = conv.getOrganization() != null && conv.getOrganization().getId() != null
          ? conv.getOrganization().getId() : ctx.orgId;
      return SupportAttachmentStore.store(conv.getId(), orgId, files);
    } catch (RuntimeException e) {
      log.warn("Attachments of case {} NOT stored in Etendo: {}", conv.getId(), e.toString());
      return 0;
    }
  }

  /**
   * Links the case to its ticket and puts it under human takeover (creating the case when the chat has
   * none, reopening it when closed), and saves it. Safe to run twice.
   *
   * @return the case (the new one when it had to be created)
   */
  private static SupportConversation linkCaseToTicket(SupportConversation existing, AuthContext ctx,
      String chatId, String reason, String ticketKey, String reporterAccountId, Date now) {
    SupportConversation conv = existing;
    if (conv == null) {
      conv = newEscalationConversation(ctx, chatId, reason, now);
    } else if (STATUS_CLOSED.equals(conv.getStatus())) {
      applyReopenState(conv, now, true);
    }
    conv.setJiraTicketKey(ticketKey);
    if (reporterAccountId != null) {
      conv.setJiraReporterAccountId(reporterAccountId);
    }
    conv.setHumanTakeover(true);
    conv.setLastMessage(reason.length() > 120 ? reason.substring(0, 120) + "…" : reason);
    conv.setLastActivity(now);
    OBDal.getInstance().save(conv);
    return conv;
  }

  // --- Copilot native support: diagnostics ---

  private static final String FIELD_QUESTION = "question";
  /** Longest question looked at; a longer one is cut. */
  static final int MAX_DIAGNOSTICS_QUESTION = 1000;

  /**
   * {@code POST /sws/support/diagnostics} — what the Copilot gets beyond the manual when it answers
   * support itself (Epic ETP-3504, fusion Copilot + ValerIA, phase F3): the product roadmap and the open
   * issues (known failures), the known-errors catalogue and the server log of the failed requests. Only
   * with {@link SupportFeatureFlags#copilotNativeSupport} on (else 404, as if the endpoint did not exist).
   * Body: {@code {question, context?}} ({@code question}: the user's last message; {@code context}: the
   * app context, validated like the escalation's). Answer: {@code 200 {roadmap:[{titulo, estado}],
   * issues:[{titulo}], knownErrors:[{explicacion, queHacer?}], serverLog?: "text"}}, everything
   * already filtered and masked. Fail-soft: a part that fails or is slow comes back empty (the three run
   * in parallel inside {@link SupportDiagnostics#TOTAL_BUDGET}), so a healthy call is always a 200.
   * See {@link SupportDiagnostics}.
   */
  private void handleDiagnostics(HttpServletRequest request, HttpServletResponse response, AuthContext ctx)
      throws IOException {
    boolean enabled;
    OBContext previous = enterTenantAdminMode(ctx);
    try {
      enabled = SupportFeatureFlags.copilotNativeSupport(GoAccountResolver.currentAccountEmail(), ctx.clientId);
    } catch (Exception e) {
      log.error("Error evaluating the native support flag for diagnostics", e);
      writeError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, MSG_INTERNAL_ERROR);
      return;
    } finally {
      restoreTenantContext(previous);
    }
    if (!enabled) {
      writeError(response, HttpServletResponse.SC_NOT_FOUND, "Unknown endpoint: /diagnostics");
      return;
    }
    // Each call spends GitHub and Datadog quota: a few per minute per user, in memory.
    if (!SupportDiagnostics.allowCall(ctx.userId)) {
      response.setHeader("Retry-After", String.valueOf(SupportDiagnostics.RATE_WINDOW.toSeconds()));
      writeError(response, 429, "Too many requests");
      return;
    }
    try {
      JSONObject body = parseBody(request, response);
      if (body == null) return;
      String question = SupportAppContext.cleanStr(body.opt(FIELD_QUESTION), MAX_DIAGNOSTICS_QUESTION);
      JSONObject context = SupportAppContext.sanitize(body.optJSONObject(SupportAppContext.FIELD_CONTEXT));
      String environment = SupportIntegrationClient.resolveEnvironment(request.getServerName());
      // Outside the tenant context on purpose: this waits on GitHub and Datadog, not on the database.
      writeJson(response, HttpServletResponse.SC_OK,
          SupportDiagnostics.run(question == null ? "" : question, context, environment));
    } catch (Exception e) {
      log.error("Error building the support diagnostics", e);
      writeError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, MSG_INTERNAL_ERROR);
    }
  }

  private static boolean isEscalatedToPerson(SupportConversation conv) {
    return conv != null && conv.getJiraTicketKey() != null && !conv.getJiraTicketKey().isEmpty()
        && Boolean.TRUE.equals(conv.isHumanTakeover()) && STATUS_OPEN.equals(conv.getStatus());
  }

  private static JSONObject escalationResult(String ticket, boolean already) throws JSONException {
    return new JSONObject().put(FIELD_TICKET, ticket).put(FIELD_ALREADY_ESCALATED, already);
  }

  /** What to ask Jira for: reuse the case's open ticket, or create one (linked to the previous, if any). */
  private static SupportJiraEscalation.Request buildEscalationRequest(SupportConversation conv, String chatId,
      AuthContext ctx, String reason, String kind, String userEmail, JSONObject appContext)
      throws JSONException {
    SupportJiraEscalation.Request req = new SupportJiraEscalation.Request();
    req.reporterEmail = userEmail;
    req.reason = reason;
    req.kind = kind;
    JSONArray findings = appContext.optJSONArray("findings");
    for (int i = 0; findings != null && i < findings.length(); i++) {
      req.findings.add(findings.optString(i));
    }
    String key = conv == null ? null : conv.getJiraTicketKey();
    boolean hasKey = key != null && !key.isEmpty();
    boolean closed = conv != null && STATUS_CLOSED.equals(conv.getStatus());
    if (hasKey && !closed) {
      req.existingKey = key;
    } else if (hasKey) {
      req.previousKey = key;
    } else if (conv != null && conv.getPreviousJiraTicketKey() != null
        && !conv.getPreviousJiraTicketKey().isEmpty()) {
      req.previousKey = conv.getPreviousJiraTicketKey();
    }
    if (req.existingKey == null) {
      // The conversation goes only with a NEW ticket: an existing one already has its own thread.
      req.transcript = new ArrayList<>(SupportCopilotTranscript.read(chatId, ctx.userId));
    }
    req.internalNote = SupportJiraEscalation.buildInternalNote(reason, appContext,
        SupportJiraEscalation.Settings.fromRuntime().datadogUrl);
    return req;
  }

  /** The support case of a Copilot chat, created like {@link #handleCreateConversation} does, without the ADK. */
  private static SupportConversation newEscalationConversation(AuthContext ctx, String chatId, String reason,
      Date now) {
    SupportConversation conv = OBProvider.getInstance().get(SupportConversation.class);
    conv.setNewOBObject(true);
    conv.setId(chatId);
    conv.setClient(OBDal.getInstance().get(Client.class, ctx.clientId));
    conv.setOrganization(OBDal.getInstance().get(Organization.class, ctx.orgId));
    conv.setUser(OBDal.getInstance().get(User.class, ctx.userId));
    conv.setSubject(reason.length() > 60 ? reason.substring(0, 60) + "…" : reason);
    conv.setStatus(STATUS_OPEN);
    conv.setLastActivity(now);
    return conv;
  }

  /**
   * Reopen state of a case. Same chat thread and ADK session on purpose — the agent keeps the full
   * conversation history for free (it's the same session state, never reset). But the OLD Jira
   * ticket was already resolved/closed, so we must not keep commenting on it: unlink it here
   * (preserved as previousJiraTicketKey for traceability/context) and let the ADK create a fresh
   * ticket on the next real turn, same as it does for a brand-new conversation (see
   * jira_before_agent in the ADK, which only creates a ticket when state has none). The Copilot's
   * native escalation ({@link #handleEscalate}) does the same, and links the new ticket to the old.
   */
  private static void applyReopenState(SupportConversation conv, Date now, boolean resetRating) {
    conv.setStatus(STATUS_OPEN);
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

  // --- Auth ---

  /** JWT-derived identity for a request: the AD_User plus the client/org used both to stamp new
   * rows and to switch the ambient {@code OBContext} (same claims
   * {@link com.etendoerp.go.schemaforge.NeoServletSupport} uses to build a real context). */
  private static final class AuthContext {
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

  /** Switches the ambient {@code OBContext} to the request's user/role/client/org so {@code OBDal}
   * criteria queries see this tenant's rows, then enters admin mode on top to bypass entity-level
   * access checks. The real role (not System Administrator) matters here: {@code OBContext}
   * computes readable clients from {@code role.getUserLevel()} — a System-level role (like role
   * "0") always resolves readable clients to {@code ["0"]} regardless of the clientId passed in,
   * silently hiding every other client's rows even with {@code setAdminMode(true)} active. */
  private static OBContext enterTenantAdminMode(AuthContext ctx) {
    OBContext previous = OBContext.getOBContext();
    OBContext.setOBContext(ctx.userId, ctx.roleId, ctx.clientId, ctx.orgId);
    OBContext.setAdminMode(true);
    return previous;
  }

  private static void restoreTenantContext(OBContext previous) {
    OBContext.restorePreviousMode();
    OBContext.setOBContext(previous);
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

  private static boolean isInvalidWebhookSecret(HttpServletRequest request) {
    return !secretMatches(webhookSecret, request.getHeader(HEADER_INTERNAL_SECRET));
  }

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

  private void handleSetTicket(HttpServletRequest request, HttpServletResponse response)
      throws IOException {
    if (isInvalidWebhookSecret(request)) {
      writeError(response, HttpServletResponse.SC_UNAUTHORIZED, MSG_INVALID_SECRET);
      return;
    }
    JSONObject body = parseBody(request, response);
    if (body == null) return;
    String convId      = body.optString(FIELD_CONVERSATION_ID, "");
    String jiraKey     = body.optString(FIELD_JIRA_TICKET_KEY, "");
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
      writeError(response, HttpServletResponse.SC_BAD_REQUEST, "conversationId and jiraTicketKey required");
      return;
    }
    try {
      OBContext.setAdminMode(true);
      try {
        SupportConversation conv = OBDal.getInstance().get(SupportConversation.class, convId);
        if (conv == null) {
          writeError(response, HttpServletResponse.SC_NOT_FOUND, MSG_CONVERSATION_NOT_FOUND);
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
          writeJson(response, HttpServletResponse.SC_OK,
              new JSONObject().put(FIELD_STATUS, "ignored_already_linked").put("existingKey", existingKey));
          return;
        }
        conv.setJiraTicketKey(jiraKey);
        if (!reporterAccountId.isEmpty()) {
          conv.setJiraReporterAccountId(reporterAccountId);
        }
        OBDal.getInstance().save(conv);
        log.info("Linked conversation {} to Jira ticket {}", convId, jiraKey);
        writeJson(response, HttpServletResponse.SC_OK, new JSONObject().put(FIELD_STATUS, "ok"));
      } finally {
        OBContext.restorePreviousMode();
      }
    } catch (Exception e) {
      log.error("Error in set-ticket", e);
      writeError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, MSG_INTERNAL_ERROR);
    }
  }

  private void handleSetHumanTakeover(HttpServletRequest request, HttpServletResponse response)
      throws IOException {
    if (isInvalidWebhookSecret(request)) {
      writeError(response, HttpServletResponse.SC_UNAUTHORIZED, MSG_INVALID_SECRET);
      return;
    }
    JSONObject body = parseBody(request, response);
    if (body == null) return;
    String convId = body.optString(FIELD_CONVERSATION_ID, "");
    if (convId.isEmpty()) {
      writeError(response, HttpServletResponse.SC_BAD_REQUEST, "conversationId required");
      return;
    }
    try {
      OBContext.setAdminMode(true);
      try {
        SupportConversation conv = OBDal.getInstance().get(SupportConversation.class, convId);
        if (conv == null) {
          writeError(response, HttpServletResponse.SC_NOT_FOUND, MSG_CONVERSATION_NOT_FOUND);
          return;
        }
        conv.setHumanTakeover(true);
        OBDal.getInstance().save(conv);
        log.info("Human takeover set for conversation {}", convId);
        writeJson(response, HttpServletResponse.SC_OK, new JSONObject().put(FIELD_STATUS, "ok"));
      } finally {
        OBContext.restorePreviousMode();
      }
    } catch (Exception e) {
      log.error("Error in set-human-takeover", e);
      writeError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, MSG_INTERNAL_ERROR);
    }
  }

  private void handleResetHumanTakeover(HttpServletRequest request, HttpServletResponse response)
      throws IOException {
    if (isInvalidWebhookSecret(request)) {
      writeError(response, HttpServletResponse.SC_UNAUTHORIZED, MSG_INVALID_SECRET);
      return;
    }
    JSONObject body = parseBody(request, response);
    if (body == null) return;
    String convId  = body.optString(FIELD_CONVERSATION_ID, "");
    String jiraKey = body.optString(FIELD_JIRA_TICKET_KEY, "");
    if (convId.isEmpty() && jiraKey.isEmpty()) {
      writeError(response, HttpServletResponse.SC_BAD_REQUEST, "conversationId or jiraTicketKey required");
      return;
    }
    try {
      OBContext.setAdminMode(true);
      try {
        List<SupportConversation> matches;
        if (!convId.isEmpty()) {
          SupportConversation conv = OBDal.getInstance().get(SupportConversation.class, convId);
          matches = conv == null ? List.of() : List.of(conv);
        } else {
          // System/webhook call with no per-request tenant to scope to — must see every client's
          // conversations to resolve the Jira ticket key.
          OBCriteria<SupportConversation> crit = OBDal.getInstance().createCriteria(SupportConversation.class);
          crit.setFilterOnReadableClients(false);
          crit.setFilterOnReadableOrganization(false);
          crit.add(Restrictions.eq(SupportConversation.PROPERTY_JIRATICKETKEY, jiraKey));
          matches = crit.list();
        }
        if (matches.isEmpty()) {
          writeError(response, HttpServletResponse.SC_NOT_FOUND, MSG_CONVERSATION_NOT_FOUND);
          return;
        }
        for (SupportConversation conv : matches) {
          conv.setHumanTakeover(false);
          OBDal.getInstance().save(conv);
        }
        log.info("Human takeover reset for conversation '{}' / jira '{}'", convId, jiraKey);
        writeJson(response, HttpServletResponse.SC_OK, new JSONObject().put(FIELD_STATUS, "ok"));
      } finally {
        OBContext.restorePreviousMode();
      }
    } catch (Exception e) {
      log.error("Error in reset-human-takeover", e);
      writeError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, MSG_INTERNAL_ERROR);
    }
  }

  // --- DB helpers ---

  private static boolean belongsToUser(SupportConversation conv, String userId) {
    return conv != null && conv.getUser() != null && userId.equals(conv.getUser().getId());
  }

  private static void saveMessage(SupportConversation conv, String sender, String senderName,
      String text, Date timestamp, User createdBy) {
    saveMessage(conv, sender, senderName, text, timestamp, createdBy, null);
  }

  /** Same as the 5-arg {@link #saveMessage} but also persists the sender's own outgoing
   * attachments (request wire format {@code [{name, mimeType, data}]}) as the {@code [{filename,
   * mimeType}]} shape the frontend's {@code AttachmentItem} already renders for Jira-sourced
   * attachments — no {@code id}, since there is no fetchable Jira attachment id for the user's
   * own just-sent message. Mirrors {@link SupportJiraWebhookHandler#insertJiraMessage}'s
   * null-vs-empty convention: the column is left {@code null} (never an empty-array string) when
   * {@code attachments} is null/empty/all-malformed. */
  private static void saveMessage(SupportConversation conv, String sender, String senderName,
      String text, Date timestamp, User createdBy, JSONArray attachments) {
    SupportMessage msg = OBProvider.getInstance().get(SupportMessage.class);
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
    OBDal.getInstance().save(msg);
  }

  /** Package-private: also used by {@link SupportJiraWebhookHandler} when storing an inbound Jira comment. */
  static void updateConvSummary(String convId, String lastMsg, Date ts) {
    SupportConversation conv = OBDal.getInstance().get(SupportConversation.class, convId);
    conv.setLastMessage(lastMsg.length() > 120 ? lastMsg.substring(0, 120) + "…" : lastMsg);
    conv.setLastActivity(ts);
    OBDal.getInstance().save(conv);
  }

  private JSONObject toConvSummaryJson(SupportConversation conv) throws JSONException {
    JSONObject obj = new JSONObject();
    obj.put("id",           conv.getId());
    obj.put(FIELD_SUBJECT,  conv.getSubject());
    obj.put(FIELD_STATUS,   conv.getStatus());
    obj.put("lastActivity", toIso(conv.getLastActivity()));
    obj.put("lastMessage",  conv.getLastMessage() != null ? conv.getLastMessage() : "");
    obj.put(FIELD_UNREAD,   Boolean.TRUE.equals(conv.isUnread()));
    obj.put(FIELD_RATED,    Boolean.TRUE.equals(conv.isRated()));
    // Customers now receive this key via the JSM ticket-notification email, so they may search
    // for a conversation by it — see MensajesTab's search filter in SupportChatWidget.jsx.
    obj.put(FIELD_JIRA_TICKET_KEY, conv.getJiraTicketKey() != null ? conv.getJiraTicketKey() : "");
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

  private JSONArray buildMessageArray(String convId) throws JSONException {
    // The session flush mode is COMMIT (not AUTO), so a criteria query run in the same
    // transaction as an earlier saveMessage() would not see it without an explicit flush first.
    OBDal.getInstance().flush();
    JSONArray arr = new JSONArray();
    OBCriteria<SupportMessage> crit = OBDal.getInstance().createCriteria(SupportMessage.class);
    crit.add(Restrictions.eq(SupportMessage.PROPERTY_CONVERSATION + ".id", convId));
    crit.addOrderBy(SupportMessage.PROPERTY_MESSAGEDATE, true);
    for (SupportMessage msg : crit.list()) {
      JSONObject json = new JSONObject();
      json.put("id",             msg.getId());
      json.put(FIELD_CONVERSATION_ID, convId);
      json.put("sender",         msg.getSender());
      json.put("senderName",     msg.getSenderName());
      json.put("text",           msg.getText());
      json.put("timestamp",      toIso(msg.getMessageDate()));
      json.put(FIELD_ATTACHMENTS, SupportAttachmentHelpers.parseAttachments(msg.getAttachments()));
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
      writeJson(response, HttpServletResponse.SC_OK, result);
    } catch (Exception e) {
      log.error("Error resolving support capabilities", e);
      writeError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, MSG_INTERNAL_ERROR);
    } finally {
      restoreTenantContext(previous);
    }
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

  /** The body is bigger than the route allows. */
  private static final class BodyTooLargeException extends IOException {
    private static final long serialVersionUID = 1L;
  }

  /** The request body as text; throws {@link BodyTooLargeException} past {@code maxChars} (nothing more is read). */
  private static String readBody(HttpServletRequest request, int maxChars) throws IOException {
    if (request.getContentLengthLong() > maxChars) {
      throw new BodyTooLargeException();
    }
    StringBuilder sb = new StringBuilder();
    try (BufferedReader reader = request.getReader()) {
      char[] buf = new char[8192];
      int n;
      while ((n = reader.read(buf)) != -1) {
        if (sb.length() + n > maxChars) {
          throw new BodyTooLargeException();
        }
        sb.append(buf, 0, n);
      }
    }
    return sb.toString();
  }

  /** Parse request body without writing an error response on failure (returns null on parse error or a body past {@link #MAX_BODY_CHARS}). */
  static JSONObject parseBodySilent(HttpServletRequest request) {
    try {
      String s = readBody(request, MAX_BODY_CHARS).trim();
      if (s.isEmpty()) return new JSONObject();
      return BoundedJsonParser.parseObject(s);
    } catch (Exception e) {
      return null;
    }
  }

  private JSONObject parseBody(HttpServletRequest request, HttpServletResponse response)
      throws IOException {
    return parseBody(request, response, MAX_BODY_CHARS);
  }

  /** Same with the limit of the route: {@code 413} when the body is bigger, {@code 400} when it is not JSON. */
  private JSONObject parseBody(HttpServletRequest request, HttpServletResponse response, int maxChars)
      throws IOException {
    String text;
    try {
      text = readBody(request, maxChars);
    } catch (BodyTooLargeException e) {
      writeError(response, HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE, "Request body too large");
      return null;
    }
    try {
      return BoundedJsonParser.parseObject(text);
    } catch (JSONException e) {
      writeError(response, HttpServletResponse.SC_BAD_REQUEST, "Invalid JSON body");
      return null;
    }
  }

  /** Package-private: also used by {@link SupportJiraWebhookHandler} to write raw webhook acks. */
  static void writeRaw(HttpServletResponse response, int status, String json) throws IOException {
    response.setStatus(status);
    response.setContentType(CONTENT_TYPE_JSON);
    response.setCharacterEncoding(CHARSET_UTF8);
    response.getWriter().write(json);
  }

  /** Package-private: also used by {@link SupportJiraWebhookHandler}. */
  static void writeJson(HttpServletResponse response, int status, JSONObject body)
      throws IOException {
    // The session flush mode is COMMIT (not AUTO); flushing here — instead of trusting the
    // end-of-request auto-commit — is what makes pending saves in this response durable.
    OBDal.getInstance().flush();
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
