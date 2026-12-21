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

import java.math.BigDecimal;
import java.math.RoundingMode;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hibernate.Session;
import org.openbravo.dal.service.OBDal;

/**
 * ETP-6615 — the processing-time clock of an {@code ETGO_INCOMING_DOCUMENT} row: how long a document
 * took from the upload to its confirmation, split in the machine's reading
 * ({@code EXTRACTION_SECONDS}) and the person's work ({@code REVIEW_SECONDS}), and their sum
 * ({@code PROCESSING_SECONDS}, written once when the document is confirmed).
 *
 * <p><b>Native SQL only.</b> Every write of the four columns is a native statement that never sets
 * {@code UPDATED}: {@link InvoiceInboxEditGate} judges a stale token by it, so a time write must
 * not make the person's open panel stale. For the same reason a writer that loads the row through
 * the DAL MUST lock it ({@code FOR UPDATE}) BEFORE loading, or its flush would overwrite the
 * seconds a concurrent time write just added.</p>
 *
 * <p><b>Database clock.</b> All server-side arithmetic uses {@code now()}, the clock the nodes of a
 * cluster share. {@code NULL} means "not measured" (a row created before the columns existed): SQL
 * {@code NULL} arithmetic keeps it {@code NULL} forever and nothing defaults to 0. Postgres
 * {@code GREATEST}/{@code LEAST} ignore {@code NULL}s, so every review statement carries
 * {@code review_seconds IS NOT NULL}.</p>
 *
 * <p>The extraction clock follows the ticket's definition: from the moment the PDF is uploaded until
 * the document leaves {@code PROCESSING} (to pending review or to error). It therefore INCLUDES the
 * wait in the queue behind other documents: it starts when the intake creates the row and when a
 * reprocess request puts the row back to {@code PROCESSING} ({@link #START_EXTRACTION}), and stops,
 * adding the elapsed time to {@code extraction_seconds}, at every exit of {@code PROCESSING}
 * ({@link #STOP_EXTRACTION}). The worker's claim neither starts nor restarts it, and a release for a
 * later pass (an OCR retry waiting in the scheduler, a recovery by the sweeper) does not stop it: the
 * document is still processing. A reprocess adds its pass to the total already accumulated. The queue
 * wait is visible separately only in the inbox-timing log ({@code queue_ms}).</p>
 */
final class InvoiceInboxTiming {

  /**
   * The SET fragment that stops the extraction clock: adds the pass that is ending to the total and
   * clears the start. {@code GREATEST(0, ...)} guards a clock step; a {@code NULL} start (a row
   * created before the columns) adds nothing and a {@code NULL} total stays {@code NULL}.
   */
  static final String STOP_EXTRACTION = "extraction_seconds = extraction_seconds + GREATEST(0,"
      + " EXTRACT(EPOCH FROM (now() - extraction_started))), extraction_started = NULL";

  /** The SET fragment that starts the extraction clock (intake and reprocess request). */
  static final String START_EXTRACTION = "extraction_started = now()";

  /** Most a single panel report adds, in milliseconds (a report covers at most a few minutes). */
  static final long MAX_PANEL_MS = 300_000L;
  /** Most the upload share of one document adds, in milliseconds. */
  static final long MAX_UPLOAD_MS = 600_000L;
  /** Most the confirm dialog share of one document adds, in milliseconds. */
  static final long MAX_SHARE_MS = 600_000L;
  /** Most the server's own measure of one confirm adds, in seconds. */
  static final double MAX_SERVER_CONFIRM_SECONDS = 600d;
  /** Lifetime ceiling of {@code REVIEW_SECONDS} for the review reports, in seconds (4 hours). */
  static final int REVIEW_CEILING_SECONDS = 14_400;

  private static final String P_ID = "id";
  private static final String P_SECONDS = "seconds";
  private static final String P_CLIENTS = "clients";
  private static final Logger log = LogManager.getLogger(InvoiceInboxTiming.class);

  private InvoiceInboxTiming() {
  }

  /** The three measures of a confirmed document; any of them {@code null} when it was not measured. */
  static final class Times {
    /** Nothing measured: the event is sent without times. */
    static final Times NONE = new Times(null, null, null);

    private final BigDecimal extraction;
    private final BigDecimal review;
    private final BigDecimal processing;

