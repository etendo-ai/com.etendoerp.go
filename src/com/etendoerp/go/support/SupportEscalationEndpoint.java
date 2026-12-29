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
import java.util.Date;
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
import org.openbravo.dal.core.OBContext;

import com.etendoerp.go.common.GoAccountResolver;
import com.etendoerp.go.schemaforge.data.SupportConversation;

/**
 * Copilot native support: escalate to a person.
 *
 * <p>{@code POST /sws/support/conversations/:chatId/escalate} — the Copilot hands the user to a person
 * (Epic ETP-3504, fusion Copilot + ValerIA, phase F2). The core creates the Jira ticket itself and
 * escalates it, so the Copilot needs one call. Only with {@link SupportFeatureFlags#copilotNativeSupport}
 * on (else 404, as if the endpoint did not exist). Body: {@code {reason, kind?: "person" |
 * "system_failure" | "suggestion" | "bug", context?, findings?, attachments?}}. {@code suggestion} and
 * {@code bug} (an idea or a failure the user asks to pass to the team) exist only with
 * {@link SupportFeatureFlags#supportRoadmapTool}; they open a support-type and a bug-type ticket, and, unlike
 * {@code system_failure}, need no error in the context.
 * <ul>
 * <li>{@code chatId}: the Copilot chat's id as the support case id (see
 * {@link SupportConversationsServlet#requestedConversationId}); the case is loaded or created for the
 * user, without calling the ADK.</li>
 * <li>Already escalated (ticket, human takeover, open): {@code 200 {ticket, alreadyEscalated:true}}.</li>
 * <li>{@code system_failure} needs a real error in the context ({@link SupportJiraEscalation#systemFailureAllowed}),
 * else {@code 400 {error:"not_a_system_failure"}}.</li>
 * <li>The ticket cannot be created (Jira off or failing): {@code 503 {error:"ticket_unavailable"}} and
 * NOTHING changes in the case — in particular no human takeover without a ticket.</li>
 * <li>Otherwise the ticket is created (linked to the previous one of a reopened case), the Copilot
 * conversation and an internal note posted, moved to "Work in progress" and assigned; the case keeps
 * the ticket, the reporter and the takeover: {@code 200 {ticket, alreadyEscalated:false}}. Not for
 * {@code suggestion} and {@code bug}: each of those always opens its own new ticket (never the case's),
 * without transition or assignee, and does NOT hand the chat to a person, the agent keeps answering; the case
 * follows the ticket ({@link #linkReportToTicket}: Jira comments and the closure reach the chat) unless it
 * already follows another one. A failure of any step after the creation is only logged.</li>
 * <li>{@code attachments} (optional, {@code [{name, mimeType, data(base64)}]}, the chat's files): uploaded to
 * the ticket last, within the same budget ({@link SupportJiraAttachments}: 10 files of 10 MB, images,
 * PDF, Word, Excel, CSV, text; the rest is skipped and logged, never an error). They are also kept in
 * Etendo as attachments of the case in the internal support panel ({@link SupportAttachmentStore}),
 * whether or not the Jira upload works.</li>
 * </ul>
 * A case that has a ticket but is not under takeover (handed back to the bot) reuses its ticket instead
 * of opening a second one; a closed case is reopened first.
 *
 * <p>With flag {@code support-ticket-followup} the body may carry {@code previousTicket}: the ticket the new one
 * continues. It is honoured only when it is the user's ({@link SupportTicketOwnership}); the new ticket then says
 * "[Seguimiento de …]" and is linked to it, and when that ticket is closed it is not reused and the case moves to the
 * new one.
 */
final class SupportEscalationEndpoint {

  private static final Logger log = LogManager.getLogger(SupportEscalationEndpoint.class);

  /** Longest reason accepted for an escalation; a longer one is cut. */
  static final int MAX_ESCALATION_REASON = 500;
  private static final String FIELD_REASON = "reason";
  private static final String FIELD_KIND = "kind";
  private static final String FIELD_TICKET = "ticket";
  private static final String FIELD_FINDINGS = "findings";
  private static final String FIELD_PREVIOUS_TICKET = "previousTicket";
  private static final String FIELD_ALREADY_ESCALATED = "alreadyEscalated";
  private static final String ERROR_NOT_A_SYSTEM_FAILURE = "not_a_system_failure";
  private static final String ERROR_TICKET_UNAVAILABLE = "ticket_unavailable";
  private static final String ERROR_ESCALATION_IN_PROGRESS = "escalation_in_progress";

