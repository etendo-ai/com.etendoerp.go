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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link McpUpdatedToken}: the refusals of the {@code updated} argument of
 * {@code etendo_update} (ETP-6561).
 *
 * @covers com.etendoerp.go.mcp.McpUpdatedToken
 */
class McpUpdatedTokenTest {

  @Test
  @DisplayName("a non-timestamp is refused as a 422 naming the field")
  void refusesANonTimestamp() throws Exception {
    McpRoutingException e = assertThrows(McpRoutingException.class,
        () -> McpUpdatedToken.require("x"));
    JSONObject envelope = e.toEnvelope();

    assertEquals(McpConstants.STATUS_UNPROCESSABLE, envelope.getInt("status"));
    assertEquals(McpConstants.ERROR_VALIDATION, envelope.getString("error"));
    assertEquals("updated", envelope.getString("field"));
    assertTrue(envelope.getString("detail").contains("is not a timestamp"));
    assertTrue(envelope.getString("hint").contains("etendo_get"));
    assertEquals(McpConstants.SEE_ALSO_WRITING, envelope.getString("seeAlso"));
  }

  @Test
  @DisplayName("blank and the literal null keep the missing-argument refusal")
  void keepsMissingArgumentForBlankAndNull() throws Exception {
    for (String missing : new String[] { null, "", "  ", "null" }) {
      McpRoutingException e = assertThrows(McpRoutingException.class,
          () -> McpUpdatedToken.require(missing));
      assertTrue(e.toEnvelope().getString("detail").startsWith("Missing required argument"));
    }
  }

  @Test
  @DisplayName("a well-formed token passes")
  void acceptsAWellFormedToken() {
    assertDoesNotThrow(() -> McpUpdatedToken.require("2026-10-22T17:21:04.014+00:00"));
  }
}
