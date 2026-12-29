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
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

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
 * Copilot native support: follow up on the user's own support tickets (flag {@code support-ticket-followup}, which
 * needs the native support and {@code support-roadmap-tool}; off, both routes answer 404 as if they did not exist).
 *
 * <ul>
 * <li>{@code GET /sws/support/tickets[?chatId=]}: {@code 200 {tickets:[{key, summary, state, created, updated,
 * thisChat?}]}}, at most {@link #MAX_TICKETS}: the ones of the chat {@code chatId} first, then the most recently
 * updated.</li>
 * <li>{@code GET /sws/support/tickets?key=EGS-1[&chatId=]}: {@code 200 {ticket:{..., repliesAvailable,
 * replies:[{date, text}]}}} with the last public replies of the support team; {@code repliesAvailable:false} means they
 * could not be told apart from our own comments, not that there are none.</li>
 * <li>{@code POST /sws/support/tickets/{key}/comments} {@code {chatId, text, findings?, context?, locale?,
 * attachments?}}: a PUBLIC comment with what the user adds, an internal note with the app context and the files.
 * {@code 200 {ok:true, key, attachments}} only when Jira accepted the public comment; {@code 200 {ok:true, key,
 * duplicate:true}} for the same addition of the same chat within {@link #REPEAT_WINDOW_MS};
 * {@code 409 {error:"ticket_closed"}}. A ticket no conversation follows is linked to a chat that has none, without
 * human takeover.</li>
 * </ul>
 *
 * <p>Every ticket goes through {@link SupportTicketOwnership}: one that does not exist and one that is not the user's
 * both answer {@code 404 {error:"ticket_not_found"}}. Any Jira problem is {@code 503 {error:"ticket_unavailable"}},
 * never "not found". Auth: the user's credential (authenticated by the servlet), the AI BFF's shared secret
 * ({@link SupportBffAuth}) and a per-user rate limit of their own, {@link #RATE_LIMIT} calls per
 * {@link SupportDiagnostics#RATE_WINDOW}, apart from the budget the lookup tools share.
 */
final class SupportTicketsEndpoint {

  private static final Logger log = LogManager.getLogger(SupportTicketsEndpoint.class);

  static final int MAX_TICKETS = 10;
  /** Calls of both ticket routes one user may make per {@link SupportDiagnostics#RATE_WINDOW}. */
  static final int RATE_LIMIT = 20;
  private static final Map<String, SupportDiagnostics.Calls> CALLS = new ConcurrentHashMap<>();
  static final int MAX_ADDITION_CHARS = 4_000;
  /** How long an addition is remembered, so that a repeat of it is not posted twice. */
  static final long REPEAT_WINDOW_MS = 5 * 60_000L;
  private static final int MAX_REMEMBERED = 500;

  private static final String ROUTE = "/tickets";
  private static final String ERROR_NOT_FOUND = "ticket_not_found";
  private static final String ERROR_UNAVAILABLE = "ticket_unavailable";
  private static final String ERROR_CLOSED = "ticket_closed";
  private static final String ERROR_BUSY = "escalation_in_progress";
  private static final String FIELD_KEY = "key";
  private static final String FIELD_CHAT_ID = "chatId";
  private static final String FIELD_TEXT = "text";

  /** Time source of the repeat window; swappable so tests can move time. */
  static LongSupplier clock = System::currentTimeMillis;

  /** What was added lately: {@code chat|key|text} to when it expires and which files went with it. */
  private static final Map<String, Added> ADDED = new LinkedHashMap<>();

  private static final class Added {
    final long expires;
    final Set<String> files = new HashSet<>();

    Added(long expires) {
      this.expires = expires;
    }
  }

  private final SupportConversationStore store;
  private final HttpServletRequest request;
  private final HttpServletResponse response;
  private final SupportConversationsServlet.AuthContext ctx;

  private SupportTicketsEndpoint(SupportConversationStore store, HttpServletRequest request,
      HttpServletResponse response, SupportConversationsServlet.AuthContext ctx) {
    this.store = store;
    this.request = request;
    this.response = response;
    this.ctx = ctx;
  }

  /** {@code GET /tickets}: the user's recent tickets, or one of them with {@code ?key=}. */
  static void handleList(SupportConversationStore store, HttpServletRequest request, HttpServletResponse response,
      SupportConversationsServlet.AuthContext ctx) throws IOException {
    new SupportTicketsEndpoint(store, request, response, ctx).run(ROUTE, SupportTicketsEndpoint::read);
  }

  /** {@code POST /tickets/{key}/comments}: adds what the user says to one of their open tickets. */
  static void handleComment(SupportConversationStore store, HttpServletRequest request, HttpServletResponse response,
      SupportConversationsServlet.AuthContext ctx, String rawKey) throws IOException {
    new SupportTicketsEndpoint(store, request, response, ctx).run(ROUTE + "/comments",
        endpoint -> endpoint.comment(rawKey));
  }

  private interface Action {
    void run(SupportTicketsEndpoint endpoint) throws IOException, JSONException, SupportJiraTickets.Unavailable;
  }

  /** The gates of both routes (flag, BFF secret, rate limit) around the action, inside the tenant context. */
  private void run(String route, Action action) throws IOException {
    OBContext previous = store.enterTenantAdminMode(ctx.userId, ctx.roleId, ctx.clientId, ctx.orgId);
    try {
      String accountEmail = GoAccountResolver.currentAccountEmail();
      if (!SupportFeatureFlags.supportTicketFollowup(accountEmail, ctx.clientId)) {
        SupportConversationsServlet.writeError(response, HttpServletResponse.SC_NOT_FOUND,
            SupportConversationsServlet.MSG_UNKNOWN_ENDPOINT + route);
        return;
      }
      if (!SupportBffAuth.allow(request, response, SupportDiagnostics.configSource.get(), route)) {
        return;
      }
      if (!SupportDiagnostics.allowCall(CALLS, RATE_LIMIT, ctx.userId)) {
        response.setHeader("Retry-After", String.valueOf(SupportDiagnostics.RATE_WINDOW.getSeconds()));
        SupportConversationsServlet.writeError(response, 429, "Too many requests");
        return;
      }
      action.run(this);
    } catch (SupportJiraTickets.Unavailable e) {
      log.warn("Support tickets: Jira unavailable: {}", e.getMessage());
      writeError(HttpServletResponse.SC_SERVICE_UNAVAILABLE, ERROR_UNAVAILABLE);
    } catch (Exception e) {
      log.error("Error on support {}", route, e);
      SupportConversationsServlet.writeError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
          SupportConversationsServlet.MSG_INTERNAL_ERROR);
    } finally {
      store.restoreTenantContext(previous);
    }
  }

  private void writeError(int status, String error) throws IOException {
    try {
      SupportConversationsServlet.writeJson(store, response, status,
          new JSONObject().put(SupportConversationsServlet.FIELD_ERROR, error));
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  private void write(JSONObject body) throws IOException {
    SupportConversationsServlet.writeJson(store, response, HttpServletResponse.SC_OK, body);
  }

  // --- reading ---

  private void read() throws IOException, JSONException, SupportJiraTickets.Unavailable {
    String key = request.getParameter(FIELD_KEY);
    if (key != null && !SupportJiraTickets.isValidKey(key)) {
      writeError(HttpServletResponse.SC_NOT_FOUND, ERROR_NOT_FOUND);
      return;
    }
    String chatId = SupportConversationsServlet.requestedConversationId(request.getParameter(FIELD_CHAT_ID));
    SupportTicketOwnership ownership = SupportTicketOwnership.load(store, ctx);
    Set<String> chatKeys = ownership.keysOfChat(chatId);
    if (key == null) {
      JSONArray tickets = new JSONArray();
      for (SupportJiraTickets.Ticket ticket : recent(ownership, chatKeys)) {
        tickets.put(toJson(ticket, chatKeys));
      }
      write(new JSONObject().put("tickets", tickets));
      return;
    }
    SupportJiraTickets.Ticket ticket = ownership.find(key);
    if (ticket == null) {
      writeError(HttpServletResponse.SC_NOT_FOUND, ERROR_NOT_FOUND);
      return;
    }
    JSONObject json = toJson(ticket, chatKeys);
    String integration = SupportJiraTickets.myAccountId();
    json.put("repliesAvailable", integration != null);
    JSONArray replies = new JSONArray();
    if (integration != null) {
      for (SupportJiraTickets.TeamReply reply : SupportJiraTickets.teamReplies(ticket, integration)) {
        replies.put(new JSONObject().put("date", reply.date).put(FIELD_TEXT, reply.text));
      }
    }
    write(new JSONObject().put("ticket", json.put("replies", replies)));
  }

  private static JSONObject toJson(SupportJiraTickets.Ticket ticket, Set<String> chatKeys) throws JSONException {
    JSONObject json = new JSONObject()
        .put(FIELD_KEY, ticket.key)
        .put("summary", SupportJiraTickets.clean(ticket.summary, SupportJiraTickets.MAX_SUMMARY_CHARS, ticket.key))
        .put("state", ticket.state())
        .put("created", ticket.created)
        .put("updated", ticket.updated);
    if (chatKeys.contains(ticket.key)) {
      json.put("thisChat", true);
    }
    return json;
  }

  /** The user's tickets, those of this chat first and then the most recently updated, each checked for ownership. */
  private static List<SupportJiraTickets.Ticket> recent(SupportTicketOwnership ownership, Set<String> chatKeys)
      throws SupportJiraTickets.Unavailable {
    Map<String, SupportJiraTickets.Ticket> found = new LinkedHashMap<>();
    Set<String> keys = new LinkedHashSet<>(chatKeys);
    keys.addAll(ownership.caseKeys());
    if (!keys.isEmpty()) {
      List<String> wanted = new ArrayList<>(keys)
          .subList(0, Math.min(keys.size(), SupportJiraTickets.MAX_SEARCH_RESULTS));
      for (SupportJiraTickets.Ticket ticket : byKeys(wanted)) {
        found.put(ticket.key, ticket);
      }
    }
    if (!ownership.reporterIds().isEmpty()) {
      List<SupportJiraTickets.Ticket> reported = SupportJiraTickets.search("project = EGS AND reporter in ("
          + quoted(ownership.reporterIds()) + ") ORDER BY updated DESC")
          .orElseThrow(() -> new SupportJiraTickets.Unavailable("Jira refused the reporter search"));
      for (SupportJiraTickets.Ticket ticket : reported) {
        found.put(ticket.key, ticket);
      }
    }
    Comparator<SupportJiraTickets.Ticket> thisChatFirst = Comparator.comparing(t -> !chatKeys.contains(t.key));
    Comparator<SupportJiraTickets.Ticket> newestFirst = Comparator.comparing((SupportJiraTickets.Ticket t) -> t.updated)
        .reversed();
    List<SupportJiraTickets.Ticket> mine = new ArrayList<>();
    for (SupportJiraTickets.Ticket ticket : found.values()) {
      if (ownership.owns(ticket)) {
        mine.add(ticket);
      }
    }
    mine.sort(thisChatFirst.thenComparing(newestFirst));
    return mine.subList(0, Math.min(mine.size(), MAX_TICKETS));
  }

  /** One search for all the keys; when Jira refuses it (one of them was deleted), one read per key. */
  private static List<SupportJiraTickets.Ticket> byKeys(List<String> keys) throws SupportJiraTickets.Unavailable {
    Optional<List<SupportJiraTickets.Ticket>> tickets = SupportJiraTickets.search("key in (" + quoted(keys) + ")");
    if (tickets.isPresent()) {
      return tickets.get();
    }
    List<SupportJiraTickets.Ticket> one = new ArrayList<>();
    for (String key : keys.subList(0, Math.min(keys.size(), MAX_TICKETS))) {
      SupportJiraTickets.Ticket ticket = SupportJiraTickets.fetch(key);
      if (ticket != null) {
        one.add(ticket);
      }
    }
    return one;
  }

  /** JQL list of values that were already validated (ticket keys, accountIds). */
  private static String quoted(Iterable<String> values) {
    return "\"" + String.join("\",\"", values) + "\"";
  }

  // --- adding ---

  private void comment(String rawKey) throws IOException, JSONException, SupportJiraTickets.Unavailable {
    if (!SupportJiraTickets.isValidKey(rawKey)) {
      writeError(HttpServletResponse.SC_NOT_FOUND, ERROR_NOT_FOUND);
      return;
    }
    JSONObject body = SupportRequestBody.parse(request, response, SupportConversationsServlet.MAX_BODY_CHARS_WITH_FILES);
    if (body == null) {
      return;
    }
    String chatId = SupportConversationsServlet.requestedConversationId(body.optString(FIELD_CHAT_ID, null));
    String text = SupportAppContext.cleanStr(body.opt(FIELD_TEXT), MAX_ADDITION_CHARS);
    if (chatId == null || text == null) {
      SupportConversationsServlet.writeError(response, HttpServletResponse.SC_BAD_REQUEST,
          "Required fields: chatId (32 hex characters) and text");
      return;
    }
    // The chat's lock, shared with /escalate: both may link the chat's case to a ticket.
    ReentrantLock lock = SupportConversationsServlet.escalationLock(chatId);
    if (!SupportEscalationEndpoint.tryAcquire(lock)) {
      writeError(HttpServletResponse.SC_CONFLICT, ERROR_BUSY);
      return;
    }
    try {
      addLocked(rawKey, chatId, text, body);
    } finally {
      lock.unlock();
    }
  }

  private void addLocked(String key, String chatId, String text, JSONObject body)
      throws IOException, JSONException, SupportJiraTickets.Unavailable {
    SupportTicketOwnership ownership = SupportTicketOwnership.load(store, ctx);
    SupportConversation conv = store.findConversation(chatId);
    if (conv != null && !ownership.isOwn(conv)) {
      SupportConversationsServlet.writeError(response, HttpServletResponse.SC_NOT_FOUND,
          SupportConversationsServlet.MSG_CONVERSATION_NOT_FOUND);
      return;
    }
    SupportJiraTickets.Ticket ticket = ownership.find(key);
    if (ticket == null) {
      writeError(HttpServletResponse.SC_NOT_FOUND, ERROR_NOT_FOUND);
      return;
    }
    if (ticket.closed()) {
      writeError(HttpServletResponse.SC_CONFLICT, ERROR_CLOSED);
      return;
    }
    List<SupportJiraAttachments.FileToUpload> files = SupportJiraAttachments.select(
        body.optJSONArray(SupportConversationsServlet.FIELD_ATTACHMENTS));
    String repeatKey = chatId + "|" + key + "|" + text.replaceAll("\\s+", " ").toLowerCase(java.util.Locale.ROOT);
    Added earlier = remembered(repeatKey);
    if (earlier != null) {
      // Already said; only files that did not go with it still have to.
      int uploaded = attach(conv, key, unsent(earlier, files));
      write(new JSONObject().put("ok", true).put(FIELD_KEY, key).put("duplicate", true)
          .put(SupportConversationsServlet.FIELD_ATTACHMENTS, uploaded));
      return;
    }

    JiraConfig config = SupportJiraEscalation.configSource.get();
    String base = SupportJiraEscalation.stripTrailingSlash(config.getUrl());
    long deadline = SupportJiraEscalation.nanoClock.getAsLong() + SupportJiraEscalation.BUDGET_MS * 1_000_000L;
    if (!SupportJiraEscalation.postComment(base, key, SupportJiraAdf.addition(text), false, deadline)) {
      writeError(HttpServletResponse.SC_SERVICE_UNAVAILABLE, ERROR_UNAVAILABLE);
      return;
    }
    Added added = remember(repeatKey);
    addContextNote(base, key, body, deadline);
    conv = linkIfFree(conv, chatId, ticket, ownership);
    int uploaded = attach(conv, key, unsent(added, files));
    log.info("Support case {}: the user added to ticket {}", chatId, key);
    write(new JSONObject().put("ok", true).put(FIELD_KEY, key)
        .put(SupportConversationsServlet.FIELD_ATTACHMENTS, uploaded));
  }

  /** The internal note with what the app knows; the addition is posted already, so a failure is only logged. */
  private void addContextNote(String base, String key, JSONObject body, long deadline) {
    try {
      JSONObject appContext = new SupportEscalationEndpoint(store, request, response, ctx).buildAppContext(body);
      String note = SupportJiraEscalation.buildInternalNote(null, appContext,
          SupportJiraEscalation.Settings.fromRuntime().datadogUrl);
      SupportJiraEscalation.postComment(base, key, SupportJiraAdf.markdown(note), true, deadline);
    } catch (JSONException | RuntimeException e) {
      log.warn("Internal note of an addition to {} NOT posted: {}", key, e.toString());
    }
  }

  /**
   * Links a ticket that no conversation follows to the chat's case when the case follows none, without human takeover:
   * later replies and the closure then reach the chat. The case is created when the chat has none.
   */
  private SupportConversation linkIfFree(SupportConversation conv, String chatId, SupportJiraTickets.Ticket ticket,
      SupportTicketOwnership ownership) {
    boolean caseHasOne = conv != null && conv.getJiraTicketKey() != null && !conv.getJiraTicketKey().isEmpty();
    if (caseHasOne || !store.listConversationsByJiraKey(ticket.key).isEmpty()) {
      return conv;
    }
    try {
      String subject = SupportJiraTickets.clean(ticket.summary, SupportJiraTickets.MAX_SUMMARY_CHARS, ticket.key);
      SupportConversation linked = new SupportEscalationEndpoint(store, request, response, ctx).linkReportToTicket(conv,
          chatId, subject.isEmpty() ? ticket.key : subject, ticket.key, ownership.reporterToRemember(ticket), new Date());
      store.commitAndStart();
      return linked;
    } catch (RuntimeException e) {
      log.warn("Support case {} NOT linked to ticket {}: {}", chatId, ticket.key, e.toString());
      return conv;
    }
  }

  /** Puts the files on the ticket and keeps them on the case; both fail-soft. */
  private int attach(SupportConversation conv, String key, List<SupportJiraAttachments.FileToUpload> files) {
    if (files.isEmpty()) {
      return 0;
    }
    int uploaded = SupportJiraEscalation.uploadToTicket(key, files);
    if (SupportEscalationEndpoint.storeFilesInEtendo(conv, ctx, files) > 0) {
      store.commitAndStart();
    }
    return uploaded;
  }

  // --- repeats ---

  private static Added remembered(String repeatKey) {
    synchronized (ADDED) {
      Added hit = ADDED.get(repeatKey);
      return hit != null && hit.expires > clock.getAsLong() ? hit : null;
    }
  }

  private static Added remember(String repeatKey) {
    long now = clock.getAsLong();
    synchronized (ADDED) {
      ADDED.values().removeIf(a -> a.expires <= now);
      while (ADDED.size() >= MAX_REMEMBERED) {
        ADDED.remove(ADDED.keySet().iterator().next());
      }
      Added added = new Added(now + REPEAT_WINDOW_MS);
      ADDED.put(repeatKey, added);
      return added;
    }
  }

  /** The files that did not go with this addition yet, now counted as gone with it. */
  private static List<SupportJiraAttachments.FileToUpload> unsent(Added added,
      List<SupportJiraAttachments.FileToUpload> files) {
    List<SupportJiraAttachments.FileToUpload> fresh = new ArrayList<>();
    synchronized (ADDED) {
      for (SupportJiraAttachments.FileToUpload file : files) {
        if (added.files.add(file.name + "|" + java.util.Arrays.hashCode(file.bytes))) {
          fresh.add(file);
        }
      }
    }
    return fresh;
  }

  /** For tests. */
  static void reset() {
    CALLS.clear();
    synchronized (ADDED) {
      ADDED.clear();
    }
  }
}
