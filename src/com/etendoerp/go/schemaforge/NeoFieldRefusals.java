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

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

/**
 * The keyed refusal of one field of a write: everything under {@code error} ({@code status},
 * {@code code}, {@code message}, {@code fields}), with {@code messageKeys}/{@code messageParams}
 * for the SPA and the MCP, and a {@code hint} an agent can act on.
 */
public final class NeoFieldRefusals {

  private static final String KEY_ERROR = "error";
  private static final String KEY_MESSAGE = "message";
  private static final String KEY_STATUS = "status";
  private static final String KEY_CODE = "code";
  private static final String KEY_FIELDS = "fields";
  private static final String KEY_HINT = "hint";
  private static final String KEY_MESSAGE_PARAMS = "messageParams";

  private NeoFieldRefusals() {
  }

  /**
   * Builds the refusal.
   *
   * @param status     the HTTP status
   * @param field      the property of the refused field
   * @param code       the machine-readable code
   * @param messageKey the stable identity of the message
   * @param message    the message text
   * @param params     the values behind the message
   * @param hint       what an agent can do about it, or {@code null}
   * @return the error response
   * @throws JSONException if the body cannot be built
   */
  public static NeoResponse of(int status, String field, String code, String messageKey,
      String message, JSONObject params, String hint) throws JSONException {
    JSONObject error = new JSONObject()
        .put(KEY_STATUS, status)
        .put(KEY_CODE, code)
        .put(KEY_MESSAGE, message)
        .put(KEY_FIELDS, new JSONArray().put(field))
        .put(NeoProcessService.MESSAGE_KEYS, new JSONArray().put(messageKey))
        .put(KEY_MESSAGE_PARAMS, params);
    if (hint != null) {
      error.put(KEY_HINT, hint);
    }
    return NeoResponse.error(status, new JSONObject().put(KEY_ERROR, error));
  }
}
