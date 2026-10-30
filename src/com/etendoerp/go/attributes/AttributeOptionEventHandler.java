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
import org.hibernate.query.Query;
import org.openbravo.base.exception.OBException;
import org.openbravo.base.model.Entity;
import org.openbravo.base.model.ModelProvider;
import org.openbravo.client.kernel.event.EntityDeleteEvent;
import org.openbravo.client.kernel.event.EntityNewEvent;
import org.openbravo.client.kernel.event.EntityPersistenceEvent;
import org.openbravo.client.kernel.event.EntityPersistenceEventObserver;
import org.openbravo.client.kernel.event.EntityUpdateEvent;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;

import com.etendoerp.go.schemaforge.data.ETGOAttrDef;
import com.etendoerp.go.schemaforge.data.ETGOAttrDefOption;

/** Enforces tenant ownership and lifecycle rules for enum choices. */
public class AttributeOptionEventHandler extends EntityPersistenceEventObserver {

  private static Entity[] entities;

  @Override
  protected Entity[] getObservedEntities() {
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
    if (!isValidEvent(event) || !(event.getTargetInstance() instanceof ETGOAttrDefOption)) {
      return;
    }
    ETGOAttrDefOption option = (ETGOAttrDefOption) event.getTargetInstance();
    rejectIfUsed(option.getAttributeDefinition(), option.getValue());
  }

  private void validate(EntityPersistenceEvent event, boolean update) {
    if (!isValidEvent(event) || !(event.getTargetInstance() instanceof ETGOAttrDefOption)) {
      return;
    }
    ETGOAttrDefOption option = (ETGOAttrDefOption) event.getTargetInstance();
    stampAuditIdentity(event, option, update);
    ETGOAttrDef definition = (ETGOAttrDef) event.getCurrentState(
        option.getEntity().getProperty(ETGOAttrDefOption.PROPERTY_ATTRIBUTEDEFINITION));
    if (definition == null || !ConfigurableAttributeRules.TYPE_ENUM.equals(definition.getDataType())) {
      throw new OBException("Enum options require an enum attribute definition");
    }
    if (!definition.getClient().getId().equals(option.getClient().getId())
        || !Arrays.asList(OBContext.getOBContext().getReadableClients()).contains(definition.getClient().getId())) {
      throw new OBException("The enum option and definition must belong to the same readable client");
    }
    if (option.getOrganization() == null
        || !Arrays.asList(OBContext.getOBContext().getReadableOrganizations()).contains(option.getOrganization().getId())) {
      throw new OBException("The enum option is outside the readable organizations");
    }
    String key = (String) event.getCurrentState(option.getEntity().getProperty(ETGOAttrDefOption.PROPERTY_VALUE));
    String label = (String) event.getCurrentState(option.getEntity().getProperty(ETGOAttrDefOption.PROPERTY_NAME));
    if (key == null || key.isBlank() || label == null || label.isBlank()) {
      throw new OBException("Enum option key and label are required");
    }
    if (update) {
      EntityUpdateEvent updateEvent = (EntityUpdateEvent) event;
      Entity entity = option.getEntity();
      String oldKey = (String) updateEvent.getPreviousState(entity.getProperty(ETGOAttrDefOption.PROPERTY_VALUE));
      if (oldKey != null && !oldKey.equals(key)) {
        rejectIfUsed(definition, oldKey);
      }
      boolean wasActive = Boolean.TRUE.equals(updateEvent.getPreviousState(entity.getProperty(ETGOAttrDefOption.PROPERTY_ACTIVE)));
      boolean isActive = Boolean.TRUE.equals(event.getCurrentState(entity.getProperty(ETGOAttrDefOption.PROPERTY_ACTIVE)));
      if (wasActive && !isActive) {
        rejectIfUsed(definition, key);
      }
    }
  }

  /** Audit identity comes from the authenticated DAL context, never from the request payload. */
  private static void stampAuditIdentity(EntityPersistenceEvent event, ETGOAttrDefOption option,
      boolean update) {
    OBContext context = OBContext.getOBContext();
    if (context == null || context.getUser() == null) {
      throw new OBException("Enum options require an authenticated user context");
    }
    Entity entity = option.getEntity();
    event.setCurrentState(entity.getProperty(ETGOAttrDefOption.PROPERTY_UPDATEDBY), context.getUser());
    if (!update) {
      event.setCurrentState(entity.getProperty(ETGOAttrDefOption.PROPERTY_CREATEDBY), context.getUser());
    }
    if (!update) {
      option.setCreatedBy(context.getUser());
    }
    option.setUpdatedBy(context.getUser());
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
      throw new OBException("An enum option cannot be changed or removed while records use it");
    }
  }
}
