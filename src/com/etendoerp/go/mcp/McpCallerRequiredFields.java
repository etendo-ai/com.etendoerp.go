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

package com.etendoerp.go.mcp;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.base.model.Entity;
import org.openbravo.base.model.Property;
import org.openbravo.model.ad.datamodel.Column;
import org.openbravo.model.ad.ui.Tab;

import com.etendoerp.go.schemaforge.data.SFEntity;
import com.etendoerp.go.schemaforge.util.NeoLanguage;

/**
 * The fields AD leaves optional that {@code MCP_CONFIG.fields.userRequired:true} states the caller
 * must send ({@link McpFieldView#isCallerRequired}), enforced on the MCP writes (ETP-6988). It covers
 * a rule AD cannot express, such as a database check on a nullable column, which would otherwise
 * fail without naming the field. AD-mandatory columns are {@link McpWriteRequestSupport}'s.
 */
final class McpCallerRequiredFields {

  private static final Logger LOG = LogManager.getLogger(McpCallerRequiredFields.class);

  private McpCallerRequiredFields() {
  }

  /**
   * Appends the caller-required fields that have no value in the body.
   *
   * @param target       receives one item per field, shaped like the AD-mandatory ones
   * @param onlySentKeys {@code true} on an update: a field the caller did not send keeps its value
   */
  static void addGaps(JSONArray target, JSONObject body, Tab adTab, Entity dalEntity,
      Set<String> selectorRefs, SFEntity sfEntity, boolean onlySentKeys) {
    if (sfEntity == null) {
      return;
    }
    Map<String, Column> gaps = optionalFieldsWithoutValue(body, adTab, dalEntity, onlySentKeys);
    if (gaps.isEmpty()) {
      return; // a complete write costs no configuration query
    }
    gaps.keySet().retainAll(McpQuerySupport.propertyNames(sfEntity, adTab,
        McpFieldView::isCallerRequired));
    for (Map.Entry<String, Column> gap : gaps.entrySet()) {
      try {
        target.put(McpToolRouterSupport.buildMissingFieldInfo(gap.getValue(), gap.getKey(),
            selectorRefs));
      } catch (JSONException e) {
        LOG.warn("Error building missing field info for {}: {}", gap.getKey(), e.getMessage());
      }
    }
  }

  private static Map<String, Column> optionalFieldsWithoutValue(JSONObject body, Tab adTab,
      Entity dalEntity, boolean onlySentKeys) {
    Map<String, Column> gaps = new LinkedHashMap<>();
    for (Column col : adTab.getTable().getADColumnList()) {
      boolean optional = Boolean.TRUE.equals(col.isActive())
          && !Boolean.TRUE.equals(col.isMandatory());
      Property prop = optional ? dalEntity.getPropertyByColumnName(col.getDBColumnName(), false)
          : null;
      if (prop != null && (!onlySentKeys || body.has(prop.getName()))
          && McpToolRouterSupport.isMandatoryValueMissing(body, prop.getName())) {
        gaps.put(prop.getName(), col);
      }
    }
    return gaps;
  }

  /**
   * The caller-required fields one {@code etendo_batch} operation omits (ETP-6988). A batch reaches
   * the REST create, whose own check reports the AD-mandatory ones.
   *
   * @return the same 422 {@code etendo_create} answers, or {@code null} when none is missing
   */
  static JSONObject rejectMissing(JSONObject body, Tab adTab, Entity dalEntity,
      Set<String> selectorRefs, SFEntity sfEntity) throws JSONException {
    JSONArray missing = new JSONArray();
    addGaps(missing, body, adTab, dalEntity, selectorRefs, sfEntity, false);
    return missing.length() == 0 ? null : buildMissingFieldsError(missing, adTab);
  }

  /** IMP-5: the 422 of a create that lacks required fields, with their labels localized. */
  static JSONObject buildMissingFieldsError(JSONArray missingFields, Tab adTab)
      throws JSONException {
    McpSchemaResponseHints.localizeLabels(missingFields, adTab, NeoLanguage.currentCode());
    JSONObject error = new JSONObject();
    error.put(McpConstants.KEY_STATUS, McpConstants.STATUS_UNPROCESSABLE);
    error.put(McpConstants.KEY_ERROR, McpConstants.ERROR_VALIDATION);
    error.put(McpConstants.KEY_DETAIL, "Missing required fields that could not be auto-resolved");
    error.put(McpConstants.KEY_MISSING_FIELDS, missingFields);
    error.put(McpConstants.KEY_HINT, "Provide these fields in the request, or use "
        + "etendo_selectors to find valid values for foreignKey fields");
    error.put(McpConstants.KEY_SEE_ALSO, McpConstants.SEE_ALSO_WRITING);
    return error;
  }
}
