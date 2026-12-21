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
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.hibernate.query.NativeQuery;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.openbravo.base.provider.OBProvider;
import org.openbravo.base.weld.test.WeldBaseTest;
import org.openbravo.dal.core.DalUtil;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.access.Role;
import org.openbravo.model.common.plm.Product;
import org.openbravo.model.common.plm.ProductCategory;

import com.etendoerp.go.mcp.McpToolRouterTestAccess;
import com.etendoerp.go.schemaforge.BatchService;
import com.etendoerp.go.schemaforge.NeoResponse;
import com.etendoerp.go.schemaforge.data.ETGOAttrDef;
import com.etendoerp.go.schemaforge.data.ETGOAttrRecordValue;

/**
 * The custom fields of one record against the real database: a session of one client cannot read, write or learn
 * the existence of another client's record or definition, deleting a record deletes only its own client's values, a
 * document takes writes only in draft, and a record created in the request's transaction is found and written with
 * its values in that same transaction. Through the REST write paths (ETP-6584), a record and the custom fields of its
 * body ({@code _customFields}) commit or roll back together, and MCP {@code etendo_create} does not take them.
 * Fixtures are committed (the delete and the isolation need real commits), marked
 * with a prefix, and removed explicitly in {@link #cleanUp}; the completed sample order the draft tests flip is put
 * back to the completed and processed state it was picked in.
 *
 * @covers com.etendoerp.go.attributes.AttributeRecordValues
 * @covers com.etendoerp.go.attributes.AttributeRecordTarget
 * @covers com.etendoerp.go.attributes.CustomFieldRecordCleanup
 * @covers com.etendoerp.go.attributes.CustomFieldsWriteContributor
 * @covers com.etendoerp.go.schemaforge.NeoWriteContributors
 */
public class AttributeRecordValuesIntegrationTest extends WeldBaseTest {

  private static final String USER = "100";
  private static final String CLIENT_A = "23C59575B9CF467C9620760EB255B389";
  private static final String ROLE_A = "42D0EEB1C66F497A90DD526DC597E6F0";
  private static final String ORG_A = "19404EAD144C49A0AF37D54377CF452D";
  private static final String CLIENT_B = "4028E6C72959682B01295A070852010D";
  private static final String ROLE_B = "4028E6C72959682B01295A071429011E";
  private static final String ORG_B = "43D590B4814049C6B85C6545E8264E37";
  private static final String MARK = "ETP6588RV";
  /** A trigger of the REST tests that refuses a marked product category whose description ends with REFUSE. */
  private static final String REFUSING_TRIGGER = "etp6584_refuse_marked_category";
  private static final String CATEGORY_SPEC = "product-category";
  private static final String CATEGORY_ENTITY = "productCategory";
  private static final String CUSTOM_FIELDS = "_customFields";

  private final String marker = MARK + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
  /** Completed sample orders the test put in draft, restored to completed and processed by {@link #cleanUp}. */
  private final List<String> draftedOrders = new ArrayList<>();

  private String definitionA;
  private String definitionB;
  private String productA;
  private String productB;

  @Before
  public void setUpFixtures() {
    cleanUp();
    asClientB();
    String categoryB = newCategory("B_CAT");
    definitionB = newDefinition("B_DEF", "T", "product");
    productB = newProduct("B_PRODUCT", categoryB, CLIENT_B);
    newValue(productB, definitionB, "b-value");
    commit();

    asClientA();
    String categoryA = newCategory("A_CAT");
    definitionA = newDefinition("A_DEF", "T", "product");
    productA = newProduct("A_PRODUCT", categoryA, CLIENT_A);
    commit();
  }

