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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Set;

import org.codehaus.jettison.json.JSONArray;
import org.junit.jupiter.api.Test;
import org.openbravo.dal.core.OBContext;
import org.openbravo.model.ad.access.Role;
import org.openbravo.model.ad.system.Client;

/** @covers com.etendoerp.go.inboundmail.InvoiceMailSettingsEndpoint */
class InvoiceMailSettingsEndpointTest {

  @Test
  void requiresAnAdministratorWithWriteAccessToTheSpecificOrganization() {
    OBContext context = mock(OBContext.class);
    Client client = mock(Client.class);
    Role role = mock(Role.class);
    when(context.getCurrentClient()).thenReturn(client);
    when(client.getId()).thenReturn("tenant");
    when(context.getRole()).thenReturn(role);
    when(role.getId()).thenReturn("role");
    when(context.getWritableOrganizations()).thenReturn(Set.of("0", "own-org"));

    assertFalse(InvoiceMailSettingsEndpoint.authorized(context, "own-org"));
    when(role.isClientAdmin()).thenReturn(true);
    assertTrue(InvoiceMailSettingsEndpoint.authorized(context, "own-org"));
    assertFalse(InvoiceMailSettingsEndpoint.authorized(context, "other-org"));
    assertFalse(InvoiceMailSettingsEndpoint.authorized(context, "0"));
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
