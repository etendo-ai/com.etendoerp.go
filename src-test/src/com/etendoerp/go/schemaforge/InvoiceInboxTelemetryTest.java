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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

import java.math.BigDecimal;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.etendoerp.go.schemaforge.telemetry.NeoTelemetryEvents;
import com.etendoerp.go.schemaforge.telemetry.NeoTelemetryIdentity;
import com.etendoerp.go.schemaforge.telemetry.NeoTelemetryService;

/**
 * The KPI event of a confirmed inbox document: {@code adjusted} and {@code account_id} only (never a
 * record identifier), sent on a background thread through a seam, and a failing send never reaches
 * the request.
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxTelemetry
 */
class InvoiceInboxTelemetryTest {

  @BeforeEach
  void startFromAQuietSender() throws Exception {
    // events queued by other test classes (the confirm tests send with no seam) must not leak in
    awaitSenderIdle();
    InvoiceInboxTelemetry.setTelemetryService(null);
    awaitSenderIdle();
  }

  @AfterEach
  void restoreTheRuntimeService() throws Exception {
    awaitSenderIdle();
    InvoiceInboxTelemetry.setTelemetryService(null);
    assertFalse(InvoiceInboxTelemetry.properties(false, null).isEmpty());
  }

  /** Waits until the static single-thread sender has nothing queued or running (events drained). */
  private static void awaitSenderIdle() throws Exception {
    java.lang.reflect.Field sender = InvoiceInboxTelemetry.class.getDeclaredField("SENDER");
    sender.setAccessible(true);
    java.util.concurrent.ThreadPoolExecutor executor =
        (java.util.concurrent.ThreadPoolExecutor) sender.get(null);
    long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
    while ((!executor.getQueue().isEmpty() || executor.getActiveCount() > 0)
        && System.nanoTime() < deadline) {
      Thread.yield();
    }
  }

  @Test
  @DisplayName("the properties are the adjusted flag and the account; no account, no account_id")
  void theProperties() {
    Map<String, Object> withAccount = InvoiceInboxTelemetry.properties(true, "CLIENT-1");
    Map<String, Object> withoutAccount = InvoiceInboxTelemetry.properties(false, null);

    assertEquals(Map.of("account_id", "CLIENT-1", "adjusted", true), withAccount);
    assertEquals(Map.of("adjusted", false), withoutAccount);
  }

  private static InvoiceInboxTiming.Times times(String extraction, String review, String processing) {
    return new InvoiceInboxTiming.Times(new BigDecimal(extraction), new BigDecimal(review),
        new BigDecimal(processing));
  }

  @Test
  @DisplayName("the three times are Doubles rounded HALF_UP to one decimal, next to adjusted and the account")
  void theTimesAreRoundedToOneDecimal() {
    Map<String, Object> properties = InvoiceInboxTelemetry.properties(true, "CLIENT-1",
        times("12.34", "30.05", "42.39"));

    assertEquals(Map.of("account_id", "CLIENT-1", "adjusted", true, "extraction_seconds", 12.3,
        "review_seconds", 30.1, "processing_seconds", 42.4), properties);
    for (String key : new String[] { "extraction_seconds", "review_seconds", "processing_seconds" }) {
      assertTrue(properties.get(key) instanceof Double, key + " is a Double");
    }
    assertEquals(0.1, InvoiceInboxTelemetry.properties(false, null, times("0.05", "0.05", "0.05"))
        .get("review_seconds"));
    assertEquals(0.0, InvoiceInboxTelemetry.properties(false, null, times("0.04", "0.04", "0.04"))
        .get("review_seconds"));
  }

  @Test
  @DisplayName("an event without measures (NONE or null) carries no time keys at all, never zeros")
  void noMeasuresNoKeys() {
    assertEquals(Map.of("account_id", "CLIENT-1", "adjusted", false),
        InvoiceInboxTelemetry.properties(false, "CLIENT-1", InvoiceInboxTiming.Times.NONE));
    assertEquals(Map.of("adjusted", false),
        InvoiceInboxTelemetry.properties(false, null, (InvoiceInboxTiming.Times) null));
  }

  @Test
  @DisplayName("all three or none: a partial set omits every time, the extraction alone is never sent")
  void aPartialSetIsOmittedWhole() {
    BigDecimal one = BigDecimal.ONE;
    InvoiceInboxTiming.Times[] partial = {
        new InvoiceInboxTiming.Times(one, one, null),
        new InvoiceInboxTiming.Times(one, null, one),
        new InvoiceInboxTiming.Times(null, one, one),
        new InvoiceInboxTiming.Times(one, null, null) };

    for (InvoiceInboxTiming.Times times : partial) {
      assertEquals(Map.of("adjusted", true),
          InvoiceInboxTelemetry.properties(true, null, times));
    }
  }

