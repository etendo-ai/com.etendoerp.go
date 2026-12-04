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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

/**
 * The step engine of {@code etendo_routine} (ETP-6236): validating a list of steps and running it.
 *
 * <p>It owns no business logic. Every step is an ordinary tool call that goes through the router
 * ({@link StepRunner}, which is {@code McpToolRouter#route}), so the unknown-argument guard, the
 * scope check, the spec access check, the handlers and their error envelopes are the very ones a
 * separate call would get. What this class owns is what is new: the shape of the steps, the
 * {@code $ref} and {@code $param} substitution, ending each step's transaction and reporting.</p>
 *
 * <p><b>Not atomic, on purpose.</b> A document action commits by itself, so an all-or-nothing
 * routine cannot be promised. Each step commits when it succeeds; the first failure rolls back only
 * that step and stops the routine, and the answer lists what was done and what was not.</p>
 *
 * <p>ETP-6567: the same engine runs the {@code steps} form of {@code etendo_batch}, selected by a
 * {@link Profile}. {@link #ROUTINE} is exactly the ETP-6236 behaviour; {@link #BATCH} adds every
 * verb as a step, {@code forEach} with {@code $item}, {@code when}, {@code [*]} in paths, a call
 * cap and the {@code return} projection.</p>
 */
final class McpRoutineSteps {

  private static final Logger log = LogManager.getLogger(McpRoutineSteps.class);

  /** Hard cap on the steps of one routine; a longer list is refused before anything runs. */
  static final int MAX_STEPS = 20;

  static final String STEP_ID = "id";
  static final String STEP_TOOL = "tool";
  static final String STEP_ARGS = "args";
  static final String STEP_RETURN_RESULT = "returnResult";
  static final String STEP_FOR_EACH = "forEach";
  static final String STEP_WHEN = "when";
  private static final Set<String> STEP_KEYS = Set.of(STEP_ID, STEP_TOOL, STEP_ARGS,
      STEP_RETURN_RESULT);
  private static final Set<String> BATCH_STEP_KEYS = Set.of(STEP_ID, STEP_TOOL, STEP_ARGS,
      STEP_RETURN_RESULT, STEP_FOR_EACH, STEP_WHEN);

  /** A string value of this form is replaced with something an earlier step returned. */
  static final String REF_PREFIX = "$ref:";
  /** A string value of this form is replaced with a parameter of a saved routine. */
  static final String PARAM_PREFIX = "$param.";
  /** The current item of a {@code forEach}: {@code $item} or {@code $item.<path>}. */
  static final String ITEM_REF = "$item";
  /** Path segment that maps the rest of the path over every element of an array. */
  private static final String STAR = "*";

  /** Items a single {@code forEach} may iterate. */
  static final int MAX_FOR_EACH_ITEMS = 100;
  /** Tool calls one {@code etendo_batch} steps call may make in total, counting each iteration. */
  static final int MAX_CALLS = 100;

  /**
   * The tools a step may call. Reads, plus the writes that add, change or complete a record.
   * Deleting, emailing and anything that reaches outside the ERP stay separate calls the agent
   * decides on one by one; a routine is also not a step of another routine.
   */
  static final List<String> STEP_TOOLS = List.of(
      McpConstants.TOOL_NEO_LIST,
      McpConstants.TOOL_NEO_GET,
      McpConstants.TOOL_NEO_SELECTORS,
      McpConstants.TOOL_NEO_DEFAULTS,
      McpConstants.TOOL_NEO_CREATE,
      McpConstants.TOOL_NEO_UPDATE,
      McpConstants.TOOL_NEO_ACTION);

  /**
   * The tools a step of {@code etendo_batch} may call: every verb (ETP-6567). A report is any
   * {@code generate_<spec>} tool. Part C (ETP-6568) adds {@code etendo_report}: allow it here.
   * Nesting is never allowed: {@code etendo_batch}, {@code etendo_routine} and
   * {@code etendo_action_batch} are not steps.
   */
  static final List<String> BATCH_STEP_TOOLS = List.of(
      McpConstants.TOOL_NEO_LIST,
      McpConstants.TOOL_NEO_GET,
      McpConstants.TOOL_NEO_SELECTORS,
      McpConstants.TOOL_NEO_DEFAULTS,
      McpConstants.TOOL_NEO_CREATE,
      McpConstants.TOOL_NEO_UPDATE,
      McpConstants.TOOL_NEO_DELETE,
      McpConstants.TOOL_NEO_ACTION,
      McpConstants.TOOL_NEO_SEND_DOCUMENT_EMAIL,
      McpConstants.TOOL_NEO_GET_DOCUMENT_PDF);

  /**
   * What a use of the engine allows: which tools and keys a step may have, who owns the refusals,
   * and whether the ETP-6567 features are on. Everything not listed here is the same for both.
   */
  static final class Profile {
    final String owner;
    final Predicate<String> tools;
    final Set<String> keys;
    final boolean advanced;
    final int maxCalls;

    Profile(String owner, Predicate<String> tools, Set<String> keys, boolean advanced,
        int maxCalls) {
      this.owner = owner;
      this.tools = tools;
      this.keys = keys;
      this.advanced = advanced;
      this.maxCalls = maxCalls;
    }
  }