    Times(BigDecimal extraction, BigDecimal review, BigDecimal processing) {
      this.extraction = extraction;
      this.review = review;
      this.processing = processing;
    }

    BigDecimal extraction() {
      return extraction;
    }

    BigDecimal review() {
      return review;
    }

    BigDecimal processing() {
      return processing;
    }

    /** Whether all three are known: only then the event carries them. */
    boolean measured() {
      return extraction != null && review != null && processing != null;
    }
  }

  /**
   * Adds seconds of review to a row, with the lifetime ceiling. Native, no commit: the caller owns
   * the transaction. Only the states that can still be worked on ({@code PROCESSING},
   * {@code PENDING_REVIEW}, {@code READY}, {@code ERROR}) and only a measured row
   * ({@code review_seconds IS NOT NULL}).
   *
   * @param id      the row id
   * @param clients the clients the caller can read
   * @param seconds what to add, at least 0
   * @return the rows updated: 1, or 0 when the row is confirmed, discarded, not measured or not visible
   */
  static int addReview(String id, String[] clients, BigDecimal seconds) {
    return session().createNativeQuery("UPDATE etgo_incoming_document SET review_seconds ="
        + " LEAST(review_seconds + :" + P_SECONDS + ", " + REVIEW_CEILING_SECONDS + ")"
        + " WHERE etgo_incoming_document_id = :" + P_ID + " AND ad_client_id IN (:" + P_CLIENTS + ")"
        + " AND status IN ('PROCESSING','PENDING_REVIEW','READY','ERROR')"
        + " AND review_seconds IS NOT NULL")
        .setParameter(P_SECONDS, seconds).setParameter(P_ID, id)
        .setParameterList(P_CLIENTS, clients).executeUpdate();
  }

  /**
   * Freezes the times of a document right after its confirmation committed: adds the share of the
   * confirmation to the review time and writes the total, once. Own short transaction, committed
   * and closed here. Guarded by {@code status = CONFIRMED AND processing_seconds IS NULL}, so a
   * second call writes nothing. Never throws: a failure is logged and the document stays confirmed
   * without times.
   *
   * @param rowId        the confirmed row
   * @param shareSeconds the dialog share plus the server's own confirm duration
   * @return the frozen times, {@link Times#NONE} when nothing was written or it failed
   */
  static Times freezeAtConfirm(String rowId, BigDecimal shareSeconds) {
    try {
      Object[] row = (Object[]) session().createNativeQuery("UPDATE etgo_incoming_document SET"
          + " review_seconds = review_seconds + :" + P_SECONDS + ", processing_seconds ="
          + " extraction_seconds + review_seconds + :" + P_SECONDS
          + " WHERE etgo_incoming_document_id = :" + P_ID
          + " AND status = 'CONFIRMED' AND processing_seconds IS NULL"
          + " RETURNING extraction_seconds, review_seconds, processing_seconds")
          .setParameter(P_SECONDS, shareSeconds).setParameter(P_ID, rowId).uniqueResult();
      OBDal.getInstance().commitAndClose();
      return row == null ? Times.NONE
          : new Times(decimal(row[0]), decimal(row[1]), decimal(row[2]));
    } catch (RuntimeException e) {
      log.warn("Invoice inbox: the processing time of {} could not be frozen: {}", rowId,
          e.getClass().getSimpleName());
      rollbackQuietly();
      return Times.NONE;
    }
  }

  /** Milliseconds as seconds, to the millisecond. */
  static BigDecimal secondsOfMillis(long milliseconds) {
    return BigDecimal.valueOf(milliseconds).movePointLeft(3);
  }

  /** Seconds of a measured duration, to the millisecond. */
  static BigDecimal measuredSeconds(double seconds) {
    return BigDecimal.valueOf(seconds).setScale(3, RoundingMode.HALF_UP);
  }

  private static BigDecimal decimal(Object value) {
    if (value == null) {
      return null;
    }
    return value instanceof BigDecimal ? (BigDecimal) value : new BigDecimal(value.toString());
  }

  private static void rollbackQuietly() {
    try {
      OBDal.getInstance().rollbackAndClose();
    } catch (RuntimeException e) {
      log.debug("Invoice inbox: nothing to roll back: {}", e.getMessage());
    }
  }

  private static Session session() {
    return OBDal.getInstance().getSession();
  }
}
