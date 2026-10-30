/*
 * *************************************************************************
 * The contents of this file are subject to the Etendo License
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 * https://github.com/etendosoftware/etendo_core/blob/main/legal/Etendo_license.txt
 * All portions are Copyright (C) 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */

package com.etendoerp.go.attributes;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.Collectors;

import org.apache.commons.lang3.StringUtils;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.hibernate.FlushMode;
import org.hibernate.query.Query;
import org.openbravo.dal.core.OBContext;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.datamodel.Table;
import org.openbravo.base.exception.OBException;
import org.openbravo.service.json.JsonUtils;

import com.etendoerp.go.schemaforge.NeoContext;
import com.etendoerp.go.schemaforge.NeoResponse;
import com.etendoerp.go.schemaforge.data.ETGOAttrDef;
import com.etendoerp.go.schemaforge.data.ETGOAttrDefCategory;
import com.etendoerp.go.schemaforge.data.ETGOAttrDefOption;

/**
 * Adds definitions and attribute values to a paginated NEO list response for the AD table in its context.
 */
public final class AttributeGridPayload {

  public static final String REQUEST_PARAMETER = "attrGrid";
  private static final String FIELD_RESPONSE = "response";
  private static final String FIELD_DATA = "data";
  private static final int MAX_CATEGORIZER_OPTIONS = 500;

  private static final class OptionSet {
    private final Map<String, String> values;
    private final boolean truncated;

    private OptionSet(Map<String, String> values, boolean truncated) {
      this.values = values;
      this.truncated = truncated;
    }
  }

  private AttributeGridPayload() {
  }

  /**
   * Whether this list request asks for the configurable-attributes payload.
   *
   * @param context the NEO request
   * @return {@code true} only for the explicit workbench request
   */
  public static boolean requested(NeoContext context) {
    return context != null && context.getQueryParams() != null
        && "true".equalsIgnoreCase(context.getQueryParams().get(REQUEST_PARAMETER));
  }

  /**
   * Adds page-only attribute values plus readable definitions, scopes and options to the response.
   * Related values are restricted to record ids already present on this page.
   *
   * @param context the NEO entity list request
   * @param target the normal NEO list response
   * @return the same response with a {@code response.attributeGrid} object
   */
  public static NeoResponse attach(NeoContext context, NeoResponse target) {
    if (target == null || target.getBody() == null) {
      return target;
    }
    try {
      JSONObject response = target.getBody().optJSONObject(FIELD_RESPONSE);
      JSONArray rows = response == null ? null : response.optJSONArray(FIELD_DATA);
      if (response == null || rows == null) {
        return target;
      }

      OBContext obContext = OBContext.getOBContext();
      List<String> clients = Arrays.asList(obContext.getReadableClients());
      List<String> orgs = Arrays.asList(obContext.getReadableOrganizations());
      Table targetTable = context.getAdTab() == null ? null : context.getAdTab().getTable();
      org.openbravo.base.model.Entity targetEntity = AttributeTargetResolver.entity(targetTable);
      List<String> recordIds = new ArrayList<>();
      for (int i = 0; i < rows.length(); i++) {
        JSONObject row = rows.optJSONObject(i);
        if (row != null && StringUtils.isNotBlank(row.optString("id", null))) {
          recordIds.add(row.optString("id"));
        }
      }

      List<ETGOAttrDef> definitions = definitions(targetTable, clients, orgs);
      List<String> definitionIds = definitions.stream().map(ETGOAttrDef::getId)
          .collect(Collectors.toList());
      Set<String> readableIds = AttributeTargetResolver.readableRecordIds(targetTable, recordIds, clients, orgs);
      if (readableIds.size() != new HashSet<>(recordIds).size()) {
        throw new OBException("The NEO page contains a record outside the target table or readable tenant scope");
      }
      String currentClientId = obContext.getCurrentClient().getId();
      AttributeCategorizer.Config categorizer = AttributeCategorizer.forTable(targetTable);
      OptionSet optionSet = options(categorizer, currentClientId, orgs);
      JSONObject categorizerJson = categorizer(categorizer, optionSet);
      JSONArray definitionsJson = definitions(definitions, definitionIds, clients, orgs, categorizer, optionSet.values);
      attachEnumOptions(definitionsJson, enumOptions(definitionIds, clients, orgs));
      Map<String, Boolean> globalByDefinition = globalFlags(definitionsJson);
      attachCategorizer(rows, recordIds, targetEntity.getName(), categorizer, clients, orgs);
      attachValues(rows, recordIds, definitionIds, clients, orgs, categorizer, globalByDefinition);

      JSONObject grid = new JSONObject();
      grid.put("tableId", targetTable.getId());
      grid.put("tableName", targetTable.getDBTableName());
      grid.put("identifier", com.etendoerp.go.schemaforge.selector.meta.SelectorDescriptorResolver
          .findIdentifierProperty(targetEntity));
      grid.put("categorizer", categorizerJson == null ? JSONObject.NULL : categorizerJson);
      grid.put("definitions", definitionsJson);
      response.put("attributeGrid", grid);
      return target;
    } catch (JSONException e) {
      throw new OBException("Could not build configurable attribute grid response", e);
    }
  }

