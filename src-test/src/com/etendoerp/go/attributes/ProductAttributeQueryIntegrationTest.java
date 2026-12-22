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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;

import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.hibernate.hql.internal.ast.ASTQueryTranslatorFactory;
import org.hibernate.hql.spi.QueryTranslator;
import org.hibernate.query.Query;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.Answers;
import org.mockito.MockedStatic;
import org.openbravo.base.provider.OBProvider;
import org.openbravo.base.weld.test.WeldBaseTest;
import org.openbravo.dal.core.DalUtil;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.dal.service.OBQuery;
import org.openbravo.model.common.order.Order;
import org.openbravo.model.common.plm.Product;
import org.openbravo.model.common.plm.ProductCategory;

import com.etendoerp.go.schemaforge.NeoContext;
import com.etendoerp.go.schemaforge.NeoRefusalException;
import com.etendoerp.go.schemaforge.NeoResponse;
import com.etendoerp.go.schemaforge.NeoServlet;
import com.etendoerp.go.schemaforge.data.ETGOAttrDefOption;
import com.etendoerp.go.schemaforge.data.SFSpec;
import com.etendoerp.go.schemaforge.NeoListAggregateQuery;
import com.etendoerp.go.schemaforge.NeoListPage;
import com.etendoerp.go.schemaforge.NeoQueryParamGuard;
import com.etendoerp.go.schemaforge.NeoExtensionChannel;
import com.etendoerp.go.schemaforge.NeoReadPredicates;
import com.etendoerp.go.schemaforge.data.SFEntity;
import com.etendoerp.go.schemaforge.util.NeoExtensionIndex;

/**
 * ETP-5977 POC, H7 and H8: filtering and sorting Product by an attribute in plain HQL, with pagination. Creates a
 * small isolated client A fixture so correctness tests do not depend on an external dataset. Also writes the exact SQL
 * Hibernate emits to {@code build/poc/*.sql}; this fixture is for query correctness, not scale measurements.
 *
 * @covers com.etendoerp.go.attributes.ConfigurableAttributeRules
 * @covers com.etendoerp.go.attributes.AttributeListQuery
 * @covers com.etendoerp.go.attributes.AttributeListHql
 * @covers com.etendoerp.go.schemaforge.NeoListAggregateQuery
 * @covers com.etendoerp.go.attributes.CustomFieldsListContributor
 */
public class ProductAttributeQueryIntegrationTest extends WeldBaseTest {

  private static final String CLIENT_A = "23C59575B9CF467C9620760EB255B389";
  /** QA Testing sample client: another tenant, never readable from client A. */
  private static final String CLIENT_B = "4028E6C72959682B01295A070852010D";
  /** An organization of client B (QA Testing sample data), so client A's session cannot read it. */
  private static final String ORG_B = "43D590B4814049C6B85C6545E8264E37";
  private static final Path OUT = Path.of("build", "poc");
  private static final int PAGE = 50;
  private static final int MATCHING_PRODUCTS = PAGE * 4;

  private final String marker = "ETP5977QUERY_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
  private String defNumber;
  private String defText;
  private String sampleProduct;
  private String sampleCategory;
  private final List<String> sampleDefinitions = new ArrayList<>();

  @Before
  public void setUpContext() {
    // The index is JVM-static: one left by an earlier DAL class holds beans of that class's dead container.
    NeoExtensionIndex.invalidate();
    asClientA();
    sampleCategory = newCategory();
    defText = newDefinition("t1", "T", 10);
    sampleDefinitions.add(defText);
    for (int i = 2; i <= 4; i++) {
      sampleDefinitions.add(newDefinition("t" + i, "T", i * 10));
    }
    defNumber = newDefinition("n1", "N", 50);
    sampleDefinitions.add(defNumber);
    for (int i = 2; i <= 4; i++) {
      sampleDefinitions.add(newDefinition("n" + i, "N", i * 10 + 40));
    }
    OBDal.getInstance().flush();

    sampleProduct = newProduct("SAMPLE");
    for (int i = 0; i < sampleDefinitions.size(); i++) {
      String definition = sampleDefinitions.get(i);
      if (i < 4) {
        newValue(sampleProduct, definition, "sample-text-" + i, null);
      } else {
        newValue(sampleProduct, definition, null, BigDecimal.valueOf(i));
      }
    }

    for (int i = 0; i < MATCHING_PRODUCTS; i++) {
      String product = newProduct("MATCH_" + i);
      newValue(product, defNumber, null, BigDecimal.valueOf(100 + (i % 11)));
      newValue(product, defText, "t1-4" + String.format("%04d", i), null);
    }
    OBDal.getInstance().flush();
    OBDal.getInstance().commitAndClose();
    asClientA();
  }

  @After
  public void cleanUpFixtures() {
    NeoExtensionIndex.invalidate();
    try {
      OBDal.getInstance().rollbackAndClose();
      leaveAdminMode();
      asClientA();
      exec("delete from etgo_attr_record_value where etgo_attr_def_id in (select etgo_attr_def_id from etgo_attr_def where value like '"
          + marker + "%')");
      exec("delete from etgo_attr_def where value like '" + marker + "%'");
      exec("delete from c_bpartner where value like '" + marker + "%'");
      exec("delete from m_product where value like '" + marker + "%'");
      exec("delete from m_product_category where value like '" + marker + "%'");
    } finally {
      OBDal.getInstance().rollbackAndClose();
      leaveAdminMode();
    }
  }

  // ---- H7 ----

  @Test
  public void numericRangeFilterReturnsTheExpectedRowsOnEveryPage() throws IOException {
    String where = "as e where exists (select 1 from ETGO_Attr_Record_Value v where v.recordId = e.id and v.attributeDefinition.id = :d"
        + " and v.numberValue between :a and :b) order by e.id";
    BigDecimal a = new BigDecimal("100");
    BigDecimal b = new BigDecimal("110");
    long expected = nativeCount("select count(*) from etgo_attr_record_value where etgo_attr_def_id = '" + defNumber
        + "' and value_number between 100 and 110");
    assertTrue("the range must match something", expected > PAGE * 3);

    for (int page = 0; page < 4; page++) {
      OBQuery<Product> q = OBDal.getInstance().createQuery(Product.class, where);
      q.setNamedParameter("d", defNumber);
      q.setNamedParameter("a", a);
      q.setNamedParameter("b", b);
      q.setFirstResult(page * PAGE);
      q.setMaxResult(PAGE);
      List<String> actual = ids(q.list());
      List<String> sql = nativeIds("select record_id from etgo_attr_record_value where etgo_attr_def_id = '" + defNumber
          + "' and value_number between 100 and 110 order by record_id limit " + PAGE + " offset " + page * PAGE);
      assertEquals("page " + page, sql, actual);
    }

    OBQuery<Product> counter = OBDal.getInstance().createQuery(Product.class, where.replace(" order by e.id", ""));
    counter.setNamedParameter("d", defNumber);
    counter.setNamedParameter("a", a);
    counter.setNamedParameter("b", b);
    assertEquals(expected, counter.count());
    capture("h7-number-range", pageQuery(where, "d", defNumber, "a", a, "b", b));
  }

  @Test
  public void textPrefixFilterReturnsTheExpectedRowsOnEveryPage() throws IOException {
    String where = "as e where exists (select 1 from ETGO_Attr_Record_Value v where v.recordId = e.id and v.attributeDefinition.id = :d"
        + " and v.textValue like :p) order by e.id";
    long expected = nativeCount("select count(*) from etgo_attr_record_value where etgo_attr_def_id = '" + defText
        + "' and value_text like 't1-4%'");
    assertTrue(expected > PAGE * 3);
    for (int page = 0; page < 4; page++) {
      OBQuery<Product> q = OBDal.getInstance().createQuery(Product.class, where);
      q.setNamedParameter("d", defText);
      q.setNamedParameter("p", "t1-4%");
      q.setFirstResult(page * PAGE);
      q.setMaxResult(PAGE);
      assertEquals("page " + page, nativeIds("select record_id from etgo_attr_record_value where etgo_attr_def_id = '"
          + defText + "' and value_text like 't1-4%' order by record_id limit " + PAGE + " offset " + page * PAGE),
          ids(q.list()));
    }
    OBQuery<Product> counter = OBDal.getInstance().createQuery(Product.class, where.replace(" order by e.id", ""));
    counter.setNamedParameter("d", defText);
    counter.setNamedParameter("p", "t1-4%");
    assertEquals(expected, counter.count());
    capture("h7-text-prefix", pageQuery(where, "d", defText, "p", "t1-4%"));
  }

  // ---- H8 ----

  @Test
  public void sortByAttributeWithLeftJoinWithWalksEveryProductExactlyOnce() throws IOException {
    String hql = "select e from Product e left join ETGO_Attr_Record_Value v with v.recordId = e.id"
        + " and v.attributeDefinition.id = :d"
        + " where e.client.id = :c order by v.numberValue, e.id";
    long total = nativeCount("select count(*) from m_product where ad_client_id = '" + CLIENT_A + "'");
    Set<String> seen = new HashSet<>();
    List<String> order = new ArrayList<>();
    int pageSize = 5000;
    for (int offset = 0; offset < total; offset += pageSize) {
      List<Product> page = OBDal.getInstance().getSession().createQuery(hql, Product.class)
          .setParameter("d", defNumber).setParameter("c", CLIENT_A)
          .setFirstResult(offset).setMaxResults(pageSize).list();
      for (Product p : page) {
        assertTrue("duplicate " + p.getId(), seen.add(p.getId()));
        order.add(p.getId());
      }
      OBDal.getInstance().getSession().clear();
    }
    assertEquals("every product exactly once", total, seen.size());

    // Compare the walked order with the same ordering done in SQL: null values are last (PostgreSQL ASC default).
    List<String> sql = nativeIds("select p.m_product_id from m_product p left join etgo_attr_record_value v"
        + " on v.record_id = p.m_product_id and v.etgo_attr_def_id = '" + defNumber + "'"
        + " where p.ad_client_id = '" + CLIENT_A + "' order by v.value_number, p.m_product_id");
    assertEquals(sql, order);
    Query<Product> sortQuery = OBDal.getInstance().getSession().createQuery(hql, Product.class)
        .setParameter("d", defNumber).setParameter("c", CLIENT_A);
    capture("h8-sort-number", sortQuery);
    // Mitigation under test: sort the narrow id projection, then load the page's products by id.
    capture("h8-sort-number-ids", OBDal.getInstance().getSession().createQuery(
        "select e.id from Product e left join ETGO_Attr_Record_Value v with v.recordId = e.id"
            + " and v.attributeDefinition.id = :d"
            + " where e.client.id = :c order by v.numberValue, e.id", String.class)
        .setParameter("d", defNumber).setParameter("c", CLIENT_A));
  }

