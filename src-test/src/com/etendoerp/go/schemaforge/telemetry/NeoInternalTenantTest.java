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

package com.etendoerp.go.schemaforge.telemetry;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.openbravo.database.ExternalConnectionPool;

/**
 * Unit tests for {@link NeoInternalTenant}: the domain rule ({@code isInternalDomain}, default
 * list and system-property override) and the public entry
 * {@link NeoInternalTenant#isInternal(String)}, the one a sender
 * thread calls with no connection of its own (the Currency Conversion KPI): it opens its own pool
 * connection only when the tenant's answer is not cached, answers {@code false} without a pool or
 * when the owner cannot be read — without caching that answer — and caches {@code false} for the
 * TTL and {@code true} forever.
 *
 * <p>A class of its own: {@code NeoInternalTenant} was extracted from
 * {@code AccountingKpiTelemetry}. {@code AccountingKpiTelemetryTest} keeps the cases that go
 * through that class's own connection; the domain rule ({@code isInternalDomain}) and the TTL case
 * moved here, against the class that owns them. Everything runs on the test thread, so the
 * {@link ExternalConnectionPool} static mock applies.
 *
 * @covers com.etendoerp.go.schemaforge.telemetry.NeoInternalTenant
 */
public class NeoInternalTenantTest {

  private static final String CLIENT = "TENANT-INTERNAL-1";

  private MockedStatic<ExternalConnectionPool> poolStatic;

  @Before
  public void setUp() {
    NeoInternalTenant.resetForTests();
    poolStatic = mockStatic(ExternalConnectionPool.class);
  }

  @After
  public void tearDown() {
    poolStatic.close();
    NeoInternalTenant.resetForTests();
    System.clearProperty(NeoInternalTenant.PROP_INTERNAL_DOMAINS);
  }

  @Test
  public void aCachedAnswerOpensNoConnection() throws Exception {
    ExternalConnectionPool pool = poolWithOwner("owner@etendo.ai");
    poolStatic.when(ExternalConnectionPool::getInstance).thenReturn(pool);

    assertTrue(NeoInternalTenant.isInternal(CLIENT));
    assertTrue(NeoInternalTenant.isInternal(CLIENT));

    verify(pool, times(1)).getConnection();
  }

  @Test
  public void withoutAPoolTheAnswerIsFalseAndNotCached() throws Exception {
    poolStatic.when(ExternalConnectionPool::getInstance).thenReturn(null);

    assertFalse(NeoInternalTenant.isInternal(CLIENT));

    ExternalConnectionPool pool = poolWithOwner("owner@etendo.ai");
    poolStatic.when(ExternalConnectionPool::getInstance).thenReturn(pool);
    assertTrue("the no-pool answer must not have been cached", NeoInternalTenant.isInternal(CLIENT));
  }

  @Test
  public void aNullTenantIsNotInternalAndOpensNoConnection() throws Exception {
    ExternalConnectionPool pool = poolWithOwner("owner@etendo.ai");
    poolStatic.when(ExternalConnectionPool::getInstance).thenReturn(pool);

    assertFalse(NeoInternalTenant.isInternal(null));

    verify(pool, never()).getConnection();
  }

  @Test
  public void aFailedOwnerReadIsFalseAndNotCached() throws Exception {
    Connection broken = mock(Connection.class);
    when(broken.prepareStatement(anyString())).thenThrow(new SQLException("relation missing"));
    ExternalConnectionPool failing = mock(ExternalConnectionPool.class);
    when(failing.getConnection()).thenReturn(broken);
    poolStatic.when(ExternalConnectionPool::getInstance).thenReturn(failing);

    assertFalse(NeoInternalTenant.isInternal(CLIENT));
    verify(broken).close();

    ExternalConnectionPool pool = poolWithOwner("owner@etendo.ai");
    poolStatic.when(ExternalConnectionPool::getInstance).thenReturn(pool);
    assertTrue("the failed read must not have been cached", NeoInternalTenant.isInternal(CLIENT));
  }

  /** Moved from {@code AccountingKpiTelemetryTest}, now against the entry that owns the cache. */
  @Test
  public void aFalseAnswerIsReReadAfterItsTtlButATrueOneNever() throws Exception {
    ExternalConnectionPool external = poolWithOwner("owner@customer.com");
    poolStatic.when(ExternalConnectionPool::getInstance).thenReturn(external);
    assertFalse(NeoInternalTenant.isInternal(CLIENT));
    assertFalse(NeoInternalTenant.isInternal(CLIENT));
    verify(external, times(1)).getConnection();

    Map<String, Long> until = internalUntil();
    until.put(CLIENT, System.currentTimeMillis() - 1); // the 1 h TTL has elapsed
    ExternalConnectionPool internal = poolWithOwner("owner@etendo.ai");
    poolStatic.when(ExternalConnectionPool::getInstance).thenReturn(internal);
    assertTrue("false is re-read after the TTL", NeoInternalTenant.isInternal(CLIENT));

    until.put(CLIENT, 0L);
    assertTrue(NeoInternalTenant.isInternal(CLIENT));
    verify(internal, times(1)).getConnection();
  }

  // ── isInternalDomain (moved from AccountingKpiTelemetryTest) ───────────────────────────

  @Test
  public void isInternalDomainIsTrueForTheThreeDefaultDomains() {
    assertTrue(NeoInternalTenant.isInternalDomain("a@etendo.software"));
    assertTrue(NeoInternalTenant.isInternalDomain("a@etendo.ai"));
    assertTrue(NeoInternalTenant.isInternalDomain("  A@SmfConsulting.ES "));
  }

  @Test
  public void isInternalDomainIsFalseForLookalikesAndBlanks() {
    assertFalse(NeoInternalTenant.isInternalDomain("a@notetendo.ai"));
    assertFalse(NeoInternalTenant.isInternalDomain("a@etendo.ai.evil.com"));
    assertFalse(NeoInternalTenant.isInternalDomain("etendo.ai@gmail.com"));
    assertFalse(NeoInternalTenant.isInternalDomain("no-at-sign"));
    assertFalse(NeoInternalTenant.isInternalDomain(""));
    assertFalse(NeoInternalTenant.isInternalDomain(null));
  }

  @Test
  public void theSystemPropertyReplacesTheDefaultList() {
    System.setProperty(NeoInternalTenant.PROP_INTERNAL_DOMAINS, "corp.example, other.example");

    assertTrue(NeoInternalTenant.isInternalDomain("a@corp.example"));
    assertTrue(NeoInternalTenant.isInternalDomain("a@other.example"));
    assertFalse(NeoInternalTenant.isInternalDomain("a@etendo.ai"));
  }

  /** A pool whose connection answers the owner query with {@code ownerEmail}. */
  private static ExternalConnectionPool poolWithOwner(String ownerEmail) throws SQLException {
    ResultSet rs = mock(ResultSet.class);
    when(rs.next()).thenReturn(true);
    when(rs.getString(1)).thenReturn(ownerEmail);
    PreparedStatement ps = mock(PreparedStatement.class);
    when(ps.executeQuery()).thenReturn(rs);
    Connection conn = mock(Connection.class);
    when(conn.prepareStatement(anyString())).thenReturn(ps);
    ExternalConnectionPool pool = mock(ExternalConnectionPool.class);
    when(pool.getConnection()).thenReturn(conn);
    return pool;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Long> internalUntil() throws Exception {
    Field field = NeoInternalTenant.class.getDeclaredField("INTERNAL_UNTIL");
    field.setAccessible(true);
    return (Map<String, Long>) field.get(null);
  }
}
