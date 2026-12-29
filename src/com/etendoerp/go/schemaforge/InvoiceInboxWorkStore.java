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
import java.util.List;

import org.hibernate.Session;
import org.openbravo.dal.service.OBDal;

/**
 * The SQL the inbox worker runs on {@code ETGO_INCOMING_DOCUMENT} (ETP-6048): the atomic claim with
 * its lease, the write-once store of the extraction, the terminal error, and the sweep queries. Each
 * method is a transaction of its own, committed and closed here, so the worker never holds a
 * connection while it waits on the extraction service.
 *
 * <p>Native SQL on purpose: the lease compares against the database clock ({@code now()}), the
 * only clock the nodes of a cluster share, and every write is conditioned on
 * {@code STATUS = 'PROCESSING'} so a row discarded meanwhile is never overwritten. An instance, not
 * statics, so the processor is tested with a fake.</p>
 */
class InvoiceInboxWorkStore {

  private static final String P_ID = "id";
  private static final String P_MAX = "max";
  private static final String P_CLIENT = "client";
  private static final String P_USER = "user";
  private static final String UNLEASED = "(processing_lease IS NULL OR processing_lease < now())";

  /** What the worker needs to know about a row it has just claimed. */
  static final class Claimed {
    /** {@link #queueMillis()} when the wait of the pass could not be told. */
    static final long UNKNOWN_QUEUE = -1L;

    private final String userId;
    private final String clientId;
    private final String orgId;
    private final String targetType;
    private final long attempts;
    private final String extractedData;
    private boolean email;
    /** Set only when this pass is a reprocess: the stored (possibly edited) document, maybe {@code null}. */
    private final Requeued requeued;
    /** How long the row waited for this pass, in milliseconds; {@value #UNKNOWN_QUEUE} when not known. */
    private long queueMillis = UNKNOWN_QUEUE;

    /** The part of a claimed row that only a reprocess pass reads. */
    private static final class Requeued {
      private final String currentData;

      Requeued(String currentData) {
        this.currentData = currentData;
      }
    }

    Claimed(String userId, String clientId, String orgId, String targetType, long attempts,
        String extractedData) {
      this(userId, clientId, orgId, targetType, attempts, extractedData, null);
    }

    Claimed(String userId, String clientId, String orgId, String targetType, long attempts,
        String extractedData, boolean email) {
      this(userId, clientId, orgId, targetType, attempts, extractedData);
      this.email = email;
    }

    private Claimed(String userId, String clientId, String orgId, String targetType, long attempts,
        String extractedData, Requeued requeued) {
      this.userId = userId;
      this.clientId = clientId;
      this.orgId = orgId;
      this.targetType = targetType;
      this.attempts = attempts;
      this.extractedData = extractedData;
      this.requeued = requeued;
    }

    /**
     * A claim for a REPROCESS pass (ETP-6361): the row was requeued by the user.
     *
     * @param currentData the stored (possibly edited) document, {@code null} when there is none
     */
    static Claimed reprocessing(String userId, String clientId, String orgId, String targetType,
        long attempts, String extractedData, String currentData) {
      return new Claimed(userId, clientId, orgId, targetType, attempts, extractedData,
          new Requeued(currentData));
    }

    boolean email() {
      return email;
    }

    String userId() {
      return userId;
    }

    String clientId() {
      return clientId;
    }

    String orgId() {
      return orgId;
    }

    String targetType() {
      return targetType;
    }

    long attempts() {
      return attempts;
    }

    /**
     * How long the row waited for this pass, in milliseconds (ETP-6615 observability): for the first
     * pass of an upload since its creation, for the first pass of a reprocess since it was requeued;
     * a later pass is told by the worker, which knows when it made the row runnable again.
     * {@value #UNKNOWN_QUEUE} when not known.
     */
    long queueMillis() {
      return queueMillis;
    }

    /** Sets what {@link #queueMillis()} answers, returns this claim. */
    Claimed withQueueMillis(long millis) {
      this.queueMillis = millis;
      return this;
    }

    /** The stored extraction, {@code null} when the OCR has not run (or its answer was not kept). */
    String extractedData() {
      return extractedData;
    }

    /** The stored (possibly edited) document, {@code null} when there is none. Read for a reprocess. */
    String currentData() {
      return requeued == null ? null : requeued.currentData;
    }

    /**
     * Whether this pass is a REPROCESS (ETP-6361): the row was requeued by the user, so the file is
     * read again with a new OCR call and the user's edits are re-applied on top of the new reading.
     */
    boolean reprocess() {
      return requeued != null;
    }
  }

