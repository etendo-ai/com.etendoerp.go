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
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.Map;

import org.hibernate.Session;
import org.hibernate.engine.spi.EntityEntry;
import org.hibernate.engine.spi.PersistenceContext;
import org.hibernate.engine.spi.SessionImplementor;
import org.hibernate.engine.spi.Status;
import org.hibernate.query.Query;
import org.hibernate.query.spi.QueryImplementor;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.jupiter.api.function.Executable;
import org.mockito.MockedStatic;
import org.openbravo.base.exception.OBException;
import org.openbravo.base.model.Entity;
import org.openbravo.base.model.ModelProvider;
import org.openbravo.base.model.Property;
import org.openbravo.base.structure.Traceable;
import org.openbravo.client.kernel.event.EntityDeleteEvent;
import org.openbravo.client.kernel.event.EntityNewEvent;
import org.openbravo.client.kernel.event.EntityUpdateEvent;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.core.TriggerHandler;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.access.Role;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.common.enterprise.Organization;

import com.etendoerp.go.schemaforge.MessageKeyedException;
import com.etendoerp.go.schemaforge.NeoMessageText;
import com.etendoerp.go.schemaforge.data.ETGOAttrDef;
import com.etendoerp.go.schemaforge.data.ETGOAttrDefOption;

/**
 * Lifecycle rules of list-field options: an option a value uses keeps its key and stays active, and the entity is
 * audited like every other one. Entity events are mocked.
 *
 * @covers com.etendoerp.go.attributes.AttributeOptionEventHandler
 * @covers com.etendoerp.go.attributes.CustomFieldMandatory
 */
public class AttributeOptionEventHandlerTest {

  private static final String CLIENT_ID = "CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC";
  private static final String ORG_ID = "OOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOO";

  private final AttributeOptionEventHandler handler = new AttributeOptionEventHandler();
  private final Entity entity = mock(Entity.class);
  private final ETGOAttrDefOption option = mock(ETGOAttrDefOption.class);
  private final ETGOAttrDef definition = mock(ETGOAttrDef.class);
  private final Map<String, Object> current = new HashMap<>();
  private final Map<String, Object> previous = new HashMap<>();

  private MockedStatic<ModelProvider> modelProvider;
  private MockedStatic<TriggerHandler> triggerHandler;
  private MockedStatic<OBDal> dalStatic;
  private MockedStatic<OBContext> contextStatic;
  /** The session's role: the System Administrator unless a test says otherwise (ETP-6865). */
  private final Role role = mock(Role.class);
  private MockedStatic<NeoMessageText> messages;
  private Query<Long> usage;
  private PersistenceContext persistence;

