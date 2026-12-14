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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Map;

import org.hibernate.FlushMode;
import org.hibernate.Session;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.InOrder;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.openbravo.dal.core.SessionHandler;
import org.openbravo.erpCommon.utility.OBMessageUtils;

/**
 * The keyed constructors of {@link MessageKeyedException} read {@code AD_MESSAGE} under a
 * {@code MANUAL} flush mode, restored afterwards, so building the exception inside a DAL event
 * observer cannot start a flush nested in the running one (ETP-6634).
 *
 * @covers com.etendoerp.go.schemaforge.MessageKeyedException
 */
public class MessageKeyedExceptionTest {

  private static final String KEY = "ETGO_SomeRefusal";
  private static final String TEXT = "Some refusal";

  private MockedStatic<SessionHandler> sessionHandler;
  private MockedStatic<OBMessageUtils> messageUtils;
  private Session session;

  @Before
  public void setUp() {
    sessionHandler = Mockito.mockStatic(SessionHandler.class);
    messageUtils = Mockito.mockStatic(OBMessageUtils.class);
    session = mock(Session.class);
    SessionHandler handler = mock(SessionHandler.class);
    when(handler.getSession()).thenReturn(session);
    when(session.getHibernateFlushMode()).thenReturn(FlushMode.AUTO);
    sessionHandler.when(SessionHandler::getInstance).thenReturn(handler);
  }

  @After
  public void tearDown() {
    messageUtils.close();
    sessionHandler.close();
  }

  @Test
  public void theMessageIsReadUnderManualFlushAndTheModeRestored() {
    sessionHandler.when(SessionHandler::isSessionHandlerPresent).thenReturn(true);
    messageUtils.when(() -> OBMessageUtils.messageBD(KEY)).thenReturn(TEXT);

    MessageKeyedException refusal = new MessageKeyedException(KEY);

    assertEquals(TEXT, refusal.getMessage());
    assertEquals(KEY, refusal.getMessageKey());
    InOrder order = inOrder(session);
    order.verify(session).setHibernateFlushMode(FlushMode.MANUAL);
    order.verify(session).setHibernateFlushMode(FlushMode.AUTO);
  }

  @Test
  public void theFlushModeIsRestoredWhenTheReadFails() {
    sessionHandler.when(SessionHandler::isSessionHandlerPresent).thenReturn(true);
    IllegalStateException failure = new IllegalStateException("read failed");
    messageUtils.when(() -> OBMessageUtils.messageBD(KEY)).thenThrow(failure);
    try {
      new MessageKeyedException(KEY);
      fail("the read failure propagates");
    } catch (IllegalStateException e) {
      assertSame(failure, e);
    }
    verify(session).setHibernateFlushMode(FlushMode.AUTO);
  }

  @Test
  public void withoutASessionTheMessageIsReadAsBefore() {
    sessionHandler.when(SessionHandler::isSessionHandlerPresent).thenReturn(false);
    messageUtils.when(() -> OBMessageUtils.messageBD(KEY)).thenReturn(TEXT);

    assertEquals(TEXT, new MessageKeyedException(KEY).getMessage());
    sessionHandler.verify(SessionHandler::getInstance, Mockito.never());
  }

  @Test
  public void theParameterisedConstructorReadsUnderManualFlushToo() {
    sessionHandler.when(SessionHandler::isSessionHandlerPresent).thenReturn(true);
    messageUtils.when(() -> OBMessageUtils.messageBD(KEY)).thenReturn("Field @field@");
    messageUtils.when(() -> OBMessageUtils.parseTranslation(any(String.class), any()))
        .thenReturn("Field Name");

    MessageKeyedException refusal = new MessageKeyedException(KEY, Map.of("field", "Name"));

    assertEquals("Field Name", refusal.getMessage());
    messageUtils.verify(
        () -> OBMessageUtils.parseTranslation("Field @field@", Map.of("field", "Name")));
    InOrder order = inOrder(session);
    order.verify(session).setHibernateFlushMode(FlushMode.MANUAL);
    order.verify(session).setHibernateFlushMode(FlushMode.AUTO);
  }
}