  @After
  public void cleanUp() {
    try {
      OBDal.getInstance().rollbackAndClose();
      leaveAdminMode();
      exec("drop trigger if exists " + REFUSING_TRIGGER + "_trg on m_product_category");
      exec("drop function if exists " + REFUSING_TRIGGER + "()");
      for (String order : draftedOrders) {
        exec("update c_order set docstatus = 'CO', processed = 'Y' where c_order_id = '" + order + "'");
      }
      draftedOrders.clear();
      exec("delete from etgo_attr_record_value where etgo_attr_def_id in (select etgo_attr_def_id from etgo_attr_def"
          + " where value like '" + MARK + "%')");
      exec("delete from etgo_attr_record_value where record_id in (select m_product_id from m_product where value like '"
          + MARK + "%')");
      exec("delete from etgo_attr_def_option where etgo_attr_def_id in (select etgo_attr_def_id from etgo_attr_def"
          + " where value like '" + MARK + "%')");
      exec("delete from etgo_attr_def where value like '" + MARK + "%'");
      exec("delete from m_product where value like '" + MARK + "%'");
      exec("delete from m_product_category where value like '" + MARK + "%'");
    } finally {
      OBDal.getInstance().rollbackAndClose();
      leaveAdminMode();
    }
  }

  // ---- client isolation ----

  @Test
  public void aReadOfAnotherClientsRecordAnswersLikeAMissingIdAndRevealsNothing() throws Exception {
    NeoResponse foreign = AttributeRecordValues.read(read("product", productB));
    NeoResponse missing = AttributeRecordValues.read(read("product", "FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF"));

    assertEquals(404, foreign.getHttpStatus());
    assertEquals(missing.getBody().toString(), foreign.getBody().toString());
  }

  @Test
  public void aWriteOnAnotherClientsRecordIsTheSame404AndStoresNothing() throws Exception {
    NeoResponse foreign = AttributeRecordValues.write(write("product", productB, new JSONObject().put(definitionA, "x")));
    NeoResponse missing = AttributeRecordValues.write(
        write("product", "FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF", new JSONObject().put(definitionA, "x")));

    assertEquals(404, foreign.getHttpStatus());
    assertEquals(missing.getBody().toString(), foreign.getBody().toString());
    assertEquals("the other client's value is untouched", 1L,
        count("select count(*) from etgo_attr_record_value where record_id = '" + productB + "'"));
    assertEquals(0L, count("select count(*) from etgo_attr_record_value where etgo_attr_def_id = '" + definitionA + "'"));
  }

  @Test
  public void anotherClientsDefinitionIsAnUnknownKeyNamingIt() throws Exception {
    NeoResponse response = AttributeRecordValues.write(write("product", productA, new JSONObject().put(definitionB, "x")));

    assertEquals(422, response.getHttpStatus());
    assertEquals("custom_field_unknown", response.getBody().getJSONObject("error").getString("code"));
    assertEquals(definitionB, response.getBody().getJSONObject("error").getString("field"));
  }

  @Test
  public void theReadOfOwnRecordListsOnlyOwnClientsDefinitions() throws Exception {
    JSONObject data = row(AttributeRecordValues.read(read("product", productA)));

    List<String> ids = new ArrayList<>();
    for (int i = 0; i < data.getJSONArray("definitions").length(); i++) {
      ids.add(data.getJSONArray("definitions").getJSONObject(i).getString("id"));
    }
    assertTrue(ids.contains(definitionA));
    assertFalse(ids.contains(definitionB));
  }

  @Test
  public void deletingARecordDeletesItsOwnValuesAndNeverAnotherClientsValues() throws Exception {
    newValue(productA, definitionA, "a-value");
    commit();
    assertEquals(1L, count("select count(*) from etgo_attr_record_value where record_id = '" + productA + "'"));

    OBDal.getInstance().remove(OBDal.getInstance().get(Product.class, productA));
    commit();

    assertEquals(0L, count("select count(*) from etgo_attr_record_value where record_id = '" + productA + "'"));
    assertEquals("the other client's value stays", 1L,
        count("select count(*) from etgo_attr_record_value where record_id = '" + productB + "'"));
  }

  // ---- the contract on a master record ----

