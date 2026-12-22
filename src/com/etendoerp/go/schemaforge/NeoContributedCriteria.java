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

package com.etendoerp.go.schemaforge;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.commons.lang3.StringUtils;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.service.json.JsonConstants;

import com.etendoerp.go.common.BoundedJsonParser;

/**
 * The conditions a {@link NeoListContributor} serves inside a list's {@code criteria} tree (ETP-6828), so one can be
 * ORed with the native ones: a leaf {@code {"<criteriaKey>": {...}}} at any depth.
 *
 * <p>Core cannot read such a leaf, so {@link #rewrite} replaces each with a native marker clause,
 * {@code id equals <random token>}, and keeps the contributor's predicate for it. Core compiles the tree with its own
 * joins and AND/OR nesting, and {@link #resolve} then swaps the compiled marker for the predicate. The predicate text
 * is a server-side constant and its values are bound (ETP-6712). A marker that is not found exactly once fails the
 * read; one that reached core unresolved would match no row, never extra ones.
 */
final class NeoContributedCriteria {

  /** Context attribute holding the contributed conditions of the read being served. */
  private static final String ATTRIBUTE = NeoContributedCriteria.class.getName();
  private static final String CRITERIA = NeoQueryParamGuard.CRITERIA;

  private final Map<String, NeoListNarrowing> predicateByToken = new LinkedHashMap<>();
  private final Map<String, Object> binds = new LinkedHashMap<>();
  private final NeoContext context;

  private NeoContributedCriteria(NeoContext context) {
    this.context = context;
  }

  /**
   * The contributed conditions {@link #rewrite} took out of this read's criteria.
   *
   * @param context the read context; may be {@code null}
   * @return the conditions, or {@code null} when the read has none
   */
  static NeoContributedCriteria of(NeoContext context) {
    Object stored = context == null ? null : context.getAttribute(ATTRIBUTE);
    return stored instanceof NeoContributedCriteria ? (NeoContributedCriteria) stored : null;
  }

  /**
   * Replaces every contributed leaf of {@code params}' criteria with its marker and remembers their predicates on the
   * context. Criteria without one, or that does not parse, is left as it is: {@link NeoQueryParamGuard} judges it next,
   * and refuses any leaf no contributor took.
   *
   * @param context the read context
   * @param params  the DAL params about to be handed to core; modified in place
   * @throws NeoRefusalException when a contributor refuses its leaf
   */
  static void rewrite(NeoContext context, Map<String, String> params) {
    String raw = params.get(CRITERIA);
    if (StringUtils.isBlank(raw)) {
      return;
    }
    NeoContributedCriteria contributed = new NeoContributedCriteria(context);
    try {
      String rewritten;
      if (raw.startsWith("[")) {
        JSONArray clauses = BoundedJsonParser.parseArray(raw);
        contributed.rewriteClauses(clauses);
        rewritten = clauses.toString();
      } else {
        rewritten = contributed.rewriteClause(BoundedJsonParser.parseObject(raw)).toString();
      }
      if (!contributed.predicateByToken.isEmpty()) {
        params.put(CRITERIA, rewritten);
        context.setAttribute(ATTRIBUTE, contributed);
      }
    } catch (JSONException e) {
      // Not parseable: the guard refuses it
    }
  }

  private void rewriteClauses(JSONArray clauses) throws JSONException {
    for (int i = 0; i < clauses.length(); i++) {
      JSONObject clause = clauses.optJSONObject(i);
      if (clause != null) {
        clauses.put(i, rewriteClause(clause));
      }
    }
  }

  private JSONObject rewriteClause(JSONObject clause) throws JSONException {
    NeoListContributor owner = NeoListContributors.criteriaOwner(clause);
    if (owner != null) {
      return marker(owner.criteriaPredicate(context, clause.getJSONObject(owner.criteriaKey()),
          predicateByToken.size()));
    }
    JSONArray nested = clause.optJSONArray(CRITERIA);
    if (nested != null) {
      rewriteClauses(nested);
    }
    return clause;
  }

  private JSONObject marker(NeoListNarrowing predicate) throws JSONException {
    for (Map.Entry<String, Object> bind : predicate.getParams().entrySet()) {
      Object previous = binds.putIfAbsent(bind.getKey(), bind.getValue());
      if (previous != null && !previous.equals(bind.getValue())) {
        throw new IllegalStateException("Duplicate contributed criteria parameter: " + bind.getKey());
      }
    }
    String token = UUID.randomUUID().toString().replace("-", "");
    predicateByToken.put(token, predicate);
    return new JSONObject().put("fieldName", JsonConstants.ID).put("operator", "equals").put("value", token);
  }

  /**
   * Swaps every marker core compiled in {@code hql} for its predicate and its bind for the predicate's.
   *
   * @param hql   the query text core compiled the rewritten criteria into
   * @param named core's named parameters for that text; modified in place
   * @return the text with the predicates
   * @throws IllegalStateException when a marker is not in the text and the parameters exactly once
   */
  String resolve(String hql, Map<String, Object> named) {
    String resolved = hql;
    for (Map.Entry<String, NeoListNarrowing> entry : predicateByToken.entrySet()) {
      String bind = bindOf(entry.getKey(), named);
      Matcher marker = Pattern.compile("(?<![\\w.])"
          + Pattern.quote(JsonConstants.MAIN_ALIAS + ".id = :" + bind) + "(?!\\w)").matcher(resolved);
      if (!marker.find()) {
        throw unresolved();
      }
      int start = marker.start();
      int end = marker.end();
      if (marker.find()) {
        throw unresolved();
      }
      resolved = resolved.substring(0, start) + "(" + entry.getValue().getPredicate() + ")"
          + resolved.substring(end);
      named.remove(bind);
    }
    named.putAll(binds);
    return resolved;
  }

  /** The one core parameter whose value is {@code token}. */
  private static String bindOf(String token, Map<String, Object> named) {
    String found = null;
    for (Map.Entry<String, Object> parameter : named.entrySet()) {
      if (token.equals(parameter.getValue())) {
        if (found != null) {
          throw unresolved();
        }
        found = parameter.getKey();
      }
    }
    if (found == null) {
      throw unresolved();
    }
    return found;
  }

  private static IllegalStateException unresolved() {
    return new IllegalStateException("A contributed criteria marker is not in the list query exactly once");
  }
}