  @Test
  public void businessPartnerSupportsGenericValueCrudAndAttributeFilterSort() {
    String definitionId = newDefinitionForSpec("contacts", "bp_text", "T");
    String first = existingBusinessPartner(0);
    String second = existingBusinessPartner(1);
    assertTrue("client A needs two business partners in readable organizations", first != null && second != null);
    newValue(first, definitionId, marker + "_A", null);
    newValue(second, definitionId, marker + "_B", null);
    OBDal.getInstance().flush();

    com.etendoerp.go.schemaforge.data.ETGOAttrRecordValue stored = OBDal.getInstance().getSession()
        .createQuery("from ETGO_Attr_Record_Value v where v.recordId = :record and v.attributeDefinition.id = :definition",
            com.etendoerp.go.schemaforge.data.ETGOAttrRecordValue.class)
        .setParameter("record", first).setParameter("definition", definitionId).uniqueResult();
    assertEquals(marker + "_A", stored.getTextValue());
    stored.setTextValue(marker + "_Z");
    OBDal.getInstance().flush();

    Map<String, String> params = Map.of("attrFilters", "[{\"definitionId\":\"" + definitionId
        + "\",\"prefix\":\"" + marker + "_\"}]", "attrSortDef", definitionId);
    AttributeListRequest request = AttributeListRequest.parse(params,
        id -> new AttributeListRequest.Definition(id, false, false, false));
    AttributeListHql hql = AttributeListHql.build(request,
        Arrays.asList(OBContext.getOBContext().getReadableOrganizations()));
    Query<String> page = OBDal.getInstance().getSession()
        .createQuery("select e.id from BusinessPartner e " + hql.getJoin() + " where e.client.id = :client and ("
            + hql.getPredicate() + ") order by " + hql.getLeadingOrder() + ", e.id", String.class);
    page.setParameter("client", CLIENT_A);
    for (Map.Entry<String, Object> bind : hql.getIdsBinds().entrySet()) {
      if (bind.getValue() instanceof Collection) {
        page.setParameterList(bind.getKey(), (Collection<?>) bind.getValue());
      } else {
        page.setParameter(bind.getKey(), bind.getValue());
      }
    }
    assertEquals(List.of(second, first), page.list());

    OBDal.getInstance().remove(stored);
    OBDal.getInstance().flush();
    assertEquals(1L, nativeCount("select count(*) from etgo_attr_record_value where record_id = '" + second
        + "' and etgo_attr_def_id = '" + definitionId + "'"));
  }

  // ---- H4 / H6 read queries (captured for the SQL timing) ----

  @Test
  public void valuesOfOneProductAndDefinitionsOfOneTableAreCaptured() throws IOException {
    OBQuery<com.etendoerp.go.schemaforge.data.ETGOAttrRecordValue> values = OBDal.getInstance().createQuery(
        com.etendoerp.go.schemaforge.data.ETGOAttrRecordValue.class,
        "as v where v.recordId = :p order by v.attributeDefinition.sequenceNumber");
    values.setNamedParameter("p", sampleProduct);
    assertEquals(8, values.list().size());
    capture("h4-values-of-product", values.createQuery(), false);

    OBQuery<com.etendoerp.go.schemaforge.data.ETGOAttrDef> defs = OBDal.getInstance().createQuery(
        com.etendoerp.go.schemaforge.data.ETGOAttrDef.class,
        "as d where d.active = true and d.table.id = :t and d.searchKey like :m order by d.sequenceNumber");
    defs.setNamedParameter("t", "208");
    defs.setNamedParameter("m", marker + "%");
    assertEquals(8, defs.list().size());
    capture("h6-definitions-of-table", defs.createQuery(), false);
  }

  @Test
  public void neoProductListPageFiltersSortsAndReturnsExactCount() {
    Map<String, String> params = Map.of(
        "attrFilterDef", defNumber,
        "attrFilterMin", "100",
        "attrFilterMax", "110",
        "attrSortDef", defNumber,
        "attrSortDir", "desc",
        "_startRow", "0",
        "_endRow", "9",
        "_noCount", "false");
    SFEntity header = CustomFieldTargets.header(CustomFieldTargets.spec("product"));
    NeoContext context = NeoContext.builder()
        .specName("product")
        .entityName(header.getName())
        .sfEntity(header)
        .adTab(header.getADTab())
        .queryParams(params)
        .build();

    NeoListPage page = listPage(context);

    // Ties follow the list's own order: without _sortBy core orders by id, descending (its single-column rule).
    List<String> expectedIds = nativeIds("select v.record_id from etgo_attr_record_value v"
        + " where v.etgo_attr_def_id = '" + defNumber + "' and v.value_number between 100 and 110"
        + " order by v.value_number desc, v.record_id desc limit 10");
    assertEquals(expectedIds, page.getIds());
    assertEquals(MATCHING_PRODUCTS, page.getTotalRows());
  }

  /** A date filter reached the DAL with a LocalDate bind and failed with a ClassCastException (QA BUG-1). */
  @Test
  public void neoListPageDateFilterMatchesTheWholeLocalDay() {
    String defDate = newDefinition("d1", "D", 90);
    String midnight = newProduct("DATE_MIDNIGHT");
    String afternoon = newProduct("DATE_AFTERNOON");
    String nextDay = newProduct("DATE_NEXT");
    newDateValue(midnight, defDate, LocalDateTime.of(2026, 3, 1, 0, 0));
    newDateValue(afternoon, defDate, LocalDateTime.of(2026, 3, 1, 15, 30));
    newDateValue(nextDay, defDate, LocalDateTime.of(2026, 3, 2, 0, 0));
    OBDal.getInstance().flush();

    NeoListPage equals = dateListPage(Map.of("attrFilterDef", defDate, "attrFilterEq", "2026-03-01"));
    assertEquals(Set.of(midnight, afternoon), new HashSet<>(equals.getIds()));
    assertEquals(2, equals.getTotalRows());

    NeoListPage range = dateListPage(Map.of("attrFilterDef", defDate, "attrFilterMin", "2026-03-01",
        "attrFilterMax", "2026-03-01"));
    assertEquals(Set.of(midnight, afternoon), new HashSet<>(range.getIds()));
  }

  /**
   * The attribute page starts from the list's own query, so the entity's read predicate (Product: no system category)
   * and the session's readable clients still apply: a matching value on a hidden product or on another client's
   * product is neither listed nor counted.
   */
  @Test
  public void theAttributePageKeepsTheReadPredicateAndTheTenantFilters() {
    String definition = newDefinition("rp", "N", 95);
    String visible = newProduct("RP_VISIBLE");
    String hidden = newProduct("RP_SYSCAT");
    Product hiddenProduct = OBDal.getInstance().get(Product.class, hidden);
    hiddenProduct.setProductCategory(OBDal.getInstance().get(ProductCategory.class, newCategory("SYSTEM", true)));
    newValue(visible, definition, null, BigDecimal.ONE);
    newValue(hidden, definition, null, BigDecimal.ONE);
    OBDal.getInstance().flush();
    OBDal.getInstance().commitAndClose();
    Object[] otherClientProduct = (Object[]) OBDal.getInstance().getSession()
        .createNativeQuery("select m_product_id, ad_org_id from m_product where ad_client_id = '" + CLIENT_B
            + "' order by m_product_id limit 1").uniqueResult();
    assertTrue("client B needs a product", otherClientProduct != null);
    exec("insert into etgo_attr_record_value (etgo_attr_record_value_id, ad_client_id, ad_org_id, isactive, created,"
        + " createdby, updated, updatedby, record_id, etgo_attr_def_id, value_number) values (get_uuid(), '" + CLIENT_B
        + "', '" + otherClientProduct[1] + "', 'Y', now(), '100', now(), '100', '" + otherClientProduct[0] + "', '"
        + definition + "', 1)");
    asClientA();

    NeoListPage page = dateListPage(Map.of("attrFilters",
        "[{\"definitionId\":\"" + definition + "\",\"operator\":\"equals\",\"value\":1}]"));

    assertEquals(List.of(visible), page.getIds());
    assertEquals(1, page.getTotalRows());
  }

  /** A query-string id makes the request a read by id, which has no list read predicate: refused before any query. */
  @Test
  public void attributeParametersWithAQueryStringIdAreRefused() {
    Map<String, String> params = new HashMap<>(Map.of("attrSortDef", defNumber, "id", sampleProduct,
        "_noCount", "false"));
    SFEntity header = CustomFieldTargets.header(CustomFieldTargets.spec("product"));
    NeoContext context = NeoContext.builder().specName("product").entityName(header.getName()).sfEntity(header)
        .adTab(header.getADTab()).httpMethod("GET").queryParams(params).build();
    try {
      listPage(context);
      fail("an attribute page with a query-string id must be refused");
    } catch (NeoRefusalException e) {
      assertEquals(AttributeListRequest.MSG_WITH_RECORD_ID, e.getMessageKey());
      assertEquals(400, e.getResponse().getHttpStatus());
    }
  }

