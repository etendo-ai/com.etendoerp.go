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
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.never;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.openbravo.base.exception.OBException;
import org.openbravo.base.model.Entity;
import org.openbravo.base.model.ModelProvider;
import org.openbravo.base.model.Property;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.client.kernel.event.EntityDeleteEvent;
import org.openbravo.client.kernel.event.EntityUpdateEvent;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.core.TriggerHandler;
import org.openbravo.model.ad.datamodel.Table;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.common.enterprise.Organization;

import com.etendoerp.go.schemaforge.MessageKeyedException;
import com.etendoerp.go.schemaforge.NeoMessageText;
import com.etendoerp.go.schemaforge.data.ETGOAttrDef;
import com.etendoerp.go.schemaforge.data.ETGOAttrRecordValue;
import com.etendoerp.go.schemaforge.data.SFSpec;

/**
 * Value-side refusals must never tell a user that a row of another tenant exists: such a row is left to
 * {@link AttributeTenantWriteGuard}, whose "Record not found" is then the only possible answer whatever order CDI runs
 * the two observers of the update in. Entity events are mocked; the committed path is covered by
 * {@code AttributeTenantWriteGuardIntegrationTest}.
 *
 * @covers com.etendoerp.go.attributes.AttributeValueEventHandler
 * @covers com.etendoerp.go.attributes.AttributeTenantWriteGuard
 * @covers com.etendoerp.go.attributes.CustomFieldMandatory
 */
public class AttributeValueEventHandlerTest {

  private static final String OWN_CLIENT = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
  private static final String OTHER_CLIENT = "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB";
  private static final String OWN_ORG = "11111111111111111111111111111111";
  private static final String OTHER_ORG = "22222222222222222222222222222222";

  private final AttributeValueEventHandler handler = new AttributeValueEventHandler();
  private final AttributeTenantWriteGuard guard = new AttributeTenantWriteGuard();
  private final Entity entity = mock(Entity.class);
  private final ETGOAttrRecordValue value = mock(ETGOAttrRecordValue.class);
  private final ETGOAttrDef definition = mock(ETGOAttrDef.class);
  private final Map<String, Object> current = new HashMap<>();

  private MockedStatic<ModelProvider> modelProvider;
  private MockedStatic<TriggerHandler> triggerHandler;
  private MockedStatic<OBContext> contextStatic;
  private MockedStatic<AttributeTargetResolver> resolver;
  private MockedStatic<CustomFieldTargets> targets;
  private MockedStatic<NeoMessageText> messages;

  @Before
  public void wire() throws Exception {
    resetObservedEntities();
    for (String name : new String[] { "attributeDefinition", "recordId", "client", "organization", "active" }) {
      Property property = mock(Property.class);
      when(property.getName()).thenReturn(name);
      when(entity.getProperty(name)).thenReturn(property);
    }
    when(value.getEntity()).thenReturn(entity);
    when(definition.getTable()).thenReturn(mock(Table.class));
    when(definition.getSpec()).thenReturn(mock(SFSpec.class));

    ModelProvider provider = mock(ModelProvider.class);
    when(provider.getEntity(anyString())).thenReturn(entity);
    modelProvider = mockStatic(ModelProvider.class);
    modelProvider.when(ModelProvider::getInstance).thenReturn(provider);

    triggerHandler = mockStatic(TriggerHandler.class);
    triggerHandler.when(TriggerHandler::getInstance).thenReturn(mock(TriggerHandler.class));

    OBContext context = mock(OBContext.class);
    when(context.getReadableClients()).thenReturn(new String[] { OWN_CLIENT });
    when(context.getReadableOrganizations()).thenReturn(new String[] { OWN_ORG });
    contextStatic = mockStatic(OBContext.class);
    contextStatic.when(OBContext::getOBContext).thenReturn(context);

    resolver = mockStatic(AttributeTargetResolver.class);
    targets = mockStatic(CustomFieldTargets.class);
    targets.when(() -> CustomFieldTargets.lock(any())).thenReturn(CustomFieldLock.DOCUMENT); // never null in production
    messages = mockStatic(NeoMessageText.class);
    messages.when(() -> NeoMessageText.text(anyString(), any(Object[].class)))
        .thenAnswer(invocation -> invocation.getArgument(0));
  }

