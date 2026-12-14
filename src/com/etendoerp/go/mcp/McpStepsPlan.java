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
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

/**
 * What a flow of steps is checked against before anything runs, and the plan an agent reviews
 * before an irreversible step: shared by {@code etendo_routine} (ETP-6621) and the {@code steps}
 * form of {@code etendo_batch} (ETP-6567).
 *
 * <p>The confirmation is stateless: a plan carries {@code confirm}, a SHA-256 of the canonical
 * steps, parameters and {@code return} of the call; the same call sent back with that value runs.
 * The token proves the call repeats the plan that was announced, not who asked for it: a client
 * able to compute it could skip the plan answer.</p>
 */
final class McpStepsPlan {

  /**
   * Steps that cannot be undone by the same flow: a delete, an email and an action (it commits on
   * its own and may post, void or close). A flow with one of them is planned first.
   */
  // follow-up: Per-action reversibility for the etendo_routine plan-then-confirm
  static final Set<String> IRREVERSIBLE = Set.of(McpConstants.TOOL_NEO_DELETE,
      McpConstants.TOOL_NEO_SEND_DOCUMENT_EMAIL, McpConstants.TOOL_NEO_ACTION);

  /** Steps that write: counted in the plan so the write budget is known before running. */
  private static final Set<String> WRITES = Set.of(McpConstants.TOOL_NEO_CREATE,
      McpConstants.TOOL_NEO_UPDATE, McpConstants.TOOL_NEO_DELETE, McpConstants.TOOL_NEO_ACTION,
      McpConstants.TOOL_NEO_SEND_DOCUMENT_EMAIL);

  static final String KEY_CONFIRM = "confirm";
  static final String KEY_IRREVERSIBLE = "irreversible";

  /** {@link #exactCalls} of a step whose call count depends on the result of an earlier step. */
  private static final int UNKNOWN = -1;

  private McpStepsPlan() {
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

  /** @return the ids of the steps that cannot be undone, in order */
  static List<String> irreversibleSteps(List<McpRoutineSteps.Step> steps) {
    List<String> ids = new ArrayList<>();
    for (McpRoutineSteps.Step step : steps) {
      if (IRREVERSIBLE.contains(step.tool)) {
        ids.add(step.id);
      }
    }
    return ids;
  }

  /**
   * Runs the static check on every step, naming the step that is refused.
   *
   * @param checker the check, or {@code null} for none
   * @throws McpRoutineSteps.Refusal for the first step the caller may not run
   */
  static void checkSteps(List<McpRoutineSteps.Step> steps, StepChecker checker,
      McpRoutineSteps.Profile profile) throws McpRoutineSteps.Refusal {
    if (checker == null) {
      return;
    }
    for (McpRoutineSteps.Step step : steps) {
      try {
        checker.check(step.tool, step.args);
      } catch (Exception e) {
        throw McpRoutineSteps.refusal(profile, McpRoutineSteps.FIELD_STEPS, "Step '" + step.id
            + "' (" + step.tool + ") is not allowed: " + e.getMessage() + ". Nothing was run.");
      }
    }
  }

  /**
   * Refuses, before anything runs (and before a plan), a flow the caps are certain to stop half
   * way: a literal or {@code $param} {@code forEach} longer than
   * {@link McpRoutineSteps#MAX_FOR_EACH_ITEMS}, or more than {@link McpRoutineSteps#MAX_CALLS}
   * tool calls known from the call alone. A known {@code forEach} counts whole even with a
   * {@code when} (the engine reserves the whole list before its first iteration); a single step
   * with a {@code when} may be skipped and a {@code $ref} list is unknown, so neither counts. The
   * engine still enforces both caps while running.
   *
   * @param values the parameter values of the call
   */
  static void checkBudget(List<McpRoutineSteps.Step> steps, Map<String, Object> values,
      McpRoutineSteps.Profile profile) throws McpRoutineSteps.Refusal {
    int certain = 0;
    for (McpRoutineSteps.Step step : steps) {
      int exact = exactCalls(step, values);
      if (step.forEach != null && exact > McpRoutineSteps.MAX_FOR_EACH_ITEMS) {
        throw McpRoutineSteps.refusal(profile, McpRoutineSteps.FIELD_STEPS, "Step '" + step.id
            + "': 'forEach' has " + exact + " items and the maximum is "
            + McpRoutineSteps.MAX_FOR_EACH_ITEMS + ". Nothing was run; " + VOLUMES);
      }
      if (exact != UNKNOWN && (step.forEach != null || step.when == null)) {
        certain += exact;
      }
    }
    if (certain > McpRoutineSteps.MAX_CALLS) {
      throw McpRoutineSteps.refusal(profile, McpRoutineSteps.FIELD_STEPS, "These steps make "
          + certain + " tool calls and the maximum is " + McpRoutineSteps.MAX_CALLS
          + " per call. Nothing was run; split the flow, or " + VOLUMES);
    }
  }

  private static final String VOLUMES = "use etendo_batch 'operations' for many records of one "
      + "kind.";

  /**
   * The plan of a flow: every step with whether it writes, whether it can be undone and how many
   * tool calls it may make, plus the totals. The caller adds {@code confirm} and its hint.
   *
   * @param irreversible the ids of the steps that cannot be undone
   * @param values       the parameter values of the call
   * @return {ok:true, ran:false, steps, writes, maxCalls, irreversible}
   */
  static JSONObject plan(List<McpRoutineSteps.Step> steps, List<String> irreversible,
      Map<String, Object> values) {
    try {
      JSONArray described = new JSONArray();
      int writes = 0;
      int maxCalls = 0;
      for (McpRoutineSteps.Step step : steps) {
        boolean write = WRITES.contains(step.tool);
        int exact = exactCalls(step, values);
        int calls = exact == UNKNOWN ? McpRoutineSteps.MAX_FOR_EACH_ITEMS : exact;
        maxCalls += calls;
        writes += write ? calls : 0;
        JSONObject entry = new JSONObject();
        entry.put(McpRoutineSteps.STEP_ID, step.id);
        entry.put(McpRoutineSteps.STEP_TOOL, step.tool);
        entry.put("write", write);
        entry.put(KEY_IRREVERSIBLE, IRREVERSIBLE.contains(step.tool));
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
      body.put("ran", false);
      body.put(McpRoutineSteps.FIELD_STEPS, described);
      body.put("writes", writes);
      body.put("maxCalls", maxCalls);
      body.put(KEY_IRREVERSIBLE, new JSONArray(irreversible));
      return body;
    } catch (JSONException e) {
      throw new McpToolException("Error building the plan", e);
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
      Object list = values.get(
          ((String) step.forEach).substring(McpRoutineSteps.PARAM_PREFIX.length()));
      if (list instanceof JSONArray) {
        return ((JSONArray) list).length();
      }
    }
    return UNKNOWN;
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
}