  /**
   * ETP-6591 (live QA BUG-3/BUG-5): a read by id is not a list, so attribute filter/sort parameters are refused on
   * the REST path with a keyed 400, the same for the path id (it used to answer 200 and ignore them) and for a
   * query-string id (it used to answer an untranslated message with no key).
   */
  @Test
  public void attributeParametersOnAReadByIdAreRefusedWithAKeyedErrorOnTheRestPath() throws Exception {
    for (boolean pathId : new boolean[] { true, false }) {
      Map<String, String> query = new HashMap<>();
      query.put("attrFilters", "[{\"definitionId\":\"" + defNumber + "\",\"operator\":\"isNotNull\"}]");
      if (!pathId) {
        query.put("id", sampleProduct);
      }

      RestCall call = restList(query, pathId ? sampleProduct : null);

      assertEquals(call.body(), 400, call.response.getHttpStatus());
      JSONObject error = call.response.getBody().getJSONObject("error");
      assertEquals(call.body(), AttributeListRequest.CODE_WITH_RECORD_ID, error.getString("code"));
      assertEquals(AttributeListRequest.MSG_WITH_RECORD_ID, error.getJSONArray("messageKeys").getString(0));
    }
  }

  /** A malformed attribute filter answers a keyed 400 on the REST path, so the SPA and API clients read it translated. */
  @Test
  public void aMalformedAttributeFilterIsRefusedWithAKeyedErrorOnTheRestPath() throws Exception {
    Map<String, String> query = new HashMap<>();
    query.put("attrFilters", "[{\"definitionId\":\"" + defNumber + "\",\"operator\":\"iContains\",\"value\":\"1\"}]");

    RestCall call = restList(query);

    assertEquals(call.body(), 400, call.response.getHttpStatus());
    JSONObject error = call.response.getBody().getJSONObject("error");
    assertEquals(call.body(), AttributeListRequest.CODE_INVALID_PARAMETER, error.getString("code"));
    assertEquals(AttributeListRequest.MSG_OPERATOR_NOT_FOR_TYPE, error.getJSONArray("messageKeys").getString(0));
  }

  // ---- ETP-6835: a list sorts by the option label ----

  /**
   * Keys run against labels (k3 = apple, k1 = cherry), so a sort by key fails. An inactive or missing option, or one of
   * an organization the session cannot read, sorts by its key (the DAL refuses these states, hence SQL), records
   * without a value are last in both directions, a relabel moves its records, and a filter on the same field still
   * matches keys.
   */
  @Test
  public void aListSortFollowsTheOptionLabelWhileItsFilterMatchesTheKey() {
    String definition = newDefinition("ls", "L", 96);
    String appleOption = newOption(definition, "k3", "apple");
    newOption(definition, "k2", "banana");
    newOption(definition, "k1", "cherry");
    String inactiveOption = newOption(definition, "blueberry", "zulu");
    String missingOption = newOption(definition, "avocado", "yankee");
    String unreadableOption = newOption(definition, "apricot", "xigua");
    String apple = newListProduct("LS_APPLE", definition, "k3");
    String banana = newListProduct("LS_BANANA", definition, "k2");
    String cherry = newListProduct("LS_CHERRY", definition, "k1");
    String inactive = newListProduct("LS_INACTIVE", definition, "blueberry");
    String missing = newListProduct("LS_MISSING", definition, "avocado");
    String unreadable = newListProduct("LS_UNREADABLE", definition, "apricot");
    List<String> empty = new ArrayList<>(List.of(newProduct("LS_EMPTY_1"), newProduct("LS_EMPTY_2")));
    // Records without a value tie, so they follow the list's own order: id descending.
    empty.sort(Collections.reverseOrder());
    OBDal.getInstance().flush();
    OBDal.getInstance().commitAndClose();
    exec("update etgo_attr_def_option set isactive = 'N' where etgo_attr_def_option_id = '" + inactiveOption + "'");
    exec("delete from etgo_attr_def_option where etgo_attr_def_option_id = '" + missingOption + "'");
    exec("update etgo_attr_def_option set ad_org_id = '" + ORG_B + "' where etgo_attr_def_option_id = '"
        + unreadableOption + "'");
    asClientA();
    assertFalse("the option's organization must be unreadable",
        Arrays.asList(OBContext.getOBContext().getReadableOrganizations()).contains(ORG_B));

    assertEquals(concat(List.of(apple, unreadable, missing, banana, inactive, cherry), empty),
        sortedIds(definition, "asc", "LS_", 0, 49));
    assertEquals(concat(List.of(cherry, inactive, banana, missing, unreadable, apple), empty),
        sortedIds(definition, "desc", "LS_", 0, 49));

    Map<String, String> filtered = sortParams(definition, "asc", "LS_", 0, 49);
    filtered.put("attrFilters", "[{\"definitionId\":\"" + definition
        + "\",\"operator\":\"equals\",\"value\":[\"k1\",\"k3\"]}]");
    NeoListPage page = listPageOf(filtered);
    assertEquals(List.of(apple, cherry), page.getIds());
    assertEquals(2, page.getTotalRows());

    OBDal.getInstance().get(ETGOAttrDefOption.class, appleOption).setName("damson");
    OBDal.getInstance().flush();
    OBDal.getInstance().commitAndClose();
    asClientA();

    assertEquals(concat(List.of(unreadable, missing, banana, inactive, cherry, apple), empty),
        sortedIds(definition, "asc", "LS_", 0, 49));
  }

  /** Two keys share one label: their records tie, so pages follow the list's own order (id descending). */
  @Test
  public void optionsWithTheSameLabelTieAndPagingNeitherRepeatsNorLosesRows() {
    String definition = newDefinition("tie", "L", 97);
    newOption(definition, "k1", "same");
    newOption(definition, "k2", "same");
    List<String> products = new ArrayList<>();
    for (int i = 0; i < 6; i++) {
      products.add(newProduct("TIE_" + i));
    }
    products.sort(Collections.reverseOrder());
    // Keys alternate along the expected order, so an order by key would differ from it.
    for (int i = 0; i < products.size(); i++) {
      newValue(products.get(i), definition, i % 2 == 0 ? "k1" : "k2", null);
    }
    OBDal.getInstance().flush();
    OBDal.getInstance().commitAndClose();
    asClientA();

    for (String direction : new String[] { "asc", "desc" }) {
      List<String> walked = new ArrayList<>();
      for (int start = 0; start < products.size(); start += 2) {
        walked.addAll(sortedIds(definition, direction, "TIE_", start, start + 1));
      }
      assertEquals(direction, products, walked);
    }
  }

  /** The page params of an attribute sort, narrowed by a core criterion to this test's products named by prefix. */
  private Map<String, String> sortParams(String definition, String direction, String namePrefix, int start, int end) {
    return new HashMap<>(Map.of("attrSortDef", definition, "attrSortDir", direction,
        "criteria", "{\"_constructor\":\"AdvancedCriteria\",\"operator\":\"and\",\"criteria\":"
            + "[{\"fieldName\":\"name\",\"operator\":\"startsWith\",\"value\":\"" + marker + "_" + namePrefix + "\"}]}",
        "_startRow", String.valueOf(start), "_endRow", String.valueOf(end), "_noCount", "false"));
  }

  private List<String> sortedIds(String definition, String direction, String namePrefix, int start, int end) {
    return listPageOf(sortParams(definition, direction, namePrefix, start, end)).getIds();
  }

  private static List<String> concat(List<String> first, List<String> second) {
    List<String> all = new ArrayList<>(first);
    all.addAll(second);
    return all;
  }

  private String newOption(String definitionId, String key, String label) {
    ETGOAttrDefOption option = OBProvider.getInstance().get(ETGOAttrDefOption.class);
    option.setAttributeDefinition(OBDal.getInstance()
        .get(com.etendoerp.go.schemaforge.data.ETGOAttrDef.class, definitionId));
    option.setValue(key);
    option.setName(label);
    OBDal.getInstance().save(option);
    // The value handler looks the key up with a query, and the DAL session never auto-flushes.
    OBDal.getInstance().flush();
    return option.getId();
  }

  private String newListProduct(String suffix, String definitionId, String key) {
    String product = newProduct(suffix);
    newValue(product, definitionId, key, null);
    return product;
  }

  // ---- ETP-6591: through the real REST list path (NeoCrudHandler builds the DAL params) ----

  /**
   * The list's grid criteria on an FK path (core adds a {@code join_N} and binds {@code alias_N}) combine with an
   * operator-form attribute filter: the page is the intersection, and the exact count equals the page.
   */
  @Test
  public void anFkPathCriterionAndAnAttributeFilterCombineOnTheRestListPath() throws Exception {
    String otherCategory = newCategory("_OTHER", false);
    String first = newProductIn("FK_A", otherCategory);
    String second = newProductIn("FK_B", otherCategory);
    String outOfRange = newProductIn("FK_C", otherCategory);
    newValue(first, defNumber, null, new BigDecimal("105"));
    newValue(second, defNumber, null, new BigDecimal("107"));
    newValue(outOfRange, defNumber, null, new BigDecimal("500"));
    OBDal.getInstance().flush();

    Map<String, String> query = new HashMap<>();
    query.put("criteria", new JSONObject().put("_constructor", "AdvancedCriteria").put("operator", "and")
        .put("criteria", new JSONArray().put(new JSONObject().put("fieldName", "productCategory$name")
            .put("operator", "equals").put("value", marker + "_CATEGORY_OTHER")))
        .toString());
    query.put("attrFilters", "[{\"definitionId\":\"" + defNumber
        + "\",\"operator\":\"between\",\"start\":100,\"end\":110}]");
    query.put("_sortBy", "name");
    query.put("_startRow", "0");
    query.put("_endRow", "49");
    query.put("_noCount", "false");

    RestCall call = restList(query);

    assertTrue("a list read runs the hooks", call.hooksCalled);
    assertEquals(call.body(), 200, call.response.getHttpStatus());
    assertEquals(List.of(first, second), call.ids());
    assertEquals(2, call.page().getInt("totalRows"));
  }

