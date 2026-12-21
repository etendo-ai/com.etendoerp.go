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

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.math.BigDecimal;
import java.util.UUID;

import org.hibernate.query.NativeQuery;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.openbravo.base.provider.OBProvider;
import org.openbravo.base.weld.test.WeldBaseTest;
import org.openbravo.dal.core.DalUtil;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.access.Role;
import org.openbravo.model.common.plm.Product;
import org.openbravo.model.common.plm.ProductCategory;

import com.etendoerp.go.schemaforge.MessageKeyedException;
import com.etendoerp.go.schemaforge.data.ETGOAttrDef;
import com.etendoerp.go.schemaforge.data.ETGOAttrDefOption;
import com.etendoerp.go.schemaforge.data.ETGOAttrRecordValue;

/**
 * ETP-5977, H3: a session of client A cannot update or delete an attribute record of client B. The gap is core's
 * {@code DefaultJsonDataService#remove}/{@code update}, which load by id without a client filter; the guard is a DAL
 * observer, so it is exercised here at the DAL, the layer every channel shares. Creates isolated fixtures for both
 * clients so the test does not depend on an external dataset.
 *
 * @covers com.etendoerp.go.attributes.AttributeTenantWriteGuard
 */
public class AttributeTenantWriteGuardIntegrationTest extends WeldBaseTest {

  private static final String CLIENT_A = "23C59575B9CF467C9620760EB255B389";
  private static final String CLIENT_B = "4028E6C72959682B01295A070852010D";
  private static final String USER = "100";
  private static final String ROLE_A = "42D0EEB1C66F497A90DD526DC597E6F0";
  private static final String ORG_A = "19404EAD144C49A0AF37D54377CF452D";
  private static final String ROLE_B = "4028E6C72959682B01295A071429011E";
  private static final String ORG_B = "43D590B4814049C6B85C6545E8264E37";

  private final String marker = "ETP5977TG_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
  private String bValue;
  private String bDefinition;
  private String bOption;
  private String aValue;

  @Before
  public void setUpFixtures() {
    asClientB();
    String bCategory = newCategory("B_CATEGORY");
    String bDef = newDefinition("B_DEFINITION");
    String bProduct = newProduct("B_PRODUCT", bCategory, CLIENT_B);
    newValue(bProduct, bDef);
    // A list field whose option is in use: its in-use refusal is exactly what must not reach another tenant.
    String bList = newDefinition("B_LIST", "L");
    newOption(bList, "fixture");
    newValue(bProduct, bList);
    OBDal.getInstance().commitAndClose();

    asClientA();
    String aCategory = newCategory("A_CATEGORY");
    String aDef = newDefinition("A_DEFINITION");
    String aProduct = newProduct("A_PRODUCT", aCategory, CLIENT_A);
    newValue(aProduct, aDef);
    OBDal.getInstance().commitAndClose();

    asClientA();
    bValue = one("select etgo_attr_record_value_id from etgo_attr_record_value where ad_client_id = '" + CLIENT_B
        + "' and etgo_attr_def_id in (select etgo_attr_def_id from etgo_attr_def where value = '" + marker
        + "_B_DEFINITION')");
    bDefinition = one("select etgo_attr_def_id from etgo_attr_def where ad_client_id = '" + CLIENT_B
        + "' and value like '" + marker + "_B_DEFINITION'");
    bOption = one("select etgo_attr_def_option_id from etgo_attr_def_option where ad_client_id = '" + CLIENT_B
        + "' and etgo_attr_def_id in (select etgo_attr_def_id from etgo_attr_def where value like '" + marker + "%')");
    aValue = one("select etgo_attr_record_value_id from etgo_attr_record_value where ad_client_id = '" + CLIENT_A
        + "' and etgo_attr_def_id in (select etgo_attr_def_id from etgo_attr_def where value like '" + marker + "%')");
  }

  @After
  public void cleanUp() {
    try {
      OBDal.getInstance().rollbackAndClose();
      leaveAdminMode();
      asClientA();
      exec("delete from etgo_attr_record_value where etgo_attr_def_id in (select etgo_attr_def_id from etgo_attr_def where value like '"
          + marker + "%')");
      exec("delete from etgo_attr_def_option where etgo_attr_def_id in (select etgo_attr_def_id from etgo_attr_def where value like '"
          + marker + "%')");
      exec("delete from etgo_attr_def where value like '" + marker + "%'");
      exec("delete from m_product where value like '" + marker + "%'");
      exec("delete from m_product_category where value like '" + marker + "%'");
    } finally {
      // Whatever failed above (or in @Before), the next test class must not inherit an admin mode or a dirty session.
      OBDal.getInstance().rollbackAndClose();
      leaveAdminMode();
    }
  }

  @Test
  public void deletingAValueOfAnotherClientIsRefused() {
    ETGOAttrRecordValue v = OBDal.getInstance().get(ETGOAttrRecordValue.class, bValue);
    assertRefused(() -> {
      OBDal.getInstance().remove(v);
      OBDal.getInstance().flush();
    });
  }

  @Test
  public void updatingAValueOfAnotherClientIsRefused() {
    ETGOAttrRecordValue v = OBDal.getInstance().get(ETGOAttrRecordValue.class, bValue);
    assertRefused(() -> {
      v.setActive(false);
      OBDal.getInstance().flush();
    });
  }

