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

import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_HEADER;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_VALIDATION;

import java.io.File;
import java.io.IOException;
import java.time.Duration;
import java.util.Date;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;

import com.etendoerp.go.schemaforge.InvoiceInboxWorkStore.Claimed;
import com.etendoerp.go.schemaforge.data.IncomingDocument;
import com.etendoerp.go.schemaforge.ocr.CopilotOcrServiceClient;
import com.etendoerp.go.schemaforge.ocr.InboxMatcher;
import com.etendoerp.go.schemaforge.ocr.OcrConfig;
import com.etendoerp.go.schemaforge.ocr.OcrDocType;
import com.etendoerp.go.schemaforge.ocr.OcrExtractionService;
import com.etendoerp.go.schemaforge.ocr.OcrLookups;
import com.etendoerp.go.schemaforge.ocr.OcrServiceClient;
import com.etendoerp.go.schemaforge.ocr.OcrTimeoutException;
import com.etendoerp.go.schemaforge.ocr.OcrUnavailableException;

/**
 * The background worker of the invoice inbox (ETP-6048): takes each {@code PROCESSING} row, reads its
 * main attachment through the OCR, matches vendor, products, taxes and duplicates, validates, and
 * leaves it in {@code PENDING_REVIEW} or {@code ERROR} with a code.
 *
 * <p><b>The {@code PROCESSING} row is the queue.</b> {@link #submit} is the fast path (an in-memory
 * executor, {@value InvoiceInboxSettings#DEFAULT_WORKERS} daemon threads by default
 * ({@code etendo.go.invoiceinbox.workers}, read once at startup), queue of {@value #QUEUE_CAPACITY});
 * a full queue or a restart loses nothing, because {@link #sweep} (run by
 * {@code InvoiceInboxSweeperStartup}) re-submits every row nobody is working on.</p>
 *
 * <p><b>One document, one isolated unit.</b> The row is claimed atomically with a lease (several
 * nodes may run), the OCR runs outside any transaction, the extraction is stored write-once before
 * the matching (a later pass never pays for the OCR twice), and the final write is one transaction
 * conditioned on the row still being {@code PROCESSING}. It never throws out of its thread.</p>
 *
 * <p><b>One pass, one OCR call; a worker never sleeps (ETP-6615).</b> A pass makes at most one OCR
 * call, so the {@value #MAX_ATTEMPTS} passes the row is allowed ({@code processing_attempts}) bound the
 * OCR calls of a document (and of each reprocess) to {@value #MAX_ATTEMPTS}; a pass that finds the
 * extraction stored makes none. When the call fails in a way that may pass, the pass ends by releasing
 * the row (lease cleared, row still {@code PROCESSING}) and the next pass is made runnable again: at once
 * and on the same thread for a hung call ({@link OcrTimeoutException}), after
 * {@code BACKOFF_SECONDS} through a scheduler (no thread held while it waits) for a 429, a 5xx or an I/O
 * failure. Failing on the last allowed pass ends the row as {@code SERVICE_FAILURE}; an unexpected
 * failure leaves the row for the sweeper, and after {@value #MAX_ATTEMPTS} passes it ends the same way.
 * A retry waiting for its delay is only in memory: if the node dies, the sweeper makes the row runnable
 * again (earlier than its backoff, which is harmless).</p>
 *
 * <p>It acts as the user who uploaded: the context is the row's user, client and organization with
 * the user's default role, in admin mode. It does not evaluate the feature flag: a {@code PROCESSING}
 * row exists only because the flag was on at upload.</p>
 */
public final class InvoiceInboxProcessor {

