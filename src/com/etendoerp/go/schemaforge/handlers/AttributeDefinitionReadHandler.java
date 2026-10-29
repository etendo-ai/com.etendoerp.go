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

package com.etendoerp.go.schemaforge.handlers;

import java.util.List;

import org.apache.commons.lang3.StringUtils;
import org.hibernate.criterion.Restrictions;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBCriteria;
import org.openbravo.dal.service.OBDal;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.model.ad.datamodel.Table;

import com.etendoerp.go.attributes.AttributeCategorizer;
import com.etendoerp.go.attributes.ProductAttributeRules;
import com.etendoerp.go.schemaforge.NeoContext;
import com.etendoerp.go.schemaforge.NeoExtension;
import com.etendoerp.go.schemaforge.NeoHandler;
import com.etendoerp.go.schemaforge.NeoResponse;

/**
 * Lets the client learn at runtime which attributes apply to a Product categorizer value (ETP-5977, H6).
 * A definition with no scope rows is global; a scoped definition is returned only for a matching value.
 */
@NeoExtension(spec = "attribute-definition", entity = "attributeDefinition")
public class AttributeDefinitionReadHandler implements NeoHandler {

  static final String PARAM = "attrValue";

  @Override
  public NeoResponse handle(NeoContext context) {
    return null;
  }

  @Override
  public List<String> readPredicates(NeoContext context) {
    String category = context.getQueryParams() == null ? null : context.getQueryParams().get(PARAM);
    if (StringUtils.isBlank(category)) {
      return List.of();
    }
    if (!category.matches("[A-Za-z0-9_-]{1,32}")) {
      throw new IllegalArgumentException(PARAM + " is not a valid categorizer value id");
    }
    OBCriteria<Table> tables = OBDal.getInstance().createCriteria(Table.class);
    tables.add(Restrictions.eq("dBTableName", ProductAttributeRules.PRODUCT_TABLE_NAME));
    tables.setMaxResults(1);
    Table productTable = (Table) tables.uniqueResult();
    AttributeCategorizer.Config categorizer = AttributeCategorizer.forTable(productTable);
    if (categorizer == null) {
      throw new IllegalArgumentException(PARAM + " cannot be used because Product has no configured categorizer");
    }
    BaseOBObject value = AttributeCategorizer.value(categorizer, category,
        OBContext.getOBContext().getCurrentClient().getId());
    if (value == null) {
      throw new IllegalArgumentException(PARAM + " does not name a categorizer value of this client");
    }
    String resolvedValueId = value.getId().toString().replace("'", "''");
    return List.of("e.active = true and ((e.global = true and not exists (select 1 from ETGO_AttrDefCategory c"
        + " where c.attributeDefinition = e)) or exists (select 1 from ETGO_AttrDefCategory c where c.attributeDefinition = e"
        + " and c.client.id = c.attributeDefinition.client.id"
        + " and coalesce(c.categorizerValueID, c.productCategory.id) = '" + resolvedValueId + "' and c.active = true))");
  }
}
