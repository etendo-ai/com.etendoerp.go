/*
 * *************************************************************************
 * The contents of this file are subject to the Etendo License (the "License").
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

import java.util.Arrays;

import javax.enterprise.event.Observes;

import org.hibernate.FlushMode;
import org.hibernate.engine.spi.EntityEntry;
import org.hibernate.engine.spi.SessionImplementor;
import org.hibernate.engine.spi.Status;
import org.hibernate.query.Query;
import org.openbravo.base.model.Entity;
import org.openbravo.base.model.ModelProvider;
import org.openbravo.client.kernel.event.EntityDeleteEvent;
import org.openbravo.client.kernel.event.EntityNewEvent;
import org.openbravo.client.kernel.event.EntityPersistenceEvent;
import org.openbravo.client.kernel.event.EntityPersistenceEventObserver;
import org.openbravo.client.kernel.event.EntityUpdateEvent;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;

import com.etendoerp.go.schemaforge.MessageKeyedException;
import com.etendoerp.go.schemaforge.data.ETGOAttrDef;
import com.etendoerp.go.schemaforge.data.ETGOAttrDefOption;

/** Enforces tenant ownership and lifecycle rules for enum choices. */
public class AttributeOptionEventHandler extends EntityPersistenceEventObserver {

  private static Entity[] entities;

  @Override
  protected Entity[] getObservedEntities() {
    return observedEntities();
  }

  /** The observed entities, resolved from the model on first use and cached for every instance. */
  private static Entity[] observedEntities() {
    if (entities == null) {
      entities = new Entity[] { ModelProvider.getInstance().getEntity(ETGOAttrDefOption.ENTITY_NAME) };
    }
    return entities;
  }

  public void onNew(@Observes EntityNewEvent event) {
    validate(event, false);
  }

  public void onUpdate(@Observes EntityUpdateEvent event) {
    validate(event, true);
  }

  public void onDelete(@Observes EntityDeleteEvent event) {
    if (!isValidEvent(event) || !(event.getTargetInstance() instanceof ETGOAttrDefOption)
        || !AttributeTenantWriteGuard.ownerIsReadable(event)) {
      return; // another tenant's row is refused by the guard alone, neutrally
    }
    CustomFieldsAdminGate.requireAdmin();
    ETGOAttrDefOption option = (ETGOAttrDefOption) event.getTargetInstance();
    rejectIfUsed(option.getAttributeDefinition(), option.getValue());
    if (Boolean.TRUE.equals(option.isActive()) && !isBeingDeleted(option.getAttributeDefinition())) {
      rejectIfLastOptionOfMandatory(option.getAttributeDefinition(), option.getId());
    }
  }

  private void validate(EntityPersistenceEvent event, boolean update) {
    if (!isValidEvent(event) || !(event.getTargetInstance() instanceof ETGOAttrDefOption)) {
      return;
    }
    if (update && !AttributeTenantWriteGuard.ownerIsReadable(event)) {
      return; // another tenant's row: only the guard's neutral "Record not found" may answer, never a rule below
    }
    CustomFieldsAdminGate.requireAdmin();
    ETGOAttrDefOption option = (ETGOAttrDefOption) event.getTargetInstance();
    ETGOAttrDef definition = (ETGOAttrDef) event.getCurrentState(
        option.getEntity().getProperty(ETGOAttrDefOption.PROPERTY_ATTRIBUTEDEFINITION));
    if (definition == null || !ConfigurableAttributeRules.TYPE_ENUM.equals(definition.getDataType())) {
      throw MessageKeyedException.withArgs(ConfigurableAttributeRules.MSG_OPTION_NEEDS_LIST);
    }
    checkOptionOwnership(definition, option);
    String key = (String) event.getCurrentState(option.getEntity().getProperty(ETGOAttrDefOption.PROPERTY_VALUE));
    String label = (String) event.getCurrentState(option.getEntity().getProperty(ETGOAttrDefOption.PROPERTY_NAME));
    if (key == null || key.isBlank() || label == null || label.isBlank()) {
      throw MessageKeyedException.withArgs(ConfigurableAttributeRules.MSG_OPTION_KEY_REQUIRED);
    }
    if (update) {
      rejectUsedKeyRenameOrDeactivation((EntityUpdateEvent) event, option, definition, key);
    }
  }

