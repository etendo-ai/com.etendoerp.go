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

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.hibernate.FlushMode;
import org.hibernate.query.Query;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.dal.service.OBDal;
import org.openbravo.dal.service.OBQuery;
import org.openbravo.service.db.QueryTimeOutUtil;
import org.openbravo.service.json.AdvancedQueryBuilder;
import org.openbravo.service.json.DataEntityQueryService;
import org.openbravo.service.json.DefaultJsonDataService;
import org.openbravo.service.json.JsonConstants;

/**
 * Whole-set aggregate over the filters of a list GET (ETP-5778).
 *
 * <p>A list response only carries one page, so a total shown next to it (a sidebar summary) would
 * silently cover the loaded rows only. This helper lets an entity customization run ONE grouped
 * HQL query over the very same filter set the list used: the same tab where clause, read
 * predicate, grid criteria and readable org/client/active flags, with sort and paging removed.
 *
 * <p>Generic by design: it names no entity and no property. The customization supplies the select
 * and group-by clauses, which MUST be server-side constants — never text derived from the request —
 * because they are concatenated into the HQL. The row alias is {@link JsonConstants#MAIN_ALIAS}.
 *
 * <p>Handover: {@code NeoCrudHandler.handleDefault} calls {@link #remember} with the exact params it
 * fed the list query, except for {@code _distinct} (FK dropdown) and {@code _summary} (grid summary)
 * requests, which never need an aggregate; a customization's {@code afterHandle} reads them back with {@link #of} and
 * calls {@link #groupBy}. REST single and batch go through that path; MCP lists do not, so
 * {@link #of} is {@code null} there and nothing is aggregated.
 *
 * <p>List contributors (ETP-6833): a parameter a {@link NeoListContributor} narrows the list page by (a custom-field
 * filter) is not a DAL param, so {@link #groupBy} ANDs every contributor's {@link NeoListContributor#listNarrowing}
 * onto the remembered set, and a {@code _summary} fetch a contributor narrows is served by {@link #summaryResponse}
 * instead of core. The narrowing is a server-side constant predicate whose values travel as named parameters
 * (ETP-6712); nothing from the request is concatenated.
 */
public final class NeoListAggregateQuery {

  /** Context attribute holding the immutable copy of the list fetch parameters. */
  static final String ATTRIBUTE = NeoListAggregateQuery.class.getName() + ".params";

  /** Context attribute holding the list's {@code _sortBy}, kept apart so the aggregate's set never carries it. */
  static final String SORT_ATTRIBUTE = NeoListAggregateQuery.class.getName() + ".sortBy";

  private static final String ORDER_BY = "order by";

  private static final String QUERY_PROFILE = "grid";

  /** Params that shape the page or the order, never the filtered set. */
  private static final Set<String> NON_FILTER_PARAMS = Set.of(JsonConstants.SORTBY_PARAMETER,
      JsonConstants.SUMMARY_PARAMETER, JsonConstants.DISTINCT_PARAMETER,
      JsonConstants.TARGETRECORDID_PARAMETER);

  private final Map<String, String> params;

  /** The list read the params were remembered from, whose contributors narrow {@link #groupBy}; {@code null} for none. */
  private final NeoContext context;

  /** The conditions of the criteria a list contributor serves (ETP-6828); {@code null} for none. */
  private final NeoContributedCriteria contributed;

  private NeoListAggregateQuery(Map<String, String> params, NeoContext context,
      NeoContributedCriteria contributed) {
    this.params = params;
    this.context = context;
    this.contributed = contributed;
  }

  /**
   * A query over an explicit param set, for a caller that built the list params itself (the
   * {@code ?_distinct=} value fetch). The caller owns stripping {@code _distinct}, sort and
   * {@code id} BEFORE this point; the params core would otherwise misread are not re-validated.
   *
   * @param dalParams the DAL params the filtered set is built from
   * @param context   the read context, whose contributed criteria conditions (ETP-6828) the params may hold, or
   *                  {@code null}
   * @return the query over those params
   */
  static NeoListAggregateQuery forParams(Map<String, String> dalParams, NeoContext context) {
    return new NeoListAggregateQuery(Collections.unmodifiableMap(new LinkedHashMap<>(dalParams)), null,
        NeoContributedCriteria.of(context));
  }

