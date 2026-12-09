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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The input schema and description of the {@code steps} form of {@code etendo_batch} (ETP-6567),
 * split out of {@link ToolRegistry} to keep it under the method limit (Sonar S1448).
 */
final class McpBatchStepsSchema {

  private McpBatchStepsSchema() {
  }

  /** Catalog key of the title of {@code etendo_batch} when it offers the steps form. */
  static final String TITLE_KEY = "etendo_batch_steps";

  /** Opens the description with both forms, so the first words do not say "creates only". */
  static final String LEAD = "Runs several calls in one, in one of two forms (never both): "
      + "'steps', a flow of any MCP verbs (list, get, create, update, delete, action, email...; "
      + "synchronous and not atomic, described at the end), or 'operations', cross-spec creates. "
      + "The 'operations' form: ";

  /** The paragraph of the {@code etendo_batch} description that describes the steps form. */
  static final String DESCRIPTION = " The 'steps' form: send 'steps' instead of "
      + "'operations' (never both): a flow of any MCP verbs (list, get, create, update, delete, "
      + "action, selectors, defaults, generate_<report>, etendo_get_document_pdf, "
      + "etendo_send_document_email), at most " + McpRoutineSteps.MAX_STEPS + " steps. It is NOT "
      + "atomic: each step commits when it succeeds and the first failure stops the call "
      + "(failedAt, completed, pending). Use 'operations' with async:false when pure creates must "
      + "be all-or-nothing. Later steps use '$ref:<id>' (the record id) or '$ref:<id>.<path>' "
      + "(e.g. $ref:so.data.id, $ref:lines.data[*].id for every element), '$param.<name>' from "
      + "'params', 'forEach' (an array or a reference to one; '$item' / '$item.<path>' is the "
      + "current item) and 'when' ({<reference>: value or {gt|gte|lt|lte|between|contains|in}}; "
      + "a false 'when' skips the step). 'return' ({name: reference}) answers only those values. "
      + "If a step is delete, etendo_action or an email, a call without 'mode' only returns a "
      + "plan and a 'confirm' value: nothing runs until you send the same steps with mode:'run' "
      + "and that confirm. At most " + McpRoutineSteps.MAX_FOR_EACH_ITEMS + " items per forEach "
      + "and " + McpRoutineSteps.MAX_CALLS + " tool calls in total; a call whose literal or "
      + "'params' lists already exceed them is refused before anything runs. Inside 'when', a "
      + "path a result does not have reads as null (e.g. {'$ref:find.data[0].id': null} is "
      + "true when the list found nothing).";

  /** Adds the arguments of the steps form (ETP-6567) to the {@code etendo_batch} schema. */
  static void addProps(Map<String, Object> props) {
    Map<String, Object> stepProps = new LinkedHashMap<>();
    stepProps.put(McpRoutineSteps.STEP_ID, McpJsonSchema.stringProp("This step's name, unique in the call, "
        + "letters, digits, '_' or '-', starting with a letter. Later steps refer to its result "
        + "as '$ref:<id>'."));
    stepProps.put(McpRoutineSteps.STEP_TOOL, McpJsonSchema.stringProp("The tool this step calls (etendo_list, "
        + "etendo_get, etendo_create, etendo_update, etendo_delete, etendo_action, "
        + "etendo_selectors, etendo_defaults, generate_<report>, etendo_get_document_pdf, "
        + "etendo_send_document_email)."));
    stepProps.put(McpRoutineSteps.STEP_ARGS, McpJsonSchema.objectProp("The arguments of that tool, exactly as "
        + "the tool takes them on its own. Strings '$ref:...', '$param.<name>' and '$item...' "
        + "are replaced before the call."));
    // an array or a string reference to one, so no 'type' is declared
    Map<String, Object> forEach = new LinkedHashMap<>();
    forEach.put(McpConstants.KEY_DESCRIPTION, "Optional. Run the step once per item: a literal "
        + "array, or a string reference to one (e.g. '$ref:products.data' or '$param.ids'). "
        + "Inside 'args' and 'when', '$item' is the item and '$item.<path>' a value of it. The "
        + "step's result is {data:[each result], count}.");
    stepProps.put(McpRoutineSteps.STEP_FOR_EACH, forEach);
    stepProps.put(McpRoutineSteps.STEP_WHEN, McpJsonSchema.objectProp("Optional. {<reference>: <condition>}, "
        + "all must hold or the step is skipped. A condition is an exact value or "
        + "{gt|gte|lt|lte: v}, {between:[a,b]}, {contains:'text'}, {in:[...]}, like an etendo_list "
        + "filter."));
    stepProps.put(McpRoutineSteps.STEP_RETURN_RESULT, McpJsonSchema.booleanProp("Optional. true returns this "
        + "step's full result in the answer (without 'return', the last step's is returned)."));
    Map<String, Object> steps = McpJsonSchema.objectArrayProp("The steps of a flow, run in this order, at "
        + "most " + McpRoutineSteps.MAX_STEPS + ". Use instead of 'operations'.", stepProps,
        List.of(McpRoutineSteps.STEP_ID, McpRoutineSteps.STEP_TOOL, McpRoutineSteps.STEP_ARGS));
    steps.put("maxItems", McpRoutineSteps.MAX_STEPS);
    props.put(McpBatchSteps.PARAM_STEPS, steps);
    props.put(McpBatchSteps.PARAM_PARAMS, McpJsonSchema.objectProp("steps form: values for '$param.<name>' in "
        + "the steps; every one sent must be used."));
    props.put(McpBatchSteps.PARAM_RETURN, McpJsonSchema.objectProp("steps form: the answer's 'result', "
        + "{<name>: <reference>} (e.g. {orderId:'$ref:so'}). Without it the answer carries the "
        + "last step's result."));
    props.put(McpBatchSteps.PARAM_MODE, McpJsonSchema.enumProp("steps form: 'plan' only returns the plan; "
        + "'run' runs it. Without it a flow with a delete, etendo_action or email step returns "
        + "the plan, any other runs at once.", McpBatchSteps.MODES));
    props.put(McpBatchSteps.PARAM_CONFIRM, McpJsonSchema.stringProp("steps form: with mode:'run' on a flow "
        + "that has an irreversible step, the 'confirm' value of the plan answer for exactly "
        + "these steps, params and return."));
  }
}