  /**
   * Takes the row for this pass: sets the lease and counts the pass, only when it is still
   * {@code PROCESSING}, unleased (or the lease expired) and under the pass cap. It does not touch
   * the extraction clock (ETP-6615): that one runs from the upload (or the reprocess request) until the
   * row leaves {@code PROCESSING}, queue wait included.
   *
   * @param id           the row id
   * @param leaseMinutes how long the lease lasts
   * @param maxAttempts  the cap on passes
   * @return what the worker needs, {@code null} when another node has it or it is no longer pending
   */
  Claimed claim(String id, int leaseMinutes, int maxAttempts) {
    Session session = OBDal.getInstance().getSession();
    int updated = session.createNativeQuery("UPDATE etgo_incoming_document SET processing_lease ="
        + " now() + (:minutes * interval '1 minute'), processing_attempts = processing_attempts + 1"
        + " WHERE etgo_incoming_document_id = :id AND status = 'PROCESSING' AND " + UNLEASED
        + " AND processing_attempts < :max")
        .setParameter("minutes", leaseMinutes).setParameter(P_ID, id).setParameter(P_MAX, maxAttempts)
        .executeUpdate();
    if (updated == 0) {
      OBDal.getInstance().rollbackAndClose();
      return null;
    }
    Object[] row = (Object[]) session.createNativeQuery("SELECT createdby, ad_client_id, ad_org_id,"
        + " target_type, processing_attempts, extracted_data, current_data, error_detail,"
        + " EXTRACT(EPOCH FROM (now() - created)) * 1000 AS since_created_ms,"
        + " EXTRACT(EPOCH FROM (now() - updated)) * 1000 AS since_updated_ms, source"
        + " FROM etgo_incoming_document"
        + " WHERE etgo_incoming_document_id = :id").setParameter(P_ID, id).uniqueResult();
    OBDal.getInstance().commitAndClose();
    long attempts = ((Number) row[4]).longValue();
    boolean reprocess = InvoiceInboxReprocess.isMarker((String) row[7]);
    Claimed claimed = reprocess
        ? Claimed.reprocessing((String) row[0], (String) row[1], (String) row[2], (String) row[3],
            attempts, (String) row[5], (String) row[6])
        : new Claimed((String) row[0], (String) row[1], (String) row[2], (String) row[3], attempts,
            (String) row[5]);
    claimed.email = "EMAIL".equals(row[10]);
    // Only the first pass can tell its wait from the row: a later one was made runnable by the worker.
    return attempts == 1 ? claimed.withQueueMillis(firstPassQueueMillis(row, reprocess)) : claimed;
  }

  /** The wait of a first pass: since the upload (created) or, for a reprocess, since the requeue (updated). */
  private static long firstPassQueueMillis(Object[] row, boolean reprocess) {
    Object since = reprocess ? row[9] : row[8];
    return since == null ? Claimed.UNKNOWN_QUEUE : Math.max(0L, ((Number) since).longValue());
  }

  /**
   * The role the worker acts under: the user's default role when it belongs to the client, else
   * any active role of the user in that client. Access is not re-validated: the upload already was.
   *
   * @param userId   the user
   * @param clientId the client of the row
   * @return the role id, {@code null} when the user has none usable
   */
  String roleFor(String userId, String clientId) {
    Session session = OBDal.getInstance().getSession();
    try {
      List<?> roles = session.createNativeQuery("SELECT r.ad_role_id FROM ad_user u JOIN ad_role r"
          + " ON r.ad_role_id = u.default_ad_role_id WHERE u.ad_user_id = :user AND r.isactive = 'Y'"
          + " AND r.ad_client_id = :client").setParameter(P_USER, userId)
          .setParameter(P_CLIENT, clientId).list();
      if (roles.isEmpty()) {
        roles = session.createNativeQuery("SELECT r.ad_role_id FROM ad_user_roles ur JOIN ad_role r"
            + " ON r.ad_role_id = ur.ad_role_id WHERE ur.ad_user_id = :user AND ur.isactive = 'Y'"
            + " AND r.isactive = 'Y' AND r.ad_client_id = :client ORDER BY r.name, r.ad_role_id"
            + " LIMIT 1").setParameter(P_USER, userId).setParameter(P_CLIENT, clientId).list();
      }
      return roles.isEmpty() ? null : (String) roles.get(0);
    } finally {
      OBDal.getInstance().rollbackAndClose();
    }
  }

  /** Stores the extraction once: only while the row is {@code PROCESSING} and has none. */
  void storeExtracted(String id, String extractedData) {
    OBDal.getInstance().getSession().createNativeQuery("UPDATE etgo_incoming_document SET"
        + " extracted_data = :data WHERE etgo_incoming_document_id = :id AND status = 'PROCESSING'"
        + " AND extracted_data IS NULL").setParameter("data", extractedData)
        .setParameter(P_ID, id).executeUpdate();
    OBDal.getInstance().commitAndClose();
  }

  /** Ends the row in {@code ERROR} with a code, only while it is still {@code PROCESSING}. */
  void fail(String id, String errorCode) {
    OBDal.getInstance().getSession().createNativeQuery("UPDATE etgo_incoming_document SET status ="
        + " 'ERROR', error_code = :code, error_detail = NULL, processing_lease = NULL,"
        + " processed_at = now(), " + InvoiceInboxTiming.STOP_EXTRACTION
        + " WHERE etgo_incoming_document_id = :id AND status = 'PROCESSING'")
        .setParameter("code", errorCode).setParameter(P_ID, id).executeUpdate();
    OBDal.getInstance().commitAndClose();
  }

