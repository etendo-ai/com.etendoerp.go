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

package com.etendoerp.go.schemaforge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;

import java.util.List;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import com.etendoerp.go.usageevents.UsageEvent;
import com.etendoerp.go.usageevents.UsageEventRecorder;
import com.etendoerp.go.usageevents.UsageEventTypes;

/**
 * The business write usage event (ETP-6557): one {@code neo.write.completed} row per write, with
 * the write channel as source and the MCP caller in its properties.
 *
 * @covers com.etendoerp.go.schemaforge.NeoWriteUsage
 */
class NeoWriteUsageTest {

  private static final NeoWriteUsage.Write CREATE_OK = new NeoWriteUsage.Write("sales-order",
      "header", NeoWriteUsage.ACTION_CREATE, true, null, "REC1", 12L);

  @AfterEach
  void clearThread() {
    NeoWriteChannel.restore(null);
    NeoWriteChannel.restoreCaller(null);
    while (NeoBatchScope.current() != null) {
      NeoBatchScope.close(null);
    }
  }

  private static JSONObject props(UsageEvent event) throws Exception {
    return new JSONObject(event.properties());
  }

  private static List<UsageEvent> recorded(Runnable action) {
    try (MockedStatic<UsageEventRecorder> recorder = mockStatic(UsageEventRecorder.class)) {
      action.run();
      ArgumentCaptor<UsageEvent> captor = ArgumentCaptor.forClass(UsageEvent.class);
      recorder.verify(() -> UsageEventRecorder.submit(captor.capture()), Mockito.atLeast(0));
      return captor.getAllValues();
    }
  }

  @Test
  void aRestWriteIsRecordedWithTheRestChannelAndNoClientName() throws Exception {
    UsageEvent event = NeoWriteUsage.build(CREATE_OK, NeoWriteChannel.REST,
        new NeoWriteChannel.Caller("ignored-for-rest", null)).build();

    assertEquals(UsageEventTypes.NEO_WRITE_COMPLETED, event.eventType());
    assertEquals("rest", event.source());
    assertEquals("sales-order/header", event.target());
    assertEquals("create", event.action());
    assertEquals(UsageEvent.OUTCOME_OK, event.outcome());
    assertNull(event.errorCode());
    assertEquals(12L, event.durationMs());
    assertEquals("REC1", props(event).getString("recordId"));
    assertFalse(props(event).has("clientName"));
    assertTrue(UsageEvent.isValidSource(event.source()));
  }

  @Test
  void anMcpWriteCarriesTheClientNameAndTheConversationKey() throws Exception {
    for (String channel : new String[] { NeoWriteChannel.MCP, NeoWriteChannel.MCP_BATCH }) {
      UsageEvent event = NeoWriteUsage.build(CREATE_OK, channel,
          new NeoWriteChannel.Caller("etendo-copilot", "conv-1")).build();

      assertEquals(channel, event.source());
      assertTrue(UsageEvent.isValidSource(event.source()), channel);
      assertEquals("etendo-copilot", props(event).getString("clientName"));
      assertEquals("conv-1", props(event).getString("conversationKey"));
    }
  }

  @Test
  void aFailedWriteIsAnErrorWithItsCode() {
    UsageEvent event = NeoWriteUsage.build(new NeoWriteUsage.Write("product", null,
        NeoWriteUsage.ACTION_DELETE, false, "not_found", null, null), NeoWriteChannel.REST_BATCH,
        null).build();

    assertEquals("rest_batch", event.source());
    assertEquals("product", event.target());
    assertEquals(UsageEvent.OUTCOME_ERROR, event.outcome());
    assertEquals("not_found", event.errorCode());
    assertNull(event.properties());
  }

  @Test
  void recordReadsTheChannelAndCallerOfTheThread() throws Exception {
    List<UsageEvent> events = recorded(() -> {
      String previous = NeoWriteChannel.enter(NeoWriteChannel.MCP);
      NeoWriteChannel.Caller previousCaller = NeoWriteChannel.enterCaller(
          new NeoWriteChannel.Caller("etendo-copilot", "conv-9"));
      NeoBatchScope scope = NeoBatchScope.open(false);
      try {
        NeoWriteUsage.recordWrite(CREATE_OK);
      } finally {
        NeoBatchScope.close(scope);
        NeoWriteChannel.restoreCaller(previousCaller);
        NeoWriteChannel.restore(previous);
      }
    });

    assertEquals(1, events.size());
    assertEquals("mcp_batch", events.get(0).source());
    assertEquals("conv-9", props(events.get(0)).getString("conversationKey"));
  }

