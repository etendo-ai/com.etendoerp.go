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

import java.util.Arrays;

import javax.annotation.Priority;
import javax.enterprise.event.Observes;

import org.hibernate.FlushMode;
import org.hibernate.query.Query;
import org.openbravo.base.exception.OBException;
import org.openbravo.base.model.Entity;
import org.openbravo.base.model.ModelProvider;
import org.openbravo.base.model.Property;
import org.openbravo.client.kernel.event.EntityDeleteEvent;
import org.openbravo.client.kernel.event.EntityNewEvent;
import org.openbravo.client.kernel.event.EntityPersistenceEvent;
import org.openbravo.client.kernel.event.EntityPersistenceEventObserver;
import org.openbravo.client.kernel.event.EntityUpdateEvent;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.datamodel.Table;

import com.etendoerp.go.schemaforge.MessageKeyedException;
import com.etendoerp.go.schemaforge.data.ETGOAttrDef;
import com.etendoerp.go.schemaforge.data.SFSpec;

/**
 * Definition-side rules of ETP-5977/ETP-6587: a definition belongs to a window (NEO spec) that accepts custom
 * fields ({@link CustomFieldTargets}); its AD table is derived from that window's header and never taken from the
 * request. Its type and window cannot change once values exist, and it cannot be deleted while it has values
 * (ETP-6588): deactivate it instead. Its code ({@code value}) matches {@link ConfigurableAttributeRules#CODE_PATTERN}
 * and never changes after creation, values or not (ETP-6584: the public API keys values by it). It applies to every
 * record of its window.
 */
public class AttributeDefinitionEventHandler extends EntityPersistenceEventObserver {

  private static final int RUN_BEFORE_UNPRIORITIZED_GUARDS = 1;

  private static Entity[] entities;

  @Override
  protected Entity[] getObservedEntities() {
    return observedEntities();
  }

