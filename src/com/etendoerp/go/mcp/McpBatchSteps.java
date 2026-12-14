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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.schemaforge.BatchJobService;
import com.etendoerp.go.schemaforge.BatchService;

/**
 * The {@code steps} form of {@code etendo_batch} (ETP-6567, etendo-ai#51 part A): any MCP verb as a
 * step, with {@code $ref}, {@code [*]}, {@code $item}, {@code $param}, {@code forEach},
 * {@code when}, a {@code return} projection and a plan-then-confirm handshake when the flow has an
 * irreversible step.
 *
 * <p>Running is {@link McpRoutineSteps} with {@link McpRoutineSteps#BATCH}: every step is an
 * ordinary tool call through the router, so scopes, spec access, the unknown-argument guard, hooks
 * and error envelopes are the ones of a separate call. This class owns the top-level contract of
 * the call and the dry-run. It is <b>not atomic</b> (an action or an email commits by itself): each
 * step commits when it succeeds and the first failure stops the call. The {@code operations} form
 * of the tool, which is atomic and create-only, is not touched by this class.</p>
 *
 * <p>The handshake is stateless: the answer of a plan carries {@code confirm}, a SHA-256 of the
 * canonical {@code steps}, {@code params} and {@code return}; {@code mode:"run"} with the same plan
 * and that {@code confirm} executes it. The token proves the call repeats the plan that was
 * announced, not who asked for it: a client able to compute it could skip the plan answer.</p>
 */
final class McpBatchSteps {

  static final String PARAM_STEPS = "steps";
  static final String PARAM_PARAMS = "params";
  static final String PARAM_RETURN = "return";
  static final String PARAM_MODE = "mode";
  static final String PARAM_CONFIRM = "confirm";
  static final String MODE_PLAN = "plan";
  static final String MODE_RUN = "run";
  static final List<String> MODES = List.of(MODE_PLAN, MODE_RUN);

  /**
   * Steps that cannot be undone by the same flow: a delete, an email and an action (it commits on
   * its own and may post, void or close). A flow with one of them is planned first.
   */
  // follow-up: Per-action reversibility for the batch dry-run
  static final Set<String> IRREVERSIBLE = Set.of(McpConstants.TOOL_NEO_DELETE,
      McpConstants.TOOL_NEO_SEND_DOCUMENT_EMAIL, McpConstants.TOOL_NEO_ACTION);

  /** Steps that write: counted in the plan so the write budget is known before running. */
  private static final Set<String> WRITES = Set.of(McpConstants.TOOL_NEO_CREATE,
      McpConstants.TOOL_NEO_UPDATE, McpConstants.TOOL_NEO_DELETE, McpConstants.TOOL_NEO_ACTION,
      McpConstants.TOOL_NEO_SEND_DOCUMENT_EMAIL);

  /** The arguments that belong to the {@code operations} form only. */
  private static final List<String> OPERATIONS_FORM = List.of("operations",
      BatchService.PARAM_ONLY_RETURN_IDS, BatchService.PARAM_SKIP_REDUNDANT_CALLOUTS,
      BatchJobService.PARAM_ASYNC);

  // The caps keep the call synchronous: larger volumes keep using the 'operations' form, which
  // runs as a background job. follow-up: Asynchronous mode for etendo_batch steps
  static final int MAX_STEPS = McpRoutineSteps.MAX_STEPS;
  static final int MAX_FOR_EACH_ITEMS = McpRoutineSteps.MAX_FOR_EACH_ITEMS;
  static final int MAX_CALLS = McpRoutineSteps.MAX_CALLS;
  /** {@link #exactCalls} of a step whose call count depends on the result of an earlier step. */
  private static final int UNKNOWN = -1;

  private static final String KEY_HINT = McpConstants.KEY_HINT;

  private McpBatchSteps() {
  }

  /**
   * A check of a step that needs no data: the caller's scope for its tool and access to its spec.
   * Run on every step before anything runs, so a refusal is the plan's, not a half-done flow's.
   */
  @FunctionalInterface
  interface StepChecker {

    /**
     * @param tool the step's tool
     * @param args the step's arguments as written (references not resolved)
     * @throws Exception when the caller may not make that call
     */
    void check(String tool, JSONObject args) throws Exception; // NOSONAR java:S112
  }