  @Test
  public void aValueIsWrittenReadBackMergedAndDeleted() throws Exception {
    String second = newDefinition("A_DEF2", "N", "product");
    commit();

    JSONObject written = row(AttributeRecordValues.write(write("product", productA,
        new JSONObject().put(definitionA, "red").put(second, "12.50"))));
    assertEquals("red", written.getJSONObject("_attributes").getJSONObject(definitionA).getString("value"));
    assertEquals(2L, count("select count(*) from etgo_attr_record_value where record_id = '" + productA + "'"));

    AttributeRecordValues.write(write("product", productA, new JSONObject().put(definitionA, "blue")));
    assertEquals("the key that was not sent is left alone", 2L,
        count("select count(*) from etgo_attr_record_value where record_id = '" + productA + "'"));
    JSONObject read = row(AttributeRecordValues.read(read("product", productA)));
    assertEquals("blue", read.getJSONObject("_attributes").getJSONObject(definitionA).getString("value"));
    assertEquals(0, new BigDecimal("12.5").compareTo(
        new BigDecimal(read.getJSONObject("_attributes").getJSONObject(second).get("value").toString())));

    AttributeRecordValues.write(write("product", productA, new JSONObject().put(definitionA, JSONObject.NULL)));
    assertEquals(1L, count("select count(*) from etgo_attr_record_value where record_id = '" + productA + "'"));
  }

  // ---- draft only, on a real C_Order ----

  @Test
  public void aSalesOrderTakesValuesOnlyWhileItIsInDraft() throws Exception {
    String definition = newDefinition("SO_DEF", "T", "sales-order");
    String order = draftOrder();
    commit();

    NeoResponse inDraft = AttributeRecordValues.write(write("sales-order", order, new JSONObject().put(definition, "ok")));
    assertTrue(row(inDraft).getBoolean("editable"));
    commit();

    exec("update c_order set docstatus = 'CO', processed = 'Y' where c_order_id = '" + order + "'");
    asClientA();

    NeoResponse completed = AttributeRecordValues.write(
        write("sales-order", order, new JSONObject().put(definition, "changed")));
    assertEquals(422, completed.getHttpStatus());
    assertEquals("ETGO_CustomFieldRecordNotEditable",
        completed.getBody().getJSONObject("error").getJSONArray("messageKeys").getString(0));
    asClientA();
    JSONObject read = row(AttributeRecordValues.read(read("sales-order", order)));
    assertFalse(read.getBoolean("editable"));
    assertEquals("the value written in draft is still read", "ok",
        read.getJSONObject("_attributes").getJSONObject(definition).getString("value"));
  }

  // ---- one transaction with the record ----

  @Test
  public void aRecordCreatedInTheRequestIsFoundAndItsValuesRollBackWithIt() throws Exception {
    String category = newCategory("TX_CAT");
    String created = newProduct("TX_PRODUCT", category, CLIENT_A); // flushed, not committed

    JSONObject data = row(AttributeRecordValues.write(write("product", created,
        new JSONObject().put(definitionA, "in-transaction"))));
    assertEquals("in-transaction", data.getJSONObject("_attributes").getJSONObject(definitionA).getString("value"));
    assertEquals(1L, count("select count(*) from etgo_attr_record_value where record_id = '" + created + "'"));

    OBDal.getInstance().rollbackAndClose();
    asClientA();

    assertEquals("the record and its value are one unit", 0L,
        count("select count(*) from m_product where m_product_id = '" + created + "'"));
    assertEquals(0L, count("select count(*) from etgo_attr_record_value where record_id = '" + created + "'"));
  }

  // ---- REST writes with custom fields (ETP-6584) ----

  /**
   * A trigger refuses the record write: the answer is the trigger's AD message, read exactly as without custom
   * fields, and no value is stored.
   */
  @Test
  public void aRestPatchWhoseRecordWriteATriggerRefusesAnswersTheAdMessageAndStoresNoValue() throws Exception {
    String definition = newDefinition("CAT_DEF", "T", CATEGORY_SPEC);
    String category = newCategory("TRG_CAT");
    commit();
    installRefusingTrigger();
    String refused = marker + "_REFUSE";

    NeoResponse plain = withCustomFieldsOn(() -> restPatch(category,
        new JSONObject().put("description", refused)));
    NeoResponse withValues = withCustomFieldsOn(() -> restPatch(category,
        new JSONObject().put("description", refused).put(CUSTOM_FIELDS, new JSONObject().put(definition, "v"))));

    assertEquals(String.valueOf(plain.getBody()), 422, plain.getHttpStatus());
    assertEquals(String.valueOf(withValues.getBody()), 422, withValues.getHttpStatus());
    String message = errorMessage(withValues);
    assertEquals("the same refusal reads the same with custom fields", errorMessage(plain), message);
    assertFalse("the AD message is translated: " + message, message.contains("@"));
    assertEquals(0L, count("select count(*) from etgo_attr_record_value where record_id = '" + category + "'"));
    assertEquals(0L, count("select count(*) from m_product_category where m_product_category_id = '" + category
        + "' and description = '" + refused + "'"));
  }

