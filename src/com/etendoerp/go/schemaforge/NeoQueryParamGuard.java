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
 * All portions are Copyright © 2021–2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */

package com.etendoerp.go.schemaforge;

import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import javax.servlet.http.HttpServletResponse;

import org.apache.commons.lang3.StringUtils;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.service.json.JsonConstants;

import com.etendoerp.go.common.BoundedJsonParser;

/**
 * ETP-6712 — refuses the list query parameters whose text core's {@code AdvancedQueryBuilder}
 * would splice into the HQL as is.
 *
 * <p>Core reads four client parameters as query text, not as data:
 * <ul>
 *   <li>{@code criteria}: a clause with {@code operator: "exists"} carries an
 *       {@code existsQuery} that becomes part of the where clause verbatim;</li>
 *   <li>{@code _sortBy} / {@code _orderBy}: a token written {@code fn(path)} puts {@code fn} in the
 *       order by verbatim;</li>
 *   <li>{@code _summary}: each value is the name of the function wrapped around its key in the
 *       select clause, verbatim.</li>
 * </ul>
 * None of them is ever needed in that form by a NEO client (the SPA, the public API gateway, an
 * MCP agent), so a request that carries one is answered 400 before anything parses it. The rules
 * are about the SHAPE of the parameter only; they name no spec, entity or property.
 *
 * <p>Two call sites: {@code NeoServlet} checks every REST request before it is routed, and
 * {@code NeoCrudHandler#buildDalParams} checks the map it hands to core again, for the callers that
 * reach it without an HTTP request. The MCP list checks its {@code orderBy} with
 * {@link #isPlainSortExpression(String)}.
 *
 * <p>The root fix in core is ETP-6748; this gate stays as defence in depth.
 */
public final class NeoQueryParamGuard {

  /** {@code error.code} of the refusal. */
  public static final String CODE_REFUSED = "query_parameter_refused";
  /** {@code neo_hints_*.properties} key of the refusal; {@code {0}} is the parameter name. */
  public static final String MSG_REFUSED = "ETGO_QueryParamRefused";

  static final String CRITERIA = "criteria";

  /** The parameters this guard reads; any other parameter is left alone. */
  public static final List<String> GUARDED_PARAMS = List.of(CRITERIA,
      JsonConstants.SORTBY_PARAMETER, JsonConstants.ORDERBY_PARAMETER,
      JsonConstants.SUMMARY_PARAMETER);

  private static final String KEY_OPERATOR = "operator";
  private static final String KEY_FIELD_NAME = "fieldName";
  private static final String KEY_CRITERIA = "criteria";
  private static final String OPERATOR_EXISTS = "exists";
  private static final String KEY_EXISTS_QUERY = "existsquery";
  /** The composite operators core recurses into ({@code AdvancedQueryBuilder#parseAdvancedCriteria}). */
  private static final Set<String> COMPOSITE_OPERATORS = Set.of("and", "or", "not");
  /** The aggregates a grid summary asks for; core special-cases {@code count}. */
  private static final Set<String> SUMMARY_FUNCTIONS = Set.of("sum", "avg", "min", "max", "count");

  /**
   * One property path as core spells it in a sort or summary key: identifiers joined by {@code .}
   * or {@code $} ({@code DalUtil.FIELDSEPARATOR}), including {@code x$_identifier}. Possessive
   * quantifiers: a backtracking repeated group recurses once per segment and a long path overflows
   * the thread stack (Sonar java:S5998); the possessive form is matched iteratively. No segment can
   * end in {@code .}, so giving nothing back never loses a match.
   */
  private static final String PATH =
      "[A-Za-z_$][A-Za-z0-9_$]*+(?:\\.[A-Za-z_$][A-Za-z0-9_$]*+)*+";
  private static final Pattern PROPERTY_PATH = Pattern.compile(PATH);
  /** One sort token: optional {@code -}, a path, optional single-space {@code asc}/{@code desc}. */
  private static final Pattern SORT_TOKEN = Pattern.compile(
      "-?" + PATH + "(?: (?i:asc|desc))?");
  /**
   * Longest {@code _sortBy}/{@code _orderBy} value and {@code _summary} key accepted. A real one is
   * a handful of paths of a few dozen characters; 1024 leaves ten times that and bounds the work.
   */
  static final int MAX_PATH_EXPRESSION_LENGTH = 1024;

  private NeoQueryParamGuard() {
  }

