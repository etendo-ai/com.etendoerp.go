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

import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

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
 * <p>The checks before running, the plan and the stateless confirm token are
 * {@link McpStepsPlan}, shared with {@code etendo_routine}: a plan carries {@code confirm} and
 * {@code mode:"run"} with the same steps, {@code params}, {@code return} and that {@code confirm}
 * executes it.</p>
 */
final class McpBatchSteps {

  static final String PARAM_STEPS = "steps";
  static final String PARAM_PARAMS = "params";
  static final String PARAM_RETURN = "return";
  static final String PARAM_MODE = "mode";
  static final String PARAM_CONFIRM = McpStepsPlan.KEY_CONFIRM;
  static final String MODE_PLAN = "plan";
  static final String MODE_RUN = "run";
  static final List<String> MODES = List.of(MODE_PLAN, MODE_RUN);

  /** The arguments that belong to the {@code operations} form only. */
  private static final List<String> OPERATIONS_FORM = List.of("operations",
      BatchService.PARAM_ONLY_RETURN_IDS, BatchService.PARAM_SKIP_REDUNDANT_CALLOUTS,
      BatchJobService.PARAM_ASYNC);

  // The caps keep the call synchronous: larger volumes keep using the 'operations' form, which
  // runs as a background job.
  static final int MAX_STEPS = McpRoutineSteps.MAX_STEPS;
  static final int MAX_FOR_EACH_ITEMS = McpRoutineSteps.MAX_FOR_EACH_ITEMS;
  static final int MAX_CALLS = McpRoutineSteps.MAX_CALLS;

  private static final String KEY_HINT = McpConstants.KEY_HINT;

  private McpBatchSteps() {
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
      McpStepsPlan.StepChecker checker) {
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
      McpStepsPlan.StepChecker checker) throws McpRoutineSteps.Refusal, StepsFailed {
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
    List<String> irreversible = McpStepsPlan.irreversibleSteps(steps);
    String hash = McpStepsPlan.planHash(args.opt(PARAM_STEPS), args.opt(PARAM_PARAMS),
        args.opt(PARAM_RETURN));
    McpStepsPlan.checkSteps(steps, checker, McpRoutineSteps.BATCH);
    McpStepsPlan.checkBudget(steps, values, McpRoutineSteps.BATCH);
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

  // ── Plan ────────────────────────────────────────────────────────────────

  private static JSONObject plan(List<McpRoutineSteps.Step> steps, List<String> irreversible,
      String hash, Map<String, Object> values) {
    JSONObject body = McpStepsPlan.plan(steps, irreversible, values);
    try {
      body.put(PARAM_MODE, MODE_PLAN);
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

  private static McpRoutineSteps.Refusal refusal(String field, String detail) {
    return McpRoutineSteps.refusal(McpRoutineSteps.BATCH, field, detail);
  }
}