  /**
   * The option must share its definition's client, that client must be readable, and the option's organization must
   * be readable.
   */
  private static void checkOptionOwnership(ETGOAttrDef definition, ETGOAttrDefOption option) {
    if (!definition.getClient().getId().equals(option.getClient().getId())
        || !Arrays.asList(OBContext.getOBContext().getReadableClients()).contains(definition.getClient().getId())) {
      throw MessageKeyedException.withArgs(ConfigurableAttributeRules.MSG_CLIENT_MISMATCH);
    }
    if (option.getOrganization() == null
        || !Arrays.asList(OBContext.getOBContext().getReadableOrganizations()).contains(option.getOrganization().getId())) {
      throw MessageKeyedException.withArgs(ConfigurableAttributeRules.MSG_ORG_NOT_READABLE);
    }
  }

  /** Refuses renaming the key of an option that values use, and deactivating such an option. */
  private static void rejectUsedKeyRenameOrDeactivation(EntityUpdateEvent updateEvent, ETGOAttrDefOption option,
      ETGOAttrDef definition, String key) {
    Entity entity = option.getEntity();
    String oldKey = (String) updateEvent.getPreviousState(entity.getProperty(ETGOAttrDefOption.PROPERTY_VALUE));
    if (oldKey != null && !oldKey.equals(key)) {
      rejectIfUsed(definition, oldKey);
    }
    boolean wasActive = Boolean.TRUE.equals(updateEvent.getPreviousState(entity.getProperty(ETGOAttrDefOption.PROPERTY_ACTIVE)));
    boolean isActive = Boolean.TRUE.equals(updateEvent.getCurrentState(entity.getProperty(ETGOAttrDefOption.PROPERTY_ACTIVE)));
    if (wasActive && !isActive) {
      rejectIfUsed(definition, key);
      rejectIfLastOptionOfMandatory(definition, option.getId());
    }
  }

  /**
   * Whether the definition itself is being deleted in this session: its options then go with it (cascade), and the
   * last option of a mandatory list may go too.
   */
  private static boolean isBeingDeleted(ETGOAttrDef definition) {
    if (definition == null) {
      return false;
    }
    EntityEntry entry = ((SessionImplementor) OBDal.getInstance().getSession()).getPersistenceContext()
        .getEntry(definition);
    return entry != null && (entry.getStatus() == Status.DELETED || entry.getStatus() == Status.GONE);
  }

  /**
   * ETP-6693: an active mandatory list field must keep at least one active option, or no record could ever fill it.
   * Refuses deactivating or deleting {@code optionId} when no other active option of the definition is left.
   */
  private static void rejectIfLastOptionOfMandatory(ETGOAttrDef definition, String optionId) {
    if (!CustomFieldMandatory.binds(definition)
        || !ConfigurableAttributeRules.TYPE_ENUM.equals(definition.getDataType())) {
      return;
    }
    if (AttributeDefinitionEventHandler.activeOptionCount(definition.getId(), optionId) == 0) {
      throw MessageKeyedException.withArgs(ConfigurableAttributeRules.MSG_MANDATORY_LIST_NEEDS_OPTION);
    }
  }

  private static void rejectIfUsed(ETGOAttrDef definition, String key) {
    if (definition == null || key == null) {
      return;
    }
    Query<Long> used = OBDal.getInstance().getSession().createQuery(
        "select count(v.id) from ETGO_Attr_Record_Value v where v.attributeDefinition.id = :definition"
            + " and v.textValue = :value and v.client.id = :client", Long.class);
    used.setParameter("definition", definition.getId());
    used.setParameter("value", key);
    used.setParameter("client", definition.getClient().getId());
    used.setHibernateFlushMode(FlushMode.MANUAL);
    if (used.uniqueResult() > 0) {
      throw MessageKeyedException.withArgs(ConfigurableAttributeRules.MSG_OPTION_IN_USE);
    }
  }
}
