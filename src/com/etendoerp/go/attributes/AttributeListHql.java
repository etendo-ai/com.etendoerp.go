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

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.commons.lang3.StringUtils;

/**
 * Builds the HQL of an attribute-aware NEO entity list (ETP-5977, H9) from a parsed
 * {@link AttributeListRequest}. Pure: no session, no request. Every request value is a bind parameter; the only
 * text spliced into the HQL is the server-built read predicate passed in by the caller.
 */
public final class AttributeListHql {

  private static final String AND = " and ";

  private final String idsHql;
  private final String countHql;
  private final Map<String, Object> idsBinds;
  private final Map<String, Object> countBinds;

  private AttributeListHql(String idsHql, String countHql, Map<String, Object> idsBinds,
      Map<String, Object> countBinds) {
    this.idsHql = idsHql;
    this.countHql = countHql;
    this.idsBinds = idsBinds;
    this.countBinds = countBinds;
  }

  /**
   * Builds the page query (ids, attribute-sorted when the request names a sort definition, then by id) and the
   * count query of the same filtered list, restricted to the session's readable clients and organizations.
   *
   * @param request          the parsed request
   * @param targetEntityName the DAL entity name of the listed table, queried under alias {@code e}
   * @param readPredicate    the entity's own read predicate over alias {@code e} (server built), or blank
   * @param clients          the readable client ids of the session
   * @param orgs             the readable organization ids of the session
   * @return the two HQL statements with their bind parameters
   */
  public static AttributeListHql build(AttributeListRequest request, String targetEntityName,
      String readPredicate, Collection<String> clients, Collection<String> orgs) {
    Map<String, Object> binds = new HashMap<>();
    List<String> where = new ArrayList<>();
    where.add("e.client.id in (:clients)");
    binds.put("clients", clients);
    where.add("e.organization.id in (:orgs)");
    binds.put("orgs", orgs);
    if (StringUtils.isNotBlank(readPredicate)) {
      where.add("(" + readPredicate + ")");
    }
    int filterIndex = 0;
    for (AttributeListRequest.Filter filter : request.getFilters()) {
      where.add(filter(filter, filterIndex++, binds));
    }
    String whereClause = String.join(AND, where);
    Map<String, Object> countBinds = new HashMap<>(binds);

    String join = "";
    String order = " order by e.id";
    if (request.getSortDefinition() != null) {
      join = " left join ETGO_Attr_Record_Value v with v.recordId = e.id and v.attributeDefinition.id = :sortDef"
          + " and v.client.id = e.client.id and v.organization.id in (:orgs)";
      binds.put("sortDef", request.getSortDefinition().getId());
      String column = sortColumn(request.getSortDefinition());
      order = " order by " + column + (request.isDescending() ? " desc" : " asc") + " nulls last, e.id";
    }
    return new AttributeListHql("select e.id from " + targetEntityName + " e" + join + " where " + whereClause + order,
        "select count(e.id) from " + targetEntityName + " e where " + whereClause, binds, countBinds);
  }

  /** The value column of alias {@code v} that holds the sort definition's values. */
  private static String sortColumn(AttributeListRequest.Definition sortDefinition) {
    if (sortDefinition.isNumber()) {
      return "v.numberValue";
    }
    return sortDefinition.isDate() ? "v.dateValue" : "v.textValue";
  }

  private static String filter(AttributeListRequest.Filter filter, int index, Map<String, Object> binds) {
    AttributeListRequest.Definition definition = filter.getDefinition();
    String suffix = String.valueOf(index);
    String definitionBind = "filterDef" + suffix;
    binds.put(definitionBind, definition.getId());
    List<String> cond = new ArrayList<>();
    if (filter.getMinNumber() != null) {
      cond.add("f" + suffix + ".numberValue >= :fmin" + suffix);
      binds.put("fmin" + suffix, filter.getMinNumber());
    }
    if (filter.getMaxNumber() != null) {
      cond.add("f" + suffix + ".numberValue <= :fmax" + suffix);
      binds.put("fmax" + suffix, filter.getMaxNumber());
    }
    LocalDate fromDay = filter.getMinDate();
    LocalDate toDay = filter.getMaxDate();
    if (definition.isDate() && filter.getEquals() != null) {
      fromDay = LocalDate.parse(filter.getEquals().trim());
      toDay = fromDay;
    }
    if (fromDay != null) {
      cond.add("f" + suffix + ".dateValue >= :fdateFrom" + suffix);
      binds.put("fdateFrom" + suffix, startOfDay(fromDay));
    }
    if (toDay != null) {
      // Half-open on the next day: a stored value that carries a time still belongs to its day.
      cond.add("f" + suffix + ".dateValue < :fdateTo" + suffix);
      binds.put("fdateTo" + suffix, startOfDay(toDay.plusDays(1)));
    }
    if (filter.getPrefix() != null) {
      cond.add("f" + suffix + ".textValue like :fprefix" + suffix + " escape '!'");
      binds.put("fprefix" + suffix, escapeLike(filter.getPrefix()) + "%");
    }
    if (filter.getEquals() != null && !definition.isDate()) {
      String valueProperty = definition.isNumber() ? "numberValue" : "textValue";
      cond.add("f" + suffix + "." + valueProperty + " = :feq" + suffix);
      Object value = definition.isNumber() ? new BigDecimal(filter.getEquals().trim()) : filter.getEquals();
      binds.put("feq" + suffix, value);
    }
    String alias = "f" + suffix;
    return "exists (select 1 from ETGO_Attr_Record_Value " + alias + " where " + alias + ".recordId = e.id"
        + AND + alias + ".client.id = e.client.id and " + alias + ".organization.id in (:orgs) and "
        + alias + ".attributeDefinition.id = :" + definitionBind + AND + String.join(AND, cond) + ")";
  }

  /** The value column is a {@code java.util.Date}; the writer stores a calendar date as its local midnight. */
  private static Date startOfDay(LocalDate day) {
    return Date.from(day.atStartOfDay(ZoneId.systemDefault()).toInstant());
  }

  static String escapeLike(String value) {
    return value.replace("!", "!!").replace("%", "!%").replace("_", "!_");
  }

  public String getIdsHql() {
    return idsHql;
  }

  public String getCountHql() {
    return countHql;
  }

  public Map<String, Object> getIdsBinds() {
    return idsBinds;
  }

  public Map<String, Object> getCountBinds() {
    return countBinds;
  }
}
