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
 * All portions are Copyright © 2021–2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */

package com.etendoerp.go.schemaforge;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hibernate.Session;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.dal.service.OBDal;

import com.etendoerp.go.featureflags.FeatureFlagContext;
import com.etendoerp.go.featureflags.GoFeatureFlags;

/**
 * State that lives for exactly one {@code /sws/neo/batch} (or MCP {@code etendo_batch}) request
 * and is shared by its operations (ETP-5676).
 *
 * <p>A batch runs its operations sequentially on the request thread, through call frames that
 * belong to the servlet, to core and to the customizations, none of which can carry an extra
 * parameter — the same reason {@link BatchService} keeps its transaction claim in a
 * {@link ThreadLocal}. This class follows that precedent: {@link BatchService} opens the scope
 * before the first operation and closes it in a {@code finally}, so nothing here can outlive the
 * request (or, for an async job, the job) or leak into the next one served by the pooled thread. Outside a batch
 * {@link #current()} is {@code null} and every reader behaves exactly as before.</p>
 *
 * <p>One exception, ETP-6540: the rows of an asynchronous job each run their own scope, and a
 * {@link JobCarry} opened by {@link BatchJobService} lets the <em>committed</em> rows hand their
 * callout-discard decisions and memo answers to the next row (DAL answers only while the job keeps
 * the session that loaded them open). The carry dies with the job ({@link #closeJob}), never with
 * a row.</p>
 *
 * <p>What it holds is generic: the request's options ({@code _onlyReturnIds},
 * {@code _skipRedundantCallouts}), the per-batch callout-discard memory, a lookup memo
 * ({@link #memoize}) and the actions deferred until the batch commits ({@link #runAfterCommit}). Nothing in it names an entity; a customization that memoizes names its own
 * keys.</p>
 *
 * <p>The callout-discard memory exists only when the request opted in with
 * {@code _skipRedundantCallouts} <em>and</em> the {@link GoFeatureFlags#FLAG_BATCH_CALLOUT_SKIP_DISABLED}
 * kill switch is off. Otherwise {@link #currentCalloutDiscardMemory()} answers {@code null} and the
 * cascade runs every callout, exactly as outside a batch.</p>
 */
public final class NeoBatchScope {

  private static final Logger log = LogManager.getLogger(NeoBatchScope.class);
  private static final ThreadLocal<NeoBatchScope> CURRENT = new ThreadLocal<>();
  /** The async job whose rows run on this thread, see {@link JobCarry}; {@code null} otherwise. */
  private static final ThreadLocal<JobCarry> CURRENT_JOB = new ThreadLocal<>();
  /**
   * ETP-6584: the after-commit actions of a single write whose transaction a non-batch owner ends
   * ({@code NeoWriteContributors}). Not a scope: the write keeps its own channel and rules.
   */
  private static final ThreadLocal<List<Runnable>> DEFERRED_AFTER_COMMIT = new ThreadLocal<>();
  /** The kill switch is environment level: no targeting key, no attributes. */
  private static final FeatureFlagContext ENVIRONMENT = FeatureFlagContext.environment();

  /** {@code null} unless the request opted in and the kill switch is off. */
  private final NeoCalloutDiscardMemory calloutDiscardMemory;
  private final boolean onlyReturnIds;
  private final Map<String, Object> memo = new HashMap<>();
  /** The DAL session the memo's values were loaded in; see {@link #memoize}. */
  private Object memoSession;
  /**
   * Namespace to {hits, misses, load nanoseconds}, reported once when the batch closes (the time
   * in milliseconds). Nanoseconds are summed so many sub-millisecond loads are not truncated to 0.
   * Insertion-ordered.
   */
  private final Map<String, long[]> memoStats = new LinkedHashMap<>();
  /** Memo answers a committed row of an async job handed on (read-only, never cleared). */
  private final Map<String, Object> carriedMemo = new HashMap<>();
  /** Session-independent answers this scope loaded itself, for the job carry; see {@link #close}. */
  private final Map<String, Object> newCarriable = new LinkedHashMap<>();
  /** Set by {@link #markCommitted()} once the scope's batch is durable. */
  private boolean committed;
  /** Actions to run once the batch has committed; dropped when it rolls back. */
  private final List<Runnable> afterCommitActions = new ArrayList<>();

