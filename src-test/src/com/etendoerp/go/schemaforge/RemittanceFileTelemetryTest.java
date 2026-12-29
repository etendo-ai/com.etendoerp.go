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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.openbravo.model.ad.system.Client;
import org.openbravo.module.remittance.Remittance;

import com.etendoerp.go.schemaforge.telemetry.NeoInternalTenant;
import com.etendoerp.go.schemaforge.telemetry.NeoTelemetryEvents;
import com.etendoerp.go.schemaforge.telemetry.NeoTelemetryIdentity;
import com.etendoerp.go.schemaforge.telemetry.NeoTelemetryService;

/**
 * Unit tests for {@link RemittanceFileTelemetry}, {@code backend_remittance_file_generated}, sent
 * on every download of the SEPA file (ETP-6247: the file is never stored): the properties in their
 * stable order (account, direction AR/AP, distinct invoices, channel, flag), {@code role_groups}
 * only when there are groups, the event never throwing into the action, and the identity
 * ({@code ad_user_id}, ...) captured on the calling thread and carried by the event emitted on the
 * sender thread, which has no session (ETP-6228). {@code NeoTelemetryServiceTest} specifies how
 * the service sanitizes them.
 *
 * <p>A class of its own: {@code RemittanceFileTelemetry} is a new production class.
 *
 * @covers com.etendoerp.go.schemaforge.RemittanceFileTelemetry
 */
class RemittanceFileTelemetryTest {

  private static final String CLIENT_ID = "CLIENT-1";

  @AfterEach
  void tearDown() throws Exception {
    RemittanceFileTelemetry.setTelemetryService(null);
    resetInternal();
  }

  @Test
  void thePropertiesOfACollectionCarryTheRoleGroups() {
    Map<String, Object> properties = RemittanceFileTelemetry.properties("CLIENT-1", true, 7,
        "ui", List.of("finance"), "B2B");

    assertEquals(List.of("account_id", "direction", "invoice_count", "channel", "flag_enabled",
        "role_groups", "scheme"), List.copyOf(properties.keySet()));
    assertEquals("CLIENT-1", properties.get("account_id"));
    assertEquals("AR", properties.get("direction"));
    assertEquals(7, properties.get("invoice_count"));
    assertEquals("ui", properties.get("channel"));
    assertEquals(true, properties.get("flag_enabled"));
    assertEquals(List.of("finance"), properties.get("role_groups"));
    assertEquals("B2B", properties.get("scheme"));
    assertFalse(properties.containsKey("is_regeneration"), "there is nothing to regenerate");
  }

  @Test
  void aPaymentIsApAndAnEmptyRoleGroupsIsLeftOff() {
    Map<String, Object> properties = RemittanceFileTelemetry.properties("CLIENT-1", false, 0,
        "mcp", List.of(), "SCT");

    assertEquals("AP", properties.get("direction"));
    assertEquals("SCT", properties.get("scheme"));
    assertFalse(properties.containsKey("role_groups"));
    assertFalse(RemittanceFileTelemetry.properties("C", true, 1, "ui", null, "CORE")
        .containsKey("role_groups"));
  }

  @Test
  void theSchemeIsOmittedWhenUnknown() {
    assertFalse(RemittanceFileTelemetry.properties("C", true, 1, "ui", null, null)
        .containsKey("scheme"));
  }

  /** A payment is SCT; a collection carries the remittance's CORE/B2B; unreadable is omitted. */
  @Test
  void theSchemeSentIsDerivedFromTheRemittance() throws Exception {
    assertEquals("SCT", emittedProperties(remittanceWithScheme(null), false, false).get("scheme"));
    assertEquals("CORE", emittedProperties(remittanceWithScheme("CORE"), true, false)
        .get("scheme"));
    assertEquals("B2B", emittedProperties(remittanceWithScheme("B2B"), true, false)
        .get("scheme"));
    Remittance unreadable = remittanceWithScheme(null);
    when(unreadable.get("directDebitScheme")).thenThrow(new IllegalStateException("boom"));
    assertFalse(emittedProperties(unreadable, true, false).containsKey("scheme"));
  }

  /** {@code internal} is resolved on the sender thread, from the tenant cache, as sent. */
  @Test
  void internalIsResolvedAsTheTenantCacheSays() throws Exception {
    assertEquals(true, emittedProperties(remittanceWithScheme("CORE"), true, true)
        .get("internal"));
    assertEquals(false, emittedProperties(remittanceWithScheme("CORE"), true, false)
        .get("internal"));
  }

