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

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

import org.apache.commons.lang3.StringUtils;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.schemaforge.NeoReferenceSelectorValidation;
import com.etendoerp.go.schemaforge.data.SFEntity;

/**
 * The {@code options} an MCP required-field refusal lists when the missing field is one whose
 * selector the entity's customization serves itself. Generic: structure only, it names no entity
 * or field. Called by {@link McpToolRouter} on the create pre-check and the cleared-field check of
 * an update.
 */
final class McpRefusalOptions {

  private McpRefusalOptions() {
  }

  /**
   * Names, on a required-field refusal for ONE field whose selector the entity's customization
   * serves itself, that field ({@code field}) and the first values its selector offers
   * ({@code options}), and says so in the hint (ETP-6284). Both MCP required-field refusals — the
   * create pre-check and the cleared-field check of an update — run before the entity's pre-hook,
   * so a value sent as {@code null} or {@code ""} never reached the customization's own refusal,
   * which carries the same two keys; now the answer does not depend on how the value was left out.
   * The appended hint sentence is in the request language and joined with a sentence break
   * ({@link NeoReferenceSelectorValidation#withOptionsSentence}).
   *
   * <p>Structural: it names no entity or field, applies only to a customized selector
   * ({@link NeoReferenceSelectorValidation#customizedOptions}), and leaves the error untouched in
   * every other case or on any failure.</p>
   *
   * @param error    the refusal, with its {@code missingFields}; mutated in place
   * @param sfEntity the entity written
   * @param body     the write body (DAL property names), read as the selector context
   * @param parentId the parent id of a child create, or {@code null}
   */
  static void attachCustomizedOptions(JSONObject error, SFEntity sfEntity, JSONObject body,
      String parentId) {
    try {
      JSONArray missing = error == null ? null
          : error.optJSONArray(McpConstants.KEY_MISSING_FIELDS);
      JSONObject only = missing != null && missing.length() == 1 ? missing.optJSONObject(0) : null;
      String name = only == null ? null : StringUtils.trimToNull(only.optString("name", null));
      if (name == null) {
        return;
      }
      JSONArray options = NeoReferenceSelectorValidation.customizedOptions(sfEntity, name,
          selectorContext(body, parentId));
      if (options == null || options.length() == 0) {
        return;
      }
      error.put(McpConstants.PARAM_FIELD, name);
      error.put("options", options);
      error.put(McpConstants.KEY_HINT, NeoReferenceSelectorValidation.withOptionsSentence(
          error.optString(McpConstants.KEY_HINT, ""), name));
    } catch (JSONException | RuntimeException e) {
      // a missing diagnostic must never change the refusal itself
    }
  }

  /** The body's scalar values (a reference by its id) plus the parent id, as selector context. */
  private static Map<String, String> selectorContext(JSONObject body, String parentId) {
    Map<String, String> context = new HashMap<>();
    if (body != null) {
      Iterator<?> keys = body.keys();
      while (keys.hasNext()) {
        String key = String.valueOf(keys.next());
        Object value = body.opt(key);
        Object raw = value instanceof JSONObject ? ((JSONObject) value).opt("id") : value;
        if (raw instanceof String || raw instanceof Number || raw instanceof Boolean) {
          context.put(key, String.valueOf(raw));
        }
      }
    }
    if (StringUtils.isNotBlank(parentId)) {
      context.put(McpConstants.PARAM_PARENT_ID, parentId);
    }
    return context;
  }
}