  /**
   * Handles one {@code etendo_batch} call that carries {@code steps}.
   *
   * @param args    the tool arguments
   * @param runner  the router, one tool call per step
   * @param checker the static check of a step (scope, spec access)
   * @return the MCP content: the plan, the result or the refusal
   */
  static JSONObject route(JSONObject args, McpRoutineSteps.StepRunner runner,
      StepChecker checker) {
    try {
      return McpToolRouter.wrapAsTextContent(handle(args, runner, checker));
    } catch (McpRoutineSteps.Refusal refused) {
      return McpToolRouter.wrapAsErrorContent(refused.body());
    } catch (StepsFailed failed) {
      return McpToolRouter.wrapAsErrorContent(failed.body);
    }
  }

  /**
   * The refusal of a call that has no {@code steps} but carries a key only the steps form reads
   * ({@code params}, {@code return}, {@code mode}, {@code confirm}). Without it the operations form
   * would drop the key and write for real, e.g. {@code operations} plus {@code mode:"plan"}.
   *
   * @param args the tool arguments of a call without {@code steps}
   * @return the error content, or {@code null} when no such key is present
   */
  static JSONObject rejectStepsOnlyKeys(JSONObject args) {
    for (String key : List.of(PARAM_PARAMS, PARAM_RETURN, PARAM_MODE, PARAM_CONFIRM)) {
      if (args.has(key)) {
        return McpToolRouter.wrapAsErrorContent(refusal(key, "'" + key + "' belongs to the "
            + "'steps' form and the 'operations' form would ignore it. Send 'steps' (see the "
            + "tool description) or remove it.").body());
      }
    }
    return null;
  }

  /** A run that stopped at a failing step; its body is the failure answer. */
  private static final class StepsFailed extends Exception {
    private static final long serialVersionUID = 1L;
    private final transient JSONObject body;

    StepsFailed(JSONObject body) {
      super("batch step failed");
      this.body = body;
    }
  }

  private static JSONObject handle(JSONObject args, McpRoutineSteps.StepRunner runner,
      StepChecker checker) throws McpRoutineSteps.Refusal, StepsFailed {
    for (String key : OPERATIONS_FORM) {
      if (args.has(key)) {
        throw refusal(key, "'" + key + "' belongs to the 'operations' form and cannot be sent with "
            + "'steps'. Use one form per call.");
      }
    }
    Map<String, Object> values = new HashMap<>();
    Set<String> declared = declaredParams(args.opt(PARAM_PARAMS), values);
    Set<String> used = new HashSet<>();
    List<McpRoutineSteps.Step> steps = McpRoutineSteps.parse(args.opt(PARAM_STEPS), declared, used,
        McpRoutineSteps.BATCH);
    JSONObject returnSpec = null;
    if (args.has(PARAM_RETURN)) {
      McpRoutineSteps.checkReturn(args.opt(PARAM_RETURN), steps, declared, used,
          McpRoutineSteps.BATCH);
      returnSpec = args.optJSONObject(PARAM_RETURN);
    }
    Set<String> unused = new TreeSet<>(declared);
    unused.removeAll(used);
    if (!unused.isEmpty()) {
      throw refusal(PARAM_PARAMS, "Parameter(s) " + unused + " are sent in 'params' but no step "
          + "uses them as $param.<name>.");
    }
    String mode = mode(args);
    List<String> irreversible = irreversibleSteps(steps);
    String hash = planHash(args.opt(PARAM_STEPS), args.opt(PARAM_PARAMS), args.opt(PARAM_RETURN));
    checkSteps(steps, checker);
    checkBudget(steps, values);
    if (MODE_PLAN.equals(mode) || (mode == null && !irreversible.isEmpty())) {
      return plan(steps, irreversible, hash, values);
    }
    if (MODE_RUN.equals(mode) && !irreversible.isEmpty()
        && !hash.equals(args.optString(PARAM_CONFIRM, null))) {
      throw refusal(PARAM_CONFIRM, "These steps are irreversible (" + irreversible + "): to run "
          + "them send mode:'run' with 'confirm' set to the value a plan answer returned for "
          + "exactly these steps, params and return. Send the call without 'mode' to get it.");
    }
    McpRoutineSteps.Outcome outcome = McpRoutineSteps.run(steps, values, runner,
        McpRoutineSteps.BATCH, UUID.randomUUID().toString(), returnSpec);
    if (!outcome.ok) {
      throw new StepsFailed(outcome.body);
    }
    return outcome.body;
  }

