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
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.datamodel.Table;
import org.hibernate.criterion.Order;
import org.hibernate.criterion.Restrictions;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import com.etendoerp.go.schemaforge.data.SFEntity;
import com.etendoerp.go.schemaforge.util.NeoAccessHelper;
import com.etendoerp.go.attributes.AttributeTargetResolver;
import com.etendoerp.go.attributes.CustomFieldsFlag;
import org.openbravo.base.model.Entity;

import com.etendoerp.go.schemaforge.NeoContext;
import com.etendoerp.go.schemaforge.NeoEndpointType;
import com.etendoerp.go.schemaforge.NeoExtension;
import com.etendoerp.go.schemaforge.NeoHandler;
import com.etendoerp.go.schemaforge.NeoResponse;

/**
 * Lets the client learn at runtime which attributes apply to a target table (ETP-5977): every active
 * definition of the table applies to every record of it ({@code ?attrTable=}), and
 * {@code ?attributeTargets=true} lists the tables that can carry attributes.
 */
@NeoExtension(spec = "attribute-definition", entity = "attributeDefinition")
public class AttributeDefinitionReadHandler implements NeoHandler {

  static final String TABLE_PARAM = "attrTable";
  static final String TARGETS_PARAM = "attributeTargets";

  /**
   * Gate of the {@code custom-fields} flag for {@code attributeDefinition}: every surface and channel
   * of the entity, including {@code ?attributeTargets=true}, answers 403 {@code feature_disabled}
   * while it is off.
   */
  @Override
  public NeoResponse handle(NeoContext context) {
    return CustomFieldsFlag.refusalIfDisabled();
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

  /**
   * Restricts the definition list to the active definitions of {@code ?attrTable=}. While the
   * {@code custom-fields} flag is off it matches no row ({@link CustomFieldsFlag#readPredicatesIfDisabled}),
   * which closes the {@code ?_distinct=} fetch the pre-hook does not reach.
   *
   * <p>The table id is spliced as a literal: {@link NeoHandler#readPredicates} has no bind-parameter
   * mechanism (each predicate is HQL text ANDed verbatim into core's where clause). It is safe because the
   * request value is first checked against the AD id alphabet and then replaced by the id of the
   * {@link Table} the DAL actually loaded, which must resolve to a supported target entity.</p>
   */
  @Override
  public List<String> readPredicates(NeoContext context) {
    List<String> disabled = CustomFieldsFlag.readPredicatesIfDisabled();
    if (!disabled.isEmpty()) {
      return disabled;
    }
    String tableId = context.getQueryParams() == null ? null : context.getQueryParams().get(TABLE_PARAM);
    if (StringUtils.isBlank(tableId)) {
      return List.of();
    }
    if (!tableId.matches("[A-Za-z0-9_-]{1,32}")) {
      throw new IllegalArgumentException(TABLE_PARAM + " is not a valid AD table id");
    }
    Table targetTable = OBDal.getInstance().get(Table.class, tableId);
    AttributeTargetResolver.entity(targetTable);
    String tableIdLiteral = targetTable.getId().replace("'", "''");
    return List.of("e.active = true and e.table.id = '" + tableIdLiteral + "'");
  }
}
