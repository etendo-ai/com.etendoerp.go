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

package com.etendoerp.go.schemaforge.util;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.access.Role;
import org.openbravo.model.ad.system.Client;
import org.openbravo.test.base.OBBaseTest;

/**
 * Real-database specs for {@link NeoAccessHelper#canReportOnOrg(String)} (ETP-6631).
 *
 * <p>The rule is native SQL over {@code ad_role_orgaccess}, {@code ad_org} and
 * {@code ad_isorgincluded} (which reads the {@code ad_org_tree} closure table), so a mock can only
 * echo what it was told. These cases run it against a real organization tree. Fixtures are written
 * with native SQL in the test transaction and rolled back in {@link #tearDown()}; nothing is
 * committed. They live in the QA Testing client, next to its stock Main organization:
 *
 * <pre>
 *   0
 *   |-- Main (stock) -- Spain, USA (stock)
 *   `-- L
 *       |-- A -- A1
 *       |-- B
 *       `-- C
 * </pre>
 *
 * <p>The current role is a fixture role, so the {@link OBContext} is mocked around each call (role
 * and client ids only) while the {@link OBDal} session stays real.
 *
 * @covers com.etendoerp.go.schemaforge.util.NeoAccessHelper
 */
public class NeoAccessHelperReportOrgIntegrationTest extends OBBaseTest {

  private static final String CLIENT = "4028E6C72959682B01295A070852010D";
  /** An organization of another client (F&B International Group). */
  private static final String FOREIGN_ORG = "19404EAD144C49A0AF37D54377CF452D";
  private static final String STOCK_MAIN = "43D590B4814049C6B85C6545E8264E37";

  private static final String L = "ETP6631ORG0000000000000000000L1";
  private static final String A = "ETP6631ORG0000000000000000000A1";
  private static final String A1 = "ETP6631ORG000000000000000000A11";
  private static final String B = "ETP6631ORG0000000000000000000B1";
  private static final String C = "ETP6631ORG0000000000000000000C1";

  private static final String ROLE_RESTRICTED = "ETP6631ROLE0000000000000000000R1";
  private static final String ROLE_COVERING = "ETP6631ROLE0000000000000000000R2";
  private static final String ROLE_GAP = "ETP6631ROLE0000000000000000000R3";
  private static final String ROLE_ALL_ORGS = "ETP6631ROLE0000000000000000000R4";

  @Before
  public void setUpFixtures() {
    setTestAdminContext();
    insertOrg(L);
    insertOrg(A);
    insertOrg(A1);
    insertOrg(B);
    insertOrg(C);
    link(L, "0");
    link(A, L);
    link(A1, A);
    link(B, L);
    link(C, L);

    insertRole(ROLE_RESTRICTED, A, B);
    insertRole(ROLE_COVERING, STOCK_MAIN, L);
    insertRole(ROLE_GAP, STOCK_MAIN, A, B, C);
    insertRole(ROLE_ALL_ORGS, "0");
  }

  @After
  public void tearDown() {
    OBDal.getInstance().rollbackAndClose();
  }

  // -- restricted role (orgs A and B under L) -----------------------------------------------

  @Test
  public void restrictedRole_ownOrganization_passes() {
    assertTrue(canReport(ROLE_RESTRICTED, A));
    assertTrue(canReport(ROLE_RESTRICTED, B));
  }

  @Test
  public void restrictedRole_descendantOfOwnOrganization_passes() {
    assertTrue(canReport(ROLE_RESTRICTED, A1));
  }

  @Test
  public void restrictedRole_ancestorOfOwnOrganizations_isDenied() {
    assertFalse("the subtree of L holds C, which the role cannot read", canReport(ROLE_RESTRICTED, L));
  }

  @Test
  public void restrictedRole_siblingOrganization_isDenied() {
    assertFalse(canReport(ROLE_RESTRICTED, C));
  }

  @Test
  public void restrictedRole_everyOrganizationMarker_isDenied() {
    assertFalse(canReport(ROLE_RESTRICTED, "0"));
  }

  @Test
  public void restrictedRole_unknownAndForeignOrganizations_areDenied() {
    assertFalse(canReport(ROLE_RESTRICTED, "ETP6631ORG0000000000000000UNKNOWN"));
    assertFalse(canReport(ROLE_RESTRICTED, FOREIGN_ORG));
  }

  // -- "0" for a role without org 0 ---------------------------------------------------------

  @Test
  public void everyOrganizationMarker_passesWhenTheRoleOrgsCoverTheWholeClient() {
    assertTrue(canReport(ROLE_COVERING, "0"));
  }

  @Test
  public void everyOrganizationMarker_isDeniedWhenOneClientOrgIsOutsideTheRoleTrees() {
    // Same as the covering role, but L itself is not granted: only A, B and C are.
    assertFalse(canReport(ROLE_GAP, "0"));
  }

  // -- role with org 0 ----------------------------------------------------------------------

  @Test
  public void roleWithOrgZero_everyOrganizationMarker_passes() {
    assertTrue(canReport(ROLE_ALL_ORGS, "0"));
  }

  @Test
  public void roleWithOrgZero_existingClientOrganization_passes() {
    assertTrue(canReport(ROLE_ALL_ORGS, L));
    assertTrue(canReport(ROLE_ALL_ORGS, STOCK_MAIN));
  }

