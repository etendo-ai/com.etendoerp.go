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
import java.util.List;

import com.etendoerp.go.schemaforge.NeoErrorClassifier;

/**
 * Converts the JSON value of a record write (ETP-6588) to the typed value its definition stores: text ({@code T}) and
 * list ({@code L}, the option key) to a {@code String}, number ({@code N}) to a {@code BigDecimal}, date ({@code D})
 * to a {@code LocalDate}. The input rules are those of the single-value endpoint ({@link ConfigurableAttributeRules});
 * a list key is checked against the active options by {@code AttributeValueEventHandler} when the row is written.
 */
final class AttributeValueInput {

  /**
   * A refused input: the {@code error.code}, the message key to answer it with and the values of its placeholders.
   *
   * @param code       {@code invalid_value} for a malformed number or date or a text too long, {@code business_rule}
   *                   otherwise
   * @param messageKey the {@code neo_hints} key
   * @param args       the placeholder values of the message, in order; empty when it has none
   */
  record Refusal(String code, String messageKey, List<Object> args) {

    Refusal(String code, String messageKey) {
      this(code, messageKey, List.of());
    }
  }

  private AttributeValueInput() {
  }

  /**
   * The typed value of a non-null JSON value.
   *
   * @param dataType  the definition's data type code
   * @param raw       the JSON value, never {@code null} nor {@code JSONObject.NULL}
   * @param fieldName the field name a refusal that names the field shows (a text too long)
   * @return a {@code String}, {@code BigDecimal} or {@code LocalDate}, or a {@link Refusal}
   */
  static Object typed(String dataType, Object raw, String fieldName) {
    if (ConfigurableAttributeRules.TYPE_NUMBER.equals(dataType)) {
      return number(raw);
    }
    if (ConfigurableAttributeRules.TYPE_DATE.equals(dataType)) {
      return date(raw);
    }
    if (ConfigurableAttributeRules.TYPE_TEXT.equals(dataType) || ConfigurableAttributeRules.TYPE_ENUM.equals(dataType)) {
      return text(raw, fieldName);
    }
    return new Refusal(NeoErrorClassifier.CODE_BUSINESS_RULE, ConfigurableAttributeRules.MSG_UNSUPPORTED_TYPE);
  }

  private static Object number(Object raw) {
    if (ConfigurableAttributeRules.checkValueInput(raw, null) != null) {
      return new Refusal(NeoErrorClassifier.CODE_INVALID_VALUE, ConfigurableAttributeRules.MSG_INVALID_NUMBER);
    }
    return raw instanceof BigDecimal ? raw : new BigDecimal(String.valueOf(raw).trim());
  }

  private static Object date(Object raw) {
    if (ConfigurableAttributeRules.checkValueInput(null, raw) != null) {
      return new Refusal(NeoErrorClassifier.CODE_INVALID_VALUE, ConfigurableAttributeRules.MSG_INVALID_DATE);
    }
    return LocalDate.parse(((String) raw).substring(0, 10));
  }

  private static Object text(Object raw, String fieldName) {
    if (!(raw instanceof String)) {
      return new Refusal(NeoErrorClassifier.CODE_BUSINESS_RULE, ConfigurableAttributeRules.MSG_VALUE_TYPE_MISMATCH);
    }
    if (((String) raw).isBlank()) {
      return new Refusal(NeoErrorClassifier.CODE_BUSINESS_RULE, ConfigurableAttributeRules.MSG_VALUE_EMPTY);
    }
    // ETP-6747: before the DAL, whose own length check answers a raw 500 that echoes the value.
    int maxLength = ConfigurableAttributeRules.textValueMaxLength();
    String tooLong = ConfigurableAttributeRules.checkTextLength(raw, maxLength);
    if (tooLong != null) {
      return new Refusal(NeoErrorClassifier.CODE_INVALID_VALUE, tooLong, List.of(String.valueOf(fieldName), maxLength));
    }
    return raw;
  }
}