  @After
  public void release() throws Exception {
    modelProvider.close();
    triggerHandler.close();
    contextStatic.close();
    resolver.close();
    targets.close();
    messages.close();
    resetObservedEntities();
  }

  private static void resetObservedEntities() throws Exception {
    for (Class<?> observer : new Class<?>[] { AttributeValueEventHandler.class, AttributeTenantWriteGuard.class }) {
      Field cache = observer.getDeclaredField("entities");
      cache.setAccessible(true);
      cache.set(null, null);
    }
  }

  private static Client client(String id) {
    Client client = mock(Client.class);
    when(client.getId()).thenReturn(id);
    return client;
  }

  /** A value row owned by {@code clientId}, in organization {@code orgId}, on a record of that client. */
  private EntityUpdateEvent updateOf(String clientId, String orgId) {
    Client owner = client(clientId);
    Organization org = mock(Organization.class);
    when(org.getId()).thenReturn(orgId);
    when(value.getClient()).thenReturn(owner);
    when(definition.getClient()).thenReturn(owner);
    BaseOBObject targetRecord = mock(BaseOBObject.class);
    when(targetRecord.get("client")).thenReturn(owner);
    resolver.when(() -> AttributeTargetResolver.findTargetRecord(any(), any(), anyString(), anyList(), any()))
        .thenReturn(targetRecord);
    resolver.when(AttributeTargetResolver::readableOrganizations).thenReturn(List.of(OWN_ORG));
    resolver.when(() -> AttributeTargetResolver.isEditable(any(), any())).thenReturn(true); // a draft (ETP-6588)
    current.put("attributeDefinition", definition);
    current.put("recordId", "RRRRRRRRRRRRRRRRRRRRRRRRRRRRRRRR");
    current.put("client", owner);
    current.put("organization", org);

    EntityUpdateEvent event = mock(EntityUpdateEvent.class);
    when(event.getTargetInstance()).thenReturn(value);
    when(event.getCurrentState(any(Property.class)))
        .thenAnswer(i -> current.get(((Property) i.getArgument(0)).getName()));
    return event;
  }

  @Test
  public void anotherTenantsValueIsLeftToTheGuardWhichAnswersNotFound() {
    EntityUpdateEvent event = updateOf(OTHER_CLIENT, OTHER_ORG);

    handler.onUpdate(event); // must not refuse with a rule: that would confirm the id exists

    try {
      guard.onUpdate(event);
      fail("the guard must refuse another tenant's row");
    } catch (MessageKeyedException e) {
      fail("a keyed refusal reveals the row: " + e.getMessageKey());
    } catch (OBException e) {
      assertEquals("Record not found", e.getMessage());
    }
  }

  @Test
  public void anotherOrganizationOfTheOwnTenantKeepsItsKeyedRefusal() {
    EntityUpdateEvent event = updateOf(OWN_CLIENT, OTHER_ORG);

    guard.onUpdate(event);
    try {
      handler.onUpdate(event);
      fail("expected the organization refusal");
    } catch (MessageKeyedException e) {
      assertEquals(ConfigurableAttributeRules.MSG_ORG_NOT_READABLE, e.getMessageKey());
    }
  }

  // --- the draft rule (a record out of draft takes no value write) ----------------------------------

  private void recordIsEditable(boolean editable) {
    resolver.when(() -> AttributeTargetResolver.isEditable(any(), any())).thenReturn(editable);
  }

  private static void assertRefusedWith(Runnable action, String expectedKey) {
    MessageKeyedException e = assertThrows(MessageKeyedException.class, action::run);
    assertEquals(expectedKey, e.getMessageKey());
  }

  @Test
  public void aValueOfARecordOutOfDraftIsRefusedOnUpdate() {
    EntityUpdateEvent event = updateOf(OWN_CLIENT, OWN_ORG);
    recordIsEditable(false);

    assertRefusedWith(() -> handler.onUpdate(event), ConfigurableAttributeRules.MSG_RECORD_NOT_EDITABLE);
  }

