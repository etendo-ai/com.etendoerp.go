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
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.datamodel.Table;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import com.etendoerp.go.schemaforge.data.SFEntity;
import com.etendoerp.go.schemaforge.util.NeoAccessHelper;
import com.etendoerp.go.attributes.AttributeTargetResolver;
import com.etendoerp.go.attributes.AttributeDefinitionValueCount;
import com.etendoerp.go.attributes.AttributeListRequest;
import com.etendoerp.go.attributes.AttributeRecordValues;
import com.etendoerp.go.attributes.CustomFieldTargets;
import com.etendoerp.go.attributes.CustomFieldsAdminGate;
import com.etendoerp.go.attributes.CustomFieldsFlag;
import com.etendoerp.go.schemaforge.data.ETGOAttrDef;
import com.etendoerp.go.schemaforge.data.SFSpec;
import org.openbravo.base.model.Entity;

import com.etendoerp.go.schemaforge.NeoContext;
import com.etendoerp.go.schemaforge.NeoEndpointType;
import com.etendoerp.go.schemaforge.NeoExtension;
import com.etendoerp.go.schemaforge.NeoErrorResponses;
import com.etendoerp.go.schemaforge.NeoMessageText;
import com.etendoerp.go.schemaforge.NeoHandler;
import com.etendoerp.go.schemaforge.NeoResponse;

/**
 * Lets the client learn at runtime which custom fields apply to a window (ETP-5977, ETP-6587): a definition belongs
 * to the window (NEO spec) it was created in, and applies to every record of that window ({@code ?attrSpec=}).
 * {@code ?attributeTargets=true} lists the windows that accept custom fields ({@link CustomFieldTargets}), one row
 * per window, so a table shared by several windows ({@code C_Order}) appears once per window.
 */
@NeoExtension(spec = "attribute-definition", entity = "attributeDefinition")
public class AttributeDefinitionReadHandler implements NeoHandler {

  static final String SPEC_PARAM = "attrSpec";
  static final String TARGETS_PARAM = "attributeTargets";
  /** Retired by {@link #SPEC_PARAM} (a field belongs to a window, not a table); refused, never ignored. */
  static final String RETIRED_TABLE_PARAM = "attrTable";
  static final String MSG_RETIRED_PARAMETER = "ETGO_CustomFieldsRetiredParameter";
  /** API name of the definition's window ({@code ETGO_SF_Spec_ID}). */
  static final String SPEC_FIELD = "spec";

  /**
   * Gate of the {@code custom-fields} flag for {@code attributeDefinition}: every surface and channel
   * of the entity, including {@code ?attributeTargets=true}, answers 403 {@code feature_disabled}
   * while it is off. With the flag on, a write by a role that is not an administrator answers 403
   * {@code access_denied} ({@link CustomFieldsAdminGate}, ETP-6858), and a write naming a window that does not
   * accept custom fields is
   * refused with 422 {@code custom_fields_window_not_allowed} (the definition event handler enforces
   * the same rule as a backstop for every write path), and {@code ?attrSpec=} naming such a window
   * with 400. A list read with {@code ?attrRecord=<id>} (and {@code attrSpec}) answers the custom fields of that one
   * record instead of the definition list ({@link AttributeRecordValues#read}, ETP-6588).
   */
  @Override
  public NeoResponse handle(NeoContext context) {
    NeoResponse disabled = CustomFieldsFlag.refusalIfDisabled();
    if (disabled != null) {
      return disabled;
    }
    NeoResponse notAdmin = CustomFieldsAdminGate.refusalUnlessAdminWrite(context);
    if (notAdmin != null) {
      return notAdmin;
    }
    if (context == null) {
      return null;
    }
    if (context.getQueryParams() != null && context.getQueryParams().containsKey(RETIRED_TABLE_PARAM)) {
      return NeoErrorResponses.toResponse(400, AttributeListRequest.CODE_ORPHAN_PARAMETER,
          NeoMessageText.text(MSG_RETIRED_PARAMETER), List.of(MSG_RETIRED_PARAMETER));
    }
    String attrSpec = context.getQueryParams() == null ? null : context.getQueryParams().get(SPEC_PARAM);
    if (StringUtils.isNotBlank(attrSpec) && !CustomFieldTargets.isAllowed(attrSpec)) {
      return CustomFieldTargets.windowNotAllowed(400);
    }
    if ("GET".equals(context.getHttpMethod()) && !context.isReadById()
        && AttributeRecordValues.isRecordRead(context.getQueryParams())) {
      return AttributeRecordValues.read(context.getQueryParams());
    }
    if (context.getRequestBody() == null || "GET".equals(context.getHttpMethod())
        || !context.getRequestBody().has(SPEC_FIELD)) {
      return null;
    }
    String specId = specIdOf(context.getRequestBody().opt(SPEC_FIELD));
    SFSpec spec = StringUtils.isBlank(specId) ? null : OBDal.getInstance().get(SFSpec.class, specId);
    return CustomFieldTargets.isAllowed(spec) ? null : CustomFieldTargets.windowNotAllowed(CustomFieldTargets.HTTP_UNPROCESSABLE);
  }