  private static String mode(JSONObject args) throws McpRoutineSteps.Refusal {
    if (!args.has(PARAM_MODE)) {
      if (args.has(PARAM_CONFIRM)) {
        throw refusal(PARAM_CONFIRM, "'confirm' goes with mode:'run'.");
      }
      return null;
    }
    String mode = args.optString(PARAM_MODE, null);
    if (mode == null || !MODES.contains(mode)) {
      throw refusal(PARAM_MODE, "'mode' must be one of " + MODES + ".");
    }
    return mode;
  }

  private static Set<String> declaredParams(Object raw, Map<String, Object> values)
      throws McpRoutineSteps.Refusal {
    if (raw == null) {
      return Set.of();
    }
    if (!(raw instanceof JSONObject)) {
      throw refusal(PARAM_PARAMS, "'params' must be an object {<name>: value}.");
    }
    JSONObject object = (JSONObject) raw;
    Iterator<?> keys = object.keys();
    while (keys.hasNext()) {
      String key = String.valueOf(keys.next());
      values.put(key, object.opt(key));
    }
    return new HashSet<>(values.keySet());
  }

  private static List<String> irreversibleSteps(List<McpRoutineSteps.Step> steps) {
    List<String> ids = new ArrayList<>();
    for (McpRoutineSteps.Step step : steps) {
      if (IRREVERSIBLE.contains(step.tool)) {
        ids.add(step.id);
      }
    }
    return ids;
  }

  /** Runs the static check on every step, naming the step that is refused. */
  private static void checkSteps(List<McpRoutineSteps.Step> steps, StepChecker checker)
      throws McpRoutineSteps.Refusal {
    if (checker == null) {
      return;
    }
    for (McpRoutineSteps.Step step : steps) {
      try {
        checker.check(step.tool, step.args);
      } catch (Exception e) {
        throw refusal(PARAM_STEPS, "Step '" + step.id + "' (" + step.tool + ") is not allowed: "
            + e.getMessage() + ". Nothing was run.");
      }
    }
  }

  // ── Plan ────────────────────────────────────────────────────────────────

  private static JSONObject plan(List<McpRoutineSteps.Step> steps, List<String> irreversible,
      String hash, Map<String, Object> values) {
    try {
      JSONArray described = new JSONArray();
      int writes = 0;
      int maxCalls = 0;
      for (McpRoutineSteps.Step step : steps) {
        boolean write = WRITES.contains(step.tool);
        int exact = exactCalls(step, values);
        int calls = exact == UNKNOWN ? MAX_FOR_EACH_ITEMS : exact;
        maxCalls += calls;
        writes += write ? calls : 0;
        JSONObject entry = new JSONObject();
        entry.put(McpRoutineSteps.STEP_ID, step.id);
        entry.put(McpRoutineSteps.STEP_TOOL, step.tool);
        entry.put("write", write);
        entry.put("irreversible", IRREVERSIBLE.contains(step.tool));
        if (step.forEach != null) {
          entry.put(McpRoutineSteps.STEP_FOR_EACH, step.forEach instanceof JSONArray
              ? ((JSONArray) step.forEach).length() + " item(s)" : step.forEach);
        }
        if (step.when != null) {
          entry.put(McpRoutineSteps.STEP_WHEN, step.when);
        }
        entry.put("maxCalls", calls);
        described.put(entry);
      }
      JSONObject body = new JSONObject();
      body.put(McpRoutineSteps.KEY_OK, true);
      body.put(PARAM_MODE, MODE_PLAN);
      body.put("ran", false);
      body.put(PARAM_STEPS, described);
      body.put("writes", writes);
      body.put("maxCalls", maxCalls);
      body.put("irreversible", new JSONArray(irreversible));
      if (irreversible.isEmpty()) {
        body.put(KEY_HINT, "Nothing was run. Send the same call with mode:'run' (or without "
            + "'mode') to run it.");
      } else {
        body.put(PARAM_CONFIRM, hash);
        body.put(KEY_HINT, "Nothing was run: the steps " + irreversible + " cannot be undone. "
            + "Review the plan, then send the SAME steps, params and return with mode:'run' and "
            + "confirm:'" + hash + "'. Any change to them needs a new plan.");
      }
      return body;
    } catch (JSONException e) {
      throw new McpToolException("Error building the batch plan", e);
    }
  }

