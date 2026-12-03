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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.codehaus.jettison.json.JSONObject;
import org.junit.Test;

/**
 * Slow-request summary of an MCP call (ETP-6560): what it names and what it never echoes.
 *
 * @covers com.etendoerp.go.mcp.McpSlowRequestDetail
 */
public class McpSlowRequestDetailTest {

  @Test
  public void slowRequestDetailOfAToolsCallNamesMethodToolAndSpec() throws Exception {
    JSONObject params = new JSONObject().put("arguments",
        new JSONObject().put("spec", "sales-order").put("filter", "secret-value"));

    String detail = McpSlowRequestDetail.describe("tools/call", "etendo_list", params);

    assertEquals("mcp method=tools/call tool=etendo_list spec=sales-order", detail);
    assertFalse(detail.contains("secret-value"));
  }

  @Test
  public void slowRequestDetailOfAnotherMethodHasNoTool() {
    assertEquals("mcp method=tools/list", McpSlowRequestDetail.describe("tools/list", null, null));
  }

  @Test
  public void slowRequestDetailOfAToolWithoutSpecOmitsIt() {
    assertEquals("mcp method=tools/call tool=etendo_whoami",
        McpSlowRequestDetail.describe("tools/call", "etendo_whoami", new JSONObject()));
  }

  @Test
  public void slowRequestDetailSanitizesAndTruncatesClientValues() {
    String hostile = "a] took 1 ms\nfake";
    String detail = McpSlowRequestDetail.describe(hostile, null, null);
    assertEquals("mcp method=a??took?1?ms?fake", detail);
    assertFalse(detail.contains("]"));
    assertFalse(detail.contains("\n"));

    StringBuilder longName = new StringBuilder();
    for (int i = 0; i < 200; i++) {
      longName.append('t');
    }
    String longDetail = McpSlowRequestDetail.describe("tools/call", longName.toString(),
        new JSONObject());
    assertTrue(longDetail.contains(" tool=" + longName.substring(0, 64) + " spec="));
    assertFalse(longDetail.contains(longName.substring(0, 65)));
    assertEquals("", McpSlowRequestDetail.sanitize(null));
  }
}
