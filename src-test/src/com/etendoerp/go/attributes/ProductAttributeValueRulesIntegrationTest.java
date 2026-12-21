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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.hibernate.FlushMode;
import org.hibernate.query.NativeQuery;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.mockito.invocation.InvocationOnMock;
import org.openbravo.base.provider.OBProvider;
import org.openbravo.dal.core.DalUtil;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.access.Role;
import org.openbravo.model.common.plm.Product;
import org.openbravo.model.common.plm.ProductCategory;
import org.openbravo.base.weld.test.WeldBaseTest;

import com.etendoerp.go.schemaforge.MessageKeyedException;
import com.etendoerp.go.schemaforge.NeoMessageText;
import com.etendoerp.go.schemaforge.data.ETGOAttrDef;
import com.etendoerp.go.schemaforge.data.ETGOAttrDefOption;
import com.etendoerp.go.schemaforge.data.ETGOAttrRecordValue;

/**
 * ETP-5977 POC, H2 and H5 against the real database: the DAL entities, the cascade from Product to
 * its attribute values, and every value and lifecycle rule enforced by
 * {@link AttributeValueEventHandler} and {@link AttributeDefinitionEventHandler}.
 *
 * <p>Fixtures are committed (the cascade and FK checks need real commits) and removed by marker in
 * {@link #cleanUp()} with native SQL.
 *
 * <p>It also pins the window rule of ETP-6587: both order windows share {@code C_Order}, and a value written for a
 * definition of one must be refused for a record of the other. Since ETP-6588 a value is written only on a draft
 * document, so those tests put a completed sample order back in draft for the test, and a record deleted through
 * the DAL deletes its values ({@code CustomFieldRecordCleanup}).
 *
 * @covers com.etendoerp.go.attributes.CustomFieldRecordCleanup
 * @covers com.etendoerp.go.attributes.AttributeValueEventHandler
 * @covers com.etendoerp.go.attributes.CustomFieldTargets
 * @covers com.etendoerp.go.attributes.AttributeDefinitionEventHandler
 * <p>ETP-6634: a refusal raised by a DAL observer during an UPDATE flush must be worded without a nested flush.
 * Each such case counts how many times the refusal was worded (the observer runs once per flush) and checks the
 * thread's connection still answers after {@code rollbackAndClose}.
 *
 * @covers com.etendoerp.go.attributes.ConfigurableAttributeRules
 * @covers com.etendoerp.go.attributes.AttributeOptionEventHandler
 * @covers com.etendoerp.go.schemaforge.NeoMessageText
 * @covers com.etendoerp.go.schemaforge.MessageKeyedException
 */
public class ProductAttributeValueRulesIntegrationTest extends WeldBaseTest {

  private static final String USER = "100";
  private static final String ROLE_A = "42D0EEB1C66F497A90DD526DC597E6F0";
  private static final String CLIENT_A = "23C59575B9CF467C9620760EB255B389";
  private static final String ORG_A = "19404EAD144C49A0AF37D54377CF452D";
  private static final String ROLE_B = "4028E6C72959682B01295A071429011E";
  private static final String CLIENT_B = "4028E6C72959682B01295A070852010D";
  private static final String ORG_B = "43D590B4814049C6B85C6545E8264E37";
  private static final String MARK = "ETP5977IT";

  private String catWine;
  private String defText;
  private String defNum;
  /** Completed sample orders {@link #draftOrder} put in draft, restored by {@link #cleanUp}. */
  private final List<String> draftedOrders = new ArrayList<>();

  @Before
  public void setUpFixtures() {
    cleanUp();
    asClientA();
    catWine = newCategory(MARK + "-WINE");
    defText = newDefinition("t", "T");
    defNum = newDefinition("n", "N");
    commit();
  }