  /** With an attribute sort, rows that tie on the attribute value follow the list's own {@code _sortBy}. */
  @Test
  public void attributeSortTiesFollowTheListSortOnTheRestListPath() throws Exception {
    Map<String, String> query = new HashMap<>();
    query.put("attrSortDef", defNumber);
    query.put("attrSortDir", "asc");
    query.put("_sortBy", "-name");
    query.put("_startRow", "0");
    query.put("_endRow", "29");

    RestCall call = restList(query);

    assertEquals(call.body(), 200, call.response.getHttpStatus());
    List<String> expected = nativeIds("select v.record_id from etgo_attr_record_value v join m_product p"
        + " on p.m_product_id = v.record_id where v.etgo_attr_def_id = '" + defNumber + "'"
        + " order by v.value_number asc, p.name desc limit 30");
    assertEquals(expected, call.ids());
  }

  /**
   * ETP-6833: a {@code _summary} fetch applies the attribute filter as the list does (it used to answer 400
   * {@code custom_fields_with_list_criteria}): the summary covers only the rows the custom-field filter keeps.
   */
  @Test
  public void theRestSummaryFetchAppliesAttributeFilters() throws Exception {
    Map<String, String> query = new HashMap<>();
    query.put("_summary", "{\"name\":\"count\"}");
    query.put("criteria", new JSONObject().put("_constructor", "AdvancedCriteria").put("operator", "and")
        .put("criteria", new JSONArray().put(new JSONObject().put("fieldName", "name")
            .put("operator", "equals").put("value", marker + "_SAMPLE")))
        .toString());
    // The sample product's value of defNumber is 4: this filter leaves no row.
    query.put("attrFilters", "[{\"definitionId\":\"" + defNumber
        + "\",\"operator\":\"between\",\"start\":100,\"end\":110}]");

    RestCall call = restList(query);

    assertEquals(call.body(), 200, call.response.getHttpStatus());
    assertEquals(call.body(), 0L, call.page().getJSONArray("data").getJSONObject(0).getLong("name"));

    // A filter that matches the sample (4 is within 3..5) counts it.
    query.put("attrFilters", "[{\"definitionId\":\"" + defNumber
        + "\",\"operator\":\"between\",\"start\":3,\"end\":5}]");

    RestCall matching = restList(query);

    assertEquals(matching.body(), 200, matching.response.getHttpStatus());
    assertEquals(matching.body(), 1L, matching.page().getJSONArray("data").getJSONObject(0).getLong("name"));
  }

  /**
   * The REST {@code _distinct} value fetch narrows the values by the attribute filter, as the list does (ETP-6832):
   * a column dropdown never offers a value that only rows the custom-field filter hides carry.
   */
  @Test
  public void theRestDistinctFetchAppliesAttributeFilters() throws Exception {
    Map<String, String> query = new HashMap<>();
    query.put("_distinct", "searchKey");
    query.put("criteria", new JSONObject().put("_constructor", "AdvancedCriteria").put("operator", "and")
        .put("criteria", new JSONArray().put(new JSONObject().put("fieldName", "name")
            .put("operator", "equals").put("value", marker + "_SAMPLE")))
        .toString());
    // The sample product's value of defNumber is 4: this filter leaves no row, so no value.
    query.put("attrFilters", "[{\"definitionId\":\"" + defNumber
        + "\",\"operator\":\"between\",\"start\":100,\"end\":110}]");

    RestCall call = restList(query);

    assertFalse("the distinct fetch never runs the hooks", call.hooksCalled);
    assertEquals(call.body(), 200, call.response.getHttpStatus());
    JSONArray data = call.page().getJSONArray("data");
    assertEquals(data.toString(), 0, data.length());

    // A filter that matches the sample (4 is within 3..5) still offers its value.
    query.put("attrFilters", "[{\"definitionId\":\"" + defNumber
        + "\",\"operator\":\"between\",\"start\":3,\"end\":5}]");

    RestCall matching = restList(query);

    assertEquals(matching.body(), 200, matching.response.getHttpStatus());
    JSONArray matchingData = matching.page().getJSONArray("data");
    assertEquals(matchingData.toString(), 1, matchingData.length());
    assertTrue(matchingData.toString(), matchingData.toString().contains(marker + "_SAMPLE"));
  }

  /**
   * ETP-6832: {@code _distinctSearch} and {@code attrFilters} together run one real HQL with both binds merged (the
   * search bind and the attribute binds): a value is offered only when a row passes the search AND the filter.
   */
  @Test
  public void theRestDistinctFetchNarrowsByTheSearchAndTheAttributeFilterTogether() throws Exception {
    String tenFilter = textFilter("iEquals", "t1-40005");

    JSONArray both = distinctSearchKeys(marker.toLowerCase() + "_match_", tenFilter);
    assertEquals(both.toString(), 1, both.length());
    assertTrue(both.toString(), both.toString().contains(marker + "_MATCH_5"));

    // The filter matches only a MATCH product, so a search that excludes it leaves nothing.
    JSONArray searchExcludes = distinctSearchKeys(marker.toLowerCase() + "_sample", tenFilter);
    assertEquals(searchExcludes.toString(), 0, searchExcludes.length());

    // The search matches the MATCH products, but none carries this value.
    JSONArray filterExcludes = distinctSearchKeys(marker.toLowerCase() + "_match_",
        textFilter("iEquals", "absent"));
    assertEquals(filterExcludes.toString(), 0, filterExcludes.length());
  }

  /**
   * ETP-6712 regression guard on the {@code _distinct} path: attribute filter values are bound, never spliced into
   * HQL, so a quote or HQL-like text matches only the exact value, and {@code %} and {@code _} match literally.
   */
  @Test
  public void theRestDistinctFetchBindsAttributeFilterValuesLiterally() throws Exception {
    String hostile = "x' or '1'='1";
    String quoted = newProduct("QUOTE");
    String percent = newProduct("PERCENT");
    String underscore = newProduct("UNDERSCORE");
    String lookalike = newProduct("LOOKALIKE");
    newValue(quoted, defText, hostile, null);
    newValue(percent, defText, "100% sure", null);
    newValue(underscore, defText, "a_b", null);
    newValue(lookalike, defText, "axb 100x sure", null);
    OBDal.getInstance().flush();
    OBDal.getInstance().commitAndClose();
    asClientA();
    String search = marker.toLowerCase() + "_";

    JSONArray exact = distinctSearchKeys(search, textFilter("iEquals", hostile));
    assertEquals(exact.toString(), 1, exact.length());
    assertTrue(exact.toString(), exact.toString().contains(marker + "_QUOTE"));

    JSONArray injected = distinctSearchKeys(search, textFilter("iEquals", "x' or 1=1 --"));
    assertEquals(injected.toString(), 0, injected.length());

    JSONArray percentOnly = distinctSearchKeys(search, textFilter("iContains", "0% s"));
    assertEquals(percentOnly.toString(), 1, percentOnly.length());
    assertTrue(percentOnly.toString(), percentOnly.toString().contains(marker + "_PERCENT"));

    JSONArray underscoreOnly = distinctSearchKeys(search, textFilter("iContains", "a_b"));
    assertEquals(underscoreOnly.toString(), 1, underscoreOnly.length());
    assertTrue(underscoreOnly.toString(), underscoreOnly.toString().contains(marker + "_UNDERSCORE"));
  }

  /** ETP-6832: a deactivated definition in {@code attrFilters} refuses the {@code _distinct} fetch with a keyed 400. */
  @Test
  public void theRestDistinctFetchRefusesADeactivatedDefinitionInAttributeFilters() throws Exception {
    String inactive = newDefinition("inactive", "T", 99);
    OBDal.getInstance().flush();
    OBDal.getInstance().commitAndClose();
    exec("update etgo_attr_def set isactive = 'N' where etgo_attr_def_id = '" + inactive + "'");
    asClientA();

    Map<String, String> query = new HashMap<>();
    query.put("_distinct", "searchKey");
    query.put("attrFilters", textFilter(inactive, "iEquals", "anything"));

    RestCall call = restList(query);

    assertEquals(call.body(), 400, call.response.getHttpStatus());
    JSONObject error = call.response.getBody().getJSONObject("error");
    assertEquals(call.body(), AttributeListQuery.MSG_DEFINITION_NOT_USABLE, error.getJSONArray("messageKeys").getString(0));
  }

  // ---- ETP-6828: an attribute condition ORed with native ones, through the real REST list path ----