  /** {@code etendo_routine}: unchanged since ETP-6236 (no forEach, when, delete or email). */
  // follow-up: forEach, when, return and dry-run in saved routines
  static final Profile ROUTINE = new Profile(McpConstants.TOOL_NEO_ROUTINE,
      STEP_TOOLS::contains, STEP_KEYS, false, 0);

  /** The {@code steps} form of {@code etendo_batch} (ETP-6567). */
  static final Profile BATCH = new Profile(McpConstants.TOOL_NEO_BATCH,
      tool -> BATCH_STEP_TOOLS.contains(tool) || tool.startsWith(McpConstants.GENERATE_PREFIX),
      BATCH_STEP_KEYS, true, MAX_CALLS);

  static final String PIPELINE_ID = "pipelineId";
  static final String KEY_OK = "ok";
  static final String KEY_RESULT = "result";
  private static final String KEY_RECORD_ID = "recordId";
  private static final String KEY_DATA = "data";
  private static final String FIELD_STEPS = "steps";
  private static final String STEP = "Step '";
  private static final String USES = "' uses '";

  private static final Pattern STEP_ID_PATTERN = Pattern.compile("[A-Za-z][A-Za-z0-9_-]{0,39}");
  private static final Pattern INDEX_PATTERN = Pattern.compile("\\d+");

  /** Marks an optional parameter that was not sent: the key holding it is dropped. */
  private static final Object ABSENT = new Object();

  private McpRoutineSteps() {
  }

  /** Runs one step: a tool call through the router, under the caller's role and scopes. */
  @FunctionalInterface
  interface StepRunner {

    /**
     * Calls one tool.
     *
     * @param toolName the tool of the step
     * @param args     the step's arguments, references already substituted
     * @return the MCP tool-result content of that call
     * @throws Exception whatever the router lets through (a scope refusal is thrown, not answered)
     */
    // The runner is the router's route(), which reports most failures as content but lets a scope
    // refusal escape; the routine turns each into the step's error
    JSONObject run(String toolName, JSONObject args) throws Exception; // NOSONAR java:S112
  }

  /** A refusal of the call, or of one step: carries the error body to answer. */
  static final class Refusal extends Exception {
    private static final long serialVersionUID = 1L;
    private final transient JSONObject body;

    Refusal(JSONObject body) {
      super(body.optString(McpConstants.KEY_DETAIL, body.optString(McpConstants.KEY_ERROR)));
      this.body = body;
    }

    JSONObject body() {
      return body;
    }
  }

  /** One validated step. */
  static final class Step {
    final int index;
    final String id;
    final String tool;
    final JSONObject args;
    final boolean returnResult;
    /** The {@code forEach} source (array or reference), or {@code null}. */
    final Object forEach;
    /** The {@code when} condition, or {@code null}. */
    final JSONObject when;

    Step(int index, String id, String tool, JSONObject args, boolean returnResult) {
      this(index, id, tool, args, returnResult, null, null);
    }

    Step(int index, String id, String tool, JSONObject args, boolean returnResult, Object forEach,
        JSONObject when) {
      this.index = index;
      this.id = id;
      this.tool = tool;
      this.args = args;
      this.returnResult = returnResult;
      this.forEach = forEach;
      this.when = when;
    }
  }

  /** What a run produced: the answer for the agent and the record of every step that ran. */
  static final class Outcome {
    final boolean ok;
    final JSONObject body;
    final JSONArray stepRecords;

    Outcome(boolean ok, JSONObject body, JSONArray stepRecords) {
      this.ok = ok;
      this.body = body;
      this.stepRecords = stepRecords;
    }
  }

  /** What a successful step left for the steps after it. */
  private static final class Done {
    private final Step step;
    private final JSONObject body;
    private final Object recordId;
    /** The step did not run: its {@code when} was false. */
    private final boolean skipped;
    /** A {@code forEach} that stopped at a failing item: only the iterations that committed. */
    private final boolean partial;

    Done(Step step, JSONObject body) {
      this(step, body, false, false);
    }

    Done(Step step, JSONObject body, boolean skipped, boolean partial) {
      this.step = step;
      this.body = body;
      this.recordId = recordIdOf(body);
      this.skipped = skipped;
      this.partial = partial;
    }

    /** @return {@code data.id} of a step's result when it is one record's id, else {@code null} */
    private static Object recordIdOf(JSONObject body) {
      JSONObject data = body.optJSONObject(KEY_DATA);
      Object id = data == null ? null : data.opt(STEP_ID);
      return id instanceof String ? id : null;
    }
  }

  // ── Validation ──────────────────────────────────────────────────────────

  /**
   * Checks a list of steps as a whole: the count, each step's shape and tool, that every
   * reference names an earlier step and that every parameter is one of {@code declared}.
   *
   * @param raw      the {@code steps} value as received or stored
   * @param declared the parameters the steps may use; empty for inline steps
   * @param used     receives the parameter names the steps use
   * @return the steps, in order
   * @throws Refusal naming what is wrong
   */
  static List<Step> parse(Object raw, Set<String> declared, Set<String> used) throws Refusal {
    return parse(raw, declared, used, ROUTINE);
  }

