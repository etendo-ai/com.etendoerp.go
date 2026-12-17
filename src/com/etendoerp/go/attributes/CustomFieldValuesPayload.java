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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

import org.apache.commons.lang3.StringUtils;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.hibernate.FlushMode;
import org.hibernate.query.Query;
import org.openbravo.base.exception.OBException;
import org.openbravo.base.model.Entity;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;

import com.etendoerp.go.schemaforge.NeoContext;
import com.etendoerp.go.schemaforge.NeoResponse;
import com.etendoerp.go.schemaforge.data.ETGOAttrDef;
import com.etendoerp.go.schemaforge.data.SFSpec;

/**
 * ETP-6584: the custom fields of the records a REST response carries, for the public API.
 *
 * <p>Requested with {@value #REQUEST_PARAMETER}{@code =true} on the header entity of a window that accepts custom
 * fields: on a list (also an empty page), a read by id and the record a write echoes back. Unlike
 * {@code attrGrid}, it never refuses: with the {@code custom-fields} flag off, on another entity or on an error
 * response it adds nothing, so a caller tells "flag off" (no {@value #FIELD_DEFINITIONS} member) from "no fields"
 * (an empty definition list).</p>
 *
 * <p>Adds {@code response.}{@value #FIELD_DEFINITIONS}{@code = {spec, definitions}} with <b>every</b> definition of
 * the window the session can read, active or not ({@code id}, {@code value} (the code), {@code name},
 * {@code dataType}, {@code mandatory}, {@code active}, {@code sequenceNumber}, and {@code options} of a list), and
 * on each row {@value #FIELD_VALUES} ({@code {definitionId: value}}, active values of active definitions only) and
 * {@value #FIELD_VERSION} ({@link #version}) and {@value #FIELD_EDITABLE} (whether the window's lock rule lets the
 * record's values change now, {@link AttributeTargetResolver#isEditable}). Access follows the record's window: no
 * access to the Settings window is needed.</p>
 */
public final class CustomFieldValuesPayload {

  /** The query parameter that asks for the payload. */
  public static final String REQUEST_PARAMETER = "attrValues";
  /** The row member holding the values, keyed by definition id; also the write body member. */
  public static final String FIELD_VALUES = "_customFields";
  /** The row member holding the custom-fields version; also the write body member checked against it. */
  public static final String FIELD_VERSION = "_customFieldsVersion";
  /** The {@code response} member holding the window and its definitions. */
  public static final String FIELD_DEFINITIONS = "customFields";
  /**
   * ETP-6747: the row member telling whether the record's values can be written now, by its window's lock rule. Read
   * by the app's custom-fields tab; the public API gateway does not expose it.
   */
  public static final String FIELD_EDITABLE = "_customFieldsEditable";

  private static final String FIELD_RESPONSE = "response";
  private static final String FIELD_DATA = "data";
  private static final String FIELD_ID = "id";
  private static final String PARAM_CLIENTS = "clients";
  private static final String PARAM_ORGS = "orgs";
  private static final int VERSION_LENGTH = 22;

  private CustomFieldValuesPayload() {
  }

  /**
   * Whether the request asks for the payload.
   *
   * @param context the NEO request, or {@code null}
   * @return {@code true} when {@value #REQUEST_PARAMETER} is {@code true}
   */
  public static boolean requested(NeoContext context) {
    return context != null && context.getQueryParams() != null
        && "true".equalsIgnoreCase(context.getQueryParams().get(REQUEST_PARAMETER));
  }

