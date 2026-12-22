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

package com.etendoerp.go.attributes;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds the attribute part of an attribute-aware NEO entity list (ETP-5977, H9; ETP-6591) from a parsed
 * {@link AttributeListRequest}: HQL fragments over alias {@code e} that {@link AttributeListQuery} lays on top of
 * core's own query for the same list parameters, so the list's criteria, sort, tab where clause, read predicate
 * and readable client/organization filters stay core's. Pure: no session, no request. Every request value is a
 * bind parameter; bind names start with {@code attr} and aliases with {@code attr}, so they never collide with
 * core's {@code alias_N} / {@code join_N}.
 *
 * <p>Each filter is an {@code exists} over an active value row of its definition ({@code isNull}: a
 * {@code not exists}). A negation ({@code iNotContains}, {@code iNotEqual}, {@code notEqual}) is applied inside
 * the {@code exists}, so a record with no value is dropped, as core drops a row whose AD column is null for the
 * same operator ({@code col != x} and {@code not(col like x)} are never true on a null).
 */
public final class AttributeListHql {

  private static final String AND = " and ";
  private static final String ORGS = "attrOrgs";
  private static final String SORT_ALIAS = "attrv";
  private static final String SORT_OPTION_ALIAS = "attro";
  private static final String GTE_PARAM = " >= :";
  private static final String LIKE = " like ";
  private static final String LIKE_ESCAPE = " escape '!'";

  private final String join;
  private final String predicate;
  private final String leadingOrder;
  private final Map<String, Object> idsBinds;
  private final Map<String, Object> countBinds;

  private AttributeListHql(String join, String predicate, String leadingOrder, Map<String, Object> idsBinds,
      Map<String, Object> countBinds) {
    this.join = join;
    this.predicate = predicate;
    this.leadingOrder = leadingOrder;
    this.idsBinds = idsBinds;
    this.countBinds = countBinds;
  }

  /**
   * Builds the attribute filter predicate (AND of every filter) and, when the request names a sort definition,
   * the left join on its value row (plus, for a list, on the value's option) and the leading order expression.
   *
   * @param request the parsed request
   * @param orgs    the readable organization ids of the session; a value row is read only from them
   * @return the fragments with their bind parameters
   */
  public static AttributeListHql build(AttributeListRequest request, Collection<String> orgs) {
    Map<String, Object> binds = new HashMap<>();
    List<String> where = new ArrayList<>();
    int filterIndex = 0;
    for (AttributeListRequest.Filter filter : request.getFilters()) {
      where.add(filter(filter, filterIndex++, binds));
    }
    if (!where.isEmpty()) {
      binds.put(ORGS, orgs);
    }
    String predicate = where.isEmpty() ? null : String.join(AND, where);
    Map<String, Object> countBinds = new HashMap<>(binds);

    String join = null;
    String order = null;
    if (request.getSortDefinition() != null) {
      join = "left join ETGO_Attr_Record_Value " + SORT_ALIAS + " with " + SORT_ALIAS + ".recordId = e.id and "
          + SORT_ALIAS + ".attributeDefinition.id = :attrSortDef and " + scope(SORT_ALIAS);
      if (request.getSortDefinition().isEnumeration()) {
        // At most one row: an option key is unique within its definition (ETGO_ADO_DEF_VALUE_UQ).
        join += " left join ETGO_Attr_Def_Option " + SORT_OPTION_ALIAS + " with " + SORT_OPTION_ALIAS
            + ".attributeDefinition.id = :attrSortDef and " + SORT_OPTION_ALIAS + ".value = " + SORT_ALIAS
            + ".textValue and " + scope(SORT_OPTION_ALIAS);
      }
      binds.put("attrSortDef", request.getSortDefinition().getId());
      binds.put(ORGS, orgs);
      order = sortColumn(request.getSortDefinition()) + (request.isDescending() ? " desc" : " asc")
          + " nulls last";
    }
    return new AttributeListHql(join, predicate, order, binds, countBinds);
  }