  private static List<ETGOAttrDef> definitions(Table targetTable, List<String> clients, List<String> orgs) {
    if (clients.isEmpty() || orgs.isEmpty()) {
      return List.of();
    }
    Query<ETGOAttrDef> query = OBDal.getInstance().getSession().createQuery(
        "select d from ETGO_AttrDef d where d.active = true and d.client.id in (:clients)"
            + " and d.organization.id in (:orgs) order by d.sequenceNumber, d.name, d.id",
        ETGOAttrDef.class);
    query.setParameterList("clients", clients);
    query.setParameterList("orgs", orgs);
    query.setHibernateFlushMode(FlushMode.MANUAL);
    return query.list().stream()
        .filter(definition -> definition.getTable() != null && targetTable != null
            && targetTable.getId().equals(definition.getTable().getId()))
        .filter(definition -> ConfigurableAttributeRules.isSupportedType(definition.getDataType()))
        .collect(Collectors.toList());
  }

  private static JSONArray definitions(List<ETGOAttrDef> definitions, List<String> definitionIds,
      List<String> clients, List<String> orgs, AttributeCategorizer.Config categorizer,
      Map<String, String> options) throws JSONException {
    Map<String, List<ETGOAttrDefCategory>> scopesByDefinition = new HashMap<>();
    Set<String> definitionsWithAnyScope = new HashSet<>();
    if (!definitionIds.isEmpty()) {
      // This query is only an internal presence check. Do not return scope IDs or values from
      // organizations the current role cannot read, but do not mistake hidden scopes for global.
      Query<String> existenceQuery = OBDal.getInstance().getSession().createQuery(
          "select distinct s.attributeDefinition.id from ETGO_AttrDefCategory s"
              + " where s.attributeDefinition.id in (:definitions)",
          String.class);
      existenceQuery.setParameterList("definitions", definitionIds);
      existenceQuery.setHibernateFlushMode(FlushMode.MANUAL);
      definitionsWithAnyScope.addAll(existenceQuery.list());
    }
    if (!definitionIds.isEmpty() && !clients.isEmpty() && !orgs.isEmpty()) {
      Query<ETGOAttrDefCategory> query = OBDal.getInstance().getSession().createQuery(
          "select s from ETGO_AttrDefCategory s where s.active = true"
              + " and s.attributeDefinition.id in (:definitions)"
              + " and s.client.id = s.attributeDefinition.client.id"
              + " and s.client.id in (:clients) and s.organization.id in (:orgs)",
          ETGOAttrDefCategory.class);
      query.setParameterList("definitions", definitionIds);
      query.setParameterList("clients", clients);
      query.setParameterList("orgs", orgs);
      query.setHibernateFlushMode(FlushMode.MANUAL);
      for (ETGOAttrDefCategory scope : query.list()) {
        scopesByDefinition.computeIfAbsent(scope.getAttributeDefinition().getId(), ignored -> new ArrayList<>())
            .add(scope);
      }
    }

    JSONArray result = new JSONArray();
    for (ETGOAttrDef definition : definitions) {
      JSONObject json = new JSONObject();
      json.put("id", definition.getId());
      json.put("value", definition.getSearchKey());
      json.put("name", definition.getName());
      json.put("dataType", definition.getDataType());
      json.put("mandatory", Boolean.TRUE.equals(definition.isMandatory()));
      json.put("sequenceNumber", definition.getSequenceNumber());
      JSONArray scopeIds = new JSONArray();
      JSONArray scopeNames = new JSONArray();
      List<ETGOAttrDefCategory> definitionScopes = scopesByDefinition.getOrDefault(definition.getId(), List.of());
      for (ETGOAttrDefCategory scope : definitionScopes) {
        String valueId = scopeValueId(scope);
        if (StringUtils.isBlank(valueId)) {
          continue;
        }
        scopeIds.put(valueId);
        String valueName = options.get(valueId);
        if (valueName == null && categorizer != null) {
          BaseOBObject target = AttributeCategorizer.value(categorizer, valueId, definition.getClient().getId());
          valueName = target == null ? valueId : String.valueOf(target.get(categorizer.getDisplayProperty()));
        }
        scopeNames.put(valueName == null ? valueId : valueName);
      }
      json.put("scopeValueIds", scopeIds);
      json.put("scopeNames", scopeNames);
      json.put("global", Boolean.TRUE.equals(definition.isGlobal())
          && !definitionsWithAnyScope.contains(definition.getId()));
      result.put(json);
    }
    return result;
  }