  @Before
  @SuppressWarnings("unchecked")
  public void wire() throws Exception {
    setObservedEntityCache(null);
    for (String name : new String[] { ETGOAttrDefOption.PROPERTY_ATTRIBUTEDEFINITION, ETGOAttrDefOption.PROPERTY_VALUE,
        ETGOAttrDefOption.PROPERTY_NAME, ETGOAttrDefOption.PROPERTY_ACTIVE }) {
      Property property = mock(Property.class);
      when(property.getName()).thenReturn(name);
      when(entity.getProperty(name)).thenReturn(property);
    }
    Client client = mock(Client.class);
    when(client.getId()).thenReturn(CLIENT_ID);
    Organization org = mock(Organization.class);
    when(org.getId()).thenReturn(ORG_ID);
    when(option.getEntity()).thenReturn(entity);
    when(option.getClient()).thenReturn(client);
    when(option.getOrganization()).thenReturn(org);
    when(option.getAttributeDefinition()).thenReturn(definition);
    when(option.getValue()).thenReturn("A");
    when(definition.getId()).thenReturn("DDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDD");
    when(definition.getClient()).thenReturn(client);
    when(definition.getDataType()).thenReturn(ConfigurableAttributeRules.TYPE_ENUM);

    ModelProvider provider = mock(ModelProvider.class);
    when(provider.getEntity(anyString())).thenReturn(entity);
    modelProvider = mockStatic(ModelProvider.class);
    modelProvider.when(ModelProvider::getInstance).thenReturn(provider);

    TriggerHandler triggers = mock(TriggerHandler.class);
    triggerHandler = mockStatic(TriggerHandler.class);
    triggerHandler.when(TriggerHandler::getInstance).thenReturn(triggers);

    usage = mock(QueryImplementor.class); // the session mock also implements SessionImplementor
    Session session = mock(Session.class, withSettings().extraInterfaces(SessionImplementor.class));
    persistence = mock(PersistenceContext.class);
    when(((SessionImplementor) session).getPersistenceContext()).thenReturn(persistence);
    when(session.createQuery(anyString(), any(Class.class))).thenReturn(usage);
    OBDal dal = mock(OBDal.class);
    when(dal.getSession()).thenReturn(session);
    dalStatic = mockStatic(OBDal.class);
    dalStatic.when(OBDal::getInstance).thenReturn(dal);

    OBContext context = mock(OBContext.class);
    when(context.getReadableClients()).thenReturn(new String[] { CLIENT_ID });
    when(context.getReadableOrganizations()).thenReturn(new String[] { ORG_ID });
    when(role.getId()).thenReturn("0");
    when(context.getRole()).thenReturn(role);
    contextStatic = mockStatic(OBContext.class);
    contextStatic.when(OBContext::getOBContext).thenReturn(context);

    messages = mockStatic(NeoMessageText.class);
    messages.when(() -> NeoMessageText.text(anyString(), any(Object[].class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    current.put(ETGOAttrDefOption.PROPERTY_ATTRIBUTEDEFINITION, definition);
    current.put(ETGOAttrDefOption.PROPERTY_VALUE, "A");
    current.put(ETGOAttrDefOption.PROPERTY_NAME, "Option A");
    current.put(ETGOAttrDefOption.PROPERTY_ACTIVE, true);
    previous.putAll(current);
  }

  @After
  public void release() throws Exception {
    for (MockedStatic<?> mocked : new MockedStatic<?>[] { modelProvider, triggerHandler, dalStatic, contextStatic,
        messages }) {
      if (mocked != null) {
        mocked.close();
      }
    }
    setObservedEntityCache(null);
  }

  private static void setObservedEntityCache(Entity[] value) throws Exception {
    for (Class<?> observer : new Class<?>[] { AttributeOptionEventHandler.class, AttributeTenantWriteGuard.class }) {
      Field cache = observer.getDeclaredField("entities");
      cache.setAccessible(true);
      cache.set(null, value);
    }
  }

  private EntityUpdateEvent update() {
    EntityUpdateEvent event = mock(EntityUpdateEvent.class);
    when(event.getTargetInstance()).thenReturn(option);
    when(event.getCurrentState(any(Property.class)))
        .thenAnswer(i -> current.get(((Property) i.getArgument(0)).getName()));
    when(event.getPreviousState(any(Property.class)))
        .thenAnswer(i -> previous.get(((Property) i.getArgument(0)).getName()));
    return event;
  }

  private void usedBy(long values) {
    when(usage.uniqueResult()).thenReturn(values);
  }

  private static void assertRefused(String key, Runnable action) {
    try {
      action.run();
      fail("expected a refusal keyed " + key);
    } catch (MessageKeyedException e) {
      assertEquals(key, e.getMessageKey());
    }
  }

  /**
   * QA BUG-2: AD_COLUMN.NAME of ETGO_ATTR_DEF_OPTION.CREATED was "Created", so the DAL property was not
   * {@code creationDate}, the entity lacked one of the four audit properties and was generated without
   * {@code Traceable}; every PUT then failed with a ClassCastException in the audit stamping.
   */
  @Test
  public void theOptionEntityIsAuditedLikeEveryOther() {
    assertTrue(Traceable.class.isAssignableFrom(ETGOAttrDefOption.class));
    assertEquals("creationDate", ETGOAttrDefOption.PROPERTY_CREATIONDATE);
  }

  /** ETP-6865: Classic and /ws/dal skip the NEO gate; the observer refuses a role that only has the window. */
  @Test
  public void aRoleThatIsNotAnAdministratorCannotChangeOrDeleteAnOption() {
    when(role.getId()).thenReturn("QA_TESTING_ADMIN");
    when(role.isClientAdmin()).thenReturn(false);
    usedBy(0L);
    EntityDeleteEvent delete = mock(EntityDeleteEvent.class);
    when(delete.getTargetInstance()).thenReturn(option);

    assertRefused(CustomFieldsAdminGate.MSG_ADMIN_ONLY, () -> handler.onUpdate(update()));
    assertRefused(CustomFieldsAdminGate.MSG_ADMIN_ONLY, () -> handler.onDelete(delete));
  }

  private void actAsARoleThatIsNotAnAdministrator() {
    when(role.getId()).thenReturn("QA_TESTING_ADMIN");
    when(role.isClientAdmin()).thenReturn(false);
  }

  private EntityNewEvent insert() {
    EntityNewEvent event = mock(EntityNewEvent.class);
    when(event.getTargetInstance()).thenReturn(option);
    when(event.getCurrentState(any(Property.class)))
        .thenAnswer(i -> current.get(((Property) i.getArgument(0)).getName()));
    return event;
  }

  private EntityDeleteEvent deletion() {
    EntityDeleteEvent event = mock(EntityDeleteEvent.class);
    when(event.getTargetInstance()).thenReturn(option);
    return event;
  }

  /** The neutral refusal of another tenant's row: never a keyed one, which would confirm that the id exists. */
  private static void assertOnlyRecordNotFound(Executable write) {
    OBException refused = assertThrows(OBException.class, write);
    assertFalse("a keyed refusal reveals the row", refused instanceof MessageKeyedException);
    assertEquals("Record not found", refused.getMessage());
  }

  /** ETP-6865: a role that only has the window cannot add an option through Classic or /ws/dal either. */
  @Test
  public void aRoleThatIsNotAnAdministratorCannotAddAnOption() {
    actAsARoleThatIsNotAnAdministrator();

    assertRefused(CustomFieldsAdminGate.MSG_ADMIN_ONLY, () -> handler.onNew(insert()));
    verify(usage, never()).uniqueResult();
  }

  /** The tenant check runs before the admin gate, so a non-admin cannot probe another client's ids either. */
  @Test
  public void aNonAdministratorOnAnotherTenantsOptionGetsOnlyRecordNotFound() {
    actAsARoleThatIsNotAnAdministrator();
    Client other = mock(Client.class);
    when(other.getId()).thenReturn("BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB");
    when(option.getClient()).thenReturn(other);
    when(definition.getClient()).thenReturn(other);
    EntityUpdateEvent update = update();
    EntityDeleteEvent delete = deletion();

    assertDoesNotThrow(() -> handler.onUpdate(update));
    assertDoesNotThrow(() -> handler.onDelete(delete));
    assertOnlyRecordNotFound(() -> new AttributeTenantWriteGuard().onUpdate(update));
    assertOnlyRecordNotFound(() -> new AttributeTenantWriteGuard().onDelete(delete));
    verify(usage, never()).uniqueResult();
  }

  /** The rule reads the session's role, not the administrator mode code may have entered on the user's behalf. */
  @Test
  public void aNonAdministratorIsRefusedEvenInAdministratorMode() {
    actAsARoleThatIsNotAnAdministrator();
    OBContext context = OBContext.getOBContext();
    when(context.isInAdministratorMode()).thenReturn(true);
    usedBy(0L);

    assertRefused(CustomFieldsAdminGate.MSG_ADMIN_ONLY, () -> handler.onNew(insert()));
    assertRefused(CustomFieldsAdminGate.MSG_ADMIN_ONLY, () -> handler.onUpdate(update()));
    assertRefused(CustomFieldsAdminGate.MSG_ADMIN_ONLY, () -> handler.onDelete(deletion()));
  }

  /** ETP-6865: a client admin role changes and deletes its own client's options; the rules after the gate run. */
  @Test
  public void aClientAdminCanChangeAndDeleteAnOptionOfItsOwnClient() {
    when(role.getId()).thenReturn("GO_ADMIN");
    when(role.isClientAdmin()).thenReturn(true);
    usedBy(0L);
    current.put(ETGOAttrDefOption.PROPERTY_VALUE, "A2");
    current.put(ETGOAttrDefOption.PROPERTY_NAME, "Option A (renamed)");

    assertDoesNotThrow(() -> handler.onUpdate(update()));
    assertDoesNotThrow(() -> handler.onDelete(deletion()));

    // one in-use count for the renamed key, one for the deletion: the gate let both through to the rules
    verify(usage, times(2)).uniqueResult();
  }

  @Test
  public void anOptionInUseCannotBeDeleted() {
    EntityDeleteEvent event = mock(EntityDeleteEvent.class);
    when(event.getTargetInstance()).thenReturn(option);
    usedBy(1L);
    assertRefused(ConfigurableAttributeRules.MSG_OPTION_IN_USE, () -> handler.onDelete(event));
  }

  @Test
  public void anUnusedOptionCanBeDeleted() {
    EntityDeleteEvent event = mock(EntityDeleteEvent.class);
    when(event.getTargetInstance()).thenReturn(option);
    usedBy(0L);
    handler.onDelete(event);
  }

  @Test
  public void anOptionInUseKeepsItsKeyAndStaysActiveButCanBeRelabelled() {
    usedBy(1L);
    current.put(ETGOAttrDefOption.PROPERTY_VALUE, "A2");
    assertRefused(ConfigurableAttributeRules.MSG_OPTION_IN_USE, () -> handler.onUpdate(update()));

    current.put(ETGOAttrDefOption.PROPERTY_VALUE, "A");
    current.put(ETGOAttrDefOption.PROPERTY_ACTIVE, false);
    assertRefused(ConfigurableAttributeRules.MSG_OPTION_IN_USE, () -> handler.onUpdate(update()));

    current.put(ETGOAttrDefOption.PROPERTY_ACTIVE, true);
    current.put(ETGOAttrDefOption.PROPERTY_NAME, "Option A (relabel)");
    handler.onUpdate(update());
  }

  @Test
  public void anOptionNeedsAListFieldAndAKey() {
    when(definition.getDataType()).thenReturn("T");
    assertRefused(ConfigurableAttributeRules.MSG_OPTION_NEEDS_LIST, () -> handler.onUpdate(update()));

    when(definition.getDataType()).thenReturn(ConfigurableAttributeRules.TYPE_ENUM);
    current.put(ETGOAttrDefOption.PROPERTY_VALUE, " ");
    assertRefused(ConfigurableAttributeRules.MSG_OPTION_KEY_REQUIRED, () -> handler.onUpdate(update()));
  }

  /**
   * Another tenant's option, even one in use, gets no rule of this handler on update or delete, only the guard's
   * neutral "Record not found": the in-use or client refusals would confirm that the id exists in another client.
   */
  @Test
  public void anotherTenantsOptionIsLeftToTheGuard() {
    Client other = mock(Client.class);
    when(other.getId()).thenReturn("BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB");
    when(option.getClient()).thenReturn(other);
    when(definition.getClient()).thenReturn(other);
    usedBy(1L);
    current.put(ETGOAttrDefOption.PROPERTY_VALUE, "A2");
    current.put(ETGOAttrDefOption.PROPERTY_ACTIVE, false);
    EntityUpdateEvent update = update();
    EntityDeleteEvent delete = mock(EntityDeleteEvent.class);
    when(delete.getTargetInstance()).thenReturn(option);

    handler.onUpdate(update);
    handler.onDelete(delete);

    for (Runnable write : new Runnable[] { () -> new AttributeTenantWriteGuard().onUpdate(update),
        () -> new AttributeTenantWriteGuard().onDelete(delete) }) {
      try {
        write.run();
        fail("the guard must refuse another tenant's row");
      } catch (MessageKeyedException e) {
        fail("a keyed refusal reveals the row: " + e.getMessageKey());
      } catch (OBException e) {
        assertEquals("Record not found", e.getMessage());
      }
    }
  }

  // --- mandatory list fields (ETP-6693): the last active option stays ---------------------------------

  private void definitionIsMandatory(boolean mandatory) {
    when(definition.isActive()).thenReturn(true);
    when(definition.isMandatory()).thenReturn(mandatory);
  }

  /** The option's own key is used by no value; then {@code otherActiveOptions} others are active. */
  private void otherActiveOptions(long otherActiveOptions) {
    when(usage.uniqueResult()).thenReturn(0L, otherActiveOptions);
  }

  private EntityUpdateEvent deactivation() {
    previous.put(ETGOAttrDefOption.PROPERTY_ACTIVE, true);
    current.put(ETGOAttrDefOption.PROPERTY_ACTIVE, false);
    return update();
  }

  private EntityDeleteEvent deletionOfAnActiveOption() {
    EntityDeleteEvent event = mock(EntityDeleteEvent.class);
    when(event.getTargetInstance()).thenReturn(option);
    when(option.isActive()).thenReturn(true);
    when(option.getId()).thenReturn("OPTION-A");
    return event;
  }

  @Test
  public void theLastActiveOptionOfAMandatoryListCannotBeDeactivated() {
    definitionIsMandatory(true);
    otherActiveOptions(0L);

    assertRefused(ConfigurableAttributeRules.MSG_MANDATORY_LIST_NEEDS_OPTION, () -> handler.onUpdate(deactivation()));
  }

  @Test
  public void anOptionOfAMandatoryListCanBeDeactivatedWhileAnotherIsActive() {
    definitionIsMandatory(true);
    otherActiveOptions(1L);

    handler.onUpdate(deactivation());
  }

  @Test
  public void theLastActiveOptionOfAnOptionalOrInactiveListCanBeDeactivated() {
    definitionIsMandatory(false);
    otherActiveOptions(0L);
    handler.onUpdate(deactivation());

    definitionIsMandatory(true);
    when(definition.isActive()).thenReturn(false); // an inactive mandatory field binds nothing
    otherActiveOptions(0L);
    handler.onUpdate(deactivation());
  }

  @Test
  public void theOtherActiveOptionsAreCountedWithoutTheOneBeingDeactivated() {
    definitionIsMandatory(true);
    otherActiveOptions(1L);
    EntityUpdateEvent event = deactivation();
    when(option.getId()).thenReturn("OPTION-A");

    handler.onUpdate(event);

    org.mockito.Mockito.verify(usage).setParameter("excluded", "OPTION-A");
  }

  @Test
  public void theLastActiveOptionOfAMandatoryListCannotBeDeleted() {
    definitionIsMandatory(true);
    otherActiveOptions(0L);
    EntityDeleteEvent event = deletionOfAnActiveOption();

    assertRefused(ConfigurableAttributeRules.MSG_MANDATORY_LIST_NEEDS_OPTION, () -> handler.onDelete(event));
  }

  @Test
  public void anActiveOptionOfAMandatoryListCanBeDeletedWhileAnotherIsActive() {
    definitionIsMandatory(true);
    otherActiveOptions(2L);

    handler.onDelete(deletionOfAnActiveOption());
  }

  @Test
  public void anInactiveOptionCanAlwaysBeDeleted() {
    definitionIsMandatory(true);
    otherActiveOptions(0L);
    EntityDeleteEvent event = deletionOfAnActiveOption();
    when(option.isActive()).thenReturn(false);

    handler.onDelete(event);
  }

  /** Deleting the definition removes its options with it (cascade): its last option goes too. */
  @Test
  public void theLastOptionGoesWhenItsDefinitionIsBeingDeleted() {
    definitionIsMandatory(true);
    otherActiveOptions(0L);
    EntityEntry entry = mock(EntityEntry.class);
    when(entry.getStatus()).thenReturn(Status.DELETED);
    when(persistence.getEntry(definition)).thenReturn(entry);

    handler.onDelete(deletionOfAnActiveOption());
  }

  @Test
  public void anOptionInUseKeepsItsInUseRefusalBeforeTheMandatoryListRule() {
    definitionIsMandatory(true);
    usedBy(1L);

    assertRefused(ConfigurableAttributeRules.MSG_OPTION_IN_USE, () -> handler.onUpdate(deactivation()));
    assertRefused(ConfigurableAttributeRules.MSG_OPTION_IN_USE, () -> handler.onDelete(deletionOfAnActiveOption()));
  }

  @Test
  public void anotherTenantsLastOptionIsLeftToTheGuard() {
    Client other = mock(Client.class);
    when(other.getId()).thenReturn("BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB");
    when(option.getClient()).thenReturn(other);
    when(definition.getClient()).thenReturn(other);
    definitionIsMandatory(true);
    otherActiveOptions(0L);
    EntityUpdateEvent update = deactivation();
    EntityDeleteEvent delete = deletionOfAnActiveOption();

    handler.onUpdate(update);
    handler.onDelete(delete);
  }
}
