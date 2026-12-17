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
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import javax.servlet.http.HttpServletResponse;

import org.apache.commons.lang3.StringUtils;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.hibernate.query.Query;
import org.openbravo.base.exception.OBException;
import org.openbravo.base.provider.OBProvider;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.common.enterprise.Organization;

import com.etendoerp.go.schemaforge.NeoErrorClassifier;
import com.etendoerp.go.schemaforge.NeoErrorResponses;
import com.etendoerp.go.schemaforge.NeoMessageText;
import com.etendoerp.go.schemaforge.NeoResponse;
import com.etendoerp.go.schemaforge.data.ETGOAttrDef;
import com.etendoerp.go.schemaforge.data.ETGOAttrRecordValue;

/**
 * The custom fields of one record (ETP-6588): the active definitions of the record's window with the record's
 * values, read and written as one unit.
 *
 * <ul>
 *   <li>Read: {@code GET /sws/neo/attribute-definition/attributeDefinition?attrSpec=<window>&attrRecord=<id>}.</li>
 *   <li>Write: {@code POST /sws/neo/attribute-definition/attributeValue} with
 *       {@code {"attrSpec": "<window>", "recordId": "<id>", "values": {"<definitionId>": value | null}}}. Every value
 *       of the body is written in the request's transaction, or none is: a key that is not sent is left alone,
 *       {@code null} deletes the value. Inside {@code /sws/neo/batch} the same body joins the batch's transaction, so
 *       a record and its values are created atomically ({@code "recordId": "$ref:<op>"}).</li>
 * </ul>
 *
 * <p>Both answer the same body: {@code response.data[0]} is the record ({@code id} is the record id, so a batch
 * resolves the operation to it), with {@code spec}, {@code editable}, the window's {@code definitions} (the grid's
 * shape, list options included) and {@code _attributes}, the values keyed by definition id as in a grid row.</p>
 */
public final class AttributeRecordValues {

  /** Query parameter naming the record whose custom fields are read; requires {@link #SPEC_PARAM}. */
  public static final String RECORD_PARAM = "attrRecord";
  /** Query parameter / body key naming the record's window. */
  public static final String SPEC_PARAM = "attrSpec";
  /** Body key of the values of a record write; its presence makes a value create a record write. */
  public static final String VALUES = "values";
  /** Body key of the record id of a record write. */
  static final String RECORD_ID = "recordId";

  /** The {@code error.code} of a malformed record write. */
  static final String CODE_INVALID_REQUEST = "custom_fields_invalid_request";
  /** The message key of a malformed record write. */
  static final String MSG_INVALID_REQUEST = "ETGO_CustomFieldsInvalidRecordRequest";
  /** The {@code error.code} of a key that is not a custom field of the window. */
  static final String CODE_UNKNOWN_FIELD = "custom_field_unknown";

  private static final String VALUE_ENTITY = "ETGO_Attr_Record_Value";
  private static final String CLIENT = "client";
  private static final String KEY_FIELD = "field";
  private static final String KEY_ERROR = "error";

  private AttributeRecordValues() {
  }

  /**
   * Whether a list read asks for the custom fields of one record.
   *
   * @param params the request's query parameters, or {@code null}
   * @return {@code true} when {@value #RECORD_PARAM} is present, whatever its value
   */
  public static boolean isRecordRead(Map<String, String> params) {
    return params != null && params.containsKey(RECORD_PARAM);
  }

  /**
   * Whether a value create is a record write: its body carries {@value #VALUES}.
   *
   * @param body the request body, or {@code null}
   * @return {@code true} when the body has a {@value #VALUES} key
   */
  public static boolean isRecordWrite(JSONObject body) {
    return body != null && body.has(VALUES);
  }

  /**
   * Reads the custom fields of one record.
   *
   * @param params the query parameters, with {@value #SPEC_PARAM} and {@value #RECORD_PARAM}
   * @return 200 with the record body, 400 when a parameter is missing or the window does not accept custom fields,
   *     or the refusals of {@link AttributeRecordTarget#resolve}
   */
  public static NeoResponse read(Map<String, String> params) {
    String specName = params.get(SPEC_PARAM);
    String recordId = params.get(RECORD_PARAM);
    if (StringUtils.isBlank(specName) || StringUtils.isBlank(recordId)) {
      return NeoErrorResponses.toResponse(HttpServletResponse.SC_BAD_REQUEST, AttributeListRequest.CODE_ORPHAN_PARAMETER,
          NeoMessageText.text(AttributeListRequest.MSG_ORPHAN_PARAMETER),
          List.of(AttributeListRequest.MSG_ORPHAN_PARAMETER));
    }
    AttributeRecordTarget target = AttributeRecordTarget.resolve(specName, recordId, "GET",
        HttpServletResponse.SC_BAD_REQUEST);
    return target.refusal() != null ? target.refusal() : NeoResponse.ok(body(target));
  }

