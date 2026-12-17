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
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Arrays;

import org.codehaus.jettison.json.JSONObject;
import org.hibernate.Session;
import org.hibernate.query.Query;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.datamodel.Table;
import org.openbravo.model.ad.system.Client;

import com.etendoerp.go.schemaforge.NeoMessageText;
import com.etendoerp.go.schemaforge.NeoResponse;
import com.etendoerp.go.schemaforge.data.ETGOAttrDef;
import com.etendoerp.go.schemaforge.data.ETGOAttrRecordValue;
import com.etendoerp.go.schemaforge.data.SFSpec;

/**
 * The single-value endpoint's answer to clearing the value of a mandatory field: 422 with the definition in
 * {@code error.field} for the cases the event handler would refuse, and {@code null} (default handling) for
 * everything it must leave to the neutral "Record not found" or to the lock refusal. DAL, context and the window
 * rules are mocked.
 *
 * @covers com.etendoerp.go.attributes.CustomFieldValueClearing
 */
public class CustomFieldValueClearingTest {

  private static final String VALUE_ID = "VVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVV";
  private static final String DEFINITION_ID = "DDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDD";
  private static final String RECORD_ID = "RRRRRRRRRRRRRRRRRRRRRRRRRRRRRRRR";
  private static final String CLIENT_ID = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
  private static final String[] CLIENTS = { CLIENT_ID };
  private static final String[] ORGS = { "11111111111111111111111111111111" };
  private static final String WINDOW = "sales-order";

  private final ETGOAttrRecordValue value = mock(ETGOAttrRecordValue.class);
  private final ETGOAttrDef definition = mock(ETGOAttrDef.class);
  private final BaseOBObject targetRecord = mock(BaseOBObject.class);
  private final SFSpec spec = mock(SFSpec.class);
  private Query<ETGOAttrRecordValue> valueQuery;

  private MockedStatic<OBContext> contextStatic;
  private MockedStatic<OBDal> dalStatic;
  private MockedStatic<AttributeTargetResolver> resolver;
  private MockedStatic<CustomFieldTargets> targets;
  private MockedStatic<NeoMessageText> messages;

  @Before
  @SuppressWarnings("unchecked")
  public void wire() {
    OBContext context = mock(OBContext.class);
    when(context.getReadableClients()).thenReturn(CLIENTS);
    when(context.getReadableOrganizations()).thenReturn(ORGS);
    contextStatic = mockStatic(OBContext.class);
    contextStatic.when(OBContext::getOBContext).thenReturn(context);

    valueQuery = mock(Query.class);
    Session session = mock(Session.class);
    when(session.createQuery(anyString(), eq(ETGOAttrRecordValue.class))).thenReturn(valueQuery);
    OBDal dal = mock(OBDal.class);
    when(dal.getSession()).thenReturn(session);
    dalStatic = mockStatic(OBDal.class);
    dalStatic.when(OBDal::getInstance).thenReturn(dal);

    Client client = mock(Client.class);
    when(client.getId()).thenReturn(CLIENT_ID);
    when(spec.getName()).thenReturn(WINDOW);
    when(definition.getId()).thenReturn(DEFINITION_ID);
    when(definition.getName()).thenReturn("Color");
    when(definition.isActive()).thenReturn(true);
    when(definition.isMandatory()).thenReturn(true);
    when(definition.getTable()).thenReturn(mock(Table.class));
    when(definition.getClient()).thenReturn(client);
    when(definition.getSpec()).thenReturn(spec);
    when(value.isActive()).thenReturn(true);
    when(value.getRecordId()).thenReturn(RECORD_ID);
    when(value.getAttributeDefinition()).thenReturn(definition);
    when(valueQuery.uniqueResult()).thenReturn(value);

    resolver = mockStatic(AttributeTargetResolver.class);
    resolver.when(AttributeTargetResolver::readableOrganizations).thenReturn(Arrays.asList(ORGS));
    resolver.when(() -> AttributeTargetResolver.findTargetRecord(any(), eq(RECORD_ID), eq(CLIENT_ID), anyList(), any()))
        .thenReturn(targetRecord);
    resolver.when(() -> AttributeTargetResolver.isEditable(any(), any())).thenReturn(true);
    targets = mockStatic(CustomFieldTargets.class);
    targets.when(() -> CustomFieldTargets.lock(WINDOW)).thenReturn(CustomFieldLock.DOCUMENT);
    messages = mockStatic(NeoMessageText.class);
    messages.when(() -> NeoMessageText.text(anyString(), any(Object[].class)))
        .thenAnswer(invocation -> invocation.getArgument(0));
  }

  @After
  public void release() {
    contextStatic.close();
    dalStatic.close();
    resolver.close();
    targets.close();
    messages.close();
  }

  // --- deactivates ---------------------------------------------------------------------------------

  @Test
  public void anUpdateBodyDeactivatesWithFalseTheTextFalseOrN() throws Exception {
    assertTrue(CustomFieldValueClearing.deactivates(new JSONObject().put("active", false)));
    assertTrue(CustomFieldValueClearing.deactivates(new JSONObject().put("active", "false")));
    assertTrue(CustomFieldValueClearing.deactivates(new JSONObject().put("active", " FALSE ")));
    assertTrue(CustomFieldValueClearing.deactivates(new JSONObject().put("active", "N")));
    assertTrue(CustomFieldValueClearing.deactivates(new JSONObject().put("active", "n")));
  }