  private NeoBatchScope(boolean onlyReturnIds, boolean skipRedundantCallouts) {
    this.onlyReturnIds = onlyReturnIds;
    JobCarry job = CURRENT_JOB.get();
    if (job == null) {
      this.calloutDiscardMemory = skipRedundantCallouts && !calloutSkipKillSwitchOn()
          ? new NeoCalloutDiscardMemory()
          : null;
      return;
    }
    // ETP-6540: a row of an async job starts from what the committed rows of the job learned.
    this.calloutDiscardMemory = skipRedundantCallouts && !job.killSwitchOn()
        ? job.discardMemoryForRow()
        : null;
    this.carriedMemo.putAll(job.memo);
    // DAL answers are valid only in the session that loaded them: memoize drops them on the first
    // call that sees another session (the previous row rolled back, or the job closed the session).
    this.memo.putAll(job.sessionMemo);
    this.memoSession = job.sessionMemoSession;
  }

  /**
   * Opens a scope with every option off. <b>Must be paired with {@link #close(NeoBatchScope)} in a
   * finally block</b>, passing the value returned here.
   *
   * @param onlyReturnIds the request's {@code _onlyReturnIds} option
   * @return the scope that was current before (normally {@code null}), to restore on close
   */
  static NeoBatchScope open(boolean onlyReturnIds) {
    return open(onlyReturnIds, false);
  }

  /**
   * Opens a scope for the current thread. <b>Must be paired with {@link #close(NeoBatchScope)} in
   * a finally block</b>, passing the value returned here.
   *
   * @param onlyReturnIds         the request's {@code _onlyReturnIds} option
   * @param skipRedundantCallouts the request's {@code _skipRedundantCallouts} option; honoured only
   *                              while the kill switch is off
   * @return the scope that was current before (normally {@code null}), to restore on close
   */
  static NeoBatchScope open(boolean onlyReturnIds, boolean skipRedundantCallouts) {
    NeoBatchScope previous = CURRENT.get();
    CURRENT.set(new NeoBatchScope(onlyReturnIds, skipRedundantCallouts));
    return previous;
  }

  /**
   * Opens the state shared by the rows of one async batch job (ETP-6540). <b>Must be paired with
   * {@link #closeJob(JobCarry)} in a finally block</b>, in the same {@code finally} that releases the
   * worker thread, so a pooled thread never carries one user's state into another user's job.
   *
   * @return the carry, to pass to {@link #closeJob(JobCarry)}
   */
  static JobCarry openJob() {
    JobCarry carry = new JobCarry();
    CURRENT_JOB.set(carry);
    return carry;
  }

  /**
   * Closes the job state opened by {@link #openJob()}: removes it from the thread whatever happens
   * and logs, once per job, the callout-skip and memo summaries the rows would have logged.
   *
   * @param carry what {@link #openJob()} returned; {@code null} is tolerated
   */
  static void closeJob(JobCarry carry) {
    try {
      if (carry != null) {
        if (carry.discard != null) {
          carry.discard.logSummary();
        }
        logMemoSummary(carry.stats);
      }
    } catch (RuntimeException e) {
      log.warn("[BATCH] could not log the batch job summary: {}", e.getMessage());
    } finally {
      CURRENT_JOB.remove();
    }
  }

  /** @return the job state open on this thread, or {@code null}; for tests */
  static JobCarry currentJob() {
    return CURRENT_JOB.get();
  }

  /**
   * Marks the current scope's batch as durable (called right after its commit). Only a committed
   * row of an async job hands what it learned to the next rows; outside a job this is a no-op.
   */
  static void markCommitted() {
    NeoBatchScope scope = CURRENT.get();
    if (scope != null) {
      scope.committed = true;
    }
  }

  /**
   * What the committed rows of one async job share (ETP-6540), the lifetime extension of the state
   * a synchronous batch already shares across its rows: the callout-discard decisions, the memo
   * answers that do not depend on a DAL session, the memo answers of the DAL session the job keeps
   * open across its committed rows (valid only while that session lives), the kill-switch answer
   * (read once per job) and the summaries. A row that failed or rolled back contributes nothing but
   * its counters.
   */
  static final class JobCarry {
    private Boolean killSwitch;
    private NeoCalloutDiscardMemory discard;
    private final Map<String, Object> memo = new HashMap<>();
    /** The last committed row's memo, DAL objects included, and the session it was loaded in. */
    private final Map<String, Object> sessionMemo = new HashMap<>();
    private Object sessionMemoSession;
    private final Map<String, long[]> stats = new LinkedHashMap<>();

