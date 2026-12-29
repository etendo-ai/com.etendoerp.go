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
package com.etendoerp.go.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The sort fields of an {@code orderBy} are recorded as {@code sort:<name>} in the fields a call
 * touched, without direction and only when they look like field names.
 *
 * @covers com.etendoerp.go.mcp.McpUsageTelemetry
 */
@DisplayName("McpUsageTelemetry.fieldsTouched records the orderBy sort fields")
class McpUsageTelemetryFieldsTouchedTest {

  private static String touched(String orderBy) throws Exception {
    return McpUsageTelemetry.fieldsTouched(new JSONObject().put("orderBy", orderBy));
  }

  @Test
  @DisplayName("each token adds sort:<name> with the direction stripped")
  void recordsEachSortFieldWithoutDirection() throws Exception {
    assertEquals("sort:name", touched("-name"));
    assertEquals("sort:name", touched("name desc"));
    assertEquals("sort:businessPartner.name,sort:documentNo",
        touched("-businessPartner.name, documentNo asc"));
  }

  @Test
  @DisplayName("a repeated field is recorded once")
  void recordsAFieldOnce() throws Exception {
    assertEquals("sort:name", touched("name,-name"));
  }

  @Test
  @DisplayName("a name that is not a plain field name is not recorded")
  void skipsNamesThatAreNotFieldNames() throws Exception {
    assertNull(touched("lower(name)"));
    assertNull(touched("na-me"));
    assertNull(touched("a".repeat(81)));
    assertEquals("sort:name", touched("name,(select 1)"));
  }

  @Test
  @DisplayName("without an orderBy nothing is added")
  void addsNothingWithoutAnOrderBy() throws Exception {
    assertNull(McpUsageTelemetry.fieldsTouched(new JSONObject()));
    assertNull(touched(" "));
  }

  @Test
  @DisplayName("sort fields sit alongside the other touched fields")
  void joinsTheOtherTouchedFields() throws Exception {
    JSONObject args = new JSONObject().put("fields", new JSONObject().put("price", 1))
        .put("orderBy", "-name");

    assertEquals("price,sort:name", McpUsageTelemetry.fieldsTouched(args));
  }
}
