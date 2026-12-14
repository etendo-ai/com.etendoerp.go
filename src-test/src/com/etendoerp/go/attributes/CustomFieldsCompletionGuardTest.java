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

import java.util.List;

import org.hibernate.Session;
import org.hibernate.query.Query;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.openbravo.base.exception.OBException;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.datamodel.Table;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.ad.ui.Tab;

import com.etendoerp.go.schemaforge.NeoMessageText;
import com.etendoerp.go.schemaforge.NeoRecordProcessGuard.Refusal;
import com.etendoerp.go.schemaforge.data.ETGOAttrDef;
import com.etendoerp.go.schemaforge.data.ETGOAttrRecordValue;
import com.etendoerp.go.schemaforge.data.SFSpec;

/**
 * A record is not completed while an active mandatory custom field of its window is empty: the guard declines (null)
 * for everything that is not that completion, and refuses with the missing names and the first id in
 * {@code error.field}. The window rules ({@link CustomFieldTargets}), the record lookup
 * ({@link AttributeTargetResolver}) and the DAL are mocked; the value lookup is the real
 * {@link CustomFieldMandatory#missing}.
 *
 * @covers com.etendoerp.go.attributes.CustomFieldsCompletionGuard
 * @covers com.etendoerp.go.attributes.CustomFieldMandatory
 */
public class CustomFieldsCompletionGuardTest {

  private static final String CLIENT_ID = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
  private static final String TABLE_ID = "TTTTTTTTTTTTTTTTTTTTTTTTTTTTTTTT";
  private static final String RECORD_ID = "RRRRRRRRRRRRRRRRRRRRRRRRRRRRRRRR";
  private static final String WINDOW = "sales-order";
  private static final String FILTER = "e.salesTransaction = true";
  private static final List<String> ORGS = List.of("11111111111111111111111111111111");

  private final CustomFieldsCompletionGuard guard = new CustomFieldsCompletionGuard();
  private final Tab tab = mock(Tab.class);
  private final SFSpec spec = mock(SFSpec.class);
  private final BaseOBObject targetRecord = mock(BaseOBObject.class);
  private final OBDal dal = mock(OBDal.class);
  private Query<ETGOAttrDef> definitionsQuery;
  private Query<ETGOAttrRecordValue> valuesQuery;

  private MockedStatic<CustomFieldsFlag> flag;
  private MockedStatic<CustomFieldTargets> targets;
  private MockedStatic<AttributeTargetResolver> resolver;
  private MockedStatic<OBContext> contextStatic;
  private MockedStatic<OBDal> dalStatic;
  private MockedStatic<NeoMessageText> messages;

