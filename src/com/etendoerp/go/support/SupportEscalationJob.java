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

import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.openbravo.dal.core.OBContext;

import com.etendoerp.go.schemaforge.data.SupportConversation;
import com.etendoerp.go.schemaforge.data.SupportMessage;
import org.openbravo.model.ad.access.User;

/**
 * Flag {@code support-jira-create-verify} (Epic ETP-3504, 12-15): an escalation is ACCEPTED at once and its Jira
 * ticket is made in the background, so the user never waits on Jira (its create call sometimes takes longer than
 * we can wait, and answering "failed" for a ticket that was in fact created was wrong and led to duplicates).
 *
 * <p>The job tries up to {@link #attemptBackoffMs}{@code .length} times. Every attempt after the first looks the
 * ticket up by the request's unique reference before creating another one ({@link SupportJiraEscalation}), so a
 * ticket made by an attempt whose answer was lost is found, not duplicated. When the ticket exists:
 * <ul>
 * <li>an escalation to a person links the case to it and hands the chat over, as ever;</li>
 * <li>an idea or a failure report opens it and links the case to it (so Jira's comments and its closure reach the
 * chat) but keeps no takeover: the agent keeps answering, unless the case already follows another ticket;</li>
 * <li>a message with the case key is added to the chat ({@link #SENDER_SYSTEM}), which the front shows in the
 * same chat like a person's reply (it polls the case).</li>
 * </ul>
 * If every attempt fails, one message says so, one more attempt is made {@link #lateRetryMs} later and, failing
 * that too, an ERROR is logged ("Support escalation NOT registered") for an alarm to catch. The request is kept in
 * memory only: a restart of the core loses a job that has not finished.
 *
 * <p>A repeat of the same chat, kind and reason within {@link #WINDOW_MS} does not start another job: the same
 * request id is answered.
 */
final class SupportEscalationJob {

  private static final Logger log = LogManager.getLogger(SupportEscalationJob.class);

  /** Sender of the messages the system itself adds to a chat. */
  static final String SENDER_SYSTEM = "system";
  static final String SENDER_NAME = "Etendo";
  static final String MSG_SUGGESTION = "Abrimos el caso %s con tu sugerencia. Gracias.";
  static final String MSG_BUG = "Abrimos el caso %s para revisar el fallo.";
  static final String MSG_PERSON = "Abrimos el caso %s. Una persona del equipo te responderá en este chat.";
  static final String MSG_FAILED = "No pudimos registrar el caso ahora mismo. Lo estamos reintentando.";

  /** Wait before each attempt (the first one is immediate). */
  static long[] attemptBackoffMs = { 0, 5_000, 20_000 };
  /**
   * The notice is posted once the turn that asked for the escalation has saved its assistant reply, so it sorts after
   * it (a turn's messages are saved when the turn ends, usually after a quick ticket is made). Polled this often, for
   * at most this long; a chat that saves nothing (no Copilot chat) gets its notice after the wait.
   */
  static long turnWaitMs = 60_000L;
  static long turnPollMs = 2_000L;
  /** One more attempt this long after the last one failed. */
  static long lateRetryMs = 5 * 60_000L;
  /** How long a request is remembered, to answer a repeat with the same request id. */
  static final long WINDOW_MS = 5 * 60_000L;
  private static final int MAX_REMEMBERED = 500;

  /** Where the background work runs; swappable so tests run it on their own thread (Mockito's static mocks are thread-local). */
  interface Dispatcher {
    /**
     * Runs the task in the background, now.
     *
     * @param name what the task is, for the thread and the logs
     * @param task the work
     */
    void run(String name, Runnable task);

    /**
     * Runs the task in the background after a delay.
     *
     * @param name what the task is, for the thread and the logs
     * @param delayMs how long to wait first, in milliseconds
     * @param task the work
     */
    void later(String name, long delayMs, Runnable task);
  }

  private static final class PoolDispatcher implements Dispatcher {
    private final ScheduledThreadPoolExecutor pool = new ScheduledThreadPoolExecutor(2, task -> {
      Thread t = new Thread(task, "support-escalation");
      t.setDaemon(true);
      return t;
    });

    @Override
    public void run(String name, Runnable task) {
      pool.execute(task);
    }

    @Override
    public void later(String name, long delayMs, Runnable task) {
      pool.schedule(task, delayMs, TimeUnit.MILLISECONDS);
    }
  }