  /**
   * A native condition OR an attribute one, ANDed with a subset filter: the list, its exact count, {@code _distinct}
   * and {@code _summary} cover the rows either branch matches, and no row outside the subset.
   */
  @Test
  public void aNativeConditionOrAnAttributeConditionCoversBothBranchesInsideTheSubset() throws Exception {
    String byName = newProduct("OR_NATIVE");
    String byValue = newProduct("OR_ATTR");
    String both = newProduct("OR_BOTH");
    String neither = newProduct("OR_NEITHER");
    String outside = newProduct("OUT_ATTR");
    newValue(byValue, defText, "or-hit", null);
    newValue(both, defText, "or-hit", null);
    newValue(neither, defText, "or-miss", null);
    newValue(outside, defText, "or-hit", null);
    OBDal.getInstance().flush();
    OBDal.getInstance().commitAndClose();
    asClientA();
    String criteria = group("and", nameStartsWith("OR_"), group("or",
        anyOf("name", marker + "_OR_NATIVE", marker + "_OR_BOTH"),
        leaf(defText, "iEquals", "or-hit"))).toString();

    RestCall list = restList(listQuery(criteria));

    assertEquals(list.body(), 200, list.response.getHttpStatus());
    assertEquals(list.body(), Set.of(byName, byValue, both), new HashSet<>(list.ids()));
    assertEquals(list.body(), 3, list.page().getInt("totalRows"));

    Map<String, String> distinct = new HashMap<>(Map.of("_distinct", "searchKey", "criteria", criteria));
    RestCall values = restList(distinct);
    assertEquals(values.body(), 200, values.response.getHttpStatus());
    JSONArray data = values.page().getJSONArray("data");
    assertEquals(data.toString(), 3, data.length());
    for (String suffix : new String[] { "_OR_NATIVE", "_OR_ATTR", "_OR_BOTH" }) {
      assertTrue(data.toString(), data.toString().contains(marker + suffix + "\""));
    }

    assertEquals(3L, summaryCount(criteria));
    assertFalse(list.ids().contains(neither));
    assertFalse(list.ids().contains(outside));
  }

  /**
   * Core inner joins a reference used in a nested OR, which would drop a row whose reference is empty although the
   * attribute branch matches it (the products have no brand).
   */
  @Test
  public void aRowWithAnEmptyReferenceIsNotLostWhenTheAttributeBranchMatchesIt() throws Exception {
    String noBrand = newProduct("REF_EMPTY");
    newProduct("REF_OTHER");
    newValue(noBrand, defText, "ref-hit", null);
    OBDal.getInstance().get(Product.class, noBrand).setBrand(null);
    OBDal.getInstance().flush();
    OBDal.getInstance().commitAndClose();
    asClientA();
    assertNull("the fixture product must have no brand",
        OBDal.getInstance().get(Product.class, noBrand).getBrand());
    String criteria = group("and", nameStartsWith("REF_"), group("or",
        clause("brand$name", "equals", marker + "_NO_SUCH_BRAND"),
        leaf(defText, "iEquals", "ref-hit"))).toString();

    RestCall list = restList(listQuery(criteria));

    assertEquals(list.body(), 200, list.response.getHttpStatus());
    assertEquals(list.body(), List.of(noBrand), list.ids());
    assertEquals(list.body(), 1, list.page().getInt("totalRows"));
    assertEquals(1L, summaryCount(criteria));
  }

  /**
   * {@code isNull} and a negated attribute condition inside the OR, together with an {@code attrFilters} entry and an
   * attribute sort.
   */
  @Test
  public void isNullAndANegationInsideTheOrCombineWithAttrFiltersAndAnAttributeSort() throws Exception {
    String defOther = sampleDefinitions.get(1);
    String byNegation = newMixProduct("MIX_NOT", "other", "v", 1);
    String byNull = newMixProduct("MIX_NULL", "keep", null, 2);
    String neitherBranch = newMixProduct("MIX_NONE", "keep", "v", 3);
    String filteredOut = newMixProduct("MIX_FILTERED", "other", null, 500);
    OBDal.getInstance().flush();
    OBDal.getInstance().commitAndClose();
    asClientA();
    String criteria = group("and", nameStartsWith("MIX_"), group("or",
        leaf(defOther, "isNull", null),
        group("not", leaf(defText, "iEquals", "keep")))).toString();
    Map<String, String> query = listQuery(criteria);
    query.put("attrFilters", "[{\"definitionId\":\"" + defNumber
        + "\",\"operator\":\"between\",\"start\":1,\"end\":10}]");
    query.put("attrSortDef", defNumber);
    query.put("attrSortDir", "desc");

    RestCall list = restList(query);

    assertEquals(list.body(), 200, list.response.getHttpStatus());
    assertEquals(list.body(), List.of(byNull, byNegation), list.ids());
    assertEquals(list.body(), 2, list.page().getInt("totalRows"));
    assertFalse(list.ids().contains(neitherBranch));
    assertFalse(list.ids().contains(filteredOut));
  }

  /**
   * A value row of another client, of an organization the session cannot read, or an inactive one, matches no
   * condition: the record is as one without a value.
   */
  @Test
  public void hiddenValueRowsNeverMatchACriteriaCondition() throws Exception {
    String definition = newDefinition("hid", "T", 98);
    String visible = newProduct("HID_VISIBLE");
    String otherClient = newProduct("HID_CLIENT");
    String unreadable = newProduct("HID_ORG");
    String inactive = newProduct("HID_INACTIVE");
    for (String product : new String[] { visible, otherClient, unreadable, inactive }) {
      newValue(product, definition, "hid-hit", null);
    }
    OBDal.getInstance().flush();
    OBDal.getInstance().commitAndClose();
    exec("update etgo_attr_record_value set ad_client_id = '" + CLIENT_B + "', ad_org_id = '" + ORG_B
        + "' where record_id = '" + otherClient + "' and etgo_attr_def_id = '" + definition + "'");
    exec("update etgo_attr_record_value set ad_org_id = '" + ORG_B + "' where record_id = '" + unreadable
        + "' and etgo_attr_def_id = '" + definition + "'");
    exec("update etgo_attr_record_value set isactive = 'N' where record_id = '" + inactive
        + "' and etgo_attr_def_id = '" + definition + "'");
    asClientA();
    JSONObject never = clause("name", "equals", marker + "_NO_SUCH_NAME");

    RestCall matching = restList(listQuery(group("and", nameStartsWith("HID_"),
        group("or", never, leaf(definition, "iEquals", "hid-hit"))).toString()));
    RestCall empty = restList(listQuery(group("and", nameStartsWith("HID_"),
        group("or", never, leaf(definition, "isNull", null))).toString()));

    assertEquals(matching.body(), 200, matching.response.getHttpStatus());
    assertEquals(matching.body(), List.of(visible), matching.ids());
    assertEquals(empty.body(), 200, empty.response.getHttpStatus());
    assertEquals(empty.body(), Set.of(otherClient, unreadable, inactive), new HashSet<>(empty.ids()));
  }

  /**
   * The whole-set totals ({@code groupBy}, through {@code listTotals}) of a Sales Order list cover the rows of both
   * branches. The native branch is an {@code id equals} clause, the same form as the marker.
   */
  @Test
  public void theSalesOrderTotalsCoverBothBranchesOfTheOr() throws Exception {
    String definition = newDefinitionForSpec("sales-order", "so_or", "T");
    OBDal.getInstance().flush();
    String orgIso = restList("sales-order", new HashMap<>(), null).page().getJSONObject("listTotals")
        .getString("orgCurrencyIso");
    OBQuery<Order> completedOrders = OBDal.getInstance().createQuery(Order.class,
        "as o where o.salesTransaction = true and o.documentStatus = 'CO' and o.processed = true"
            + " and o.currency.iSOCode = :iso and o.grandTotalAmount > 0 order by o.id");
    completedOrders.setNamedParameter("iso", orgIso);
    completedOrders.setMaxResult(2);
    List<Order> orders = completedOrders.list();
    assertEquals("client A needs two completed sales orders in the organization currency", 2, orders.size());
    String byId = orders.get(0).getId();
    String byValue = orders.get(1).getId();
    insertValueNatively(orders.get(1), definition, marker + "_KEEP");
    OBDal.getInstance().commitAndClose();
    asClientA();
    BigDecimal expected = OBDal.getInstance().get(Order.class, byId).getGrandTotalAmount()
        .add(OBDal.getInstance().get(Order.class, byValue).getGrandTotalAmount());
    Map<String, String> query = listQuery(group("or", clause("id", "equals", byId),
        leaf(definition, "iEquals", marker + "_KEEP")).toString());

    RestCall call = restList("sales-order", query, null);

    assertEquals(call.body(), 200, call.response.getHttpStatus());
    assertEquals(call.body(), Set.of(byId, byValue), new HashSet<>(call.ids()));
    JSONObject totals = call.page().getJSONObject("listTotals");
    assertEquals(call.body(), 2L, totals.getLong("rowCount"));
    assertEquals(0, expected.compareTo(
        new BigDecimal(totals.getJSONObject("columns").getJSONObject("grandTotalAmount").get("amount").toString())));
  }

  /**
   * The leaf key spelled another way is the same condition: it filters the list and {@code _distinct} as the plain one
   * does, and a read by id ({@code ?id=} or the path id), with or without {@code _summary}, is refused.
   */
  @Test
  public void everySpellingOfTheLeafKeyFiltersTheListAndIsRefusedOnAReadById() throws Exception {
    String hit = newProduct("SPELL_HIT");
    newProduct("SPELL_MISS");
    newValue(hit, defText, "spell-hit", null);
    OBDal.getInstance().flush();
    OBDal.getInstance().commitAndClose();
    asClientA();
    String plain = leaf(defText, "iEquals", "spell-hit").toString();

    for (String spelled : new String[] { plain, plain.replace("attrFilter", "attr\\u0046ilter"),
        plain.replace("\"attrFilter\"", "attrFilter"), plain.replace("\"attrFilter\"", "'attrFilter'") }) {
      RestCall list = restList(listQuery(spelled));
      assertEquals(spelled + list.body(), 200, list.response.getHttpStatus());
      assertEquals(spelled, List.of(hit), list.ids());
      RestCall distinct = restList(new HashMap<>(Map.of("_distinct", "searchKey", "criteria", spelled)));
      assertEquals(spelled + distinct.body(), 200, distinct.response.getHttpStatus());
      assertEquals(spelled, 1, distinct.page().getJSONArray("data").length());

      for (String parameter : new String[] { null, "_summary", "_distinct" }) {
        Map<String, String> byQueryId = listQuery(spelled);
        if (parameter != null) {
          byQueryId.put(parameter, "_summary".equals(parameter) ? "{\"name\":\"count\"}" : "searchKey");
        }
        assertRefused(restList(new HashMap<>(byQueryId), hit), AttributeListRequest.CODE_WITH_RECORD_ID);
        byQueryId.put("id", hit);
        assertRefused(restList(byQueryId), AttributeListRequest.CODE_WITH_RECORD_ID);
      }
    }
  }