  /**
   * A foreign organization or a client mismatch is answered before the lifecycle: the draft refusal would tell whoever
   * cannot see the record that it exists and what state it is in.
   */
  @Test
  public void ownershipIsCheckedBeforeTheDraftRule() {
    recordIsEditable(false);
    EntityUpdateEvent foreignOrg = updateOf(OWN_CLIENT, OTHER_ORG);
    assertRefusedWith(() -> handler.onUpdate(foreignOrg), ConfigurableAttributeRules.MSG_ORG_NOT_READABLE);

    EntityUpdateEvent clientMismatch = updateOf(OWN_CLIENT, OWN_ORG);
    current.put("client", client(OTHER_CLIENT));
    assertRefusedWith(() -> handler.onUpdate(clientMismatch), ConfigurableAttributeRules.MSG_CLIENT_MISMATCH);
  }

  @Test
  public void aRecordOutsideTheWindowIsAnsweredBeforeTheDraftRule() {
    EntityUpdateEvent event = updateOf(OWN_CLIENT, OWN_ORG);
    resolver.when(() -> AttributeTargetResolver.findTargetRecord(any(), any(), anyString(), anyList(), any()))
        .thenReturn(null);
    recordIsEditable(false);

    assertRefusedWith(() -> handler.onUpdate(event), CustomFieldTargets.MSG_RECORD_OUTSIDE_WINDOW);
  }

  /** Makes the rest of the value's own rules pass, so only the lifecycle rule can refuse the update. */
  private EntityUpdateEvent passingUpdate() {
    EntityUpdateEvent event = updateOf(OWN_CLIENT, OWN_ORG);
    when(definition.isActive()).thenReturn(true);
    when(definition.getId()).thenReturn("DDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDD");
    when(definition.getDataType()).thenReturn("T");
    current.put("textValue", "red");
    when(event.getPreviousState(any(Property.class)))
        .thenAnswer(i -> current.get(((Property) i.getArgument(0)).getName())); // identity unchanged
    for (String name : new String[] { "textValue", "numberValue", "dateValue" }) {
      Property property = mock(Property.class);
      when(property.getName()).thenReturn(name);
      when(entity.getProperty(name)).thenReturn(property);
    }
    return event;
  }

  /** Past the draft rule the next refusal is the value's own: here there is none. */
  @Test
  public void aDraftRecordPassesTheDraftRule() {
    EntityUpdateEvent event = passingUpdate();
    recordIsEditable(true);

    handler.onUpdate(event);
  }

  private void definitionOfWindow(String windowName) {
    SFSpec window = mock(SFSpec.class);
    when(window.getName()).thenReturn(windowName);
    when(definition.getSpec()).thenReturn(window);
  }

  @Test
  public void theRuleOfTheDefinitionsWindowIsTheOneApplied() {
    EntityUpdateEvent event = passingUpdate();
    definitionOfWindow("payment-in");
    targets.when(() -> CustomFieldTargets.lock("payment-in")).thenReturn(CustomFieldLock.PROCESSED);
    recordIsEditable(true);

    handler.onUpdate(event);

    resolver.verify(() -> AttributeTargetResolver.isEditable(any(), org.mockito.ArgumentMatchers.eq(CustomFieldLock.PROCESSED)));
  }

  @Test
  public void aDefinitionWithoutAWindowNameGetsTheStrictestRule() {
    EntityUpdateEvent event = passingUpdate();
    when(definition.getSpec()).thenReturn(null); // never happens past the definition check; the lock lookup must not NPE
    targets.when(() -> CustomFieldTargets.lock(null)).thenReturn(CustomFieldLock.DOCUMENT);

    try {
      handler.onUpdate(event);
    } catch (MessageKeyedException e) {
      assertEquals(ConfigurableAttributeRules.MSG_DEFINITION_REQUIRED, e.getMessageKey());
    }
  }