  /** The spec id a write body carries: a reference object's {@code id}, a plain id, or {@code null}. */
  private static String specIdOf(Object value) {
    if (value instanceof JSONObject) {
      return ((JSONObject) value).optString("id", null);
    }
    return value == null || JSONObject.NULL.equals(value) ? null : String.valueOf(value);
  }

  /**
   * Replaces a {@code ?attributeTargets=true} read with the windows that accept custom fields, and adds
   * {@code valueCount} to every row of any other definition read, list or by id
   * ({@link AttributeDefinitionValueCount}, ETP-6588). A record read ({@code ?attrRecord=}) is left as it is.
   */
  @Override
  public NeoResponse afterHandle(NeoContext context) {
    if (context == null || context.getEndpointType() != NeoEndpointType.CRUD
        || !"GET".equals(context.getHttpMethod())
        || AttributeRecordValues.isRecordRead(context.getQueryParams())) {
      return null;
    }
    if (context.isReadById() || context.getQueryParams() == null
        || !"true".equalsIgnoreCase(context.getQueryParams().get(TARGETS_PARAM))) {
      return AttributeDefinitionValueCount.attach(context.getPreviousResult());
    }
    try {
      JSONArray rows = new JSONArray();
      for (String specName : CustomFieldTargets.allowedSpecs()) {
        JSONObject row = targetRow(specName);
        if (row != null) {
          rows.put(row);
        }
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
   * The {@code ?attributeTargets=true} row of an allowed window.
   *
   * @param specName the allowed spec name
   * @return the row, or {@code null} when the window has no active header, the session cannot read it, or its table
   *     does not map to a tenant-owned DAL entity
   * @throws JSONException when the row cannot be built
   */
  private static JSONObject targetRow(String specName) throws JSONException {
    SFSpec spec = CustomFieldTargets.spec(specName);
    SFEntity header = CustomFieldTargets.header(spec);
    if (header == null || spec.getADWindow() == null
        || !NeoAccessHelper.hasWindowAccess(spec.getADWindow().getId(), "GET")) {
      return null;
    }
    Table table = header.getADTab().getTable();
    Entity dalEntity = tenantOwnedEntityOrNull(table);
    if (dalEntity == null) {
      return null;
    }
    String tableName = StringUtils.firstNonBlank(table.getDBTableName(), dalEntity.getTableName(),
        dalEntity.getName(), table.getId());
    JSONObject row = new JSONObject();
    row.put("spec", specName);
    row.put("specId", spec.getId());
    row.put("entity", header.getName());
    row.put("tableId", table.getId());
    row.put("tableName", tableName);
    row.put("label", StringUtils.firstNonBlank(spec.getADWindow().getIdentifier(), specName));
    row.put("url", "/sws/neo/" + specName + "/" + header.getName());
    row.put("identifier", com.etendoerp.go.schemaforge.selector.meta.SelectorDescriptorResolver
        .findIdentifierProperty(dalEntity));
    return row;
  }

  /** The table's DAL entity when it has tenant ownership ({@link AttributeTargetResolver#entity}), else {@code null}. */
  private static Entity tenantOwnedEntityOrNull(Table table) {
    try {
      return AttributeTargetResolver.entity(table);
    } catch (RuntimeException unsupported) {
      return null;
    }
  }

  /**
   * Restricts the definition list to the definitions of the window, active and inactive (the settings page
   * reactivates them; the grid and the filter keep only active ones), {@code ?attrSpec=<spec name>}. While the
   * {@code custom-fields} flag is off it matches no row ({@link CustomFieldsFlag#readPredicatesIfDisabled}),
   * which closes the {@code ?_distinct=} fetch the pre-hook does not reach.
   *
   * <p>The spec id is spliced as a literal: {@link NeoHandler#readPredicates} has no bind-parameter
   * mechanism (each predicate is HQL text ANDed verbatim into core's where clause). It is safe because the
   * request value must name an allowed window and is then replaced by the id of the {@link SFSpec} the DAL
   * actually loaded.</p>
   */
  @Override
  public List<String> readPredicates(NeoContext context) {
    List<String> disabled = CustomFieldsFlag.readPredicatesIfDisabled();
    if (!disabled.isEmpty()) {
      return disabled;
    }
    String specName = context.getQueryParams() == null ? null : context.getQueryParams().get(SPEC_PARAM);
    if (StringUtils.isBlank(specName)) {
      return List.of();
    }
    SFSpec spec = CustomFieldTargets.isAllowed(specName) ? CustomFieldTargets.spec(specName) : null;
    if (spec == null) {
      throw new IllegalArgumentException(SPEC_PARAM + " is not a window that accepts custom fields");
    }
    String specIdLiteral = spec.getId().replace("'", "''");
    return List.of("e." + ETGOAttrDef.PROPERTY_SPEC + ".id = '" + specIdLiteral + "'");
  }
}
