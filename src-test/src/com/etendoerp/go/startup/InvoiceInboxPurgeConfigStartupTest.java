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

package com.etendoerp.go.startup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.hibernate.Session;
import org.hibernate.query.NativeQuery;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.mockito.MockedStatic;
import org.openbravo.dal.service.OBDal;

/**
 * The Log Clean Up row of the discarded invoice inbox documents (ETP-6361): created once, only when
 * the table has no row, with the days and the clause of the purge.
 *
 * @covers com.etendoerp.go.startup.InvoiceInboxPurgeConfigStartup
 */
class InvoiceInboxPurgeConfigStartupTest {

  @Test
  @DisplayName("the SQL targets the inbox table and its discarded date, and is conditioned on the table having no row")
  void theSqlIsAdditiveAndIdempotent() {
    String sql = InvoiceInboxPurgeConfigStartup.INSERT_SQL;

    assertTrue(sql.contains("upper(t.tablename) = 'ETGO_INCOMING_DOCUMENT'"), sql);
    assertTrue(sql.contains("upper(c.columnname) = 'DISCARDED_AT'"), sql);
    assertTrue(sql.contains("NOT EXISTS (SELECT 1 FROM obulog_config o WHERE o.ad_table_id = t.ad_table_id)"), sql);
    assertTrue(sql.contains("o.obulog_config_id = :id"), sql);
    assertEquals(90, InvoiceInboxPurgeConfigStartup.DAYS);
    assertEquals("status = 'DISCARDED'", InvoiceInboxPurgeConfigStartup.WHERE_CLAUSE);
    assertEquals(32, InvoiceInboxPurgeConfigStartup.CONFIG_ID.length());
  }

  @Test
  @DisplayName("the pass runs the statement with the id, the days and the clause, then commits")
  void thePassInsertsAndCommits() {
    OBDal dal = mock(OBDal.class);
    Session session = mock(Session.class);
    @SuppressWarnings("unchecked")
    NativeQuery<Object> query = mock(NativeQuery.class);
    when(dal.getSession()).thenReturn(session);
    when(session.createNativeQuery(InvoiceInboxPurgeConfigStartup.INSERT_SQL)).thenReturn(query);
    when(query.setParameter(anyString(), org.mockito.ArgumentMatchers.any())).thenReturn(query);
    when(query.executeUpdate()).thenReturn(1);

    try (MockedStatic<OBDal> dalStatic = mockStatic(OBDal.class)) {
      dalStatic.when(OBDal::getInstance).thenReturn(dal);

      new InvoiceInboxPurgeConfigStartup().runPass();
    }

    verify(query).setParameter("id", InvoiceInboxPurgeConfigStartup.CONFIG_ID);
    verify(query).setParameter("days", 90);
    verify(query).setParameter("where", "status = 'DISCARDED'");
    InOrder order = inOrder(query, dal);
    order.verify(query).executeUpdate();
    order.verify(dal).commitAndClose();
  }

  @Test
  @DisplayName("a pass that finds the row already there still closes the transaction and fails nothing")
  void anExistingRowIsLeftAlone() {
    OBDal dal = mock(OBDal.class);
    Session session = mock(Session.class);
    @SuppressWarnings("unchecked")
    NativeQuery<Object> query = mock(NativeQuery.class);
    when(dal.getSession()).thenReturn(session);
    when(session.createNativeQuery(InvoiceInboxPurgeConfigStartup.INSERT_SQL)).thenReturn(query);
    when(query.setParameter(anyString(), org.mockito.ArgumentMatchers.any())).thenReturn(query);
    when(query.executeUpdate()).thenReturn(0);

    try (MockedStatic<OBDal> dalStatic = mockStatic(OBDal.class)) {
      dalStatic.when(OBDal::getInstance).thenReturn(dal);

      new InvoiceInboxPurgeConfigStartup().runPass();
    }

    verify(dal).commitAndClose();
    verify(dal, never()).rollbackAndClose();
  }

  @Test
  @DisplayName("the qualifier is the one the module registers")
  void identity() {
    assertEquals("com.etendoerp.go.startup.InvoiceInboxPurgeConfigStartup",
        InvoiceInboxPurgeConfigStartup.QUALIFIER);
  }
}