  @Test
  public void aRefusedValueRollsTheRecordChangeBack() throws Exception {
    String category = newCategory("VAL_CAT");
    commit();
    String changed = marker + "_CHANGED";

    NeoResponse response = withCustomFieldsOn(() -> restPatch(category, new JSONObject()
        .put("description", changed).put(CUSTOM_FIELDS, new JSONObject().put(definitionB, "x"))));

    assertEquals(String.valueOf(response.getBody()), 422, response.getHttpStatus());
    assertEquals("custom_field_unknown", response.getBody().getJSONObject("error").getString("code"));
    assertEquals("the record change is undone", 0L, count("select count(*) from m_product_category"
        + " where m_product_category_id = '" + category + "' and description = '" + changed + "'"));
    assertEquals(0L, count("select count(*) from etgo_attr_record_value where record_id = '" + category + "'"));
  }

  @Test
  public void aRestPatchOfOnlyCustomFieldsStoresThemAndLeavesTheRecordsUpdatedAlone() throws Exception {
    String definition = newDefinition("CAT_DEF", "T", CATEGORY_SPEC);
    String category = newCategory("UPD_CAT");
    commit();
    String updatedBefore = text("select to_char(updated, 'YYYY-MM-DD HH24:MI:SS.US') from m_product_category"
        + " where m_product_category_id = '" + category + "'");

    NeoResponse response = withCustomFieldsOn(() -> restPatch(category,
        new JSONObject().put(CUSTOM_FIELDS, new JSONObject().put(definition, "only-values"))));

    assertEquals(String.valueOf(response.getBody()), 200, response.getHttpStatus());
    assertEquals(1L, count("select count(*) from etgo_attr_record_value where record_id = '" + category
        + "' and etgo_attr_def_id = '" + definition + "' and value_text = 'only-values'"));
    assertEquals("a PATCH that changes no column does not bump updated", updatedBefore,
        text("select to_char(updated, 'YYYY-MM-DD HH24:MI:SS.US') from m_product_category"
            + " where m_product_category_id = '" + category + "'"));
  }

  @Test
  public void aRestBatchCreateWithCustomFieldsStoresTheRecordAndItsValues() throws Exception {
    String definition = newDefinition("CAT_DEF", "T", CATEGORY_SPEC);
    commit();
    String searchKey = marker + "_BATCH";
    JSONArray operations = new JSONArray().put(new JSONObject().put("id", "create").put("spec", CATEGORY_SPEC)
        .put("entity", CATEGORY_ENTITY).put("body", categoryBody(searchKey)
            .put(CUSTOM_FIELDS, new JSONObject().put(definition, "batch-value"))));

    JSONObject result = withCustomFieldsOn(() -> BatchService.forBatchOnly().executeBatch(operations));

    assertTrue(result.toString(), result.getBoolean(BatchService.FIELD_COMMITTED));
    asClientA();
    String created = text("select m_product_category_id from m_product_category where value = '" + searchKey + "'");
    assertNotNull("the batch created the record", created);
    assertEquals(1L, count("select count(*) from etgo_attr_record_value where record_id = '" + created
        + "' and etgo_attr_def_id = '" + definition + "' and value_text = 'batch-value'"));
  }

