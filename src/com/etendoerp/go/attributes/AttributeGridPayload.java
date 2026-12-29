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

import java.sql.Timestamp;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Date;
import java.util.Arrays;
import java.util.HashMap;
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
import com.etendoerp.go.schemaforge.data.ETGOAttrDefOption;
import com.etendoerp.go.schemaforge.data.SFSpec;

/**
 * Adds definitions and attribute values to a paginated NEO list response for the window (spec) in its context.
 * Only the header list of a window that accepts custom fields gets a grid ({@link CustomFieldTargets}).
 */
public final class AttributeGridPayload {

  public static final String REQUEST_PARAMETER = "attrGrid";
  private static final String FIELD_RESPONSE = "response";
  private static final String FIELD_DATA = "data";
  private static final String FIELD_VALUE = "value";
  private static final String PARAM_DEFINITIONS = "definitions";
  private static final String PARAM_CLIENTS = "clients";
  private static final String PARAM_ORGS = "orgs";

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
   * Adds page-only attribute values plus readable definitions and enum options to the response.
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

      if (!CustomFieldTargets.isHeaderRequest(context)) {
        return CustomFieldTargets.windowNotAllowed(400);
      }
      SFSpec targetSpec = context.getSfEntity().getETGOSFSpec();
      List<ETGOAttrDef> definitions = definitions(targetSpec, clients, orgs);
      List<String> definitionIds = definitions.stream().map(ETGOAttrDef::getId)
          .collect(Collectors.toList());
      Set<String> readableIds = AttributeTargetResolver.readableRecordIds(targetTable, recordIds, clients, orgs);
      if (readableIds.size() != new HashSet<>(recordIds).size()) {
        throw new OBException("The NEO page contains a record outside the target table or readable tenant scope");
      }
      JSONArray definitionsJson = definitions(definitions);
      attachEnumOptions(definitionsJson, enumOptions(definitionIds, clients, orgs));
      attachValues(rows, recordIds, definitionIds, clients, orgs);

