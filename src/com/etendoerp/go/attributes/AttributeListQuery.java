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

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;

import com.etendoerp.go.schemaforge.NeoContext;
import com.etendoerp.go.schemaforge.NeoRefusalException;
import com.etendoerp.go.schemaforge.NeoListAggregateQuery;
import com.etendoerp.go.schemaforge.NeoListNarrowing;
import com.etendoerp.go.schemaforge.NeoListPage;
import com.etendoerp.go.schemaforge.data.ETGOAttrDef;
import com.etendoerp.go.schemaforge.data.SFSpec;

/**
 * Filter and sort a NEO entity list by an attribute value (ETP-5977, H9; ETP-6591): the DAL side. Parsing is
 * {@link AttributeListRequest}, the HQL fragments are {@link AttributeListHql}; this class resolves the
 * definitions the request names and runs the page and count on top of core's own query for the same list
 * parameters ({@link NeoListAggregateQuery#sortedOf}): the list's {@code criteria}, {@code _sortBy}, tab where
 * clause, read predicate, readable client/organization and active filters are all core's, so the page holds
 * exactly the rows a normal list with the same parameters returns, filtered further by the attributes. With an
 * attribute sort the order is {@code attribute value [asc|desc] nulls last}, then the list's own order (which
 * always ends in the id). A request with no attribute parameter is not touched.
 */
public final class AttributeListQuery {

  static final String MSG_LIST_READ_ONLY = "ETGO_CustomFieldsListReadOnly";
  static final String MSG_DEFINITION_NOT_USABLE = "ETGO_CustomFieldsDefinitionNotUsable";

  /** Above any legitimate export (SPA MAX_REPORT_ROWS); bounds the id list NeoCustomListPage splices into HQL. */
  private static final int MAX_PAGE = 10000;

  private AttributeListQuery() {
  }

  /**
   * Reads one page of the window's header list filtered and/or sorted by attribute values: the ids of the page
   * and the total (exact when {@code _noCount=false}, otherwise inferred from the page).
   *
   * @param context the REST list read context; its AD tab identifies the target table, and its default list path
   *                remembered the DAL params the list is fetched with
   * @return the page, or {@code null} when the request names no attribute filter or sort
   * @throws NeoRefusalException (400, keyed and worded in the request language) when an attribute parameter is
   *     invalid, the request is a read by id (it has no list read predicate; the toggle point
   *     {@link CustomFieldsFlag#refusalForListParameters} refuses it first), or it is not a list read
   */
  public static NeoListPage page(NeoContext context) {
    Map<String, String> q = context.getQueryParams();
    if (!AttributeListRequest.applies(q)) {
      return null;
    }
    // A query-string id makes this a read by id, which carries no list read predicate
    // (NeoReadPredicates.forRestListGet): the page and its count must not run without it.
    if (context.isReadById()) {
      throw new NeoRefusalException(AttributeListRequest.refusalWithRecordId(context),
          AttributeListRequest.MSG_WITH_RECORD_ID);
    }
    if (!CustomFieldTargets.isHeaderRequest(context)) {
      throw new NeoRefusalException(CustomFieldTargets.windowNotAllowed(400), CustomFieldTargets.MSG_WINDOW_NOT_ALLOWED);
    }
    NeoListAggregateQuery list = NeoListAggregateQuery.sortedOf(context);
    if (list == null) {
      throw AttributeListRequest.invalid(MSG_LIST_READ_ONLY);
    }
    AttributeListHql hql = hql(context);

    int start = parseInt(q.get("_startRow"), 0);
    int size = Math.min(Math.max(parseInt(q.get("_endRow"), 99) - start + 1, 1), MAX_PAGE);
    List<String> page = list.idsPage(hql.getJoin(), hql.getPredicate(), hql.getIdsBinds(), hql.getLeadingOrder(),
        start, size);

    long total;
    if ("false".equalsIgnoreCase(q.get("_noCount"))) {
      total = list.count(hql.getPredicate(), hql.getCountBinds());
    } else {
      // Same inference core makes without an exact count: what was read, plus one when the page is full.
      total = (long) start + page.size() + (page.size() >= size ? 1 : 0);
    }
    return new NeoListPage(page, total);
  }