  /**
   * Stores an immutable copy of the params a list GET fetched with, for the customization's
   * {@code afterHandle}. A {@code null} context or params is ignored.
   *
   * @param context the request context
   * @param dalParams the DAL params the list query was built from
   */
  public static void remember(NeoContext context, Map<String, String> dalParams) {
    if (context == null || dalParams == null) {
      return;
    }
    Map<String, String> copy = new LinkedHashMap<>(dalParams);
    NON_FILTER_PARAMS.forEach(copy::remove);
    context.setAttribute(ATTRIBUTE, Collections.unmodifiableMap(copy));
    context.setAttribute(SORT_ATTRIBUTE, dalParams.get(JsonConstants.SORTBY_PARAMETER));
  }

  /**
   * Returns the aggregate query for this request's list GET.
   *
   * @param context the request context
   * @return the query, or {@code null} when this request did not go through the default list path
   */
  @SuppressWarnings("unchecked")
  public static NeoListAggregateQuery of(NeoContext context) {
    if (context == null) {
      return null;
    }
    Object stored = context.getAttribute(ATTRIBUTE);
    return stored instanceof Map ? new NeoListAggregateQuery((Map<String, String>) stored, context,
        NeoContributedCriteria.of(context)) : null;
  }

  /**
   * Returns the query for this request's list GET in the list's own order: the {@link #of} params plus the
   * {@code _sortBy} that {@link #remember} kept apart, so {@link #idsPage} orders exactly as the list would.
   *
   * @param context the request context
   * @return the query, or {@code null} when this request did not go through the default list path
   */
  public static NeoListAggregateQuery sortedOf(NeoContext context) {
    NeoListAggregateQuery filtered = of(context);
    Object sortBy = filtered == null ? null : context.getAttribute(SORT_ATTRIBUTE);
    if (!(sortBy instanceof String)) {
      return filtered;
    }
    Map<String, String> sorted = new LinkedHashMap<>(filtered.params);
    sorted.put(JsonConstants.SORTBY_PARAMETER, (String) sortBy);
    return new NeoListAggregateQuery(Collections.unmodifiableMap(sorted), filtered.context, filtered.contributed);
  }

  /**
   * The remembered params without sort/summary/distinct/target-record. Exposed for tests.
   *
   * @return an unmodifiable view of the filter params
   */
  public Map<String, String> filterParams() {
    return params;
  }

  /**
   * Runs {@code select <selectClause> from <entity> as e <filters> group by <groupByClause>} over
   * the filtered set, narrowed by the list contributors' {@link NeoListContributor#listNarrowing} (ETP-6833) so a
   * total covers exactly the rows the list returns.
   *
   * @param selectClause server-side constant select expressions, aliased on {@code e}
   * @param groupByClause server-side constant group-by expressions
   * @return one {@code Object[]} per group, in select order
   * @throws NeoRefusalException when a contributor refuses a parameter it owns
   */
  public List<Object[]> groupBy(String selectClause, String groupByClause) {
    // Re-running the contributors' toggle point per call is cheap: it does real work only for a request that carries
    // attribute parameters, and it repeats a check that already passed earlier in the same request.
    NeoListNarrowing narrowing = contributorsNarrowing();
    OBQuery<BaseOBObject> obq = narrowed(createService(), null, narrowing.getPredicate(),
        narrowing.getParams(), "");
    obq.setSelectClause(selectClause);

    String hql = obq.createQuery(Object[].class).getQueryString() + " group by " + groupByClause;
    Query<Object[]> query = OBDal.getInstance().getSession().createQuery(hql, Object[].class);
    bind(query, obq.getNamedParameters());
    QueryTimeOutUtil.getInstance().setQueryTimeOut(query, QUERY_PROFILE);
    return query.list();
  }

