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
 * All portions are Copyright (C) 2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */
package com.etendoerp.go.supportaccess;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Instant;

import org.hibernate.Session;
import org.hibernate.jdbc.ReturningWork;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.openbravo.dal.service.OBDal;

/**
 * Bulk revocation SQL of the support-access store.
 *
 * @covers com.etendoerp.go.supportaccess.JdbcSupportAccessStore
 */
class JdbcSupportAccessStoreTest {

  private static final Instant NOW = Instant.parse("2026-12-15T10:00:00Z");
  private static final String SESSION_SQL = "etgo_go_session";

  /** Runs revokeOpenAccessesOf with the close statement reporting {@code closed} rows. */
  private static int run(String operator, int closed, Connection connection) throws Exception {
    return run(operator, closed, connection, mock(PreparedStatement.class));
  }

  /** Same, with the statement the session revocation runs on handed in so it can be verified. */
  private static int run(String operator, int closed, Connection connection,
      PreparedStatement sessions) throws Exception {
    PreparedStatement close = mock(PreparedStatement.class);
    when(close.executeUpdate()).thenReturn(closed);
    when(connection.prepareStatement(anyString())).thenReturn(close);
    when(connection.prepareStatement(contains(SESSION_SQL))).thenReturn(sessions);
    try (MockedStatic<OBDal> dal = mockStatic(OBDal.class)) {
      OBDal obDal = mock(OBDal.class);
      Session session = mock(Session.class);
      dal.when(OBDal::getInstance).thenReturn(obDal);
      when(obDal.getSession()).thenReturn(session);
      when(session.doReturningWork(org.mockito.ArgumentMatchers.<ReturningWork<Integer>>any()))
          .thenAnswer(inv -> ((ReturningWork<Integer>) inv.getArgument(0)).execute(connection));
      return new JdbcSupportAccessStore().revokeOpenAccessesOf(operator, "ACTOR", NOW);
    }
  }

  @Test
  void revokingAUserWithNoOpenAccessDoesNotTouchSessions() throws Exception {
    Connection connection = mock(Connection.class);

    assertEquals(0, run("USER-1", 0, connection));

    verify(connection, times(1)).prepareStatement(anyString());
    verify(connection, never()).prepareStatement(contains(SESSION_SQL));
  }

  @Test
  void revokingAnOperatorWithOpenAccessesRevokesTheirSessions() throws Exception {
    Connection connection = mock(Connection.class);
    PreparedStatement sessions = mock(PreparedStatement.class);

    assertEquals(2, run("OP-1", 2, connection, sessions));

    verify(connection, times(2)).prepareStatement(anyString());
    verify(sessions).setString(1, SupportEndReason.REVOKED.getCode());
    verify(sessions).setTimestamp(2, Timestamp.from(NOW));
    verify(sessions).setString(3, "OP-1");
    verify(sessions).setString(4, "OP-1");
    verify(sessions).executeUpdate();
  }

  @Test
  void revokingTheRoleForEveryOperatorStillRevokesSessions() throws Exception {
    Connection connection = mock(Connection.class);
    PreparedStatement sessions = mock(PreparedStatement.class);

    assertEquals(1, run(null, 1, connection, sessions));

    verify(sessions).setString(1, SupportEndReason.REVOKED.getCode());
    verify(sessions).setTimestamp(2, Timestamp.from(NOW));
    verify(sessions).setString(3, null);
    verify(sessions).setString(4, null);
    verify(sessions).executeUpdate();
  }
}
