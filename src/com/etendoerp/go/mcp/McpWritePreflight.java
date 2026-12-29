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

import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.model.ad.ui.Tab;

import com.etendoerp.go.schemaforge.NeoDeclarativeValidation;
import com.etendoerp.go.schemaforge.NeoResponse;
import com.etendoerp.go.schemaforge.data.SFEntity;
import com.etendoerp.go.schemaforge.util.NeoCrudHelper;

/**
 * The refusals {@code etendo_create} / {@code etendo_update} answer before any body transform or
 * customization: the MCP counterpart of what {@code NeoWritePreflight} checks for REST and batch
 * writes. Generic: it reads only declared metadata, never the identity of an entity.
 */
final class McpWritePreflight {

  private McpWritePreflight() {
  }

  /**
   * The refusal of a create before any transform: its declared field constraints (ETP-4558), then
   * the ownership of its parent (ETP-5785). {@code null} to proceed.
   */
  static JSONObject createRefusal(SFEntity sfEntity, Tab adTab,
      JSONObject fields) throws JSONException {
    JSONObject invalid = declarativeRefusal(sfEntity, adTab, fields);
    if (invalid != null) {
      return invalid;
    }
    JSONObject unownedParent = McpWriteRequestSupport.refuseUnownedReferences(adTab, null,
        fields.optString(McpConstants.PARAM_PARENT_ID, null),
        NeoCrudHelper.snapshotBodyFields(fields));
    return unownedParent == null ? null : McpToolRouter.wrapAsErrorContent(unownedParent);
  }

  /**
   * The refusal of an update once its target guard passed: a record outside the spec's scope,
   * then its declared field constraints (ETP-4558). {@code null} to proceed.
   */
  static JSONObject updateRefusal(String specName, String entityName,
      SFEntity sfEntity, Tab adTab, String recordId, JSONObject fields) throws JSONException {
    JSONObject outOfScope = McpSpecScope.refusalFor(specName, entityName, adTab, recordId);
    if (outOfScope != null) {
      return McpToolRouter.wrapAsErrorContent(outOfScope);
    }
    return declarativeRefusal(sfEntity, adTab, fields);
  }

  /** The MCP answer to a body that breaks a declared field constraint, or {@code null}. */
  private static JSONObject declarativeRefusal(SFEntity sfEntity, Tab adTab, JSONObject fields)
      throws JSONException {
    NeoResponse invalid = NeoDeclarativeValidation.refusalFor(sfEntity, adTab, fields);
    return invalid == null ? null : McpHookExecutor.neoResponseToMcpResult(invalid);
  }
}
