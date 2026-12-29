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
package com.etendoerp.go.schemaforge;

import java.util.LinkedHashSet;
import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.openbravo.dal.core.SessionHandler;
import org.openbravo.dal.service.OBDal;

import com.etendoerp.go.common.LogSafe;

/**
 * Timing of one {@code etendo_batch} call (ETP-6698): per-operation preprocess and write time, the
 * commit time, and the one slow-batch line. Holds only counters, an index, and spec and entity
 * names (cleaned for the log); never an operation id, a body or a record id. Observability only:
 * nothing here changes the outcome of the batch.
 */
final class BatchTiming {
  private static final Logger log = LogManager.getLogger(BatchService.class);
  private static final long NANOS_PER_MILLI = 1_000_000L;
  private static final int MAX_LOGGED_NAME = 64;
  private static final int MAX_LOGGED_SPECS = 5;

  private long commitNanos;
  private long preprocessNanos;
  private long writeNanos;
  private int opsTimed;
  private int slowestIndex = -1;
  private String slowestSpec;
  private String slowestEntity;
  private long slowestNanos = -1;
  private final Set<String> specs = new LinkedHashSet<>();

  /**
   * Records how long one operation spent preprocessing and writing.
   *
   * @param index        position of the operation in the batch
   * @param spec         the spec the operation targets (already resolved)
   * @param entity       the entity within that spec
   * @param preNanos     time spent in the caller's preprocessor (0 when there is none)
   * @param writeNanos   time spent writing (or deleting) the record
   */
  void noteOp(int index, String spec, String entity, long preNanos, long writeNanos) {
    this.preprocessNanos += preNanos;
    this.writeNanos += writeNanos;
    this.opsTimed++;
    String cleanSpec = LogSafe.sanitize(spec, MAX_LOGGED_NAME);
    String cleanEntity = LogSafe.sanitize(entity, MAX_LOGGED_NAME);
    specs.add(cleanSpec);
    long total = preNanos + writeNanos;
    if (total > slowestNanos) {
      slowestNanos = total;
      slowestIndex = index;
      slowestSpec = cleanSpec;
      slowestEntity = cleanEntity;
    }
    if (log.isDebugEnabled()) {
      log.debug("[BATCH] op index {} spec={} entity={} preprocess {} ms write {} ms", index,
          cleanSpec, cleanEntity, preNanos / NANOS_PER_MILLI, writeNanos / NANOS_PER_MILLI);
    }
  }

  /**
   * Commits the batch, adding the time spent to the commit time even when the commit throws.
   *
   * @param keepSession {@code true} to commit and keep the session open (an async job row)
   */
  void commit(boolean keepSession) {
    long start = System.nanoTime();
    try {
      if (keepSession) {
        SessionHandler.getInstance().commitAndStart();
      } else {
        OBDal.getInstance().commitAndClose();
      }
    } finally {
      commitNanos += System.nanoTime() - start;
    }
  }

  /** Runs the deferred after-commit actions, adding their time to the commit time. */
  void runAfterCommitActions() {
    long start = System.nanoTime();
    try {
      NeoBatchScope.runAfterCommitActions();
    } finally {
      commitNanos += System.nanoTime() - start;
    }
  }

  /**
   * Emits the one slow-batch line when the whole call exceeded the threshold. Never throws.
   *
   * @param opCount         operations in the batch
   * @param committed       whether the batch was committed
   * @param startNanos      {@code System.nanoTime()} when the call started
   * @param thresholdMillis the duration above which the line is logged
   */
  void logIfSlow(int opCount, boolean committed, long startNanos, long thresholdMillis) {
    try {
      long totalMs = (System.nanoTime() - startNanos) / NANOS_PER_MILLI;
      if (totalMs <= thresholdMillis) {
        return;
      }
      log.warn("[BATCH] slow batch: committed={} {} of {} op(s) reached in {} ms (preprocess {} ms, "
          + "write {} ms, commit {} ms); slowest op index {} spec={} entity={} took {} ms; "
          + "specs={}", committed, opsTimed, opCount, totalMs, preprocessNanos / NANOS_PER_MILLI,
          writeNanos / NANOS_PER_MILLI, commitNanos / NANOS_PER_MILLI, slowestIndex, slowestSpec,
          slowestEntity, Math.max(slowestNanos, 0) / NANOS_PER_MILLI,
          LogSafe.joinBounded(specs, MAX_LOGGED_SPECS));
    } catch (RuntimeException e) {
      log.debug("[BATCH] could not log the slow-batch breakdown", e);
    }
  }
}
