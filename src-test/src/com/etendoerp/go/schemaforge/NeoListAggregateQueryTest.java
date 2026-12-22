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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.fail;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.hibernate.FlushMode;
import org.hibernate.query.Query;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Answers;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.base.weld.WeldUtils;
import org.openbravo.dal.service.OBDal;
import org.openbravo.dal.service.OBQuery;
import org.openbravo.service.db.QueryTimeOutUtil;
import org.openbravo.service.json.AdvancedQueryBuilder;
import org.openbravo.service.json.DataEntityQueryService;

/**
 * Unit tests for the parameter handover of {@link NeoListAggregateQuery}, and for the HQL that
 * {@link NeoListAggregateQuery#idsPage} and {@link NeoListAggregateQuery#count(String, Map)} lay on
 * top of core's query service (mocked here). The grouped HQL itself is covered by
 * NeoListAggregateQueryIntegrationTest.
 *
 * @covers com.etendoerp.go.schemaforge.NeoListAggregateQuery
 */
public class NeoListAggregateQueryTest {

  private static NeoContext ctx() {
    return NeoContext.builder().specName("s").entityName("e").httpMethod("GET")
        .endpointType(NeoEndpointType.CRUD).build();
  }

  private static Map<String, String> params() {
    Map<String, String> p = new HashMap<>();
    p.put("_startRow", "0");
    p.put("_endRow", "100");
    p.put("_sortBy", "name");
    p.put("_summary", "sum");
    p.put("_distinct", "x");
    p.put("_targetRecordId", "abc");
    p.put("criteria", "{}");
    return p;
  }

  @Test
  public void ofIsNullWhenNothingWasRemembered() {
    assertNull(NeoListAggregateQuery.of(ctx()));
    assertNull(NeoListAggregateQuery.of(null));
  }

  @Test
  public void rememberIgnoresNullContextOrParams() {
    NeoListAggregateQuery.remember(null, params());
    NeoContext c = ctx();
    NeoListAggregateQuery.remember(c, null);
    assertNull(NeoListAggregateQuery.of(c));
  }

  @Test
  public void rememberThenOfRoundTripsAndDropsNonFilterParams() {
    NeoContext c = ctx();
    NeoListAggregateQuery.remember(c, params());

    NeoListAggregateQuery q = NeoListAggregateQuery.of(c);
    assertNotNull(q);
    Map<String, String> filter = q.filterParams();
    assertFalse(filter.containsKey("_sortBy"));
    assertFalse(filter.containsKey("_summary"));
    assertFalse(filter.containsKey("_distinct"));
    assertFalse(filter.containsKey("_targetRecordId"));
    assertEquals("0", filter.get("_startRow"));
    assertEquals("100", filter.get("_endRow"));
    assertEquals("{}", filter.get("criteria"));
  }

  @Test
  public void storedCopyIsImmutableAndDetachedFromTheCallersMap() {
    NeoContext c = ctx();
    Map<String, String> source = params();
    NeoListAggregateQuery.remember(c, source);

    source.put("criteria", "changed");
    source.remove("_startRow");
    Map<String, String> filter = NeoListAggregateQuery.of(c).filterParams();
    assertEquals("{}", filter.get("criteria"));
    assertEquals("0", filter.get("_startRow"));
    try {
      filter.put("k", "v");
      fail("the stored map must be unmodifiable");
    } catch (UnsupportedOperationException expected) {
      // expected
    }
  }

  @Test
  public void forParamsCopiesTheMapDefensivelyAndKeepsItUnmodifiable() {
    Map<String, String> source = params();
    NeoListAggregateQuery q = NeoListAggregateQuery.forParams(source, null);

    source.put("criteria", "changed");
    source.remove("_startRow");

    Map<String, String> filter = q.filterParams();
    assertEquals("{}", filter.get("criteria"));
    assertEquals("0", filter.get("_startRow"));
    assertEquals(params(), filter);
    try {
      filter.put("k", "v");
      fail("the params of a forParams query must be unmodifiable");
    } catch (UnsupportedOperationException expected) {
      // expected
    }
  }