  /**
   * A leaf core never compiles (under a clause that compares a field) and a leaf key next to other members are a 400
   * on the list, {@code _summary} and {@code _distinct}: never a 500, never an unfiltered answer.
   */
  @Test
  public void aLeafCoreDoesNotCompileOrThatIsNotAloneIsA400() throws Exception {
    JSONObject leaf = leaf(defText, "isNotNull", null);
    JSONObject underAField = clause("name", "equals", marker + "_SAMPLE").put("criteria", new JSONArray().put(leaf));
    JSONObject notAlone = leaf(defText, "isNotNull", null).put("fieldName", "name").put("operator", "equals")
        .put("value", marker + "_SAMPLE");

    for (JSONObject criteria : new JSONObject[] { underAField, group("and", underAField), notAlone }) {
      assertRefused(restList(listQuery(criteria.toString())), NeoQueryParamGuard.CODE_REFUSED);
      for (String[] parameter : new String[][] { { "_summary", "{\"name\":\"count\"}" }, { "_distinct", "searchKey" } }) {
        assertRefused(restList(new HashMap<>(Map.of(parameter[0], parameter[1], "criteria", criteria.toString()))),
            NeoQueryParamGuard.CODE_REFUSED);
      }
    }
  }

  private static void assertRefused(RestCall call, String code) throws Exception {
    assertEquals(call.body(), 400, call.response.getHttpStatus());
    assertEquals(call.body(), code, call.response.getBody().getJSONObject("error").getString("code"));
  }

  /** A product with a text value, an optional value of a second text definition, and a number. */
  private String newMixProduct(String suffix, String text, String other, int number) {
    String product = newProduct(suffix);
    newValue(product, defText, text, null);
    if (other != null) {
      newValue(product, sampleDefinitions.get(1), other, null);
    }
    newValue(product, defNumber, null, BigDecimal.valueOf(number));
    return product;
  }

  private static Map<String, String> listQuery(String criteria) {
    return new HashMap<>(Map.of("criteria", criteria, "_startRow", "0", "_endRow", "49", "_noCount", "false"));
  }

  private static long summaryCount(String criteria) throws Exception {
    RestCall call = restList(new HashMap<>(Map.of("criteria", criteria, "_summary", "{\"name\":\"count\"}")));
    assertEquals(call.body(), 200, call.response.getHttpStatus());
    return call.page().getJSONArray("data").getJSONObject(0).getLong("name");
  }

  private static JSONObject clause(String field, String operator, String value) throws Exception {
    return new JSONObject().put("fieldName", field).put("operator", operator).put("value", value);
  }

  private static JSONObject anyOf(String field, String first, String second) throws Exception {
    return group("or", clause(field, "equals", first), clause(field, "equals", second));
  }

  private JSONObject nameStartsWith(String suffix) throws Exception {
    return clause("name", "startsWith", marker + "_" + suffix);
  }

  private static JSONObject group(String operator, JSONObject... clauses) throws Exception {
    JSONArray array = new JSONArray();
    for (JSONObject clause : clauses) {
      array.put(clause);
    }
    return new JSONObject().put("_constructor", "AdvancedCriteria").put("operator", operator).put("criteria", array);
  }

  /** The leaf the list's {@code criteria} carries for one attribute condition; a null value sends none. */
  private static JSONObject leaf(String definition, String operator, String value) throws Exception {
    JSONObject filter = new JSONObject().put("definitionId", definition).put("operator", operator);
    if (value != null) {
      filter.put("value", value);
    }
    return new JSONObject().put("attrFilter", filter);
  }

  private String textFilter(String operator, String value) throws Exception {
    return textFilter(defText, operator, value);
  }

  private static String textFilter(String definition, String operator, String value) throws Exception {
    return new JSONArray().put(new JSONObject().put("definitionId", definition).put("operator", operator)
        .put("value", value)).toString();
  }

  /** The {@code data} of a REST {@code _distinct=searchKey} fetch with a search term and attribute filters. */
  private JSONArray distinctSearchKeys(String search, String attrFilters) throws Exception {
    Map<String, String> query = new HashMap<>();
    query.put("_distinct", "searchKey");
    query.put("_distinctSearch", search);
    query.put("attrFilters", attrFilters);
    RestCall call = restList(query);
    assertEquals(call.body(), 200, call.response.getHttpStatus());
    return call.page().getJSONArray("data");
  }

  /**
   * ETP-6833: the list's whole-set aggregate ({@link NeoListAggregateQuery#groupBy}, which listTotals and the
   * payment and financial-account summaries go through) counts only the rows the custom-field filter keeps,
   * alone and combined with a core criterion.
   */
  @Test
  public void groupByCountsOnlyTheRowsTheAttributeFilterKeeps() throws Exception {
    String between = "[{\"definitionId\":\"" + defNumber + "\",\"operator\":\"between\",\"start\":100,\"end\":110}]";
    long unfiltered = groupedCount(Map.of());
    long filtered = groupedCount(Map.of("attrFilters", between));
    assertEquals(MATCHING_PRODUCTS, filtered);
    assertTrue("the filter must hide rows: " + unfiltered, unfiltered > filtered);

    // Combined with a core criterion: names MATCH_1.. whose value is exactly 100 (i % 11 == 0).
    String exactly = "[{\"definitionId\":\"" + defNumber + "\",\"operator\":\"between\",\"start\":100,\"end\":100}]";
    String criteria = new JSONObject().put("_constructor", "AdvancedCriteria").put("operator", "and")
        .put("criteria", new JSONArray().put(new JSONObject().put("fieldName", "name")
            .put("operator", "startsWith").put("value", marker + "_MATCH_1")))
        .toString();
    long expected = 0;
    for (int i = 0; i < MATCHING_PRODUCTS; i++) {
      if (("MATCH_" + i).startsWith("MATCH_1") && i % 11 == 0) {
        expected++;
      }
    }
    assertTrue(expected > 0);
    assertEquals(expected, groupedCount(Map.of("attrFilters", exactly, "criteria", criteria)));
  }

  @Test
  public void groupByOfAFilterThatMatchesNothingIsEmptyAndDoesNotFail() throws Exception {
    String none = "[{\"definitionId\":\"" + defNumber + "\",\"operator\":\"between\",\"start\":900,\"end\":901}]";

    assertEquals(0L, groupedCount(Map.of("attrFilters", none)));
  }

  @Test
  public void groupByTotalsOfACaseInsensitiveTextFilterEqualThePage() throws Exception {
    Map<String, String> query = Map.of("attrFilters", textFilter("iEquals", "T1-40005"));

    long total = groupedCount(query);

    assertEquals(1L, total);
    Map<String, String> params = new HashMap<>(query);
    params.put("_startRow", "0");
    params.put("_endRow", "9");
    params.put("_noCount", "false");
    assertEquals(total, listPageOf(params).getTotalRows());
  }

  /** ETP-6712 on the aggregate path: a quote or HQL fragment is bound, so it matches only its exact value. */
  @Test
  public void groupByBindsAHostileAttributeFilterValueLiterally() throws Exception {
    String hostile = "x' or '1'='1";
    newValue(newProduct("QUOTE"), defText, hostile, null);
    OBDal.getInstance().flush();
    OBDal.getInstance().commitAndClose();
    asClientA();

    assertEquals(1L, groupedCount(Map.of("attrFilters", textFilter("iEquals", hostile))));
    assertEquals(0L, groupedCount(Map.of("attrFilters", textFilter("iEquals", "x' or 1=1 --"))));
  }

  /**
   * ETP-6833, the acceptance path end to end: a real Sales Order list GET with a custom-field filter answers
   * {@code listTotals} over the filtered orders only (row count and grand total), not over the whole list.
   */
  @Test
  public void aSalesOrderListGetWithAttrFiltersTotalsOnlyTheFilteredOrders() throws Exception {
    String definition = newDefinitionForSpec("sales-order", "so_text", "T");
    OBDal.getInstance().flush();
    JSONObject all = restList("sales-order", new HashMap<>(), null).page().getJSONObject("listTotals");
    String orgIso = all.getString("orgCurrencyIso");
    // Completed orders: the demo data has no draft sales order. Their custom fields are locked for DAL writes
    // (CustomFieldLock.DOCUMENT), so the two values are inserted natively, which is all a filter needs to read.
    OBQuery<Order> completedOrders = OBDal.getInstance().createQuery(Order.class,
        "as o where o.salesTransaction = true and o.documentStatus = 'CO' and o.processed = true"
            + " and o.currency.iSOCode = :iso and o.grandTotalAmount > 0 order by o.id");
    completedOrders.setNamedParameter("iso", orgIso);
    completedOrders.setMaxResult(2);
    List<Order> orders = completedOrders.list();
    assertEquals("client A needs two completed sales orders in the organization currency", 2, orders.size());
    Order kept = orders.get(0);
    insertValueNatively(kept, definition, marker + "_KEEP");
    insertValueNatively(orders.get(1), definition, marker + "_OTHER");
    OBDal.getInstance().flush();
    OBDal.getInstance().commitAndClose();
    asClientA();
    BigDecimal keptTotal = OBDal.getInstance().get(Order.class, kept.getId()).getGrandTotalAmount();

    Map<String, String> filtered = new HashMap<>();
    filtered.put("attrFilters", textFilter(definition, "iEquals", marker + "_KEEP"));
    RestCall call = restList("sales-order", filtered, null);

    assertEquals(call.body(), 200, call.response.getHttpStatus());
    JSONObject totals = call.page().getJSONObject("listTotals");
    assertEquals(call.body(), 1L, totals.getLong("rowCount"));
    assertEquals(0, keptTotal.compareTo(
        new BigDecimal(totals.getJSONObject("columns").getJSONObject("grandTotalAmount").get("amount").toString())));
    assertEquals(call.ids(), List.of(kept.getId()));
    // The same GET without the filter totals the whole list, so the filtered totals are not just the page.
    JSONObject unfiltered = restList("sales-order", new HashMap<>(), null).page().getJSONObject("listTotals");
    assertTrue(unfiltered.toString(), unfiltered.getLong("rowCount") > 1L);
  }

