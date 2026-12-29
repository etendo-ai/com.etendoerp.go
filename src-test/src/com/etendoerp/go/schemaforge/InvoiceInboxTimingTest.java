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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;

import org.hibernate.Session;
import org.hibernate.query.NativeQuery;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.openbravo.dal.service.OBDal;

/**
 * The processing-time clock helper of the invoice inbox (ETP-6615): the unit conversions, the
 * "all three or nothing" shape of the measures, the review statement that must carry
 * {@code review_seconds IS NOT NULL} (the Postgres {@code LEAST} trap), and the freeze that never
 * throws into a confirmation that already committed. What those statements do to a real row is in
 * {@code InvoiceInboxTimingIntegrationTest}.
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxTiming
 */
class InvoiceInboxTimingTest {

  private MockedStatic<OBDal> dalStatic;
  private OBDal dal;
  private Session session;

  @BeforeEach
  void setUp() {
    dal = mock(OBDal.class);
    session = mock(Session.class);
    when(dal.getSession()).thenReturn(session);
    dalStatic = mockStatic(OBDal.class);
    dalStatic.when(OBDal::getInstance).thenReturn(dal);
  }

  @AfterEach
  void tearDown() {
    dalStatic.close();
  }

  @Test
  @DisplayName("milliseconds become seconds to the millisecond, and a measured double is rounded HALF_UP to 3 decimals")
  void conversions() {
    assertEquals(0, new BigDecimal("41.230").compareTo(InvoiceInboxTiming.secondsOfMillis(41230)));
    assertEquals(0, BigDecimal.ZERO.compareTo(InvoiceInboxTiming.secondsOfMillis(0)));
    assertEquals(0, new BigDecimal("0.001").compareTo(InvoiceInboxTiming.secondsOfMillis(1)));
    assertEquals(new BigDecimal("1.235"), InvoiceInboxTiming.measuredSeconds(1.2345));
    assertEquals(new BigDecimal("0.000"), InvoiceInboxTiming.measuredSeconds(0d));
    assertEquals(new BigDecimal("600.000"), InvoiceInboxTiming.measuredSeconds(600d));
  }

  @Test
  @DisplayName("the measures are known only when all three are: NONE and any partial set are not measured")
  void timesAreMeasuredOnlyWhenComplete() {
    BigDecimal one = BigDecimal.ONE;

    assertFalse(InvoiceInboxTiming.Times.NONE.measured());
    assertFalse(new InvoiceInboxTiming.Times(null, one, one).measured());
    assertFalse(new InvoiceInboxTiming.Times(one, null, one).measured());
    assertFalse(new InvoiceInboxTiming.Times(one, one, null).measured());
    InvoiceInboxTiming.Times full = new InvoiceInboxTiming.Times(one, BigDecimal.TEN, one);
    assertTrue(full.measured());
    assertSame(one, full.extraction());
    assertSame(BigDecimal.TEN, full.review());
    assertSame(one, full.processing());
  }

  @Test
  @DisplayName("the limits are the plan's: 300 s panel report, 600 s upload and confirm share, 600 s server, 4 h ceiling")
  void theLimits() {
    assertEquals(300_000L, InvoiceInboxTiming.MAX_PANEL_MS);
    assertEquals(600_000L, InvoiceInboxTiming.MAX_UPLOAD_MS);
    assertEquals(600_000L, InvoiceInboxTiming.MAX_SHARE_MS);
    assertEquals(600d, InvoiceInboxTiming.MAX_SERVER_CONFIRM_SECONDS);
    assertEquals(14_400, InvoiceInboxTiming.REVIEW_CEILING_SECONDS);
  }

  @Test
  @DisplayName("the stop fragment guards a clock step and a NULL start; the start fragment uses the database clock")
  void theFragments() {
    assertTrue(InvoiceInboxTiming.STOP_EXTRACTION.contains("GREATEST(0,"));
    assertTrue(InvoiceInboxTiming.STOP_EXTRACTION.contains("now() - extraction_started"));
    assertTrue(InvoiceInboxTiming.STOP_EXTRACTION.contains("extraction_started = NULL"));
    assertFalse(InvoiceInboxTiming.STOP_EXTRACTION.toLowerCase().contains("updated"),
        "UPDATED is never touched by a time write");
    assertEquals("extraction_started = now()", InvoiceInboxTiming.START_EXTRACTION);
  }

  @SuppressWarnings({ "unchecked", "rawtypes" })
  private NativeQuery fakeQuery() {
    NativeQuery query = mock(NativeQuery.class);
    when(session.createNativeQuery(anyString())).thenReturn(query);
    when(query.setParameter(anyString(), org.mockito.ArgumentMatchers.any())).thenReturn(query);
    when(query.setParameterList(anyString(), org.mockito.ArgumentMatchers.any(Object[].class)))
        .thenReturn(query);
    return query;
  }