  @Before
  @SuppressWarnings("unchecked")
  public void wire() {
    Table table = mock(Table.class);
    when(table.getId()).thenReturn(TABLE_ID);
    when(tab.getTable()).thenReturn(table);
    when(spec.getName()).thenReturn(WINDOW);

    flag = mockStatic(CustomFieldsFlag.class);
    flag.when(() -> CustomFieldsFlag.isEnabled()).thenReturn(true);

    targets = mockStatic(CustomFieldTargets.class);
    targets.when(() -> CustomFieldTargets.isAllowed(any(SFSpec.class))).thenReturn(true);
    targets.when(() -> CustomFieldTargets.lock(WINDOW)).thenReturn(CustomFieldLock.DOCUMENT);
    targets.when(() -> CustomFieldTargets.windowFilter(any(SFSpec.class))).thenReturn(FILTER);
    targets.when(() -> CustomFieldTargets.completionButton(WINDOW)).thenReturn("EM_Etxx_Complete");

    resolver = mockStatic(AttributeTargetResolver.class);
    resolver.when(AttributeTargetResolver::readableOrganizations).thenReturn(ORGS);
    resolver.when(() -> AttributeTargetResolver.findTargetRecord(any(), eq(RECORD_ID), anyString(), anyList(), any()))
        .thenReturn(targetRecord);
    resolver.when(() -> AttributeTargetResolver.isEditable(any(), any())).thenReturn(true);

    Client client = mock(Client.class);
    when(client.getId()).thenReturn(CLIENT_ID);
    OBContext context = mock(OBContext.class);
    when(context.getCurrentClient()).thenReturn(client);
    contextStatic = mockStatic(OBContext.class);
    contextStatic.when(OBContext::getOBContext).thenReturn(context);

    definitionsQuery = mock(Query.class);
    valuesQuery = mock(Query.class);
    Session session = mock(Session.class);
    when(session.createQuery(anyString(), eq(ETGOAttrDef.class))).thenReturn(definitionsQuery);
    when(session.createQuery(anyString(), eq(ETGOAttrRecordValue.class))).thenReturn(valuesQuery);
    when(dal.getSession()).thenReturn(session);
    dalStatic = mockStatic(OBDal.class);
    dalStatic.when(OBDal::getInstance).thenReturn(dal);

    messages = mockStatic(NeoMessageText.class);
    messages.when(() -> NeoMessageText.text(anyString(), any(Object[].class)))
        .thenAnswer(invocation -> invocation.getArgument(0) + "|" + invocation.getArgument(1));

    when(valuesQuery.list()).thenReturn(List.of());
    when(definitionsQuery.list()).thenReturn(List.of());
  }

  @After
  public void release() {
    flag.close();
    targets.close();
    resolver.close();
    contextStatic.close();
    dalStatic.close();
    messages.close();
  }

  private ETGOAttrDef definition(String id, String name, boolean active) {
    ETGOAttrDef definition = mock(ETGOAttrDef.class);
    when(definition.getId()).thenReturn(id);
    when(definition.getName()).thenReturn(name);
    when(definition.isActive()).thenReturn(active);
    when(definition.isMandatory()).thenReturn(true);
    when(definition.getSpec()).thenReturn(spec);
    return definition;
  }

  private void mandatoryFields(ETGOAttrDef... definitions) {
    when(definitionsQuery.list()).thenReturn(List.of(definitions));
  }

  private void valuesOf(ETGOAttrDef... definitions) {
    List<ETGOAttrRecordValue> values = new java.util.ArrayList<>();
    for (ETGOAttrDef definition : definitions) {
      ETGOAttrRecordValue value = mock(ETGOAttrRecordValue.class);
      when(value.isActive()).thenReturn(true);
      when(value.getAttributeDefinition()).thenReturn(definition);
      values.add(value);
    }
    when(valuesQuery.list()).thenReturn(values);
  }

  private Refusal completing() {
    return guard.beforeDocAction(tab, RECORD_ID, "CO");
  }

  // --- when it does not apply --------------------------------------------------------------------

  @Test
  public void isActiveFollowsTheCustomFieldsFlag() {
    assertTrue(guard.isActive());

    flag.when(() -> CustomFieldsFlag.isEnabled()).thenReturn(false);

    assertFalse(guard.isActive());
  }

  @Test
  public void declinesWithTheFlagOffWithoutQueryingAnything() {
    mandatoryFields(definition("D1", "Color", true));
    flag.when(() -> CustomFieldsFlag.isEnabled()).thenReturn(false);

    assertNull(completing());
    assertNull(guard.beforeButton(tab, RECORD_ID, "EM_Etxx_Complete"));

    verify(dal, never()).getSession();
  }

  @Test
  public void declinesADocActionOtherThanCompletion() {
    mandatoryFields(definition("D1", "Color", true));

    assertNull(guard.beforeDocAction(tab, RECORD_ID, "VO"));
    assertNull(guard.beforeDocAction(tab, RECORD_ID, "RE"));
    assertNull(guard.beforeDocAction(tab, RECORD_ID, null));

    verify(dal, never()).getSession();
  }