  @After
  public void cleanUp() {
    try {
      OBDal.getInstance().rollbackAndClose();
      leaveAdminMode();
      for (String order : draftedOrders) {
        exec("update c_order set docstatus = 'CO', processed = 'Y' where c_order_id = '" + order + "'");
      }
      draftedOrders.clear();
      exec("delete from etgo_attr_record_value where record_id in (select m_product_id from m_product where value like '" + MARK + "%')");
      exec("delete from etgo_attr_record_value where etgo_attr_def_id in (select etgo_attr_def_id from etgo_attr_def where value like '" + MARK + "%')");
      exec("delete from etgo_attr_def_option where etgo_attr_def_id in (select etgo_attr_def_id from etgo_attr_def where value like '" + MARK + "%')");
      exec("delete from etgo_attr_def where value like '" + MARK + "%'");
      exec("delete from m_product where value like '" + MARK + "%'");
      exec("delete from m_product_category where value like '" + MARK + "%'");
    } finally {
      OBDal.getInstance().rollbackAndClose();
      leaveAdminMode();
    }
  }

  private static void leaveAdminMode() {
    while (OBContext.getOBContext() != null && OBContext.getOBContext().isInAdministratorMode()) {
      OBContext.restorePreviousMode();
    }
  }

  // ---- H2 ----

  /**
   * RECORD_ID has no foreign key, so the database cascades nothing: since ETP-6588 {@code CustomFieldRecordCleanup}
   * deletes the values of a record deleted through the DAL, in the same transaction.
   */
  @Test
  public void deletingAProductThroughDalDeletesItsGenericValues() {
    String product = newProduct("P1", catWine);
    newValue(product, defText, "red", null);
    newValue(product, defNum, null, new BigDecimal("12.5"));
    commit();
    assertEquals(2L, count("select count(*) from etgo_attr_record_value where record_id = '" + product + "'"));

    OBDal.getInstance().remove(OBDal.getInstance().get(Product.class, product));
    commit();

    assertEquals("a record deleted through the DAL takes its custom field values with it", 0L,
        count("select count(*) from etgo_attr_record_value where record_id = '" + product + "'"));
  }

  @Test
  public void aDirectSqlDeleteDoesNotCascadeThroughPolymorphicRecordId() {
    String product = newProduct("P2", catWine);
    newValue(product, defText, "red", null);
    commit();
    exec("delete from m_product where m_product_id = '" + product + "'");
    assertEquals(1L, count("select count(*) from etgo_attr_record_value where record_id = '" + product + "'"));
    exec("delete from etgo_attr_record_value where record_id = '" + product + "'");
  }

  @Test
  public void aGenericValueCanBeFoundByItsRecordId() {
    String product = newProduct("P3", catWine);
    newValue(product, defText, "red", null);
    commit();
    assertEquals(1L, count("select count(*) from etgo_attr_record_value where record_id = '" + product + "'"));
  }

  // ---- H5: value rules ----

  @Test
  public void aTextValueForATextDefinitionIsAccepted() {
    String product = newProduct("P4", catWine);
    newValue(product, defText, "red", null);
    commit();
  }

  @Test
  public void aProductAttributeCanBeCreatedReadUpdatedAndDeletedThroughDal() {
    String product = newProduct("CRUD", catWine);
    String valueId = newValue(product, defText, "created", null);
    commit();

    ETGOAttrRecordValue created = OBDal.getInstance().get(ETGOAttrRecordValue.class, valueId);
    assertEquals(product, created.get("recordId"));
    assertEquals(defText, created.getAttributeDefinition().getId());
    assertEquals("created", created.getTextValue());

    created.setTextValue("updated");
    commit();
    ETGOAttrRecordValue updated = OBDal.getInstance().get(ETGOAttrRecordValue.class, valueId);
    assertEquals("updated", updated.getTextValue());

    OBDal.getInstance().remove(updated);
    commit();

    assertNull(OBDal.getInstance().get(ETGOAttrRecordValue.class, valueId));
    assertEquals(0L, count("select count(*) from etgo_attr_record_value where etgo_attr_record_value_id = '"
        + valueId + "'"));
  }