  /**
   * The first guarded parameter of {@code params} whose value core would read as query text.
   *
   * @param params the request or DAL parameters; {@code null} is accepted
   * @return the name of the refused parameter, or {@code null} when every guarded value is safe
   */
  public static String findRefusedParameter(Map<String, String> params) {
    if (params == null || params.isEmpty()) {
      return null;
    }
    for (String name : GUARDED_PARAMS) {
      if (!isAcceptable(name, params.get(name))) {
        return name;
      }
    }
    return null;
  }

  /**
   * Whether {@code value} is an acceptable value of the guarded parameter {@code name}. A blank
   * value and a parameter this guard does not read are always acceptable.
   *
   * @param name  the parameter name
   * @param value its value as received
   * @return {@code false} when core would splice part of the value into the HQL text
   */
  public static boolean isAcceptable(String name, String value) {
    return isAcceptable(name, value, false);
  }

  /**
   * {@link #isAcceptable(String, String)} for a request as received: its {@code criteria} may also hold the leaves a
   * {@link NeoListContributor} serves (ETP-6828). {@link NeoContributedCriteria#rewrite} takes them out before the
   * strict check of the map handed to core, which refuses any that is left.
   *
   * @param name  the parameter name
   * @param value its value as received
   * @return {@code false} when core would splice part of the value into the HQL text
   */
  static boolean isAcceptableOnRequest(String name, String value) {
    return isAcceptable(name, value, true);
  }

  private static boolean isAcceptable(String name, String value, boolean contributedAllowed) {
    if (StringUtils.isBlank(value)) {
      return true;
    }
    if (CRITERIA.equals(name)) {
      return isSafeCriteria(value, contributedAllowed);
    }
    if (JsonConstants.SORTBY_PARAMETER.equals(name) || JsonConstants.ORDERBY_PARAMETER.equals(name)) {
      return isPlainSortExpression(value);
    }
    if (JsonConstants.SUMMARY_PARAMETER.equals(name)) {
      return isSafeSummary(value);
    }
    return true;
  }

  /**
   * Whether a sort expression is a comma-separated list of plain property paths, each optionally
   * prefixed with {@code -} or followed by one space and {@code asc}/{@code desc}. Blank tokens
   * are ignored. Anything with brackets, operators or further words, or longer than
   * {@link #MAX_PATH_EXPRESSION_LENGTH}, is not plain.
   *
   * @param sortBy the {@code _sortBy}/{@code _orderBy} value or an MCP {@code orderBy}
   * @return {@code true} for a blank value or a plain list
   */
  public static boolean isPlainSortExpression(String sortBy) {
    if (StringUtils.isBlank(sortBy)) {
      return true;
    }
    if (sortBy.length() > MAX_PATH_EXPRESSION_LENGTH) {
      return false;
    }
    for (String token : sortBy.split(",", -1)) {
      String trimmed = token.trim();
      if (!trimmed.isEmpty() && !SORT_TOKEN.matcher(trimmed).matches()) {
        return false;
      }
    }
    return true;
  }

  /**
   * The 400 answered for a refused parameter, worded in the request language. The value is never
   * echoed back.
   *
   * @param parameter the refused parameter name
   * @return the response
   */
  public static NeoResponse refusal(String parameter) {
    return NeoErrorResponses.toResponse(HttpServletResponse.SC_BAD_REQUEST, CODE_REFUSED,
        // An Object[], not the bare String: text(key, String, Object...) would take the parameter
        // name for the language and leave {0} unfilled.
        NeoMessageText.text(MSG_REFUSED, new Object[] { parameter }), List.of(MSG_REFUSED));
  }

  /**
   * {@link #refusal(String)} as an exception, for a flow that can only report by throwing.
   *
   * @param parameter the refused parameter name
   * @return the exception to throw
   */
  public static NeoRefusalException refusalException(String parameter) {
    return new NeoRefusalException(refusal(parameter), MSG_REFUSED);
  }

  /**
   * Throws {@link #refusalException(String)} when {@code params} carries a refused value.
   *
   * @param params the parameters about to be handed to core
   * @throws NeoRefusalException when a guarded value would reach the HQL text
   */
  public static void requireAcceptable(Map<String, String> params) {
    String refused = findRefusedParameter(params);
    if (refused != null) {
      throw refusalException(refused);
    }
  }