    private JobCarry() {
    }

    boolean killSwitchOn() {
      if (killSwitch == null) {
        killSwitch = calloutSkipKillSwitchOn();
      }
      return killSwitch;
    }

    NeoCalloutDiscardMemory discardMemoryForRow() {
      if (discard == null) {
        discard = new NeoCalloutDiscardMemory();
      }
      return discard.copyDecisions();
    }

    /** @return the memo answers carried so far, for tests */
    Map<String, Object> memoAnswers() {
      return Collections.unmodifiableMap(new HashMap<>(memo));
    }
  }

  /**
   * Whether a memo answer may cross a session boundary: only a value that does not belong to a DAL
   * session. Decided on the value actually stored, never on its key. Any other answer (an
   * {@code SFSpec}, an {@code SFEntity}) reaches the next row of a job only while the job keeps the
   * session that loaded it open.
   *
   * @param value
   *          the answer a memo loader produced, possibly {@code null}
   * @return whether the answer is safe to reuse in another DAL session
   */
  static boolean isCarriable(Object value) {
    return value == null || value instanceof String || value instanceof Boolean
        || value instanceof Number || value instanceof Enum;
  }

  /**
   * @return whether the batch running on this thread is one row of an async job (ETP-6540); its
   *     commit then keeps the DAL session open for the job's next row
   */
  static boolean inJob() {
    return CURRENT_JOB.get() != null;
  }

  /**
   * Toggle point of {@link GoFeatureFlags#FLAG_BATCH_CALLOUT_SKIP_DISABLED}. Evaluated once per
   * batch, when the scope opens. A missing flag or an unreachable control plane resolves to
   * {@code false}, which leaves the skip available to requests that ask for it.
   */
  static boolean calloutSkipKillSwitchOn() {
    return GoFeatureFlags.isEnabled(GoFeatureFlags.FLAG_BATCH_CALLOUT_SKIP_DISABLED, ENVIRONMENT);
  }

  /**
   * @return {@code true} when the request was sent with {@code _onlyReturnIds}: each operation's
   *     write may skip the decoration of the echoed record, since only its id is read
   */
  boolean isOnlyReturnIds() {
    return onlyReturnIds;
  }

  /**
   * Closes the current scope, logs what it saved, and restores {@code previous}.
   *
   * @param previous the value {@link #open(boolean)} returned
   */
  static void close(NeoBatchScope previous) {
    NeoBatchScope closing = CURRENT.get();
    try {
      if (closing != null) {
        JobCarry job = CURRENT_JOB.get();
        if (job != null) {
          closing.handToJob(job);
        } else {
          if (closing.calloutDiscardMemory != null) {
            closing.calloutDiscardMemory.logSummary();
          }
          logMemoSummary(closing.memoStats);
        }
      }
    } catch (RuntimeException e) {
      // The summaries are diagnostics: a failure there must not keep the scope on a pooled thread
      // nor reach BatchService's finally, which still has to release the transaction claim.
      log.warn("[BATCH] could not log the batch scope summary: {}", e.getMessage());
    } finally {
      if (previous == null) {
        CURRENT.remove();
      } else {
        CURRENT.set(previous);
      }
    }
  }

  /**
   * ETP-6540: merges this row into its async job. Counters always (they happened, and only this
   * row's own are added, never the seeded ones); learnings only when the row committed, so a row
   * that was refused or rolled back leaves nothing that points at its undone writes.
   */
  private void handToJob(JobCarry job) {
    memoStats.forEach((namespace, row) -> {
      long[] total = job.stats.computeIfAbsent(namespace, k -> new long[3]);
      for (int i = 0; i < total.length; i++) {
        total[i] += row[i];
      }
    });
    if (calloutDiscardMemory != null && job.discard != null) {
      job.discard.absorb(calloutDiscardMemory, committed);
    }
    if (committed) {
      job.memo.putAll(newCarriable);
      job.sessionMemo.clear();
      job.sessionMemo.putAll(memo);
      job.sessionMemoSession = memoSession;
    }
  }

