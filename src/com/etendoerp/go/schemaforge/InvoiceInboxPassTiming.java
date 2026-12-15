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

import java.util.concurrent.TimeUnit;

/**
 * ETP-6615 — what one pass of the invoice inbox worker spent, for the single INFO line it logs when
 * the pass ends ({@link #line()}), so the latency of a burst can be split into queue wait, OCR,
 * matching and persisting from the log alone. Pure observability: nothing reads it back, and it holds
 * no name, amount or file name, only the row id and durations.
 *
 * <p>Format (one line, {@code key=value}, durations in milliseconds):
 * {@code inbox-timing doc=<id> pass=<n> queue_ms=<m> ocr_ms=<m> attempts=<n> match_ms=<m>
 * persist_ms=<m> result=<PENDING_REVIEW|ERROR|released|skipped>}. {@code queue_ms=-1} means the wait
 * could not be told (a retry made runnable by another node). {@code attempts} counts the OCR calls of
 * the pass: 0 when the stored extraction was reused, else 1.</p>
 *
 * <p>Not thread-safe: one instance belongs to one pass on one worker thread.</p>
 */
final class InvoiceInboxPassTiming {

  /** The pass could not finish and the row waits for another pass. */
  static final String RESULT_RELEASED = "released";
  /** The row was no longer {@code PROCESSING} when the pass wrote its result (discarded, confirmed...). */
  static final String RESULT_SKIPPED = "skipped";

  private final String id;
  private long pass;
  private long queueMillis = -1L;
  private long ocrNanos;
  private int attempts;
  private long matchNanos;
  private long persistNanos;
  private String result = RESULT_RELEASED;

  InvoiceInboxPassTiming(String id) {
    this.id = id;
  }

  void claimed(long passNumber, long waitedMillis) {
    this.pass = passNumber;
    this.queueMillis = waitedMillis;
  }

  /** Adds one OCR call and its duration. */
  void ocr(long nanos) {
    attempts++;
    ocrNanos += nanos;
  }

  void match(long nanos) {
    matchNanos += nanos;
  }

  void persist(long nanos) {
    persistNanos += nanos;
  }

  /** Sets how the pass ended: a row status, {@link #RESULT_RELEASED} or {@link #RESULT_SKIPPED}. */
  void result(String value) {
    this.result = value == null ? RESULT_SKIPPED : value;
  }

  String result() {
    return result;
  }

  int attempts() {
    return attempts;
  }

  /** The log line of the pass. */
  String line() {
    return "inbox-timing doc=" + id + " pass=" + pass + " queue_ms=" + queueMillis + " ocr_ms="
        + millis(ocrNanos) + " attempts=" + attempts + " match_ms=" + millis(matchNanos)
        + " persist_ms=" + millis(persistNanos) + " result=" + result;
  }

  private static long millis(long nanos) {
    return TimeUnit.NANOSECONDS.toMillis(nanos);
  }
}