  /**
   * As {@link #parse(Object, Set, Set)} for the given {@link Profile}.
   *
   * @param profile what the caller allows a step to be
   */
  static List<Step> parse(Object raw, Set<String> declared, Set<String> used, Profile profile)
      throws Refusal {
    if (!(raw instanceof JSONArray) || ((JSONArray) raw).length() == 0) {
      throw refusal(profile, FIELD_STEPS, "'steps' must be a non-empty array of {id, tool, args}.");
    }
    JSONArray array = (JSONArray) raw;
    if (array.length() > MAX_STEPS) {
      throw refusal(profile, FIELD_STEPS, "'steps' has " + array.length() + " steps and the "
          + "maximum is " + MAX_STEPS + ". Split the flow, or use etendo_batch 'operations' for "
          + "many records of one kind.");
    }
    List<Step> steps = new ArrayList<>();
    Set<String> earlier = new HashSet<>();
    for (int i = 0; i < array.length(); i++) {
      Step step = parseStep(array.opt(i), i, earlier, profile);
      checkValues(step.args, step, earlier, declared, used, profile);
      checkAdvanced(step, earlier, declared, used, profile);
      earlier.add(step.id);
      steps.add(step);
    }
    return steps;
  }

  /**
   * Checks the {@code return} projection of a call: an object whose values are references or
   * parameters, so a wrong name is refused before anything runs.
   *
   * @param returnSpec the {@code return} argument
   * @param steps      the validated steps
   * @param declared   the parameters the call declares
   * @param used       receives the parameter names the projection uses
   * @throws Refusal naming what is wrong
   */
  static void checkReturn(Object returnSpec, List<Step> steps, Set<String> declared,
      Set<String> used, Profile profile) throws Refusal {
    if (!(returnSpec instanceof JSONObject) || ((JSONObject) returnSpec).length() == 0) {
      throw refusal(profile, "return", "'return' must be an object {<name>: \"$ref:<step>...\"}.");
    }
    Set<String> all = new HashSet<>();
    for (Step step : steps) {
      all.add(step.id);
    }
    Step pseudo = new Step(-1, "return", null, new JSONObject(), false);
    checkValues(returnSpec, pseudo, all, declared, used, profile);
  }

  private static Step parseStep(Object raw, int index, Set<String> earlier, Profile profile)
      throws Refusal {
    String where = "Step at position " + index;
    if (!(raw instanceof JSONObject)) {
      throw refusal(profile, FIELD_STEPS, where + " is not an object {id, tool, args}.");
    }
    JSONObject json = (JSONObject) raw;
    Iterator<?> keys = json.keys();
    while (keys.hasNext()) {
      String key = String.valueOf(keys.next());
      if (!profile.keys.contains(key)) {
        throw refusal(profile, FIELD_STEPS, where + " has an unknown key '" + key + "'. A step "
            + "takes only " + profile.keys + "; the tool's arguments go inside 'args'.");
      }
    }
    String id = json.optString(STEP_ID, null);
    if (id == null || !STEP_ID_PATTERN.matcher(id).matches()) {
      throw refusal(profile, FIELD_STEPS, where + " needs an 'id' of letters, digits, '_' or '-', "
          + "starting with a letter (at most 40 characters).");
    }
    if (earlier.contains(id)) {
      throw refusal(profile, FIELD_STEPS, "Step id '" + id + "' is repeated: each step needs its "
          + "own id.");
    }
    String tool = json.optString(STEP_TOOL, null);
    if (tool == null || !profile.tools.test(tool)) {
      throw refusal(profile, FIELD_STEPS, toolRefusal(profile, id, tool));
    }
    Object stepArgs = json.opt(STEP_ARGS);
    if (!(stepArgs instanceof JSONObject)) {
      throw refusal(profile, FIELD_STEPS, STEP + id + "' needs 'args': the arguments object of "
          + tool + ".");
    }
    Object returnResult = json.opt(STEP_RETURN_RESULT);
    if (returnResult != null && !(returnResult instanceof Boolean)) {
      throw refusal(profile, FIELD_STEPS, STEP + id + "': 'returnResult' must be true or false.");
    }
    checkAdvancedKeys(json, id, profile);
    return new Step(index, id, tool, (JSONObject) stepArgs, Boolean.TRUE.equals(returnResult),
        json.opt(STEP_FOR_EACH), (JSONObject) json.opt(STEP_WHEN));
  }

  /** The refusal text of a step whose tool the profile cannot run. */
  private static String toolRefusal(Profile profile, String id, String tool) {
    String who = "etendo_batch";
    String allowed = BATCH_STEP_TOOLS + " or a report tool (" + McpConstants.GENERATE_PREFIX
        + "<spec>)";
    if (profile == ROUTINE) {
      who = "a routine";
      allowed = STEP_TOOLS.toString();
    }
    return STEP + id + "' calls '" + tool + "', which " + who + " cannot run. A step may call "
        + allowed + ".";
  }

  /** Shape check of a step's {@code forEach} and {@code when}. */
  private static void checkAdvancedKeys(JSONObject json, String id, Profile profile)
      throws Refusal {
    Object forEach = json.opt(STEP_FOR_EACH);
    boolean forEachOk = forEach == null || forEach instanceof JSONArray
        || (forEach instanceof String && isReference((String) forEach));
    if (!forEachOk) {
      throw refusal(profile, FIELD_STEPS, STEP + id + "': 'forEach' must be an array or a "
          + "reference to one ($ref:<step>.<path>, $param.<name>).");
    }
    Object when = json.opt(STEP_WHEN);
    boolean whenOk = when == null || (when instanceof JSONObject && ((JSONObject) when).length() > 0);
    if (!whenOk) {
      throw refusal(profile, FIELD_STEPS, STEP + id + "': 'when' must be an object "
          + "{<reference>: <condition>}.");
    }
  }