  @Test
  void aRestCreateReadsItsRecordIdFromTheAnswerAndAThrownWriteIsAServerError() throws Exception {
    JSONObject body = new JSONObject().put("response", new JSONObject().put("data",
        new JSONArray().put(new JSONObject().put("id", "NEW1"))));
    List<UsageEvent> events = recorded(() -> {
      NeoWriteUsage.recordResponse("product", "product", NeoWriteUsage.ACTION_CREATE,
          new NeoResponse(201, body), null, System.nanoTime());
      NeoWriteUsage.recordResponse("product", "product", NeoWriteUsage.ACTION_UPDATE, null, "R2",
          System.nanoTime());
    });

    assertEquals(2, events.size());
    assertEquals("NEW1", props(events.get(0)).getString("recordId"));
    assertEquals("rest", events.get(0).source());
    assertEquals(UsageEvent.OUTCOME_ERROR, events.get(1).outcome());
    assertEquals(NeoWriteUsage.ERROR_EXCEPTION, events.get(1).errorCode());
    assertEquals("R2", props(events.get(1)).getString("recordId"));
  }

  @Test
  void aReadMethodIsNotAWrite() {
    try (MockedStatic<UsageEventRecorder> recorder = mockStatic(UsageEventRecorder.class)) {
      NeoWriteUsage.recordResponse("product", "product", NeoWriteUsage.actionForMethod("GET"),
          new NeoResponse(200, new JSONObject()), null, System.nanoTime());
      recorder.verify(() -> UsageEventRecorder.submit(any()), never());
    }
    assertEquals("update", NeoWriteUsage.actionForMethod("PATCH"));
    assertEquals("delete", NeoWriteUsage.actionForMethod("delete"));
  }

  @Test
  void theErrorCodeIsTheBodysCodeOrTheStatus() throws Exception {
    assertEquals("read_only_field", NeoWriteUsage.errorCodeOf(new NeoResponse(422,
        new JSONObject().put("error", new JSONObject().put("code", "read_only_field")))));
    assertEquals("http_409", NeoWriteUsage.errorCodeOf(new NeoResponse(409,
        new JSONObject().put("error", "Duplicate"))));
  }

  @Test
  void aCommittedBatchRecordsEveryOperationAndARefusedOneOnlyTheRefusedOperation()
      throws Exception {
    JSONArray operations = new JSONArray()
        .put(new JSONObject().put("id", "a").put("spec", "contacts").put("entity", "bp"))
        .put(new JSONObject().put("id", "b").put("spec", "contacts").put("entity", "bp")
            .put("method", "DELETE").put("recordId", "OLD"));
    JSONArray results = new JSONArray()
        .put(new JSONObject().put("id", "a").put("ok", true).put("recordId", "NEW"))
        .put(new JSONObject().put("id", "b").put("ok", true).put("recordId", "OLD"));
    JSONObject refused = new JSONObject()
        .put("failedAt", new JSONObject().put("index", 1).put("id", "b"))
        .put("error", new JSONObject().put("status", 404));

    List<UsageEvent> committed = recorded(() ->
        BatchWriteUsage.recordBatchWrites(operations, results, null));
    List<UsageEvent> failed = recorded(() ->
        BatchWriteUsage.recordBatchWrites(operations, new JSONArray().put(results.opt(0)),
            refused));

    assertEquals(2, committed.size());
    assertEquals("create", committed.get(0).action());
    assertEquals("NEW", props(committed.get(0)).getString("recordId"));
    assertEquals("delete", committed.get(1).action());
    assertEquals(1, failed.size());
    assertEquals(UsageEvent.OUTCOME_ERROR, failed.get(0).outcome());
    assertEquals("http_404", failed.get(0).errorCode());
    assertEquals("OLD", props(failed.get(0)).getString("recordId"));
  }

  @Test
  void theWriteEventIsServerOnly() {
    assertTrue(UsageEventTypes.isServerOnly(UsageEventTypes.NEO_WRITE_COMPLETED));
  }
}
