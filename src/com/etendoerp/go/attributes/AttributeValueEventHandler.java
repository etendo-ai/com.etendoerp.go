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

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Date;

import javax.enterprise.event.Observes;

import org.hibernate.FlushMode;
import org.hibernate.query.Query;
import org.openbravo.base.model.Entity;
import org.openbravo.base.model.ModelProvider;
import org.openbravo.base.model.Property;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.client.kernel.event.EntityDeleteEvent;
import org.openbravo.client.kernel.event.EntityNewEvent;
import org.openbravo.client.kernel.event.EntityPersistenceEvent;
import org.openbravo.client.kernel.event.EntityPersistenceEventObserver;
import org.openbravo.client.kernel.event.EntityUpdateEvent;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.common.enterprise.Organization;

import com.etendoerp.go.schemaforge.MessageKeyedException;
import com.etendoerp.go.schemaforge.data.ETGOAttrDef;
import com.etendoerp.go.schemaforge.data.ETGOAttrRecordValue;

/**
 * Enforces the value-side rules on the generic record-value entity: the definition's AD table resolves to a
 * tenant-owned DAL entity, the target record belongs to the same client and to the definition's window (its
 * header-tab where clause, ETP-6587), and the value column matches the definition type. A value whose definition was deactivated stays in the table but cannot be written again.
 *
 * <p>ETP-6588: a value of a record that is not editable ({@link AttributeTargetResolver#isEditable}, a document out
 * of draft) cannot be created, changed or deleted, on any write path.</p>
 */
public class AttributeValueEventHandler extends EntityPersistenceEventObserver {

  private static final String VALUE_ENTITY = "ETGO_Attr_Record_Value";
  /** The {@code client} property of the value and target entities, and the bind parameter that carries its id. */
  private static final String CLIENT = "client";

  private static Entity[] entities;

  @Override
  protected Entity[] getObservedEntities() {
    return observedEntities();
  }

  /** The observed entities, resolved from the model on first use and cached for every instance. */
  private static Entity[] observedEntities() {
    if (entities == null) {
      entities = new Entity[] { ModelProvider.getInstance().getEntity(VALUE_ENTITY) };
    }
    return entities;
  }

  public void onNew(@Observes EntityNewEvent event) {
    validate(event, false);
  }

  public void onUpdate(@Observes EntityUpdateEvent event) {
    validate(event, true);
  }

  /**
   * Refuses deleting the value of a record that is not editable. A value whose record no longer exists (an orphan)
   * or is not readable is left to the default handling.
   *
   * @param event the delete of a value row
   */
  public void onDelete(@Observes EntityDeleteEvent event) {
    if (!isValidEvent(event) || !AttributeTenantWriteGuard.ownerIsReadable(event)) {
      return; // another tenant's row: only the guard's neutral "Record not found" may answer
    }
    BaseOBObject value = (BaseOBObject) event.getTargetInstance();
    ETGOAttrDef def = (ETGOAttrDef) value.get(ETGOAttrRecordValue.PROPERTY_ATTRIBUTEDEFINITION);
    if (def == null || def.getTable() == null) {
      return;
    }
    BaseOBObject targetRecord = AttributeTargetResolver.findTargetRecord(def.getTable(),
        (String) value.get(ETGOAttrRecordValue.PROPERTY_RECORDID), def.getClient().getId(),
        AttributeTargetResolver.readableOrganizations(), null);
    if (targetRecord == null) {
      return; // an orphan: no record is left without the value
    }
    CustomFieldLock lock = lockOf(def);
    if (!AttributeTargetResolver.isEditable(targetRecord, lock)) {
      throw MessageKeyedException.withArgs(lock.messageKey());
    }
    // ETP-6693: after ownership and lock. Deleting a record removes its values with a bulk HQL delete, which
    // fires no event, so this never blocks the record's own delete.
    if (CustomFieldMandatory.binds(def) && Boolean.TRUE.equals(value.get(ETGOAttrRecordValue.PROPERTY_ACTIVE))) {
      throw CustomFieldMandatory.clearingRefused(def);
    }
  }