  /** A deep copy: {@code resolve} works on copies so the step as sent stays intact. */
  private static Object copyOf(Object source) throws JSONException {
    if (source instanceof JSONObject) {
      return new JSONObject(source.toString());
    }
    if (source instanceof JSONArray) {
      return new JSONArray(source.toString());
    }
    return source;
  }

  private static boolean isReference(String text) {
    return text.startsWith(REF_PREFIX) || text.startsWith(PARAM_PREFIX) || isItemRef(text);
  }

  private static boolean isItemRef(String text) {
    return text.equals(ITEM_REF) || text.startsWith(ITEM_REF + ".")
        || text.startsWith(ITEM_REF + "[");
  }

  /** Checks the {@code forEach} and {@code when} of a step: their references, parameters, operators. */
  private static void checkAdvanced(Step step, Set<String> earlier, Set<String> declared,
      Set<String> used, Profile profile) throws Refusal {
    if (step.forEach instanceof JSONArray) {
      checkValues(step.forEach, step, earlier, declared, used, profile);
    } else if (step.forEach instanceof String) {
      if (isItemRef((String) step.forEach)) {
        throw refusal(profile, FIELD_STEPS, STEP + step.id + "': 'forEach' cannot iterate over "
            + "'$item': there is no enclosing forEach.");
      }
      checkString((String) step.forEach, step, earlier, declared, used, profile);
    }
    if (step.when == null) {
      return;
    }
    Iterator<?> keys = step.when.keys();
    while (keys.hasNext()) {
      String key = String.valueOf(keys.next());
      if (!isReference(key)) {
        throw refusal(profile, FIELD_STEPS, STEP + step.id + "': a 'when' key must be a "
            + "reference ($ref:<step>.<path>, $item.<path> or $param.<name>), not '" + key + "'.");
      }
      checkString(key, step, earlier, declared, used, profile);
      Object condition = step.when.opt(key);
      checkValues(condition, step, earlier, declared, used, profile);
      try {
        McpStepConditions.validate(condition);
      } catch (IllegalArgumentException e) {
        throw refusal(profile, FIELD_STEPS, STEP + step.id + "': the 'when' of '" + key + "': "
            + e.getMessage());
      }
    }
  }

  /** Walks a step's arguments checking every {@code $ref} and {@code $param} value. */
  private static void checkValues(Object value, Step step, Set<String> earlier,
      Set<String> declared, Set<String> used, Profile profile) throws Refusal {
    if (value instanceof JSONObject) {
      Iterator<?> keys = ((JSONObject) value).keys();
      while (keys.hasNext()) {
        checkValues(((JSONObject) value).opt(String.valueOf(keys.next())), step, earlier,
            declared, used, profile);
      }
    } else if (value instanceof JSONArray) {
      JSONArray array = (JSONArray) value;
      for (int i = 0; i < array.length(); i++) {
        checkValues(array.opt(i), step, earlier, declared, used, profile);
      }
    } else if (value instanceof String) {
      checkString((String) value, step, earlier, declared, used, profile);
    }
  }

  private static String undeclaredHint(Set<String> declared, Profile profile) {
    if (!declared.isEmpty()) {
      return ". Declared: " + declared + ".";
    }
    return profile == ROUTINE
        ? ": inline steps take no parameters (save the routine to declare them)."
        : ": send it in 'params'.";
  }

  private static void checkString(String text, Step step, Set<String> earlier,
      Set<String> declared, Set<String> used, Profile profile) throws Refusal {
    if (text.startsWith(PARAM_PREFIX)) {
      String name = text.substring(PARAM_PREFIX.length());
      if (!declared.contains(name)) {
        throw refusal(profile, FIELD_STEPS, STEP + step.id + USES + text + "', which is not a "
            + "declared parameter" + undeclaredHint(declared, profile));
      }
      used.add(name);
    } else if (text.startsWith(REF_PREFIX) && !earlier.contains(targetOf(text))) {
      throw refusal(profile, FIELD_STEPS, STEP + step.id + "' refers to '" + targetOf(text)
          + "' in '" + text + "', which is not an earlier step. A reference can only use a step "
          + "that runs before it" + (earlier.isEmpty() ? "" : ": " + earlier) + ".");
    } else if (profile.advanced && isItemRef(text) && step.forEach == null) {
      throw refusal(profile, FIELD_STEPS, STEP + step.id + USES + text + "', but the step has no "
          + "'forEach': '$item' only exists inside one.");
    }
  }

  // ── Running ─────────────────────────────────────────────────────────────

  /**
   * Runs the steps in order, each in its own transaction, and stops at the first failure.
   *
   * @param steps  the validated steps
   * @param params the parameter values, already validated; empty for inline steps
   * @param runner the router, one tool call per step
   * @return the answer and the record of every step that ran
   */
  static Outcome run(List<Step> steps, Map<String, Object> params, StepRunner runner) {
    return run(steps, params, runner, ROUTINE, null, null);
  }