  /**
   * Runs {@code action} once the write that is being handled on this thread is durable (ETP-5791).
   *
   * <p>Outside a batch a NEO write (REST single, MCP {@code etendo_create}/{@code etendo_update})
   * goes through core's self-committing {@code DefaultJsonDataService}, so by the time a
   * customization's {@code afterHandle()} runs the record is committed and the action runs at
   * once. Inside a batch the commit is deferred to {@link BatchService} (IMP-23): the action is
   * queued and runs only after the batch's {@code commitAndClose()} succeeded, so a batch — or an
   * import row — that rolls back runs none of its actions. A single write whose commit a write
   * contributor defers ({@link #deferAfterCommit()}, ETP-6584) queues them the same way, without
   * becoming a batch.</p>
   *
   * <p>Meant for side effects that must not describe a write that never happened, such as
   * telemetry. An action that throws is logged and swallowed: it can neither undo the commit nor
   * stop the next action.</p>
   *
   * @param action the side effect to run after commit
   */
  public static void runAfterCommit(Runnable action) {
    if (action == null) {
      return;
    }
    NeoBatchScope scope = CURRENT.get();
    if (scope != null) {
      scope.afterCommitActions.add(action);
      return;
    }
    List<Runnable> deferred = DEFERRED_AFTER_COMMIT.get();
    if (deferred != null) {
      deferred.add(action);
    } else {
      runQuietly(action);
    }
  }

  /**
   * Starts queueing the {@link #runAfterCommit} actions of a write that is not a batch but whose
   * commit is deferred to its caller (ETP-6584, {@code NeoWriteContributors}). <b>Must be paired
   * with {@link #endDeferredAfterCommit(List)} in a finally block</b>, passing the value returned
   * here. A batch scope opened inside still takes its own actions.
   *
   * @return the queue that was current before (normally {@code null}), to restore on end
   */
  static List<Runnable> deferAfterCommit() {
    List<Runnable> previous = DEFERRED_AFTER_COMMIT.get();
    DEFERRED_AFTER_COMMIT.set(new ArrayList<>());
    return previous;
  }

  /**
   * Stops queueing and restores {@code previous}. The queued actions are returned, not run: the
   * caller runs them with {@link #runAll(List)} only once its commit succeeded, and drops them on a
   * rollback.
   *
   * @param previous the value {@link #deferAfterCommit()} returned
   * @return the actions queued since then
   */
  static List<Runnable> endDeferredAfterCommit(List<Runnable> previous) {
    List<Runnable> queued = DEFERRED_AFTER_COMMIT.get();
    if (previous == null) {
      DEFERRED_AFTER_COMMIT.remove();
    } else {
      DEFERRED_AFTER_COMMIT.set(previous);
    }
    return queued == null ? List.of() : queued;
  }

  /**
   * Runs after-commit actions, each one logged and swallowed if it throws.
   *
   * @param actions the actions, in order
   */
  static void runAll(List<Runnable> actions) {
    for (Runnable action : actions) {
      runQuietly(action);
    }
  }

  /**
   * Runs and clears the actions {@link #runAfterCommit} queued on the current batch. Called by
   * {@link BatchService} right after the batch committed, and only then.
   */
  static void runAfterCommitActions() {
    NeoBatchScope scope = CURRENT.get();
    if (scope == null || scope.afterCommitActions.isEmpty()) {
      return;
    }
    List<Runnable> actions = new ArrayList<>(scope.afterCommitActions);
    scope.afterCommitActions.clear();
    for (Runnable action : actions) {
      runQuietly(action);
    }
  }

  private static void runQuietly(Runnable action) {
    try {
      action.run();
    } catch (RuntimeException e) {
      log.warn("After-commit action failed: {} {}", e.getClass().getSimpleName(), e.getMessage());
    }
  }

  /** @return the scope of the batch running on this thread, or {@code null} outside a batch */
  public static NeoBatchScope current() {
    return CURRENT.get();
  }