  /**
   * Writes the values of one record in the current transaction and answers the record as {@link #read} does. Every
   * value is checked before anything is written; a refusal raised while writing (an event handler's) is thrown, so
   * the caller rolls the whole write back.
   *
   * @param body {@code {"attrSpec", "recordId", "values": {"<definitionId>": value | null}}}
   * @return 200 with the record body, or the refusal: 400 {@value #CODE_INVALID_REQUEST} for a malformed body, the
   *     refusals of {@link AttributeRecordTarget#resolve}, 422 {@code business_rule} for a record out of draft, 422
   *     {@value #CODE_UNKNOWN_FIELD} / {@code business_rule} / {@code invalid_value} naming the definition in
   *     {@code error.field}
   */
  public static NeoResponse write(JSONObject body) {
    JSONObject values = body.optJSONObject(VALUES);
    String specName = body.optString(SPEC_PARAM, null);
    String recordId = body.optString(RECORD_ID, null);
    if (values == null || StringUtils.isBlank(specName) || StringUtils.isBlank(recordId)) {
      return invalidRecordWrite();
    }
    AttributeRecordTarget target = AttributeRecordTarget.resolve(specName, recordId, "PUT", CustomFieldTargets.HTTP_UNPROCESSABLE);
    if (target.refusal() != null) {
      return target.refusal();
    }
    if (!target.editable()) {
      return target.notEditable();
    }
    Map<String, ETGOAttrDef> definitions = windowDefinitions(target);
    Map<ETGOAttrDef, Object> parsed = new LinkedHashMap<>();
    Iterator<?> keys = values.keys();
    while (keys.hasNext()) {
      String key = String.valueOf(keys.next());
      NeoResponse refusal = parseInto(parsed, definitions.get(key), key, values.opt(key));
      if (refusal != null) {
        return refusal;
      }
    }
    NeoResponse incomplete = refusalIfMandatoryLeftEmpty(target, definitions, parsed);
    if (incomplete != null) {
      return incomplete;
    }
    NeoResponse refused = apply(target, parsed);
    return refused != null ? refused : NeoResponse.ok(body(target));
  }

  /**
   * ETP-6693: a record write must leave every active mandatory field of the window with a value: sent in this write,
   * or already stored. A field made mandatory after the record got its values counts too; the record's creation
   * is not gated, only a write of its custom fields.
   *
   * @return 422 {@code business_rule} ({@value ConfigurableAttributeRules#MSG_MANDATORY}) naming the first field left
   *     empty, in display order, in {@code error.field}; or {@code null}
   */
  private static NeoResponse refusalIfMandatoryLeftEmpty(AttributeRecordTarget target,
      Map<String, ETGOAttrDef> definitions, Map<ETGOAttrDef, Object> parsed) {
    Set<String> filled = parsed.entrySet().stream()
        .filter(entry -> entry.getValue() != null)
        .map(entry -> entry.getKey().getId())
        .collect(Collectors.toSet());
    List<ETGOAttrDef> ordered = definitions.values().stream()
        .filter(CustomFieldMandatory::binds)
        .sorted(Comparator.comparing((ETGOAttrDef d) -> d.getSequenceNumber() == null ? Long.MAX_VALUE
            : d.getSequenceNumber().longValue())
            .thenComparing(d -> StringUtils.defaultString(d.getName()))
            .thenComparing(ETGOAttrDef::getId))
        .collect(Collectors.toList());
    if (ordered.isEmpty()) {
      return null;
    }
    List<ETGOAttrDef> missing = CustomFieldMandatory.missing(ordered, target.targetRecord().getId().toString(),
        OBContext.getOBContext().getCurrentClient().getId(), filled);
    if (missing.isEmpty()) {
      return null;
    }
    return mandatoryRefusal(missing.get(0));
  }

  /**
   * 422 {@code business_rule} ({@value ConfigurableAttributeRules#MSG_MANDATORY}) for a mandatory field left empty,
   * naming it in {@code error.field}.
   *
   * @param definition the mandatory definition
   * @return the refusal
   */
  static NeoResponse mandatoryRefusal(ETGOAttrDef definition) {
    NeoResponse response = NeoErrorResponses.toResponse(CustomFieldTargets.HTTP_UNPROCESSABLE,
        NeoErrorClassifier.CODE_BUSINESS_RULE,
        NeoMessageText.text(ConfigurableAttributeRules.MSG_MANDATORY, (Object) definition.getName()),
        List.of(ConfigurableAttributeRules.MSG_MANDATORY));
    withField(response, definition.getId());
    return response;
  }