      JSONObject grid = new JSONObject();
      grid.put("spec", targetSpec.getName());
      grid.put("tableId", targetTable.getId());
      grid.put("tableName", targetTable.getDBTableName());
      grid.put("identifier", com.etendoerp.go.schemaforge.selector.meta.SelectorDescriptorResolver
          .findIdentifierProperty(targetEntity));
      grid.put(PARAM_DEFINITIONS, definitionsJson);
      response.put("attributeGrid", grid);
      return target;
    } catch (JSONException e) {
      throw new OBException("Could not build configurable attribute grid response", e);
    }
  }

  /**
   * The active definitions of the request's window (spec), never of another window on the same table.
   *
   * @param targetSpec the window
   * @param clients    the readable clients of the session
   * @param orgs       the readable organizations of the session
   * @return the active definitions of a supported type, in display order
   */
  static List<ETGOAttrDef> definitions(SFSpec targetSpec, List<String> clients, List<String> orgs) {
    if (targetSpec == null || clients.isEmpty() || orgs.isEmpty()) {
      return List.of();
    }
    Query<ETGOAttrDef> query = OBDal.getInstance().getSession().createQuery(
        "select d from ETGO_AttrDef d where d.active = true and d." + ETGOAttrDef.PROPERTY_SPEC + ".id = :spec"
            + " and d.client.id in (:clients) and d.organization.id in (:orgs)"
            + " order by d.sequenceNumber, d.name, d.id",
        ETGOAttrDef.class);
    query.setParameter("spec", targetSpec.getId());
    query.setParameterList(PARAM_CLIENTS, clients);
    query.setParameterList(PARAM_ORGS, orgs);
    query.setHibernateFlushMode(FlushMode.MANUAL);
    return query.list().stream()
        .filter(definition -> ConfigurableAttributeRules.isSupportedType(definition.getDataType()))
        .collect(Collectors.toList());
  }

  /**
   * The JSON of definitions: {@code id}, {@code value} (the code), {@code name}, {@code dataType}, {@code mandatory}
   * and {@code sequenceNumber}.
   *
   * @param definitions the definitions, in display order
   * @return one JSON object per definition
   * @throws JSONException when a row cannot be built
   */
  static JSONArray definitions(List<ETGOAttrDef> definitions) throws JSONException {
    JSONArray result = new JSONArray();
    for (ETGOAttrDef definition : definitions) {
      JSONObject json = new JSONObject();
      json.put("id", definition.getId());
      json.put(FIELD_VALUE, definition.getSearchKey());
      json.put("name", definition.getName());
      json.put("dataType", definition.getDataType());
      json.put("mandatory", Boolean.TRUE.equals(definition.isMandatory()));
      json.put("sequenceNumber", definition.getSequenceNumber());
      result.put(json);
    }
    return result;
  }

  /**
   * The active, readable options of the given list definitions.
   *
   * @param definitionIds the definitions whose options are read
   * @param clients       the readable clients of the session
   * @param orgs          the readable organizations of the session
   * @return the options ({@code value}, {@code label}) by definition id
   * @throws JSONException when an option cannot be built
   */
  static Map<String, JSONArray> enumOptions(List<String> definitionIds, List<String> clients, List<String> orgs)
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
    query.setParameterList(PARAM_DEFINITIONS, definitionIds);
    query.setParameterList(PARAM_CLIENTS, clients);
    query.setParameterList(PARAM_ORGS, orgs);
    query.setHibernateFlushMode(FlushMode.MANUAL);
    for (ETGOAttrDefOption option : query.list()) {
      String definitionId = option.getAttributeDefinition().getId();
      JSONArray choices = result.computeIfAbsent(definitionId, ignored -> new JSONArray());
      JSONObject choice = new JSONObject();
      choice.put(FIELD_VALUE, option.getValue());
      choice.put("label", option.getName());
      choices.put(choice);
    }
    return result;
  }

  /**
   * Adds {@code options} to every list definition of {@code definitions}, empty when it has none.
   *
   * @param definitions the definitions JSON of {@link #definitions(List)}
   * @param options     the options by definition id of {@link #enumOptions}
   * @throws JSONException when a definition cannot be changed
   */
  static void attachEnumOptions(JSONArray definitions, Map<String, JSONArray> options) throws JSONException {
    for (int i = 0; i < definitions.length(); i++) {
      JSONObject definition = definitions.optJSONObject(i);
      if (definition != null && ConfigurableAttributeRules.TYPE_ENUM.equals(definition.optString("dataType"))) {
        JSONArray choices = options.get(definition.optString("id"));
        definition.put("options", choices == null ? new JSONArray() : choices);
      }
    }
  }

  private static void attachValues(JSONArray rows, List<String> recordIds, List<String> definitionIds,
      List<String> clients, List<String> orgs) throws JSONException {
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
    query.setParameterList(PARAM_DEFINITIONS, definitionIds);
    query.setParameterList(PARAM_CLIENTS, clients);
    query.setParameterList(PARAM_ORGS, orgs);
    query.setHibernateFlushMode(FlushMode.MANUAL);
    for (BaseOBObject value : query.list()) {
      String recordId = String.valueOf(value.get("recordId"));
      if (ownedByDefinitionClient(value)) {
        JSONObject row = rowsByRecordId.get(recordId);
        if (row != null) {
          putAttributeValue(row, value);
        }
      }
    }
  }

  /** A value row counts only when it shares its definition's client; any other row is ignored. */
  private static boolean ownedByDefinitionClient(BaseOBObject value) {
    ETGOAttrDef attributeDefinition = (ETGOAttrDef) value.get("attributeDefinition");
    return ((BaseOBObject) value.get("client")).getId().equals(attributeDefinition.getClient().getId());
  }

  /**
   * Adds the value row to the page row's {@code _attributes} object, keyed by its definition id.
   *
   * @param row   the record row ({@code id} plus anything else)
   * @param value the stored value row
   * @throws JSONException when the entry cannot be built
   */
  static void putAttributeValue(JSONObject row, BaseOBObject value) throws JSONException {
    ETGOAttrDef attributeDefinition = (ETGOAttrDef) value.get("attributeDefinition");
    JSONObject attributes = row.optJSONObject("_attributes");
    if (attributes == null) {
      attributes = new JSONObject();
      row.put("_attributes", attributes);
    }
    JSONObject attributeValue = new JSONObject();
    Object attributeRawValue = storedValue(value);
    attributeValue.put(FIELD_VALUE, attributeRawValue == null ? JSONObject.NULL : attributeRawValue);
    attributeValue.put("id", value.getId());
    Date updated = (Date) value.get("updated");
    attributeValue.put("updated", updated == null ? JSONObject.NULL
        : JsonUtils.convertToCorrectXSDFormat(JsonUtils.createDateTimeFormat().format(updated)));
    attributes.put(attributeDefinition.getId(), attributeValue);
  }

  /** The populated value column of a value row: number first, then date (as a calendar day), else text. */
  private static Object storedValue(BaseOBObject value) {
    Object numberValue = value.get("numberValue");
    Object dateValue = value.get("dateValue");
    if (numberValue != null) {
      return numberValue;
    }
    if (dateValue != null) {
      return calendarDate((Date) dateValue);
    }
    return value.get("textValue");
  }

  /**
   * The calendar day a stored date value denotes, in the server zone the writer used: a {@code Timestamp} at local
   * midnight must not be read back through UTC, which moves the day back east of UTC.
   */
  static String calendarDate(Date value) {
    if (value instanceof java.sql.Date) {
      return ((java.sql.Date) value).toLocalDate().toString();
    }
    if (value instanceof Timestamp) {
      return ((Timestamp) value).toLocalDateTime().toLocalDate().toString();
    }
    return value.toInstant().atZone(ZoneId.systemDefault()).toLocalDate().toString();
  }

}
