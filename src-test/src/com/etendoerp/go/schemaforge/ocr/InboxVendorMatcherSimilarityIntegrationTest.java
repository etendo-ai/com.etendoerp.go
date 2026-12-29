/*
 *************************************************************************
 * The contents of this file are subject to the Etendo License
 * (the "License"), you may not use this file except in compliance
 * with the License.
 * You may obtain a copy of the License at
 * https://github.com/etendosoftware/etendo_core/blob/main/legal/Etendo_license.txt
 * Software distributed under the License is distributed on an
 * "AS IS" basis, WITHOUT WARRANTY OF ANY KIND, either express or
 * implied. See the License for the specific language governing rights
 * and limitations under the License.
 * All portions are Copyright (C) 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 *************************************************************************
 */

package com.etendoerp.go.schemaforge.ocr;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.hibernate.query.NativeQuery;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.openbravo.base.weld.test.WeldBaseTest;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.test.base.TestConstants;

import com.etendoerp.go.schemaforge.PurchaseInvoiceOcrLookups;

/**
 * The invoice inbox vendor matcher over the real similarity SQL (ETP-6361): a vendor whose whole name
 * is similar is linked, unless the document and the stored vendor print DIFFERENT tax ids, in which
 * case the candidate is dropped and the vendor is proposed as new. The unit tests fake the lookups;
 * this one proves the tax-id conflict rule against the scores PostgreSQL really answers.
 *
 * <p>Nothing is committed: the vendors are inserted natively in the test transaction and rolled back.
 * Names start with the made-up word {@code qzxjvk}; {@code abcdefghi} against {@code abcdefghijz}
 * scores 80.00, inside the link band.</p>
 *
 * @covers com.etendoerp.go.schemaforge.ocr.InboxVendorMatcher
 * @covers com.etendoerp.go.schemaforge.PurchaseInvoiceOcrVendorSimilarity
 */
public class InboxVendorMatcherSimilarityIntegrationTest extends WeldBaseTest {

  private static final String CLIENT_ID = TestConstants.Clients.FB_GRP;
  private static final String ORG_ID = TestConstants.Orgs.ESP;
  private static final String PRINTED = "qzxjvk abcdefghi";
  private static final String STORED = "qzxjvk abcdefghijz";

  private final InboxVendorMatcher matcher = new InboxVendorMatcher(new PurchaseInvoiceOcrLookups());

  @Before
  public void prepareContext() {
    OBContext.clearAdminModeStack();
    OBContext.setOBContext(TestConstants.Users.ADMIN, TestConstants.Roles.FB_GRP_ADMIN, CLIENT_ID,
        ORG_ID);
  }

  @After
  public void cleanUp() {
    OBDal.getInstance().rollbackAndClose();
    OBContext.setOBContext((OBContext) null);
  }

  @Test
  public void aSimilarVendorWithNoStoredTaxIdIsLinkedWithItsScore() throws Exception {
    String id = vendor(STORED, null);

    JSONObject match = matcher.match(PRINTED, "");

    assertEquals("linked", match.getString("state"));
    assertEquals("similarity", match.getString("matchedBy"));
    assertEquals(id, match.getString("id"));
    assertEquals(80.0, match.getDouble("similarity"), 0.001);
  }

  @Test
  public void aSimilarVendorWithTheSameTaxIdIsLinked() throws Exception {
    String id = vendor(STORED, "Q1234567J");

    JSONObject match = matcher.match(PRINTED, "ES-Q1234567J");

    assertEquals("linked", match.getString("state"));
    assertEquals(id, match.getString("id"));
  }

  @Test
  public void aSimilarVendorWithAnotherTaxIdIsExcludedAndTheVendorIsNew() throws Exception {
    vendor(STORED, "Q7654321J");

    JSONObject match = matcher.match(PRINTED, "Q1234567J");

    assertEquals("new", match.getString("state"));
    assertEquals(0, match.getJSONArray("candidates").length());
  }

  @Test
  public void onlyTheNonConflictingCandidateSurvivesAmongSimilarVendors() throws Exception {
    vendor(STORED, "Q7654321J");
    String compatible = vendor("qzxjvk abcdefghijzz", null);

    JSONObject match = matcher.match(PRINTED, "Q1234567J");

    assertEquals("linked", match.getString("state"));
    assertEquals(compatible, match.getString("id"));
    JSONArray candidates = match.getJSONArray("candidates");
    assertEquals(1, candidates.length());
    assertEquals(compatible, candidates.getJSONObject(0).getString("id"));
  }

  private String vendor(String name, String taxId) {
    OBContext.setAdminMode(false);
    try {
      String id = (String) OBDal.getInstance().getSession().createNativeQuery("SELECT get_uuid()")
          .uniqueResult();
      Object group = OBDal.getInstance().getSession().createNativeQuery(
          "SELECT c_bp_group_id FROM c_bp_group WHERE ad_client_id = :c AND isactive = 'Y' "
              + "ORDER BY isdefault DESC, c_bp_group_id LIMIT 1")
          .setParameter("c", CLIENT_ID).uniqueResult();
      assertNotNull("the client must own a business partner category", group);
      NativeQuery<?> insert = OBDal.getInstance().getSession().createNativeQuery(
          "INSERT INTO c_bpartner (c_bpartner_id, ad_client_id, ad_org_id, isactive, createdby, "
              + "updatedby, value, name, taxid, isvendor, iscustomer, c_bp_group_id) "
              + "VALUES (:id, :client, :org, 'Y', :user, :user, :value, :name, :tax, 'Y', 'N', :cat)");
      insert.setParameter("id", id);
      insert.setParameter("client", CLIENT_ID);
      insert.setParameter("org", ORG_ID);
      insert.setParameter("user", TestConstants.Users.ADMIN);
      insert.setParameter("value", "emsim-" + id);
      insert.setParameter("name", name);
      insert.setParameter("tax", taxId);
      insert.setParameter("cat", group);
      insert.executeUpdate();
      return id;
    } finally {
      OBContext.restorePreviousMode();
    }
  }
}