  /**
   * The refusal of a malformed record write: {@code values} is not an object, {@code attrSpec} or {@code recordId}
   * is missing, or the method is not {@code POST}.
   *
   * @return 400 {@value #CODE_INVALID_REQUEST}
   */
  public static NeoResponse invalidRecordWrite() {
    return NeoErrorResponses.toResponse(HttpServletResponse.SC_BAD_REQUEST, CODE_INVALID_REQUEST,
        NeoMessageText.text(MSG_INVALID_REQUEST), List.of(MSG_INVALID_REQUEST));
  }

  /**
   * Checks one value of the body and, when acceptable, records its typed form ({@code null} to delete).
   *
   * @return the refusal naming {@code key} in {@code error.field}, or {@code null}
   */
  private static NeoResponse parseInto(Map<ETGOAttrDef, Object> parsed, ETGOAttrDef definition, String key,
      Object raw) {
    if (definition == null) {
      return refusal(CustomFieldTargets.HTTP_UNPROCESSABLE, CODE_UNKNOWN_FIELD, ConfigurableAttributeRules.MSG_UNKNOWN_FIELD, key);
    }
    if (!definition.isActive()) {
      return refusal(CustomFieldTargets.HTTP_UNPROCESSABLE, NeoErrorClassifier.CODE_BUSINESS_RULE, ConfigurableAttributeRules.MSG_DEFINITION_INACTIVE,
          key);
    }
    if (raw == null || JSONObject.NULL.equals(raw)) {
      if (CustomFieldMandatory.binds(definition)) {
        // ETP-6693: a mandatory value cannot be cleared; the target's ownership and lock were checked first.
        return mandatoryRefusal(definition);
      }
      parsed.put(definition, null);
      return null;
    }
    Object typed = AttributeValueInput.typed(definition.getDataType(), raw, definition.getName());
    if (typed instanceof AttributeValueInput.Refusal) {
      AttributeValueInput.Refusal refused = (AttributeValueInput.Refusal) typed;
      return refusal(CustomFieldTargets.HTTP_UNPROCESSABLE, refused.code(), refused.messageKey(), key,
          refused.args().toArray());
    }
    parsed.put(definition, typed);
    return null;
  }

  /** The definitions of the target's window the session can read, active or not, by id. */
  private static Map<String, ETGOAttrDef> windowDefinitions(AttributeRecordTarget target) {
    OBContext obContext = OBContext.getOBContext();
    Query<ETGOAttrDef> query = OBDal.getInstance().getSession().createQuery(
        "select d from ETGO_AttrDef d where d." + ETGOAttrDef.PROPERTY_SPEC + ".id = :spec"
            + " and d.client.id = :client and d.organization.id in (:orgs)",
        ETGOAttrDef.class);
    query.setParameter("spec", target.spec().getId());
    query.setParameter(CLIENT, obContext.getCurrentClient().getId());
    query.setParameterList("orgs", Arrays.asList(obContext.getReadableOrganizations()));
    Map<String, ETGOAttrDef> result = new HashMap<>();
    for (ETGOAttrDef definition : query.list()) {
      result.put(definition.getId(), definition);
    }
    return result;
  }

  /**
   * Writes the parsed values: deletes the ones set to {@code null}, updates the existing, creates the rest. Each one
   * is flushed on its own, so a refusal of the value event handler names its key; the refusal rolls the request back
   * (a batch rolls itself back on the error answer).
   *
   * @return the refusal of the first value the event handler refused, or {@code null} when every value was written
   */
  private static NeoResponse apply(AttributeRecordTarget target, Map<ETGOAttrDef, Object> parsed) {
    String recordId = target.targetRecord().getId().toString();
    Map<String, ETGOAttrRecordValue> existing = parsed.isEmpty() ? Map.of()
        : existingValues(recordId, parsed.keySet().stream().map(ETGOAttrDef::getId).collect(Collectors.toList()));
    for (Map.Entry<ETGOAttrDef, Object> entry : parsed.entrySet()) {
      ETGOAttrDef definition = entry.getKey();
      try {
        writeOne(target, definition, entry.getValue(), existing.get(definition.getId()), recordId);
      } catch (RuntimeException e) {
        NeoResponse refused = NeoErrorResponses.fromException(e, "POST", "Custom fields record write", null);
        withField(refused, definition.getId());
        return refused;
      }
    }
    return null;
  }

  /** Deletes ({@code typed == null}), updates or creates one value, and flushes it. */
  private static void writeOne(AttributeRecordTarget target, ETGOAttrDef definition, Object typed,
      ETGOAttrRecordValue existing, String recordId) {
    OBDal dal = OBDal.getInstance();
    if (typed == null) {
      if (existing != null) {
        dal.remove(existing);
        dal.flush();
      }
      return;
    }
    ETGOAttrRecordValue value = existing != null ? existing : newValue(target, definition, recordId);
    setTyped(value, typed);
    dal.save(value);
    dal.flush();
  }