  @Test
  public void aNumberInATextDefinitionIsRejected() {
    String product = newProduct("P5", catWine);
    commit();
    assertRejected(ConfigurableAttributeRules.MSG_VALUE_TYPE_MISMATCH, () -> newValue(product, defText, null, BigDecimal.ONE));
  }

  @Test
  public void aTextInANumberDefinitionIsRejected() {
    String product = newProduct("P6", catWine);
    commit();
    assertRejected(ConfigurableAttributeRules.MSG_VALUE_TYPE_MISMATCH, () -> newValue(product, defNum, "x", null));
  }

  @Test
  public void bothValueColumnsSetIsRejected() {
    String product = newProduct("P7", catWine);
    commit();
    assertRejected(ConfigurableAttributeRules.MSG_ONE_VALUE_COLUMN, () -> newValue(product, defNum, "x", BigDecimal.ONE));
  }

  @Test
  public void aDefinitionFromAnotherClientIsRejected() {
    String product = newProduct("P9", catWine);
    commit();
    asClientB();
    String foreignDef = newDefinition("tb", "T");
    commit();
    asClientA();
    // The DAL read filter would hide the client B definition from a client A session; the handler must still refuse it.
    assertRejected(CustomFieldTargets.MSG_RECORD_OUTSIDE_WINDOW,
        () -> newValue(product, foreignDef, "x", null));
  }

  @Test
  public void aDefinitionOfContactsDerivesTheBusinessPartnerTable() {
    ETGOAttrDef def = OBProvider.getInstance().get(ETGOAttrDef.class);
    def.setSearchKey(MARK + "_BPARTNER_" + UUID.randomUUID().toString().substring(0, 6));
    def.setName(def.getSearchKey());
    def.setSpec(CustomFieldTargets.spec("contacts")); // the table is derived, never set
    def.setDataType("T");
    def.setMandatory(false);
    OBDal.getInstance().save(def);
    OBDal.getInstance().flush();
    assertEquals("291", def.getTable().getId());
  }

  @Test
  public void aSalesOrderDefinitionAcceptsASalesOrderValue() {
    String salesDefinition = newDefinition("so", "T", "sales-order");
    String salesOrder = draftOrder(true);
    commit();

    String value = newValue(salesOrder, salesDefinition, "ok", null);
    commit();

    assertEquals(1L, count("select count(*) from etgo_attr_record_value where etgo_attr_record_value_id = '" + value + "'"));
  }

  @Test
  public void aSalesOrderDefinitionRefusesAValueForAPurchaseOrder() {
    String salesDefinition = newDefinition("so", "T", "sales-order");
    String purchaseOrder = existingOrder(false);
    commit();

    assertRejected(CustomFieldTargets.MSG_RECORD_OUTSIDE_WINDOW,
        () -> newValue(purchaseOrder, salesDefinition, "nope", null));
  }

  @Test
  public void aPurchaseOrderDefinitionRefusesAValueForASalesOrderAndAcceptsOneForAPurchaseOrder() {
    String purchaseDefinition = newDefinition("po", "T", "purchase-order");
    String salesOrder = draftOrder(true);
    String purchaseOrder = draftOrder(false);
    commit();

    assertRejected(CustomFieldTargets.MSG_RECORD_OUTSIDE_WINDOW,
        () -> newValue(salesOrder, purchaseDefinition, "nope", null));
    newValue(purchaseOrder, purchaseDefinition, "ok", null);
    commit();

    assertEquals(1L, count("select count(*) from etgo_attr_record_value where record_id = '" + purchaseOrder
        + "' and etgo_attr_def_id = '" + purchaseDefinition + "'"));
  }

  @Test
  public void aValueCannotBeMovedToAnotherProduct() {
    String p1 = newProduct("P10", catWine);
    String p2 = newProduct("P11", catWine);
    String value = newValue(p1, defText, "red", null);
    commit();
    ETGOAttrRecordValue v = OBDal.getInstance().get(ETGOAttrRecordValue.class, value);
    v.set("recordId", p2);
    assertRejected(ConfigurableAttributeRules.MSG_VALUE_IDENTITY_LOCKED, () -> OBDal.getInstance().flush());
  }