  /**
   * After an unexpected failure: ends the row as {@code SERVICE_FAILURE} when this was its last
   * allowed pass, else releases the lease so the sweeper retries without waiting for it to expire.
   * A released row is not an exit of {@code PROCESSING}: the extraction clock keeps running.
   *
   * @return {@code true} when the row was ended, {@code false} when it was released (or was no
   *         longer {@code PROCESSING})
   */
  boolean failOrRelease(String id, int maxAttempts) {
    Session session = OBDal.getInstance().getSession();
    int failed = session.createNativeQuery("UPDATE etgo_incoming_document SET status = 'ERROR',"
        + " error_code = 'SERVICE_FAILURE', error_detail = NULL, processing_lease = NULL,"
        + " processed_at = now(), " + InvoiceInboxTiming.STOP_EXTRACTION
        + " WHERE etgo_incoming_document_id = :id AND status = 'PROCESSING'"
        + " AND processing_attempts >= :max").setParameter(P_ID, id)
        .setParameter(P_MAX, maxAttempts).executeUpdate();
    if (failed == 0) {
      releaseLease(session, id);
    }
    OBDal.getInstance().commitAndClose();
    return failed > 0;
  }

  /**
   * Releases the row for a later pass of the same document (ETP-6615): the worker will not hold a pool
   * thread while the service recovers. The row stays {@code PROCESSING} with its stored extraction,
   * attempts and reprocess marker untouched; only the lease is cleared (so the next claim is allowed).
   * The extraction clock keeps running: the document is still processing and the wait counts.
   * Conditioned on {@code PROCESSING}: a row discarded meanwhile is not touched.
   */
  void releaseForRetry(String id) {
    releaseLease(OBDal.getInstance().getSession(), id);
    OBDal.getInstance().commitAndClose();
  }

  private static void releaseLease(Session session, String id) {
    session.createNativeQuery("UPDATE etgo_incoming_document SET processing_lease = NULL"
        + " WHERE etgo_incoming_document_id = :id AND status = 'PROCESSING'")
        .setParameter(P_ID, id).executeUpdate();
  }

  /**
   * Stops the extraction clock of a row that has just left {@code PROCESSING} through the DAL write
   * of the worker ({@code persist}, {@code persistReprocessed}): adds the pass to
   * {@code EXTRACTION_SECONDS} and clears the start. Native, no commit: the caller commits right
   * after, in the same transaction, once the DAL write is flushed (the statement conditions on the
   * status that write set). A row still {@code PROCESSING}, or already stopped, is not touched.
   */
  void closeExtraction(String id) {
    OBDal.getInstance().getSession().createNativeQuery("UPDATE etgo_incoming_document SET "
        + InvoiceInboxTiming.STOP_EXTRACTION + " WHERE etgo_incoming_document_id = :id"
        + " AND status <> 'PROCESSING' AND extraction_started IS NOT NULL")
        .setParameter(P_ID, id).executeUpdate();
  }

  /**
   * Locks the row for the final write and says whether it is still {@code PROCESSING}. The lock
   * lasts until the caller's transaction ends.
   */
  boolean lockIfProcessing(String id) {
    List<?> status = OBDal.getInstance().getSession().createNativeQuery("SELECT status FROM"
        + " etgo_incoming_document WHERE etgo_incoming_document_id = :id FOR UPDATE")
        .setParameter(P_ID, id).list();
    return !status.isEmpty() && "PROCESSING".equals(status.get(0));
  }

  /** Ends, as {@code SERVICE_FAILURE}, the rows that ran out of passes and have no live lease. */
  int failExhausted(int maxAttempts) {
    int count = OBDal.getInstance().getSession().createNativeQuery("UPDATE etgo_incoming_document"
        + " SET status = 'ERROR', error_code = 'SERVICE_FAILURE', error_detail = NULL,"
        + " processing_lease = NULL, processed_at = now(), " + InvoiceInboxTiming.STOP_EXTRACTION
        + " WHERE status = 'PROCESSING' AND processing_attempts >= :max AND " + UNLEASED)
        .setParameter(P_MAX, maxAttempts).executeUpdate();
    OBDal.getInstance().commitAndClose();
    return count;
  }

  /**
   * Ids of the rows waiting for a worker: {@code PROCESSING}, no live lease, passes left, and older
   * than a minute (a fresh row is already on its way through the node that took the upload).
   */
  List<String> stalledIds(int maxAttempts, int limit) {
    try {
      List<?> ids = OBDal.getInstance().getSession().createNativeQuery("SELECT"
          + " etgo_incoming_document_id FROM etgo_incoming_document WHERE status = 'PROCESSING'"
          + " AND processing_attempts < :max AND " + UNLEASED
          + " AND created < now() - interval '1 minute' ORDER BY created LIMIT :limit")
          .setParameter(P_MAX, maxAttempts).setParameter("limit", limit).list();
      List<String> out = new ArrayList<>();
      for (Object id : ids) {
        out.add((String) id);
      }
      return out;
    } finally {
      OBDal.getInstance().rollbackAndClose();
    }
  }
}