  @Test
  @DisplayName("each value must be within 0-86400 seconds; one out of range omits all three")
  void anOutOfRangeValueOmitsAllThree() {
    String[][] outOfRange = {
        { "-0.1", "10", "10" }, { "10", "-1", "10" }, { "10", "10", "-0.001" },
        { "86400.1", "10", "10" }, { "10", "86401", "10" }, { "10", "10", "999999" },
        { "1e30", "1", "1" } };

    for (String[] values : outOfRange) {
      Map<String, Object> properties = InvoiceInboxTelemetry.properties(true, "CLIENT-1",
          times(values[0], values[1], values[2]));

      assertEquals(Map.of("account_id", "CLIENT-1", "adjusted", true), properties,
          String.join(",", values));
    }
  }

  @Test
  @DisplayName("0 and 86400 are inside the range: the boundaries are sent")
  void theBoundariesAreInside() {
    Map<String, Object> low = InvoiceInboxTelemetry.properties(false, null, times("0", "0", "0"));
    Map<String, Object> high = InvoiceInboxTelemetry.properties(false, null,
        times("86400", "86400", "86400"));

    assertEquals(0.0, low.get("processing_seconds"));
    assertEquals(86400.0, high.get("processing_seconds"));
    assertEquals(4, low.size(), "adjusted plus the three times");
    assertEquals(4, high.size());
  }

  @Test
  @DisplayName("documentConfirmed sends the measured times with the event, still once")
  @SuppressWarnings("unchecked")
  void theEventCarriesTheTimes() {
    NeoTelemetryService service = mock(NeoTelemetryService.class);
    InvoiceInboxTelemetry.setTelemetryService(service);

    InvoiceInboxTelemetry.documentConfirmed(false, "CLIENT-1", times("10", "20.04", "30.04"));

    ArgumentCaptor<Map<String, ?>> properties = ArgumentCaptor.forClass(Map.class);
    verify(service, timeout(5000)).emit(eq(NeoTelemetryEvents.BACKEND_INVOICE_INBOX_DOCUMENT_CONFIRMED),
        properties.capture(), eq("CLIENT-1"));
    assertEquals(Map.of("account_id", "CLIENT-1", "adjusted", false, "extraction_seconds", 10.0,
        "review_seconds", 20.0, "processing_seconds", 30.0), properties.getValue());
  }

  @Test
  @DisplayName("documentConfirmed emits the confirmed event once with adjusted and the tenant")
  @SuppressWarnings("unchecked")
  void emitsOnce() {
    NeoTelemetryService service = mock(NeoTelemetryService.class);
    InvoiceInboxTelemetry.setTelemetryService(service);

    InvoiceInboxTelemetry.documentConfirmed(true, "CLIENT-1", InvoiceInboxTiming.Times.NONE);

    ArgumentCaptor<Map<String, ?>> properties = ArgumentCaptor.forClass(Map.class);
    verify(service, timeout(5000)).emit(eq(NeoTelemetryEvents.BACKEND_INVOICE_INBOX_DOCUMENT_CONFIRMED),
        properties.capture(), eq("CLIENT-1"));
    assertEquals(Map.of("account_id", "CLIENT-1", "adjusted", true), properties.getValue());
    assertFalse(properties.getValue().containsKey("id"));
    assertEquals("backend_invoice_inbox_document_confirmed",
        NeoTelemetryEvents.BACKEND_INVOICE_INBOX_DOCUMENT_CONFIRMED);
  }