  /**
   * The attribute filter of a read over the list's filtered set other than the page itself: a
   * {@code ?_distinct=<field>} value fetch (ETP-6832), a {@code _summary} fetch and the list's whole-set aggregates
   * (ETP-6833). It is the same {@code exists} predicate and binds the list page ANDs onto core's query
   * ({@link AttributeListHql}), so the values and totals are those of the rows the list returns. The attribute sort
   * does not apply: neither has a row order. The caller ran the toggle point
   * ({@link CustomFieldsFlag#refusalForListParameters}) first.
   *
   * @param context the list read context
   * @return the predicate and its binds, or {@link NeoListNarrowing#none()} when the request names no attribute
   *     filter
   * @throws NeoRefusalException (400, keyed and worded in the request language) when an attribute parameter is
   *     invalid
   */
  public static NeoListNarrowing narrowing(NeoContext context) {
    if (!AttributeListRequest.applies(context.getQueryParams())) {
      return NeoListNarrowing.none();
    }
    // The window check already ran at the toggle point (CustomFieldsListContributor#listNarrowing).
    AttributeListHql hql = hql(context);
    return NeoListNarrowing.of(hql.getPredicate(), hql.getCountBinds());
  }

  /**
   * The predicate of one attribute condition of the list's {@code criteria} tree (ETP-6828), which core ORs or ANDs
   * with the native ones around it. The caller ran the toggle point first.
   *
   * @param context   the list read context
   * @param condition the condition, in the form of an {@code attrFilters} entry
   * @param index     zero-based position among the request's criteria conditions
   * @return the predicate and its binds
   * @throws NeoRefusalException (400, keyed and worded in the request language) when it is invalid or one too many
   */
  static NeoListNarrowing criteriaPredicate(NeoContext context, JSONObject condition, int index) {
    if (index >= AttributeListRequest.MAX_FILTERS) {
      throw AttributeListRequest.invalid(AttributeListRequest.MSG_TOO_MANY_FILTERS,
          AttributeListRequest.CRITERIA_FILTER, AttributeListRequest.MAX_FILTERS);
    }
    requireClientAndOrganization(context);
    SFSpec targetSpec = context.getSfEntity().getETGOSFSpec();
    AttributeListRequest.Filter filter = AttributeListRequest.parseFilterObject(condition,
        AttributeListRequest.CRITERIA_FILTER, id -> definition(id, targetSpec));
    AttributeListHql hql = AttributeListHql.ofCriteria(filter, index, readableOrganizations());
    return NeoListNarrowing.of(hql.getPredicate(), hql.getCountBinds());
  }

  /** The fragments read {@code e.client} and {@code e.organization}: the listed table must carry them. */
  private static void requireClientAndOrganization(NeoContext context) {
    AttributeTargetResolver.entity(context.getAdTab() == null ? null : context.getAdTab().getTable());
  }

  private static List<String> readableOrganizations() {
    return Arrays.asList(OBContext.getOBContext().getReadableOrganizations());
  }

  /** The attribute fragments of a header list request: its definitions resolved, its parameters parsed. */
  private static AttributeListHql hql(NeoContext context) {
    requireClientAndOrganization(context);
    SFSpec targetSpec = context.getSfEntity().getETGOSFSpec();
    AttributeListRequest request = AttributeListRequest.parse(context.getQueryParams(),
        id -> definition(id, targetSpec));
    return AttributeListHql.build(request, readableOrganizations());
  }

  /** The definition must be active, belong to the request's window (spec) and to a readable client. */
  private static AttributeListRequest.Definition definition(String id, SFSpec targetSpec) {
    ETGOAttrDef def = OBDal.getInstance().get(ETGOAttrDef.class, id);
    boolean usable = def != null && def.isActive()
        && def.getSpec() != null && targetSpec != null
        && def.getSpec().getId().equals(targetSpec.getId())
        && Arrays.asList(OBContext.getOBContext().getReadableClients()).contains(def.getClient().getId());
    if (!usable) {
      throw AttributeListRequest.invalid(MSG_DEFINITION_NOT_USABLE);
    }
    String dataType = def.getDataType();
    return new AttributeListRequest.Definition(def.getId(), "N".equals(dataType), "D".equals(dataType),
        "L".equals(dataType));
  }

  private static int parseInt(String value, int fallback) {
    try {
      return value == null ? fallback : Integer.parseInt(value.trim());
    } catch (NumberFormatException e) {
      return fallback;
    }
  }
}
