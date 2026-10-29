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
import java.util.Date;

import javax.enterprise.event.Observes;

import org.hibernate.FlushMode;
import org.hibernate.query.Query;
import org.openbravo.base.exception.OBException;
import org.openbravo.base.model.Entity;
import org.openbravo.base.model.ModelProvider;
import org.openbravo.base.model.Property;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.client.kernel.event.EntityNewEvent;
import org.openbravo.client.kernel.event.EntityPersistenceEvent;
import org.openbravo.client.kernel.event.EntityPersistenceEventObserver;
import org.openbravo.client.kernel.event.EntityUpdateEvent;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.common.enterprise.Organization;
import org.openbravo.model.common.plm.Product;

import com.etendoerp.go.schemaforge.data.ETGOAttrDef;
import com.etendoerp.go.schemaforge.data.ETGOProductAttrVal;

/**
 * Enforces the value-side rules of ETP-5977 on {@code ETGO_ProductAttrVal}: the definition targets
 * Product, belongs to the same client as the product, is active and scoped to the Product's configured
 * categorizer value, and the value column matches the definition type. A value whose definition lost its scope
 * or was deactivated stays in the table but cannot be written again.
 */
public class ProductAttributeValueEventHandler extends EntityPersistenceEventObserver {

  private static Entity[] entities;

  @Override
  protected Entity[] getObservedEntities() {
    if (entities == null) {
      entities = new Entity[] { ModelProvider.getInstance().getEntity(ETGOProductAttrVal.ENTITY_NAME) };
    }
    return entities;
  }

  public void onNew(@Observes EntityNewEvent event) {
    validate(event, false);
  }

  public void onUpdate(@Observes EntityUpdateEvent event) {
    validate(event, true);
  }

  private void validate(EntityPersistenceEvent event, boolean update) {
    if (!isValidEvent(event)) {
      return;
    }
    Entity entity = event.getTargetInstance().getEntity();
    Product product = (Product) event.getCurrentState(entity.getProperty(ETGOProductAttrVal.PROPERTY_PRODUCT));
    ETGOAttrDef def = (ETGOAttrDef) event.getCurrentState(
        entity.getProperty(ETGOProductAttrVal.PROPERTY_ATTRIBUTEDEFINITION));
    Client valueClient = (Client) event.getCurrentState(entity.getProperty(ETGOProductAttrVal.PROPERTY_CLIENT));
    Organization valueOrganization = (Organization) event.getCurrentState(
        entity.getProperty(ETGOProductAttrVal.PROPERTY_ORGANIZATION));
    if (valueClient == null || !product.getClient().getId().equals(valueClient.getId())
        || !product.getClient().getId().equals(def.getClient().getId())) {
      throw new OBException("The attribute value, definition and product must belong to the same client");
    }
    if (valueOrganization == null
        || !java.util.Arrays.asList(OBContext.getOBContext().getReadableOrganizations())
            .contains(valueOrganization.getId())) {
      throw new OBException("The attribute value is outside the readable organizations");
    }
    if (update) {
      rejectIfChanged((EntityUpdateEvent) event, entity.getProperty(ETGOProductAttrVal.PROPERTY_PRODUCT));
      rejectIfChanged((EntityUpdateEvent) event,
          entity.getProperty(ETGOProductAttrVal.PROPERTY_ATTRIBUTEDEFINITION));
    }
    fail(ProductAttributeRules.checkDefinitionTable(def.getTable().getDBTableName()));
    if (!def.isActive()) {
      throw new OBException("The attribute definition '" + def.getSearchKey() + "' is not active");
    }
    if (!isScopedTo(def, product)) {
      throw new OBException("The attribute '" + def.getSearchKey() + "' does not apply to the categorizer value of product "
          + product.getSearchKey());
    }
    fail(ProductAttributeRules.checkValueColumns(def.getDataType(),
        (String) event.getCurrentState(entity.getProperty(ETGOProductAttrVal.PROPERTY_TEXTVALUE)),
        (BigDecimal) event.getCurrentState(entity.getProperty(ETGOProductAttrVal.PROPERTY_NUMBERVALUE)),
        (Date) event.getCurrentState(entity.getProperty(ETGOProductAttrVal.PROPERTY_DATEVALUE))));
    if (ProductAttributeRules.TYPE_ENUM.equals(def.getDataType())) {
      String optionValue = (String) event.getCurrentState(entity.getProperty(ETGOProductAttrVal.PROPERTY_TEXTVALUE));
      Query<Long> option = OBDal.getInstance().getSession().createQuery(
          "select count(o.id) from ETGO_Attr_Def_Option o where o.attributeDefinition.id = :definition"
              + " and o.value = :value and o.active = true and o.client.id = :client"
              + " and o.organization.id in (:orgs)",
          Long.class);
      option.setParameter("definition", def.getId());
      option.setParameter("value", optionValue);
      option.setParameter("client", def.getClient().getId());
      option.setParameterList("orgs", java.util.Arrays.asList(OBContext.getOBContext().getReadableOrganizations()));
      option.setHibernateFlushMode(FlushMode.MANUAL);
      if (option.uniqueResult() == 0) {
        throw new OBException("The selected enum value is not an active option of this attribute");
      }
    }
  }

  private static void rejectIfChanged(EntityUpdateEvent event, Property property) {
    Object before = event.getPreviousState(property);
    Object now = event.getCurrentState(property);
    String beforeId = before == null ? null : ((BaseOBObject) before).getId().toString();
    String nowId = now == null ? null : ((BaseOBObject) now).getId().toString();
    if (beforeId != null && !beforeId.equals(nowId)) {
      throw new OBException("The " + property.getName() + " of an attribute value cannot be changed");
    }
  }

  private static boolean isScopedTo(ETGOAttrDef def, Product product) {
    Query<Object[]> q = OBDal.getInstance().getSession().createQuery(
        "select coalesce(c.categorizerValueID, c.productCategory.id), c.active from ETGO_AttrDefCategory c"
            + " where c.attributeDefinition.id = :d and c.client.id = c.attributeDefinition.client.id", Object[].class);
    q.setParameter("d", def.getId());
    q.setHibernateFlushMode(FlushMode.MANUAL);
    java.util.List<Object[]> scopes = q.list();
    if (scopes.isEmpty()) {
      return Boolean.TRUE.equals(def.isGlobal());
    }
    AttributeCategorizer.Config categorizer = AttributeCategorizer.forTable(def.getTable());
    if (categorizer == null) {
      return false;
    }
    Object current = product.get(categorizer.getSourceProperty());
    String currentId = current instanceof BaseOBObject ? ((BaseOBObject) current).getId().toString() : null;
    if (currentId == null) {
      return false;
    }
    return scopes.stream().anyMatch(scope -> Boolean.TRUE.equals(scope[1]) && currentId.equals(scope[0]));
  }

  private static void fail(String message) {
    if (message != null) {
      throw new OBException(message);
    }
  }
}
