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

import java.math.BigDecimal;
import java.util.Iterator;
import java.util.Locale;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;

/**
 * The {@code when} of a step of {@code etendo_batch} (ETP-6567): an in-memory test of a value an
 * earlier step returned (or an item of a {@code forEach}, or a parameter) against a condition.
 *
 * <p>There is no second expression language: a condition is one of the shapes of an
 * {@code etendo_list} filter value, and the operator names are those of
 * {@link McpBusinessFilters#operatorKeys()}: an exact value, {@code gt/gte/lt/lte},
 * {@code between}, {@code contains} (case-insensitive) and {@code in}. Several operators in one
 * condition are ANDed. Numbers compare numerically; dates ({@code YYYY-MM-DD}) and any other text
 * compare lexically, which orders ISO dates correctly.</p>
 */
final class McpStepConditions {

  private McpStepConditions() {
  }

  /**
   * Checks the shape of a condition without a value, so a wrong operator is refused before the
   * first step runs.
   *
   * @param condition an exact value or an object of operators
   * @throws IllegalArgumentException naming the problem and the valid operators
   */
  static void validate(Object condition) {
    if (!isOperatorObject(condition)) {
      return;
    }
    JSONObject object = (JSONObject) condition;
    Iterator<?> keys = object.keys();
    while (keys.hasNext()) {
      String key = String.valueOf(keys.next());
      if (!McpBusinessFilters.operatorKeys().contains(key)) {
        throw new IllegalArgumentException("Unknown operator '" + key + "'. Valid operators: "
            + McpBusinessFilters.operatorKeys() + ".");
      }
      Object operand = object.opt(key);
      if (McpBusinessFilters.OP_BETWEEN.equals(key) && !(operand instanceof JSONArray
          && ((JSONArray) operand).length() == 2)) {
        throw new IllegalArgumentException("'between' takes a two-element array [from, to].");
      }
      if (McpBusinessFilters.OP_IN.equals(key) && !(operand instanceof JSONArray)) {
        throw new IllegalArgumentException("'in' takes an array of values.");
      }
    }
  }

  /**
   * Tests a value against a condition.
   *
   * @param actual    the value the reference resolved to ({@code null} when it has none)
   * @param condition an exact value or an object of operators
   * @return whether the value satisfies every operator of the condition
   * @throws IllegalArgumentException when the condition is not a valid one (see {@link #validate})
   */
  static boolean matches(Object actual, Object condition) {
    validate(condition);
    if (!isOperatorObject(condition)) {
      return sameValue(actual, condition);
    }
    JSONObject object = (JSONObject) condition;
    Iterator<?> keys = object.keys();
    while (keys.hasNext()) {
      String key = String.valueOf(keys.next());
      if (!operatorHolds(key, actual, object.opt(key))) {
        return false;
      }
    }
    return true;
  }

  private static boolean operatorHolds(String key, Object actual, Object operand) {
    switch (key) {
      case McpBusinessFilters.OP_BETWEEN: {
        JSONArray range = (JSONArray) operand;
        return compare(actual, range.opt(0)) >= 0 && compare(actual, range.opt(1)) <= 0;
      }
      case McpBusinessFilters.OP_CONTAINS:
        return text(actual).toLowerCase(Locale.ROOT).contains(text(operand).toLowerCase(Locale.ROOT));
      case McpBusinessFilters.OP_IN: {
        JSONArray values = (JSONArray) operand;
        for (int i = 0; i < values.length(); i++) {
          if (sameValue(actual, values.opt(i))) {
            return true;
          }
        }
        return false;
      }
      case "gt":
        return compare(actual, operand) > 0;
      case "gte":
        return compare(actual, operand) >= 0;
      case "lt":
        return compare(actual, operand) < 0;
      case "lte":
        return compare(actual, operand) <= 0;
      default:
        throw new IllegalArgumentException("Unsupported operator '" + key + "'.");
    }
  }

  /** An object whose keys are operators; any other object is a value, never a condition. */
  private static boolean isOperatorObject(Object condition) {
    return condition instanceof JSONObject && ((JSONObject) condition).length() > 0;
  }

  private static boolean isNull(Object value) {
    return value == null || value == JSONObject.NULL;
  }

  private static String text(Object value) {
    return isNull(value) ? "" : String.valueOf(value);
  }

  private static BigDecimal number(Object value) {
    if (value instanceof Number) {
      return new BigDecimal(String.valueOf(value));
    }
    if (value instanceof String) {
      try {
        return new BigDecimal(((String) value).trim());
      } catch (NumberFormatException e) {
        return null;
      }
    }
    return null;
  }

  private static boolean sameValue(Object a, Object b) {
    if (isNull(a) || isNull(b)) {
      return isNull(a) && isNull(b);
    }
    BigDecimal x = number(a);
    BigDecimal y = number(b);
    if (x != null && y != null) {
      return x.compareTo(y) == 0;
    }
    return String.valueOf(a).equals(String.valueOf(b));
  }

  /** Numbers numerically when both are numbers, otherwise as text; a missing value is smaller. */
  private static int compare(Object a, Object b) {
    if (isNull(a)) {
      return isNull(b) ? 0 : -1;
    }
    if (isNull(b)) {
      return 1;
    }
    BigDecimal x = number(a);
    BigDecimal y = number(b);
    if (x != null && y != null) {
      return x.compareTo(y);
    }
    return String.valueOf(a).compareTo(String.valueOf(b));
  }
}