  private static Remittance remittanceWithScheme(String scheme) {
    Client client = mock(Client.class);
    when(client.getId()).thenReturn(CLIENT_ID);
    Remittance remittance = mock(Remittance.class);
    when(remittance.getClient()).thenReturn(client);
    when(remittance.get("directDebitScheme")).thenReturn(scheme);
    return remittance;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> emittedProperties(Remittance remittance, boolean collection,
      boolean internal) throws Exception {
    resetInternal();
    if (internal) {
      ((java.util.Set<String>) internalField("INTERNAL_TRUE")).add(CLIENT_ID);
    } else {
      ((Map<String, Long>) internalField("INTERNAL_UNTIL")).put(CLIENT_ID, Long.MAX_VALUE);
    }
    NeoTelemetryService service = mock(NeoTelemetryService.class);
    RemittanceFileTelemetry.setTelemetryService(service);
    AtomicReference<Map<String, Object>> sent = new AtomicReference<>();
    CountDownLatch emitted = new CountDownLatch(1);
    doAnswer(invocation -> {
      sent.set(new java.util.LinkedHashMap<>((Map<String, Object>) invocation.getArgument(1)));
      emitted.countDown();
      return null;
    }).when(service).emit(eq(NeoTelemetryEvents.BACKEND_REMITTANCE_FILE_GENERATED), anyMap(),
        eq(CLIENT_ID));

    RemittanceFileTelemetry.fileDownloaded(remittance, collection, 1);

    assertTrue(emitted.await(5, TimeUnit.SECONDS), "the event was never emitted");
    return sent.get();
  }

  private static Object internalField(String name) throws Exception {
    java.lang.reflect.Field field = NeoInternalTenant.class.getDeclaredField(name);
    field.setAccessible(true);
    return field.get(null);
  }

  private static void resetInternal() throws Exception {
    java.lang.reflect.Method reset = NeoInternalTenant.class.getDeclaredMethod("resetForTests");
    reset.setAccessible(true);
    reset.invoke(null);
  }

  /** Telemetry is best effort: a remittance that cannot be read never fails the download. */
  @Test
  void fileDownloadedNeverThrows() {
    Remittance broken = Mockito.mock(Remittance.class);
    Mockito.when(broken.getClient()).thenThrow(new IllegalStateException("detached"));

    assertDoesNotThrow(() -> RemittanceFileTelemetry.fileDownloaded(broken, true, 1));
  }

  /**
   * The sender thread has no session: the identity is captured through the service on the calling
   * thread and is the one the emitted event carries, so it has an {@code ad_user_id}.
   */
  @Test
  void theIdentityCapturedOnTheCallingThreadIsTheOneTheEventCarries() throws Exception {
    NeoTelemetryService service = mock(NeoTelemetryService.class);
    RemittanceFileTelemetry.setTelemetryService(service);
    NeoTelemetryIdentity identity = new NeoTelemetryIdentity("U1", CLIENT_ID, "OWNER",
        "productive");
    AtomicReference<Thread> capturedOn = new AtomicReference<>();
    AtomicReference<Thread> emittedOn = new AtomicReference<>();
    AtomicReference<NeoTelemetryIdentity> seen = new AtomicReference<>();
    CountDownLatch emitted = new CountDownLatch(1);
    when(service.captureIdentity(CLIENT_ID, null)).thenAnswer(invocation -> {
      capturedOn.set(Thread.currentThread());
      return identity;
    });
    doAnswer(invocation -> {
      emittedOn.set(Thread.currentThread());
      seen.set(NeoTelemetryIdentity.handedOff());
      emitted.countDown();
      return null;
    }).when(service).emit(eq(NeoTelemetryEvents.BACKEND_REMITTANCE_FILE_GENERATED), anyMap(),
        eq(CLIENT_ID));
    Client client = mock(Client.class);
    when(client.getId()).thenReturn(CLIENT_ID);
    Remittance remittance = mock(Remittance.class);
    when(remittance.getClient()).thenReturn(client);

    RemittanceFileTelemetry.fileDownloaded(remittance, true, 3);

    assertTrue(emitted.await(5, TimeUnit.SECONDS), "the event was never emitted");
    assertSame(Thread.currentThread(), capturedOn.get());
    assertNotSame(Thread.currentThread(), emittedOn.get());
    assertSame(identity, seen.get());
    assertEquals("U1", seen.get().toProperties().get("ad_user_id"));
  }
}