  /**
   * The core-shaped response of a {@code _summary} fetch (ETP-6833) over the filtered set narrowed by
   * {@code narrowing}: core's own select clause (the {@code _summary} functions, validated by
   * {@link NeoQueryParamGuard}) over core's joins and where clause plus the narrowing predicate, whose values are bound
   * as named parameters. The body is the one {@code DefaultJsonDataService#fetch} answers for a summary: one data row
   * keyed by the summary fields, flagged {@code isGridSummary}.
   *
   * @param narrowing the narrowing a list contributor adds; {@link NeoListNarrowing#none()} is core's own summary
   * @return the response JSON, as a string
   * @throws JSONException when the body cannot be built
   */
  public String summaryResponse(NeoListNarrowing narrowing) throws JSONException {
    DataEntityQueryService service = createService();
    OBQuery<BaseOBObject> obq = narrowed(service, null, narrowing.getPredicate(), narrowing.getParams(), "");
    obq.setSelectClause(service.getQueryBuilder().getSelectClause());
    List<String> fields = service.getSummaryFields();
    JSONObject row = new JSONObject();
    if (fields.size() == 1) {
      Query<Object> query = obq.createQuery(Object.class);
      QueryTimeOutUtil.getInstance().setQueryTimeOut(query, QUERY_PROFILE);
      row.put(fields.get(0), query.uniqueResult());
    } else if (!fields.isEmpty()) {
      Query<Object[]> query = obq.createQuery(Object[].class);
      QueryTimeOutUtil.getInstance().setQueryTimeOut(query, QUERY_PROFILE);
      Object[] values = query.uniqueResult();
      for (int i = 0; values != null && i < values.length && i < fields.size(); i++) {
        row.put(fields.get(i), values[i]);
      }
    }
    row.put("isGridSummary", true);

    JSONObject response = new JSONObject();
    response.put(JsonConstants.RESPONSE_DATA, new JSONArray(Collections.singleton(row)));
    response.put(JsonConstants.RESPONSE_STATUS, JsonConstants.RPCREQUEST_STATUS_SUCCESS);
    response.put(JsonConstants.RESPONSE_STARTROW, 0);
    response.put(JsonConstants.RESPONSE_ENDROW, 1);
    response.put(JsonConstants.RESPONSE_TOTALROWS, 1);
    JSONObject result = new JSONObject();
    result.put(JsonConstants.RESPONSE_RESPONSE, response);
    return result.toString();
  }

  /**
   * Runs one page of {@code select distinct <projection> from <entity> as e <filters> and
   * <projection> is not null order by <projection>} over the filtered set (ETP-5561): the values a
   * filter dropdown offers, restricted to the very rows the list would return for these params.
   *
   * @param projection server-side constant projection on {@code e}, never request-derived text
   * @param extraPredicate an additional HQL predicate ANDed onto the filters, or {@code null}
   * @param extraParams named parameters that {@code extraPredicate} references, or {@code null}
   * @param firstResult zero-based offset of the page
   * @param maxResults maximum rows to return
   * @return the distinct projected values, ordered ascending
   */
  public List<Object> distinctValues(String projection, String extraPredicate,
      Map<String, Object> extraParams, int firstResult, int maxResults) {
    DataEntityQueryService service = createService();
    boolean hasWhere = !service.getQueryBuilder().getWhereClause().isBlank();
    StringBuilder where = new StringBuilder(filteredSet(service))
        .append(hasWhere ? " and " : " where ")
        .append(projection).append(" is not null");
    if (extraPredicate != null && !extraPredicate.isBlank()) {
      where.append(" and (").append(extraPredicate).append(")");
    }
    where.append(" order by ").append(projection).append(" asc");

    OBQuery<BaseOBObject> obq = buildQuery(service, where.toString());
    obq.setSelectClause("DISTINCT " + projection);
    if (extraParams != null) {
      Map<String, Object> named = new LinkedHashMap<>();
      if (obq.getNamedParameters() != null) {
        named.putAll(obq.getNamedParameters());
      }
      named.putAll(extraParams);
      obq.setNamedParameters(named);
    }

    obq.setFirstResult(firstResult);
    obq.setMaxResult(maxResults);
    Query<Object> query = obq.createQuery(Object.class);
    QueryTimeOutUtil.getInstance().setQueryTimeOut(query, QUERY_PROFILE);
    return query.list();
  }

