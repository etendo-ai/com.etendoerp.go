/*
 *************************************************************************
 * The contents of this file are subject to the Etendo License
 * (the "License"), you may not use this file except in compliance
 * with the License.
 * You may obtain a copy of the License at
 * https://github.com/etendosoftware/etendo_core/blob/main/legal/Etendo_license.txt
 * Software distributed under the License is distributed on an
 * "AS IS" basis, WITHOUT WARRANTY OF ANY KIND, either express or
 * implied. See the License for the specific language governing rights
 * and limitations under the License.
 * All portions are Copyright (C) 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 *************************************************************************
 */
package com.etendoerp.go.schemaforge;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The per-pass timing line of the invoice inbox (ETP-6615), which operators grep and parse.
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxPassTiming
 */
class InvoiceInboxPassTimingTest {

  private static long ms(long millis) {
    return TimeUnit.MILLISECONDS.toNanos(millis);
  }

  @Test
  @DisplayName("a pass that read, matched and persisted prints every field in the documented order")
  void fullLine() {
    InvoiceInboxPassTiming timing = new InvoiceInboxPassTiming("DOC1");
    timing.claimed(2, 1500);
    timing.ocr(ms(4200));
    timing.match(ms(310));
    timing.persist(ms(55));
    timing.result("PENDING_REVIEW");

    assertEquals("inbox-timing doc=DOC1 pass=2 queue_ms=1500 ocr_ms=4200 attempts=1 match_ms=310"
        + " persist_ms=55 result=PENDING_REVIEW", timing.line());
  }

  @Test
  @DisplayName("a pass that never got claimed prints the unknown queue and a released result")
  void unclaimedDefaults() {
    assertEquals("inbox-timing doc=D pass=0 queue_ms=-1 ocr_ms=0 attempts=0 match_ms=0 persist_ms=0"
        + " result=released", new InvoiceInboxPassTiming("D").line());
  }

  @Test
  @DisplayName("OCR calls add up: attempts counts them and ocr_ms sums them")
  void ocrAccumulates() {
    InvoiceInboxPassTiming timing = new InvoiceInboxPassTiming("D");
    timing.ocr(ms(100));
    timing.ocr(ms(250));

    assertEquals(2, timing.attempts());
    assertEquals("inbox-timing doc=D pass=0 queue_ms=-1 ocr_ms=350 attempts=2 match_ms=0 persist_ms=0"
        + " result=released", timing.line());
  }

  @Test
  @DisplayName("nanoseconds are truncated to whole milliseconds")
  void truncatesToMillis() {
    InvoiceInboxPassTiming timing = new InvoiceInboxPassTiming("D");
    timing.match(1_999_999L);
    timing.persist(999_999L);

    assertEquals("inbox-timing doc=D pass=0 queue_ms=-1 ocr_ms=0 attempts=0 match_ms=1 persist_ms=0"
        + " result=released", timing.line());
  }

  @Test
  @DisplayName("a null result is printed as skipped; the named results keep their text")
  void results() {
    InvoiceInboxPassTiming timing = new InvoiceInboxPassTiming("D");
    assertEquals("released", timing.result());
    timing.result(null);
    assertEquals(InvoiceInboxPassTiming.RESULT_SKIPPED, timing.result());
    timing.result("ERROR");
    assertEquals("ERROR", timing.result());
    assertEquals("released", InvoiceInboxPassTiming.RESULT_RELEASED);
    assertEquals("skipped", InvoiceInboxPassTiming.RESULT_SKIPPED);
  }
}