  // ---- H5: lifecycle ----

  @Test
  public void changingTheTypeOfADefinitionWithValuesIsBlocked() {
    String product = newProduct("P12", catWine);
    newValue(product, defText, "red", null);
    commit();
    ETGOAttrDef def = OBDal.getInstance().get(ETGOAttrDef.class, defText);
    def.setDataType("N");
    assertRejected(ConfigurableAttributeRules.MSG_TYPE_LOCKED, () -> OBDal.getInstance().flush());
  }

  @Test
  public void changingTheTypeOfADefinitionWithoutValuesIsAllowed() {
    ETGOAttrDef def = OBDal.getInstance().get(ETGOAttrDef.class, defNum);
    def.setDataType("T");
    commit();
  }

  @Test
  public void aDeactivatedDefinitionKeepsValuesReadOnly() {
    String product = newProduct("P16", catWine);
    String value = newValue(product, defText, "red", null);
    commit();
    exec("update etgo_attr_def set isactive = 'N' where etgo_attr_def_id = '" + defText + "'");
    OBDal.getInstance().getSession().clear();

    assertEquals(1L, count("select count(*) from etgo_attr_record_value where etgo_attr_record_value_id = '" + value + "'"));
    ETGOAttrRecordValue v = OBDal.getInstance().get(ETGOAttrRecordValue.class, value);
    v.setTextValue("changed");
    assertRejected(ConfigurableAttributeRules.MSG_DEFINITION_INACTIVE, () -> OBDal.getInstance().flush());
  }

  @Test
  public void deletingADefinitionWithValuesIsBlockedByTheForeignKey() {
    String product = newProduct("P17", catWine);
    newValue(product, defText, "red", null);
    commit();
    try {
      exec("delete from etgo_attr_def where etgo_attr_def_id = '" + defText + "'");
      fail("the foreign key should block the delete");
    } catch (RuntimeException expected) {
      assertTrue(messageChain(expected), messageChain(expected).contains("etgo_arv_def_fk"));
    }
  }

  @Test
  public void aMandatoryDefinitionIsNotEnforcedOnProductSave() {
    ETGOAttrDef def = OBDal.getInstance().get(ETGOAttrDef.class, defText);
    def.setMandatory(true);
    newProduct("P18", catWine);
    commit(); // saving a product without its mandatory value succeeds: informational in the POC
  }

  // ---- ETP-6634: a refusal during an UPDATE flush fires the observer once and leaves the connection usable ----

  @Test
  public void markingAListWithoutOptionsMandatoryIsRefusedOnceAndTheConnectionSurvives() {
    String list = newDefinition("l", ConfigurableAttributeRules.TYPE_ENUM);
    commit();
    ETGOAttrDef def = OBDal.getInstance().get(ETGOAttrDef.class, list);
    def.setMandatory(true);

    assertRefusedOnceThenConnectionSurvives(ConfigurableAttributeRules.MSG_MANDATORY_LIST_NEEDS_OPTION);
  }

  @Test
  public void anUpdatedValueRefusedByTheValueHandlerIsRefusedOnceAndTheConnectionSurvives() {
    String product = newProduct("P20", catWine);
    String value = newValue(product, defText, "red", null);
    commit();
    ETGOAttrRecordValue stored = OBDal.getInstance().get(ETGOAttrRecordValue.class, value);
    stored.setTextValue(null);
    stored.setNumberValue(BigDecimal.ONE);

    assertRefusedOnceThenConnectionSurvives(ConfigurableAttributeRules.MSG_VALUE_TYPE_MISMATCH);
  }

  @Test
  public void deactivatingTheLastOptionOfAMandatoryListIsRefusedOnceAndTheConnectionSurvives() {
    String list = newDefinition("lo", ConfigurableAttributeRules.TYPE_ENUM);
    String option = newOption(list, "only");
    commit();
    OBDal.getInstance().get(ETGOAttrDef.class, list).setMandatory(true);
    commit();
    OBDal.getInstance().get(ETGOAttrDefOption.class, option).setActive(false);

    assertRefusedOnceThenConnectionSurvives(ConfigurableAttributeRules.MSG_MANDATORY_LIST_NEEDS_OPTION);
  }