  @Test
  @DisplayName("the event carries the identity captured on the calling thread, handed to the sender")
  @SuppressWarnings("unchecked")
  void theEventCarriesTheIdentityCapturedOnTheCallingThread() throws Exception {
    NeoTelemetryService service = mock(NeoTelemetryService.class);
    NeoTelemetryIdentity identity = new NeoTelemetryIdentity("U1", "CLIENT-1", "OWNER-A", "demo");
    java.util.concurrent.atomic.AtomicReference<Thread> captureThread =
        new java.util.concurrent.atomic.AtomicReference<>();
    java.util.concurrent.atomic.AtomicReference<Thread> emitThread =
        new java.util.concurrent.atomic.AtomicReference<>();
    java.util.concurrent.atomic.AtomicReference<NeoTelemetryIdentity> handedOff =
        new java.util.concurrent.atomic.AtomicReference<>();
    CountDownLatch emitted = new CountDownLatch(1);
    org.mockito.Mockito.when(service.captureIdentity(any(), any())).thenAnswer(inv -> {
      captureThread.set(Thread.currentThread());
      return identity;
    });
    org.mockito.Mockito.doAnswer(inv -> {
      emitThread.set(Thread.currentThread());
      handedOff.set(NeoTelemetryIdentity.handedOff());
      emitted.countDown();
      return null;
    }).when(service).emit(any(), any(Map.class), any());
    InvoiceInboxTelemetry.setTelemetryService(service);

    InvoiceInboxTelemetry.documentConfirmed(true, "CLIENT-1", InvoiceInboxTiming.Times.NONE);

    assertTrue(emitted.await(5, TimeUnit.SECONDS));
    assertSame(Thread.currentThread(), captureThread.get());
    assertTrue(emitThread.get() != Thread.currentThread());
    assertSame(identity, handedOff.get());
  }

  @Test
  @DisplayName("a failing send does not throw into the caller and the next event is still sent")
  @SuppressWarnings("unchecked")
  void aFailingSendIsSwallowed() throws Exception {
    NeoTelemetryService service = mock(NeoTelemetryService.class);
    CountDownLatch first = new CountDownLatch(1);
    doThrow(new IllegalStateException("sink down")).doAnswer(inv -> {
      first.countDown();
      return null;
    }).when(service).emit(any(), any(Map.class), any());
    InvoiceInboxTelemetry.setTelemetryService(service);

    InvoiceInboxTelemetry.documentConfirmed(false, "CLIENT-1", InvoiceInboxTiming.Times.NONE);
    InvoiceInboxTelemetry.documentConfirmed(false, "CLIENT-1", InvoiceInboxTiming.Times.NONE);

    assertTrue(first.await(5, TimeUnit.SECONDS), "the sender survived the failure");
  }

  @Test
  @DisplayName("without the test seam the runtime service is built once (Mixpanel off) and the event is sent without throwing")
  @SuppressWarnings("unchecked")
  void theRuntimeServiceIsUsedWhenThereIsNoSeam() throws Exception {
    String enabledKey = "etendo.go.mixpanel.enabled";
    String previous = System.getProperty(enabledKey);
    System.setProperty(enabledKey, "false");
    try {
      InvoiceInboxTelemetry.setTelemetryService(null);
      java.lang.reflect.Field field = InvoiceInboxTelemetry.class
          .getDeclaredField("TELEMETRY_SERVICE");
      field.setAccessible(true);
      java.util.concurrent.atomic.AtomicReference<NeoTelemetryService> holder =
          (java.util.concurrent.atomic.AtomicReference<NeoTelemetryService>) field.get(null);

      InvoiceInboxTelemetry.documentConfirmed(false, "CLIENT-1", InvoiceInboxTiming.Times.NONE);

      // poll the holder (bounded): the executor's idle check is approximate, so idle != built
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (holder.get() == null && System.nanoTime() < deadline) {
        Thread.yield();
      }
      NeoTelemetryService built = holder.get();
      org.junit.jupiter.api.Assertions.assertNotNull(built, "the runtime service was built");
      InvoiceInboxTelemetry.documentConfirmed(true, null, InvoiceInboxTiming.Times.NONE);
      awaitSenderIdle();
      assertSame(built, holder.get(), "it is built once, the second event reuses it");
    } finally {
      if (previous == null) {
        System.clearProperty(enabledKey);
      } else {
        System.setProperty(enabledKey, previous);
      }
    }
  }

  @Test
  @DisplayName("when the queue is full the event is dropped and the caller is not told")
  @SuppressWarnings("unchecked")
  void aFullQueueDropsTheEvent() throws Exception {
    NeoTelemetryService service = mock(NeoTelemetryService.class);
    CountDownLatch release = new CountDownLatch(1);
    org.mockito.Mockito.doAnswer(inv -> {
      release.await(10, TimeUnit.SECONDS);
      return null;
    }).when(service).emit(any(), any(Map.class), any());
    InvoiceInboxTelemetry.setTelemetryService(service);
    try {
      // one event blocks the single sender, the next 1000 fill the queue, the rest is dropped
      org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> {
        for (int i = 0; i < 1100; i++) {
          InvoiceInboxTelemetry.documentConfirmed(false, "CLIENT-1", InvoiceInboxTiming.Times.NONE);
        }
      });
    } finally {
      release.countDown();
      // the queued events drain into this test's mock before the seam is reset
      awaitSenderIdle();
    }
  }
}