  /**
   * End to end through the real lock table and the real column rule: a processed asset (NONE) takes a value, a
   * payment (PROCESSED) takes one while Processed=N and is refused once Processed=Y, and its refusal names the processed
   * rule, not a draft it never had.
   */
  @Test
  public void aProcessedAssetIsAcceptedAndAProcessedPaymentRefused() {
    EntityUpdateEvent asset = passingUpdate();
    definitionOfWindow("assets");
    useRealLockRule(recordWithProcessed("Y"));
    assertDoesNotThrow(() -> handler.onUpdate(asset));

    EntityUpdateEvent openPayment = passingUpdate();
    definitionOfWindow("payment-in");
    useRealLockRule(recordWithProcessed("N"));
    assertDoesNotThrow(() -> handler.onUpdate(openPayment));

    EntityUpdateEvent processedPayment = passingUpdate();
    definitionOfWindow("payment-in");
    useRealLockRule(recordWithProcessed("Y"));
    assertRefusedWith(() -> handler.onUpdate(processedPayment), ConfigurableAttributeRules.MSG_RECORD_PROCESSED);
  }

  /**
   * Stubs set after {@link #updateOf}: the real lock table and every real resolver method (the column lookup and the
   * Yes/No reading included) on the given record. Only the record lookup, which needs the DAL, stays faked.
   */
  private void useRealLockRule(BaseOBObject target) {
    resolver.close();
    resolver = mockStatic(AttributeTargetResolver.class, CALLS_REAL_METHODS); // closed by release()
    resolver.when(AttributeTargetResolver::readableOrganizations).thenReturn(List.of(OWN_ORG));
    resolver.when(() -> AttributeTargetResolver.findTargetRecord(any(), any(), anyString(), anyList(), any()))
        .thenReturn(target);
    targets.when(() -> CustomFieldTargets.lock(anyString())).thenCallRealMethod();
  }

  /** A record of the definition's client with a {@code Processed} column. */
  private BaseOBObject recordWithProcessed(Object flag) {
    Property column = mock(Property.class);
    when(column.getColumnName()).thenReturn("Processed");
    when(column.getName()).thenReturn("processed");
    Entity recordEntity = mock(Entity.class);
    when(recordEntity.getProperties()).thenReturn(List.of(column));
    BaseOBObject target = mock(BaseOBObject.class);
    when(target.getEntity()).thenReturn(recordEntity);
    when(target.get("processed")).thenReturn(flag);
    Client owner = client(OWN_CLIENT);
    when(target.get("client")).thenReturn(owner);
    return target;
  }

  // --- deleting a value ----------------------------------------------------------------------------

  private EntityDeleteEvent deleteOf() {
    when(value.get("attributeDefinition")).thenReturn(definition);
    when(value.get("recordId")).thenReturn("RRRRRRRRRRRRRRRRRRRRRRRRRRRRRRRR");
    EntityDeleteEvent event = mock(EntityDeleteEvent.class);
    when(event.getTargetInstance()).thenReturn(value);
    return event;
  }

  @Test
  public void aValueOfARecordOutOfDraftCannotBeDeleted() {
    updateOf(OWN_CLIENT, OWN_ORG); // stubs the owner and the target record the delete resolves
    EntityDeleteEvent event = deleteOf();
    recordIsEditable(false);

    assertRefusedWith(() -> handler.onDelete(event), ConfigurableAttributeRules.MSG_RECORD_NOT_EDITABLE);
  }

  /**
   * A completed order: the real lock table gives its window the DOCUMENT rule, whose answer for a record out of draft
   * ({@code AttributeTargetResolverTest}) refuses deleting its single value.
   */
  @Test
  public void aSingleValueOfACompletedDocumentCannotBeDeleted() {
    updateOf(OWN_CLIENT, OWN_ORG); // stubs the owner and the target record the delete resolves
    EntityDeleteEvent event = deleteOf();
    definitionOfWindow("sales-order");
    documentRuleAnswers(false);

    assertRefusedWith(() -> handler.onDelete(event), ConfigurableAttributeRules.MSG_RECORD_NOT_EDITABLE);
    resolver.verify(() -> AttributeTargetResolver.isEditable(any(), eq(CustomFieldLock.DOCUMENT)));
  }

  /** Re-saving a value unchanged on a draft document passes every rule: nothing refuses a no-op write. */
  @Test
  public void aNoOpUpdateOfADraftDocumentPasses() {
    EntityUpdateEvent event = passingUpdate(); // previous state == current state, value included
    definitionOfWindow("sales-order");
    documentRuleAnswers(true);

    assertDoesNotThrow(() -> handler.onUpdate(event));
    resolver.verify(() -> AttributeTargetResolver.isEditable(any(), eq(CustomFieldLock.DOCUMENT)));
  }