  private static Map<String, JSONArray> enumOptions(List<String> definitionIds, List<String> clients, List<String> orgs)
      throws JSONException {
    Map<String, JSONArray> result = new HashMap<>();
    if (definitionIds.isEmpty() || clients.isEmpty() || orgs.isEmpty()) {
      return result;
    }
    Query<ETGOAttrDefOption> query = OBDal.getInstance().getSession().createQuery(
        "select o from ETGO_Attr_Def_Option o where o.active = true and o.attributeDefinition.id in (:definitions)"
            + " and o.client.id = o.attributeDefinition.client.id and o.client.id in (:clients)"
            + " and o.organization.id in (:orgs) order by o.attributeDefinition.id, o.sequenceNumber, o.name, o.id",
        ETGOAttrDefOption.class);
    query.setParameterList("definitions", definitionIds);
    query.setParameterList("clients", clients);
    query.setParameterList("orgs", orgs);
    query.setHibernateFlushMode(FlushMode.MANUAL);
    for (ETGOAttrDefOption option : query.list()) {
      String definitionId = option.getAttributeDefinition().getId();
      JSONArray choices = result.computeIfAbsent(definitionId, ignored -> new JSONArray());
      JSONObject choice = new JSONObject();
      choice.put("value", option.getValue());
      choice.put("label", option.getName());
      choices.put(choice);
    }
    return result;
  }

  private static void attachEnumOptions(JSONArray definitions, Map<String, JSONArray> options) throws JSONException {
    for (int i = 0; i < definitions.length(); i++) {
      JSONObject definition = definitions.optJSONObject(i);
      if (definition != null && ConfigurableAttributeRules.TYPE_ENUM.equals(definition.optString("dataType"))) {
        JSONArray choices = options.get(definition.optString("id"));
        definition.put("options", choices == null ? new JSONArray() : choices);
      }
    }
  }

  private static OptionSet options(AttributeCategorizer.Config categorizer, String clientId,
      List<String> orgs) {
    Map<String, String> result = new LinkedHashMap<>();
    if (categorizer == null || StringUtils.isBlank(clientId) || orgs.isEmpty()) {
      return new OptionSet(result, false);
    }
    String hql = "select v from " + categorizer.getTargetEntity().getName() + " v"
        + " where v.client.id = :client and v.organization.id in (:orgs)";
    if (categorizer.getTargetEntity().getProperty("active") != null) {
      hql += " and v.active = true";
    }
    hql += " order by v." + categorizer.getDisplayProperty() + ", v.id";
    Query<BaseOBObject> query = OBDal.getInstance().getSession().createQuery(hql, BaseOBObject.class);
    query.setParameter("client", clientId);
    query.setParameterList("orgs", orgs);
    query.setHibernateFlushMode(FlushMode.MANUAL);
    query.setMaxResults(MAX_CATEGORIZER_OPTIONS + 1);
    boolean truncated = false;
    for (BaseOBObject value : query.list()) {
      if (result.size() >= MAX_CATEGORIZER_OPTIONS) {
        truncated = true;
        break;
      }
      Object owner = value.get("client");
      if (owner instanceof BaseOBObject && clientId.equals(((BaseOBObject) owner).getId().toString())) {
        Object label = value.get(categorizer.getDisplayProperty());
        result.put(value.getId().toString(), label == null ? value.getId().toString() : String.valueOf(label));
      }
    }
    return new OptionSet(result, truncated);
  }