  /**
   * Tool calls a step makes when the call alone says how many: one, or one per item of a literal
   * or {@code $param} list. A {@code $ref} list is known only once its step has run.
   *
   * @return the count, or {@link #UNKNOWN}
   */
  private static int exactCalls(McpRoutineSteps.Step step, Map<String, Object> values) {
    if (step.forEach == null) {
      return 1;
    }
    if (step.forEach instanceof JSONArray) {
      return ((JSONArray) step.forEach).length();
    }
    if (step.forEach instanceof String
        && ((String) step.forEach).startsWith(McpRoutineSteps.PARAM_PREFIX)) {
      Object list = values.get(((String) step.forEach).substring(McpRoutineSteps.PARAM_PREFIX.length()));
      if (list instanceof JSONArray) {
        return ((JSONArray) list).length();
      }
    }
    return UNKNOWN;
  }

  /**
   * Refuses, before anything runs (and before a plan), a flow the caps are certain to stop half
   * way: a literal or {@code $param} {@code forEach} longer than {@link #MAX_FOR_EACH_ITEMS}, or
   * more than {@link #MAX_CALLS} tool calls known from the call alone. A known {@code forEach}
   * counts whole even with a {@code when} (the engine reserves the whole list before its first
   * iteration); a single step with a {@code when} may be skipped and a {@code $ref} list is
   * unknown, so neither counts. The engine still enforces both caps while running.
   */
  private static void checkBudget(List<McpRoutineSteps.Step> steps, Map<String, Object> values)
      throws McpRoutineSteps.Refusal {
    int certain = 0;
    for (McpRoutineSteps.Step step : steps) {
      int exact = exactCalls(step, values);
      if (step.forEach != null && exact > MAX_FOR_EACH_ITEMS) {
        throw refusal(PARAM_STEPS, "Step '" + step.id + "': 'forEach' has " + exact + " items and "
            + "the maximum is " + MAX_FOR_EACH_ITEMS + ". Nothing was run; use the 'operations' "
            + "form for volumes.");
      }
      if (exact != UNKNOWN && (step.forEach != null || step.when == null)) {
        certain += exact;
      }
    }
    if (certain > MAX_CALLS) {
      throw refusal(PARAM_STEPS, "These steps make " + certain + " tool calls and the maximum is "
          + MAX_CALLS + " per call. Nothing was run; split the flow or use the 'operations' form "
          + "for volumes.");
    }
  }

  // ── Confirm token ───────────────────────────────────────────────────────

  /** @return the SHA-256, in hex, of the canonical (sorted keys) JSON of the call's plan */
  static String planHash(Object steps, Object params, Object returnSpec) {
    StringBuilder canonical = new StringBuilder();
    canonical.append("{\"steps\":");
    canonical(steps, canonical);
    canonical.append(",\"params\":");
    canonical(params, canonical);
    canonical.append(",\"return\":");
    canonical(returnSpec, canonical);
    canonical.append('}');
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256")
          .digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
      StringBuilder hex = new StringBuilder();
      for (byte b : digest) {
        hex.append(String.format("%02x", b));
      }
      return hex.toString();
    } catch (NoSuchAlgorithmException e) {
      throw new McpToolException("SHA-256 is not available", e);
    }
  }

  private static void canonical(Object value, StringBuilder out) {
    if (value instanceof JSONObject) {
      canonicalObject((JSONObject) value, out);
    } else if (value instanceof JSONArray) {
      canonicalArray((JSONArray) value, out);
    } else if (value == null || value == JSONObject.NULL) {
      out.append("null");
    } else if (value instanceof String) {
      out.append(JSONObject.quote((String) value));
    } else {
      out.append(value);
    }
  }

  private static void canonicalObject(JSONObject object, StringBuilder out) {
    TreeSet<String> keys = new TreeSet<>();
    Iterator<?> it = object.keys();
    while (it.hasNext()) {
      keys.add(String.valueOf(it.next()));
    }
    out.append('{');
    for (String key : keys) {
      if (out.charAt(out.length() - 1) != '{') {
        out.append(',');
      }
      out.append(JSONObject.quote(key)).append(':');
      canonical(object.opt(key), out);
    }
    out.append('}');
  }

  private static void canonicalArray(JSONArray array, StringBuilder out) {
    out.append('[');
    for (int i = 0; i < array.length(); i++) {
      if (i > 0) {
        out.append(',');
      }
      canonical(array.opt(i), out);
    }
    out.append(']');
  }

  private static McpRoutineSteps.Refusal refusal(String field, String detail) {
    return McpRoutineSteps.refusal(McpRoutineSteps.BATCH, field, detail);
  }
}