  private static Map<String, ETGOAttrRecordValue> existingValues(String recordId, List<String> definitionIds) {
    Query<ETGOAttrRecordValue> query = OBDal.getInstance().getSession().createQuery(
        "select v from " + VALUE_ENTITY + " v where v.recordId = :record and v.attributeDefinition.id in (:definitions)"
            + " and v.client.id = :client",
        ETGOAttrRecordValue.class);
    query.setParameter("record", recordId);
    query.setParameterList("definitions", definitionIds);
    query.setParameter(CLIENT, OBContext.getOBContext().getCurrentClient().getId());
    Map<String, ETGOAttrRecordValue> result = new HashMap<>();
    for (ETGOAttrRecordValue value : query.list()) {
      result.put(value.getAttributeDefinition().getId(), value);
    }
    return result;
  }

  /**
   * A new value row of the record, owned by the record's client and organization, so whoever can read the record
   * reads its values.
   */
  private static ETGOAttrRecordValue newValue(AttributeRecordTarget target, ETGOAttrDef definition, String recordId) {
    ETGOAttrRecordValue value = OBProvider.getInstance().get(ETGOAttrRecordValue.class);
    value.setClient((Client) target.targetRecord().get(CLIENT));
    value.setOrganization((Organization) target.targetRecord().get("organization"));
    value.setAttributeDefinition(definition);
    value.setRecordId(recordId);
    return value;
  }

  /** Sets the one typed column of the value and clears the others; reactivates a row that was deactivated. */
  private static void setTyped(ETGOAttrRecordValue value, Object typed) {
    value.setTextValue(typed instanceof String ? (String) typed : null);
    value.setNumberValue(typed instanceof BigDecimal ? (BigDecimal) typed : null);
    value.setDateValue(typed instanceof LocalDate
        ? Date.from(((LocalDate) typed).atStartOfDay(ZoneId.systemDefault()).toInstant())
        : null);
    value.setActive(true);
  }

  /** The record body shared by {@link #read} and {@link #write}. */
  private static JSONObject body(AttributeRecordTarget target) {
    try {
      OBContext obContext = OBContext.getOBContext();
      List<String> clients = List.of(obContext.getCurrentClient().getId());
      List<String> orgs = Arrays.asList(obContext.getReadableOrganizations());
      List<ETGOAttrDef> definitions = AttributeGridPayload.definitions(target.spec(), clients, orgs);
      List<String> definitionIds = definitions.stream().map(ETGOAttrDef::getId).collect(Collectors.toList());
      JSONArray definitionsJson = AttributeGridPayload.definitions(definitions);
      AttributeGridPayload.attachEnumOptions(definitionsJson,
          AttributeGridPayload.enumOptions(definitionIds, clients, orgs));

      String recordId = target.targetRecord().getId().toString();
      JSONObject row = new JSONObject();
      row.put("id", recordId);
      row.put("spec", target.spec().getName());
      row.put("tableId", target.table().getId());
      row.put("editable", target.editable());
      row.put("definitions", definitionsJson);
      row.put("_attributes", new JSONObject());
      if (!definitionIds.isEmpty()) {
        for (ETGOAttrRecordValue value : existingValues(recordId, definitionIds).values()) {
          if (Boolean.TRUE.equals(value.isActive())) {
            AttributeGridPayload.putAttributeValue(row, value);
          }
        }
      }
      JSONObject response = new JSONObject();
      response.put("status", 0);
      response.put("data", new JSONArray().put(row));
      JSONObject wrapper = new JSONObject();
      wrapper.put("response", response);
      return wrapper;
    } catch (JSONException e) {
      throw new OBException("Could not build the custom fields of the record", e);
    }
  }

  /** A keyed refusal that names the offending key of {@code values} in {@code error.field}. */
  private static NeoResponse refusal(int status, String code, String messageKey, String field, Object... args) {
    NeoResponse response = NeoErrorResponses.toResponse(status, code, NeoMessageText.text(messageKey, args),
        List.of(messageKey));
    withField(response, field);
    return response;
  }

  /** Names the offending key of {@code values} in the refusal's {@code error.field}. */
  private static void withField(NeoResponse response, String field) {
    JSONObject error = response.getBody() == null ? null : response.getBody().optJSONObject(KEY_ERROR);
    if (error != null) {
      try {
        error.put(KEY_FIELD, field);
      } catch (JSONException e) {
        // The refusal without the field is still a valid answer.
      }
    }
  }
}