  // ---- helpers ----

  private String newCategory(String value) {
    ProductCategory c = OBProvider.getInstance().get(ProductCategory.class);
    c.setSearchKey(value);
    c.setName(value);
    c.setPlannedMargin(BigDecimal.ZERO);
    OBDal.getInstance().save(c);
    return c.getId();
  }

  private String newDefinition(String code, String type) {
    return newDefinition(code, type, "product");
  }

  private String newDefinition(String code, String type, String spec) {
    ETGOAttrDef d = OBProvider.getInstance().get(ETGOAttrDef.class);
    d.setSearchKey(MARK + "_" + code + "_" + UUID.randomUUID().toString().substring(0, 6));
    d.setName(d.getSearchKey());
    d.setSpec(CustomFieldTargets.spec(spec));
    d.setDataType(type);
    d.setMandatory(false);
    OBDal.getInstance().save(d);
    return d.getId();
  }

  private String newOption(String definitionId, String key) {
    ETGOAttrDefOption option = OBProvider.getInstance().get(ETGOAttrDefOption.class);
    option.setAttributeDefinition(OBDal.getInstance().get(ETGOAttrDef.class, definitionId));
    option.setValue(key);
    option.setName(key);
    OBDal.getInstance().save(option);
    OBDal.getInstance().flush();
    return option.getId();
  }

  /**
   * Flushes the changes the test left pending and expects one refusal keyed {@code key}, worded exactly once (the
   * observer ran once, no nested flush ran it again), the session's flush mode unchanged, and, after
   * {@code rollbackAndClose}, a connection that answers {@code select 1} and a DAL read that finds a fixture.
   */
  private void assertRefusedOnceThenConnectionSurvives(String key) {
    AtomicInteger wordings = new AtomicInteger();
    FlushMode before = OBDal.getInstance().getSession().getHibernateFlushMode();
    try (MockedStatic<NeoMessageText> ignored = Mockito.mockStatic(NeoMessageText.class, invocation -> {
      if (isWordingOf(invocation, key)) {
        wordings.incrementAndGet();
      }
      return invocation.callRealMethod();
    })) {
      try {
        OBDal.getInstance().flush();
        fail("expected a rejection keyed " + key);
      } catch (RuntimeException e) {
        assertEquals(messageChain(e), key, keyOf(e));
      }
    }
    assertEquals("the refusal is worded once: the observer fired once", 1, wordings.get());
    assertEquals(before, OBDal.getInstance().getSession().getHibernateFlushMode());

    OBDal.getInstance().rollbackAndClose();
    asClientA();
    assertEquals(1L, count("select 1"));
    assertNotNull(OBDal.getInstance().get(ETGOAttrDef.class, defText));
  }

  /** {@code NeoMessageText.text(key, language, args...)}, the one overload every wording ends in. */
  private static boolean isWordingOf(InvocationOnMock invocation, String key) {
    return "text".equals(invocation.getMethod().getName()) && invocation.getMethod().getParameterCount() == 3
        && key.equals(invocation.getArgument(0));
  }

  private String newProduct(String code, String category) {
    Product base = (Product) OBDal.getInstance().getSession()
        .createQuery("from Product p where p.client.id = :c and p.searchKey not like 'POC-%' and p.searchKey not like :m",
            Product.class)
        .setParameter("c", CLIENT_A).setParameter("m", MARK + "%").setMaxResults(1).uniqueResult();
    Product p = (Product) DalUtil.copy(base, false);
    p.setSearchKey(MARK + "-" + code);
    p.setName(MARK + "-" + code);
    p.setProductCategory(OBDal.getInstance().get(ProductCategory.class, category));
    OBDal.getInstance().save(p);
    // The value handler resolves the record with a query, and the DAL session never auto-flushes (FlushMode.COMMIT).
    OBDal.getInstance().flush();
    return p.getId();
  }