  private final SupportConversationStore store;
  private final HttpServletRequest request;
  private final HttpServletResponse response;
  private final SupportConversationsServlet.AuthContext ctx;

  SupportEscalationEndpoint(SupportConversationStore store, HttpServletRequest request,
      HttpServletResponse response, SupportConversationsServlet.AuthContext ctx) {
    this.store = store;
    this.request = request;
    this.response = response;
    this.ctx = ctx;
  }

  /**
   * Handles the escalation of the Copilot chat {@code rawChatId}.
   *
   * @param rawChatId the chat id as it came in the path
   * @throws IOException if an error response cannot be written
   */
  void handle(String rawChatId) throws IOException {
    OBContext previous = store.enterTenantAdminMode(ctx.userId, ctx.roleId, ctx.clientId, ctx.orgId);
    try {
      String accountEmail = GoAccountResolver.currentAccountEmail();
      if (!SupportFeatureFlags.copilotNativeSupport(accountEmail, ctx.clientId)) {
        SupportConversationsServlet.writeError(response, HttpServletResponse.SC_NOT_FOUND,
            SupportConversationsServlet.MSG_UNKNOWN_ENDPOINT + "/conversations/escalate");
        return;
      }
      String chatId = SupportConversationsServlet.requestedConversationId(rawChatId);
      if (chatId == null) {
        SupportConversationsServlet.writeError(response, HttpServletResponse.SC_BAD_REQUEST,
            "chatId must be the Copilot chat id (32 hex characters)");
        return;
      }
      JSONObject body = SupportRequestBody.parse(request, response,
          SupportConversationsServlet.MAX_BODY_CHARS_WITH_FILES);
      if (body == null) return;
      String reason = SupportAppContext.cleanStr(body.opt(FIELD_REASON), MAX_ESCALATION_REASON);
      if (reason == null) {
        SupportConversationsServlet.writeError(response, HttpServletResponse.SC_BAD_REQUEST,
            "Missing required field: reason");
        return;
      }
      String kind = body.optString(FIELD_KIND, SupportJiraEscalation.KIND_PERSON).trim();
      // "suggestion" and "bug" (an idea or a failure the user asks to pass to the team) exist only with the
      // roadmap-tool flag; without it they are as unknown as any other kind.
      boolean userReports = SupportFeatureFlags.supportRoadmapTool(accountEmail, ctx.clientId);
      if (!isValidKind(kind, userReports)) {
        SupportConversationsServlet.writeError(response, HttpServletResponse.SC_BAD_REQUEST,
            userReports ? "Field kind must be \"person\", \"system_failure\", \"suggestion\" or \"bug\""
                : "Field kind must be \"person\" or \"system_failure\"");
        return;
      }

      // One escalation per chat at a time: two parallel requests for the same chat would both see "no
      // ticket" and open two tickets (or collide on the case's primary key). The second one waits, then
      // finds the first one's committed ticket and answers alreadyEscalated.
      ReentrantLock lock = SupportConversationsServlet.escalationLock(chatId);
      if (!tryAcquire(lock)) {
        SupportConversationsServlet.writeJson(store, response, HttpServletResponse.SC_CONFLICT,
            new JSONObject().put(SupportConversationsServlet.FIELD_ERROR, ERROR_ESCALATION_IN_PROGRESS));
        return;
      }
      try {
        String previousTicket = SupportFeatureFlags.supportTicketFollowup(accountEmail, ctx.clientId)
            ? body.optString(FIELD_PREVIOUS_TICKET, "").trim() : "";
        escalateLocked(chatId, body, reason, kind,
            SupportFeatureFlags.supportJiraCreateVerify(accountEmail, ctx.clientId), previousTicket);
      } finally {
        lock.unlock();
      }
    } catch (Exception e) {
      log.error("Error escalating conversation {}", rawChatId, e);
      SupportConversationsServlet.writeError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
          SupportConversationsServlet.MSG_INTERNAL_ERROR);
    } finally {
      store.restoreTenantContext(previous);
    }
  }

  private static boolean isValidKind(String kind, boolean userReports) {
    return SupportJiraEscalation.KIND_PERSON.equals(kind)
        || SupportJiraEscalation.KIND_SYSTEM_FAILURE.equals(kind)
        || (userReports && (SupportJiraEscalation.KIND_SUGGESTION.equals(kind)
            || SupportJiraEscalation.KIND_BUG.equals(kind)));
  }

  /** Waits up to {@link SupportConversationsServlet#escalationLockWaitMs} for the lock; false if it was not got. */
  static boolean tryAcquire(ReentrantLock lock) {
    try {
      return lock.tryLock(SupportConversationsServlet.escalationLockWaitMs, TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  /**
   * Flag support-jira-create-verify: the escalation is accepted at once, the ticket is made in the background and the
   * chat is told its key when it exists; 503 when Jira is not configured.
   */
  private void acceptInBackground(String chatId, String reason, String kind, SupportJiraEscalation.Request req,
      List<SupportJiraAttachments.FileToUpload> files) throws Exception {
    if (!SupportJiraEscalation.isConfigured()) {
      SupportConversationsServlet.writeJson(store, response, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
          new JSONObject().put(SupportConversationsServlet.FIELD_ERROR, ERROR_TICKET_UNAVAILABLE));
      return;
    }
    SupportEscalationJob job = new SupportEscalationJob(store, ctx, chatId, reason, kind, req, files);
    job.start();
    log.info("Support case {} escalation ({}) accepted, request {}", chatId, kind, job.requestId);
    SupportConversationsServlet.writeJson(store, response, HttpServletResponse.SC_ACCEPTED,
        pendingResult(job.requestId));
  }

  /** The escalation proper, with the chat's lock held. */
  private void escalateLocked(String chatId, JSONObject body, String reason, String kind, boolean createVerify,
      String previousTicket) throws Exception {
    SupportConversation conv = store.findConversation(chatId);
    if (conv != null && !SupportConversationsServlet.belongsToUser(conv, ctx.userId)) {
      SupportConversationsServlet.writeError(response, HttpServletResponse.SC_NOT_FOUND,
          SupportConversationsServlet.MSG_CONVERSATION_NOT_FOUND);
      return;
    }
    // The files the user attached in the chat (F4): validated here, uploaded to the ticket by the escalation.
    List<SupportJiraAttachments.FileToUpload> files = SupportJiraAttachments.select(
        body.optJSONArray(SupportConversationsServlet.FIELD_ATTACHMENTS));
    SupportJiraTickets.Ticket previous = ownTicket(previousTicket);
    String closedKey = closedKeyOf(previous);
    // A case still on the ticket that is being followed up after its closure has nobody on it any more.
    if (isEscalatedToPerson(conv) && !conv.getJiraTicketKey().equals(closedKey) && !isReportBesideThePerson(kind)) {
      replyAlreadyEscalated(conv, files);
      return;
    }

    // Flag support-jira-create-verify: the same escalation of this chat a few minutes ago is not started twice.
    String rememberedId = createVerify ? SupportEscalationJob.rememberedRequest(chatId, kind, reason) : null;
    if (rememberedId != null) {
      log.info("Support case {}: {} repeated, request {} answered again instead of starting another", chatId, kind,
          rememberedId);
      SupportConversationsServlet.writeJson(store, response, HttpServletResponse.SC_ACCEPTED,
          pendingResult(rememberedId));
      return;
    }

    JSONObject appContext = buildAppContext(body);
    if (SupportJiraEscalation.KIND_SYSTEM_FAILURE.equals(kind)
        && !SupportJiraEscalation.systemFailureAllowed(appContext)) {
      SupportConversationsServlet.writeJson(store, response, HttpServletResponse.SC_BAD_REQUEST,
          new JSONObject().put(SupportConversationsServlet.FIELD_ERROR, ERROR_NOT_A_SYSTEM_FAILURE));
      return;
    }
    String userEmail = SupportIntegrationClient.getUserEmail(store, ctx.userId);
    if (userEmail == null || userEmail.isEmpty()) {
      // ValerIA refuses these too: a ticket without the customer as reporter reaches nobody.
      log.warn("Escalation of {} refused: user {} has no email (set one in the user record)", chatId, ctx.userId);
      SupportConversationsServlet.writeError(response, HttpServletResponse.SC_BAD_REQUEST,
          "The user has no email to open a ticket with");
      return;
    }

    SupportJiraEscalation.Request req = buildEscalationRequest(conv, chatId, ctx, reason, kind, userEmail,
        appContext, closedKey);
    if (previous != null) {
      req.previousKey = previous.key;
    }
    req.attachments = files;
    req.createVerify = createVerify;
    if (createVerify) {
      acceptInBackground(chatId, reason, kind, req, files);
      return;
    }
    // Right after the ticket exists, before comments, transition, assignment and files: the case holds
    // the key and it is COMMITTED. Jira's webhooks about our own comments arrive within moments and look
    // the case up by key; until then they would find nothing and be dropped.
    final SupportConversation[] caseHolder = { conv };
    final boolean[] linkedEarly = { false };
    final boolean handOver = !SupportJiraEscalation.isUserReport(kind);
    // A hand-off links the case AND puts it under takeover; a report's ticket is linked without the takeover
    // (the agent keeps the chat), so Jira's comments and its closure reach the chat all the same.
    req.onTicketCreated = key -> {
      releaseClosedTicket(caseHolder[0], req.closedKey);
      caseHolder[0] = linkTicket(caseHolder[0], chatId, reason, key, null, new Date(), handOver);
      linkedEarly[0] = true;
      store.commitAndStart();
    };
    SupportJiraEscalation.Result result = SupportJiraEscalation.escalate(req);
    if (result == null) {
      SupportConversationsServlet.writeJson(store, response, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
          new JSONObject().put(SupportConversationsServlet.FIELD_ERROR, ERROR_TICKET_UNAVAILABLE));
      return;
    }

    caseHolder[0] = completeLink(caseHolder[0], linkedEarly[0], result, chatId, reason, handOver);
    // Committed before the lock is released: a second escalation of this chat must see it escalated.
    store.commitAndStart();
    // After the ticket work, so the Jira time budget is untouched; whatever Jira did with the files,
    // Etendo keeps them (the case is committed above, so a storage problem cannot undo the escalation).
    if (storeFilesInEtendo(caseHolder[0], ctx, files) > 0) {
      store.commitAndStart();
    }
    log.info("Support case {} escalated ({}): ticket {}", chatId, kind, result.ticketKey);
    SupportConversationsServlet.writeJson(store, response, HttpServletResponse.SC_OK,
        escalationResult(result.ticketKey, false));
  }

  /** The key of the ticket being followed up when it is already closed; null otherwise. */
  private static String closedKeyOf(SupportJiraTickets.Ticket previous) {
    return previous != null && previous.closed() ? previous.key : null;
  }

  /**
   * The ticket {@code key} when it is the user's; null otherwise, and also when Jira cannot say (the escalation goes
   * on without the follow-up link).
   */
  private SupportJiraTickets.Ticket ownTicket(String key) {
    if (key.isEmpty()) {
      return null;
    }
    try {
      SupportJiraTickets.Ticket ticket = SupportTicketOwnership.load(store, ctx).find(key);
      if (ticket == null) {
        log.warn("Escalation: previousTicket ignored, not a ticket of the user");
      }
      return ticket;
    } catch (SupportJiraTickets.Unavailable e) {
      log.warn("Escalation: previousTicket ignored, it cannot be checked: {}", e.getMessage());
      return null;
    }
  }

  /**
   * Lets the case go of the closed ticket the new one replaces (keeping it as the previous one), so the new ticket can
   * be linked. Does nothing when the case follows another ticket. Saves nothing: the link that follows does.
   */
  static void releaseClosedTicket(SupportConversation conv, String closedKey) {
    if (conv != null && closedKey != null && closedKey.equals(conv.getJiraTicketKey())) {
      conv.setPreviousJiraTicketKey(closedKey);
      conv.setJiraTicketKey(null);
      conv.setHumanTakeover(false);
    }
  }

  /** Nothing to escalate, but files that arrive now still belong in Etendo (first: it does not
   * depend on Jira) and on the ticket (both fail-soft). */
  private void replyAlreadyEscalated(SupportConversation conv,
      List<SupportJiraAttachments.FileToUpload> files) throws IOException, JSONException {
    if (storeFilesInEtendo(conv, ctx, files) > 0) {
      store.commitAndStart();
    }
    SupportJiraEscalation.uploadToTicket(conv.getJiraTicketKey(), files);
    SupportConversationsServlet.writeJson(store, response, HttpServletResponse.SC_OK,
        escalationResult(conv.getJiraTicketKey(), true));
  }

  /** The app context sent by the front, plus the findings, validated together with the account's facts. */
  JSONObject buildAppContext(JSONObject body) throws JSONException {
    String environment = SupportIntegrationClient.resolveEnvironment(request.getServerName());
    JSONObject frontContext = body.optJSONObject(SupportAppContext.FIELD_CONTEXT);
    JSONObject merged = frontContext == null ? new JSONObject() : new JSONObject(frontContext.toString());
    JSONArray findings = body.optJSONArray(FIELD_FINDINGS);
    if (findings != null) {
      merged.put(FIELD_FINDINGS, findings);
    }
    return SupportAppContext.sanitizeWithAccount(merged,
        SupportAppContext.resolveAccount(ctx.clientId, ctx.roleId, environment,
            body.optString(SupportConversationsServlet.FIELD_LOCALE, null)));
  }

  /**
   * Links the case to the ticket unless the early link (on creation) already did; commits nothing.
   *
   * @param handOver true for a hand-off to a person, false for an idea or a failure report
   */
  SupportConversation completeLink(SupportConversation current, boolean linkedEarly,
      SupportJiraEscalation.Result result, String chatId, String reason, boolean handOver) {
    if (linkedEarly) {
      // Already linked and committed; only what the escalation learned afterwards is left. A report's ticket
      // may have been left unlinked (the case already follows another ticket): then it is not this one's.
      boolean ours = handOver || result.ticketKey.equals(current.getJiraTicketKey());
      if (result.reporterAccountId != null && ours) {
        current.setJiraReporterAccountId(result.reporterAccountId);
        store.saveConversation(current);
      }
      return current;
    }
    // An existing ticket was reused: this is the only link.
    return linkTicket(current, chatId, reason, result.ticketKey, result.reporterAccountId, new Date(), handOver);
  }

  SupportConversation linkTicket(SupportConversation existing, String chatId, String reason,
      String ticketKey, String reporterAccountId, Date now, boolean handOver) {
    return handOver ? linkCaseToTicket(existing, chatId, reason, ticketKey, reporterAccountId, now)
        : linkReportToTicket(existing, chatId, reason, ticketKey, reporterAccountId, now);
  }

  /**
   * Keeps the files the user attached in Etendo, as standard attachments of the case's record in the
   * internal support panel ({@link SupportAttachmentStore}). Only called with the native support flag
   * on. Never throws; the caller commits.
   *
   * @param conv the case
   * @param ctx the authenticated identity (its organization is the fallback)
   * @param files the files to keep
   * @return how many files were stored
   */
  static int storeFilesInEtendo(SupportConversation conv, SupportConversationsServlet.AuthContext ctx,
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
   * Links the case to its ticket and puts it under human takeover (creating the case when the chat has none,
   * reopening it when closed), and saves it. Safe to run twice. Only for the hand-off kinds: the ticket of an
   * idea or a failure report ({@link SupportJiraEscalation#isUserReport}) goes through {@link #linkReportToTicket}.
   *
   * @return the case (the new one when it had to be created)
   */
  SupportConversation linkCaseToTicket(SupportConversation existing, String chatId,
      String reason, String ticketKey, String reporterAccountId, Date now) {
    SupportConversation conv = existing;
    if (conv == null) {
      conv = newEscalationConversation(chatId, reason, now);
    } else if (SupportConversationsServlet.STATUS_CLOSED.equals(conv.getStatus())) {
      SupportConversationSupport.applyReopenState(conv, now, true);
    }
    conv.setJiraTicketKey(ticketKey);
    if (reporterAccountId != null) {
      conv.setJiraReporterAccountId(reporterAccountId);
    }
    conv.setHumanTakeover(true);
    conv.setLastMessage(reason.length() > 120 ? reason.substring(0, 120) + "…" : reason);
    conv.setLastActivity(now);
    store.saveConversation(conv);
    return conv;
  }

  /**
   * Links the case to the ticket of an idea or a failure report ({@link SupportJiraEscalation#isUserReport}), so the
   * Jira webhooks (a support person's comments, the closure) find the chat and the views show the ticket. Unlike
   * {@link #linkCaseToTicket} it does NOT put the case under human takeover: the agent keeps answering the chat
   * (with flag {@code support-human-turns}, until a support person replies on the ticket).
   * The case holds one ticket key only, so a case that already follows another ticket (a hand-off, an earlier
   * report) keeps it and this ticket stays unlinked (logged). Safe to run twice. Saves, commits nothing.
   *
   * @return the case (the new one when the chat had none)
   */
  SupportConversation linkReportToTicket(SupportConversation existing, String chatId, String reason,
      String ticketKey, String reporterAccountId, Date now) {
    SupportConversation conv = existing;
    if (conv == null) {
      conv = newEscalationConversation(chatId, reason, now);
      conv.setHumanTakeover(false);
    } else {
      String current = conv.getJiraTicketKey();
      if (current != null && !current.isEmpty()) {
        if (!current.equals(ticketKey)) {
          log.warn("Support case {}: ticket {} of a report NOT linked, the case already follows {}: its Jira "
              + "comments will not reach the chat", chatId, ticketKey, current);
        }
        return conv;
      }
      if (SupportConversationsServlet.STATUS_CLOSED.equals(conv.getStatus())) {
        SupportConversationSupport.applyReopenState(conv, now, true);
      }
    }
    conv.setJiraTicketKey(ticketKey);
    if (reporterAccountId != null) {
      conv.setJiraReporterAccountId(reporterAccountId);
    }
    conv.setLastActivity(now);
    store.saveConversation(conv);
    return conv;
  }

  private static boolean isEscalatedToPerson(SupportConversation conv) {
    return conv != null && conv.getJiraTicketKey() != null && !conv.getJiraTicketKey().isEmpty()
        && Boolean.TRUE.equals(conv.isHumanTakeover())
        && SupportConversationsServlet.STATUS_OPEN.equals(conv.getStatus());
  }

  /**
   * Flag {@code support-human-turns}: a person's reply puts a chat under takeover while the assistant still answers
   * other questions in it, so a suggestion or a failure report from it gets its own ticket instead of answering
   * "already escalated".
   */
  private boolean isReportBesideThePerson(String kind) {
    return SupportJiraEscalation.isUserReport(kind)
        && SupportFeatureFlags.supportHumanTurns(GoAccountResolver.currentAccountEmail(), ctx.clientId);
  }

  /** {@code 202}: accepted, the ticket is being made (flag support-jira-create-verify). */
  private static JSONObject pendingResult(String requestId) throws JSONException {
    return new JSONObject().put("status", "pending").put("requestId", requestId);
  }

  private static JSONObject escalationResult(String ticket, boolean already) throws JSONException {
    return new JSONObject().put(FIELD_TICKET, ticket).put(FIELD_ALREADY_ESCALATED, already);
  }

  /** What to ask Jira for: reuse the case's open ticket, or create one (linked to the previous, if any). */
  private static SupportJiraEscalation.Request buildEscalationRequest(SupportConversation conv, String chatId,
      SupportConversationsServlet.AuthContext ctx, String reason, String kind, String userEmail,
      JSONObject appContext, String closedKey) throws JSONException {
    SupportJiraEscalation.Request req = new SupportJiraEscalation.Request();
    req.reporterEmail = userEmail;
    req.reason = reason;
    req.kind = kind;
    req.closedKey = closedKey;
    JSONArray findings = appContext.optJSONArray(FIELD_FINDINGS);
    for (int i = 0; findings != null && i < findings.length(); i++) {
      req.findings.add(findings.optString(i));
    }
    // An idea or a failure report always gets its own, new ticket: the case's ticket belongs to the person
    // hand-off and is never reused (or linked to) by a report.
    String key = conv == null || SupportJiraEscalation.isUserReport(kind) ? null : conv.getJiraTicketKey();
    boolean hasKey = key != null && !key.isEmpty() && !key.equals(closedKey);
    boolean closed = conv != null && SupportConversationsServlet.STATUS_CLOSED.equals(conv.getStatus());
    if (hasKey && !closed) {
      req.existingKey = key;
    } else if (hasKey) {
      req.previousKey = key;
    } else if (conv != null && !SupportJiraEscalation.isUserReport(kind)
        && conv.getPreviousJiraTicketKey() != null && !conv.getPreviousJiraTicketKey().isEmpty()) {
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

  /** A case for the chat that is not handed to a person: no ticket key, no takeover (it only holds the system's messages). */
  SupportConversation newReportConversation(String chatId, String reason, Date now) {
    SupportConversation conv = newEscalationConversation(chatId, reason, now);
    conv.setHumanTakeover(false);
    // Saved now: the message that follows refers to it.
    store.saveConversation(conv);
    return conv;
  }

  /** The support case of a Copilot chat, created like a new conversation is, without the ADK. */
  private SupportConversation newEscalationConversation(String chatId, String reason, Date now) {
    SupportConversation conv = store.newConversation();
    conv.setNewOBObject(true);
    conv.setId(chatId);
    conv.setClient(store.findClient(ctx.clientId));
    conv.setOrganization(store.findOrganization(ctx.orgId));
    conv.setUser(store.findUser(ctx.userId));
    conv.setSubject(reason.length() > 60 ? reason.substring(0, 60) + "…" : reason);
    conv.setStatus(SupportConversationsServlet.STATUS_OPEN);
    conv.setLastActivity(now);
    return conv;
  }
}
