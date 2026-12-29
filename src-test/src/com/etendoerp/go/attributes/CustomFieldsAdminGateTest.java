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

package com.etendoerp.go.attributes;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import org.codehaus.jettison.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.access.Role;

import com.etendoerp.go.schemaforge.MessageKeyedException;
import com.etendoerp.go.schemaforge.NeoContext;
import com.etendoerp.go.schemaforge.NeoMessageText;
import com.etendoerp.go.schemaforge.NeoResponse;
import com.etendoerp.go.schemaforge.util.NeoAccessHelper;
import com.etendoerp.go.schemaforge.util.NeoLanguage;

/**
 * Writes to custom field definitions and options are for the System Administrator or a client admin role
 * (ETP-6858): role access to the "Attribute Definition" window alone used to be enough. Reads stay open.
 *
 * @covers com.etendoerp.go.attributes.CustomFieldsAdminGate
 */
public class CustomFieldsAdminGateTest {

  private MockedStatic<NeoAccessHelper> access;
  private MockedStatic<NeoMessageText> messages;

  @Before
  public void mockTheCollaborators() {
    access = mockStatic(NeoAccessHelper.class, CALLS_REAL_METHODS);
    messages = mockStatic(NeoMessageText.class);
    messages.when(() -> NeoMessageText.text(any(String.class))).thenAnswer(i -> i.getArgument(0));
  }

  @After
  public void close() {
    access.close();
    messages.closeOnDemand();
  }

  private void asRole(String id, Boolean clientAdmin) {
    Role role = mock(Role.class);
    when(role.getId()).thenReturn(id);
    when(role.isClientAdmin()).thenReturn(clientAdmin);
    access.when(NeoAccessHelper::resolveCurrentRole).thenReturn(role);
  }

  private static NeoContext request(String method) {
    return NeoContext.builder().specName("attribute-definition").entityName("attributeDefinition")
        .httpMethod(method).build();
  }

  @Test
  public void aWriteByARoleThatOnlyHasWindowAccessIsRefusedWith403() throws Exception {
    asRole("ROLE_WITH_WINDOW_ACCESS", false);

    for (String method : new String[] { "POST", "PUT", "PATCH", "DELETE" }) {
      NeoResponse response = CustomFieldsAdminGate.refusalUnlessAdminWrite(request(method));

      assertNotNull(method, response);
      assertEquals(403, response.getHttpStatus());
      assertEquals("access_denied", response.getBody().getJSONObject("error").getString("code"));
      assertEquals(CustomFieldsAdminGate.MSG_ADMIN_ONLY,
          response.getBody().getJSONObject("error").getJSONArray("messageKeys").getString(0));
    }
  }

  @Test
  public void aWriteByAClientAdminProceeds() {
    asRole("CLIENT_ADMIN_ROLE", true);

    assertNull(CustomFieldsAdminGate.refusalUnlessAdminWrite(request("POST")));
  }

  @Test
  public void aWriteByTheSystemAdministratorProceeds() {
    asRole("0", null);

    assertNull(CustomFieldsAdminGate.refusalUnlessAdminWrite(request("DELETE")));
  }

  @Test
  public void aWriteWithoutARoleIsRefused() {
    access.when(NeoAccessHelper::resolveCurrentRole).thenReturn(null);

    assertNotNull(CustomFieldsAdminGate.refusalUnlessAdminWrite(request("PUT")));
  }

  @Test
  public void aReadByAnyRoleProceeds() {
    asRole("ROLE_WITH_WINDOW_ACCESS", false);

    assertNull(CustomFieldsAdminGate.refusalUnlessAdminWrite(request("GET")));
    assertNull(CustomFieldsAdminGate.refusalUnlessAdminWrite(null));
  }

  /** The refusal text follows the request language; the message key stays the same in every language. */
  @Test
  public void theRefusalFollowsTheRequestLanguage() throws Exception {
    asRole("ROLE_WITH_WINDOW_ACCESS", false);
    messages.close(); // the real NeoMessageText resolves the text
    OBDal dal = mock(OBDal.class);
    // No AD_MESSAGE_TRL row: the text comes from the versioned neo_hints catalog.
    when(dal.getConnection(anyBoolean())).thenThrow(new IllegalStateException("no database"));
    try (MockedStatic<OBDal> obDal = mockStatic(OBDal.class);
         MockedStatic<OBContext> obContext = mockStatic(OBContext.class);
         MockedStatic<NeoLanguage> language = mockStatic(NeoLanguage.class)) {
      obDal.when(OBDal::getInstance).thenReturn(dal);

      language.when(NeoLanguage::requestCode).thenReturn("es_ES");
      JSONObject spanish = CustomFieldsAdminGate.refusalUnlessAdminWrite(request("POST")).getBody()
          .getJSONObject("error");
      language.when(NeoLanguage::requestCode).thenReturn("en_US");
      JSONObject english = CustomFieldsAdminGate.refusalUnlessAdminWrite(request("POST")).getBody()
          .getJSONObject("error");

      assertEquals("Solo un administrador puede crear, modificar o borrar campos personalizados.",
          spanish.getString("message"));
      assertEquals("Only an administrator can create, change or delete custom fields.",
          english.getString("message"));
      assertEquals(CustomFieldsAdminGate.MSG_ADMIN_ONLY, spanish.getJSONArray("messageKeys").getString(0));
      assertEquals(CustomFieldsAdminGate.MSG_ADMIN_ONLY, english.getJSONArray("messageKeys").getString(0));
    }
  }

  /** ETP-6865: the observers' gate refuses a session without a role, and its text follows the request language. */
  @Test
  public void requireAdminRefusesASessionWithoutARoleInTheRequestLanguage() {
    access.when(NeoAccessHelper::resolveCurrentRole).thenReturn(null);
    messages.close(); // the real NeoMessageText resolves the text
    OBDal dal = mock(OBDal.class);
    // No AD_MESSAGE_TRL row: the text comes from the versioned neo_hints catalog.
    when(dal.getConnection(anyBoolean())).thenThrow(new IllegalStateException("no database"));
    try (MockedStatic<OBDal> obDal = mockStatic(OBDal.class);
         MockedStatic<OBContext> obContext = mockStatic(OBContext.class);
         MockedStatic<NeoLanguage> language = mockStatic(NeoLanguage.class)) {
      obDal.when(OBDal::getInstance).thenReturn(dal);
      language.when(NeoLanguage::requestCode).thenReturn("es_ES");

      MessageKeyedException refused = assertThrows(MessageKeyedException.class, CustomFieldsAdminGate::requireAdmin);

      assertEquals(CustomFieldsAdminGate.MSG_ADMIN_ONLY, refused.getMessageKey());
      assertEquals("Solo un administrador puede crear, modificar o borrar campos personalizados.",
          refused.getMessage());
    }
  }
}
