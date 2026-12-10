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


package com.etendoerp.go.inboundmail;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.openbravo.dal.service.OBDal;
import org.openbravo.test.base.OBBaseTest;
import org.openbravo.test.base.TestConstants;

import com.etendoerp.go.inboundmail.InboundMailStore.Organization;
import com.etendoerp.go.inboundmail.InboundMailStore.Receipt;
import com.etendoerp.go.inboundmail.InboundMailStore.State;

/** @covers com.etendoerp.go.inboundmail.InboundMailStore */
public class InboundMailStoreIntegrationTest extends OBBaseTest {
  private static final Organization SPAIN =
      new Organization(TestConstants.Clients.FB_GRP, TestConstants.Orgs.ESP);
  private static final Organization US =
      new Organization(TestConstants.Clients.FB_GRP, TestConstants.Orgs.US);
  private final InboundMailStore store = new InboundMailStore();
  private final String environment = "test-" + UUID.randomUUID();
  private Connection connection;

  @Before
  public void openTransaction() {
    setSystemAdministratorContext();
    connection = OBDal.getInstance().getConnection(false);
  }

  @After
  public void rollBack() {
    OBDal.getInstance().rollbackAndClose();
  }

  @Test
  public void keepsStableAliasesAndRoutesOnlyToTheEnvelopeOrganization() throws SQLException {
    String spain = store.enableAlias(connection, SPAIN, "inbound.example.org");
    assertEquals(spain, store.enableAlias(connection, SPAIN, "inbound.example.org"));
    String us = store.enableAlias(connection, US, "inbound.example.org");
    assertNotEquals(spain, us);
    Receipt routed = store.register(connection, environment, notification("one", List.of(spain)));
    assertEquals(State.READY, routed.state());
    assertEquals(SPAIN, routed.organization());
    assertEquals(routed, store.register(connection, environment, notification("one", List.of(us))));

    Receipt ambiguous =
        store.register(connection, environment, notification("two", List.of(spain, us)));
    assertEquals(State.AMBIGUOUS_ALIAS, ambiguous.state());
    assertEquals("0", ambiguous.organization().orgId());
  }

  @Test
  public void reconciliationRequiresTrustedEnvelopeBeforeResolvingAnOrganization()
      throws SQLException {
    Receipt missing = store.registerMissingNotification(connection, environment, "missing",
        "mail/missing");
    assertEquals(State.MISSING_NOTIFICATION, missing.state());
    assertEquals("0", missing.organization().orgId());

    String alias = store.enableAlias(connection, SPAIN, "inbound.example.org");
    Receipt received = store.register(connection, environment,
        notification("missing", List.of(alias)));
    assertEquals(State.READY, received.state());
    assertEquals(SPAIN, received.organization());
    assertEquals(received,
        store.registerMissingNotification(connection, environment, "missing", "mail/missing"));
  }

  @Test
  public void leavesUnknownRecipientsInPlatformDiagnostics() throws SQLException {
    Receipt receipt = store.register(connection, environment,
        notification("unknown", List.of("unknown@inbound.example.org")));
    assertEquals(State.INVALID_ALIAS, receipt.state());
    assertEquals("0", receipt.organization().clientId());
  }

  private static SesReceipt notification(String id, List<String> recipients) {
    return new SesReceipt(id, "mail/" + id, recipients, SesReceipt.Verdict.ACCEPTED);
  }
}