  /**
   * Adds the payload to a successful response of the header entity of an allowed window while the flag is on;
   * returns any other response unchanged.
   *
   * @param context the NEO request
   * @param target  the response so far
   * @return the same response, enriched when it applies
   */
  public static NeoResponse attach(NeoContext context, NeoResponse target) {
    if (!applies(context, target)) {
      return target;
    }
    JSONObject response = target.getBody().optJSONObject(FIELD_RESPONSE);
    List<JSONObject> rows = rows(response);
    if (response == null || rows == null) {
      return target;
    }
    try {
      OBContext obContext = OBContext.getOBContext();
      List<String> clients = Arrays.asList(obContext.getReadableClients());
      List<String> orgs = Arrays.asList(obContext.getReadableOrganizations());
      SFSpec spec = context.getSfEntity().getETGOSFSpec();
      List<ETGOAttrDef> definitions = allDefinitions(spec, clients, orgs);
      List<String> activeIds = definitions.stream().filter(d -> Boolean.TRUE.equals(d.isActive()))
          .map(ETGOAttrDef::getId).collect(Collectors.toList());
      List<String> recordIds = rows.stream().map(row -> row.optString(FIELD_ID, null))
          .filter(StringUtils::isNotBlank).collect(Collectors.toList());
      Map<String, Map<String, BaseOBObject>> values = activeValues(recordIds, activeIds, clients, orgs);
      CustomFieldLock lock = CustomFieldTargets.lock(spec.getName());
      Entity entity = lock == CustomFieldLock.NONE ? null
          : AttributeTargetResolver.entity(CustomFieldTargets.table(spec));
      for (JSONObject row : rows) {
        String recordId = row.optString(FIELD_ID, null);
        if (StringUtils.isBlank(recordId)) {
          continue;
        }
        Map<String, BaseOBObject> byDefinition = values.getOrDefault(recordId, Map.of());
        JSONObject fields = new JSONObject();
        for (Map.Entry<String, BaseOBObject> entry : byDefinition.entrySet()) {
          Object stored = storedValue(entry.getValue());
          fields.put(entry.getKey(), stored == null ? JSONObject.NULL : stored);
        }
        row.put(FIELD_VALUES, fields);
        row.put(FIELD_VERSION, version(activeIds, byDefinition));
        row.put(FIELD_EDITABLE, editable(entity, lock, recordId));
      }
      JSONArray definitionsJson = definitionsJson(definitions);
      AttributeGridPayload.attachEnumOptions(definitionsJson,
          AttributeGridPayload.enumOptions(definitions.stream().map(ETGOAttrDef::getId)
              .collect(Collectors.toList()), clients, orgs));
      JSONObject payload = new JSONObject();
      payload.put("spec", spec.getName());
      payload.put("definitions", definitionsJson);
      response.put(FIELD_DEFINITIONS, payload);
      return target;
    } catch (JSONException e) {
      throw new OBException("Could not build the custom fields of the response", e);
    }
  }

  /**
   * The current custom-fields version of one record of a window, as {@link #attach} reports it on its row. The
   * public API's {@code If-Match} carries it back and a write compares it before changing anything.
   *
   * @param spec     the record's window
   * @param recordId the record
   * @return the version
   */
  public static String currentVersion(SFSpec spec, String recordId) {
    OBContext obContext = OBContext.getOBContext();
    List<String> clients = Arrays.asList(obContext.getReadableClients());
    List<String> orgs = Arrays.asList(obContext.getReadableOrganizations());
    List<String> activeIds = allDefinitions(spec, clients, orgs).stream()
        .filter(d -> Boolean.TRUE.equals(d.isActive())).map(ETGOAttrDef::getId).collect(Collectors.toList());
    Map<String, BaseOBObject> byDefinition = activeValues(List.of(recordId), activeIds, clients, orgs)
        .getOrDefault(recordId, Map.of());
    return version(activeIds, byDefinition);
  }

  /**
   * Whether a version can be taken as current without reading any record: the window has no readable active
   * definition now, and the caller's version is the one every record of such a window carries. Such a window holds
   * no value a write could overwrite, so its version cannot be stale.
   *
   * @param spec          the window
   * @param callerVersion the version the caller read
   * @return {@code true} only for that empty version on a window without active definitions
   */
  public static boolean matchesWindowWithoutDefinitions(SFSpec spec, Object callerVersion) {
    if (callerVersion == null || !version(List.of(), Map.of()).equals(String.valueOf(callerVersion))) {
      return false;
    }
    OBContext obContext = OBContext.getOBContext();
    return allDefinitions(spec, Arrays.asList(obContext.getReadableClients()),
        Arrays.asList(obContext.getReadableOrganizations())).stream()
        .noneMatch(definition -> Boolean.TRUE.equals(definition.isActive()));
  }

