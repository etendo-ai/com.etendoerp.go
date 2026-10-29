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
import org.openbravo.base.structure.BaseOBObject;

import com.etendoerp.go.schemaforge.data.ETGOAttrDef;
import com.etendoerp.go.schemaforge.data.ETGOAttrDefCategory;

/**
 * Definition-side rules of ETP-5977: a definition targets Product with a supported type, its type and
 * target cannot change once values exist, and a scope value must resolve through the table categorizer
 * and belong to the definition's client.
 */
public class AttributeDefinitionEventHandler extends EntityPersistenceEventObserver {

  private static final int RUN_BEFORE_UNPRIORITIZED_GUARDS = 1;

  private static Entity[] entities;

  @Override
  protected Entity[] getObservedEntities() {
    if (entities == null) {
      ModelProvider mp = ModelProvider.getInstance();
      entities = new Entity[] { mp.getEntity(ETGOAttrDef.ENTITY_NAME), mp.getEntity(ETGOAttrDefCategory.ENTITY_NAME) };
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
   * Removes Product value rows before the definition DELETE reaches its foreign key.
   *
   * <p>The child rows and the definition are deleted by the same NEO/DAL transaction. The bulk
   * delete is limited to the definition's owning client after repeating the readable-client guard
   * here; a corrupt cross-client value makes the delete fail closed rather than deleting another
   * tenant's row or leaving an orphan.</p>
   */
  public void onDelete(@Observes @Priority(RUN_BEFORE_UNPRIORITIZED_GUARDS) EntityDeleteEvent event) {
    if (!isValidEvent(event)) {
      return;
    }
    if (event.getTargetInstance() instanceof ETGOAttrDefCategory) {
      demoteGlobalWhenDeletingLastScope((ETGOAttrDefCategory) event.getTargetInstance());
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
        "select count(v.id) from ETGO_ProductAttrVal v where v.attributeDefinition.id = :definition"
            + " and v.client.id <> :client",
        Long.class);
    foreignValues.setParameter("definition", definition.getId());
    foreignValues.setParameter("client", ownerClientId);
    foreignValues.setHibernateFlushMode(FlushMode.MANUAL);
    if (foreignValues.uniqueResult() > 0) {
      throw new OBException("Record not found");
    }

    Query<?> deleteValues = OBDal.getInstance().getSession().createQuery(
        "delete from ETGO_ProductAttrVal v where v.attributeDefinition.id = :definition"
            + " and v.client.id = :client");
    deleteValues.setParameter("definition", definition.getId());
    deleteValues.setParameter("client", ownerClientId);
    deleteValues.setHibernateFlushMode(FlushMode.MANUAL);
    deleteValues.executeUpdate();
  }

  private void validate(EntityPersistenceEvent event, boolean update) {
    if (!isValidEvent(event)) {
      return;
    }
    if (ETGOAttrDefCategory.ENTITY_NAME.equals(event.getTargetInstance().getEntity().getName())) {
      validateScope((ETGOAttrDefCategory) event.getTargetInstance(), event);
      return;
    }
    Entity entity = event.getTargetInstance().getEntity();
    Table table = (Table) event.getCurrentState(entity.getProperty(ETGOAttrDef.PROPERTY_TABLE));
    String type = (String) event.getCurrentState(entity.getProperty(ETGOAttrDef.PROPERTY_DATATYPE));
    fail(ProductAttributeRules.checkDefinitionTable(table.getDBTableName()));
    fail(ProductAttributeRules.checkDefinitionType(type));
    ETGOAttrDef definition = (ETGOAttrDef) event.getTargetInstance();
    if (definition.isGlobal() && hasScopes(definition.getId())) {
      // Legacy definitions may still carry the default global flag after the field is added.
      // Existing scope rows take precedence and normalize the flag on the next write.
      event.setCurrentState(entity.getProperty("global"), false);
      definition.setGlobal(false);
    }
    if (update) {
      EntityUpdateEvent u = (EntityUpdateEvent) event;
      Property typeProp = entity.getProperty(ETGOAttrDef.PROPERTY_DATATYPE);
      Property tableProp = entity.getProperty(ETGOAttrDef.PROPERTY_TABLE);
      boolean typeChanged = !type.equals(u.getPreviousState(typeProp));
      Object previousTable = u.getPreviousState(tableProp);
      boolean tableChanged = previousTable != null && !table.getId().equals(((Table) previousTable).getId());
      if ((typeChanged || tableChanged) && hasValues(event.getTargetInstance().getId().toString())) {
        throw new OBException("The type and target of an attribute definition cannot change once it has values");
      }
    }
  }

  private static void validateScope(ETGOAttrDefCategory scope, EntityPersistenceEvent event) {
    ETGOAttrDef definition = scope.getAttributeDefinition();
    String valueId = scope.getCategorizerValueID();
    if (valueId == null && scope.getProductCategory() != null) {
      // Compatibility write for a legacy scope row being edited before the backfill runs.
      valueId = scope.getProductCategory().getId();
      scope.setCategorizerValueID(valueId);
      event.setCurrentState(scope.getEntity().getProperty(ETGOAttrDefCategory.PROPERTY_CATEGORIZERVALUEID), valueId);
    }
    if (!definition.getClient().getId().equals(scope.getClient().getId())) {
      throw new OBException("The scope row must belong to the definition client");
    }
    markScoped(definition);
    if (scope.getOrganization() == null
        || !Arrays.asList(OBContext.getOBContext().getReadableOrganizations())
            .contains(scope.getOrganization().getId())) {
      throw new OBException("The scope row is outside the readable organizations");
    }
    AttributeCategorizer.Config categorizer = AttributeCategorizer.forTable(definition.getTable());
    if (categorizer == null) {
      throw new OBException("This target table has no configured categorizer; only global definitions are allowed");
    }
    BaseOBObject value = AttributeCategorizer.value(categorizer, valueId, definition.getClient().getId());
    if (value == null) {
      throw new OBException("The scope value does not exist for the definition client");
    }
    if (scope.getProductCategory() != null
        && !scope.getProductCategory().getId().equals(value.getId().toString())) {
      throw new OBException("The generic and legacy scope values must match during migration");
    }
    if (!definition.getClient().getId().equals(((BaseOBObject) value.get("client")).getId().toString())) {
      throw new OBException("The categorizer value belongs to another client than the attribute definition");
    }
    String duplicateHql =
        "select count(c.id) from ETGO_AttrDefCategory c where c.attributeDefinition.id = :definition"
            + " and coalesce(c.categorizerValueID, c.productCategory.id) = :value";
    boolean hasScopeId = scope.getId() != null;
    if (hasScopeId) {
      duplicateHql += " and c.id <> :scope";
    }
    Query<Long> duplicate = OBDal.getInstance().getSession().createQuery(duplicateHql, Long.class);
    duplicate.setParameter("definition", definition.getId());
    if (hasScopeId) {
      duplicate.setParameter("scope", scope.getId());
    }
    duplicate.setParameter("value", valueId);
    duplicate.setHibernateFlushMode(FlushMode.MANUAL);
    if (duplicate.uniqueResult() > 0) {
      throw new OBException("This categorizer value is already scoped to the definition");
    }
  }

  private static void demoteGlobalWhenDeletingLastScope(ETGOAttrDefCategory scope) {
    ETGOAttrDef definition = scope.getAttributeDefinition();
    Query<Long> remaining = OBDal.getInstance().getSession().createQuery(
        "select count(c.id) from ETGO_AttrDefCategory c where c.attributeDefinition.id = :definition"
            + " and c.id <> :scope",
        Long.class);
    remaining.setParameter("definition", definition.getId());
    remaining.setParameter("scope", scope.getId());
    remaining.setHibernateFlushMode(FlushMode.MANUAL);
    if (remaining.uniqueResult() == 0) {
      markScoped(definition);
    }
  }

  private static void markScoped(ETGOAttrDef definition) {
    definition.setGlobal(false);
    Query<?> update = OBDal.getInstance().getSession().createQuery(
        "update ETGO_AttrDef d set d.global = false where d.id = :definition");
    update.setParameter("definition", definition.getId());
    update.setHibernateFlushMode(FlushMode.MANUAL);
    update.executeUpdate();
  }

  private static boolean hasScopes(String definitionId) {
    Query<Long> q = OBDal.getInstance().getSession().createQuery(
        "select count(c.id) from ETGO_AttrDefCategory c where c.attributeDefinition.id = :definition", Long.class);
    q.setParameter("definition", definitionId);
    q.setHibernateFlushMode(FlushMode.MANUAL);
    return q.uniqueResult() > 0;
  }

  private static boolean hasValues(String definitionId) {
    Query<Long> q = OBDal.getInstance().getSession()
        .createQuery("select count(v.id) from ETGO_ProductAttrVal v where v.attributeDefinition.id = :d", Long.class);
    q.setParameter("d", definitionId);
    q.setHibernateFlushMode(FlushMode.MANUAL);
    return q.uniqueResult() > 0;
  }

  private static void fail(String message) {
    if (message != null) {
      throw new OBException(message);
    }
  }
}