  private void validate(EntityPersistenceEvent event, boolean update) {
    if (!isValidEvent(event)) {
      return;
    }
    if (update && !AttributeTenantWriteGuard.ownerIsReadable(event)) {
      return; // another tenant's row: only the guard's neutral "Record not found" may answer, never a rule below
    }
    Entity entity = event.getTargetInstance().getEntity();
    ETGOAttrDef def = (ETGOAttrDef) event
        .getCurrentState(entity.getProperty(ETGOAttrRecordValue.PROPERTY_ATTRIBUTEDEFINITION));
    if (def == null || def.getTable() == null || def.getSpec() == null) {
      throw MessageKeyedException.withArgs(ConfigurableAttributeRules.MSG_DEFINITION_REQUIRED);
    }
    String recordId = (String) event.getCurrentState(entity.getProperty(ETGOAttrRecordValue.PROPERTY_RECORDID));
    BaseOBObject targetRecord = AttributeTargetResolver.findTargetRecord(def.getTable(), recordId,
        def.getClient().getId(), AttributeTargetResolver.readableOrganizations(),
        CustomFieldTargets.windowFilter(def.getSpec()));
    if (targetRecord == null) {
      throw MessageKeyedException.withArgs(CustomFieldTargets.MSG_RECORD_OUTSIDE_WINDOW);
    }
    checkOwnership(event, entity, def, targetRecord);
    // after ownership: a foreign client or org must not learn the record's lifecycle state
    CustomFieldLock lock = lockOf(def);
    if (!AttributeTargetResolver.isEditable(targetRecord, lock)) {
      throw MessageKeyedException.withArgs(lock.messageKey());
    }
    if (update) {
      rejectIfChanged((EntityUpdateEvent) event, entity.getProperty(ETGOAttrRecordValue.PROPERTY_RECORDID));
      rejectIfChanged((EntityUpdateEvent) event,
          entity.getProperty(ETGOAttrRecordValue.PROPERTY_ATTRIBUTEDEFINITION));
      rejectMandatoryDeactivation((EntityUpdateEvent) event, entity, def);
    }
    if (!def.isActive()) {
      throw MessageKeyedException.withArgs(ConfigurableAttributeRules.MSG_DEFINITION_INACTIVE);
    }
    fail(ConfigurableAttributeRules.checkValueColumns(def.getDataType(),
        (String) event.getCurrentState(entity.getProperty("textValue")),
        (BigDecimal) event.getCurrentState(entity.getProperty("numberValue")),
        (Date) event.getCurrentState(entity.getProperty("dateValue"))));
    if (ConfigurableAttributeRules.TYPE_ENUM.equals(def.getDataType())) {
      String optionValue = (String) event.getCurrentState(entity.getProperty("textValue"));
      Query<Long> option = OBDal.getInstance().getSession().createQuery(
          "select count(o.id) from ETGO_Attr_Def_Option o where o.attributeDefinition.id = :definition"
              + " and o.value = :value and o.active = true and o.client.id = :client"
              + " and o.organization.id in (:orgs)",
          Long.class);
      option.setParameter("definition", def.getId());
      option.setParameter("value", optionValue);
      option.setParameter(CLIENT, def.getClient().getId());
      option.setParameterList("orgs", Arrays.asList(OBContext.getOBContext().getReadableOrganizations()));
      option.setHibernateFlushMode(FlushMode.MANUAL);
      if (option.uniqueResult() == 0) {
        throw MessageKeyedException.withArgs(ConfigurableAttributeRules.MSG_ENUM_VALUE_NOT_OPTION);
      }
    }
  }

  private static void checkOwnership(EntityPersistenceEvent event, Entity entity, ETGOAttrDef def,
      BaseOBObject targetRecord) {
    Client valueClient = (Client) event.getCurrentState(entity.getProperty(CLIENT));
    Organization valueOrganization = (Organization) event.getCurrentState(entity.getProperty("organization"));
    String recordClientId = ((BaseOBObject) targetRecord.get(CLIENT)).getId().toString();
    if (valueClient == null || !recordClientId.equals(valueClient.getId())
        || !recordClientId.equals(def.getClient().getId())) {
      throw MessageKeyedException.withArgs(ConfigurableAttributeRules.MSG_CLIENT_MISMATCH);
    }
    if (valueOrganization == null
        || !Arrays.asList(OBContext.getOBContext().getReadableOrganizations())
            .contains(valueOrganization.getId())) {
      throw MessageKeyedException.withArgs(ConfigurableAttributeRules.MSG_ORG_NOT_READABLE);
    }
  }

  private static void rejectIfChanged(EntityUpdateEvent event, Property property) {
    Object before = event.getPreviousState(property);
    Object now = event.getCurrentState(property);
    String beforeId = idOf(before);
    String nowId = idOf(now);
    if (beforeId != null && !beforeId.equals(nowId)) {
      throw MessageKeyedException.withArgs(ConfigurableAttributeRules.MSG_VALUE_IDENTITY_LOCKED);
    }
  }

  /** ETP-6693: deactivating the value of an active mandatory field clears it, as deleting it would. */
  private static void rejectMandatoryDeactivation(EntityUpdateEvent event, Entity entity, ETGOAttrDef def) {
    Property active = entity.getProperty(ETGOAttrRecordValue.PROPERTY_ACTIVE);
    if (CustomFieldMandatory.binds(def) && Boolean.TRUE.equals(event.getPreviousState(active))
        && !Boolean.TRUE.equals(event.getCurrentState(active))) {
      throw CustomFieldMandatory.clearingRefused(def);
    }
  }

  private static String idOf(Object value) {
    if (value instanceof BaseOBObject) {
      return ((BaseOBObject) value).getId().toString();
    }
    return value == null ? null : String.valueOf(value);
  }

  private static void fail(String messageKey) {
    if (messageKey != null) {
      throw MessageKeyedException.withArgs(messageKey);
    }
  }

  /** The lock rule of the definition's window ({@link CustomFieldTargets#lock}). */
  private static CustomFieldLock lockOf(ETGOAttrDef def) {
    return CustomFieldTargets.lock(def.getSpec() == null ? null : def.getSpec().getName());
  }
}
