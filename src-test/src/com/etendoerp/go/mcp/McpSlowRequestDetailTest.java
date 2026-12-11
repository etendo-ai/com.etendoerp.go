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

import org.codehaus.jettison.json.JSONArray;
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

  private static JSONObject batchParams(JSONObject arguments) throws Exception {
    return new JSONObject().put("arguments", arguments);
  }

  private static JSONObject operation(String id, String spec) throws Exception {
    return new JSONObject().put("id", id).put("spec", spec).put("entity", "x")
        .put("body", new JSONObject().put("name", "secret-value"));
  }

  @Test
  public void slowRequestDetailOfEtendoBatchNamesOperationCountAsyncAndSpecs() throws Exception {
    JSONArray operations = new JSONArray().put(operation("op-1", "sales-order"))
        .put(operation("op-2", "business-partner")).put(operation("op-3", "business-partner"));

    String detail = McpSlowRequestDetail.describe("tools/call", "etendo_batch",
        batchParams(new JSONObject().put("operations", operations).put("async", false)));
    assertEquals("mcp method=tools/call tool=etendo_batch ops=3 async=false"
        + " specs=sales-order+business-partner", detail);
    assertFalse(detail.contains("secret-value"));
    assertFalse(detail.contains("op-1"));

    String defaulted = McpSlowRequestDetail.describe("tools/call", "etendo_batch",
        batchParams(new JSONObject().put("operations", operations)));
    assertTrue(defaulted, defaulted.contains(" ops=3 async=true "));
  }

  @Test
  public void slowRequestDetailOfEtendoBatchStepsCountsStepsAndSkipsReferenceSpecs()
      throws Exception {
    JSONArray steps = new JSONArray()
        .put(new JSONObject().put("tool", "etendo_create")
            .put("args", new JSONObject().put("spec", "sales-order")))
        .put(new JSONObject().put("tool", "etendo_create")
            .put("args", new JSONObject().put("spec", "$ref:s1.spec")))
        .put(new JSONObject().put("tool", "etendo_create")
            .put("args", new JSONObject().put("spec", "business-partner")))
        .put(new JSONObject().put("tool", "etendo_create")
            .put("args", new JSONObject().put("spec", " ")));

    String detail = McpSlowRequestDetail.describe("tools/call", "etendo_batch",
        batchParams(new JSONObject().put("steps", steps)));

    assertEquals("mcp method=tools/call tool=etendo_batch steps=4"
        + " specs=sales-order+business-partner", detail);
  }

  @Test
  public void slowRequestDetailOfEtendoBatchBoundsAndSanitizesSpecs() throws Exception {
    JSONArray operations = new JSONArray();
    for (int i = 1; i <= 7; i++) {
      operations.put(operation("o" + i, "spec" + i));
    }
    String detail = McpSlowRequestDetail.describe("tools/call", "etendo_batch",
        batchParams(new JSONObject().put("operations", operations)));
    assertTrue(detail, detail.endsWith("specs=spec1+spec2+spec3+spec4+spec5+..."));

    String hostile = McpSlowRequestDetail.describe("tools/call", "etendo_batch",
        batchParams(new JSONObject()
            .put("operations", new JSONArray().put(operation("o1", "bad spec]\nx")))));
    assertTrue(hostile, hostile.endsWith("specs=bad?spec??x"));
  }

  @Test
  public void slowRequestDetailOfMalformedEtendoBatchFallsBackToTool() throws Exception {
    String base = "mcp method=tools/call tool=etendo_batch";
    assertEquals(base, McpSlowRequestDetail.describe("tools/call", "etendo_batch",
        batchParams(new JSONObject().put("operations", "not-an-array"))));
    assertEquals(base, McpSlowRequestDetail.describe("tools/call", "etendo_batch",
        batchParams(new JSONObject().put("operations", new JSONObject().put("a", 1)))));
    assertEquals(base, McpSlowRequestDetail.describe("tools/call", "etendo_batch",
        new JSONObject()));
    String withNulls = McpSlowRequestDetail.describe("tools/call", "etendo_batch",
        batchParams(new JSONObject().put("operations",
            new JSONArray().put(JSONObject.NULL).put("text").put(operation("o", "sales-order")))));
    assertEquals(base + " ops=3 async=true specs=sales-order", withNulls);
  }
}