  /**
   * The custom-fields version of a record: a digest of the window's active definitions and of the id and
   * {@code updated} of each active value. It changes when a value is created, changed or deleted and when a
   * definition is activated or deactivated; it ignores everything else. Opaque to callers.
   *
   * @param activeDefinitionIds the active definitions of the window
   * @param valuesByDefinition  the record's active values of those definitions, by definition id
   * @return the version, {@value #VERSION_LENGTH} URL-safe characters
   */
  static String version(List<String> activeDefinitionIds, Map<String, BaseOBObject> valuesByDefinition) {
    StringBuilder text = new StringBuilder();
    activeDefinitionIds.stream().sorted().forEach(id -> text.append(id).append(','));
    text.append('|');
    for (Map.Entry<String, BaseOBObject> entry : new TreeMap<>(valuesByDefinition).entrySet()) {
      Date updated = (Date) entry.getValue().get("updated");
      text.append(entry.getKey()).append(':').append(entry.getValue().getId()).append(':')
          .append(updated == null ? 0L : updated.getTime()).append(';');
    }
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.toString().getBytes(StandardCharsets.UTF_8));
      return Base64.getUrlEncoder().withoutPadding().encodeToString(digest).substring(0, VERSION_LENGTH);
    } catch (NoSuchAlgorithmException e) {
      throw new OBException("SHA-256 is not available", e);
    }
  }

  /**
   * Whether a row's values can be written now. A window without a lock needs no record; otherwise the record is read
   * through the session (the response just read or wrote it, so it is normally cached) and an unreadable one is
   * closed.
   */
  private static boolean editable(Entity entity, CustomFieldLock lock, String recordId) {
    if (lock == CustomFieldLock.NONE) {
      return true;
    }
    BaseOBObject target = (BaseOBObject) OBDal.getInstance().get(entity.getName(), recordId);
    return target != null && AttributeTargetResolver.isEditable(target, lock);
  }

  private static boolean applies(NeoContext context, NeoResponse target) {
    return requested(context) && target != null && target.getBody() != null && target.getHttpStatus() >= 200
        && target.getHttpStatus() < 300 && CustomFieldTargets.isHeaderRequest(context)
        && context.getSfEntity() != null && CustomFieldsFlag.isEnabled();
  }

  /** The record rows of a response: {@code response.data} as an array, or as one object (a write echo). */
  private static List<JSONObject> rows(JSONObject response) {
    if (response == null) {
      return null;
    }
    Object data = response.opt(FIELD_DATA);
    List<JSONObject> rows = new ArrayList<>();
    if (data instanceof JSONArray) {
      JSONArray array = (JSONArray) data;
      for (int i = 0; i < array.length(); i++) {
        JSONObject row = array.optJSONObject(i);
        if (row != null) {
          rows.add(row);
        }
      }
      return rows;
    }
    if (data instanceof JSONObject) {
      rows.add((JSONObject) data);
      return rows;
    }
    return null;
  }

  /** Every readable definition of the window, active or not, of a supported type, in display order. */
  static List<ETGOAttrDef> allDefinitions(SFSpec spec, List<String> clients, List<String> orgs) {
    if (spec == null || clients.isEmpty() || orgs.isEmpty()) {
      return List.of();
    }
    Query<ETGOAttrDef> query = OBDal.getInstance().getSession().createQuery(
        "select d from ETGO_AttrDef d where d." + ETGOAttrDef.PROPERTY_SPEC + ".id = :spec"
            + " and d.client.id in (:clients) and d.organization.id in (:orgs)"
            + " order by d.sequenceNumber, d.name, d.id",
        ETGOAttrDef.class);
    query.setParameter("spec", spec.getId());
    query.setParameterList(PARAM_CLIENTS, clients);
    query.setParameterList(PARAM_ORGS, orgs);
    query.setHibernateFlushMode(FlushMode.MANUAL);
    return query.list().stream()
        .filter(definition -> ConfigurableAttributeRules.isSupportedType(definition.getDataType()))
        .collect(Collectors.toList());
  }

  private static JSONArray definitionsJson(List<ETGOAttrDef> definitions) throws JSONException {
    JSONArray json = AttributeGridPayload.definitions(definitions);
    for (int i = 0; i < json.length(); i++) {
      json.getJSONObject(i).put("active", Boolean.TRUE.equals(definitions.get(i).isActive()));
    }
    return json;
  }

  /**
   * The active value rows of the records for the given definitions, owned by their definition's client, by record
   * id and then definition id. The query is MANUAL-flush; a write that wants its own values seen flushes first.
   */
  private static Map<String, Map<String, BaseOBObject>> activeValues(List<String> recordIds,
      List<String> definitionIds, List<String> clients, List<String> orgs) {
    Map<String, Map<String, BaseOBObject>> result = new HashMap<>();
    if (recordIds.isEmpty() || definitionIds.isEmpty() || clients.isEmpty() || orgs.isEmpty()) {
      return result;
    }
    Query<BaseOBObject> query = OBDal.getInstance().getSession().createQuery(
        "select v from ETGO_Attr_Record_Value v where v.active = true"
            + " and v.recordId in (:records) and v.attributeDefinition.id in (:definitions)"
            + " and v.client.id = v.attributeDefinition.client.id"
            + " and v.client.id in (:clients) and v.organization.id in (:orgs)",
        BaseOBObject.class);
    query.setParameterList("records", recordIds);
    query.setParameterList("definitions", definitionIds);
    query.setParameterList(PARAM_CLIENTS, clients);
    query.setParameterList(PARAM_ORGS, orgs);
    query.setHibernateFlushMode(FlushMode.MANUAL);
    for (BaseOBObject value : query.list()) {
      String recordId = String.valueOf(value.get("recordId"));
      String definitionId = ((ETGOAttrDef) value.get("attributeDefinition")).getId();
      result.computeIfAbsent(recordId, ignored -> new HashMap<>()).put(definitionId, value);
    }
    return result;
  }

  /** The populated value column: a number as is, a date as its calendar day, else the text (or option key). */
  private static Object storedValue(BaseOBObject value) {
    Object numberValue = value.get("numberValue");
    if (numberValue != null) {
      return numberValue;
    }
    Object dateValue = value.get("dateValue");
    if (dateValue != null) {
      return AttributeGridPayload.calendarDate((Date) dateValue);
    }
    return value.get("textValue");
  }
}
