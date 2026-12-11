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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;

import com.etendoerp.go.common.GoAccountResolver;
import com.etendoerp.go.featureflags.GoFeatureFlags;
import com.etendoerp.go.schemaforge.BatchJobService;
import com.etendoerp.go.schemaforge.BatchService;

/**
 * Unit tests for {@link McpBatchSteps}, the {@code steps} form of {@code etendo_batch} (ETP-6567):
 * every verb as a step, references, forEach, when, return, the plan-then-confirm handshake, the
 * caps and the refusals that stop a call before anything runs.
 *
 * <p>The router is replaced by a scripted {@link McpRoutineSteps.StepRunner}; what each tool does
 * is not under test here.</p>
 *
 * @covers com.etendoerp.go.mcp.McpBatchSteps
 * @covers com.etendoerp.go.mcp.McpRoutineSteps
 * @covers com.etendoerp.go.mcp.McpBatchStepsFlag
 */
class McpBatchStepsTest {

  private MockedStatic<OBDal> obDalMock;
  private MockedStatic<OBContext> obContextMock;
  /** What happened, in order: every tool call, every commit and rollback. */
  private final List<String> events = new ArrayList<>();
  private final List<JSONObject> calls = new ArrayList<>();

  @BeforeEach
  void setUp() {
    OBDal dal = mock(OBDal.class);
    OBContext context = mock(OBContext.class);
    when(context.isInAdministratorMode()).thenReturn(true);
    obDalMock = mockStatic(OBDal.class);
    obDalMock.when(OBDal::getInstance).thenReturn(dal);
    obContextMock = mockStatic(OBContext.class);
    obContextMock.when(OBContext::getOBContext).thenReturn(context);
    doAnswer(inv -> events.add("commit")).when(dal).commitAndClose();
    doAnswer(inv -> events.add("rollback")).when(dal).rollbackAndClose();
  }

  @AfterEach
  void tearDown() {
    obDalMock.close();
    obContextMock.close();
  }

  // ── helpers ──────────────────────────────────────────────────────────

  private static JSONObject step(String id, String tool, JSONObject args) throws Exception {
    return new JSONObject().put("id", id).put("tool", tool).put("args", args);
  }

  private static JSONObject steps(JSONObject... steps) throws Exception {
    return new JSONObject().put("steps", new JSONArray(List.of(steps)));
  }

  private static JSONObject answer(Object data) throws Exception {
    return McpToolRouter.wrapAsTextContent(new JSONObject().put("data", data));
  }

  private static JSONObject created(String id) throws Exception {
    return answer(new JSONObject().put("id", id));
  }

  private static JSONObject bodyOf(JSONObject content) throws Exception {
    return new JSONObject(McpActionBatch.textOf(content));
  }

  /** A runner that answers each call with what {@code reply} says and records the call. */
  private McpRoutineSteps.StepRunner runner(Function<JSONObject, JSONObject> reply) {
    return (tool, args) -> {
      events.add(tool);
      calls.add(args);
      return reply.apply(args);
    };
  }