  /**
   * A standard (non-return) order of client A that the window of the requested side owns: the sales order window
   * lists {@code salesTransaction = true}, the purchase order window {@code salesTransaction = false}, both over
   * the same C_Order table. Existing sample data is used because an order cannot be copied without its lifecycle.
   * Only completed and processed orders are picked: {@link #cleanUp} restores a drafted order to exactly that state,
   * so an order that was a draft or voided to begin with can never be left completed by this test.
   */
  private String existingOrder(boolean sales) {
    String where = "o.documentStatus = 'CO' and o.processed = true and " + (sales
        ? "o.salesTransaction = true and o.transactionDocument.return = false"
            + " and o.transactionDocument.sOSubType not like 'OB'"
        : "o.salesTransaction = false and o.transactionDocument.return = false");
    String id = OBDal.getInstance().getSession()
        .createQuery("select o.id from Order o where o.client.id = :c and o.organization.id in (:orgs) and " + where
            + " order by o.id", String.class)
        .setParameter("c", CLIENT_A)
        .setParameterList("orgs", AttributeTargetResolver.readableOrganizations()).setMaxResults(1).uniqueResult();
    assertTrue("the sample data has a completed " + (sales ? "sales" : "purchase") + " order in client A", id != null);
    return id;
  }

  /**
   * An order of {@link #existingOrder} put back in draft: a value can be written only on a draft document (ETP-6588)
   * and the sample data holds completed orders only. {@link #cleanUp} restores it to completed and processed, the
   * only state the sample data has.
   */
  private String draftOrder(boolean sales) {
    String id = existingOrder(sales);
    draftedOrders.add(id);
    exec("update c_order set docstatus = 'DR', processed = 'N' where c_order_id = '" + id + "'");
    asClientA();
    return id;
  }

  private String newValue(String product, String def, String text, BigDecimal number) {
    ETGOAttrRecordValue v = OBProvider.getInstance().get(ETGOAttrRecordValue.class);
    v.set("recordId", product);
    v.setAttributeDefinition(OBDal.getInstance().get(ETGOAttrDef.class, def));
    v.setTextValue(text);
    v.setNumberValue(number);
    OBDal.getInstance().save(v);
    OBDal.getInstance().flush();
    return v.getId();
  }

  /** NEO runs in admin mode, so the tests do too: the new tables have no window and no role entity grant. */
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

  private void commit() {
    OBDal.getInstance().commitAndClose();
    asClientA();
  }

  /** The refusal is keyed, so NEO answers it 422 with the key in {@code messageKeys} (QA BUG-4). */
  private void assertRejected(String expectedKey, Runnable action) {
    try {
      action.run();
      OBDal.getInstance().flush();
      fail("expected a rejection keyed " + expectedKey);
    } catch (RuntimeException e) {
      assertTrue(messageChain(e), keyOf(e) != null && keyOf(e).equals(expectedKey));
      OBDal.getInstance().rollbackAndClose();
      asClientA();
    }
  }

  private static String keyOf(Throwable e) {
    for (Throwable t = e; t != null; t = t.getCause()) {
      if (t instanceof MessageKeyedException) {
        return ((MessageKeyedException) t).getMessageKey();
      }
    }
    return null;
  }

  private static String messageChain(Throwable e) {
    StringBuilder chain = new StringBuilder();
    for (Throwable t = e; t != null; t = t.getCause()) {
      chain.append(t.getMessage()).append(" | ");
    }
    return chain.toString();
  }

  @SuppressWarnings("unchecked")
  private long count(String sql) {
    NativeQuery<Object> q = OBDal.getInstance().getSession().createNativeQuery(sql);
    List<Object> r = q.list();
    return ((Number) r.get(0)).longValue();
  }

  private void exec(String sql) {
    OBDal.getInstance().getSession().createNativeQuery(sql).executeUpdate();
    OBDal.getInstance().commitAndClose();
  }
}