  /**
   * As {@link #run(List, Map, StepRunner)} for the given {@link Profile}.
   *
   * @param profile    what the steps are allowed to be
   * @param pipelineId a generated id carried by the answer and the log lines of the call, or {@code null}
   * @param returnSpec the {@code return} projection, or {@code null} for the default answer
   */
  static Outcome run(List<Step> steps, Map<String, Object> params, StepRunner runner,
      Profile profile, String pipelineId, JSONObject returnSpec) {
    Run state = new Run(profile, params, runner, pipelineId);
    JSONArray stepRecords = new JSONArray();
    for (Step step : steps) {
      try {
        Done outcome = runStep(step, state);
        state.done.put(step.id, outcome);
        state.completed.add(outcome);
        stepRecords.put(recordEntry(step, true, outcome.body));
      } catch (Refusal failed) {
        log.info("{} {}stopped at step {} ({}) of {}: {}", profile.owner, pipelinePrefix(state),
            step.id, step.tool, steps.size(), failed.getMessage());
        stepRecords.put(recordEntry(step, false, failed.body));
        return new Outcome(false, failure(step, failed.body, state, steps), stepRecords);
      }
    }
    log.info("{} {}ran {} steps, {} tool calls", profile.owner, pipelinePrefix(state),
        steps.size(), state.calls);
    return new Outcome(true, success(steps, state, returnSpec), stepRecords);
  }

  private static String pipelinePrefix(Run state) {
    return state.pipelineId == null ? "" : "[pipeline " + state.pipelineId + "] ";
  }

  /** The state of one run: what is done, how many calls were made, where it stopped. */
  private static final class Run {
    final Profile profile;
    final Map<String, Object> params;
    final StepRunner runner;
    final String pipelineId;
    final Map<String, Done> done = new HashMap<>();
    final List<Done> completed = new ArrayList<>();
    int calls;
    /** The committed iterations of a {@code forEach} that failed, and the item that failed. */
    Done partial;
    int failedItem = -1;

    Run(Profile profile, Map<String, Object> params, StepRunner runner, String pipelineId) {
      this.profile = profile;
      this.params = params;
      this.runner = runner;
      this.pipelineId = pipelineId;
    }
  }

  /** What a reference or condition is resolved against. */
  private static final class Ctx {
    final Run run;
    final Step step;
    final Object item;
    final boolean hasItem;

    Ctx(Run run, Step step, Object item, boolean hasItem) {
      this.run = run;
      this.step = step;
      this.item = item;
      this.hasItem = hasItem;
    }
  }

  /** Runs one step: once, or once per item of its {@code forEach}; skipped when {@code when} is false. */
  private static Done runStep(Step step, Run state) throws Refusal {
    if (step.forEach != null) {
      return runForEach(step, state);
    }
    Ctx ctx = new Ctx(state, step, null, false);
    if (step.when != null && !holds(step, ctx)) {
      return skipped(step);
    }
    return call(step, ctx);
  }

  private static Done skipped(Step step) {
    JSONObject body = new JSONObject();
    try {
      body.put("skipped", true);
    } catch (JSONException e) {
      throw new McpToolException("Error recording a skipped step", e);
    }
    return new Done(step, body, true, false);
  }

  private static Done runForEach(Step step, Run state) throws Refusal {
    Ctx noItem = new Ctx(state, step, null, false);
    Object source;
    try {
      source = resolve(copyOf(step.forEach), noItem);
    } catch (JSONException e) {
      throw refusal(state.profile, FIELD_STEPS, STEP + step.id + "': its forEach could not be "
          + "read: " + e.getMessage() + ".");
    }
    if (!(source instanceof JSONArray)) {
      throw refusal(state.profile, FIELD_STEPS, STEP + step.id + "': 'forEach' must be an array "
          + "but resolved to " + (source == ABSENT || source == null ? "nothing" : "a single "
          + "value") + ". Steps before it are done.");
    }
    JSONArray items = (JSONArray) source;
    if (items.length() > MAX_FOR_EACH_ITEMS) {
      throw refusal(state.profile, FIELD_STEPS, STEP + step.id + "': 'forEach' has "
          + items.length() + " items and the maximum is " + MAX_FOR_EACH_ITEMS + ". Nothing of "
          + "this step ran; use etendo_batch 'operations' for volumes.");
    }
    if (state.profile.maxCalls > 0 && state.calls + items.length() > state.profile.maxCalls) {
      throw refusal(state.profile, FIELD_STEPS, STEP + step.id + "': 'forEach' has "
          + items.length() + " items, which would make " + (state.calls + items.length())
          + " tool calls in total and the maximum is " + state.profile.maxCalls + ". Nothing of "
          + "this step ran.");
    }
    JSONArray results = new JSONArray();
    for (int i = 0; i < items.length(); i++) {
      Ctx ctx = new Ctx(state, step, items.opt(i), true);
      try {
        if (step.when != null && !holds(step, ctx)) {
          results.put(skipped(step).body);
        } else {
          results.put(call(step, ctx).body);
        }
      } catch (Refusal failed) {
        state.partial = new Done(step, forEachBody(results), false, true);
        state.failedItem = i;
        throw failed;
      }
    }
    return new Done(step, forEachBody(results));
  }

  private static JSONObject forEachBody(JSONArray results) {
    try {
      return new JSONObject().put(KEY_DATA, results).put("count", results.length());
    } catch (JSONException e) {
      throw new McpToolException("Error building a forEach result", e);
    }
  }