  /** {@code etendo_create} writes through its own pipeline, which never reaches the write contributors. */
  @Test
  public void mcpCreateDoesNotTakeCustomFields() throws Exception {
    String definition = newDefinition("CAT_DEF", "T", CATEGORY_SPEC);
    commit();

    String searchKey = marker + "_MCP";
    // Only fields the MCP contract of productCategory accepts (plannedMargin is not one of them).
    JSONObject fields = new JSONObject().put("searchKey", searchKey).put("name", searchKey).put("default", false)
        .put(CUSTOM_FIELDS, new JSONObject().put(definition, "mcp-value"));

    JSONObject result = withCustomFieldsOn(() -> McpToolRouterTestAccess.handleCreate(CATEGORY_SPEC,
        new JSONObject().put("entity", CATEGORY_ENTITY).put("fields", fields)));

    assertFalse(result.toString(), result.optBoolean("isError", false));
    asClientA();
    assertEquals("the record itself is created", 1L,
        count("select count(*) from m_product_category where value = '" + searchKey + "'"));
    assertEquals(result.toString(), 0L,
        count("select count(*) from etgo_attr_record_value where etgo_attr_def_id = '" + definition + "'"));
  }

  private JSONObject categoryBody(String searchKey) throws Exception {
    return new JSONObject().put("searchKey", searchKey).put("name", searchKey).put("plannedMargin", 0);
  }

  /** A trigger that refuses an update of a marked category to a description ending with REFUSE, with an AD message. */
  private void installRefusingTrigger() {
    exec("create or replace function " + REFUSING_TRIGGER + "() returns trigger as $body$ begin"
        + " if new.value like '" + MARK + "%' and new.description like '%_REFUSE' then"
        + " raise exception '@NotEqualBPartner@'; end if; return new; end; $body$ language plpgsql");
    exec("create trigger " + REFUSING_TRIGGER + "_trg before update on m_product_category for each row"
        + " execute procedure " + REFUSING_TRIGGER + "()");
    asClientA();
  }

  /** {@code NeoRestTestClient.patch}: the real REST dispatch; package-private in schemaforge, hence the reflection. */
  private static NeoResponse restPatch(String id, JSONObject changes) throws Exception {
    Method patch = Class.forName("com.etendoerp.go.schemaforge.NeoRestTestClient")
        .getDeclaredMethod("patch", String.class, String.class, String.class, JSONObject.class);
    patch.setAccessible(true);
    try {
      return (NeoResponse) patch.invoke(null, CATEGORY_SPEC, CATEGORY_ENTITY, id, changes);
    } catch (InvocationTargetException e) {
      throw e.getCause() instanceof Exception ? (Exception) e.getCause() : e;
    }
  }

  private static <T> T withCustomFieldsOn(Callable<T> call) throws Exception {
    try (MockedStatic<CustomFieldsFlag> flag = mockStatic(CustomFieldsFlag.class, CALLS_REAL_METHODS)) {
      flag.when(CustomFieldsFlag::isEnabled).thenReturn(true);
      return call.call();
    }
  }

  private static String errorMessage(NeoResponse response) throws Exception {
    return response.getBody().getJSONObject("error").getString("message");
  }

  @SuppressWarnings("unchecked")
  private String text(String sql) {
    NativeQuery<Object> query = OBDal.getInstance().getSession().createNativeQuery(sql);
    List<Object> rows = query.list();
    return rows.isEmpty() || rows.get(0) == null ? null : String.valueOf(rows.get(0));
  }

  // ---- helpers ----

  private static java.util.Map<String, String> read(String spec, String recordId) {
    java.util.Map<String, String> params = new java.util.HashMap<>();
    params.put("attrSpec", spec);
    params.put("attrRecord", recordId);
    return params;
  }

  private static JSONObject write(String spec, String recordId, JSONObject values) throws Exception {
    return new JSONObject().put("attrSpec", spec).put("recordId", recordId).put("values", values);
  }

  private static JSONObject row(NeoResponse response) throws Exception {
    assertEquals(String.valueOf(response.getBody()), 200, response.getHttpStatus());
    return response.getBody().getJSONObject("response").getJSONArray("data").getJSONObject(0);
  }

  private String newCategory(String suffix) {
    ProductCategory category = OBProvider.getInstance().get(ProductCategory.class);
    category.setSearchKey(marker + "_" + suffix);
    category.setName(marker + "_" + suffix);
    category.setPlannedMargin(BigDecimal.ZERO);
    OBDal.getInstance().save(category);
    return category.getId();
  }

