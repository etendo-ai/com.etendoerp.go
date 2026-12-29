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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import javax.servlet.http.HttpServletRequest;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.openbravo.dal.core.OBContext;
import org.openbravo.model.ad.access.Role;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.common.enterprise.Organization;

import com.etendoerp.go.schemaforge.InvoiceInboxFlag;

/**
 * @covers com.etendoerp.go.inboundmail.InvoiceMailSettingsEndpoint
 * @covers com.etendoerp.go.inboundmail.InvoiceMailIdentity
 */
class InvoiceMailSettingsEndpointTest {

  @Test
  void activationRequiresAnAliasAndRespectsAnExistingIdentity() throws SQLException {
    var scope = new InboundMailStore.Organization("tenant", "org");
    Connection db = mock(Connection.class);
    PreparedStatement settings = mock(PreparedStatement.class);
    ResultSet rows = mock(ResultSet.class);
    when(db.prepareStatement(anyString())).thenReturn(settings);
    when(settings.executeQuery()).thenReturn(rows);
    when(rows.next()).thenReturn(false, true);
    when(rows.getString(1)).thenReturn("suspended-user");

    InvoiceMailSettingsEndpoint.updateSettings(db, scope, "admin", false, "[]");
    assertThrows(SQLException.class,
        () -> InvoiceMailSettingsEndpoint.updateSettings(db, scope, "admin", true, "[]"));
    InvoiceMailSettingsEndpoint.updateSettings(db, scope, "admin", true, "[]");
    verify(settings, never()).executeUpdate();
  }

  @Test
  void aLostAssignmentFailsTheWholeActivationBeforeCommit() throws SQLException {
    var scope = new InboundMailStore.Organization("tenant", "org");
    Connection db = mock(Connection.class);
    PreparedStatement settings = mock(PreparedStatement.class);
    PreparedStatement create = mock(PreparedStatement.class);
    PreparedStatement assign = mock(PreparedStatement.class);
    ResultSet rows = mock(ResultSet.class);
    when(db.prepareStatement(anyString())).thenReturn(settings);
    when(db.prepareStatement(startsWith("INSERT INTO"))).thenReturn(create);
    when(db.prepareStatement(contains("SET invoice_user_id"))).thenReturn(assign);
    when(settings.executeQuery()).thenReturn(rows);
    when(rows.next()).thenReturn(true);
    when(create.executeUpdate()).thenReturn(1);
    when(assign.executeUpdate()).thenReturn(0);

    assertThrows(SQLException.class,
        () -> InvoiceMailSettingsEndpoint.updateSettings(db, scope, "admin", true, "[]"));
    verify(assign).setString(2, scope.clientId());
    verify(assign).setString(3, scope.orgId());
    verify(db, never()).commit();
  }

  @Test
  void historyUsesOneLookaheadRowWithoutReturningIt() throws Exception {
    Connection db = mock(Connection.class);
    PreparedStatement query = mock(PreparedStatement.class);
    ResultSet rows = mock(ResultSet.class);
    when(db.prepareStatement(anyString())).thenReturn(query);
    when(query.executeQuery()).thenReturn(rows);
    AtomicInteger remaining = new AtomicInteger(51);
    when(rows.next()).thenAnswer(call -> remaining.getAndDecrement() > 0);
    when(rows.getTimestamp(2)).thenReturn(new Timestamp(0));
    var scope = new InboundMailStore.Organization("tenant", "org");
    JSONObject page = InvoiceMailSettingsEndpoint.history(db, scope, new JSONObject(), 50);
    assertEquals(50, page.getJSONArray("history").length());
    assertTrue(page.getBoolean("hasMore"));
    verify(query).setString(1, "tenant");
    verify(query).setString(2, "org");
    verify(query).setInt(4, 50);
    remaining.set(50);
    JSONObject last = InvoiceMailSettingsEndpoint.history(db, scope, new JSONObject(), 100);
    assertFalse(last.getBoolean("hasMore"));
    assertEquals(50, last.getJSONArray("history").length());
  }