  private static Object resolvedCondition(Step step, String key, Ctx ctx) throws Refusal {
    try {
      return resolve(copyOf(step.when.opt(key)), ctx);
    } catch (JSONException e) {
      throw refusal(ctx.run.profile, FIELD_STEPS, STEP + step.id + "': its when could not be "
          + "read: " + e.getMessage() + ".");
    }
  }

  /** Evaluates a step's {@code when} against the current context. */
  private static boolean holds(Step step, Ctx ctx) throws Refusal {
    Iterator<?> keys = step.when.keys();
    while (keys.hasNext()) {
      String key = String.valueOf(keys.next());
      Object actual = resolveText(key, ctx);
      Object condition = resolvedCondition(step, key, ctx);
      try {
        if (!McpStepConditions.matches(actual == ABSENT ? null : actual, condition)) {
          return false;
        }
      } catch (IllegalArgumentException e) {
        throw refusal(ctx.run.profile, FIELD_STEPS, STEP + step.id + "': the 'when' of '" + key
            + "': " + e.getMessage());
      }
    }
    return true;
  }

  /**
   * Runs one tool call and ends its transaction: commit on success, roll back on failure.
   *
   * @throws Refusal when a reference cannot be resolved or the tool answers an error
   */
  private static Done call(Step step, Ctx ctx) throws Refusal {
    Run state = ctx.run;
    if (state.profile.maxCalls > 0 && state.calls >= state.profile.maxCalls) {
      throw refusal(state.profile, FIELD_STEPS, STEP + step.id + "' would make tool call "
          + (state.calls + 1) + " and the maximum is " + state.profile.maxCalls + " per call. "
          + "Steps before it are done.");
    }
    JSONObject resolved;
    try {
      resolved = (JSONObject) resolve(new JSONObject(step.args.toString()), ctx);
    } catch (JSONException e) {
      throw refusal(state.profile, STEP_ARGS, STEP + step.id + "': its args could not be read: "
          + e.getMessage() + ".");
    }
    state.calls++;
    JSONObject content;
    try {
      content = state.runner.run(step.tool, resolved);
    } catch (Exception e) {
      McpActionBatch.rollbackQuietly();
      throw new Refusal(McpActionBatch.parseBody(McpActionBatch.errorBodyOf(e, step.tool)));
    } finally {
      McpActionBatch.ensureAdminMode();
    }
    JSONObject body = McpActionBatch.parseBody(McpActionBatch.textOf(content));
    boolean failed = content == null || content.optBoolean(McpActionBatch.KEY_IS_ERROR, false);
    McpActionBatch.finishTransaction(!failed);
    if (failed) {
      throw new Refusal(body);
    }
    return new Done(step, body);
  }

  /** @return the stored record of one step: its result, or its error */
  private static JSONObject recordEntry(Step step, boolean ok, JSONObject body) {
    try {
      JSONObject entry = new JSONObject();
      entry.put(STEP_ID, step.id);
      entry.put(STEP_TOOL, step.tool);
      entry.put(KEY_OK, ok);
      entry.put(ok ? KEY_RESULT : McpConstants.KEY_ERROR, body);
      return entry;
    } catch (JSONException e) {
      throw new McpToolException("Error recording a routine step", e);
    }
  }

  // ── References and parameters ───────────────────────────────────────────

  /** @return the step id a reference names: what follows the prefix, up to '.' or '[' */
  static String targetOf(String reference) {
    String rest = reference.substring(REF_PREFIX.length());
    int end = rest.length();
    for (int i = 0; i < rest.length(); i++) {
      char c = rest.charAt(i);
      if (c == '.' || c == '[') {
        end = i;
        break;
      }
    }
    return rest.substring(0, end);
  }

  /**
   * Replaces every reference and parameter in {@code value} (a fresh copy). A key whose value is
   * an optional parameter that was not sent is dropped, as if the step never had it.
   */
  private static Object resolve(Object value, Ctx ctx) throws JSONException, Refusal {
    if (value instanceof JSONObject) {
      return resolveObject((JSONObject) value, ctx);
    }
    if (value instanceof JSONArray) {
      return resolveArray((JSONArray) value, ctx);
    }
    if (value instanceof String) {
      return resolveText((String) value, ctx);
    }
    return value;
  }

  private static JSONObject resolveObject(JSONObject object, Ctx ctx)
      throws JSONException, Refusal {
    List<String> keys = new ArrayList<>();
    Iterator<?> it = object.keys();
    while (it.hasNext()) {
      keys.add(String.valueOf(it.next()));
    }
    for (String key : keys) {
      Object resolved = resolve(object.get(key), ctx);
      if (resolved == ABSENT) {
        object.remove(key);
      } else {
        object.put(key, resolved);
      }
    }
    return object;
  }

  private static JSONArray resolveArray(JSONArray source, Ctx ctx) throws JSONException, Refusal {
    JSONArray array = new JSONArray();
    for (int i = 0; i < source.length(); i++) {
      Object resolved = resolve(source.get(i), ctx);
      if (resolved != ABSENT) {
        array.put(resolved);
      }
    }
    return array;
  }

  private static Object resolveText(String text, Ctx ctx) throws Refusal {
    if (text.startsWith(REF_PREFIX)) {
      return valueOf(text, ctx);
    }
    if (text.startsWith(PARAM_PREFIX)) {
      String name = text.substring(PARAM_PREFIX.length());
      return ctx.run.params.containsKey(name) ? ctx.run.params.get(name) : ABSENT;
    }
    if (ctx.run.profile.advanced && ctx.hasItem && isItemRef(text)) {
      return itemValue(text, ctx);
    }
    return text;
  }

