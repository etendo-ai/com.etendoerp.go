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
 * All portions are Copyright © 2021–2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */

package com.etendoerp.go.schemaforge;

import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_DESCRIPTION;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_INDEX;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_MANUAL;

import org.apache.commons.lang3.StringUtils;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.schemaforge.ocr.OcrDocType;

/** Finds the original extraction by the immutable index of a surviving OCR line. */
final class InvoiceInboxSourceText {
  private InvoiceInboxSourceText() {
  }

  static JSONArray originalLines(String storedExtraction) {
    if (StringUtils.isBlank(storedExtraction)) {
      return null;
    }
    try {
      return new JSONObject(storedExtraction).optJSONArray(OcrDocType.LINES_KEY);
    } catch (JSONException e) {
      // Legacy or invalid extraction has no learnable original text.
      return null;
    }
  }

  static String forLine(JSONArray extraction, JSONObject line, int maxLength) {
    if (extraction == null || line == null || line.optBoolean(K_MANUAL, false)) {
      return null;
    }
    int index = line.optInt(K_INDEX, -1);
    JSONObject original = index < 0 ? null : extraction.optJSONObject(index);
    Object raw = original == null ? null : original.opt(K_DESCRIPTION);
    if (!(raw instanceof String)) {
      return null;
    }
    String value = ((String) raw).trim();
    return StringUtils.isBlank(value) || value.codePointCount(0, value.length()) > maxLength
        ? null : value;
  }
}