  /** The count of the list's whole set for these query params, as {@code listTotals} asks it. */
  private static long groupedCount(Map<String, String> query) {
    // A real list read always carries its page bounds; without them core's unpaged-fetch guard reads an injected
    // preference that a plain instance does not have.
    Map<String, String> params = new HashMap<>(query);
    params.put("_startRow", "0");
    params.put("_endRow", "100");
    SFEntity header = CustomFieldTargets.header(CustomFieldTargets.spec("product"));
    NeoContext context = NeoContext.builder().specName("product").entityName(header.getName()).sfEntity(header)
        .adTab(header.getADTab()).queryParams(params).build();
    rememberListParams(context);
    long total = 0;
    try (MockedStatic<CustomFieldsFlag> flag = mockStatic(CustomFieldsFlag.class, CALLS_REAL_METHODS)) {
      flag.when(CustomFieldsFlag::isEnabled).thenReturn(true);
      for (Object[] row : NeoListAggregateQuery.of(context).groupBy("count(e.id), e.active", "e.active")) {
        total += ((Number) row[0]).longValue();
      }
    }
    return total;
  }

  private static NeoListPage listPageOf(Map<String, String> params) {
    SFEntity header = CustomFieldTargets.header(CustomFieldTargets.spec("product"));
    NeoContext context = NeoContext.builder().specName("product").entityName(header.getName()).sfEntity(header)
        .adTab(header.getADTab()).queryParams(params).build();
    try (MockedStatic<CustomFieldsFlag> flag = mockStatic(CustomFieldsFlag.class, CALLS_REAL_METHODS)) {
      flag.when(CustomFieldsFlag::isEnabled).thenReturn(true);
      return listPage(context);
    }
  }

  /** The page size follows {@code _endRow} but is capped at 10000, which bounds the id list spliced into HQL. */
  @Test
  public void thePageSizeIsCappedAtTenThousand() {
    Map<String, String> params = new HashMap<>(Map.of("attrSortDef", defNumber, "_startRow", "0",
        "_endRow", "49999", "_noCount", "false"));
    SFEntity header = CustomFieldTargets.header(CustomFieldTargets.spec("product"));
    NeoContext context = NeoContext.builder().specName("product").entityName(header.getName()).sfEntity(header)
        .adTab(header.getADTab()).queryParams(params).build();
    String readPredicate = rememberListParams(context);
    NeoListAggregateQuery list = spy(NeoListAggregateQuery.sortedOf(context));

    NeoListPage page;
    try (MockedStatic<NeoListAggregateQuery> lists = mockStatic(NeoListAggregateQuery.class, CALLS_REAL_METHODS)) {
      lists.when(() -> NeoListAggregateQuery.sortedOf(same(context))).thenReturn(list);
      page = new CustomFieldsListContributor().listPage(context, readPredicate);
    }

    verify(list).idsPage(any(), isNull(), any(), any(), eq(0), eq(10000));
    assertEquals(Math.min(page.getTotalRows(), 10000L), page.getIds().size());
  }

  /** The response written by one REST call, and whether it went through the hook pipeline. */
  private static final class RestCall {
    private NeoResponse response;
    private boolean hooksCalled;

    JSONObject page() throws Exception {
      return response.getBody().getJSONObject("response");
    }

    List<String> ids() throws Exception {
      JSONArray data = page().getJSONArray("data");
      List<String> ids = new ArrayList<>();
      for (int i = 0; i < data.length(); i++) {
        ids.add(data.getJSONObject(i).getString("id"));
      }
      return ids;
    }

    String body() {
      return String.valueOf(response.getBody());
    }
  }

  /**
   * One REST list GET of the product header through {@code NeoCrudHandler.handleWindowEntityCrud}: only the
   * servlet's HTTP seams are stubbed; the DAL params, the hook pipeline (custom-fields flag on), the default list path
   * and the contributors are the real ones. They are package-private in {@code schemaforge}, hence the reflection.
   */
  private static RestCall restList(Map<String, String> query) throws Exception {
    return restList(query, null);
  }

  /** {@link #restList(Map)} with an id in the path ({@code /product/<entity>/<recordId>}), or none when null. */
  private static RestCall restList(Map<String, String> query, String recordId) throws Exception {
    return restList("product", query, recordId);
  }

  /** {@link #restList(Map, String)} over the header list of any allowed window. */
  private static RestCall restList(String specName, Map<String, String> query, String recordId) throws Exception {
    SFSpec spec = CustomFieldTargets.spec(specName);
    SFEntity header = CustomFieldTargets.header(spec);
    Class<?> crudType = Class.forName("com.etendoerp.go.schemaforge.NeoCrudHandler");
    Class<?> supportType = Class.forName("com.etendoerp.go.schemaforge.NeoServletSupport");
    Method hooks = supportType.getDeclaredMethod("handleWithHooks", String.class, NeoContext.class, crudType);
    hooks.setAccessible(true);
    RestCall call = new RestCall();
    AtomicReference<Object> handler = new AtomicReference<>();
    AtomicBoolean hooksCalled = new AtomicBoolean();
    NeoServlet servlet = mock(NeoServlet.class, inv -> {
      switch (inv.getMethod().getName()) {
        case "findEntity":
          return header;
        case "extractQueryParams":
          return new HashMap<>(query);
        case "handleWithHooks":
          hooksCalled.set(true);
          return invoke(hooks, null, inv.getArgument(0), inv.getArgument(1), handler.get());
        case "writeResponse":
          call.response = inv.getArgument(1);
          return null;
        case "sendError":
          call.response = NeoResponse.error((int) inv.getArgument(1), (String) inv.getArgument(2));
          return null;
        default:
          return Answers.RETURNS_DEFAULTS.answer(inv);
      }
    });
    Constructor<?> crud = crudType.getDeclaredConstructor(NeoServlet.class);
    crud.setAccessible(true);
    handler.set(crud.newInstance(servlet));
    Constructor<NeoServlet.NeoPathInfo> path = NeoServlet.NeoPathInfo.class.getDeclaredConstructor(String.class,
        String.class, String.class);
    path.setAccessible(true);
    Method entityCrud = crudType.getDeclaredMethod("handleWindowEntityCrud", SFSpec.class,
        NeoServlet.NeoPathInfo.class, String.class, HttpServletRequest.class, HttpServletResponse.class);
    entityCrud.setAccessible(true);
    try (MockedStatic<CustomFieldsFlag> flag = mockStatic(CustomFieldsFlag.class, CALLS_REAL_METHODS)) {
      flag.when(CustomFieldsFlag::isEnabled).thenReturn(true);
      invoke(entityCrud, handler.get(), spec, path.newInstance(specName, header.getName(), recordId), "GET",
          mock(HttpServletRequest.class), mock(HttpServletResponse.class));
    }
    call.hooksCalled = hooksCalled.get();
    assertNotNull("the REST response must be captured", call.response);
    return call;
  }

  private static Object invoke(Method method, Object target, Object... args) throws Exception {
    try {
      return method.invoke(target, args);
    } catch (InvocationTargetException e) {
      throw e.getCause() instanceof Exception ? (Exception) e.getCause() : e;
    }
  }

  private static NeoListPage dateListPage(Map<String, String> filter) {
    Map<String, String> params = new HashMap<>(filter);
    params.put("_startRow", "0");
    params.put("_endRow", "9");
    params.put("_noCount", "false");
    SFEntity header = CustomFieldTargets.header(CustomFieldTargets.spec("product"));
    NeoContext context = NeoContext.builder().specName("product").entityName(header.getName()).sfEntity(header)
        .adTab(header.getADTab()).queryParams(params).build();
    return listPage(context);
  }

  /**
   * The attribute page starts from core's query for the DAL params the default list path remembered
   * (ETP-6591): the product list's own params, its header-tab filter and read predicate included.
   */
  private static NeoListPage listPage(NeoContext context) {
    String readPredicate = rememberListParams(context);
    return new CustomFieldsListContributor().listPage(context, readPredicate);
  }

  /** What the default list path does before the contributors run: remember the DAL params. */
  private static String rememberListParams(NeoContext context) {
    String readPredicate = NeoReadPredicates.resolve(context, NeoExtensionChannel.REST_SINGLE);
    Map<String, String> dalParams = new HashMap<>(context.getQueryParams());
    dalParams.put("_entityName", context.getAdTab().getTable().getName());
    dalParams.put("_noActiveFilter", "true");
    dalParams.put("_use_alias", "true");
    String where = NeoReadPredicates.and(CustomFieldTargets.windowFilter(context.getAdTab()), readPredicate);
    if (where != null && !where.isBlank()) {
      dalParams.put("whereAndFilterClause", where);
    }
    NeoListAggregateQuery.remember(context, dalParams);
    return readPredicate;
  }