  /** {@code $item} is the current item, {@code $item.<path>} a value of it. */
  private static Object itemValue(String reference, Ctx ctx) throws Refusal {
    String path = reference.substring(ITEM_REF.length());
    if (path.isEmpty()) {
      return ctx.item == null ? JSONObject.NULL : ctx.item;
    }
    Object found = walk(ctx.item, segments(path), 0, true);
    if (found instanceof Missing) {
      throw refusal(ctx.run.profile, FIELD_STEPS, STEP + ctx.step.id + USES + reference
          + "', but the item has nothing at '" + ((Missing) found).segment + "'.");
    }
    return found;
  }

  /**
   * The value a reference names: {@code $ref:<id>} is the step's record id, {@code
   * $ref:<id>.<path>} a value of its result. Path segments are keys, {@code [n]} or {@code .n}
   * array positions; in {@code etendo_batch} {@code [*]} maps the rest of the path over an array.
   */
  private static Object valueOf(String reference, Ctx ctx) throws Refusal {
    String target = targetOf(reference);
    Done source = ctx.run.done.get(target);
    Profile profile = ctx.run.profile;
    if (source == null) {
      throw refusal(profile, FIELD_STEPS, STEP + ctx.step.id + USES + reference + "', but step '"
          + target + "' has not run.");
    }
    if (source.skipped) {
      throw refusal(profile, FIELD_STEPS, STEP + ctx.step.id + USES + reference + "', but step '"
          + target + "' was skipped (its 'when' was false), so it has no result.");
    }
    String path = reference.substring(REF_PREFIX.length() + target.length());
    if (path.isEmpty()) {
      if (source.recordId == null) {
        throw refusal(profile, FIELD_STEPS, STEP + ctx.step.id + USES + reference + "', but step '"
            + target + "' (" + source.step.tool + ") returned no record id (data.id). Name the "
            + "value with a path, e.g. '" + reference + ".data[0].id'.");
      }
      return source.recordId;
    }
    Object found = walk(source.body, segments(path), 0, profile.advanced);
    if (found instanceof Missing) {
      throw refusal(profile, FIELD_STEPS, STEP + ctx.step.id + USES + reference + "', but the "
          + "result of step '" + target + "' has nothing at '" + ((Missing) found).segment
          + "'. Steps before it are done; check that result and send the rest again.");
    }
    return found;
  }

  /** A path segment that led nowhere. */
  private static final class Missing {
    final String segment;

    Missing(String segment) {
      this.segment = segment;
    }
  }

  /**
   * Follows {@code segs} from {@code from}. With {@code star}, a {@code *} over an array maps the
   * rest of the path over its elements and collects the values found (elements that lack it are
   * left out, so a skipped iteration does not break the path).
   *
   * @return the value, or a {@link Missing} naming the segment that was not there
   */
  private static Object walk(Object start, List<String> segs, int from, boolean star) {
    Object current = start;
    for (int i = from; i < segs.size(); i++) {
      String seg = segs.get(i);
      if (star && STAR.equals(seg) && current instanceof JSONArray) {
        JSONArray in = (JSONArray) current;
        JSONArray out = new JSONArray();
        for (int k = 0; k < in.length(); k++) {
          Object value = walk(in.opt(k), segs, i + 1, true);
          if (!(value instanceof Missing) && value != null && value != JSONObject.NULL) {
            out.put(value);
          }
        }
        return out;
      }
      current = child(current, seg);
      if (current == null) {
        return new Missing(seg);
      }
    }
    return current;
  }

  /** Splits {@code .data[0].id} or {@code .data.0.id} into {@code data, 0, id}. */
  static List<String> segments(String path) {
    List<String> segments = new ArrayList<>();
    for (String part : path.replace("[", ".").replace("]", "").split("\\.")) {
      if (!part.isEmpty()) {
        segments.add(part);
      }
    }
    return segments;
  }

  private static Object child(Object parent, String segment) {
    if (parent instanceof JSONObject) {
      Object value = ((JSONObject) parent).opt(segment);
      return value == JSONObject.NULL ? null : value;
    }
    if (parent instanceof JSONArray && INDEX_PATTERN.matcher(segment).matches()) {
      Object value = ((JSONArray) parent).opt(Integer.parseInt(segment));
      return value == JSONObject.NULL ? null : value;
    }
    return null;
  }

  // ── Answers ─────────────────────────────────────────────────────────────

  private static JSONObject success(List<Step> steps, Run state, JSONObject returnSpec) {
    try {
      JSONObject body = new JSONObject();
      body.put(KEY_OK, true);
      if (state.pipelineId != null) {
        body.put(PIPELINE_ID, state.pipelineId);
      }
      body.put(FIELD_STEPS, summaries(state.completed));
      if (returnSpec != null) {
        projectReturn(body, returnSpec, state, steps);
        return body;
      }
      boolean anyMarked = steps.stream().anyMatch(s -> s.returnResult);
      JSONObject results = new JSONObject();
      for (Done d : state.completed) {
        if (d.step.returnResult || (!anyMarked && d.step.index == steps.size() - 1)) {
          results.put(d.step.id, d.body);
        }
      }
      body.put("results", results);
      return body;
    } catch (JSONException e) {
      throw new McpToolException("Error building the routine answer", e);
    }
  }