  static final int QUEUE_CAPACITY = 200;
  static final int MAX_ATTEMPTS = 3;
  static final int LEASE_MINUTES = 10;
  static final int SWEEP_BATCH = 50;
  /**
   * Seconds a failing pass lets pass before the next one when the failure is not a hang: after the
   * first pass 15 s, after the second 45 s (a third failure ends the row). A hung call retries at once.
   */
  static final long[] BACKOFF_SECONDS = { 15L, 45L };
  /** What a pass answers when nothing is to be retried. */
  private static final long NO_RETRY = -1L;
  /** What a pass answers when the next pass must start at once, on the same thread. */
  private static final long RETRY_NOW = 0L;
  private static final String ERROR = "ERROR";
  private static final String ERR_UNREADABLE = "UNREADABLE";
  private static final String ERR_SERVICE = "SERVICE_FAILURE";
  private static final String SYSTEM_USER = "100";
  private static final String SYSTEM_ID = "0";
  private static final String SPEC_PURCHASE_INVOICE = "purchase-invoice";
  /** The spec each target type is processed as; the review (ETP-6050) binds its lookups the same. */
  static final Map<String, String> SPEC_BY_TARGET = Map.of(
      InvoiceInboxIntake.TARGET_PURCHASE_INVOICE, SPEC_PURCHASE_INVOICE);
  private static final Logger log = LogManager.getLogger(InvoiceInboxProcessor.class);

  /**
   * Runs a task after a delay without holding a worker thread; a seam so tests run the delayed
   * retries by hand.
   */
  interface RetryScheduler {
    /**
     * Runs the task once, after the delay.
     *
     * @param task         what to run
     * @param delaySeconds how long to wait, in seconds
     */
    void schedule(Runnable task, long delaySeconds);

    /** Drops what is still waiting. */
    default void shutdown() {
      // nothing to drop
    }
  }

  /** The real scheduler: one daemon thread that only hands the id back to the pool. */
  private static final class DaemonRetryScheduler implements RetryScheduler {
    private final ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1,
        runnable -> {
          Thread thread = new Thread(runnable, "invoice-inbox-retry");
          thread.setDaemon(true);
          return thread;
        });

    @Override
    public void schedule(Runnable task, long delaySeconds) {
      executor.schedule(task, delaySeconds, TimeUnit.SECONDS);
    }