  /**
   * One page of record ids of the filtered set, in an order the DAL sort cannot express (the
   * {@code _sortBy} grammar only knows property paths). Used by {@link NeoOrderedListPage}.
   *
   * @param orderByClause server-side constant HQL order-by expressions on {@code e}; it may embed
   *     integers and constants the server validated, never text derived from the request
   * @param firstResult zero-based offset of the page
   * @param maxResults maximum ids to return
   * @return the ids of the page, in the requested order
   */
  public List<String> orderedIds(String orderByClause, int firstResult, int maxResults) {
    DataEntityQueryService service = createService();
    OBQuery<BaseOBObject> obq = buildQuery(service,
        filteredSet(service) + " order by " + orderByClause);
    obq.setSelectClause("e.id");
    obq.setFirstResult(firstResult);
    obq.setMaxResult(maxResults);
    Query<Object> query = obq.createQuery(Object.class);
    QueryTimeOutUtil.getInstance().setQueryTimeOut(query, QUERY_PROFILE);
    return query.list().stream().map(String::valueOf).collect(Collectors.toList());
  }

  /**
   * One page of record ids of the filtered set narrowed by an extra predicate, in the order of the extra
   * leading expressions followed by the list's own order (core's {@code _sortBy} order, which always ends in
   * the id). Every fragment is a server-side constant on {@code e}; request values travel in
   * {@code extraParams}, whose names must not start with core's {@code alias_} nor be one of OBQuery's
   * {@code _dal_*} names (its readable client/organization filters): either would overwrite a core value.
   * Needs core's alias mode
   * ({@code _use_alias}, always set by the REST list path) so the main alias is {@code e}. Read only: the session
   * is not flushed.
   *
   * @param extraJoin a join placed after core's own joins (it may reference {@code e}), or {@code null}
   * @param extraPredicate an HQL predicate ANDed onto the filters, or {@code null}
   * @param extraParams the named parameters of the join, the predicate and the order, or {@code null}
   * @param leadingOrder order-by expressions placed before the list's own order, or {@code null}
   * @param firstResult zero-based offset of the page
   * @param maxResults maximum ids to return
   * @return the ids of the page, in order
   */
  public List<String> idsPage(String extraJoin, String extraPredicate, Map<String, Object> extraParams,
      String leadingOrder, int firstResult, int maxResults) {
    DataEntityQueryService service = createService();
    String coreOrder = service.getQueryBuilder().getOrderByClause().trim();
    if (coreOrder.startsWith(ORDER_BY)) {
      coreOrder = coreOrder.substring(ORDER_BY.length()).trim();
    }
    String order = joinNonBlank(leadingOrder, coreOrder);
    OBQuery<BaseOBObject> obq = narrowed(service, extraJoin, extraPredicate, extraParams,
        order.isEmpty() ? "" : " " + ORDER_BY + " " + order);
    obq.setSelectClause(JsonConstants.MAIN_ALIAS + ".id");
    obq.setFirstResult(firstResult);
    obq.setMaxResult(maxResults);
    Query<Object> query = obq.createQuery(Object.class);
    query.setHibernateFlushMode(FlushMode.MANUAL);
    QueryTimeOutUtil.getInstance().setQueryTimeOut(query, QUERY_PROFILE);
    return query.list().stream().map(String::valueOf).collect(Collectors.toList());
  }

  /**
   * Number of records of the filtered set narrowed by an extra predicate, the count of {@link #idsPage}
   * without its join (the join must not change the number of rows). Read only: the session is not flushed.
   *
   * @param extraPredicate an HQL predicate ANDed onto the filters, or {@code null}
   * @param extraParams the named parameters of the predicate, or {@code null}; same naming rule as
   *     {@link #idsPage}: never {@code alias_*} nor {@code _dal_*}
   * @return the total
   */
  public long count(String extraPredicate, Map<String, Object> extraParams) {
    OBQuery<BaseOBObject> obq = narrowed(createService(), null, extraPredicate, extraParams, "");
    obq.setSelectClause("count(" + JsonConstants.MAIN_ALIAS + ".id)");
    Query<Long> query = obq.createQuery(Long.class);
    query.setHibernateFlushMode(FlushMode.MANUAL);
    QueryTimeOutUtil.getInstance().setQueryTimeOut(query, QUERY_PROFILE);
    return query.uniqueResult();
  }