  private static JSONObject categorizer(AttributeCategorizer.Config config, OptionSet options)
      throws JSONException {
    if (config == null) {
      return null;
    }
    JSONObject result = new JSONObject();
    result.put("columnId", config.getColumn().getId());
    result.put("columnName", config.getColumn().getDBColumnName());
    result.put("label", config.getColumn().getName());
    result.put("referenceId", config.getColumn().getReference().getId());
    result.put("targetTableId", config.getTargetTable().getId());
    result.put("targetTableName", config.getTargetTable().getDBTableName());
    result.put("propertyName", config.getSourceProperty());
    JSONArray values = new JSONArray();
    for (Map.Entry<String, String> option : options.values.entrySet()) {
      JSONObject item = new JSONObject();
      item.put("id", option.getKey());
      item.put("name", option.getValue());
      values.put(item);
    }
    result.put("options", values);
    result.put("optionsTruncated", options.truncated);
    return result;
  }

  private static void attachCategorizer(JSONArray rows, List<String> recordIds, String targetEntityName,
      AttributeCategorizer.Config config, List<String> clients, List<String> orgs) throws JSONException {
    if (config == null || recordIds.isEmpty() || clients.isEmpty() || orgs.isEmpty()) {
      return;
    }
    String path = config.getSourceProperty();
    String hql = "select e.id, e." + path + ".id, e." + path + "." + config.getDisplayProperty()
        + " from " + targetEntityName + " e where e.id in (:ids) and e.client.id in (:clients)"
        + " and e.organization.id in (:orgs)";
    Query<Object[]> query = OBDal.getInstance().getSession().createQuery(hql, Object[].class);
    query.setParameterList("ids", recordIds);
    query.setParameterList("clients", clients);
    query.setParameterList("orgs", orgs);
    query.setHibernateFlushMode(FlushMode.MANUAL);
    Map<String, JSONObject> values = new HashMap<>();
    for (Object[] value : query.list()) {
      JSONObject json = new JSONObject();
      json.put("valueId", value[1] == null ? JSONObject.NULL : value[1]);
      json.put("valueName", value[2] == null ? JSONObject.NULL : value[2]);
      values.put(String.valueOf(value[0]), json);
    }
    for (int i = 0; i < rows.length(); i++) {
      JSONObject row = rows.optJSONObject(i);
      if (row != null && values.containsKey(row.optString("id"))) {
        row.put("_categorizer", values.get(row.optString("id")));
      }
    }
  }

