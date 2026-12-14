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
 * All portions are Copyright (C) 2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */

package com.etendoerp.go.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mockStatic;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import com.etendoerp.go.schemaforge.NeoWriteUsage;

/**
 * The business write event of a single MCP write (ETP-6557).
 *
 * @covers com.etendoerp.go.mcp.McpWriteUsage
 */
class McpWriteUsageTest {

  private static JSONObject textResult(JSONObject body, boolean error) throws Exception {
    JSONObject result = new JSONObject().put("content",
        new JSONArray().put(new JSONObject().put("type", "text").put("text", body.toString())));
    if (error) {
      result.put("isError", true);
    }
    return result;
  }

  @Test
  void aCreateReadsTheNewRecordIdFromTheResult() throws Exception {
    JSONObject args = new JSONObject().put("entity", "header");
    JSONObject result = textResult(new JSONObject().put("data", new JSONObject().put("id", "N1")),
        false);

    NeoWriteUsage.Write write = McpWriteUsage.write("sales-order", args,
        NeoWriteUsage.ACTION_CREATE, result, 5L);

    assertTrue(write.ok());
    assertEquals("header", write.entity());
    assertEquals("N1", write.recordId());
    assertNull(write.errorCode());
  }

  @Test
  void aRefusedUpdateIsAnErrorWithTheEnvelopeCodeAndTheArgumentId() throws Exception {
    JSONObject args = new JSONObject().put("entity", "header").put("id", "R1");
    JSONObject result = textResult(new JSONObject().put("error", "validation_error"), true);

    NeoWriteUsage.Write write = McpWriteUsage.write("sales-order", args,
        NeoWriteUsage.ACTION_UPDATE, result, 5L);

    assertFalse(write.ok());
    assertEquals("validation_error", write.errorCode());
    assertEquals("R1", write.recordId());
  }

  @Test
  void recordPassesTheResultThroughAndRecordsOnce() throws Exception {
    JSONObject result = textResult(new JSONObject().put("id", "N2"), false);
    try (MockedStatic<NeoWriteUsage> usage = mockStatic(NeoWriteUsage.class)) {
      JSONObject answered = McpWriteUsage.recordCall("product", new JSONObject(),
          NeoWriteUsage.ACTION_ACTION, () -> result);

      assertSame(result, answered);
      ArgumentCaptor<NeoWriteUsage.Write> write = ArgumentCaptor.forClass(NeoWriteUsage.Write.class);
      usage.verify(() -> NeoWriteUsage.recordWrite(write.capture()));
      assertEquals("action", write.getValue().action());
      assertEquals("N2", write.getValue().recordId());
    }
  }

  @Test
  void aThrowingHandlerIsRecordedAsAServerErrorAndRethrown() {
    try (MockedStatic<NeoWriteUsage> usage = mockStatic(NeoWriteUsage.class)) {
      assertThrows(IllegalStateException.class, () -> McpWriteUsage.recordCall("product",
          new JSONObject(), NeoWriteUsage.ACTION_DELETE, () -> {
            throw new IllegalStateException("boom");
          }));
      ArgumentCaptor<NeoWriteUsage.Write> write = ArgumentCaptor.forClass(NeoWriteUsage.Write.class);
      usage.verify(() -> NeoWriteUsage.recordWrite(write.capture()));
      assertFalse(write.getValue().ok());
      assertEquals(McpConstants.ERROR_SERVER, write.getValue().errorCode());
    }
  }
}