  /**
   * The predicate of one attribute condition of the list's {@code criteria} tree (ETP-6828): the same {@code exists}
   * as an {@code attrFilters} entry, with alias and bind names no {@code attrFilters} entry of the request uses.
   *
   * @param filter the parsed condition
   * @param index  zero-based position among the request's criteria conditions
   * @param orgs   the readable organization ids of the session
   * @return the predicate and its binds
   */
  static AttributeListHql ofCriteria(AttributeListRequest.Filter filter, int index, Collection<String> orgs) {
    Map<String, Object> binds = new HashMap<>();
    binds.put(ORGS, orgs);
    String predicate = filter(filter, AttributeListRequest.MAX_FILTERS + index, binds);
    return new AttributeListHql(null, predicate, null, binds, binds);
  }

  /** The rows of {@code alias} that count: active, of the record's client and a readable organization. */
  private static String scope(String alias) {
    return alias + ".client.id = e.client.id and " + alias + ".organization.id in (:" + ORGS + ") and " + alias
        + ".active = true";
  }

  /**
   * What the sort orders by: the value, or for a list what the grid shows, the option's label, else the stored key
   * when no readable active option has it.
   */
  private static String sortColumn(AttributeListRequest.Definition definition) {
    String value = valueColumn(SORT_ALIAS, definition);
    return definition.isEnumeration() ? "coalesce(" + SORT_OPTION_ALIAS + ".name, " + value + ")" : value;
  }

  /** The value column of {@code alias} that holds the definition's values. */
  private static String valueColumn(String alias, AttributeListRequest.Definition definition) {
    if (definition.isNumber()) {
      return alias + ".numberValue";
    }
    return alias + (definition.isDate() ? ".dateValue" : ".textValue");
  }

  private static String filter(AttributeListRequest.Filter filter, int index, Map<String, Object> binds) {
    String alias = "attrf" + index;
    String definitionBind = "attrDef" + index;
    binds.put(definitionBind, filter.getDefinition().getId());
    String row = "select 1 from ETGO_Attr_Record_Value " + alias + " where " + alias + ".recordId = e.id"
        + AND + scope(alias) + AND + alias + ".attributeDefinition.id = :" + definitionBind;
    String operator = filter.getOperator();
    if (AttributeListRequest.OP_IS_NULL.equals(operator)) {
      return "not exists (" + row + ")";
    }
    if (AttributeListRequest.OP_IS_NOT_NULL.equals(operator)) {
      return "exists (" + row + ")";
    }
    return "exists (" + row + AND + condition(filter, alias, "attrV" + index, binds) + ")";
  }

  /** The value condition of one filter over the value row {@code alias}. */
  private static String condition(AttributeListRequest.Filter filter, String alias, String bind,
      Map<String, Object> binds) {
    AttributeListRequest.Definition definition = filter.getDefinition();
    String column = valueColumn(alias, definition);
    if (definition.isDate()) {
      return dateCondition(filter, column, bind, binds);
    }
    if (definition.isNumber()) {
      return numberCondition(filter, column, bind, binds);
    }
    return textCondition(filter, column, bind, binds);
  }

  private static String numberCondition(AttributeListRequest.Filter filter, String column, String bind,
      Map<String, Object> binds) {
    List<Object> values = filter.getValues();
    binds.put(bind, values.get(0));
    switch (filter.getOperator()) {
      case AttributeListRequest.OP_BETWEEN:
        binds.put(bind + "End", values.get(1));
        return column + GTE_PARAM + bind + AND + column + " <= :" + bind + "End";
      case AttributeListRequest.OP_NOT_EQUAL:
        return column + " <> :" + bind;
      case AttributeListRequest.OP_GREATER_THAN:
        return column + " > :" + bind;
      case AttributeListRequest.OP_GREATER_OR_EQUAL:
        return column + GTE_PARAM + bind;
      case AttributeListRequest.OP_LESS_THAN:
        return column + " < :" + bind;
      case AttributeListRequest.OP_LESS_OR_EQUAL:
        return column + " <= :" + bind;
      default:
        return column + " = :" + bind;
    }
  }