  @Test
  @DisplayName("the review statement is conditioned on a measured row, on the open states, and capped with LEAST")
  @SuppressWarnings({ "unchecked", "rawtypes" })
  void theReviewStatementIsGuarded() {
    NativeQuery query = fakeQuery();
    when(query.executeUpdate()).thenReturn(1);

    int updated = InvoiceInboxTiming.addReview("ID1", new String[] { "C1" }, new BigDecimal("5"));

    assertEquals(1, updated);
    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    verify(session).createNativeQuery(sql.capture());
    String statement = sql.getValue();
    assertTrue(statement.contains("LEAST(review_seconds + :seconds, 14400)"), statement);
    assertTrue(statement.contains("review_seconds IS NOT NULL"),
        "GREATEST/LEAST ignore NULLs: a legacy row would become 14400 without this: " + statement);
    assertTrue(statement.contains("status IN ('PROCESSING','PENDING_REVIEW','READY','ERROR')"),
        statement);
    assertTrue(statement.contains("ad_client_id IN (:clients)"), statement);
    assertFalse(statement.toLowerCase().contains("updated ="), "UPDATED stays as it is");
    verify(dal, never()).commitAndClose();
  }

  @Test
  @DisplayName("the freeze answers the three values it wrote, as BigDecimals, and commits its own transaction")
  @SuppressWarnings({ "unchecked", "rawtypes" })
  void theFreezeAnswersWhatItWrote() {
    NativeQuery query = fakeQuery();
    when(query.uniqueResult()).thenReturn(new Object[] { new BigDecimal("12.5"), 7.5d, "20.0" });

    InvoiceInboxTiming.Times times = InvoiceInboxTiming.freezeAtConfirm("ROW", new BigDecimal("3"));

    assertTrue(times.measured());
    assertEquals(0, new BigDecimal("12.5").compareTo(times.extraction()));
    assertEquals(0, new BigDecimal("7.5").compareTo(times.review()));
    assertEquals(0, new BigDecimal("20.0").compareTo(times.processing()));
    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    verify(session).createNativeQuery(sql.capture());
    assertTrue(sql.getValue().contains("status = 'CONFIRMED' AND processing_seconds IS NULL"),
        sql.getValue());
    assertTrue(sql.getValue().contains(
        "processing_seconds = extraction_seconds + review_seconds + :seconds"), sql.getValue());
    verify(dal).commitAndClose();
  }

  @Test
  @DisplayName("a freeze that wrote nothing (already frozen, not confirmed) answers NONE")
  @SuppressWarnings({ "unchecked", "rawtypes" })
  void aFreezeThatWroteNothingAnswersNone() {
    NativeQuery query = fakeQuery();
    when(query.uniqueResult()).thenReturn(null);

    assertSame(InvoiceInboxTiming.Times.NONE,
        InvoiceInboxTiming.freezeAtConfirm("ROW", BigDecimal.ONE));
  }

  @Test
  @DisplayName("a legacy row (NULL columns) freezes to NULLs: the answer is not measured, never zeros")
  @SuppressWarnings({ "unchecked", "rawtypes" })
  void aLegacyRowFreezesToNulls() {
    NativeQuery query = fakeQuery();
    when(query.uniqueResult()).thenReturn(new Object[] { null, null, null });

    InvoiceInboxTiming.Times times = InvoiceInboxTiming.freezeAtConfirm("ROW", BigDecimal.ONE);

    assertFalse(times.measured());
    assertNull(times.extraction());
    assertNull(times.review());
    assertNull(times.processing());
  }

  @Test
  @DisplayName("a freeze that fails never throws: NONE, the transaction rolled back, and a failing rollback is contained")
  @SuppressWarnings({ "unchecked", "rawtypes" })
  void aFailingFreezeNeverThrows() {
    NativeQuery query = fakeQuery();
    when(query.uniqueResult()).thenThrow(new IllegalStateException("db down"));

    InvoiceInboxTiming.Times times = InvoiceInboxTiming.freezeAtConfirm("ROW", BigDecimal.ONE);

    assertSame(InvoiceInboxTiming.Times.NONE, times);
    verify(dal).rollbackAndClose();

    doThrow(new IllegalStateException("no session")).when(dal).rollbackAndClose();
    assertDoesNotThrow(() -> InvoiceInboxTiming.freezeAtConfirm("ROW", BigDecimal.ONE),
        "contract: the confirmation is already committed");
  }
}
