/*
 *************************************************************************
 * The contents of this file are subject to the Etendo License
 * (the "License"), you may not use this file except in compliance with
 * the License.
 * You may obtain a copy of the License at
 * https://github.com/etendosoftware/etendo_core/blob/main/legal/Etendo_license.txt
 * Software distributed under the License is distributed on an
 * "AS IS" basis, WITHOUT WARRANTY OF ANY KIND, either express or
 * implied. See the License for the specific language governing rights
 * and limitations under the License.
 * All portions are Copyright © 2021–2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 *************************************************************************
 */
package com.etendoerp.go.schemaforge;

import org.apache.commons.lang3.StringUtils;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

/**
 * The organization a record being created will be saved in, for a pre-hook that needs it before
 * the write (a uniqueness rule per organization). A caller-sent {@code organization} is never it:
 * {@link NeoServerOwnedFields} strips it from every write after the pre-hook.
 */
public final class NeoTargetOrganization {

  private NeoTargetOrganization() {
  }

  /**
   * Resolves the organization a create will default, by running the same
   * {@link NeoMandatoryDefaultsService} pass every channel uses (REST single, batch, MCP) on a
   * scratch copy of the body, server-owned fields stripped, without the callout cascade. The body
   * is not modified.
   *
   * @param body    the record fields of the create
   * @param context the request; may be {@code null}
   * @return the organization id, or {@code null} when it cannot be resolved
   * @throws JSONException if the body cannot be copied or read
   */
  public static String ofCreate(JSONObject body, NeoContext context) throws JSONException {
    if (context == null || context.getAdTab() == null) {
      return null;
    }
    JSONObject scratch = new JSONObject(body.toString());
    NeoServerOwnedFields.stripServerOwned(scratch, null);
    NeoMandatoryDefaultsService.injectMandatoryDefaults(scratch, context.getAdTab(), context, null,
        false);
    return idOf(scratch, NeoServerOwnedFields.PROP_ORGANIZATION);
  }

  private static String idOf(JSONObject body, String key) throws JSONException {
    if (!body.has(key) || body.isNull(key)) {
      return null;
    }
    Object value = body.get(key);
    String id = value instanceof JSONObject ? ((JSONObject) value).optString("id", null)
        : String.valueOf(value);
    return StringUtils.trimToNull(id);
  }
}