  @Test
  void suggestsBoundedAsciiAliasesAndRejectsInvalidOverrides() {
    String domain = "inbox.example.org";
    assertEquals("cafe.s.a", InboundMailStore.candidate(" Café S.A. ", domain, 1));
    assertEquals("invoices", InboundMailStore.candidate("日本", domain, 1));
    assertEquals("a".repeat(62) + ".2", InboundMailStore.candidate("a".repeat(80), domain, 2));
    assertEquals("office.a-b_3", InboundMailStore.localPart("Office.A-B_3", domain));
    for (String bad : new String[]{"", ".a", "a.", "a..b", "a@b", "a+b", "a".repeat(65)}) {
      assertThrows(IllegalArgumentException.class, () -> InboundMailStore.localPart(bad, domain));
    }
  }

  @Test
  void acceptsOnlyNonnegativeHistoryOffsets() {
    assertEquals(0, InvoiceMailSettingsEndpoint.historyOffset(null));
    assertEquals(50, InvoiceMailSettingsEndpoint.historyOffset("50"));
    assertThrows(IllegalArgumentException.class, () -> InvoiceMailSettingsEndpoint.historyOffset("-1"));
    assertThrows(IllegalArgumentException.class, () -> InvoiceMailSettingsEndpoint.historyOffset("bad"));
  }

  @Test
  void disabledInboxBlocksSettingsReadsAndWritesBeforeOrganizationAccess() throws Exception {
    try (var flag = mockStatic(InvoiceInboxFlag.class);
         var context = mockStatic(OBContext.class)) {
      flag.when(InvoiceInboxFlag::isEnabled).thenReturn(false);
      for (String method : new String[]{"GET", "PUT"}) {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getMethod()).thenReturn(method);
        assertEquals(403, new InvoiceMailSettingsEndpoint().handle(request).getHttpStatus());
      }
      context.verifyNoInteractions();
    }
  }

  @Test
  void requiresAnAdministratorWithWriteAccessToTheSpecificOrganization() {
    OBContext context = mock(OBContext.class);
    Client client = mock(Client.class);
    Role role = mock(Role.class);
    when(context.getCurrentClient()).thenReturn(client);
    when(client.getId()).thenReturn("tenant");
    when(context.getRole()).thenReturn(role);
    when(role.getId()).thenReturn("role");
    Organization active = mock(Organization.class);
    when(context.getCurrentOrganization()).thenReturn(active);
    when(active.getId()).thenReturn("own-org");
    when(context.getWritableOrganizations()).thenReturn(Set.of("0", "own-org", "other-org"));

    assertFalse(InvoiceMailSettingsEndpoint.authorized(context, "own-org", true));
    when(role.isClientAdmin()).thenReturn(true);
    assertTrue(InvoiceMailSettingsEndpoint.authorized(context, "own-org", true));
    assertFalse(InvoiceMailSettingsEndpoint.authorized(context, "other-org", false));
    assertFalse(InvoiceMailSettingsEndpoint.authorized(context, "other-org", true));
    assertTrue(InvoiceMailSettingsEndpoint.authorized(context, null, false));
    assertFalse(InvoiceMailSettingsEndpoint.authorized(context, null, true));
    when(active.getId()).thenReturn("0");
    assertFalse(InvoiceMailSettingsEndpoint.authorized(context, null, false));
    assertFalse(InvoiceMailSettingsEndpoint.authorized(context, "0", true));
    when(active.getId()).thenReturn("readonly");
    assertFalse(InvoiceMailSettingsEndpoint.authorized(context, null, false));
  }

  @Test
  void normalizesDomainsDeduplicatesAndRejectsMailboxLists() throws Exception {
    JSONArray normalized = new JSONArray(InvoiceMailSettingsEndpoint.normalizeSenders(
        new JSONArray().put("Invoices@EXAMPLE.ORG").put("Invoices@example.org")));
    assertEquals(1, normalized.length());
    assertEquals("Invoices@example.org", normalized.getString(0));
    assertEquals("[]", InvoiceMailSettingsEndpoint.normalizeSenders(new JSONArray()));
    assertThrows(InboundMimeMessage.Rejected.class,
        () -> InvoiceMailSettingsEndpoint.normalizeSenders(
            new JSONArray().put("first@example.org, second@example.org")));
    assertThrows(IllegalArgumentException.class,
        () -> InvoiceMailSettingsEndpoint.normalizeSenders(new JSONArray().put(27)));
  }
}