  /**
   * The real lock table; only the DOCUMENT rule answers {@code editable}, any other rule refuses, so a wrong lookup
   * cannot pass.
   */
  private void documentRuleAnswers(boolean editable) {
    targets.when(() -> CustomFieldTargets.lock(anyString())).thenCallRealMethod();
    resolver.when(() -> AttributeTargetResolver.isEditable(any(), any())).thenReturn(false);
    resolver.when(() -> AttributeTargetResolver.isEditable(any(), eq(CustomFieldLock.DOCUMENT))).thenReturn(editable);
  }

  @Test
  public void aValueOfADraftRecordCanBeDeleted() {
    updateOf(OWN_CLIENT, OWN_ORG); // stubs the owner and the target record the delete resolves
    EntityDeleteEvent event = deleteOf();
    recordIsEditable(true);

    handler.onDelete(event);
  }

  @Test
  public void aValueWhoseRecordIsGoneOrUnreadableIsLeftToTheDefaultHandling() {
    updateOf(OWN_CLIENT, OWN_ORG); // stubs the owner and the target record the delete resolves
    EntityDeleteEvent event = deleteOf();
    resolver.when(() -> AttributeTargetResolver.findTargetRecord(any(), any(), anyString(), anyList(), any()))
        .thenReturn(null);
    recordIsEditable(false);

    handler.onDelete(event);
  }

  @Test
  public void theDeleteLookupIsNotRestrictedToTheWindow() {
    updateOf(OWN_CLIENT, OWN_ORG); // stubs the owner and the target record the delete resolves
    EntityDeleteEvent event = deleteOf();
    recordIsEditable(true);

    handler.onDelete(event);

    resolver.verify(() -> AttributeTargetResolver.findTargetRecord(any(), any(), anyString(), anyList(),
        org.mockito.ArgumentMatchers.isNull()));
  }

  @Test
  public void aValueWithoutADefinitionTableIsLeftAlone() {
    updateOf(OWN_CLIENT, OWN_ORG); // stubs the owner and the target record the delete resolves
    EntityDeleteEvent event = deleteOf();
    when(definition.getTable()).thenReturn(null);

    handler.onDelete(event);

    resolver.verify(() -> AttributeTargetResolver.findTargetRecord(any(), any(), any(), any(), any()), never());
  }

  @Test
  public void anotherTenantsValueDeleteIsLeftToTheGuardWhichAnswersNotFound() {
    updateOf(OTHER_CLIENT, OTHER_ORG); // stubs the owner and the target record the delete resolves
    EntityDeleteEvent event = deleteOf();
    recordIsEditable(false);

    handler.onDelete(event); // a draft refusal would confirm that the row exists

    resolver.verify(() -> AttributeTargetResolver.findTargetRecord(any(), any(), any(), any(), any()), never());
    OBException refused = assertThrows(OBException.class, () -> guard.onDelete(event));
    assertEquals("Record not found", refused.getMessage());
  }

  // --- mandatory fields (ETP-6693): a mandatory value cannot be deleted or deactivated -----------------

  private void definitionIsMandatory(boolean mandatory) {
    when(definition.isActive()).thenReturn(true);
    when(definition.isMandatory()).thenReturn(mandatory);
    when(definition.getName()).thenReturn("Color");
  }

  /** The value row goes from active to {@code activeAfter}, everything else unchanged. */
  private EntityUpdateEvent updateSettingActive(boolean activeBefore, boolean activeAfter) {
    EntityUpdateEvent event = passingUpdate();
    Property active = entity.getProperty("active");
    when(event.getPreviousState(active)).thenReturn(activeBefore);
    current.put("active", activeAfter);
    return event;
  }

  @Test
  public void theActiveValueOfAMandatoryFieldCannotBeDeleted() {
    updateOf(OWN_CLIENT, OWN_ORG);
    EntityDeleteEvent event = deleteOf();
    when(value.get("active")).thenReturn(true);
    definitionIsMandatory(true);
    recordIsEditable(true);

    assertRefusedWith(() -> handler.onDelete(event), ConfigurableAttributeRules.MSG_MANDATORY);
  }