  /** A runner that answers every create with the next id: R1, R2... */
  private McpRoutineSteps.StepRunner numbering() {
    int[] next = { 0 };
    return runner(args -> {
      try {
        return created("R" + (++next[0]));
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
    });
  }

  private static JSONObject run(JSONObject args, McpRoutineSteps.StepRunner runner)
      throws Exception {
    return McpBatchSteps.route(args, runner, null);
  }

  private static JSONObject obj() {
    return new JSONObject();
  }

  // ── the verbs ────────────────────────────────────────────────────────

  @Test
  @DisplayName("every verb is accepted as a step and routed with its own arguments")
  void everyVerbIsRouted() throws Exception {
    List<String> tools = List.of("etendo_list", "etendo_get", "etendo_create", "etendo_update",
        "etendo_selectors", "etendo_defaults", "etendo_get_document_pdf", "etendo_report",
        "generate_sales_order_report");
    JSONObject[] all = new JSONObject[tools.size()];
    for (int i = 0; i < tools.size(); i++) {
      all[i] = step("s" + i, tools.get(i), obj().put("spec", "sales-order"));
    }
    JSONObject result = run(steps(all), numbering());

    assertFalse(result.optBoolean("isError", false), result.toString());
    assertEquals(tools, events.stream().filter(tools::contains).collect(
        java.util.stream.Collectors.toList()));
    assertEquals("sales-order", calls.get(0).getString("spec"));
    assertNotNull(bodyOf(result).getString("pipelineId"));
  }

  @Test
  @DisplayName("nesting is refused: etendo_batch, etendo_routine and etendo_action_batch are not steps")
  void nestedToolsRefused() throws Exception {
    for (String nested : List.of("etendo_batch", "etendo_routine", "etendo_action_batch")) {
      JSONObject result = run(steps(step("n", nested, obj())), numbering());

      assertTrue(result.getBoolean("isError"), nested);
      assertTrue(bodyOf(result).getString("detail").contains(nested), nested);
    }
    assertTrue(events.isEmpty());
  }

  // ── references ───────────────────────────────────────────────────────

  @Test
  @DisplayName("a later step receives a record id, a path, a $param and, through [*], an array")
  void referencesAreResolved() throws Exception {
    JSONObject lines = answer(new JSONArray()
        .put(obj().put("id", "L1")).put(obj().put("id", "L2")));
    JSONObject[] replies = { created("SO1"), lines, created("X") };
    int[] next = { 0 };
    JSONObject result = run(steps(
        step("so", "etendo_create", obj().put("spec", "sales-order")),
        step("lines", "etendo_list", obj().put("spec", "sales-order")),
        step("use", "etendo_update", obj().put("id", "$ref:so").put("ids",
            "$ref:lines.data[*].id").put("first", "$ref:lines.data[0].id")
            .put("who", "$param.who"))).put("params", obj().put("who", "ana")),
        runner(args -> replies[next[0]++]));

    assertFalse(result.optBoolean("isError", false), result.toString());
    JSONObject update = calls.get(2);
    assertEquals("SO1", update.getString("id"));
    assertEquals("L1", update.getString("first"));
    assertEquals("ana", update.getString("who"));
    assertEquals("[\"L1\",\"L2\"]", update.getJSONArray("ids").toString());
  }

  // ── forEach ──────────────────────────────────────────────────────────

  @Test
  @DisplayName("forEach over a literal runs once per item with $item and $item.<path>, and each commits")
  void forEachOverLiteral() throws Exception {
    JSONObject each = step("line", "etendo_create", obj().put("product", "$item.product")
        .put("qty", "$item.qty").put("raw", "$item")).put("forEach", new JSONArray()
        .put(obj().put("product", "P1").put("qty", 2)).put(obj().put("product", "P2")
        .put("qty", 3)));
    JSONObject result = run(steps(each), numbering());

    assertFalse(result.optBoolean("isError", false), result.toString());
    assertEquals(2, calls.size());
    assertEquals("P2", calls.get(1).getString("product"));
    assertEquals(3, calls.get(1).getInt("qty"));
    assertEquals("P1", calls.get(0).getJSONObject("raw").getString("product"));
    assertEquals(List.of("etendo_create", "commit", "etendo_create", "commit"), events);
    JSONObject summary = bodyOf(result).getJSONArray("steps").getJSONObject(0);
    assertEquals(2, summary.getInt("iterations"));
    assertEquals("[\"R1\",\"R2\"]", summary.getJSONArray("recordIds").toString());
  }

  @Test
  @DisplayName("forEach over a $param array and over a $ref array, and the result is addressable")
  void forEachOverParamAndRef() throws Exception {
    JSONObject products = answer(new JSONArray().put(obj().put("id", "A"))
        .put(obj().put("id", "B")));
    int[] next = { 0 };
    JSONObject[] replies = { products, created("C1"), created("C2"), created("C3"), created("C4"),
        created("END") };
    JSONObject result = run(steps(
        step("products", "etendo_list", obj()),
        step("byRef", "etendo_create", obj().put("p", "$item.id")).put("forEach",
            "$ref:products.data"),
        step("byParam", "etendo_create", obj().put("n", "$item")).put("forEach", "$param.names"),
        step("end", "etendo_update", obj().put("ids", "$ref:byRef.data[*].data.id"))).put(
            "params", obj().put("names", new JSONArray().put("x").put("y"))),
        runner(args -> replies[next[0]++]));

    assertFalse(result.optBoolean("isError", false), result.toString());
    assertEquals("A", calls.get(1).getString("p"));
    assertEquals("y", calls.get(4).getString("n"));
    assertEquals("[\"C1\",\"C2\"]", calls.get(5).getJSONArray("ids").toString());
  }

  @Test
  @DisplayName("an empty forEach runs nothing and is not an error")
  void emptyForEach() throws Exception {
    JSONObject result = run(steps(step("none", "etendo_create", obj()).put("forEach",
        new JSONArray())), numbering());

    assertFalse(result.optBoolean("isError", false), result.toString());
    assertTrue(calls.isEmpty());
    assertEquals(0, bodyOf(result).getJSONObject("results").getJSONObject("none").getInt("count"));
  }

  @Test
  @DisplayName("a forEach source that is not an array fails the step and keeps what was done")
  void forEachSourceNotArray() throws Exception {
    JSONObject result = run(steps(
        step("one", "etendo_create", obj()),
        step("each", "etendo_create", obj()).put("forEach", "$ref:one")), numbering());

    assertTrue(result.getBoolean("isError"));
    JSONObject body = bodyOf(result);
    assertEquals("each", body.getJSONObject("failedAt").getString("id"));
    assertEquals("R1", body.getJSONArray("completed").getJSONObject(0).getString("recordId"));
  }

  private static JSONArray items(int count) {
    JSONArray items = new JSONArray();
    for (int i = 0; i < count; i++) {
      items.put(i);
    }
    return items;
  }

  @Test
  @DisplayName("more than the maximum items in a literal or $param forEach is refused before anything runs")
  void forEachCap() throws Exception {
    JSONObject literal = run(steps(
        step("first", "etendo_create", obj()),
        step("many", "etendo_create", obj()).put("forEach",
            items(McpBatchSteps.MAX_FOR_EACH_ITEMS + 1))), numbering());
    JSONObject param = run(steps(
        step("first", "etendo_create", obj()),
        step("many", "etendo_create", obj()).put("forEach", "$param.list")).put("params",
            obj().put("list", items(McpBatchSteps.MAX_FOR_EACH_ITEMS + 1))), numbering());

    for (JSONObject result : List.of(literal, param)) {
      assertTrue(result.getBoolean("isError"));
      JSONObject body = bodyOf(result);
      assertEquals(422, body.getInt("status"));
      assertTrue(body.getString("detail").contains("Nothing was run"), body.getString("detail"));
    }
    assertTrue(events.isEmpty(), "the step before the oversized forEach must not run either");
  }

  @Test
  @DisplayName("an exact call count over the maximum is refused before the first step, also as a plan")
  void exactCallCountOverCapRefusedUpFront() throws Exception {
    JSONObject flow = steps(
        step("a", "etendo_create", obj()).put("forEach", items(90)),
        step("b", "etendo_create", obj()).put("forEach", "$param.more")).put("params",
            obj().put("more", items(20)));

    JSONObject result = run(flow, numbering());
    JSONObject plan = run(new JSONObject(flow.toString()).put("mode", "plan"), numbering());

    for (JSONObject refused : List.of(result, plan)) {
      assertTrue(refused.getBoolean("isError"));
      JSONObject body = bodyOf(refused);
      assertEquals(422, body.getInt("status"));
      assertTrue(body.getString("detail").contains("110"), body.getString("detail"));
    }
    assertTrue(events.isEmpty(), "90 + 20 > 100: nothing may be written");
  }

  @Test
  @DisplayName("a single step with a when may be skipped, so it does not count towards the exact total")
  void conditionalStepDoesNotCountUpFront() throws Exception {
    JSONObject result = run(steps(
        step("a", "etendo_create", obj()).put("forEach", items(McpBatchSteps.MAX_CALLS)),
        step("b", "etendo_update", obj()).put("when", obj().put("$param.go", true)))
        .put("params", obj().put("go", false)), numbering());

    assertFalse(result.optBoolean("isError", false), result.toString());
    assertEquals(McpBatchSteps.MAX_CALLS, calls.size());
  }

  @Test
  @DisplayName("a $ref-sourced forEach that would exceed the total is checked before its first call")
  void totalCallCap() throws Exception {
    JSONArray twenty = new JSONArray();
    for (int i = 0; i < 20; i++) {
      twenty.put(obj().put("id", "P" + i));
    }
    int[] next = { 0 };
    JSONObject result = run(steps(
        step("a", "etendo_create", obj()).put("forEach", items(90)),
        step("found", "etendo_list", obj()),
        step("b", "etendo_create", obj()).put("forEach", "$ref:found.data")),
        runner(args -> {
          try {
            return ++next[0] == 91 ? answer(twenty) : created("R" + next[0]);
          } catch (Exception e) {
            throw new IllegalStateException(e);
          }
        }));

    assertTrue(result.getBoolean("isError"));
    assertEquals(91, calls.size(), "the third step must not start: 91 + 20 > 100");
    JSONObject body = bodyOf(result);
    assertEquals("b", body.getJSONObject("failedAt").getString("id"));
    assertTrue(body.getString("detail").contains("2 earlier step(s)"), body.getString("detail"));
  }

  @Test
  @DisplayName("the plan reports the real maximum of calls, a $ref list counted at its cap, not clipped")
  void planReportsRealMaxCalls() throws Exception {
    JSONObject plan = bodyOf(run(steps(
        step("found", "etendo_list", obj()),
        step("each", "etendo_update", obj().put("id", "$item.id")).put("forEach",
            "$ref:found.data")).put("mode", "plan"), numbering()));

    assertEquals(1 + McpBatchSteps.MAX_FOR_EACH_ITEMS, plan.getInt("maxCalls"));
    assertTrue(calls.isEmpty());
  }

  @Test
  @DisplayName("a failing item of a forEach lists the iterations already committed with their ids")
  void failingIterationReportsCommittedOnes() throws Exception {
    int[] next = { 0 };
    JSONObject[] replies = { created("L1"), created("L2"), McpToolRouter.wrapAsErrorContent(
        obj().put("status", 422).put("error", "validation_error").put("detail", "bad qty")) };
    JSONObject result = run(steps(
        step("lines", "etendo_create", obj().put("n", "$item")).put("forEach",
            new JSONArray().put(1).put(2).put(3).put(4)),
        step("done", "etendo_update", obj())), runner(args -> replies[next[0]++]));

    assertTrue(result.getBoolean("isError"));
    JSONObject body = bodyOf(result);
    assertEquals(2, body.getJSONObject("failedAt").getInt("item"));
    JSONObject partial = body.getJSONArray("completed").getJSONObject(0);
    assertTrue(partial.getBoolean("partial"));
    assertEquals("[\"L1\",\"L2\"]", partial.getJSONArray("recordIds").toString());
    assertEquals("done", body.getJSONArray("pending").getString(0));
    assertEquals(List.of("etendo_create", "commit", "etendo_create", "commit", "etendo_create",
        "rollback"), events);
  }

  // ── when ─────────────────────────────────────────────────────────────

  @Test
  @DisplayName("a false when skips the step; a true one runs it; and a $ref to a skipped step fails")
  void whenSkipsAndReferenceToSkippedFails() throws Exception {
    JSONObject result = run(steps(
        step("a", "etendo_create", obj()).put("when", obj().put("$param.qty", obj().put("gt", 5))),
        step("b", "etendo_create", obj()).put("when", obj().put("$param.qty", obj()
            .put("lte", 5))),
        step("c", "etendo_update", obj().put("id", "$ref:a"))).put("params", obj().put("qty", 3)),
        numbering());

    assertTrue(result.getBoolean("isError"));
    assertEquals(List.of("etendo_create", "commit"), events, "only b ran");
    JSONObject body = bodyOf(result);
    assertEquals("c", body.getJSONObject("failedAt").getString("id"));
    assertTrue(body.getJSONObject("stepError").getString("detail").contains("skipped"));
    JSONArray completed = body.getJSONArray("completed");
    assertTrue(completed.getJSONObject(0).getBoolean("skipped"));
  }

  @Test
  @DisplayName("inside a forEach, when is evaluated per item")
  void whenPerItem() throws Exception {
    JSONObject each = step("line", "etendo_create", obj().put("p", "$item.p")).put("forEach",
        new JSONArray().put(obj().put("p", "A").put("q", 1)).put(obj().put("p", "B").put("q", 9))
            .put(obj().put("p", "C").put("q", 7))).put("when",
        obj().put("$item.q", obj().put("gte", 5)));
    JSONObject result = run(steps(each), numbering());

    assertFalse(result.optBoolean("isError", false), result.toString());
    assertEquals(2, calls.size());
    assertEquals("B", calls.get(0).getString("p"));
    assertEquals("C", calls.get(1).getString("p"));
  }

  @Test
  @DisplayName("inside when, a path the result does not have is null: create-if-missing works on an empty list")
  void whenOnMissingPathIsNull() throws Exception {
    int[] next = { 0 };
    JSONObject[] replies = { answer(new JSONArray()), created("NEW") };
    JSONObject result = run(steps(
        step("find", "etendo_list", obj()),
        step("create", "etendo_create", obj()).put("when",
            obj().put("$ref:find.data[0].id", JSONObject.NULL)),
        step("skip", "etendo_update", obj()).put("when",
            obj().put("$ref:find.data[0].id", obj().put("gte", "A")))),
        runner(args -> replies[next[0]++]));

    assertFalse(result.optBoolean("isError", false), result.toString());
    assertEquals(List.of("etendo_list", "commit", "etendo_create", "commit"), events);
    assertTrue(bodyOf(result).getJSONArray("steps").getJSONObject(2).getBoolean("skipped"));
  }

  @Test
  @DisplayName("a wrong when operator is refused before anything runs, naming the valid ones")
  void unknownWhenOperatorRefused() throws Exception {
    JSONObject result = run(steps(step("a", "etendo_create", obj())
        .put("when", obj().put("$param.x", obj().put("neq", 1)))).put("params",
            obj().put("x", 1)), numbering());

    assertTrue(result.getBoolean("isError"));
    assertTrue(events.isEmpty());
    assertTrue(bodyOf(result).getString("detail").contains("gte"));
  }

  // ── return, params ───────────────────────────────────────────────────

  @Test
  @DisplayName("return answers only the projected values and the step summaries, not the step bodies")
  void returnProjection() throws Exception {
    JSONObject result = run(steps(step("so", "etendo_create", obj())).put("return",
        obj().put("orderId", "$ref:so").put("who", "$param.who")).put("params",
            obj().put("who", "ana")), numbering());

    assertFalse(result.optBoolean("isError", false), result.toString());
    JSONObject body = bodyOf(result);
    assertEquals("R1", body.getJSONObject("result").getString("orderId"));
    assertEquals("ana", body.getJSONObject("result").getString("who"));
    assertFalse(body.has("results"));
    assertEquals("so", body.getJSONArray("steps").getJSONObject(0).getString("id"));
  }

  @Test
  @DisplayName("a $param that is not sent, or one sent and unused, is refused before anything runs")
  void paramMismatchRefused() throws Exception {
    JSONObject undeclared = run(steps(step("a", "etendo_create", obj().put("x", "$param.x"))),
        numbering());
    JSONObject unused = run(steps(step("a", "etendo_create", obj())).put("params",
        obj().put("x", 1)), numbering());

    assertTrue(undeclared.getBoolean("isError"));
    assertTrue(unused.getBoolean("isError"));
    assertTrue(events.isEmpty());
  }

  // ── plan and confirm ─────────────────────────────────────────────────

  private static JSONObject irreversible() throws Exception {
    return steps(step("so", "etendo_create", obj()), step("done", "etendo_action",
        obj().put("id", "$ref:so")));
  }

  @Test
  @DisplayName("the plan counts a $param list by its length, not by the forEach cap")
  void planCountsParamList() throws Exception {
    JSONObject flow = steps(step("c", "etendo_create", obj().put("p", "$item"))
        .put("forEach", "$param.products")).put("params",
        obj().put("products", new JSONArray().put("a").put("b").put("c"))).put("mode", "plan");

    JSONObject plan = bodyOf(run(flow, numbering()));

    assertEquals(3, plan.getInt("writes"));
    assertEquals(3, plan.getInt("maxCalls"));
    assertEquals(3, plan.getJSONArray("steps").getJSONObject(0).getInt("maxCalls"));
  }

  @Test
  @DisplayName("a confirmed run routes a delete and an email with their own arguments")
  void confirmedRunRoutesDeleteAndEmail() throws Exception {
    JSONObject flow = steps(
        step("del", "etendo_delete", obj().put("spec", "sales-order").put("id", "X1")),
        step("mail", "etendo_send_document_email", obj().put("spec", "sales-order").put("id", "X2")));
    String confirm = bodyOf(run(flow, numbering())).getString("confirm");
    assertTrue(events.isEmpty());

    JSONObject ok = run(flow.put("mode", "run").put("confirm", confirm), numbering());

    assertFalse(ok.optBoolean("isError", false), ok.toString());
    assertEquals(List.of("etendo_delete", "commit", "etendo_send_document_email", "commit"), events);
    assertEquals("X1", calls.get(0).getString("id"));
    assertEquals("X2", calls.get(1).getString("id"));
  }

  @Test
  @DisplayName("the flag is evaluated for the request account and reads false when evaluation fails")
  void flagEvaluatesPerAccount() {
    try (MockedStatic<GoAccountResolver> accounts = mockStatic(GoAccountResolver.class);
        MockedStatic<GoFeatureFlags> flags = mockStatic(GoFeatureFlags.class)) {
      accounts.when(GoAccountResolver::currentAccountEmail).thenReturn("on@example.com");
      flags.when(() -> GoFeatureFlags.isEnabled(eq(GoFeatureFlags.FLAG_MCP_BATCH_STEPS), any()))
          .thenReturn(false);
      flags.when(() -> GoFeatureFlags.isEnabled(eq(GoFeatureFlags.FLAG_MCP_BATCH_STEPS),
          argThat(ctx -> ctx != null && "on@example.com".equals(ctx.getTargetingKey()))))
          .thenReturn(true);
      assertTrue(McpBatchStepsFlag.isEnabled());

      accounts.when(GoAccountResolver::currentAccountEmail).thenReturn("off@example.com");
      assertFalse(McpBatchStepsFlag.isEnabled());

      flags.when(() -> GoFeatureFlags.isEnabled(eq(GoFeatureFlags.FLAG_MCP_BATCH_STEPS), any()))
          .thenThrow(new IllegalStateException("control plane down"));
      assertFalse(McpBatchStepsFlag.isEnabled());
    }
  }

  @Test
  @DisplayName("a flow with an irreversible step runs nothing and returns a plan with confirm")
  void irreversibleFlowIsPlannedFirst() throws Exception {
    JSONObject result = run(irreversible(), numbering());

    assertFalse(result.optBoolean("isError", false), result.toString());
    assertTrue(events.isEmpty());
    JSONObject plan = bodyOf(result);
    assertFalse(plan.getBoolean("ran"));
    assertEquals(2, plan.getInt("writes"));
    assertEquals("done", plan.getJSONArray("irreversible").getString(0));
    assertTrue(plan.getString("confirm").length() == 64);
  }

  @Test
  @DisplayName("mode run with the confirm of the plan runs it; a different plan or no confirm is refused")
  void confirmHandshake() throws Exception {
    String confirm = bodyOf(run(irreversible(), numbering())).getString("confirm");

    JSONObject wrong = run(irreversible().put("mode", "run").put("confirm", "0".repeat(64)),
        numbering());
    JSONObject missing = run(irreversible().put("mode", "run"), numbering());
    JSONObject changed = run(steps(step("so", "etendo_create", obj().put("x", 1)),
        step("done", "etendo_action", obj().put("id", "$ref:so"))).put("mode", "run")
        .put("confirm", confirm), numbering());

    assertTrue(wrong.getBoolean("isError"));
    assertTrue(missing.getBoolean("isError"));
    assertTrue(changed.getBoolean("isError"));
    assertTrue(bodyOf(missing).getString("detail").contains("confirm"));
    assertTrue(events.isEmpty());

    JSONObject ok = run(irreversible().put("mode", "run").put("confirm", confirm), numbering());
    assertFalse(ok.optBoolean("isError", false), ok.toString());
    assertEquals(List.of("etendo_create", "commit", "etendo_action", "commit"), events);
  }

  @Test
  @DisplayName("the confirm does not depend on the order of keys, and changes with the params")
  void planHashIsCanonical() throws Exception {
    JSONObject a = new JSONObject("{\"b\":1,\"a\":2}");
    JSONObject b = new JSONObject("{\"a\":2,\"b\":1}");

    assertEquals(McpBatchSteps.planHash(a, null, null), McpBatchSteps.planHash(b, null, null));
    assertNotEquals(McpBatchSteps.planHash(a, null, null),
        McpBatchSteps.planHash(a, obj().put("x", 1), null));
  }

  @Test
  @DisplayName("a flow of reversible steps runs at once, and mode plan only plans it")
  void reversibleFlowRunsAtOnce() throws Exception {
    JSONObject flow = steps(step("so", "etendo_create", obj()));

    JSONObject planned = run(flow.put("mode", "plan"), numbering());
    assertTrue(events.isEmpty());
    assertFalse(bodyOf(planned).has("confirm"));

    JSONObject ran = run(steps(step("so", "etendo_create", obj())), numbering());
    assertFalse(ran.optBoolean("isError", false), ran.toString());
    assertEquals(List.of("etendo_create", "commit"), events);
  }

  @Test
  @DisplayName("the static check refuses a step before anything runs, naming the step")
  void checkerRefusesBeforeRunning() throws Exception {
    JSONObject result = McpBatchSteps.route(steps(step("so", "etendo_create", obj()),
        step("del", "etendo_delete", obj())), numbering(), (tool, args) -> {
          if ("etendo_delete".equals(tool)) {
            throw new SecurityException("requires scope 'etendo:delete'");
          }
        });

    assertTrue(result.getBoolean("isError"));
    assertTrue(events.isEmpty());
    assertTrue(bodyOf(result).getString("detail").contains("del"));
  }

  // ── the failure answer ───────────────────────────────────────────────

  @Test
  @DisplayName("a failing middle step reports failedAt, completed and pending, and later steps do not run")
  void middleStepFails() throws Exception {
    int[] next = { 0 };
    JSONObject[] replies = { created("A"), McpToolRouter.wrapAsErrorContent(obj()
        .put("status", 404).put("error", "not_found").put("detail", "no such record")) };
    JSONObject result = run(steps(
        step("a", "etendo_create", obj()),
        step("b", "etendo_get", obj()),
        step("c", "etendo_create", obj())), runner(args -> replies[next[0]++]));

    assertTrue(result.getBoolean("isError"));
    JSONObject body = bodyOf(result);
    assertEquals("b", body.getJSONObject("failedAt").getString("id"));
    assertEquals("not_found", body.getString("error"));
    assertEquals("A", body.getJSONArray("completed").getJSONObject(0).getString("recordId"));
    assertEquals("c", body.getJSONArray("pending").getString(0));
    assertNotNull(body.getString("pipelineId"));
    assertEquals(2, calls.size());
  }

  // ── the form itself ──────────────────────────────────────────────────

  @Test
  @DisplayName("operations-form options sent with steps are refused")
  void operationsOptionsRefused() throws Exception {
    for (String key : List.of("operations", BatchJobService.PARAM_ASYNC,
        BatchService.PARAM_ONLY_RETURN_IDS, BatchService.PARAM_SKIP_REDUNDANT_CALLOUTS)) {
      JSONObject result = run(steps(step("a", "etendo_create", obj())).put(key,
          key.equals("operations") ? new JSONArray() : (Object) Boolean.FALSE), numbering());

      assertTrue(result.getBoolean("isError"), key);
      assertTrue(bodyOf(result).getString("detail").contains(key), key);
    }
    assertTrue(events.isEmpty());
  }

  @Test
  @DisplayName("more than the maximum steps, an unknown step key and a $item outside a forEach are refused")
  void shapeRefusals() throws Exception {
    JSONObject[] many = new JSONObject[McpBatchSteps.MAX_STEPS + 1];
    for (int i = 0; i < many.length; i++) {
      many[i] = step("s" + i, "etendo_get", obj());
    }
    assertTrue(run(steps(many), numbering()).getBoolean("isError"));
    assertTrue(run(steps(step("a", "etendo_get", obj()).put("loop", true)), numbering())
        .getBoolean("isError"));
    assertTrue(run(steps(step("a", "etendo_get", obj().put("x", "$item.id"))), numbering())
        .getBoolean("isError"));
    assertTrue(events.isEmpty());
  }
}