  @Test
  public void anUpdateBodyThatKeepsTheValueActiveOrDoesNotSayDoesNotDeactivate() throws Exception {
    assertFalse(CustomFieldValueClearing.deactivates(null));
    assertFalse(CustomFieldValueClearing.deactivates(new JSONObject()));
    assertFalse(CustomFieldValueClearing.deactivates(new JSONObject().put("textValue", "red")));
    assertFalse(CustomFieldValueClearing.deactivates(new JSONObject().put("active", true)));
    assertFalse(CustomFieldValueClearing.deactivates(new JSONObject().put("active", "true")));
    assertFalse(CustomFieldValueClearing.deactivates(new JSONObject().put("active", "Y")));
    assertFalse(CustomFieldValueClearing.deactivates(new JSONObject().put("active", JSONObject.NULL)));
  }

  // --- refusal -------------------------------------------------------------------------------------

  @Test
  public void clearingTheActiveValueOfAMandatoryFieldIsRefusedNamingTheDefinition() throws Exception {
    NeoResponse response = CustomFieldValueClearing.refusal(VALUE_ID);

    assertNotNull(response);
    assertEquals(422, response.getHttpStatus());
    JSONObject error = response.getBody().getJSONObject("error");
    assertEquals("business_rule", error.getString("code"));
    assertEquals(ConfigurableAttributeRules.MSG_MANDATORY, error.getJSONArray("messageKeys").getString(0));
    assertEquals(DEFINITION_ID, error.getString("field"));
    resolver.verify(() -> AttributeTargetResolver.isEditable(targetRecord, CustomFieldLock.DOCUMENT));
  }

  @Test
  public void aBlankValueIdIsLeftToTheDefaultHandling() {
    assertNull(CustomFieldValueClearing.refusal(null));
    assertNull(CustomFieldValueClearing.refusal(" "));

    verify(valueQuery, never()).uniqueResult();
  }

  @Test
  public void theValueIsLookedUpOnlyAmongTheSessionsReadableClientsAndOrganizations() {
    CustomFieldValueClearing.refusal(VALUE_ID);

    verify(valueQuery).setParameter("id", VALUE_ID);
    verify(valueQuery).setParameterList("clients", Arrays.asList(CLIENTS));
    verify(valueQuery).setParameterList("orgs", Arrays.asList(ORGS));
  }

  @Test
  public void anotherTenantsValueOrAnUnknownIdIsLeftToTheNeutralNotFound() {
    when(valueQuery.uniqueResult()).thenReturn(null);

    assertNull(CustomFieldValueClearing.refusal(VALUE_ID));

    resolver.verify(() -> AttributeTargetResolver.findTargetRecord(any(), any(), any(), any(), any()), never());
  }

  @Test
  public void anOrphanValueIsLeftToTheDefaultHandling() {
    resolver.when(() -> AttributeTargetResolver.findTargetRecord(any(), any(), any(), any(), any()))
        .thenReturn(null);

    assertNull(CustomFieldValueClearing.refusal(VALUE_ID));
  }

  @Test
  public void aValueOfALockedRecordIsLeftToTheLockRefusal() {
    resolver.when(() -> AttributeTargetResolver.isEditable(any(), any())).thenReturn(false);

    assertNull(CustomFieldValueClearing.refusal(VALUE_ID));
  }

  @Test
  public void anInactiveValueIsLeftToTheDefaultHandling() {
    when(value.isActive()).thenReturn(false);

    assertNull(CustomFieldValueClearing.refusal(VALUE_ID));

    resolver.verify(() -> AttributeTargetResolver.findTargetRecord(any(), any(), any(), any(), any()), never());
  }

  @Test
  public void aNonMandatoryFieldCanBeCleared() {
    when(definition.isMandatory()).thenReturn(false);

    assertNull(CustomFieldValueClearing.refusal(VALUE_ID));
  }

  @Test
  public void anInactiveMandatoryFieldNoLongerProtectsItsValues() {
    when(definition.isActive()).thenReturn(false);

    assertNull(CustomFieldValueClearing.refusal(VALUE_ID));
  }

  @Test
  public void aDefinitionWithoutATableIsLeftAlone() {
    when(definition.getTable()).thenReturn(null);

    assertNull(CustomFieldValueClearing.refusal(VALUE_ID));
  }

  @Test
  public void aDefinitionWithoutAWindowGetsTheLockLookupWithoutAName() {
    when(definition.getSpec()).thenReturn(null);
    targets.when(() -> CustomFieldTargets.lock(null)).thenReturn(CustomFieldLock.DOCUMENT);

    assertNotNull(CustomFieldValueClearing.refusal(VALUE_ID));

    targets.verify(() -> CustomFieldTargets.lock(null));
  }

  @Test
  public void theLockRuleOfTheDefinitionsWindowIsTheOneApplied() {
    targets.when(() -> CustomFieldTargets.lock(WINDOW)).thenReturn(CustomFieldLock.PROCESSED);

    CustomFieldValueClearing.refusal(VALUE_ID);

    resolver.verify(() -> AttributeTargetResolver.isEditable(targetRecord, CustomFieldLock.PROCESSED));
  }
}
