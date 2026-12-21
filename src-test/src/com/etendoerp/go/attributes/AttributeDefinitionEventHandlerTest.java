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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.Map;

import org.hibernate.Session;
import org.hibernate.query.Query;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.jupiter.api.function.Executable;
import org.mockito.MockedStatic;
import org.openbravo.base.model.Entity;
import org.openbravo.base.model.ModelProvider;
import org.openbravo.base.model.Property;
import org.openbravo.base.exception.OBException;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.client.kernel.event.EntityDeleteEvent;
import org.openbravo.client.kernel.event.EntityNewEvent;
import org.openbravo.client.kernel.event.EntityPersistenceEvent;
import org.openbravo.client.kernel.event.EntityUpdateEvent;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.core.TriggerHandler;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.access.Role;
import org.openbravo.model.ad.datamodel.Table;
import org.openbravo.model.ad.system.Client;

import com.etendoerp.go.schemaforge.MessageKeyedException;
import com.etendoerp.go.schemaforge.NeoMessageText;
import com.etendoerp.go.schemaforge.data.ETGOAttrDef;
import com.etendoerp.go.schemaforge.data.SFSpec;

/**
 * Definition-side rules of custom fields: the window must accept custom fields, the AD table is derived from the
 * window and never taken from the request, the type must be supported, and neither type nor window may change once
 * the definition has values. Entity events are mocked; the committed behaviour is covered by
 * {@code ProductAttributeValueRulesIntegrationTest}.
 *
 * @covers com.etendoerp.go.attributes.AttributeDefinitionEventHandler
 */
public class AttributeDefinitionEventHandlerTest {

  private static final String DEFINITION_ID = "DDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDD";
  private static final String OWN_CLIENT = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
  private static final String OTHER_CLIENT = "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB";

  private final AttributeDefinitionEventHandler handler = new AttributeDefinitionEventHandler();
  private final Entity entity = mock(Entity.class);
  private final Map<String, Property> properties = new HashMap<>();
  private final Map<String, Object> current = new HashMap<>();
  private final Map<String, Object> previous = new HashMap<>();
  private final ETGOAttrDef definition = mock(ETGOAttrDef.class);
  private final Table derivedTable = mock(Table.class);
  private final Table requestTable = mock(Table.class);

  private MockedStatic<ModelProvider> modelProvider;
  private MockedStatic<TriggerHandler> triggerHandler;
  private MockedStatic<CustomFieldTargets> targets;
  private MockedStatic<AttributeTargetResolver> resolver;
  private MockedStatic<OBDal> dalStatic;
  private MockedStatic<NeoMessageText> messages;
  private MockedStatic<OBContext> contextStatic;
  /** The session's role: the System Administrator unless a test says otherwise (ETP-6865). */
  private final Role role = mock(Role.class);
  private Query<Long> valuesQuery;