  private static void attachValues(JSONArray rows, List<String> recordIds, List<String> definitionIds,
      List<String> clients, List<String> orgs, AttributeCategorizer.Config categorizer,
      Map<String, Boolean> globalByDefinition) throws JSONException {
    if (recordIds.isEmpty() || definitionIds.isEmpty() || clients.isEmpty() || orgs.isEmpty()) {
      return;
    }
    Map<String, JSONObject> rowsByRecordId = new HashMap<>();
    for (int i = 0; i < rows.length(); i++) {
      JSONObject row = rows.optJSONObject(i);
      if (row != null) {
        rowsByRecordId.put(row.optString("id"), row);
      }
    }
    Query<BaseOBObject> query = OBDal.getInstance().getSession().createQuery(
        "select v from ETGO_Attr_Record_Value v where v.active = true"
            + " and v.recordId in (:records) and v.attributeDefinition.id in (:definitions)"
            + " and v.client.id in (:clients) and v.organization.id in (:orgs)",
        BaseOBObject.class);
    query.setParameterList("records", recordIds);
    query.setParameterList("definitions", definitionIds);
    query.setParameterList("clients", clients);
    query.setParameterList("orgs", orgs);
    query.setHibernateFlushMode(FlushMode.MANUAL);
    Map<String, List<String>> scopesByDefinition = new HashMap<>();
    Set<String> definitionsWithScopeRows = new HashSet<>();
    Query<Object[]> scopes = OBDal.getInstance().getSession().createQuery(
        "select s.attributeDefinition.id, s.categorizerValueID, s.active from ETGO_AttrDefCategory s"
            + " where s.attributeDefinition.id in (:definitions)"
            + " and s.client.id = s.attributeDefinition.client.id"
            + " and s.client.id in (:clients) and s.organization.id in (:orgs)", Object[].class);
    scopes.setParameterList("definitions", definitionIds);
    scopes.setParameterList("clients", clients);
    scopes.setParameterList("orgs", orgs);
    scopes.setHibernateFlushMode(FlushMode.MANUAL);
    for (Object[] scope : scopes.list()) {
      String defId = String.valueOf(scope[0]);
      definitionsWithScopeRows.add(defId);
      String valueId = scope[1] == null ? null : String.valueOf(scope[1]);
      if (Boolean.TRUE.equals(scope[2]) && valueId != null) {
        scopesByDefinition.computeIfAbsent(defId, ignored -> new ArrayList<>()).add(valueId);
      }
    }
    for (BaseOBObject value : query.list()) {
      String recordId = String.valueOf(value.get("recordId"));
      ETGOAttrDef attributeDefinition = (ETGOAttrDef) value.get("attributeDefinition");
      if (!((BaseOBObject) value.get("client")).getId().equals(attributeDefinition.getClient().getId())) {
        continue;
      }
      JSONObject row = rowsByRecordId.get(recordId);
      if (row == null) {
        continue;
      }
      List<String> scopedValues = scopesByDefinition.getOrDefault(attributeDefinition.getId(), List.of());
      String definitionId = attributeDefinition.getId();
      if (!Boolean.TRUE.equals(globalByDefinition.get(definitionId))
          || definitionsWithScopeRows.contains(definitionId)) {
        JSONObject rowCategorizer = row.optJSONObject("_categorizer");
        String rowValueId = rowCategorizer == null ? null : rowCategorizer.optString("valueId", null);
        if (StringUtils.isBlank(rowValueId) || !scopedValues.contains(rowValueId)) {
          continue;
        }
      }
      JSONObject attributes = row.optJSONObject("_attributes");
      if (attributes == null) {
        attributes = new JSONObject();
        row.put("_attributes", attributes);
      }
      JSONObject attributeValue = new JSONObject();
      Object numberValue = value.get("numberValue");
      Object dateValue = value.get("dateValue");
      Object attributeRawValue = numberValue != null ? numberValue
          : dateValue != null ? calendarDate((java.util.Date) dateValue) : value.get("textValue");
      attributeValue.put("value", attributeRawValue == null ? JSONObject.NULL : attributeRawValue);
      attributeValue.put("id", value.getId());
      java.util.Date updated = (java.util.Date) value.get("updated");
      attributeValue.put("updated", updated == null ? JSONObject.NULL
          : JsonUtils.convertToCorrectXSDFormat(JsonUtils.createDateTimeFormat().format(updated)));
      attributes.put(attributeDefinition.getId(), attributeValue);
    }
  }

  private static Map<String, Boolean> globalFlags(JSONArray definitions) {
    Map<String, Boolean> result = new HashMap<>();
    for (int i = 0; i < definitions.length(); i++) {
      JSONObject definition = definitions.optJSONObject(i);
      if (definition != null) {
        result.put(definition.optString("id"), definition.optBoolean("global", false));
      }
    }
    return result;
  }

  private static String scopeValueId(ETGOAttrDefCategory scope) {
    if (StringUtils.isNotBlank(scope.getCategorizerValueID())) {
      return scope.getCategorizerValueID();
    }
    return null;
  }

  private static String calendarDate(java.util.Date value) {
    if (value instanceof java.sql.Date) {
      return ((java.sql.Date) value).toLocalDate().toString();
    }
    return java.time.Instant.ofEpochMilli(value.getTime()).atZone(java.time.ZoneOffset.UTC).toLocalDate().toString();
  }
}