  /**
   * A calendar-day condition, half-open on the next day: a stored value that carries a time still belongs to its
   * day. {@code lessThan} is strictly before the day, {@code greaterThan} strictly after it.
   */
  private static String dateCondition(AttributeListRequest.Filter filter, String column, String bind,
      Map<String, Object> binds) {
    LocalDate day = (LocalDate) filter.getValues().get(0);
    LocalDate from = null;
    LocalDate toExclusive = null;
    switch (filter.getOperator()) {
      case AttributeListRequest.OP_LESS_THAN:
        toExclusive = day;
        break;
      case AttributeListRequest.OP_LESS_OR_EQUAL:
        toExclusive = day.plusDays(1);
        break;
      case AttributeListRequest.OP_GREATER_THAN:
        from = day.plusDays(1);
        break;
      case AttributeListRequest.OP_GREATER_OR_EQUAL:
        from = day;
        break;
      case AttributeListRequest.OP_BETWEEN:
        from = day;
        toExclusive = ((LocalDate) filter.getValues().get(1)).plusDays(1);
        break;
      default:
        from = day;
        toExclusive = day.plusDays(1);
    }
    List<String> cond = new ArrayList<>();
    if (from != null) {
      cond.add(column + GTE_PARAM + bind + "From");
      binds.put(bind + "From", startOfDay(from));
    }
    if (toExclusive != null) {
      cond.add(column + " < :" + bind + "To");
      binds.put(bind + "To", startOfDay(toExclusive));
    }
    return String.join(AND, cond);
  }

  /** Text (case-insensitive public operators, case-sensitive legacy ones) and list (option keys) conditions. */
  private static String textCondition(AttributeListRequest.Filter filter, String column, String bind,
      Map<String, Object> binds) {
    Object value = filter.getValues().get(0);
    String upper = "upper(" + column + ")";
    String upperBind = "upper(:" + bind + ")";
    switch (filter.getOperator()) {
      case AttributeListRequest.OP_I_CONTAINS:
        binds.put(bind, "%" + escapeLike((String) value) + "%");
        return upper + LIKE + upperBind + LIKE_ESCAPE;
      case AttributeListRequest.OP_I_NOT_CONTAINS:
        binds.put(bind, "%" + escapeLike((String) value) + "%");
        return "not (" + upper + LIKE + upperBind + " escape '!')";
      case AttributeListRequest.OP_I_STARTS_WITH:
        binds.put(bind, escapeLike((String) value) + "%");
        return upper + LIKE + upperBind + LIKE_ESCAPE;
      case AttributeListRequest.OP_I_EQUALS:
        binds.put(bind, value);
        return upper + " = " + upperBind;
      case AttributeListRequest.OP_I_NOT_EQUAL:
        binds.put(bind, value);
        return upper + " <> " + upperBind;
      case AttributeListRequest.OP_STARTS_WITH:
        binds.put(bind, escapeLike((String) value) + "%");
        return column + " like :" + bind + LIKE_ESCAPE;
      case AttributeListRequest.OP_NOT_EQUAL:
        binds.put(bind, value);
        return column + (value instanceof Collection ? " not in (:" + bind + ")" : " <> :" + bind);
      default:
        binds.put(bind, value);
        return column + (value instanceof Collection ? " in (:" + bind + ")" : " = :" + bind);
    }
  }

  /** The value column is a {@code java.util.Date}; the writer stores a calendar date as its local midnight. */
  private static Date startOfDay(LocalDate day) {
    return Date.from(day.atStartOfDay(ZoneId.systemDefault()).toInstant());
  }

  static String escapeLike(String value) {
    return value.replace("!", "!!").replace("%", "!%").replace("_", "!_");
  }

  /** The left join on the sort's value row (and, for a list, its option), or {@code null} without an attribute sort. */
  public String getJoin() {
    return join;
  }

  /** The AND of every attribute filter, or {@code null} without one. */
  public String getPredicate() {
    return predicate;
  }

  /** The attribute sort expression ({@code nulls last}), or {@code null} without an attribute sort. */
  public String getLeadingOrder() {
    return leadingOrder;
  }

  /** The binds of the join, the predicate and the order. */
  public Map<String, Object> getIdsBinds() {
    return idsBinds;
  }

  /** The binds of the predicate alone, for the count. */
  public Map<String, Object> getCountBinds() {
    return countBinds;
  }
}