  @Before
  @SuppressWarnings("unchecked")
  public void wire() throws Exception {
    setObservedEntityCache(null);
    for (String name : new String[] { ETGOAttrDef.PROPERTY_SPEC, ETGOAttrDef.PROPERTY_TABLE,
        ETGOAttrDef.PROPERTY_DATATYPE, ETGOAttrDef.PROPERTY_MANDATORY, ETGOAttrDef.PROPERTY_ACTIVE,
        ETGOAttrDef.PROPERTY_SEARCHKEY }) {
      Property property = mock(Property.class);
      when(property.getName()).thenReturn(name);
      properties.put(name, property);
      when(entity.getProperty(name)).thenReturn(property);
    }
    when(definition.getEntity()).thenReturn(entity);
    when(definition.getId()).thenReturn(DEFINITION_ID);
    ownedBy(OWN_CLIENT);
    OBContext context = mock(OBContext.class);
    when(context.getReadableClients()).thenReturn(new String[] { OWN_CLIENT });
    when(role.getId()).thenReturn("0");
    when(context.getRole()).thenReturn(role);
    contextStatic = mockStatic(OBContext.class);
    contextStatic.when(OBContext::getOBContext).thenReturn(context);

    ModelProvider provider = mock(ModelProvider.class);
    when(provider.getEntity(ETGOAttrDef.ENTITY_NAME)).thenReturn(entity);
    modelProvider = mockStatic(ModelProvider.class);
    modelProvider.when(ModelProvider::getInstance).thenReturn(provider);

    TriggerHandler triggers = mock(TriggerHandler.class);
    when(triggers.isDisabled()).thenReturn(false);
    triggerHandler = mockStatic(TriggerHandler.class);
    triggerHandler.when(TriggerHandler::getInstance).thenReturn(triggers);

    targets = mockStatic(CustomFieldTargets.class, CALLS_REAL_METHODS);
    targets.when(() -> CustomFieldTargets.table(any(SFSpec.class))).thenReturn(derivedTable);
    resolver = mockStatic(AttributeTargetResolver.class);

    valuesQuery = mock(Query.class);
    Session session = mock(Session.class);
    when(session.createQuery(anyString(), any(Class.class))).thenReturn(valuesQuery);
    OBDal dal = mock(OBDal.class);
    when(dal.getSession()).thenReturn(session);
    dalStatic = mockStatic(OBDal.class);
    dalStatic.when(OBDal::getInstance).thenReturn(dal);

    messages = mockStatic(NeoMessageText.class);
    messages.when(() -> NeoMessageText.text(anyString(), any(Object[].class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    current.put(ETGOAttrDef.PROPERTY_TABLE, requestTable);
    current.put(ETGOAttrDef.PROPERTY_DATATYPE, "T");
    // ETP-6584: a valid code that the updates below leave unchanged (the code is frozen after creation).
    current.put(ETGOAttrDef.PROPERTY_SEARCHKEY, "CF_TEST");
    previous.put(ETGOAttrDef.PROPERTY_SEARCHKEY, "CF_TEST");
  }

  @After
  public void release() throws Exception {
    modelProvider.close();
    triggerHandler.close();
    targets.close();
    resolver.close();
    dalStatic.close();
    messages.close();
    contextStatic.close();
    setObservedEntityCache(null);
  }

  private static void setObservedEntityCache(Entity[] value) throws Exception {
    for (Class<?> observer : new Class<?>[] { AttributeDefinitionEventHandler.class, AttributeTenantWriteGuard.class }) {
      Field cache = observer.getDeclaredField("entities");
      cache.setAccessible(true);
      cache.set(null, value);
    }
  }

  private void ownedBy(String clientId) {
    Client client = mock(Client.class);
    when(client.getId()).thenReturn(clientId);
    when(definition.getClient()).thenReturn(client);
  }

  private static SFSpec spec(String id, String name) {
    SFSpec spec = mock(SFSpec.class);
    when(spec.getId()).thenReturn(id);
    when(spec.getName()).thenReturn(name);
    return spec;
  }

  private static String nameOf(Object property) {
    return ((Property) property).getName();
  }

  private void wire(EntityPersistenceEvent event) {
    when(event.getTargetInstance()).thenReturn(definition);
    when(event.getCurrentState(any(Property.class)))
        .thenAnswer(invocation -> current.get(nameOf(invocation.getArgument(0))));
    doAnswer(invocation -> {
      current.put(nameOf(invocation.getArgument(0)), invocation.getArgument(1));
      return null;
    }).when(event).setCurrentState(any(Property.class), any());
  }

  private EntityNewEvent insert() {
    EntityNewEvent event = mock(EntityNewEvent.class);
    wire(event);
    return event;
  }

  private EntityUpdateEvent update() {
    EntityUpdateEvent event = mock(EntityUpdateEvent.class);
    wire(event);
    when(event.getPreviousState(any(Property.class)))
        .thenAnswer(invocation -> previous.get(nameOf(invocation.getArgument(0))));
    return event;
  }

  private void definitionHasValues(long count) {
    when(valuesQuery.uniqueResult()).thenReturn(count);
  }

  /** A refusal is a keyed exception, so NEO answers it 422 with the key in {@code messageKeys}, not a 500. */
  private static void assertRefused(Runnable action, String expectedKey) {
    try {
      action.run();
      fail("expected a refusal keyed " + expectedKey);
    } catch (MessageKeyedException e) {
      assertEquals(expectedKey, e.getMessageKey());
    }
  }

  // --- the window --------------------------------------------------------------------------------

  @Test
  public void observesTheAttributeDefinitionEntity() {
    Entity[] observed = handler.getObservedEntities();

    assertEquals(1, observed.length);
    assertSame(entity, observed[0]);
  }

  @Test
  public void aWindowThatDoesNotAcceptCustomFieldsIsRefused() {
    current.put(ETGOAttrDef.PROPERTY_SPEC, spec("S1", "bank-statement"));
    EntityNewEvent event = insert();

    assertRefused(() -> handler.onNew(event), CustomFieldTargets.MSG_WINDOW_NOT_ALLOWED);
    verify(event, never()).setCurrentState(any(Property.class), any());
  }

  @Test
  public void aDefinitionWithoutAWindowIsRefused() {
    current.put(ETGOAttrDef.PROPERTY_SPEC, null);
    EntityNewEvent event = insert();

    assertRefused(() -> handler.onNew(event), CustomFieldTargets.MSG_WINDOW_NOT_ALLOWED);
  }

  @Test
  public void anAllowedWindowIsAccepted() {
    current.put(ETGOAttrDef.PROPERTY_SPEC, spec("S1", "sales-order"));

    handler.onNew(insert());
  }

  // --- who configures (ETP-6865) ------------------------------------------------------------------

  /** Classic and /ws/dal skip the NEO gate: the observer refuses a role that only has the window. */
  @Test
  public void aRoleThatIsNotAnAdministratorCannotCreateChangeOrDeleteADefinition() {
    when(role.getId()).thenReturn("QA_TESTING_ADMIN");
    when(role.isClientAdmin()).thenReturn(false);
    current.put(ETGOAttrDef.PROPERTY_SPEC, spec("S1", "sales-order"));
    previous.put(ETGOAttrDef.PROPERTY_SPEC, current.get(ETGOAttrDef.PROPERTY_SPEC));
    previous.put(ETGOAttrDef.PROPERTY_DATATYPE, "T");
    definitionHasValues(0L);
    EntityDeleteEvent delete = mock(EntityDeleteEvent.class);
    when(delete.getTargetInstance()).thenReturn(definition);

    assertRefused(() -> handler.onNew(insert()), CustomFieldsAdminGate.MSG_ADMIN_ONLY);
    assertRefused(() -> handler.onUpdate(update()), CustomFieldsAdminGate.MSG_ADMIN_ONLY);
    assertRefused(() -> handler.onDelete(delete), CustomFieldsAdminGate.MSG_ADMIN_ONLY);
  }

  @Test
  public void aClientAdminCanCreateADefinition() {
    when(role.getId()).thenReturn("GO_ADMIN");
    when(role.isClientAdmin()).thenReturn(true);
    current.put(ETGOAttrDef.PROPERTY_SPEC, spec("S1", "sales-order"));
    EntityNewEvent event = insert();

    handler.onNew(event);

    // the rules after the gate ran: the table was derived from the window
    verify(event).setCurrentState(properties.get(ETGOAttrDef.PROPERTY_TABLE), derivedTable);
  }

  private void actAsARoleThatIsNotAnAdministrator() {
    when(role.getId()).thenReturn("QA_TESTING_ADMIN");
    when(role.isClientAdmin()).thenReturn(false);
  }

  /** The neutral refusal of another tenant's row: never a keyed one, which would confirm that the id exists. */
  private static void assertOnlyRecordNotFound(Executable write) {
    OBException refused = assertThrows(OBException.class, write);
    assertFalse("a keyed refusal reveals the row", refused instanceof MessageKeyedException);
    assertEquals("Record not found", refused.getMessage());
  }

  /** The tenant check runs before the admin gate, so a non-admin cannot probe another client's ids either. */
  @Test
  public void aNonAdministratorOnAnotherTenantsDefinitionGetsOnlyRecordNotFound() {
    actAsARoleThatIsNotAnAdministrator();
    ownedBy(OTHER_CLIENT);
    current.put(ETGOAttrDef.PROPERTY_SPEC, spec("S1", "sales-order"));
    previous.put(ETGOAttrDef.PROPERTY_SPEC, current.get(ETGOAttrDef.PROPERTY_SPEC));
    previous.put(ETGOAttrDef.PROPERTY_DATATYPE, "T");
    EntityUpdateEvent update = update();

    assertDoesNotThrow(() -> handler.onUpdate(update));
    assertOnlyRecordNotFound(() -> new AttributeTenantWriteGuard().onUpdate(update));
    assertOnlyRecordNotFound(() -> handler.onDelete(deletion()));
    verify(valuesQuery, never()).uniqueResult();
  }

  /** The rule reads the session's role, not the administrator mode code may have entered on the user's behalf. */
  @Test
  public void aNonAdministratorIsRefusedEvenInAdministratorMode() {
    actAsARoleThatIsNotAnAdministrator();
    OBContext context = OBContext.getOBContext();
    when(context.isInAdministratorMode()).thenReturn(true);
    current.put(ETGOAttrDef.PROPERTY_SPEC, spec("S1", "sales-order"));
    previous.put(ETGOAttrDef.PROPERTY_SPEC, current.get(ETGOAttrDef.PROPERTY_SPEC));
    previous.put(ETGOAttrDef.PROPERTY_DATATYPE, "T");
    valuesInOtherClients(0L, 0L);

    assertRefused(() -> handler.onNew(insert()), CustomFieldsAdminGate.MSG_ADMIN_ONLY);
    assertRefused(() -> handler.onUpdate(update()), CustomFieldsAdminGate.MSG_ADMIN_ONLY);
    assertRefused(() -> handler.onDelete(deletion()), CustomFieldsAdminGate.MSG_ADMIN_ONLY);
  }

  // --- the table ---------------------------------------------------------------------------------

  @Test
  public void theTableIsDerivedFromTheWindowEvenWhenTheRequestSendsAnother() {
    current.put(ETGOAttrDef.PROPERTY_SPEC, spec("S1", "sales-order"));
    EntityNewEvent event = insert();

    handler.onNew(event);

    assertSame("the table of the window header replaces the one the request sent", derivedTable,
        current.get(ETGOAttrDef.PROPERTY_TABLE));
    verify(event).setCurrentState(properties.get(ETGOAttrDef.PROPERTY_TABLE), derivedTable);
    resolver.verify(() -> AttributeTargetResolver.entity(derivedTable));
  }

  @Test
  public void theTableIsDerivedOnUpdateToo() {
    SFSpec spec = spec("S1", "purchase-order");
    current.put(ETGOAttrDef.PROPERTY_SPEC, spec);
    previous.put(ETGOAttrDef.PROPERTY_SPEC, spec);
    previous.put(ETGOAttrDef.PROPERTY_DATATYPE, "T");

    handler.onUpdate(update());

    assertSame(derivedTable, current.get(ETGOAttrDef.PROPERTY_TABLE));
  }

  // --- the type ----------------------------------------------------------------------------------

  @Test
  public void anUnsupportedTypeIsRefused() {
    current.put(ETGOAttrDef.PROPERTY_SPEC, spec("S1", "sales-order"));
    current.put(ETGOAttrDef.PROPERTY_DATATYPE, "R");

    assertRefused(() -> handler.onNew(insert()), ConfigurableAttributeRules.MSG_UNSUPPORTED_TYPE);
  }

  // --- the code (ETP-6584) ---------------------------------------------------------------------------

  @Test
  public void aNewDefinitionWithACodeOutsideThePatternIsRefused() {
    current.put(ETGOAttrDef.PROPERTY_SPEC, spec("S1", "sales-order"));
    for (String code : new String[] { "with space", "x".repeat(61), "" }) {
      current.put(ETGOAttrDef.PROPERTY_SEARCHKEY, code);

      assertRefused(() -> handler.onNew(insert()), ConfigurableAttributeRules.MSG_CODE_INVALID);
    }
  }

  @Test
  public void aNewDefinitionWithASixtyCharacterCodeIsAccepted() {
    current.put(ETGOAttrDef.PROPERTY_SPEC, spec("S1", "sales-order"));
    current.put(ETGOAttrDef.PROPERTY_SEARCHKEY, "x".repeat(60));

    handler.onNew(insert());

    assertSame(derivedTable, current.get(ETGOAttrDef.PROPERTY_TABLE));
  }

  @Test
  public void changingTheCodeOfADefinitionWithoutValuesIsRefused() {
    SFSpec spec = spec("S1", "sales-order");
    current.put(ETGOAttrDef.PROPERTY_SPEC, spec);
    previous.put(ETGOAttrDef.PROPERTY_SPEC, spec);
    previous.put(ETGOAttrDef.PROPERTY_DATATYPE, "T");
    current.put(ETGOAttrDef.PROPERTY_SEARCHKEY, "CF_RENAMED");
    definitionHasValues(0L);

    assertRefused(() -> handler.onUpdate(update()), ConfigurableAttributeRules.MSG_CODE_LOCKED);
  }

  @Test
  public void changingTheCodeOfADefinitionWithValuesIsRefused() {
    SFSpec spec = spec("S1", "sales-order");
    current.put(ETGOAttrDef.PROPERTY_SPEC, spec);
    previous.put(ETGOAttrDef.PROPERTY_SPEC, spec);
    previous.put(ETGOAttrDef.PROPERTY_DATATYPE, "T");
    current.put(ETGOAttrDef.PROPERTY_SEARCHKEY, "CF_RENAMED");
    definitionHasValues(4L);

    assertRefused(() -> handler.onUpdate(update()), ConfigurableAttributeRules.MSG_CODE_LOCKED);
  }

  /** A code created before the pattern existed is frozen, not re-validated: an unrelated update still saves. */
  @Test
  public void anUnchangedLegacyCodeOutsideThePatternIsAcceptedOnUpdate() {
    SFSpec spec = spec("S1", "sales-order");
    current.put(ETGOAttrDef.PROPERTY_SPEC, spec);
    previous.put(ETGOAttrDef.PROPERTY_SPEC, spec);
    previous.put(ETGOAttrDef.PROPERTY_DATATYPE, "T");
    current.put(ETGOAttrDef.PROPERTY_SEARCHKEY, "legacy code");
    previous.put(ETGOAttrDef.PROPERTY_SEARCHKEY, "legacy code");

    handler.onUpdate(update());

    assertSame(derivedTable, current.get(ETGOAttrDef.PROPERTY_TABLE));
  }

  // --- type and window changes -------------------------------------------------------------------

  @Test
  public void aTypeChangeWithExistingValuesIsRefused() {
    SFSpec spec = spec("S1", "sales-order");
    current.put(ETGOAttrDef.PROPERTY_SPEC, spec);
    previous.put(ETGOAttrDef.PROPERTY_SPEC, spec);
    current.put(ETGOAttrDef.PROPERTY_DATATYPE, "N");
    previous.put(ETGOAttrDef.PROPERTY_DATATYPE, "T");
    definitionHasValues(3L);

    assertRefused(() -> handler.onUpdate(update()), ConfigurableAttributeRules.MSG_TYPE_LOCKED);
  }

  @Test
  public void aWindowChangeWithExistingValuesIsRefused() {
    current.put(ETGOAttrDef.PROPERTY_SPEC, spec("S2", "purchase-order"));
    previous.put(ETGOAttrDef.PROPERTY_SPEC, spec("S1", "sales-order"));
    previous.put(ETGOAttrDef.PROPERTY_DATATYPE, "T");
    definitionHasValues(1L);

    assertRefused(() -> handler.onUpdate(update()), ConfigurableAttributeRules.MSG_TYPE_LOCKED);
  }

  @Test
  public void aTypeOrWindowChangeWithoutValuesIsAccepted() {
    current.put(ETGOAttrDef.PROPERTY_SPEC, spec("S2", "purchase-order"));
    previous.put(ETGOAttrDef.PROPERTY_SPEC, spec("S1", "sales-order"));
    current.put(ETGOAttrDef.PROPERTY_DATATYPE, "N");
    previous.put(ETGOAttrDef.PROPERTY_DATATYPE, "T");
    definitionHasValues(0L);

    handler.onUpdate(update());

    assertSame(derivedTable, current.get(ETGOAttrDef.PROPERTY_TABLE));
  }

  @Test
  public void anUpdateThatChangesNeitherTypeNorWindowNeverLooksForValues() {
    current.put(ETGOAttrDef.PROPERTY_SPEC, spec("S1", "sales-order"));
    previous.put(ETGOAttrDef.PROPERTY_SPEC, spec("S1", "sales-order"));
    previous.put(ETGOAttrDef.PROPERTY_DATATYPE, "T");

    handler.onUpdate(update());

    verify(valuesQuery, never()).uniqueResult();
  }

  @Test
  public void aMissingPreviousWindowIsNotAWindowChange() {
    current.put(ETGOAttrDef.PROPERTY_SPEC, spec("S1", "sales-order"));
    previous.put(ETGOAttrDef.PROPERTY_DATATYPE, "T");

    handler.onUpdate(update());

    verify(valuesQuery, never()).uniqueResult();
    assertNull(previous.get(ETGOAttrDef.PROPERTY_SPEC));
  }

  // --- tenant isolation ----------------------------------------------------------------------------

  /**
   * Another tenant's definition gets no rule of this handler, only {@link AttributeTenantWriteGuard}'s neutral
   * "Record not found": a keyed refusal (here the type lock) would confirm that the id exists in another client,
   * and the two observers of the update run in no fixed order.
   */
  @Test
  public void anotherTenantsDefinitionIsLeftToTheGuard() {
    ownedBy(OTHER_CLIENT);
    current.put(ETGOAttrDef.PROPERTY_SPEC, spec("S2", "purchase-order"));
    previous.put(ETGOAttrDef.PROPERTY_SPEC, spec("S1", "sales-order"));
    previous.put(ETGOAttrDef.PROPERTY_DATATYPE, "T");
    definitionHasValues(1L);

    handler.onUpdate(update());

    verify(valuesQuery, never()).uniqueResult();
    assertSame(requestTable, current.get(ETGOAttrDef.PROPERTY_TABLE));
  }

  // --- deleting a definition ------------------------------------------------------------------------

  private EntityDeleteEvent deletion() {
    EntityDeleteEvent event = mock(EntityDeleteEvent.class);
    when(event.getTargetInstance()).thenReturn(definition);
    return event;
  }

  /** Foreign values first, then own values: {@code onDelete} asks the two counts in that order. */
  private void valuesInOtherClients(long foreign, long own) {
    when(valuesQuery.uniqueResult()).thenReturn(foreign, own);
  }

  @Test
  public void aDefinitionWithValuesCannotBeDeleted() {
    valuesInOtherClients(0L, 2L);

    assertRefused(() -> handler.onDelete(deletion()), ConfigurableAttributeRules.MSG_DEFINITION_IN_USE);
  }

  /** ETP-6865: a client admin passes the gate and meets the existing in-use refusal, not the admin one. */
  @Test
  public void aClientAdminDeletingADefinitionWithValuesGetsTheInUseRefusal() {
    when(role.getId()).thenReturn("GO_ADMIN");
    when(role.isClientAdmin()).thenReturn(true);
    valuesInOtherClients(0L, 2L);

    assertRefused(() -> handler.onDelete(deletion()), ConfigurableAttributeRules.MSG_DEFINITION_IN_USE);
  }

  /** ETP-6865: the admin gate runs before the in-use check, so a non-admin never learns the definition has values. */
  @Test
  public void aNonAdministratorDeletingADefinitionWithValuesGetsTheAdminRefusal() {
    actAsARoleThatIsNotAnAdministrator();
    valuesInOtherClients(0L, 2L);

    assertRefused(() -> handler.onDelete(deletion()), CustomFieldsAdminGate.MSG_ADMIN_ONLY);
    verify(valuesQuery, org.mockito.Mockito.times(1)).uniqueResult(); // the foreign count only, never the own one
  }

  @Test
  public void aDefinitionWithoutValuesCanBeDeleted() {
    valuesInOtherClients(0L, 0L);

    handler.onDelete(deletion());

    verify(valuesQuery, org.mockito.Mockito.times(2)).uniqueResult();
  }

  @Test
  public void aDefinitionOfAnotherClientAnswersNotFoundBeforeAnyCount() {
    ownedBy(OTHER_CLIENT);
    valuesInOtherClients(1L, 1L);

    OBException refused = assertThrows(OBException.class, () -> handler.onDelete(deletion()));

    assertEquals("Record not found", refused.getMessage());
    verify(valuesQuery, never()).uniqueResult();
  }

  /** A value of another client on an own definition is corrupt data: it must not turn into a keyed refusal. */
  @Test
  public void aCorruptCrossClientValueAnswersNotFoundNeverTheInUseRefusal() {
    valuesInOtherClients(1L, 1L);

    OBException refused = assertThrows(OBException.class, () -> handler.onDelete(deletion()));

    assertEquals("Record not found", refused.getMessage());
  }

  @Test
  public void theForeignValueCountIsBoundToTheOwnersClient() {
    valuesInOtherClients(0L, 0L);

    handler.onDelete(deletion());

    verify(valuesQuery).setParameter("definition", DEFINITION_ID);
    verify(valuesQuery).setParameter("client", OWN_CLIENT);
  }

  @Test
  public void anotherEntityOfTheObservedTypeIsIgnored() {
    EntityDeleteEvent event = mock(EntityDeleteEvent.class);
    BaseOBObject other = mock(BaseOBObject.class);
    when(other.getEntity()).thenReturn(entity);
    when(event.getTargetInstance()).thenReturn(other);

    handler.onDelete(event);

    verify(valuesQuery, never()).uniqueResult();
  }

  // --- mandatory list fields (ETP-6693) --------------------------------------------------------------

  private void mandatoryList(boolean mandatory, boolean active, String type) {
    current.put(ETGOAttrDef.PROPERTY_SPEC, spec("S1", "sales-order"));
    current.put(ETGOAttrDef.PROPERTY_DATATYPE, type);
    current.put(ETGOAttrDef.PROPERTY_MANDATORY, mandatory);
    current.put(ETGOAttrDef.PROPERTY_ACTIVE, active);
  }

  private void previousState(boolean mandatory, boolean active, String type) {
    previous.put(ETGOAttrDef.PROPERTY_SPEC, current.get(ETGOAttrDef.PROPERTY_SPEC));
    previous.put(ETGOAttrDef.PROPERTY_DATATYPE, type);
    previous.put(ETGOAttrDef.PROPERTY_MANDATORY, mandatory);
    previous.put(ETGOAttrDef.PROPERTY_ACTIVE, active);
  }

  private void activeOptions(long count) {
    when(valuesQuery.uniqueResult()).thenReturn(count);
  }

  @Test
  public void aListMadeMandatoryWithoutAnActiveOptionIsRefused() {
    mandatoryList(true, true, "L");
    previousState(false, true, "L");
    activeOptions(0L);

    assertRefused(() -> handler.onUpdate(update()), ConfigurableAttributeRules.MSG_MANDATORY_LIST_NEEDS_OPTION);
  }

  @Test
  public void aListMadeMandatoryWithAnActiveOptionIsAccepted() {
    mandatoryList(true, true, "L");
    previousState(false, true, "L");
    activeOptions(1L);

    handler.onUpdate(update());
  }

  @Test
  public void aNewMandatoryListIsRefusedBecauseItHasNoOptionYet() {
    mandatoryList(true, true, "L");
    activeOptions(0L);

    assertRefused(() -> handler.onNew(insert()), ConfigurableAttributeRules.MSG_MANDATORY_LIST_NEEDS_OPTION);
  }

  @Test
  public void reactivatingOrRetypingAMandatoryListWithoutAnOptionIsRefused() {
    mandatoryList(true, true, "L");
    previousState(true, false, "L"); // reactivation
    activeOptions(0L);
    assertRefused(() -> handler.onUpdate(update()), ConfigurableAttributeRules.MSG_MANDATORY_LIST_NEEDS_OPTION);

    previousState(true, true, "T"); // type changed to list
    assertRefused(() -> handler.onUpdate(update()), ConfigurableAttributeRules.MSG_MANDATORY_LIST_NEEDS_OPTION);
  }

  @Test
  public void anAlreadyBoundMandatoryListIsNotCheckedAgain() {
    mandatoryList(true, true, "L");
    previousState(true, true, "L");

    handler.onUpdate(update());

    verify(valuesQuery, never()).uniqueResult();
  }

  @Test
  public void anOptionalInactiveOrNonListFieldNeedsNoOption() {
    activeOptions(0L);
    mandatoryList(false, true, "L");
    previousState(false, true, "L");
    handler.onUpdate(update());

    mandatoryList(true, false, "L");
    handler.onUpdate(update());

    mandatoryList(true, true, "T");
    previousState(false, true, "T");
    handler.onUpdate(update());

    verify(valuesQuery, never()).uniqueResult();
  }
}
