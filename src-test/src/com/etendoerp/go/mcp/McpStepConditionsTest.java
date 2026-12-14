/*
 *************************************************************************
 * The contents of this file are subject to the Etendo License
 * (the "License"), you may not use this file except in compliance
 * with the License.
 * You may obtain a copy of the License at
 * https://github.com/etendosoftware/etendo_core/blob/main/legal/Etendo_license.txt
 * Software distributed under the License is distributed on an
 * "AS IS" basis, WITHOUT WARRANTY OF ANY KIND, either express or
 * implied. See the License for the specific language governing rights
 * and limitations under the License.
 * All portions are Copyright (C) 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 *************************************************************************
 */
package com.etendoerp.go.mcp;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link McpStepConditions}, the {@code when} of an {@code etendo_batch} step
 * (ETP-6567): the operators are those of an {@code etendo_list} filter and nothing else.
 *
 * @covers com.etendoerp.go.mcp.McpStepConditions
 */
class McpStepConditionsTest {

  private static JSONObject op(String key, Object value) throws Exception {
    return new JSONObject().put(key, value);
  }

  @Test
  @DisplayName("an exact value compares numbers numerically and anything else as text")
  void exactValue() {
    assertTrue(McpStepConditions.matches("DR", "DR"));
    assertFalse(McpStepConditions.matches("DR", "CO"));
    assertTrue(McpStepConditions.matches(10, "10.0"));
    assertTrue(McpStepConditions.matches(true, true));
  }

  @Test
  @DisplayName("gt, gte, lt and lte compare numbers numerically, not as text")
  void rangeOperatorsOnNumbers() throws Exception {
    assertTrue(McpStepConditions.matches(10, op("gt", 9)));
    assertFalse(McpStepConditions.matches(10, op("gt", 10)));
    assertTrue(McpStepConditions.matches(10, op("gte", 10)));
    assertTrue(McpStepConditions.matches("9", op("lt", 10)));
    assertTrue(McpStepConditions.matches(10, op("lte", 10)));
    assertFalse(McpStepConditions.matches(11, op("lte", 10)));
  }

  @Test
  @DisplayName("ISO dates are ordered by the range operators and by between")
  void datesAndBetween() throws Exception {
    assertTrue(McpStepConditions.matches("2026-12-04", op("gte", "2026-12-01")));
    assertFalse(McpStepConditions.matches("2026-11-30", op("gte", "2026-12-01")));
    JSONObject range = op("between", new JSONArray().put("2026-12-01").put("2026-12-31"));
    assertTrue(McpStepConditions.matches("2026-12-15", range));
    assertTrue(McpStepConditions.matches("2026-12-31", range));
    assertFalse(McpStepConditions.matches("2027-01-01", range));
  }

  @Test
  @DisplayName("contains ignores case and in matches any listed value")
  void containsAndIn() throws Exception {
    assertTrue(McpStepConditions.matches("Acme Corp", op("contains", "acme")));
    assertFalse(McpStepConditions.matches("Acme Corp", op("contains", "zzz")));
    assertTrue(McpStepConditions.matches("CO", op("in", new JSONArray().put("DR").put("CO"))));
    assertFalse(McpStepConditions.matches("VO", op("in", new JSONArray().put("DR").put("CO"))));
  }

  @Test
  @DisplayName("several operators in one condition are ANDed")
  void operatorsAreAnded() throws Exception {
    JSONObject both = new JSONObject().put("gt", 5).put("lt", 10);
    assertTrue(McpStepConditions.matches(7, both));
    assertFalse(McpStepConditions.matches(12, both));
    assertFalse(McpStepConditions.matches(3, both));
  }

  @Test
  @DisplayName("an unknown operator is refused naming the valid ones from the list filters")
  void unknownOperatorRefused() throws Exception {
    IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
        () -> McpStepConditions.matches(1, op("neq", 1)));
    for (String valid : McpBusinessFilters.operatorKeys()) {
      assertTrue(e.getMessage().contains(valid), e.getMessage());
    }
  }

  @Test
  @DisplayName("a missing value is smaller than anything and equal only to null")
  void nullValue() throws Exception {
    assertTrue(McpStepConditions.matches(null, JSONObject.NULL));
    assertFalse(McpStepConditions.matches(null, "x"));
    assertFalse(McpStepConditions.matches(null, op("gt", 0)));
    assertTrue(McpStepConditions.matches(null, op("lt", 0)));
    assertFalse(McpStepConditions.matches(null, op("contains", "x")));
  }

  @Test
  @DisplayName("between needs two values and in needs an array")
  void malformedOperands() throws Exception {
    assertThrows(IllegalArgumentException.class,
        () -> McpStepConditions.validate(op("between", new JSONArray().put(1))));
    assertThrows(IllegalArgumentException.class,
        () -> McpStepConditions.validate(op("in", "CO")));
  }
}
