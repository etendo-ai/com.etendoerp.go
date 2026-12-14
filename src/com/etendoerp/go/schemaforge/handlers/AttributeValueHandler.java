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

import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.attributes.AttributeRecordValues;
import com.etendoerp.go.attributes.ConfigurableAttributeRules;
import com.etendoerp.go.attributes.CustomFieldTargets;
import com.etendoerp.go.attributes.CustomFieldValueClearing;
import com.etendoerp.go.attributes.CustomFieldsFlag;
import com.etendoerp.go.schemaforge.NeoContext;
import com.etendoerp.go.schemaforge.NeoErrorClassifier;
import com.etendoerp.go.schemaforge.NeoErrorResponses;
import com.etendoerp.go.schemaforge.NeoExtension;
import com.etendoerp.go.schemaforge.NeoHandler;
import com.etendoerp.go.schemaforge.NeoMessageText;
import com.etendoerp.go.schemaforge.NeoResponse;

/**
 * ETP-6587 — keeps the {@code attributeValue} entity of the {@code attribute-definition} spec
 * (the typed values of a record, {@code ETGO_ATTR_RECORD_VALUE}) behind the {@code custom-fields} flag.
 *
 * <p>Bound with {@link NeoExtension}, which {@code NeoExtensionDispatcher} resolves for every
 * surface on every channel (REST single and batch, MCP), so the pre-hook refusal covers reads,
 * creates, updates and deletes alike. {@link CustomFieldsFlag} stays the one evaluator of the
 * key. With the flag on it answers {@code null} and the default handling runs unchanged.</p>
 */
@NeoExtension(spec = "attribute-definition", entity = "attributeValue")
public class AttributeValueHandler implements NeoHandler {

  /**
   * Off: 403 {@code feature_disabled}. On: a create or update naming a record outside the definition's window
   * answers 422 {@code custom_field_record_outside_window} ({@link CustomFieldTargets#refusalIfRecordOutsideWindow}),
   * and a {@code numberValue} that is not a number or a {@code dateValue} that is not a real {@code yyyy-MM-dd}
   * answers 422 {@code invalid_value} ({@link ConfigurableAttributeRules#checkValueInput}). A {@code POST} whose body
   * carries {@code values} is a record write (ETP-6588): every value of one record in one transaction, answered by
   * {@link AttributeRecordValues#write}; the same body on another method answers 400. ETP-6693: a {@code DELETE}, or
   * an update setting {@code active} to false, of the value of an active mandatory field answers 422
   * {@code business_rule} naming the definition in {@code error.field} ({@link CustomFieldValueClearing}).
   */
  @Override
  public NeoResponse handle(NeoContext context) {
    NeoResponse disabled = CustomFieldsFlag.refusalIfDisabled();
    if (disabled != null || context == null) {
      return disabled;
    }
    if ("DELETE".equals(context.getHttpMethod())) {
      return CustomFieldValueClearing.refusal(context.getRecordId());
    }
    if (context.getRequestBody() == null || "GET".equals(context.getHttpMethod())) {
      return null;
    }
    JSONObject body = context.getRequestBody();
    if (CustomFieldValueClearing.deactivates(body)) {
      NeoResponse clearing = CustomFieldValueClearing.refusal(context.getRecordId());
      if (clearing != null) {
        return clearing;
      }
    }
    if (AttributeRecordValues.isRecordWrite(body)) {
      return "POST".equals(context.getHttpMethod()) ? AttributeRecordValues.write(body)
          : AttributeRecordValues.invalidRecordWrite();
    }
    // Before core converts the text: its lenient date parse would store an impossible date rolled over.
    String invalid = ConfigurableAttributeRules.checkValueInput(present(body, "numberValue"),
        present(body, "dateValue"));
    if (invalid != null) {
      return NeoErrorResponses.toResponse(CustomFieldTargets.HTTP_UNPROCESSABLE, NeoErrorClassifier.CODE_INVALID_VALUE, NeoMessageText.text(invalid),
          List.of(invalid));
    }
    return CustomFieldTargets.refusalIfRecordOutsideWindow(idOf(body.opt("attributeDefinition")),
        idOf(body.opt("recordId")));
  }

  private static Object present(JSONObject body, String key) {
    Object value = body.opt(key);
    return JSONObject.NULL.equals(value) ? null : value;
  }

  private static String idOf(Object value) {
    if (value instanceof JSONObject) {
      return ((JSONObject) value).optString("id", null);
    }
    return value == null || JSONObject.NULL.equals(value) ? null : String.valueOf(value);
  }

  /**
   * Off, matches no row: closes the {@code ?_distinct=} value fetch, which never runs
   * {@link #handle}.
   */
  @Override
  public List<String> readPredicates(NeoContext context) {
    return CustomFieldsFlag.readPredicatesIfDisabled();
  }
}