  static Dispatcher dispatcher = new PoolDispatcher();
  /** Pause between attempts; swappable so tests do not sleep. */
  static LongConsumer sleeper = ms -> {
    try {
      Thread.sleep(ms);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  };
  /** Time source of the repeat window; swappable so tests can move time. */
  static LongSupplier clock = System::currentTimeMillis;

  private static final Map<String, Object[]> REMEMBERED = new LinkedHashMap<>();

  private final SupportConversationStore store;
  private final SupportConversationsServlet.AuthContext ctx;
  private final String chatId;
  private final String reason;
  private final String kind;
  private final SupportJiraEscalation.Request req;
  private final List<SupportJiraAttachments.FileToUpload> files;
  final String requestId;
  private boolean failureReported;
  /** When the escalation was accepted: a reply saved from then on belongs to the turn that asked for it. */
  private final long requestedAt = clock.getAsLong();
  private boolean linkedEarly;
  /** The case as the early link left it (used only when it cannot be read again). */
  private SupportConversation linkedCase;

  SupportEscalationJob(SupportConversationStore store, SupportConversationsServlet.AuthContext ctx, String chatId,
      String reason, String kind, SupportJiraEscalation.Request req,
      List<SupportJiraAttachments.FileToUpload> files) {
    this.store = store;
    this.ctx = ctx;
    this.chatId = chatId;
    this.reason = reason;
    this.kind = kind;
    this.req = req;
    this.files = files;
    this.requestId = UUID.randomUUID().toString();
  }

  // --- repeats ---

  private static String key(String chatId, String kind, String reason) {
    return chatId + "|" + kind + "|" + reason.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
  }

  /** The request id of the same escalation accepted within the window, or null. */
  static String rememberedRequest(String chatId, String kind, String reason) {
    synchronized (REMEMBERED) {
      Object[] hit = REMEMBERED.get(key(chatId, kind, reason));
      return hit != null && (Long) hit[1] > clock.getAsLong() ? (String) hit[0] : null;
    }
  }

  private static void remember(String chatId, String kind, String reason, String requestId) {
    long now = clock.getAsLong();
    synchronized (REMEMBERED) {
      REMEMBERED.values().removeIf(v -> (Long) v[1] <= now);
      while (REMEMBERED.size() >= MAX_REMEMBERED) {
        REMEMBERED.remove(REMEMBERED.keySet().iterator().next());
      }
      REMEMBERED.put(key(chatId, kind, reason), new Object[] { requestId, now + WINDOW_MS });
    }
  }

  private static void forget(String chatId, String kind, String reason) {
    synchronized (REMEMBERED) {
      REMEMBERED.remove(key(chatId, kind, reason));
    }
  }

  /** For tests. */
  static void reset() {
    synchronized (REMEMBERED) {
      REMEMBERED.clear();
    }
  }

  // --- running ---

  /** Remembers the request and hands it to the background; returns at once. */
  void start() {
    remember(chatId, kind, reason, requestId);
    dispatcher.run("support-escalation", this::run);
  }

  private boolean handOver() {
    return !SupportJiraEscalation.isUserReport(kind);
  }

  void run() {
    for (int attempt = 0; attempt < attemptBackoffMs.length; attempt++) {
      if (attemptBackoffMs[attempt] > 0) {
        sleeper.accept(attemptBackoffMs[attempt]);
      }
      req.recoverFirst = attempt > 0;
      if (attemptOnce(attempt + 1)) {
        return;
      }
    }
    reportFailure();
    dispatcher.later("support-escalation-late", lateRetryMs, this::lateRetry);
  }

  private void lateRetry() {
    req.recoverFirst = true;
    if (!attemptOnce(attemptBackoffMs.length + 1)) {
      forget(chatId, kind, reason);
      log.error("Support escalation NOT registered: chat {} kind {} request {} failed after {} attempts and a late retry",
          chatId, kind, requestId, attemptBackoffMs.length);
    }
  }

  /** One try at the ticket and, when it exists, everything that follows; true when done. */
  private boolean attemptOnce(int attempt) {
    SupportJiraEscalation.Result result;
    OBContext previous = store.enterTenantAdminMode(ctx.userId, ctx.roleId, ctx.clientId, ctx.orgId);
    try {
      linkedEarly = false;
      // Right after the ticket exists the case holds its key, committed: Jira's webhooks (about our own comments,
      // and later a person's comments and the closure) look the case up by key. A report is linked too, only
      // without the takeover.
      req.onTicketCreated = key -> {
        SupportConversation current = store.findConversation(chatId);
        SupportEscalationEndpoint.releaseClosedTicket(current, req.closedKey);
        linkedCase = new SupportEscalationEndpoint(store, null, null, ctx).linkTicket(
            current, chatId, reason, key, null, new Date(), handOver());
        linkedEarly = true;
        store.commitAndClose();
      };
      result = SupportJiraEscalation.escalate(req);
      if (result == null) {
        log.warn("Support escalation {} ({}): attempt {} did not get a ticket", requestId, kind, attempt);
        return false;
      }
      conclude(result);
      return true;
    } catch (RuntimeException e) {
      log.warn("Support escalation {} ({}): attempt {} failed: {}", requestId, kind, attempt, e.toString());
      safeRollback();
      return false;
    } finally {
      store.restoreTenantContext(previous);
    }
  }

  private void safeRollback() {
    try {
      store.rollbackAndClose();
    } catch (RuntimeException e) {
      log.warn("Support escalation {}: rollback failed: {}", requestId, e.toString());
    }
  }

  /** The ticket exists: link the case, tell the chat its key, keep the files. */
  private void conclude(SupportJiraEscalation.Result result) {
    Date now = new Date();
    SupportEscalationEndpoint endpoint = new SupportEscalationEndpoint(store, null, null, ctx);
    SupportConversation conv = store.findConversation(chatId);
    if (conv == null && linkedEarly) {
      conv = linkedCase;
    }
    conv = endpoint.completeLink(conv, linkedEarly, result, chatId, reason, handOver());
    if (conv == null) {
      conv = endpoint.newReportConversation(chatId, reason, now);
    }
    if (SupportEscalationEndpoint.storeFilesInEtendo(conv, ctx, files) > 0) {
      log.info("Support escalation {}: {} file(s) kept in Etendo", requestId, files.size());
    }
    store.saveConversation(conv);
    store.commitAndClose();
    log.info("Support case {} escalated ({}): ticket {} (request {})", chatId, kind, result.ticketKey, requestId);
    // After the commit: the notice has its own, later, unit of work.
    postNotice(noticeFor(result.ticketKey), 0);
  }

  private String noticeFor(String ticketKey) {
    if (SupportJiraEscalation.KIND_SUGGESTION.equals(kind)) {
      return String.format(MSG_SUGGESTION, ticketKey);
    }
    return String.format(SupportJiraEscalation.KIND_BUG.equals(kind) ? MSG_BUG : MSG_PERSON, ticketKey);
  }

  /** Every attempt failed: say it once in the chat (the late retry may still make the ticket). */
  private void reportFailure() {
    if (failureReported) {
      return;
    }
    failureReported = true;
    log.warn("Support escalation {} ({}): every attempt failed, the user is told and a late retry is scheduled",
        requestId, kind);
    if (storeFailureMessage()) {
      postNotice(MSG_FAILED, 0);
    }
  }

  /** Makes sure the chat has its case; false when that could not be stored (logged, rolled back). */
  private boolean storeFailureMessage() {
    OBContext previous = store.enterTenantAdminMode(ctx.userId, ctx.roleId, ctx.clientId, ctx.orgId);
    try {
      Date now = new Date();
      SupportConversation conv = store.findConversation(chatId);
      if (conv == null) {
        conv = new SupportEscalationEndpoint(store, null, null, ctx).newReportConversation(chatId, reason, now);
      }
      store.saveConversation(conv);
      store.commitAndClose();
      return true;
    } catch (RuntimeException e) {
      log.warn("Support escalation {}: the failure message could not be stored: {}", requestId, e.toString());
      safeRollback();
      return false;
    } finally {
      store.restoreTenantContext(previous);
    }
  }

  /**
   * Posts a notice to the chat once the turn that asked for the escalation has saved its reply (polling, bounded by
   * {@link #turnWaitMs}), stamped after that reply, so in every view that orders by time (the chat after a reload,
   * the case, the backoffice panel) it reads after the agent's answer. Best effort: a failure is logged.
   */
  private void postNotice(String text, long waitedMs) {
    OBContext previous = store.enterTenantAdminMode(ctx.userId, ctx.roleId, ctx.clientId, ctx.orgId);
    boolean waiting = false;
    try {
      Date reply = store.lastCopilotReplyTime(chatId);
      boolean saved = reply != null && reply.getTime() >= requestedAt;
      if (!saved && waitedMs < turnWaitMs) {
        waiting = true;
        store.rollbackAndClose();
      } else {
        Date now = new Date();
        Date stamp = saved && reply.getTime() >= now.getTime() ? new Date(reply.getTime() + 1) : now;
        SupportConversation conv = store.findConversation(chatId);
        if (conv == null) {
          // Not expected (the case was committed before): keep the notice anyway, on a case that holds only it.
          conv = new SupportEscalationEndpoint(store, null, null, ctx).newReportConversation(chatId, reason, now);
        }
        appendSystemMessage(conv, text, stamp);
        store.commitAndClose();
      }
    } catch (RuntimeException e) {
      log.warn("Support escalation {}: the notice could not be stored: {}", requestId, e.toString());
      safeRollback();
    } finally {
      store.restoreTenantContext(previous);
    }
    if (waiting) {
      dispatcher.later("support-escalation-notice", turnPollMs, () -> postNotice(text, waitedMs + turnPollMs));
    }
  }

  /** Adds a message from the system to the chat's case, and marks the case as having news. */
  private void appendSystemMessage(SupportConversation conv, String text, Date now) {
    User systemUser = store.findUser(SupportConversationsServlet.SYSTEM_USER_ID);
    SupportMessage msg = store.newMessage();
    msg.setNewOBObject(true);
    msg.setId(SupportConversationsServlet.newId());
    msg.setClient(conv.getClient());
    msg.setOrganization(conv.getOrganization());
    msg.setCreatedBy(systemUser);
    msg.setUpdatedBy(systemUser);
    msg.setConversation(conv);
    msg.setSender(SENDER_SYSTEM);
    msg.setSenderName(SENDER_NAME);
    msg.setText(text);
    msg.setMessageDate(now);
    store.saveMessage(msg);
    conv.setLastMessage(text);
    conv.setLastActivity(now);
    conv.setUnread(true);
    store.saveConversation(conv);
  }
}
