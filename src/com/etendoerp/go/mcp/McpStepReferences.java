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
import java.util.Iterator;
import java.util.List;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

/**
 * Resolves the {@code $ref}, {@code $param} and {@code $item} references of a step
 * ({@link McpRoutineSteps}, ETP-6567). Split out of the step engine to keep it under the
 * method limit (Sonar S1448); it holds no state.
 */
final class McpStepReferences {

  private static final String BUT_STEP = "', but step '";

  private McpStepReferences() {
  }

  /**
   * Replaces every reference and parameter in {@code value} (a fresh copy). A key whose value is
   * an optional parameter that was not sent is dropped, as if the step never had it.
   */
  static Object resolve(Object value, McpRoutineSteps.Ctx ctx) throws JSONException, McpRoutineSteps.Refusal {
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

  private static JSONObject resolveObject(JSONObject object, McpRoutineSteps.Ctx ctx)
      throws JSONException, McpRoutineSteps.Refusal {
    List<String> keys = new ArrayList<>();
    Iterator<?> it = object.keys();
    while (it.hasNext()) {
      keys.add(String.valueOf(it.next()));
    }
    for (String key : keys) {
      Object resolved = resolve(object.get(key), ctx);
      if (resolved == McpRoutineSteps.ABSENT) {
        object.remove(key);
      } else {
        object.put(key, resolved);
      }
    }
    return object;
  }

  private static JSONArray resolveArray(JSONArray source, McpRoutineSteps.Ctx ctx) throws JSONException, McpRoutineSteps.Refusal {
    JSONArray array = new JSONArray();
    for (int i = 0; i < source.length(); i++) {
      Object resolved = resolve(source.get(i), ctx);
      if (resolved != McpRoutineSteps.ABSENT) {
        array.put(resolved);
      }
    }
    return array;
  }

  static Object resolveText(String text, McpRoutineSteps.Ctx ctx) throws McpRoutineSteps.Refusal {
    return resolveText(text, ctx, false);
  }

  /**
   * Resolves the reference a {@code when} key names. A path the result or the item does not have
   * is {@link McpRoutineSteps#ABSENT} (the condition sees {@code null}), not a failure: "create it
   * if the list found nothing" tests {@code $ref:find.data[0].id} on an empty list. A reference to
   * a step that did not run, or was skipped, still fails: that is an error of the flow, not data.
   */
  static Object resolveWhenKey(String text, McpRoutineSteps.Ctx ctx) throws McpRoutineSteps.Refusal {
    return resolveText(text, ctx, true);
  }

  private static Object resolveText(String text, McpRoutineSteps.Ctx ctx, boolean missingIsAbsent)
      throws McpRoutineSteps.Refusal {
    if (text.startsWith(McpRoutineSteps.REF_PREFIX)) {
      return valueOf(text, ctx, missingIsAbsent);
    }
    if (text.startsWith(McpRoutineSteps.PARAM_PREFIX)) {
      String name = text.substring(McpRoutineSteps.PARAM_PREFIX.length());
      return ctx.run.params.containsKey(name) ? ctx.run.params.get(name) : McpRoutineSteps.ABSENT;
    }
    if (ctx.run.profile.advanced && ctx.hasItem && McpRoutineSteps.isItemRef(text)) {
      return itemValue(text, ctx, missingIsAbsent);
    }
    return text;
  }

  /** {@code $item} is the current item, {@code $item.<path>} a value of it. */
  private static Object itemValue(String reference, McpRoutineSteps.Ctx ctx, boolean missingIsAbsent)
      throws McpRoutineSteps.Refusal {
    String path = reference.substring(McpRoutineSteps.ITEM_REF.length());
    if (path.isEmpty()) {
      return ctx.item == null ? JSONObject.NULL : ctx.item;
    }
    Object found = walk(ctx.item, McpRoutineSteps.segments(path), 0, true);
    if (found instanceof Missing && missingIsAbsent) {
      return McpRoutineSteps.ABSENT;
    }
    if (found instanceof Missing) {
      throw McpRoutineSteps.refusal(ctx.run.profile, McpRoutineSteps.FIELD_STEPS, McpRoutineSteps.STEP + ctx.step.id + McpRoutineSteps.USES + reference
          + "', but the item has nothing at '" + ((Missing) found).segment + "'.");
    }
    return found;
  }

  /**
   * The value a reference names: {@code $ref:<id>} is the step's record id, {@code
   * $ref:<id>.<path>} a value of its result. Path segments are keys, {@code [n]} or {@code .n}
   * array positions; in {@code etendo_batch} {@code [*]} maps the rest of the path over an array.
   */
  private static Object valueOf(String reference, McpRoutineSteps.Ctx ctx, boolean missingIsAbsent)
      throws McpRoutineSteps.Refusal {
    String target = McpRoutineSteps.targetOf(reference);
    McpRoutineSteps.Done source = ctx.run.done.get(target);
    McpRoutineSteps.Profile profile = ctx.run.profile;
    if (source == null) {
      throw McpRoutineSteps.refusal(profile, McpRoutineSteps.FIELD_STEPS, McpRoutineSteps.STEP + ctx.step.id + McpRoutineSteps.USES + reference + BUT_STEP
          + target + "' has not run.");
    }
    if (source.skipped) {
      throw McpRoutineSteps.refusal(profile, McpRoutineSteps.FIELD_STEPS, McpRoutineSteps.STEP + ctx.step.id + McpRoutineSteps.USES + reference + BUT_STEP
          + target + "' was skipped (its 'when' was false), so it has no result.");
    }
    String path = reference.substring(McpRoutineSteps.REF_PREFIX.length() + target.length());
    if (path.isEmpty()) {
      if (source.recordId == null) {
        throw McpRoutineSteps.refusal(profile, McpRoutineSteps.FIELD_STEPS, McpRoutineSteps.STEP + ctx.step.id + McpRoutineSteps.USES + reference + BUT_STEP
            + target + "' (" + source.step.tool + ") returned no record id (data.id). Name the "
            + "value with a path, e.g. '" + reference + ".data[0].id'.");
      }
      return source.recordId;
    }
    Object found = walk(source.body, McpRoutineSteps.segments(path), 0, profile.advanced);
    if (found instanceof Missing && missingIsAbsent) {
      return McpRoutineSteps.ABSENT;
    }
    if (found instanceof Missing) {
      throw McpRoutineSteps.refusal(profile, McpRoutineSteps.FIELD_STEPS, McpRoutineSteps.STEP + ctx.step.id + McpRoutineSteps.USES + reference + "', but the "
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
      if (star && McpRoutineSteps.STAR.equals(seg) && current instanceof JSONArray) {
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

  private static Object child(Object parent, String segment) {
    if (parent instanceof JSONObject) {
      Object value = ((JSONObject) parent).opt(segment);
      return value == JSONObject.NULL ? null : value;
    }
    if (parent instanceof JSONArray && McpRoutineSteps.INDEX_PATTERN.matcher(segment).matches()) {
      Object value = ((JSONArray) parent).opt(Integer.parseInt(segment));
      return value == JSONObject.NULL ? null : value;
    }
    return null;
  }
}