  @Test
  public void declinesAButtonThatIsNotTheWindowsCompletionButton() {
    targets.when(() -> CustomFieldTargets.lock(WINDOW)).thenReturn(CustomFieldLock.PROCESSED);
    mandatoryFields(definition("D1", "Color", true));

    assertNull(guard.beforeButton(tab, RECORD_ID, "EM_Etxx_Other"));

    resolver.verify(() -> AttributeTargetResolver.findTargetRecord(any(), any(), any(), any(), any()), never());
  }

  @Test
  public void declinesAWindowWithoutACompletionButtonDeclared() {
    targets.when(() -> CustomFieldTargets.lock(WINDOW)).thenReturn(CustomFieldLock.PROCESSED);
    targets.when(() -> CustomFieldTargets.completionButton(WINDOW)).thenReturn(null);
    mandatoryFields(definition("D1", "Color", true));

    assertNull(guard.beforeButton(tab, RECORD_ID, "EM_Etxx_Complete"));
  }

  @Test
  public void declinesAWindowWithoutALockRule() {
    targets.when(() -> CustomFieldTargets.lock(WINDOW)).thenReturn(CustomFieldLock.NONE);
    mandatoryFields(definition("D1", "Color", true));

    assertNull(completing());
    assertNull(guard.beforeButton(tab, RECORD_ID, "EM_Etxx_Complete"));
  }

  @Test
  public void aDocActionDoesNotCompleteAProcessedWindowNorAButtonADocumentWindow() {
    mandatoryFields(definition("D1", "Color", true));
    targets.when(() -> CustomFieldTargets.lock(WINDOW)).thenReturn(CustomFieldLock.PROCESSED);
    assertNull(completing());

    targets.when(() -> CustomFieldTargets.lock(WINDOW)).thenReturn(CustomFieldLock.DOCUMENT);
    assertNull(guard.beforeButton(tab, RECORD_ID, "EM_Etxx_Complete"));
  }

  @Test
  public void declinesARecordOutsideTheWindowFilter() {
    mandatoryFields(definition("D1", "Color", true));
    resolver.when(() -> AttributeTargetResolver.findTargetRecord(any(), eq(RECORD_ID), anyString(), anyList(), any()))
        .thenReturn(null);

    assertNull(completing());
  }

  @Test
  public void declinesARecordThatIsAlreadyLocked() {
    mandatoryFields(definition("D1", "Color", true));
    resolver.when(() -> AttributeTargetResolver.isEditable(any(), any())).thenReturn(false);

    assertNull(completing());
    resolver.verify(() -> AttributeTargetResolver.isEditable(targetRecord, CustomFieldLock.DOCUMENT));
  }

  @Test
  public void skipsAWindowWhoseClauseHasUnresolvedTokens() {
    mandatoryFields(definition("D1", "Color", true));
    targets.when(() -> CustomFieldTargets.windowFilter(any(SFSpec.class)))
        .thenThrow(new OBException("unresolved @AD_Org_ID@"));

    assertNull(completing());
    resolver.verify(() -> AttributeTargetResolver.findTargetRecord(any(), any(), any(), any(), any()), never());
  }

  @Test
  public void skipsAWindowThatNoLongerAcceptsCustomFields() {
    mandatoryFields(definition("D1", "Color", true));
    targets.when(() -> CustomFieldTargets.isAllowed(any(SFSpec.class))).thenReturn(false);

    assertNull(completing());
  }

  @Test
  public void declinesWithoutATabOrARecord() {
    mandatoryFields(definition("D1", "Color", true));

    assertNull(guard.beforeDocAction(null, RECORD_ID, "CO"));
    assertNull(guard.beforeDocAction(tab, null, "CO"));
    when(tab.getTable()).thenReturn(null);
    assertNull(completing());

    verify(dal, never()).getSession();
  }

  @Test
  public void declinesWhenTheTableHasNoMandatoryField() {
    assertNull(completing());

    verify(dal, never()).flush();
  }

