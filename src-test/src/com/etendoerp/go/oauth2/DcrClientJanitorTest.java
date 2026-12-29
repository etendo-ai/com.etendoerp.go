/*
 *************************************************************************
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
 *************************************************************************
 */
package com.etendoerp.go.oauth2;

import static org.junit.Assert.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Savepoint;

import org.junit.Before;
import org.junit.Test;

/**
 * The DCR sweep runs at most once per interval and never breaks the registration that triggers it.
 *
 * @covers com.etendoerp.go.oauth2.DcrClientJanitor
 */
public class DcrClientJanitorTest {

  private Connection conn;
  private PreparedStatement ps;
  private Savepoint savepoint;

  @Before
  public void setUp() throws Exception {
    DcrClientJanitor.resetForTest();
    conn = mock(Connection.class);
    ps = mock(PreparedStatement.class);
    savepoint = mock(Savepoint.class);
    when(conn.setSavepoint()).thenReturn(savepoint);
    when(conn.prepareStatement(DcrClientJanitor.SQL_DEACTIVATE_STALE)).thenReturn(ps);
  }

  @Test
  public void sweepsOnceThenWaitsForTheInterval() throws Exception {
    when(ps.executeUpdate()).thenReturn(3);
    long now = 1_000_000L;

    assertEquals(3, DcrClientJanitor.sweepIfDue(conn, now));
    assertEquals(-1, DcrClientJanitor.sweepIfDue(conn, now + DcrClientJanitor.INTERVAL_MS - 1));
    assertEquals(3, DcrClientJanitor.sweepIfDue(conn, now + DcrClientJanitor.INTERVAL_MS));

    verify(ps, times(2)).executeUpdate();
  }

  @Test
  public void aFailingSweepRollsBackToItsSavepointAndDoesNotThrow() throws Exception {
    when(ps.executeUpdate()).thenThrow(new SQLException("boom"));

    assertEquals(-1, DcrClientJanitor.sweepIfDue(conn, 5_000_000L));

    verify(conn).rollback(savepoint);
    verify(conn, never()).rollback();
  }
}