  /**
   * The criteria is parsed the way core will read it. Core's {@code JsonUtils#buildCriteria}
   * serializes an array back to text and splits it on {@link JsonConstants#IN_PARAMETER_SEPARATOR}
   * WITHOUT regard to quoting, so a string value holding the separator becomes a clause of its own
   * that a plain JSON walk would never see. No NEO client sends the separator: it is refused, both
   * in the text as received (core splits a non-array criteria as is) and in the text written back
   * from the parsed value, where a separator spelled with JSON unicode escapes has been decoded into
   * a real one (core's write-back of an array, and NEO's own rewrites of the criteria before core
   * reads it, both produce that text).
   */
  private static boolean isSafeCriteria(String raw, boolean contributedAllowed) {
    Set<String> contributed = NeoListContributors.criteriaContributors().keySet();
    if (raw.contains(JsonConstants.IN_PARAMETER_SEPARATOR)) {
      return false;
    }
    try {
      if (raw.startsWith("[")) {
        JSONArray clauses = BoundedJsonParser.parseArray(raw);
        return !writesBackSeparator(clauses) && areSafeClauses(clauses, contributed, contributedAllowed);
      }
      JSONObject clause = BoundedJsonParser.parseObject(raw);
      return !writesBackSeparator(clause) && isSafeClause(clause, contributed, contributedAllowed);
    } catch (JSONException e) {
      // MalformedJsonException included: what cannot be parsed here is not handed to core either
      return false;
    }
  }

  /** Whether the jettison text of {@code parsed}, as core writes it back, holds the separator. */
  private static boolean writesBackSeparator(Object parsed) {
    return String.valueOf(parsed).contains(JsonConstants.IN_PARAMETER_SEPARATOR);
  }

  private static boolean areSafeClauses(JSONArray clauses, Set<String> contributed,
      boolean contributedAllowed) throws JSONException {
    for (int i = 0; i < clauses.length(); i++) {
      Object clause = clauses.get(i);
      if (!(clause instanceof JSONObject)
          || !isSafeClause((JSONObject) clause, contributed, contributedAllowed)) {
        return false;
      }
    }
    return true;
  }

  /**
   * One clause, at any depth: never {@code exists} nor a key named {@code existsQuery}; a
   * composite ({@code and}/{@code or}/{@code not}, or any clause with a nested {@code criteria}
   * array) has every nested clause checked; any other clause is a leaf and names its field, or,
   * where allowed, is one a list contributor serves ({@code contributed}: their keys), alone in its
   * clause.
   */
  private static boolean isSafeClause(JSONObject clause, Set<String> contributed,
      boolean contributedAllowed) throws JSONException {
    if (carriesExists(clause)) {
      return false;
    }
    String contributedKey = NeoContributedCriteria.keyOf(clause, contributed);
    if (contributedKey != null) {
      return contributedAllowed && NeoContributedCriteria.isLeaf(clause, contributedKey)
          && !carriesExists(clause.getJSONObject(contributedKey));
    }
    String operator = operatorOf(clause);
    Object nested = clause.opt(KEY_CRITERIA);
    boolean composite = operator != null && COMPOSITE_OPERATORS.contains(operator);
    if (nested != null && !(nested instanceof JSONArray)) {
      return !composite && hasFieldName(clause);
    }
    if (nested != null && !areSafeClauses((JSONArray) nested, contributed, contributedAllowed)) {
      return false;
    }
    return composite || nested != null || hasFieldName(clause);
  }

  /** Whether the object is an {@code exists} clause or has a key named {@code existsQuery}. */
  private static boolean carriesExists(JSONObject clause) {
    Iterator<?> keys = clause.keys();
    while (keys.hasNext()) {
      if (KEY_EXISTS_QUERY.equals(String.valueOf(keys.next()).toLowerCase(Locale.ROOT))) {
        return true;
      }
    }
    return OPERATOR_EXISTS.equals(operatorOf(clause));
  }

  private static String operatorOf(JSONObject clause) {
    Object operator = clause.opt(KEY_OPERATOR);
    return operator == null ? null : operator.toString().trim().toLowerCase(Locale.ROOT);
  }

  private static boolean hasFieldName(JSONObject clause) {
    Object fieldName = clause.opt(KEY_FIELD_NAME);
    return fieldName instanceof String && StringUtils.isNotBlank((String) fieldName);
  }

  /** {@code {"<property path>": "sum|avg|min|max|count", ...}}. */
  private static boolean isSafeSummary(String raw) {
    try {
      JSONObject summary = BoundedJsonParser.parseObject(raw);
      Iterator<?> keys = summary.keys();
      while (keys.hasNext()) {
        String key = String.valueOf(keys.next());
        Object function = summary.get(key);
        if (key.length() > MAX_PATH_EXPRESSION_LENGTH || !PROPERTY_PATH.matcher(key).matches()
            || !(function instanceof String)
            || !SUMMARY_FUNCTIONS.contains(function)) {
          return false;
        }
      }
      return true;
    } catch (JSONException e) {
      // MalformedJsonException included: what cannot be parsed here is not handed to core either
      return false;
    }
  }
}