  // --- the refusal -------------------------------------------------------------------------------

  @Test
  public void refusesACompletionListingEveryMissingFieldAndNamingTheFirstInTheErrorField() {
    ETGOAttrDef color = definition("D1", "Color", true);
    ETGOAttrDef size = definition("D2", "Size", true);
    ETGOAttrDef weight = definition("D3", "Weight", true);
    mandatoryFields(color, size, weight);
    valuesOf(size);

    Refusal refusal = completing();

    assertNotNull(refusal);
    assertEquals("ETGO_CustomFieldMandatoryMissing", refusal.messageKey());
    assertEquals(ConfigurableAttributeRules.MSG_MANDATORY_MISSING, refusal.messageKey());
    assertEquals("ETGO_CustomFieldMandatoryMissing|Color, Weight", refusal.message());
    assertEquals("D1", refusal.field());
  }

  @Test
  public void aMissingFieldIsRefusedWhateverTheCaseOfTheCompletionButton() {
    targets.when(() -> CustomFieldTargets.lock(WINDOW)).thenReturn(CustomFieldLock.PROCESSED);
    mandatoryFields(definition("D1", "Color", true));

    Refusal refusal = guard.beforeButton(tab, RECORD_ID, "em_etxx_complete");

    assertNotNull(refusal);
    assertEquals("D1", refusal.field());
  }

  @Test
  public void passesWhenEveryMandatoryFieldHasAnActiveValue() {
    ETGOAttrDef color = definition("D1", "Color", true);
    ETGOAttrDef size = definition("D2", "Size", true);
    mandatoryFields(color, size);
    valuesOf(color, size);

    assertNull(completing());
  }

  @Test
  public void anInactiveDefinitionIsNeitherRequiredNorListed() {
    ETGOAttrDef inactive = definition("D1", "Color", false);
    ETGOAttrDef size = definition("D2", "Size", true);
    mandatoryFields(inactive, size);
    valuesOf(size);

    assertNull(completing());
  }

  @Test
  public void anInactiveValueDoesNotFillAMandatoryField() {
    ETGOAttrDef color = definition("D1", "Color", true);
    mandatoryFields(color);
    ETGOAttrRecordValue inactive = mock(ETGOAttrRecordValue.class);
    when(inactive.isActive()).thenReturn(false);
    when(inactive.getAttributeDefinition()).thenReturn(color);
    when(valuesQuery.list()).thenReturn(List.of(inactive));

    Refusal refusal = completing();

    assertNotNull(refusal);
    assertEquals("D1", refusal.field());
  }

  // --- tenant scope and ordering -------------------------------------------------------------------

  /**
   * The guard runs outside admin mode on the DB-procedure path, so it filters by client and readable organizations
   * itself, in the definitions it reads, the record it resolves and the values it counts.
   */
  @Test
  public void filtersDefinitionsRecordAndValuesByTheSessionsClientAndReadableOrganizations() {
    mandatoryFields(definition("D1", "Color", true));

    completing();

    verify(definitionsQuery).setParameter("table", TABLE_ID);
    verify(definitionsQuery).setParameter("client", CLIENT_ID);
    verify(definitionsQuery).setParameterList("orgs", ORGS);
    resolver.verify(() -> AttributeTargetResolver.findTargetRecord(tab.getTable(), RECORD_ID, CLIENT_ID, ORGS, FILTER));
    verify(valuesQuery).setParameter("record", RECORD_ID);
    verify(valuesQuery).setParameter("client", CLIENT_ID);
  }

  @Test
  public void flushesPendingWritesBeforeLookingForValues() {
    mandatoryFields(definition("D1", "Color", true));

    completing();

    org.mockito.InOrder order = org.mockito.Mockito.inOrder(dal, valuesQuery);
    order.verify(dal).flush();
    order.verify(valuesQuery).list();
  }
}