  @Test
  public void forParamsLeavesStrippingToTheCaller() {
    // Unlike remember(), forParams trusts the caller: the distinct fetch strips _distinct, sort
    // and id itself before the query service is created.
    NeoListAggregateQuery q = NeoListAggregateQuery.forParams(params(), null);

    assertEquals("x", q.filterParams().get("_distinct"));
    assertEquals("name", q.filterParams().get("_sortBy"));
  }

  @Test
  public void rememberDoesNotMutateTheCallersParams() {
    Map<String, String> source = params();
    NeoListAggregateQuery.remember(ctx(), source);
    assertTrue(source.containsKey("_sortBy"));
  }

  @Test
  public void sortedOfIsNullWhenNothingWasRemembered() {
    assertNull(NeoListAggregateQuery.sortedOf(null));
    assertNull(NeoListAggregateQuery.sortedOf(ctx()));
  }

  @Test
  public void sortedOfAddsBackTheRememberedSortWhileOfStillDropsIt() {
    NeoContext c = ctx();
    NeoListAggregateQuery.remember(c, params());

    Map<String, String> sorted = NeoListAggregateQuery.sortedOf(c).filterParams();
    assertEquals("name", sorted.get("_sortBy"));
    assertEquals("{}", sorted.get("criteria"));
    assertFalse(sorted.containsKey("_summary"));
    assertFalse(sorted.containsKey("_distinct"));
    assertFalse(sorted.containsKey("_targetRecordId"));
    assertFalse(NeoListAggregateQuery.of(c).filterParams().containsKey("_sortBy"));
    try {
      sorted.put("k", "v");
      fail("the params of a sortedOf query must be unmodifiable");
    } catch (UnsupportedOperationException expected) {
      // expected
    }
  }

  @Test
  public void sortedOfWithoutARememberedSortIsTheFilteredSet() {
    NeoContext c = ctx();
    Map<String, String> unsorted = params();
    unsorted.remove("_sortBy");
    NeoListAggregateQuery.remember(c, unsorted);

    Map<String, String> sorted = NeoListAggregateQuery.sortedOf(c).filterParams();
    assertFalse(sorted.containsKey("_sortBy"));
    assertEquals(NeoListAggregateQuery.of(c).filterParams(), sorted);
  }

  // ---- idsPage / count over a mocked core query service ----

  private static final String ENTITY = "Product";

  private MockedStatic<OBDal> dalStatic;
  private MockedStatic<QueryTimeOutUtil> timeoutStatic;
  private MockedConstruction<?> factories;
  private final List<Map<String, String>> serviceParams = new ArrayList<>();
  private AdvancedQueryBuilder builder;
  private DataEntityQueryService service;
  private OBDal dal;
  @SuppressWarnings("rawtypes")
  private OBQuery obq;
  @SuppressWarnings("rawtypes")
  private Query query;

  @Before
  @SuppressWarnings("unchecked")
  public void mockCoreQueryService() throws Exception {
    builder = mock(AdvancedQueryBuilder.class);
    when(builder.getJoinClause()).thenReturn("");
    when(builder.getWhereClause()).thenReturn("");
    when(builder.getOrderByClause()).thenReturn("");
    when(builder.getNamedParameters()).thenReturn(new HashMap<>());
    service = mock(DataEntityQueryService.class);
    when(service.getQueryBuilder()).thenReturn(builder);
    when(service.getEntityName()).thenReturn(ENTITY);
    when(service.isFilterOnActive()).thenReturn(true);

    query = mock(Query.class);
    obq = mock(OBQuery.class);
    when(obq.createQuery(any(Class.class))).thenReturn(query);
    dal = mock(OBDal.class);
    when(dal.createQuery(anyString(), anyString())).thenReturn(obq);

    dalStatic = mockStatic(OBDal.class);
    dalStatic.when(OBDal::getInstance).thenReturn(dal);
    timeoutStatic = mockStatic(QueryTimeOutUtil.class);
    timeoutStatic.when(QueryTimeOutUtil::getInstance).thenReturn(mock(QueryTimeOutUtil.class));

    // The factory is the private DefaultJsonDataService subclass; DefaultJsonDataService's static
    // initialiser asks Weld for its singleton, so keep Weld stubbed while it is first loaded.
    try (MockedStatic<WeldUtils> weld = mockStatic(WeldUtils.class)) {
      Class<?> factory = Class.forName(NeoListAggregateQuery.class.getName() + "$FilterQueryServiceFactory");
      factories = mockConstruction(factory, withSettings().defaultAnswer(inv -> {
        if ("create".equals(inv.getMethod().getName())) {
          serviceParams.add(new HashMap<>((Map<String, String>) inv.getArgument(0)));
          return service;
        }
        return Answers.RETURNS_DEFAULTS.answer(inv);
      }));
    }
  }

