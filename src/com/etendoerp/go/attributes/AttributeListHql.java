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

import java.util.ArrayList;
import java.util.Collection;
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
   * @param request       the parsed request
   * @param readPredicate the entity's own read predicate over alias {@code e} (server built), or blank
   * @param clients       the readable client ids of the session
   * @param orgs          the readable organization ids of the session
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
    String whereClause = String.join(" and ", where);
    Map<String, Object> countBinds = new HashMap<>(binds);

    String join = "";
    String order = " order by e.id";
    if (request.getSortDefinition() != null) {
      AttributeListRequest.Definition sortDefinition = request.getSortDefinition();
      join = " left join ETGO_Attr_Record_Value v with v.recordId = e.id and v.attributeDefinition.id = :sortDef"
          + " and v.client.id = e.client.id and v.organization.id in (:orgs) and "
          + scopePredicate(sortDefinition, "e", "sortScopeDef", binds);
      binds.put("sortDef", request.getSortDefinition().getId());
      String column = request.getSortDefinition().isNumber() ? "v.numberValue"
          : request.getSortDefinition().isDate() ? "v.dateValue" : "v.textValue";
      order = " order by " + column + (request.isDescending() ? " desc" : " asc") + " nulls last, e.id";
    }
    return new AttributeListHql("select e.id from " + targetEntityName + " e" + join + " where " + whereClause + order,
        "select count(e.id) from " + targetEntityName + " e where " + whereClause, binds, countBinds);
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
    if (filter.getMinDate() != null) {
      cond.add("f" + suffix + ".dateValue >= :fdateMin" + suffix);
      binds.put("fdateMin" + suffix, filter.getMinDate());
    }
    if (filter.getMaxDate() != null) {
      cond.add("f" + suffix + ".dateValue <= :fdateMax" + suffix);
      binds.put("fdateMax" + suffix, filter.getMaxDate());
    }
    if (filter.getPrefix() != null) {
      cond.add("f" + suffix + ".textValue like :fprefix" + suffix + " escape '!'");
      binds.put("fprefix" + suffix, escapeLike(filter.getPrefix()) + "%");
    }
    if (filter.getEquals() != null) {
      String valueProperty = definition.isNumber() ? "numberValue"
          : definition.isDate() ? "dateValue" : "textValue";
      cond.add("f" + suffix + "." + valueProperty + " = :feq" + suffix);
      Object value = definition.isNumber() ? new java.math.BigDecimal(filter.getEquals().trim())
          : definition.isDate() ? java.time.LocalDate.parse(filter.getEquals()) : filter.getEquals();
      binds.put("feq" + suffix, value);
    }
    String alias = "f" + suffix;
    return "exists (select 1 from ETGO_Attr_Record_Value " + alias + " where " + alias + ".recordId = e.id"
        + " and " + alias + ".client.id = e.client.id and " + alias + ".organization.id in (:orgs) and "
        + alias + ".attributeDefinition.id = :" + definitionBind + " and " + String.join(" and ", cond) + ") and "
        + scopePredicate(definition, "e", "filterScopeDef" + suffix, binds);
  }

  private static String scopePredicate(AttributeListRequest.Definition definition, String rowAlias,
      String definitionBind, Map<String, Object> binds) {
    binds.put(definitionBind, definition.getId());
    String scopeBase = "select 1 from ETGO_AttrDefCategory s where s.attributeDefinition.id = :"
        + definitionBind + " and s.client.id = s.attributeDefinition.client.id";
    String noScopes = "(exists (select 1 from ETGO_AttrDef d where d.id = :" + definitionBind
        + " and d.global = true) and not exists (" + scopeBase + "))";
    if (StringUtils.isBlank(definition.getCategorizerProperty())) {
      return noScopes;
    }
    String matchingScope = "exists (" + scopeBase + " and s.active = true"
        + " and s.categorizerValueID = "
        + rowAlias + "." + definition.getCategorizerProperty() + ".id)";
    return "(" + noScopes + " or " + matchingScope + ")";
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
