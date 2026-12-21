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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;

/**
 * {@link NeoMessageText} reads {@code AD_MESSAGE} without flushing the session, and never hides an
 * {@link Error} behind its catalog fallback (ETP-6634).
 *
 * <p>The bug: a refusal worded inside a DAL event observer runs while Hibernate flushes. The
 * lookup took its connection with {@code OBDal.getConnection()}, which flushes first, and the
 * nested flush ran the same observer again, recursively, until the stack overflowed, sometimes
 * inside the JDBC driver, leaving the pooled connection unusable for the whole server.
 *
 * @covers com.etendoerp.go.schemaforge.NeoMessageText
 */
public class NeoMessageTextTest {

  private static final String KEY = "ETGO_TestKeyWithoutCatalog";
  private static final String TRANSLATED = "Texto traducido";

  private MockedStatic<OBDal> obDal;
  private MockedStatic<OBContext> obContext;
  private OBDal dal;

  @Before
  public void setUp() {
    dal = mock(OBDal.class);
    obDal = Mockito.mockStatic(OBDal.class);
    obDal.when(OBDal::getInstance).thenReturn(dal);
    obContext = Mockito.mockStatic(OBContext.class);
  }

  @After
  public void tearDown() {
    obContext.close();
    obDal.close();
  }

  private void connectionAnswering(String text) throws SQLException {
    Connection connection = mock(Connection.class);
    PreparedStatement statement = mock(PreparedStatement.class);
    ResultSet resultSet = mock(ResultSet.class);
    when(dal.getConnection(false)).thenReturn(connection);
    when(connection.prepareStatement(anyString())).thenReturn(statement);
    when(statement.executeQuery()).thenReturn(resultSet);
    when(resultSet.next()).thenReturn(true);
    when(resultSet.getString(1)).thenReturn(text);
  }

  @Test
  public void readsTheMessageWithoutFlushingTheSession() throws SQLException {
    connectionAnswering(TRANSLATED);

    assertEquals(TRANSLATED, NeoMessageText.text(KEY, "es_ES"));

    verify(dal).getConnection(false);
    verify(dal, never()).getConnection();
    verify(dal, never()).getConnection(true);
    verify(dal, never()).flush();
  }

  @Test
  public void anErrorWrappedInTheFailureIsRethrown() {
    StackOverflowError overflow = new StackOverflowError();
    // Weld hands an observer's Error back inside a RuntimeException.
    when(dal.getConnection(anyBoolean()))
        .thenThrow(new IllegalStateException("observer", overflow));
    try {
      NeoMessageText.text(KEY, "es_ES");
      fail("the StackOverflowError must not be swallowed");
    } catch (StackOverflowError e) {
      assertSame(overflow, e);
    }
  }

  @Test
  public void anOrdinaryFailureStillFallsBackToTheKey() {
    when(dal.getConnection(anyBoolean())).thenThrow(new IllegalStateException("no session"));

    assertEquals(KEY, NeoMessageText.text(KEY, "es_ES"));
  }

  @Test
  public void aCyclicCauseChainEndsTheWalk() {
    RuntimeException first = new RuntimeException("first");
    RuntimeException second = new RuntimeException("second", first);
    first.initCause(second);
    when(dal.getConnection(anyBoolean())).thenThrow(first);

    // No Error in the cycle: the walk ends and the text falls back to the key.
    assertEquals(KEY, NeoMessageText.text(KEY, "es_ES"));
  }

  @Test
  public void anErrorDeepInTheChainIsTheOneRethrown() {
    OutOfMemoryError oom = new OutOfMemoryError("test");
    RuntimeException failure =
        new RuntimeException("outer", new IllegalStateException("inner", oom));
    try {
      NeoMessageText.rethrowIfError(failure);
      fail("the OutOfMemoryError must be rethrown");
    } catch (OutOfMemoryError e) {
      assertSame(oom, e);
    }
  }
}