  @After
  public void closeStatics() {
    if (factories != null) {
      factories.close();
    }
    if (timeoutStatic != null) {
      timeoutStatic.close();
    }
    if (dalStatic != null) {
      dalStatic.close();
    }
  }

  private static NeoListAggregateQuery filtered() {
    return NeoListAggregateQuery.forParams(Map.of("criteria", "{}"), null);
  }

  private String hql() {
    ArgumentCaptor<String> where = ArgumentCaptor.forClass(String.class);
    verify(dal).createQuery(org.mockito.ArgumentMatchers.eq(ENTITY), where.capture());
    return where.getValue();
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> boundParams() {
    ArgumentCaptor<Map<String, Object>> named = ArgumentCaptor.forClass(Map.class);
    verify(obq, org.mockito.Mockito.atLeastOnce()).setNamedParameters(named.capture());
    return named.getValue();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void idsPageOpensAnEmptyWhereAndPutsTheLeadingOrderBeforeCoresStrippedOrder() {
    when(builder.getOrderByClause()).thenReturn(" order by e.name desc, e.id desc ");
    when(query.list()).thenReturn(List.of("ID1", "ID2"));

    List<String> ids = filtered().idsPage(null, "x.v = :attrV0", Map.of("attrV0", 1), "attrv.textValue asc",
        20, 10);

    assertEquals(List.of("ID1", "ID2"), ids);
    assertEquals(" where (x.v = :attrV0) order by attrv.textValue asc, e.name desc, e.id desc", hql());
    verify(obq).setSelectClause("e.id");
    verify(obq).setFirstResult(20);
    verify(obq).setMaxResult(10);
    verify(query).setHibernateFlushMode(FlushMode.MANUAL);
  }

  @Test
  public void idsPageWithABlankCoreOrderAndNoLeadingOrderHasNoOrderBy() {
    when(builder.getOrderByClause()).thenReturn("   ");
    when(query.list()).thenReturn(List.of());

    filtered().idsPage(null, null, null, null, 0, 5);

    assertEquals("", hql());
  }

  @Test
  public void idsPageWithABlankCoreOrderKeepsTheLeadingOrderAlone() {
    when(builder.getOrderByClause()).thenReturn("");
    when(query.list()).thenReturn(List.of());

    filtered().idsPage(null, null, null, "attrv.numberValue desc nulls last", 0, 5);

    assertEquals(" order by attrv.numberValue desc nulls last", hql());
  }

  @Test
  public void idsPageWithoutALeadingOrderKeepsCoresOrder() {
    when(builder.getOrderByClause()).thenReturn("order by e.id");
    when(query.list()).thenReturn(List.of());

    filtered().idsPage("  ", "", null, "  ", 0, 5);

    assertEquals(" order by e.id", hql());
  }

  @Test
  public void idsPagePlacesTheExtraJoinAfterCoresJoinsAndAndsThePredicateOntoCoresWhere() {
    when(builder.getJoinClause()).thenReturn(" left join e.productCategory as join_0");
    when(builder.getWhereClause()).thenReturn(" where join_0.name = :alias_0");
    when(builder.getOrderByClause()).thenReturn(" order by e.id");
    when(query.list()).thenReturn(List.of());

    filtered().idsPage("left join V attrv with attrv.recordId = e.id", "exists (x)", null, null, 0, 5);

    assertEquals(" left join e.productCategory as join_0 left join V attrv with attrv.recordId = e.id "
        + " where join_0.name = :alias_0 and (exists (x)) order by e.id", hql());
  }

  @Test
  public void idsPageMergesTheExtraParamsWithCoresAliasParams() {
    Map<String, Object> core = new LinkedHashMap<>();
    core.put("alias_0", "Bebidas");
    when(builder.getNamedParameters()).thenReturn(core);
    when(obq.getNamedParameters()).thenReturn(core);
    when(query.list()).thenReturn(List.of());

    filtered().idsPage(null, "p", Map.of("attrV0", "x", "attrSortDef", "D"), null, 0, 5);

    Map<String, Object> bound = boundParams();
    assertEquals(Map.of("alias_0", "Bebidas", "attrV0", "x", "attrSortDef", "D"), bound);
    assertEquals("core's own map is not mutated", Map.of("alias_0", "Bebidas"), core);
  }

  @Test
  public void idsPageWithNoExtraParamsBindsCoresParamsOnly() {
    Map<String, Object> core = Map.of("alias_0", "Bebidas");
    when(builder.getNamedParameters()).thenReturn(core);
    when(query.list()).thenReturn(List.of());

    filtered().idsPage(null, null, Map.of(), null, 0, 5);

    verify(obq, times(1)).setNamedParameters(anyMap());
    assertEquals(core, boundParams());
  }

  @Test
  public void countRunsWithoutTheJoinAndTheOrderAndDoesNotFlush() {
    when(builder.getJoinClause()).thenReturn(" left join e.productCategory as join_0");
    when(builder.getWhereClause()).thenReturn(" where join_0.name = :alias_0");
    when(builder.getOrderByClause()).thenReturn(" order by e.id");
    when(builder.getNamedParameters()).thenReturn(Map.of("alias_0", "Bebidas"));
    when(obq.getNamedParameters()).thenReturn(Map.of("alias_0", "Bebidas"));
    when(query.uniqueResult()).thenReturn(42L);

    long total = filtered().count("exists (x)", Map.of("attrV0", "v"));

    assertEquals(42L, total);
    assertEquals(" left join e.productCategory as join_0 where join_0.name = :alias_0 and (exists (x))", hql());
    verify(obq).setSelectClause("count(e.id)");
    verify(query).setHibernateFlushMode(FlushMode.MANUAL);
    assertEquals(Map.of("alias_0", "Bebidas", "attrV0", "v"), boundParams());
  }

  @Test
  public void countWithANullPredicateIsCoresFilteredSet() {
    when(builder.getWhereClause()).thenReturn(" where e.active = true");
    when(query.uniqueResult()).thenReturn(7L);

    assertEquals(7L, filtered().count(null, null));
    assertEquals(" where e.active = true", hql());
  }

  @Test
  public void theListOrderReachesCoreOnlyThroughSortedOf() {
    NeoContext c = ctx();
    NeoListAggregateQuery.remember(c, params());
    when(query.list()).thenReturn(List.of());
    when(query.uniqueResult()).thenReturn(0L);

    NeoListAggregateQuery.of(c).count(null, null);
    NeoListAggregateQuery.sortedOf(c).idsPage(null, null, null, null, 0, 5);

    assertEquals(2, serviceParams.size());
    assertFalse("of() feeds core without _sortBy", serviceParams.get(0).containsKey("_sortBy"));
    assertEquals("name", serviceParams.get(1).get("_sortBy"));
  }

  // ---- groupBy / summaryResponse and the list contributors' narrowing (ETP-6833) ----

  private static final String HOSTILE = "x' or '1'='1";

  private static final NeoListNarrowing ATTR = NeoListNarrowing.of(
      "exists (select 1 from V v where v.recordId = e.id and v.textValue = :attrV0)", Map.of("attrV0", HOSTILE));

  /** Makes the mocked OBQuery remember what is bound, as the real one does. */
  private void rememberBoundParams() {
    java.util.concurrent.atomic.AtomicReference<Object> bound = new java.util.concurrent.atomic.AtomicReference<>(
        new HashMap<String, Object>());
    org.mockito.Mockito.doAnswer(inv -> {
      bound.set(inv.getArgument(0));
      return null;
    }).when(obq).setNamedParameters(any());
    when(obq.getNamedParameters()).thenAnswer(inv -> bound.get());
  }

  @SuppressWarnings("unchecked")
  private Query<Object[]> stubGroupedSession() {
    when(query.getQueryString()).thenReturn("select e.id from Product e where e.active = true");
    org.hibernate.Session session = mock(org.hibernate.Session.class);
    Query<Object[]> grouped = mock(Query.class);
    when(dal.getSession()).thenReturn(session);
    when(session.createQuery(anyString(), org.mockito.ArgumentMatchers.<Class<Object[]>>any())).thenReturn(grouped);
    when(grouped.list()).thenReturn(List.<Object[]>of(new Object[] { 3L }));
    return grouped;
  }

  @Test
  public void groupByAndsTheContributorsNarrowingAndBindsItsValuesNeverConcatenatingThem() {
    NeoContext c = ctx();
    NeoListAggregateQuery.remember(c, Map.of("criteria", "{}"));
    rememberBoundParams();
    Query<Object[]> grouped = stubGroupedSession();
    try (MockedStatic<NeoListContributors> contributors = mockStatic(NeoListContributors.class)) {
      contributors.when(() -> NeoListContributors.listNarrowing(c)).thenReturn(ATTR);

      List<Object[]> rows = NeoListAggregateQuery.of(c).groupBy("count(e.id)", "e.active");

      assertEquals(1, rows.size());
      String where = hql();
      assertEquals(" where (" + ATTR.getPredicate() + ")", where);
      assertFalse("the value is bound, not spliced", where.contains(HOSTILE));
      assertEquals(HOSTILE, boundParams().get("attrV0"));
      verify(obq).setSelectClause("count(e.id)");
      ArgumentCaptor<String> hql = ArgumentCaptor.forClass(String.class);
      verify(dal.getSession()).createQuery(hql.capture(), org.mockito.ArgumentMatchers.<Class<Object[]>>any());
      assertTrue(hql.getValue(), hql.getValue().endsWith(" group by e.active"));
      assertFalse(hql.getValue().contains(HOSTILE));
      verify(grouped).setParameter("attrV0", HOSTILE);
    }
  }

  @Test
  public void groupByAndsTheNarrowingOntoCoresWhereClause() {
    NeoContext c = ctx();
    NeoListAggregateQuery.remember(c, Map.of("criteria", "{}"));
    when(builder.getWhereClause()).thenReturn(" where e.client.id = :alias_0");
    rememberBoundParams();
    stubGroupedSession();
    try (MockedStatic<NeoListContributors> contributors = mockStatic(NeoListContributors.class)) {
      contributors.when(() -> NeoListContributors.listNarrowing(c)).thenReturn(ATTR);

      NeoListAggregateQuery.of(c).groupBy("count(e.id)", "e.active");

      assertEquals(" where e.client.id = :alias_0 and (" + ATTR.getPredicate() + ")", hql());
    }
  }

  @Test
  public void groupByOverANoNarrowingContextIsCoresFilteredSetUnchanged() {
    NeoContext c = ctx();
    NeoListAggregateQuery.remember(c, Map.of("criteria", "{}"));
    when(builder.getWhereClause()).thenReturn(" where e.active = true");
    stubGroupedSession();
    try (MockedStatic<NeoListContributors> contributors = mockStatic(NeoListContributors.class)) {
      contributors.when(() -> NeoListContributors.listNarrowing(c)).thenReturn(NeoListNarrowing.none());

      NeoListAggregateQuery.of(c).groupBy("count(e.id)", "e.active");

      assertEquals(" where e.active = true", hql());
    }
  }

  @Test
  public void groupByOfAForParamsQueryHasNoContextSoItIsNeverNarrowed() {
    stubGroupedSession();
    try (MockedStatic<NeoListContributors> contributors = mockStatic(NeoListContributors.class)) {
      filtered().groupBy("count(e.id)", "e.active");

      contributors.verifyNoInteractions();
    }
  }

  @Test
  public void sortedOfKeepsTheContextSoItsGroupByIsNarrowedToo() {
    NeoContext c = ctx();
    NeoListAggregateQuery.remember(c, params());
    rememberBoundParams();
    stubGroupedSession();
    try (MockedStatic<NeoListContributors> contributors = mockStatic(NeoListContributors.class)) {
      contributors.when(() -> NeoListContributors.listNarrowing(c)).thenReturn(ATTR);

      NeoListAggregateQuery.sortedOf(c).groupBy("count(e.id)", "e.active");

      contributors.verify(() -> NeoListContributors.listNarrowing(c));
      assertEquals(" where (" + ATTR.getPredicate() + ")", hql());
    }
  }

  @Test
  public void aContributorRefusalInsideGroupByPropagatesBeforeAnyQueryIsBuilt() {
    NeoContext c = ctx();
    NeoListAggregateQuery.remember(c, Map.of("criteria", "{}"));
    NeoRefusalException refusal = new NeoRefusalException(NeoResponse.error(400, "no"), "KEY");
    try (MockedStatic<NeoListContributors> contributors = mockStatic(NeoListContributors.class)) {
      contributors.when(() -> NeoListContributors.listNarrowing(c)).thenThrow(refusal);

      try {
        NeoListAggregateQuery.of(c).groupBy("count(e.id)", "e.active");
        fail("the refusal must propagate");
      } catch (NeoRefusalException thrown) {
        assertEquals(refusal, thrown);
      }
      org.mockito.Mockito.verify(dal, org.mockito.Mockito.never()).createQuery(anyString(), anyString());
    }
  }

  private org.codehaus.jettison.json.JSONObject summary(NeoListNarrowing narrowing, List<String> fields,
      Object rowValues) throws Exception {
    when(builder.getSelectClause()).thenReturn("sum(e.a), count(e.b)");
    when(service.getSummaryFields()).thenReturn(fields);
    when(query.uniqueResult()).thenReturn(rowValues);
    String body = filtered().summaryResponse(narrowing);
    return new org.codehaus.jettison.json.JSONObject(body).getJSONObject("response");
  }

  @Test
  public void summaryResponseWithSeveralFunctionsHasCoresShape() throws Exception {
    rememberBoundParams();
    org.codehaus.jettison.json.JSONObject response = summary(ATTR, List.of("a", "b"), new Object[] { 7, 9 });

    assertEquals(0, response.getInt("status"));
    assertEquals(0, response.getInt("startRow"));
    assertEquals(1, response.getInt("endRow"));
    assertEquals(1, response.getInt("totalRows"));
    assertEquals(1, response.getJSONArray("data").length());
    org.codehaus.jettison.json.JSONObject row = response.getJSONArray("data").getJSONObject(0);
    assertEquals(7, row.getInt("a"));
    assertEquals(9, row.getInt("b"));
    assertTrue(row.getBoolean("isGridSummary"));
    verify(obq).setSelectClause("sum(e.a), count(e.b)");
    assertEquals(" where (" + ATTR.getPredicate() + ")", hql());
    assertEquals(HOSTILE, boundParams().get("attrV0"));
    assertFalse(hql().contains(HOSTILE));
  }

  @Test
  public void summaryResponseWithOneFunctionReadsAScalar() throws Exception {
    org.codehaus.jettison.json.JSONObject response = summary(NeoListNarrowing.none(), List.of("name"), 5L);

    org.codehaus.jettison.json.JSONObject row = response.getJSONArray("data").getJSONObject(0);
    assertEquals(5L, row.getLong("name"));
    assertTrue(row.getBoolean("isGridSummary"));
    assertEquals("", hql());
  }

  @Test
  public void summaryResponseOverAnEmptySetStillAnswersOneFlaggedRow() throws Exception {
    org.codehaus.jettison.json.JSONObject response = summary(ATTR, List.of("a", "b"), null);

    assertEquals(1, response.getInt("totalRows"));
    org.codehaus.jettison.json.JSONObject row = response.getJSONArray("data").getJSONObject(0);
    assertFalse(row.has("a"));
    assertTrue(row.getBoolean("isGridSummary"));
  }

  // ---- contributed criteria conditions (ETP-6828) ----

  private static final String INNER_JOIN = " as e  inner join e.brand as join_0 ";

  /** Runs the criteria rewrite for one served leaf, and stubs core's compilation of its marker. */
  private Map<String, String> withOneLeaf(NeoContext context) {
    NeoListContributor contributor = mock(NeoListContributor.class);
    when(contributor.criteriaKey()).thenReturn("attrFilter");
    when(contributor.criteriaPredicate(any(), any(), org.mockito.ArgumentMatchers.anyInt()))
        .thenReturn(NeoListNarrowing.of("exists (x = :attrV20)", Map.of("attrV20", "v")));
    Map<String, String> params = new HashMap<>(Map.of("criteria", "{\"attrFilter\":{}}"));
    try (MockedStatic<NeoContributorDiscovery> discovery = mockStatic(NeoContributorDiscovery.class)) {
      discovery.when(() -> NeoContributorDiscovery.instances(NeoListContributor.class))
          .thenReturn(List.of(contributor));
      NeoContributedCriteria.rewrite(context, params);
    }
    String token = params.get("criteria").replaceAll(".*\"value\":\"([0-9a-f]{32})\".*", "$1");
    when(builder.getJoinClause()).thenReturn(INNER_JOIN);
    when(builder.getWhereClause()).thenReturn(" where (join_0.name = :alias_0 or e.id = :alias_1) ");
    when(builder.getNamedParameters()).thenAnswer(inv -> new HashMap<>(Map.of("alias_0", "B", "alias_1", token)));
    when(builder.getOrderByClause()).thenReturn("");
    return params;
  }

  private static final String RESOLVED =
      " as e  left join e.brand as join_0  where (join_0.name = :alias_0 or (exists (x = :attrV20))) ";

  @Test
  public void withAContributedConditionThePageUsesLeftJoinsAndItsPredicate() {
    NeoContext context = ctx();
    Map<String, String> params = withOneLeaf(context);
    when(query.list()).thenReturn(List.of());

    NeoListAggregateQuery.forParams(params, context).idsPage(null, null, null, null, 0, 5);

    assertEquals(RESOLVED, hql());
    assertEquals(Map.of("alias_0", "B", "attrV20", "v"), boundParams());
  }

  @Test
  public void theOrderedAndTheCountedSetsOfARememberedReadResolveTheConditionToo() {
    NeoContext context = ctx();
    NeoListAggregateQuery.remember(context, withOneLeaf(context));
    when(query.list()).thenReturn(List.of());

    NeoListAggregateQuery.of(context).orderedIds("e.name", 0, 5);
    NeoListAggregateQuery.sortedOf(context).count();

    ArgumentCaptor<String> where = ArgumentCaptor.forClass(String.class);
    verify(dal, times(2)).createQuery(org.mockito.ArgumentMatchers.eq(ENTITY), where.capture());
    assertEquals(List.of(RESOLVED + " order by e.name", RESOLVED), where.getAllValues());
  }

  @Test
  public void withoutAContributedConditionCoresInnerJoinsStay() {
    when(builder.getJoinClause()).thenReturn(INNER_JOIN);
    when(query.list()).thenReturn(List.of());

    NeoListAggregateQuery.forParams(Map.of("criteria", "{}"), ctx()).idsPage(null, null, null, null, 0, 5);

    assertEquals(INNER_JOIN, hql());
  }
}