  /**
   * Resolves {@code key} once per batch request and reuses the answer for every later operation
   * of the same batch (ETP-5676). Outside a batch it simply calls {@code loader}.
   *
   * <p><b>The key must carry everything the lookup depends on</b> — the client, the organisation,
   * the entity class — so two operations that would get different answers never share one. A
   * {@code null} answer is remembered too.</p>
   *
   * <p>The whole memo is dropped when the DAL session changes. A process that commits inside the
   * batch closes the session ({@code BatchService.TransactionTracker} detects the same thing), and
   * a DAL object loaded in the old one is detached: reusing it would fail on its first lazy read.
   * A {@code session.clear()} (or {@code evict}) keeps the same session but detaches every object
   * in it, so a remembered DAL object the current session no longer contains is dropped and
   * reloaded on its next use; the reload counts as a miss.</p>
   *
   * @param key    the lookup's identity; namespace it by the owning class
   * @param loader the lookup itself
   * @param <T>    the answer's type
   * @return the remembered or freshly loaded answer
   */
  @SuppressWarnings("unchecked")
  public static <T> T memoize(String key, Supplier<T> loader) {
    NeoBatchScope scope = CURRENT.get();
    if (scope == null) {
      return loader.get();
    }
    if (scope.carriedMemo.containsKey(key)) {
      scope.memoStats.computeIfAbsent(namespaceOf(key), k -> new long[3])[0]++;
      return (T) scope.carriedMemo.get(key);
    }
    Object session = currentSession();
    if (session != scope.memoSession) {
      scope.memo.clear();
      scope.memoSession = session;
    }
    long[] stats = scope.memoStats.computeIfAbsent(namespaceOf(key), k -> new long[3]);
    if (scope.memo.containsKey(key)) {
      Object remembered = scope.memo.get(key);
      if (!isDetached(remembered)) {
        stats[0]++;
        return (T) remembered;
      }
      // a session.clear()/evict detached it while the session stayed the same: reload below
      scope.memo.remove(key);
    }
    stats[1]++;
    long started = System.nanoTime();
    T value = loader.get();
    stats[2] += System.nanoTime() - started;
    scope.memo.put(key, value);
    if (CURRENT_JOB.get() != null) {
      if (isCarriable(value)) {
        scope.newCarriable.put(key, value);
      } else if (log.isDebugEnabled()) {
        log.debug("[BATCH] memo {} kept only while its session lives: {}", key,
            value.getClass().getName());
      }
    }
    return value;
  }

  /**
   * The memo namespace of a key: its first two {@code |}-separated segments (the owning class and
   * the lookup's name, e.g. {@code …BatchService|spec}), or the whole key when it has fewer.
   */
  static String namespaceOf(String key) {
    int first = key.indexOf('|');
    int second = first < 0 ? -1 : key.indexOf('|', first + 1);
    return second < 0 ? key : key.substring(0, second);
  }

  /** Logs one line with the memo's hits and misses per namespace; nothing when it was unused. */
  private static void logMemoSummary(Map<String, long[]> memoStats) {
    if (memoStats.isEmpty()) {
      return;
    }
    StringBuilder summary = new StringBuilder();
    for (Map.Entry<String, long[]> entry : memoStats.entrySet()) {
      if (summary.length() > 0) {
        summary.append(", ");
      }
      String namespace = entry.getKey();
      summary.append(namespace.substring(namespace.lastIndexOf('.') + 1))
          .append(" hits=").append(entry.getValue()[0])
          .append(" misses=").append(entry.getValue()[1])
          .append(" loadMs=").append(entry.getValue()[2] / 1_000_000L);
    }
    log.info("[NEO-PERF] batch memo {}", summary);
  }

  /** @return hits, misses and load nanoseconds per namespace so far, for tests */
  static Map<String, long[]> currentMemoStats() {
    NeoBatchScope scope = CURRENT.get();
    return scope != null ? scope.memoStats : Map.of();
  }

  /** Whether {@code value} is a DAL object the current session no longer holds (cleared or evicted). */
  private static boolean isDetached(Object value) {
    if (!(value instanceof BaseOBObject)) {
      return false;
    }
    Object session = currentSession();
    if (!(session instanceof Session)) {
      return false;
    }
    try {
      return !((Session) session).contains(value);
    } catch (RuntimeException e) {
      log.debug("[BATCH] memo could not check whether {} is still attached: {}",
          value.getClass().getName(), e.toString());
      return false;
    }
  }

  private static Object currentSession() {
    try {
      return OBDal.getInstance().getSession();
    } catch (Exception e) {
      return null;
    }
  }

  /**
   * @return the callout-discard memory of the batch running on this thread, or {@code null}
   *     outside a batch, when the request did not send {@code _skipRedundantCallouts}, or when the
   *     kill switch is on (the cascade then runs every callout, as it always has)
   */
  static NeoCalloutDiscardMemory currentCalloutDiscardMemory() {
    NeoBatchScope scope = CURRENT.get();
    return scope != null ? scope.calloutDiscardMemory : null;
  }
}