  @Test
  public void roleWithOrgZero_unknownOrForeignOrganization_isDenied() {
    assertFalse(canReport(ROLE_ALL_ORGS, "ETP6631ORG0000000000000000UNKNOWN"));
    assertFalse(canReport(ROLE_ALL_ORGS, FOREIGN_ORG));
  }

  // -- fail closed ---------------------------------------------------------------------------

  @Test
  public void nullOrEmptyOrganization_isDenied() {
    assertFalse(canReport(ROLE_ALL_ORGS, null));
    assertFalse(canReport(ROLE_ALL_ORGS, ""));
  }

  @Test
  public void missingContextRoleOrClient_isDenied() {
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class)) {
      ctx.when(OBContext::getOBContext).thenReturn(null);
      assertFalse(NeoAccessHelper.canReportOnOrg(A));
    }
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class)) {
      Client client = client();
      OBContext noRole = mock(OBContext.class);
      when(noRole.getCurrentClient()).thenReturn(client);
      ctx.when(OBContext::getOBContext).thenReturn(noRole);
      assertFalse(NeoAccessHelper.canReportOnOrg(A));
    }
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class)) {
      OBContext noClient = mock(OBContext.class);
      Role role = mock(Role.class);
      when(role.getId()).thenReturn(ROLE_ALL_ORGS);
      when(noClient.getRole()).thenReturn(role);
      ctx.when(OBContext::getOBContext).thenReturn(noClient);
      assertFalse(NeoAccessHelper.canReportOnOrg(A));
    }
  }

  // -- helpers -------------------------------------------------------------------------------

  private static Client client() {
    Client client = mock(Client.class);
    when(client.getId()).thenReturn(CLIENT);
    return client;
  }

  /** Runs the rule as {@code roleId} of the QA client, with the DAL session left real. */
  private static boolean canReport(String roleId, String orgId) {
    Role role = mock(Role.class);
    when(role.getId()).thenReturn(roleId);
    Client client = client();
    OBContext context = mock(OBContext.class);
    when(context.getRole()).thenReturn(role);
    when(context.getCurrentClient()).thenReturn(client);
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class)) {
      ctx.when(OBContext::getOBContext).thenReturn(context);
      return NeoAccessHelper.canReportOnOrg(orgId);
    }
  }

  private static void exec(String sql) {
    OBDal.getInstance().getSession().createNativeQuery(sql).executeUpdate();
  }

  private static void insertOrg(String id) {
    exec("INSERT INTO ad_org (ad_org_id, ad_client_id, createdby, updatedby, value, name,"
        + " ad_orgtype_id) VALUES ('" + id + "', '" + CLIENT + "', '0', '0', '" + id + "', '"
        + id + "', '2')");
  }

  /** Records {@code org} as a descendant of {@code ancestor}; its own row is added with it. */
  private static void link(String org, String ancestor) {
    exec("INSERT INTO ad_org_tree (ad_org_tree_id, ad_client_id, createdby, updatedby, ad_org_id,"
        + " ad_parent_org_id, levelno) SELECT get_uuid(), '" + CLIENT + "', '0', '0', '" + org
        + "', '" + ancestor + "', 2 WHERE NOT EXISTS (SELECT 1 FROM ad_org_tree WHERE ad_org_id = '"
        + org + "' AND ad_parent_org_id = '" + ancestor + "' AND ad_client_id = '" + CLIENT
        + "')");
    // Descendants of the fixture orgs also belong to every ancestor of the org they hang under.
    exec("INSERT INTO ad_org_tree (ad_org_tree_id, ad_client_id, createdby, updatedby, ad_org_id,"
        + " ad_parent_org_id, levelno) SELECT get_uuid(), '" + CLIENT + "', '0', '0', '" + org
        + "', t.ad_parent_org_id, 3 FROM ad_org_tree t WHERE t.ad_org_id = '" + ancestor
        + "' AND t.ad_client_id = '" + CLIENT + "' AND t.ad_parent_org_id <> '" + ancestor
        + "' AND NOT EXISTS (SELECT 1 FROM ad_org_tree x WHERE x.ad_org_id = '" + org
        + "' AND x.ad_parent_org_id = t.ad_parent_org_id AND x.ad_client_id = '" + CLIENT + "')");
    exec("INSERT INTO ad_org_tree (ad_org_tree_id, ad_client_id, createdby, updatedby, ad_org_id,"
        + " ad_parent_org_id, levelno) SELECT get_uuid(), '" + CLIENT + "', '0', '0', '" + org
        + "', '" + org + "', 1 WHERE NOT EXISTS (SELECT 1 FROM ad_org_tree WHERE ad_org_id = '"
        + org + "' AND ad_parent_org_id = '" + org + "' AND ad_client_id = '" + CLIENT + "')");
  }

  private static void insertRole(String roleId, String... orgIds) {
    exec("INSERT INTO ad_role (ad_role_id, ad_client_id, ad_org_id, createdby, updatedby, name,"
        + " is_client_admin, ismanual) VALUES ('" + roleId + "', '" + CLIENT + "', '0', '0', '0',"
        + " 'etp6631-it-" + roleId + "', 'N', 'Y')");
    for (String orgId : orgIds) {
      exec("INSERT INTO ad_role_orgaccess (ad_role_orgaccess_id, ad_role_id, ad_org_id,"
          + " ad_client_id, createdby, updatedby, is_org_admin) VALUES (get_uuid(), '" + roleId
          + "', '" + orgId + "', '" + CLIENT + "', '0', '0', 'N')");
    }
  }
}