  /** Puts {@code result} (the projection) in the answer; a value that cannot be read is reported, not fatal. */
  private static void projectReturn(JSONObject body, JSONObject returnSpec, Run state,
      List<Step> steps) throws JSONException {
    Step last = steps.get(steps.size() - 1);
    try {
      Object projected = resolve(new JSONObject(returnSpec.toString()),
          new Ctx(state, last, null, false));
      body.put(KEY_RESULT, projected);
    } catch (Refusal e) {
      body.put(KEY_RESULT, JSONObject.NULL);
      body.put("returnError", e.getMessage() + " Every step ran; read their results with "
          + "etendo_get.");
    }
  }

  private static JSONObject failure(Step step, JSONObject stepError, Run state,
      List<Step> steps) {
    try {
      JSONObject failedAt = new JSONObject();
      failedAt.put(STEP_ID, step.id);
      failedAt.put("index", step.index);
      failedAt.put(STEP_TOOL, step.tool);
      if (state.failedItem >= 0) {
        failedAt.put("item", state.failedItem);
      }
      JSONArray pending = new JSONArray();
      for (Step later : steps.subList(step.index + 1, steps.size())) {
        pending.put(later.id);
      }
      List<Done> completed = new ArrayList<>(state.completed);
      JSONArray completedSummaries = summaries(completed);
      String partialText = "";
      if (state.partial != null) {
        completedSummaries.put(summary(state.partial));
        partialText = " " + state.partial.body.optInt("count") + " earlier iteration(s) of that "
            + "step are done and stay done (listed in completed with their recordIds).";
      }
      JSONObject body = new JSONObject();
      body.put(KEY_OK, false);
      if (state.pipelineId != null) {
        body.put(PIPELINE_ID, state.pipelineId);
      }
      body.put(McpConstants.KEY_STATUS, stepError.optInt(McpConstants.KEY_STATUS,
          McpConstants.STATUS_UNPROCESSABLE));
      body.put(McpConstants.KEY_ERROR, stepError.optString(McpConstants.KEY_ERROR,
          McpConstants.ERROR_VALIDATION));
      body.put(McpConstants.KEY_DETAIL, STEP + step.id + "' (" + step.tool + ", position "
          + step.index + ") failed and was rolled back; " + completed.size() + " earlier step(s) "
          + "are done and stay done, " + pending.length() + " did not run." + partialText);
      body.put("failedAt", failedAt);
      body.put("stepError", stepError);
      body.put("completed", completedSummaries);
      body.put("pending", pending);
      body.put(McpConstants.KEY_HINT, "Fix what stepError names and send the failed step and the "
          + "pending ones again. Do not resend the completed steps: they are saved; use their "
          + "recordId instead of a $ref to them.");
      return body;
    } catch (JSONException e) {
      throw new McpToolException("Error building the routine failure", e);
    }
  }

  private static JSONArray summaries(List<Done> completed) throws JSONException {
    JSONArray summaries = new JSONArray();
    for (Done d : completed) {
      summaries.put(summary(d));
    }
    return summaries;
  }

  private static JSONObject summary(Done d) throws JSONException {
    JSONObject summary = new JSONObject();
    summary.put(STEP_ID, d.step.id);
    summary.put(STEP_TOOL, d.step.tool);
    summary.put(KEY_OK, !d.partial);
    if (d.skipped) {
      summary.put("skipped", true);
    }
    if (d.partial) {
      summary.put("partial", true);
    }
    if (d.recordId != null) {
      summary.put(KEY_RECORD_ID, d.recordId);
    }
    if (d.step.forEach != null && d.body.optJSONArray(KEY_DATA) != null) {
      JSONArray data = d.body.optJSONArray(KEY_DATA);
      JSONArray ids = new JSONArray();
      for (int i = 0; i < data.length(); i++) {
        JSONObject iteration = data.optJSONObject(i);
        Object id = iteration == null ? null : Done.recordIdOf(iteration);
        if (id != null) {
          ids.put(id);
        }
      }
      summary.put("iterations", data.length());
      if (ids.length() > 0) {
        summary.put("recordIds", ids);
      }
    }
    return summary;
  }

  /** @return a 422 validation refusal of {@code etendo_routine} on {@code field} */
  static Refusal refusal(String field, String detail) {
    return refusal(ROUTINE, field, detail);
  }

  /** @return a 422 validation refusal of the profile's tool on {@code field} */
  static Refusal refusal(Profile profile, String field, String detail) {
    JSONObject body = new JSONObject();
    try {
      body.put(McpConstants.KEY_STATUS, McpConstants.STATUS_UNPROCESSABLE);
      body.put(McpConstants.KEY_ERROR, McpConstants.ERROR_VALIDATION);
      body.put(McpConstants.PARAM_FIELD, field);
      body.put(McpConstants.KEY_DETAIL, detail);
      body.put(McpConstants.KEY_TOOL, profile.owner);
      body.put(McpConstants.KEY_HINT, profile == ROUTINE
          ? "Correct what 'detail' names. {mode:'help'} shows the format of a routine with "
              + "complete examples."
          : "Correct what 'detail' names; nothing was run.");
    } catch (JSONException e) {
      throw new McpToolException("Error building a refusal", e);
    }
    return new Refusal(body);
  }
}