  @Test
  public void updatingADefinitionOfAnotherClientIsRefused() {
    ETGOAttrDef d = OBDal.getInstance().get(ETGOAttrDef.class, bDefinition);
    assertRefused(() -> {
      d.setName("renamed");
      OBDal.getInstance().flush();
    });
  }

  @Test
  public void deletingADefinitionOfAnotherClientIsRefused() {
    ETGOAttrDef d = OBDal.getInstance().get(ETGOAttrDef.class, bDefinition);
    assertRefused(() -> {
      OBDal.getInstance().remove(d);
      OBDal.getInstance().flush();
    });
  }

  @Test
  public void updatingAnOptionOfAnotherClientIsRefused() {
    ETGOAttrDefOption o = OBDal.getInstance().get(ETGOAttrDefOption.class, bOption);
    assertRefused(() -> {
      o.setValue("renamed"); // in use: the option handler's keyed refusal would reveal the row
      OBDal.getInstance().flush();
    });
  }

  @Test
  public void deletingAnOptionOfAnotherClientIsRefused() {
    ETGOAttrDefOption o = OBDal.getInstance().get(ETGOAttrDefOption.class, bOption);
    assertRefused(() -> {
      OBDal.getInstance().remove(o);
      OBDal.getInstance().flush();
    });
  }

  @Test
  public void updatingAValueOfOwnClientIsAllowed() {
    ETGOAttrRecordValue v = OBDal.getInstance().get(ETGOAttrRecordValue.class, aValue);
    v.setActive(!v.isActive());
    OBDal.getInstance().flush(); // rolled back in @After
  }

  private static void assertRefused(Runnable action) {
    try {
      action.run();
      fail("a write on another client's record must be refused");
    } catch (RuntimeException e) {
      // Neutral only: another tenant's row answers exactly like a missing one, never with a rule that confirms the id
      // exists (the value handler defers such rows to the guard, so observer order does not matter).
      StringBuilder chain = new StringBuilder();
      boolean keyed = false;
      for (Throwable t = e; t != null; t = t.getCause()) {
        chain.append(t.getMessage()).append(" | ");
        keyed |= t instanceof MessageKeyedException;
      }
      assertTrue(chain.toString(), chain.toString().contains("Record not found") && !keyed);
    }
  }

  private static String one(String sql) {
    return (String) ((NativeQuery<?>) OBDal.getInstance().getSession().createNativeQuery(sql)).uniqueResult();
  }

  private String newCategory(String suffix) {
    ProductCategory category = OBProvider.getInstance().get(ProductCategory.class);
    category.setSearchKey(marker + "_" + suffix);
    category.setName(marker + "_" + suffix);
    category.setPlannedMargin(BigDecimal.ZERO);
    OBDal.getInstance().save(category);
    return category.getId();
  }

  private String newDefinition(String suffix) {
    return newDefinition(suffix, "T");
  }

  private String newDefinition(String suffix, String dataType) {
    ETGOAttrDef definition = OBProvider.getInstance().get(ETGOAttrDef.class);
    definition.setSearchKey(marker + "_" + suffix);
    definition.setName(marker + "_" + suffix);
    definition.setSpec(CustomFieldTargets.spec("product")); // the table (M_Product) is derived from the window
    definition.setDataType(dataType);
    definition.setMandatory(false);
    OBDal.getInstance().save(definition);
    OBDal.getInstance().flush();
    return definition.getId();
  }

  private String newProduct(String suffix, String categoryId, String clientId) {
    Product base = OBDal.getInstance().getSession()
        .createQuery("from Product p where p.client.id = :client and p.searchKey not like :marker", Product.class)
        .setParameter("client", clientId).setParameter("marker", marker + "%").setMaxResults(1).uniqueResult();
    if (base == null) {
      throw new IllegalStateException("No base Product is available for client " + clientId);
    }
    Product product = (Product) DalUtil.copy(base, false);
    product.setSearchKey(marker + "_" + suffix);
    product.setName(marker + "_" + suffix);
    product.setProductCategory(OBDal.getInstance().get(ProductCategory.class, categoryId));
    OBDal.getInstance().save(product);
    // The value handler resolves the record with a query, and the DAL session never auto-flushes (FlushMode.COMMIT).
    OBDal.getInstance().flush();
    return product.getId();
  }

  private void newOption(String definitionId, String key) {
    ETGOAttrDefOption option = OBProvider.getInstance().get(ETGOAttrDefOption.class);
    option.setAttributeDefinition(OBDal.getInstance().get(ETGOAttrDef.class, definitionId));
    option.setValue(key);
    option.setName(key);
    OBDal.getInstance().save(option);
    OBDal.getInstance().flush();
  }

  private void newValue(String productId, String definitionId) {
    ETGOAttrRecordValue value = OBProvider.getInstance().get(ETGOAttrRecordValue.class);
    value.set("recordId", productId);
    value.setAttributeDefinition(OBDal.getInstance().get(ETGOAttrDef.class, definitionId));
    value.setTextValue("fixture");
    OBDal.getInstance().save(value);
    OBDal.getInstance().flush();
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

  private void exec(String sql) {
    OBDal.getInstance().getSession().createNativeQuery(sql).executeUpdate();
    OBDal.getInstance().commitAndClose();
  }
}