    @Override
    public void shutdown() {
      executor.shutdownNow();
    }
  }

  private static final class Holder {
    static final InvoiceInboxProcessor INSTANCE = new InvoiceInboxProcessor(
        new InvoiceInboxWorkStore(),
        new CopilotOcrServiceClient(Duration.ofSeconds(InvoiceInboxSettings.ocrBudgetSeconds())),
        new DaemonRetryScheduler());
  }

  private final InvoiceInboxWorkStore store;
  private final OcrServiceClient client;
  private final RetryScheduler retryScheduler;
  private final Set<String> inFlight = ConcurrentHashMap.newKeySet();
  /** Ids whose next pass is waiting for its backoff in the scheduler: the sweep leaves them alone. */
  private final Set<String> retryPending = ConcurrentHashMap.newKeySet();
  /** When each id was last made runnable on this node (nanoTime), for the queue time of a later pass. */
  private final Map<String, Long> runnableSince = new ConcurrentHashMap<>();
  private final ExecutorService executor;

  InvoiceInboxProcessor(InvoiceInboxWorkStore store, OcrServiceClient client,
      RetryScheduler retryScheduler) {
    this.store = store;
    this.client = client;
    this.retryScheduler = retryScheduler;
    this.executor = buildExecutor(InvoiceInboxSettings.workers());
  }

  /**
   * Queues rows for processing. Never throws: a full queue is logged and the sweeper picks the row up.
   *
   * @param incomingDocumentId the row id
   */
  public static void submit(String incomingDocumentId) {
    Holder.INSTANCE.enqueue(incomingDocumentId);
  }

  /**
   * The safety net: ends the rows that ran out of passes and re-submits those nobody is working on.
   * Run at startup and periodically; safe to run on every node.
   */
  public static void sweep() {
    Holder.INSTANCE.sweepNow();
  }

  /** Stops accepting work; what is in flight returns through its lease. */
  public static void shutdown() {
    Holder.INSTANCE.executor.shutdownNow();
    Holder.INSTANCE.retryScheduler.shutdown();
  }

  void enqueue(String id) {
    if (id == null || !inFlight.add(id)) {
      return;
    }
    runnableSince.put(id, System.nanoTime());
    try {
      executor.execute(() -> runOne(id));
    } catch (RejectedExecutionException e) {
      inFlight.remove(id);
      runnableSince.remove(id);
      log.warn("Invoice inbox: queue full, {} waits for the sweeper", id);
    }
  }

  void sweepNow() {
    try {
      OBContext.setOBContext(SYSTEM_USER, SYSTEM_ID, SYSTEM_ID, SYSTEM_ID);
      int failed = store.failExhausted(MAX_ATTEMPTS);
      if (failed > 0) {
        log.warn("Invoice inbox: {} document(s) ended as {} after {} passes", failed, ERR_SERVICE,
            MAX_ATTEMPTS);
      }
      store.stalledIds(MAX_ATTEMPTS, SWEEP_BATCH).stream().filter(id -> !retryPending.contains(id))
          .forEach(this::enqueue);
    } catch (RuntimeException e) {
      log.warn("Invoice inbox: sweep failed: {}", e.getClass().getSimpleName());
    } finally {
      rollbackQuietly();
      clearContext();
    }
  }

  /**
   * The worker side of one row: never throws, always leaves the session closed and the context clean.
   * It runs passes while the answer is "retry at once" (a hung OCR call), each one claimed anew so the
   * attempt count and the lease rules hold, and schedules the next one when the answer is "after a delay".
   */
  void runOne(String id) {
    long retry;
    try {
      do {
        retry = onePass(id);
        if (retry == RETRY_NOW) {
          runnableSince.put(id, System.nanoTime());
        }
      } while (retry == RETRY_NOW && !Thread.currentThread().isInterrupted());
    } finally {
      inFlight.remove(id);
    }
    if (retry > 0) {
      scheduleRetry(id, retry);
    }
  }

  /**
   * Hands the id back to the pool after the backoff, without holding a thread meanwhile. The sweep
   * does not make it runnable before (on this node); a lost task is recovered by the sweep.
   */
  private void scheduleRetry(String id, long delaySeconds) {
    retryPending.add(id);
    try {
      retryScheduler.schedule(() -> {
        retryPending.remove(id);
        enqueue(id);
      }, delaySeconds);
    } catch (RuntimeException e) {
      retryPending.remove(id);
      log.warn("Invoice inbox: could not schedule the retry of {}, the sweeper takes it: {}", id,
          e.getClass().getSimpleName());
    }
  }

  /**
   * One claimed pass. Answers {@link #RETRY_NOW}, a delay in seconds (the row was released for a
   * retry) or {@link #NO_RETRY}.
   */
  private long onePass(String id) {
    Long runnableAt = runnableSince.remove(id);
    Pass pass = null;
    try {
      OBContext.setOBContext(SYSTEM_USER, SYSTEM_ID, SYSTEM_ID, SYSTEM_ID);
      Claimed claimed = store.claim(id, LEASE_MINUTES, MAX_ATTEMPTS);
      if (claimed != null) {
        pass = new Pass(id);
        pass.timing.claimed(claimed.attempts(), queueMillis(claimed, runnableAt));
        processClaimed(id, claimed, pass);
      }
    } catch (InterruptedException e) {
      // Shutdown: the row stays under its lease, nothing is ended or retried here.
      Thread.currentThread().interrupt();
      if (pass != null) {
        pass.stop(InvoiceInboxPassTiming.RESULT_RELEASED);
      }
    } catch (Exception e) {
      boolean ended = handleUnexpected(id, e);
      if (pass != null) {
        pass.stop(ended ? ERROR : InvoiceInboxPassTiming.RESULT_RELEASED);
      }
    } finally {
      rollbackQuietly();
      clearContext();
    }
    if (pass == null) {
      return NO_RETRY;
    }
    log.info(pass.timing.line());
    return pass.retryDelaySeconds;
  }

  /** The wait of a pass: from the row for the first one, from when this node made it runnable for a later one. */
  private static long queueMillis(Claimed claimed, Long runnableAt) {
    if (claimed.attempts() <= 1) {
      return claimed.queueMillis();
    }
    return runnableAt == null ? Claimed.UNKNOWN_QUEUE
        : TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - runnableAt);
  }

  /** What one pass accumulates besides the row: its timings and, when the row was released, the delay. */
  static final class Pass {
    final InvoiceInboxPassTiming timing;
    long retryDelaySeconds = NO_RETRY;

    Pass(String id) {
      this.timing = new InvoiceInboxPassTiming(id);
    }

    /** The pass ends without a retry, with this result. */
    void stop(String result) {
      retryDelaySeconds = NO_RETRY;
      timing.result(result);
    }
  }

  /** @return {@code true} when the row was ended, {@code false} when it was released for the sweeper */
  private boolean handleUnexpected(String id, Exception e) {
    log.warn("Invoice inbox: processing {} failed: {}", id, e.getClass().getSimpleName());
    rollbackQuietly();
    try {
      OBContext.setOBContext(SYSTEM_USER, SYSTEM_ID, SYSTEM_ID, SYSTEM_ID);
      return store.failOrRelease(id, MAX_ATTEMPTS);
    } catch (RuntimeException inner) {
      log.warn("Invoice inbox: could not close {}: {}", id, inner.getClass().getSimpleName());
      return false;
    }
  }

  private void processClaimed(String id, Claimed claimed, Pass pass)
      throws IOException, JSONException, InterruptedException {
    String spec = SPEC_BY_TARGET.get(claimed.targetType());
    Optional<OcrDocType> type = spec == null ? Optional.empty() : OcrConfig.get().forSpec(spec);
    String roleId = store.roleFor(claimed.userId(), claimed.clientId());
    if (type.isEmpty() || roleId == null) {
      log.warn("Invoice inbox: {} cannot be processed (no document type or no usable role)", id);
      endWithError(id, ERR_SERVICE, pass);
      return;
    }
    OBContext.setOBContext(claimed.userId(), roleId, claimed.clientId(), claimed.orgId());
    if (claimed.email() && !hasEmailScope(claimed, roleId)) {
      log.warn("Invoice inbox: mail document {} has an invalid technical scope", id);
      endWithError(id, ERR_SERVICE, pass);
      return;
    }
    // Admin mode, as on every NEO and MCP request: it only skips the role's entity-access check, which
    // the Schema Forge configuration tables (spec, entity, field) read by the selector lookups fail
    // for a business role. The DAL still filters every query by the role's readable clients and
    // organizations (OBQuery/OBCriteria apply them in admin mode too), so no other tenant's data
    // is reachable.
    inAdminMode(() -> {
      if (claimed.reprocess()) {
        reprocess(id, claimed, type.get(), pass);
        return null;
      }
      JSONObject extraction = extractionOf(id, claimed, type.get(), pass);
      if (extraction != null) {
        matchAndStore(id, extraction, type.get(), claimed.orgId(), pass);
      }
      return null;
    });
  }

  private static boolean hasEmailScope(Claimed claimed, String roleId) {
    OBContext context = OBContext.getOBContext();
    return roleId.equals(context.getRole().getId())
        && claimed.userId().equals(context.getUser().getId())
        && claimed.clientId().equals(context.getCurrentClient().getId())
        && claimed.orgId().equals(context.getCurrentOrganization().getId())
        && InvoiceInboxEmailIntake.supportsMailScope(context, claimed.orgId());
  }

  /** Ends the row in {@code ERROR} with a code, and notes it in the pass. */
  private void endWithError(String id, String code, Pass pass) {
    store.fail(id, code);
    pass.timing.result(ERROR);
  }

  /** The body of a step that runs in admin mode. */
  private interface AdminStep<T> {
    T run() throws IOException, JSONException, InterruptedException;
  }

  /** Runs a step in admin mode and restores the mode after it, whatever happens. */
  private static <T> T inAdminMode(AdminStep<T> step)
      throws IOException, JSONException, InterruptedException {
    OBContext.setAdminMode(true);
    try {
      return step.run();
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /** The stored extraction, or a fresh one (stored write-once); {@code null} when the row was ended or released. */
  private JSONObject extractionOf(String id, Claimed claimed, OcrDocType type, Pass pass)
      throws IOException, JSONException, InterruptedException {
    if (claimed.extractedData() != null) {
      return new JSONObject(claimed.extractedData());
    }
    JSONObject payload = readFresh(id, claimed, type, pass);
    if (payload != null) {
      store.storeExtracted(id, payload.toString());
    }
    return payload;
  }

  /**
   * Reads the main attachment with the OCR (ONE call per pass), outside any transaction. {@code null}
   * when the row was ended as {@code UNREADABLE} or {@code SERVICE_FAILURE}, or released for a retry
   * ({@link #afterServiceFailure}); the caller stores the answer.
   */
  private JSONObject readFresh(String id, Claimed claimed, OcrDocType type, Pass pass)
      throws IOException, JSONException, InterruptedException {
    File file = NeoAttachmentsHelper.copyMainAttachmentToTemp(IncomingDocument.TABLE_NAME, id);
    OBDal.getInstance().rollbackAndClose();
    if (file == null) {
      endWithError(id, ERR_UNREADABLE, pass);
      return null;
    }
    try {
      JSONObject payload = callOcr(file, type, pass);
      if (payload == null) {
        endWithError(id, ERR_UNREADABLE, pass);
        return null;
      }
      payload.put("_meta", new JSONObject().put("docType", type.getSpec())
          .put("extractedAt", new Date().getTime()));
      return payload;
    } catch (OcrUnavailableException e) {
      if (Thread.currentThread().isInterrupted()) {
        throw new InterruptedException("interrupted while reading " + id);
      }
      afterServiceFailure(id, claimed, e, pass);
      return null;
    } finally {
      NeoAttachmentsHelper.cleanupTempFile(file);
    }
  }

  /** The one OCR call of the pass, timed. */
  private JSONObject callOcr(File file, OcrDocType type, Pass pass)
      throws OcrUnavailableException, JSONException {
    long started = System.nanoTime();
    try {
      return new OcrExtractionService(client).extract(file, type);
    } finally {
      pass.timing.ocr(System.nanoTime() - started);
    }
  }

  /**
   * The OCR call failed. A failure that will not pass (a 4xx) or the last allowed pass ends the row as
   * {@code SERVICE_FAILURE}; otherwise the row is released and the pass answers when the next one must
   * run: at once for a hang (the next call is unrelated to it and a hung call cost a whole budget
   * already), after {@link #BACKOFF_SECONDS} for the rest. No thread waits.
   */
  private void afterServiceFailure(String id, Claimed claimed, OcrUnavailableException e, Pass pass) {
    boolean timeout = e instanceof OcrTimeoutException;
    boolean passesLeft = claimed.attempts() < MAX_ATTEMPTS;
    if (!e.isRetryable() || !passesLeft) {
      log.warn("Invoice inbox: the extraction service failed for {} (retryable: {}, pass {} of {})",
          id, e.isRetryable(), claimed.attempts(), MAX_ATTEMPTS);
      endWithError(id, ERR_SERVICE, pass);
      return;
    }
    long delay = timeout ? RETRY_NOW
        : BACKOFF_SECONDS[(int) Math.min(claimed.attempts(), BACKOFF_SECONDS.length) - 1];
    log.warn("Invoice inbox: the extraction service failed for {} ({}), pass {} of {}: retry {}", id,
        timeout ? "timeout" : "error", claimed.attempts(), MAX_ATTEMPTS,
        delay == RETRY_NOW ? "now" : "in " + delay + " s");
    store.releaseForRetry(id);
    pass.retryDelaySeconds = delay;
    pass.timing.result(InvoiceInboxPassTiming.RESULT_RELEASED);
  }

  private void matchAndStore(String id, JSONObject extraction, OcrDocType type,
      String orgId, Pass pass)
      throws JSONException {
    Optional<OcrLookups> lookups = OcrLookupsRegistry.forResolver(type.getResolver());
    if (lookups.isEmpty()) {
      endWithError(id, ERR_SERVICE, pass);
      return;
    }
    long started = System.nanoTime();
    JSONObject document = new InboxMatcher(lookups.get(), orgId).build(extraction);
    OBDal.getInstance().rollbackAndClose();
    pass.timing.match(System.nanoTime() - started);
    persist(id, document, pass);
  }

  /**
   * The worker side of a REPROCESS (ETP-6361): one new OCR call, a new match, and the user's edits
   * laid over it ({@link InvoiceInboxReprocessMerge}). The edits are what the stored document has
   * that the matcher would not build from the PREVIOUS extraction: the baseline. When the new
   * reading fails the row ends in {@code ERROR} and keeps its stored document, edits included.
   */
  private void reprocess(String id, Claimed claimed, OcrDocType type, Pass pass)
      throws IOException, JSONException, InterruptedException {
    JSONObject extraction = readFresh(id, claimed, type, pass);
    if (extraction == null) {
      return;
    }
    Optional<OcrLookups> lookups = OcrLookupsRegistry.forResolver(type.getResolver());
    if (lookups.isEmpty()) {
      endWithError(id, ERR_SERVICE, pass);
      return;
    }
    long started = System.nanoTime();
    // The structured-address flag is decided once; the previous reading is also built in the opposite
    // layout, so a vendor stored before the flag changed (single line vs split) is not mistaken for an edit.
    InboxMatcher matcher = new InboxMatcher(lookups.get(), claimed.orgId());
    boolean structured = matcher.structuredAddress();
    InboxMatcher current = matcher.withStructuredAddress(structured);
    InboxMatcher other = matcher.withStructuredAddress(!structured);
    JSONObject fresh = current.build(extraction);
    JSONObject baseline = baselineOf(current, claimed.extractedData(), id);
    JSONObject otherBaseline = baselineOf(other, claimed.extractedData(), id);
    InvoiceInboxReprocessMerge.Result merged = InvoiceInboxReprocessMerge.merge(
        parseOrNull(claimed.currentData()), baseline, otherBaseline, fresh);
    OBDal.getInstance().rollbackAndClose();
    pass.timing.match(System.nanoTime() - started);
    persistReprocessed(id, merged, extraction, lookups.get(), pass);
  }

  /**
   * What the matcher builds from the previous extraction. A row that never had one (the worker could
   * not read it: {@code UNREADABLE} / {@code SERVICE_FAILURE} keep {@code EXTRACTED_DATA} empty) has
   * the empty document as baseline, so everything the person typed on its skeleton counts as an edit.
   * {@code null} only when the previous extraction exists but cannot be rebuilt: no edit can be told.
   */
  private static JSONObject baselineOf(InboxMatcher matcher, String previous, String id) {
    try {
      if (previous == null || previous.isBlank()) {
        return InvoiceInboxReview.skeleton();
      }
      return matcher.build(new JSONObject(previous));
    } catch (JSONException | RuntimeException e) {
      log.warn("Invoice inbox: the previous reading of {} cannot be rebuilt, no edit can be told: {}",
          id, e.getClass().getSimpleName());
      return null;
    }
  }

  private static JSONObject parseOrNull(String stored) {
    try {
      return stored == null || stored.isBlank() ? null : new JSONObject(stored);
    } catch (JSONException e) {
      return null;
    }
  }

  /**
   * The final write of a reprocess: the new reading replaces the stored one, the merged document
   * becomes the current one with what the carried edits change recomputed, and the row waits for the
   * review again ({@code reviewed} cleared). {@code ADJUSTED} is not touched: once set it stays.
   */
  private void persistReprocessed(String id, InvoiceInboxReprocessMerge.Result merged,
      JSONObject extraction, OcrLookups lookups, Pass pass) throws JSONException {
    long started = System.nanoTime();
    if (!store.lockIfProcessing(id)) {
      OBDal.getInstance().rollbackAndClose();
      pass.timing.result(InvoiceInboxPassTiming.RESULT_SKIPPED);
      return;
    }
    IncomingDocument row = OBDal.getInstance().get(IncomingDocument.class, id);
    JSONObject document = merged.document();
    if (merged.anyEdit()) {
      InvoiceInboxApply.Edit edit = new InvoiceInboxApply.Edit(document, lookups, row);
      edit.vendorChanged = merged.vendorCarried();
      edit.dateChanged = merged.dateCarried();
      edit.docNoChanged = merged.docNoCarried();
      edit.taxLines.addAll(merged.rateEditedLines());
      InvoiceInboxApplyRecompute.recompute(edit);
    }
    InvoiceInboxDuplicates.replaceInbox(document,
        InvoiceInboxDuplicates.find(row, document.getJSONObject(K_HEADER)));
    // The new reading is stored BEFORE the verdict: the payment initialization reads the printed
    // evidence (terms, method) from the row, and must see this reading, not the previous one.
    row.setExtractedData(extraction.toString());
    InvoiceInboxValidator.Result verdict = InvoiceInboxLiveChecks.verdict(document, row);
    document.put(K_VALIDATION, verdict.toJson());
    row.setCurrentData(document.toString());
    InvoiceInboxSummary.syncFrom(document, row);
    row.setStatus(InvoiceInboxStatusPolicy.PENDING_REVIEW);
    row.setErrorCode(null);
    row.setErrorDetail(null);
    row.setReviewed(false);
    InvoiceInboxStatusPolicy.apply(row, verdict);
    row.setProcessingLease(null);
    row.setProcessedAt(new Date());
    OBDal.getInstance().save(row);
    OBDal.getInstance().flush();
    store.closeExtraction(id);
    OBDal.getInstance().commitAndClose();
    finishedPersist(pass, started, row.getStatus());
  }

  /** Notes in the pass how long the final write took and where the row ended. */
  private static void finishedPersist(Pass pass, long startedNanos, String status) {
    pass.timing.persist(System.nanoTime() - startedNanos);
    pass.timing.result(status);
  }

  /** The final write: one transaction, only while the row is still {@code PROCESSING}. */
  private void persist(String id, JSONObject document, Pass pass) throws JSONException {
    long started = System.nanoTime();
    if (!store.lockIfProcessing(id)) {
      OBDal.getInstance().rollbackAndClose();
      pass.timing.result(InvoiceInboxPassTiming.RESULT_SKIPPED);
      return;
    }
    IncomingDocument row = OBDal.getInstance().get(IncomingDocument.class, id);
    InvoiceInboxDuplicates.addInboxDuplicates(row, document);
    InvoiceInboxValidator.Result verdict = InvoiceInboxLiveChecks.verdict(document, row);
    document.put(K_VALIDATION, verdict.toJson());
    row.setCurrentData(document.toString());
    InvoiceInboxSummary.syncFrom(document, row);
    row.setStatus(InvoiceInboxStatusPolicy.PENDING_REVIEW);
    row.setErrorCode(null);
    InvoiceInboxStatusPolicy.apply(row, verdict);
    row.setProcessingLease(null);
    row.setProcessedAt(new Date());
    OBDal.getInstance().save(row);
    OBDal.getInstance().flush();
    store.closeExtraction(id);
    OBDal.getInstance().commitAndClose();
    finishedPersist(pass, started, row.getStatus());
  }

  private static void clearContext() {
    try {
      OBContext.setOBContext((OBContext) null);
    } catch (RuntimeException e) {
      log.debug("Invoice inbox: could not clear the worker context: {}",
          e.getClass().getSimpleName());
    }
  }

  private static void rollbackQuietly() {
    try {
      OBDal.getInstance().rollbackAndClose();
    } catch (RuntimeException e) {
      log.debug("Invoice inbox: nothing to roll back: {}", e.getMessage());
    }
  }

  private static ExecutorService buildExecutor(int workers) {
    AtomicInteger counter = new AtomicInteger();
    log.info("Invoice inbox: {} worker thread(s), queue of {}", workers, QUEUE_CAPACITY);
    return new ThreadPoolExecutor(workers, workers, 60L, TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(QUEUE_CAPACITY), runnable -> {
          Thread thread = new Thread(runnable, "invoice-inbox-" + counter.incrementAndGet());
          thread.setDaemon(true);
          return thread;
        }, new ThreadPoolExecutor.AbortPolicy());
  }
}