  /** A text value of {@code definitionId} for {@code order}, bypassing the DAL events that lock a completed document. */
  private static void insertValueNatively(Order order, String definitionId, String text) {
    OBDal.getInstance().getSession().createNativeQuery(
        "insert into etgo_attr_record_value (etgo_attr_record_value_id, ad_client_id, ad_org_id, createdby, updatedby,"
            + " record_id, etgo_attr_def_id, value_text) values (get_uuid(), :client, :org, '100', '100', :record,"
            + " :def, :text)")
        .setParameter("client", order.getClient().getId()).setParameter("org", order.getOrganization().getId())
        .setParameter("record", order.getId()).setParameter("def", definitionId).setParameter("text", text)
        .executeUpdate();
  }

  private void newDateValue(String productId, String definitionId, LocalDateTime at) {
    com.etendoerp.go.schemaforge.data.ETGOAttrRecordValue value = OBProvider.getInstance()
        .get(com.etendoerp.go.schemaforge.data.ETGOAttrRecordValue.class);
    value.set("recordId", productId);
    value.setAttributeDefinition(OBDal.getInstance()
        .get(com.etendoerp.go.schemaforge.data.ETGOAttrDef.class, definitionId));
    value.setDateValue(Date.from(at.atZone(ZoneId.systemDefault()).toInstant()));
    OBDal.getInstance().save(value);
  }

  // ---- helpers ----

  private static Query<Product> pageQuery(String where, Object... nameValue) {
    OBQuery<Product> q = OBDal.getInstance().createQuery(Product.class, where);
    for (int i = 0; i < nameValue.length; i += 2) {
      q.setNamedParameter((String) nameValue[i], nameValue[i + 1]);
    }
    return q.createQuery();
  }

  private String newCategory() {
    return newCategory("", false);
  }

  private String newCategory(String suffix, boolean systemCategory) {
    ProductCategory category = OBProvider.getInstance().get(ProductCategory.class);
    category.setSearchKey(marker + "_CATEGORY" + suffix);
    category.setName(marker + "_CATEGORY" + suffix);
    category.setPlannedMargin(BigDecimal.ZERO);
    category.set("etgoIssystemcategory", systemCategory);
    OBDal.getInstance().save(category);
    return category.getId();
  }

  private String newDefinition(String code, String type, int sequence) {
    com.etendoerp.go.schemaforge.data.ETGOAttrDef definition = OBProvider.getInstance()
        .get(com.etendoerp.go.schemaforge.data.ETGOAttrDef.class);
    definition.setSearchKey(marker + "_" + code);
    definition.setName(marker + "_" + code);
    definition.setSpec(CustomFieldTargets.spec("product")); // the table (M_Product) is derived
    definition.setDataType(type);
    definition.setMandatory(false);
    definition.setSequenceNumber(BigDecimal.valueOf(sequence));
    OBDal.getInstance().save(definition);
    return definition.getId();
  }

  private String newDefinitionForSpec(String specName, String code, String type) {
    com.etendoerp.go.schemaforge.data.ETGOAttrDef definition = OBProvider.getInstance()
        .get(com.etendoerp.go.schemaforge.data.ETGOAttrDef.class);
    definition.setSearchKey(marker + "_" + code);
    definition.setName(marker + "_" + code);
    definition.setSpec(CustomFieldTargets.spec(specName));
    definition.setDataType(type);
    definition.setMandatory(false);
    OBDal.getInstance().save(definition);
    return definition.getId();
  }

  /**
   * An existing active business partner of client A in a readable organization. A copy cannot be inserted here:
   * {@code C_BPartner.EM_Etgo_Identifier} comes from a transactional sequence that the test client does not have. The
   * values written for it are removed by definition marker, and the partner itself is never modified.
   */
  private String existingBusinessPartner(int index) {
    return OBDal.getInstance().getSession()
        .createQuery("select bp.id from BusinessPartner bp where bp.client.id = :client and bp.active = true"
            + " and bp.organization.id in (:orgs) order by bp.id", String.class)
        .setParameter("client", CLIENT_A)
        .setParameterList("orgs", Arrays.asList(OBContext.getOBContext().getReadableOrganizations()))
        .setFirstResult(index).setMaxResults(1).uniqueResult();
  }

  private String newProductIn(String suffix, String categoryId) {
    String id = newProduct(suffix);
    OBDal.getInstance().get(Product.class, id)
        .setProductCategory(OBDal.getInstance().get(ProductCategory.class, categoryId));
    OBDal.getInstance().flush();
    return id;
  }

  private String newProduct(String suffix) {
    Product base = OBDal.getInstance().getSession()
        .createQuery("from Product p where p.client.id = :client and p.searchKey not like 'POC-%'"
            + " and p.searchKey not like :marker", Product.class)
        .setParameter("client", CLIENT_A).setParameter("marker", marker + "%").setMaxResults(1).uniqueResult();
    if (base == null) {
      throw new IllegalStateException("No base Product is available for client " + CLIENT_A);
    }
    Product product = (Product) DalUtil.copy(base, false);
    product.setSearchKey(marker + "_" + suffix);
    product.setName(marker + "_" + suffix);
    product.setProductCategory(OBDal.getInstance().get(ProductCategory.class, sampleCategory));
    OBDal.getInstance().save(product);
    // The value handler resolves the record with a query, and the DAL session never auto-flushes (FlushMode.COMMIT).
    OBDal.getInstance().flush();
    return product.getId();
  }

  private void newValue(String productId, String definitionId, String text, BigDecimal number) {
    com.etendoerp.go.schemaforge.data.ETGOAttrRecordValue value = OBProvider.getInstance()
        .get(com.etendoerp.go.schemaforge.data.ETGOAttrRecordValue.class);
    value.set("recordId", productId);
    value.setAttributeDefinition(OBDal.getInstance()
        .get(com.etendoerp.go.schemaforge.data.ETGOAttrDef.class, definitionId));
    value.setTextValue(text);
    value.setNumberValue(number);
    OBDal.getInstance().save(value);
  }

  private static void asClientA() {
    OBContext.setOBContext("100", "42D0EEB1C66F497A90DD526DC597E6F0", CLIENT_A,
        "19404EAD144C49A0AF37D54377CF452D");
    OBContext.setAdminMode(false);
  }

  private static void leaveAdminMode() {
    while (OBContext.getOBContext() != null && OBContext.getOBContext().isInAdministratorMode()) {
      OBContext.restorePreviousMode();
    }
  }

  private void exec(String sql) {
    OBDal.getInstance().getSession().createNativeQuery(sql).executeUpdate();
    OBDal.getInstance().commitAndClose();
  }

  /**
   * Writes {@code build/poc/<name>.sql}: the HQL, then the exact SQL Hibernate emits for it with every bound value
   * inlined (the benchmark appends its own {@code limit}/{@code offset}), and {@code <name>.count.sql} with the same
   * statement as an exact count.
   */
  private void capture(String name, Query<?> query) throws IOException {
    capture(name, query, true);
  }

  private void capture(String name, Query<?> query, boolean withCount) throws IOException {
    String hql = query.getQueryString();
    Files.createDirectories(OUT);
    Files.writeString(OUT.resolve(name + ".sql"), "-- HQL: " + hql + "\n" + toSql(hql, query) + "\n", StandardCharsets.UTF_8);
    if (!withCount) {
      return;
    }
    String countHql = "select count(e) " + hql.substring(hql.indexOf(" from ")).replaceAll("(?i) order by .*$", "");
    Files.writeString(OUT.resolve(name + ".count.sql"), "-- HQL: " + countHql + "\n" + toSql(countHql, query) + "\n",
        StandardCharsets.UTF_8);
  }

  private String toSql(String hql, Query<?> query) {
    SessionFactoryImplementor sf = (SessionFactoryImplementor) OBDal.getInstance().getSession().getSessionFactory();
    QueryTranslator qt = new ASTQueryTranslatorFactory().createQueryTranslator("poc", hql, Collections.emptyMap(), sf, null);
    qt.compile(Collections.emptyMap(), false);
    String sql = qt.getSQLString();
    java.util.regex.Matcher m = java.util.regex.Pattern.compile(":([A-Za-z_][A-Za-z0-9_]*)").matcher(hql);
    List<String> names = new ArrayList<>();
    while (m.find()) {
      names.add(m.group(1));
    }
    StringBuilder out = new StringBuilder();
    int from = 0;
    for (String name : names) {
      int q = sql.indexOf('?', from);
      out.append(sql, from, q).append(literal(query.getParameterValue(name)));
      from = q + 1;
    }
    return out.append(sql.substring(from)).toString();
  }

  private static String literal(Object v) {
    if (v instanceof Collection) {
      List<String> parts = new ArrayList<>();
      for (Object o : (Collection<?>) v) {
        parts.add(literal(o));
      }
      return String.join(", ", parts);
    }
    return v instanceof Number ? v.toString() : "'" + v.toString().replace("'", "''") + "'";
  }

  private static List<String> ids(List<Product> products) {
    List<String> r = new ArrayList<>();
    for (Product p : products) {
      r.add(p.getId());
    }
    return r;
  }

  @SuppressWarnings("unchecked")
  private static List<String> nativeIds(String sql) {
    return OBDal.getInstance().getSession().createNativeQuery(sql).list();
  }

  private static long nativeCount(String sql) {
    return ((Number) OBDal.getInstance().getSession().createNativeQuery(sql).uniqueResult()).longValue();
  }
}