  @Test
  public void anInactiveValueOrAValueOfAnOptionalFieldCanBeDeleted() {
    updateOf(OWN_CLIENT, OWN_ORG);
    EntityDeleteEvent event = deleteOf();
    recordIsEditable(true);

    definitionIsMandatory(true);
    when(value.get("active")).thenReturn(false);
    assertDoesNotThrow(() -> handler.onDelete(event));

    definitionIsMandatory(false);
    when(value.get("active")).thenReturn(true);
    assertDoesNotThrow(() -> handler.onDelete(event));

    definitionIsMandatory(true);
    when(definition.isActive()).thenReturn(false); // an inactive definition is neither required nor protected
    assertDoesNotThrow(() -> handler.onDelete(event));
  }

  /** Ownership and lock answer first: a closed record keeps its own refusal, an orphan or foreign row none. */
  @Test
  public void theMandatoryDeleteRefusalComesAfterTheLockAndOwnershipChecks() {
    updateOf(OWN_CLIENT, OWN_ORG);
    EntityDeleteEvent event = deleteOf();
    when(value.get("active")).thenReturn(true);
    definitionIsMandatory(true);

    recordIsEditable(false);
    assertRefusedWith(() -> handler.onDelete(event), ConfigurableAttributeRules.MSG_RECORD_NOT_EDITABLE);

    recordIsEditable(true);
    resolver.when(() -> AttributeTargetResolver.findTargetRecord(any(), any(), anyString(), anyList(), any()))
        .thenReturn(null); // an orphan: nothing is left without the value
    assertDoesNotThrow(() -> handler.onDelete(event));
  }

  @Test
  public void anotherTenantsMandatoryValueDeleteIsLeftToTheGuard() {
    updateOf(OTHER_CLIENT, OTHER_ORG);
    EntityDeleteEvent event = deleteOf();
    when(value.get("active")).thenReturn(true);
    definitionIsMandatory(true);
    recordIsEditable(true);

    assertDoesNotThrow(() -> handler.onDelete(event)); // a keyed refusal would confirm that the row exists
  }

  @Test
  public void deactivatingTheValueOfAMandatoryFieldIsRefused() {
    EntityUpdateEvent event = updateSettingActive(true, false);
    definitionIsMandatory(true);
    recordIsEditable(true);

    assertRefusedWith(() -> handler.onUpdate(event), ConfigurableAttributeRules.MSG_MANDATORY);
  }

  @Test
  public void deactivatingAValueOfAnOptionalFieldOrReactivatingOneIsAccepted() {
    recordIsEditable(true);

    EntityUpdateEvent optional = updateSettingActive(true, false);
    definitionIsMandatory(false);
    assertDoesNotThrow(() -> handler.onUpdate(optional));

    EntityUpdateEvent reactivation = updateSettingActive(false, true);
    definitionIsMandatory(true);
    assertDoesNotThrow(() -> handler.onUpdate(reactivation));

    EntityUpdateEvent stillActive = updateSettingActive(true, true);
    assertDoesNotThrow(() -> handler.onUpdate(stillActive));
  }

  @Test
  public void theMandatoryDeactivationRefusalComesAfterTheLockAndOwnershipChecks() {
    definitionIsMandatory(true);
    EntityUpdateEvent locked = updateSettingActive(true, false);
    recordIsEditable(false);
    assertRefusedWith(() -> handler.onUpdate(locked), ConfigurableAttributeRules.MSG_RECORD_NOT_EDITABLE);

    recordIsEditable(true);
    EntityUpdateEvent foreignOrg = updateOf(OWN_CLIENT, OTHER_ORG);
    assertRefusedWith(() -> handler.onUpdate(foreignOrg), ConfigurableAttributeRules.MSG_ORG_NOT_READABLE);
  }

  @Test
  public void anotherTenantsMandatoryValueDeactivationIsLeftToTheGuard() {
    EntityUpdateEvent event = updateOf(OTHER_CLIENT, OTHER_ORG);
    definitionIsMandatory(true);
    when(event.getPreviousState(entity.getProperty("active"))).thenReturn(true);
    current.put("active", false);

    assertDoesNotThrow(() -> handler.onUpdate(event));
  }
}