  private String newDefinition(String suffix, String type, String spec) {
    ETGOAttrDef definition = OBProvider.getInstance().get(ETGOAttrDef.class);
    definition.setSearchKey(marker + "_" + suffix);
    definition.setName(marker + "_" + suffix);
    definition.setSpec(CustomFieldTargets.spec(spec)); // the table is derived from the window
    definition.setDataType(type);
    definition.setMandatory(false);
    OBDal.getInstance().save(definition);
    OBDal.getInstance().flush();
    return definition.getId();
  }

  private String newProduct(String suffix, String categoryId, String clientId) {
    Product base = OBDal.getInstance().getSession()
        .createQuery("from Product p where p.client.id = :client and p.searchKey not like :marker", Product.class)
        .setParameter("client", clientId).setParameter("marker", MARK + "%").setMaxResults(1).uniqueResult();
    if (base == null) {
      throw new IllegalStateException("No base Product is available for client " + clientId);
    }
    Product product = (Product) DalUtil.copy(base, false);
    product.setSearchKey(marker + "_" + suffix);
    product.setName(marker + "_" + suffix);
    product.setProductCategory(OBDal.getInstance().get(ProductCategory.class, categoryId));
    OBDal.getInstance().save(product);
    OBDal.getInstance().flush(); // the session never auto-flushes (FlushMode.COMMIT)
    return product.getId();
  }

  private void newValue(String recordId, String definitionId, String text) {
    ETGOAttrRecordValue value = OBProvider.getInstance().get(ETGOAttrRecordValue.class);
    value.set("recordId", recordId);
    value.setAttributeDefinition(OBDal.getInstance().get(ETGOAttrDef.class, definitionId));
    value.setTextValue(text);
    OBDal.getInstance().save(value);
    OBDal.getInstance().flush();
  }

  /**
   * A completed and processed sales order of client A (the only state the sample data has) put in draft; {@link
   * #cleanUp} puts it back. Only a completed order is picked, so the restore never changes an order that was not.
   */
  private String draftOrder() {
    String id = OBDal.getInstance().getSession()
        .createQuery("select o.id from Order o where o.client.id = :c and o.organization.id in (:orgs)"
            + " and o.documentStatus = 'CO' and o.processed = true and o.salesTransaction = true"
            + " and o.transactionDocument.return = false and o.transactionDocument.sOSubType not like 'OB'"
            + " order by o.id", String.class)
        .setParameter("c", CLIENT_A).setParameterList("orgs", AttributeTargetResolver.readableOrganizations())
        .setMaxResults(1).uniqueResult();
    assertTrue("the sample data has a completed sales order in client A", id != null);
    draftedOrders.add(id);
    exec("update c_order set docstatus = 'DR', processed = 'N' where c_order_id = '" + id + "'");
    asClientA();
    return id;
  }

  private static void asClientA() {
    OBContext.setOBContext(USER, ROLE_A, CLIENT_A, ORG_A);
    OBContext.setAdminMode(false);
  }

  /**
   * Client B, whose role (QA Testing Admin) is not a client admin in the sample data. Only an administrator writes
   * custom field definitions (ETP-6865), so the session's role is detached and flagged client admin in memory only:
   * it is never flushed, and the next {@code setOBContext} reloads it from the database.
   */
  private static void asClientB() {
    OBContext.setOBContext(USER, ROLE_B, CLIENT_B, ORG_B);
    OBContext.setAdminMode(false);
    Role role = OBContext.getOBContext().getRole();
    if (OBDal.getInstance().getSession().contains(role)) {
      OBDal.getInstance().getSession().evict(role);
    }
    role.setClientAdmin(true);
  }

  private static void leaveAdminMode() {
    while (OBContext.getOBContext() != null && OBContext.getOBContext().isInAdministratorMode()) {
      OBContext.restorePreviousMode();
    }
  }

  private void commit() {
    OBDal.getInstance().commitAndClose();
    asClientA();
  }

  @SuppressWarnings("unchecked")
  private long count(String sql) {
    NativeQuery<Object> query = OBDal.getInstance().getSession().createNativeQuery(sql);
    return ((Number) query.list().get(0)).longValue();
  }

  private void exec(String sql) {
    OBDal.getInstance().getSession().createNativeQuery(sql).executeUpdate();
    OBDal.getInstance().commitAndClose();
  }
}