  /** The observed entities, resolved from the model on first use and cached for every instance. */
  private static Entity[] observedEntities() {
    if (entities == null) {
      ModelProvider mp = ModelProvider.getInstance();
      entities = new Entity[] { mp.getEntity(ETGOAttrDef.ENTITY_NAME) };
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
   * Refuses deleting a definition that has values (ETP-6588): the values would be lost in one click, so a definition
   * in use is deactivated instead, and deleted only once it has none.
   *
   * <p>The readable-client guard is repeated here: a definition of another client, or one carrying a corrupt
   * cross-client value, answers the neutral "Record not found" before any keyed refusal could reveal it.</p>
   *
   * @param event the delete of a definition
   */
  public void onDelete(@Observes @Priority(RUN_BEFORE_UNPRIORITIZED_GUARDS) EntityDeleteEvent event) {
    if (!isValidEvent(event)) {
      return;
    }
    if (!(event.getTargetInstance() instanceof ETGOAttrDef)) {
      return;
    }
    ETGOAttrDef definition = (ETGOAttrDef) event.getTargetInstance();
    String ownerClientId = definition.getClient().getId();
    if (!Arrays.asList(OBContext.getOBContext().getReadableClients()).contains(ownerClientId)) {
      throw new OBException("Record not found");
    }

    Query<Long> foreignValues = OBDal.getInstance().getSession().createQuery(
        "select count(v.id) from ETGO_Attr_Record_Value v where v.attributeDefinition.id = :definition"
            + " and v.client.id <> :client",
        Long.class);
    foreignValues.setParameter("definition", definition.getId());
    foreignValues.setParameter("client", ownerClientId);
    foreignValues.setHibernateFlushMode(FlushMode.MANUAL);
    if (foreignValues.uniqueResult() > 0) {
      throw new OBException("Record not found");
    }
    CustomFieldsAdminGate.requireAdmin();
    if (hasValues(definition.getId())) {
      throw MessageKeyedException.withArgs(ConfigurableAttributeRules.MSG_DEFINITION_IN_USE);
    }
  }

  private void validate(EntityPersistenceEvent event, boolean update) {
    if (!isValidEvent(event)) {
      return;
    }
    if (update && !AttributeTenantWriteGuard.ownerIsReadable(event)) {
      return; // another tenant's row: only the guard's neutral "Record not found" may answer, never a rule below
    }
    CustomFieldsAdminGate.requireAdmin();
    Entity entity = event.getTargetInstance().getEntity();
    Property specProp = entity.getProperty(ETGOAttrDef.PROPERTY_SPEC);
    Property tableProp = entity.getProperty(ETGOAttrDef.PROPERTY_TABLE);
    SFSpec spec = (SFSpec) event.getCurrentState(specProp);
    if (!CustomFieldTargets.isAllowed(spec)) {
      throw MessageKeyedException.withArgs(CustomFieldTargets.MSG_WINDOW_NOT_ALLOWED);
    }
    // The table is derived from the window, never taken from the request.
    Table table = CustomFieldTargets.table(spec);
    AttributeTargetResolver.entity(table);
    event.setCurrentState(tableProp, table);
    String type = (String) event.getCurrentState(entity.getProperty(ETGOAttrDef.PROPERTY_DATATYPE));
    fail(ConfigurableAttributeRules.checkDefinitionType(type));
    Property codeProp = entity.getProperty(ETGOAttrDef.PROPERTY_SEARCHKEY);
    String code = (String) event.getCurrentState(codeProp);
    if (!update) {
      fail(ConfigurableAttributeRules.checkDefinitionCode(code));
    }
    if (update) {
      EntityUpdateEvent u = (EntityUpdateEvent) event;
      if (!java.util.Objects.equals(code, u.getPreviousState(codeProp))) {
        // ETP-6584: always, with or without values; an existing code is never re-validated, only frozen.
        throw MessageKeyedException.withArgs(ConfigurableAttributeRules.MSG_CODE_LOCKED);
      }
      Property typeProp = entity.getProperty(ETGOAttrDef.PROPERTY_DATATYPE);
      boolean typeChanged = !type.equals(u.getPreviousState(typeProp));
      Object previousSpec = u.getPreviousState(specProp);
      boolean specChanged = previousSpec != null && !spec.getId().equals(((SFSpec) previousSpec).getId());
      if ((typeChanged || specChanged) && hasValues(event.getTargetInstance().getId().toString())) {
        throw MessageKeyedException.withArgs(ConfigurableAttributeRules.MSG_TYPE_LOCKED);
      }
    }
    rejectMandatoryListWithoutOption(event, entity, type, update);
  }

  /**
   * ETP-6693: a list field cannot become mandatory (marked so, or turned into a list, or reactivated while marked so)
   * without an active option: no record could fill it. A new list field has no options yet, so it is created as
   * optional and marked mandatory once its options exist. Records that already lack the field are not checked
   * (no retroactive validation).
   */
  private static void rejectMandatoryListWithoutOption(EntityPersistenceEvent event, Entity entity, String type,
      boolean update) {
    Property mandatoryProp = entity.getProperty(ETGOAttrDef.PROPERTY_MANDATORY);
    Property activeProp = entity.getProperty(ETGOAttrDef.PROPERTY_ACTIVE);
    boolean binds = Boolean.TRUE.equals(event.getCurrentState(mandatoryProp))
        && Boolean.TRUE.equals(event.getCurrentState(activeProp))
        && ConfigurableAttributeRules.TYPE_ENUM.equals(type);
    if (!binds) {
      return;
    }
    if (update) {
      EntityUpdateEvent u = (EntityUpdateEvent) event;
      boolean bound = Boolean.TRUE.equals(u.getPreviousState(mandatoryProp))
          && Boolean.TRUE.equals(u.getPreviousState(activeProp))
          && ConfigurableAttributeRules.TYPE_ENUM.equals(u.getPreviousState(entity.getProperty(ETGOAttrDef.PROPERTY_DATATYPE)));
      if (bound) {
        return; // unchanged: the option handler keeps the last option from going
      }
    }
    String id = event.getTargetInstance().getId() == null ? null : event.getTargetInstance().getId().toString();
    if (id == null || activeOptionCount(id, null) == 0) {
      throw MessageKeyedException.withArgs(ConfigurableAttributeRules.MSG_MANDATORY_LIST_NEEDS_OPTION);
    }
  }

  /**
   * The active options of a definition, leaving one out.
   *
   * @param definitionId the definition
   * @param excludedOptionId an option not to count (the one being deactivated or deleted), or {@code null}
   * @return how many active options remain
   */
  static long activeOptionCount(String definitionId, String excludedOptionId) {
    String hql = "select count(o.id) from ETGO_Attr_Def_Option o where o.attributeDefinition.id = :d and o.active = true"
        + (excludedOptionId == null ? "" : " and o.id <> :excluded");
    Query<Long> q = OBDal.getInstance().getSession().createQuery(hql, Long.class);
    q.setParameter("d", definitionId);
    if (excludedOptionId != null) {
      q.setParameter("excluded", excludedOptionId);
    }
    q.setHibernateFlushMode(FlushMode.MANUAL);
    return q.uniqueResult();
  }

  private static boolean hasValues(String definitionId) {
    Query<Long> q = OBDal.getInstance().getSession()
        .createQuery("select count(v.id) from ETGO_Attr_Record_Value v where v.attributeDefinition.id = :d", Long.class);
    q.setParameter("d", definitionId);
    q.setHibernateFlushMode(FlushMode.MANUAL);
    return q.uniqueResult() > 0;
  }

  private static void fail(String messageKey) {
    if (messageKey != null) {
      throw MessageKeyedException.withArgs(messageKey);
    }
  }
}