  /** Core's joins, the extra join, core's where plus the extra predicate, then {@code orderBy}. */
  private OBQuery<BaseOBObject> narrowed(DataEntityQueryService service, String extraJoin,
      String extraPredicate, Map<String, Object> extraParams, String orderBy) {
    AdvancedQueryBuilder builder = service.getQueryBuilder();
    StringBuilder hql = new StringBuilder(joins(builder));
    if (extraJoin != null && !extraJoin.isBlank()) {
      hql.append(' ').append(extraJoin).append(' ');
    }
    String where = builder.getWhereClause();
    hql.append(where);
    if (extraPredicate != null && !extraPredicate.isBlank()) {
      hql.append(where.isBlank() ? " where " : " and ").append('(').append(extraPredicate).append(')');
    }
    hql.append(orderBy);
    OBQuery<BaseOBObject> obq = buildQuery(service, hql.toString());
    if (extraParams != null && !extraParams.isEmpty()) {
      Map<String, Object> named = new LinkedHashMap<>();
      if (obq.getNamedParameters() != null) {
        named.putAll(obq.getNamedParameters());
      }
      named.putAll(extraParams);
      obq.setNamedParameters(named);
    }
    return obq;
  }

  private static String joinNonBlank(String first, String second) {
    if (first == null || first.isBlank()) {
      return second == null ? "" : second;
    }
    return second == null || second.isBlank() ? first : first + ", " + second;
  }

  /**
   * Number of records of the filtered set (no sort, no paging).
   *
   * @return the total
   */
  public int count() {
    return buildQuery().count();
  }

  /** Every list contributor's narrowing of the remembered list read, or none when there is no such read. */
  private NeoListNarrowing contributorsNarrowing() {
    return context == null ? NeoListNarrowing.none() : NeoListContributors.listNarrowing(context);
  }

  private DataEntityQueryService createService() {
    return new FilterQueryServiceFactory().create(params);
  }

  private OBQuery<BaseOBObject> buildQuery() {
    DataEntityQueryService service = createService();
    return buildQuery(service, filteredSet(service));
  }

  /** Core's joins and where clause. */
  private String filteredSet(DataEntityQueryService service) {
    return contributed == null ? service.getWhereClause()
        : joins(service.getQueryBuilder()) + service.getQueryBuilder().getWhereClause();
  }

  /**
   * Core's joins. It inner joins a reference used in a nested OR, which drops the rows whose reference is empty even
   * when another branch of the OR matches them: with a contributed condition in the tree they are left joins.
   */
  private String joins(AdvancedQueryBuilder builder) {
    String joins = builder.getJoinClause();
    return contributed == null ? joins : joins.replace(" inner join ", " left join ");
  }

  /**
   * The OBQuery over {@code where}, carrying the service's readable/active flags and params, with
   * the contributed conditions of the criteria resolved (ETP-6828).
   */
  private OBQuery<BaseOBObject> buildQuery(DataEntityQueryService service, String where) {
    Map<String, Object> named = service.getQueryBuilder().getNamedParameters();
    String hql = contributed == null ? where : contributed.resolve(where, named);
    OBQuery<BaseOBObject> obq = OBDal.getInstance().createQuery(service.getEntityName(), hql);
    obq.setFilterOnReadableClients(service.isFilterOnReadableClients());
    obq.setFilterOnReadableOrganization(service.isFilterOnReadableOrganizations());
    if (service.getQueryBuilder().hasOrganizationParameter()) {
      obq.setFilterOnReadableOrganization(false);
    }
    if (!service.isFilterOnActive()) {
      obq.setFilterOnActive(false);
    }
    obq.setNamedParameters(named);
    return obq;
  }

  private static void bind(Query<?> query, Map<String, Object> named) {
    if (named == null) {
      return;
    }
    for (Map.Entry<String, Object> entry : named.entrySet()) {
      Object value = entry.getValue();
      if (value instanceof Collection<?>) {
        query.setParameterList(entry.getKey(), (Collection<?>) value);
      } else if (value instanceof String[]) {
        query.setParameterList(entry.getKey(), (String[]) value);
      } else {
        query.setParameter(entry.getKey(), value);
      }
    }
  }

  /**
   * {@link DefaultJsonDataService#createSetQueryService(Map, boolean)} is protected and is the only
   * place that turns grid params (criteria, where clause, org filter) into a query service, so
   * reaching it needs a subclass.
   */
  private static final class FilterQueryServiceFactory extends DefaultJsonDataService {
    DataEntityQueryService create(Map<String, String> params) {
      return createSetQueryService(new java.util.HashMap<>(params), true);
    }
  }
}
