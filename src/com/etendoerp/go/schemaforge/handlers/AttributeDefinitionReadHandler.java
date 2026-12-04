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
import java.util.LinkedHashMap;
import java.util.Map;

import org.apache.commons.lang3.StringUtils;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.model.ad.datamodel.Table;
import org.hibernate.criterion.Order;
import org.hibernate.criterion.Restrictions;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import com.etendoerp.go.schemaforge.data.SFEntity;
import com.etendoerp.go.schemaforge.util.NeoAccessHelper;
import com.etendoerp.go.attributes.AttributeTargetResolver;
import org.openbravo.base.model.Entity;

import com.etendoerp.go.attributes.AttributeCategorizer;
import com.etendoerp.go.schemaforge.NeoContext;
import com.etendoerp.go.schemaforge.NeoEndpointType;
import com.etendoerp.go.schemaforge.NeoExtension;
import com.etendoerp.go.schemaforge.NeoHandler;
import com.etendoerp.go.schemaforge.NeoResponse;

/**
 * Lets the client learn at runtime which attributes apply to a configured table/categorizer value (ETP-5977).
 * A definition with no scope rows is global; a scoped definition is returned only for a matching value.
 */
@NeoExtension(spec = "attribute-definition", entity = "attributeDefinition")
public class AttributeDefinitionReadHandler implements NeoHandler {

  static final String PARAM = "attrValue";
  static final String TABLE_PARAM = "attrTable";
  static final String TARGETS_PARAM = "attributeTargets";

  @Override
  public NeoResponse handle(NeoContext context) {
    return null;
  }

  @Override
  public NeoResponse afterHandle(NeoContext context) {
    if (context == null || context.getEndpointType() != NeoEndpointType.CRUD
        || !"GET".equals(context.getHttpMethod()) || context.isReadById()
        || context.getQueryParams() == null
        || !"true".equalsIgnoreCase(context.getQueryParams().get(TARGETS_PARAM))) {
      return null;
    }
    try {
      Map<String, SFEntity> targets = new LinkedHashMap<>();
      var candidates = OBDal.getInstance().createCriteria(SFEntity.class);
      candidates.add(Restrictions.eq(SFEntity.PROPERTY_ISACTIVE, true));
      candidates.add(Restrictions.eq(SFEntity.PROPERTY_ISINCLUDED, true));
      candidates.add(Restrictions.eq(SFEntity.PROPERTY_GET, true));
      candidates.addOrder(Order.asc("name"));
      for (SFEntity candidate : candidates.list()) {
        if (candidate.getADTab() == null || candidate.getADTab().getTable() == null
            || candidate.getETGOSFSpec() == null || candidate.getETGOSFSpec().getADWindow() == null
            || StringUtils.isBlank(candidate.getName())
            || StringUtils.isBlank(candidate.getETGOSFSpec().getName())
            || !NeoAccessHelper.hasWindowAccess(candidate.getETGOSFSpec().getADWindow().getId(), "GET")) {
          continue;
        }
        Table table = candidate.getADTab().getTable();
        try {
          AttributeTargetResolver.entity(table);
        } catch (RuntimeException unsupported) {
          continue;
        }
        targets.putIfAbsent(table.getId(), candidate);
      }
      JSONArray rows = new JSONArray();
      for (Map.Entry<String, SFEntity> target : targets.entrySet()) {
        SFEntity entity = target.getValue();
        Table table = entity.getADTab().getTable();
        Entity dalEntity = AttributeTargetResolver.entity(table);
        String tableName = StringUtils.firstNonBlank(table.getDBTableName(), dalEntity.getTableName(),
            dalEntity.getName(), table.getId());
        String label = StringUtils.firstNonBlank(table.getName(), dalEntity.getName(), tableName);
        String specName = entity.getETGOSFSpec().getName();
        String entityName = StringUtils.firstNonBlank(entity.getName(), dalEntity.getName());
        JSONObject row = new JSONObject();
        row.put("tableId", table.getId());
        row.put("tableName", tableName);
        row.put("label", label);
        row.put("spec", specName);
        row.put("entity", entityName);
        row.put("url", "/sws/neo/" + specName + "/" + entityName);
        row.put("identifier", com.etendoerp.go.schemaforge.selector.meta.SelectorDescriptorResolver
            .findIdentifierProperty(dalEntity));
        AttributeCategorizer.Config categorizer = AttributeCategorizer.forTable(table);
        row.put("categorizer", categorizer == null ? JSONObject.NULL : categorizer.getColumn().getName());
        rows.put(row);
      }
      JSONObject body = new JSONObject();
      JSONObject response = new JSONObject();
      response.put("data", rows);
      response.put("status", 0);
      body.put("response", response);
      return NeoResponse.ok(body);
    } catch (JSONException e) {
      throw new IllegalStateException("Could not build configurable attribute target metadata", e);
    }
  }

  @Override
  public List<String> readPredicates(NeoContext context) {
    String tableId = context.getQueryParams() == null ? null : context.getQueryParams().get(TABLE_PARAM);
    String category = context.getQueryParams() == null ? null : context.getQueryParams().get(PARAM);
    if (StringUtils.isBlank(tableId)) {
      return List.of();
    }
    if (!tableId.matches("[A-Za-z0-9_-]{1,32}")) {
      throw new IllegalArgumentException(TABLE_PARAM + " is not a valid AD table id");
    }
    Table targetTable = OBDal.getInstance().get(Table.class, tableId);
    AttributeTargetResolver.entity(targetTable);
    String tableIdLiteral = targetTable.getId().replace("'", "''");
    if (StringUtils.isBlank(category)) {
      return List.of("e.active = true and e.table.id = '" + tableIdLiteral + "'");
    }
    if (!category.matches("[A-Za-z0-9_-]{1,32}")) {
      throw new IllegalArgumentException(PARAM + " is not a valid categorizer value id");
    }
    AttributeCategorizer.Config categorizer = AttributeCategorizer.forTable(targetTable);
    if (categorizer == null) {
      throw new IllegalArgumentException(PARAM + " cannot be used because this table has no configured categorizer");
    }
    BaseOBObject value = AttributeCategorizer.value(categorizer, category,
        OBContext.getOBContext().getCurrentClient().getId());
    if (value == null) {
      throw new IllegalArgumentException(PARAM + " does not name a categorizer value of this client");
    }
    String resolvedValueId = value.getId().toString().replace("'", "''");
    return List.of("e.active = true and e.table.id = '" + tableIdLiteral + "' and ((e.global = true and not exists (select 1 from ETGO_AttrDefCategory c"
        + " where c.attributeDefinition = e)) or exists (select 1 from ETGO_AttrDefCategory c where c.attributeDefinition = e"
        + " and c.client.id = c.attributeDefinition.client.id"
        + " and c.categorizerValueID = '" + resolvedValueId + "' and c.active = true))");
  }
}
