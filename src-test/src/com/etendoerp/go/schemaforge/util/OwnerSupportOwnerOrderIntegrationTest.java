/*
 *************************************************************************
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
 *************************************************************************
 */
package com.etendoerp.go.schemaforge.util;

import static org.junit.Assert.assertEquals;

import java.time.LocalDate;
import java.util.UUID;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.openbravo.dal.service.OBDal;
import org.openbravo.test.base.OBBaseTest;

/**
 * Which user {@link OwnerSupport#findOwnerUserId(String)} picks when a tenant has more than one flagged owner: the
 * ordering is SQL, so only a real database can prove it. Nothing is committed: every change is rolled back.
 *
 * @covers com.etendoerp.go.schemaforge.util.OwnerSupport
 */
public class OwnerSupportOwnerOrderIntegrationTest extends OBBaseTest {

  private static final LocalDate OLDER = LocalDate.of(2001, 1, 1);
  private static final LocalDate NEWER = LocalDate.of(2020, 1, 1);

  private String clientId;

  @Before
  public void leaveOneTenantWithoutOwners() {
    setSystemAdministratorContext();
    clientId = (String) OBDal.getInstance().getSession()
        .createNativeQuery("SELECT ad_client_id FROM ad_client WHERE ad_client_id <> '0'"
            + " ORDER BY ad_client_id LIMIT 1")
        .getSingleResult();
    OBDal.getInstance().getSession()
        .createNativeQuery("UPDATE ad_user SET em_etgo_is_owner = 'N'"
            + " WHERE ad_client_id = :client AND em_etgo_is_owner = 'Y'")
        .setParameter("client", clientId)
        .executeUpdate();
  }

  @After
  public void rollBack() {
    OBDal.getInstance().rollbackAndClose();
  }

  @Test
  public void anActiveOwnerWinsOverAnOlderInactiveOne() {
    String[] ids = sortedIds();
    insertOwner(ids[0], false, OLDER);
    insertOwner(ids[1], true, NEWER);

    assertEquals(ids[1], OwnerSupport.findOwnerUserId(clientId));
  }

  @Test
  public void theOldestOfTwoActiveOwnersWins() {
    String[] ids = sortedIds();
    insertOwner(ids[0], true, NEWER);
    insertOwner(ids[1], true, OLDER);

    assertEquals(ids[1], OwnerSupport.findOwnerUserId(clientId));
  }

  @Test
  public void ownersCreatedAtTheSameTimeAreDecidedByTheLowestId() {
    String[] ids = sortedIds();
    insertOwner(ids[1], true, OLDER);
    insertOwner(ids[0], true, OLDER);

    assertEquals(ids[0], OwnerSupport.findOwnerUserId(clientId));
  }

  private static String[] sortedIds() {
    String first = newId();
    String second = newId();
    return first.compareTo(second) < 0 ? new String[] { first, second } : new String[] { second, first };
  }

  private static String newId() {
    return UUID.randomUUID().toString().replace("-", "").toUpperCase();
  }

  private void insertOwner(String id, boolean active, LocalDate created) {
    OBDal.getInstance().getSession()
        .createNativeQuery("INSERT INTO ad_user (ad_user_id, ad_client_id, ad_org_id, isactive,"
            + " created, createdby, updated, updatedby, name, username, em_etgo_is_owner)"
            + " VALUES (:id, :client, '0', :active, :created, '100', now(), '100', 'Owner Order Test',"
            + " :username, 'Y')")
        .setParameter("id", id)
        .setParameter("client", clientId)
        .setParameter("active", active ? "Y" : "N")
        .setParameter("created", java.sql.Date.valueOf(created))
        .setParameter("username", "owner-order-itest-" + id)
        .executeUpdate();
  }
}
