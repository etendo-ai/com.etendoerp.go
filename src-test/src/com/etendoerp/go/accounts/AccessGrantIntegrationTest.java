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

package com.etendoerp.go.accounts;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.openbravo.base.provider.OBProvider;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.common.enterprise.Organization;
import org.openbravo.test.base.OBBaseTest;

import com.etendoerp.go.schemaforge.data.Account;

/**
 * Extended access on a real database: what the signup API grants, lists and revokes
 * ({@link AccessGrantAdmin}), and the life of a pass through a purchase ({@link AccessPasses}):
 * pending, reserved by a checkout request, bound to the environment it created.
 *
 * <p>The fixture is an internal, verified account owning an existing tenant of the sample data,
 * marked productive by an {@code ETGO_EnvironmentType} preference; everything is committed (the
 * services commit on their own) and deleted afterwards.
 *
 * @covers com.etendoerp.go.accounts.AccessGrantAdmin
 * @covers com.etendoerp.go.accounts.AccessPasses
 * @covers com.etendoerp.go.accounts.AccessGrantService
 * @covers com.etendoerp.go.accounts.AccessGrantHandler
 */
public class AccessGrantIntegrationTest extends OBBaseTest {

  private static final LocalDate TODAY = LocalDate.now(ZoneOffset.UTC);

  private final AccessGrantAdmin admin = new AccessGrantAdmin();
  private final AccessPasses passes = new AccessPasses();
  private final String suffix = UUID.randomUUID().toString().substring(0, 8);
  private final String email = "grant-itest-" + suffix + "@etendo.ai";
  private String clientId;
  private String accountId;
  private String ownerUserId;
  private String preferenceId;
  private String checkoutRequestPk;

  @Before
  public void createFixtures() {
    setSystemAdministratorContext();
    // A tenant nobody owns and with no lifecycle of its own (a sample-data one), so the fixture
    // alone decides that it is owned by the account and productive.
    clientId = (String) OBDal.getInstance().getSession()
        .createNativeQuery("SELECT c.ad_client_id FROM ad_client c WHERE c.ad_client_id <> '0'"
            + " AND c.isactive = 'Y' AND NOT EXISTS (SELECT 1 FROM ad_user u"
            + " WHERE u.ad_client_id = c.ad_client_id AND u.em_etgo_is_owner = 'Y')"
            + " AND NOT EXISTS (SELECT 1 FROM ad_preference p WHERE p.ad_client_id = c.ad_client_id"
            + " AND p.attribute LIKE 'ETGO_%')"
            + " AND NOT EXISTS (SELECT 1 FROM etgo_subscription s"
            + " WHERE s.environment_client_id = c.ad_client_id)"
            + " ORDER BY c.ad_client_id LIMIT 1")
        .getSingleResult();
    accountId = newAccount(email);
    ownerUserId = newId();
    OBDal.getInstance().getSession()
        .createNativeQuery("INSERT INTO ad_user (ad_user_id, ad_client_id, ad_org_id, isactive,"
            + " created, createdby, updated, updatedby, name, username, em_etgo_is_owner)"
            + " VALUES (:id, :client, '0', 'Y', now(), '100', now(), '100', 'Grant Test',"
            + " :username, 'Y')")
        .setParameter("id", ownerUserId)
        .setParameter("client", clientId)
        .setParameter("username", email)
        .executeUpdate();
    preferenceId = newId();
    OBDal.getInstance().getSession()
        .createNativeQuery("INSERT INTO ad_preference (ad_preference_id, ad_client_id, ad_org_id,"
            + " isactive, created, createdby, updated, updatedby, attribute, value, ispropertylist,"
            + " selected) VALUES (:id, :client, '0', 'Y', now(), '100', now(), '100',"
            + " 'ETGO_EnvironmentType', 'PRODUCTIVE', 'N', 'N')")
        .setParameter("id", preferenceId)
        .setParameter("client", clientId)
        .executeUpdate();
    OBDal.getInstance().commitAndClose();
  }

  @After
  public void deleteFixtures() {
    setSystemAdministratorContext();
    for (String sql : new String[] {
        "DELETE FROM etgo_env_access_grant WHERE etgo_account_id = :account",
        "DELETE FROM etgo_checkout_request WHERE etgo_account_id = :account",
        "DELETE FROM etgo_account WHERE etgo_account_id = :account" }) {
      OBDal.getInstance().getSession().createNativeQuery(sql).setParameter("account", accountId)
          .executeUpdate();
    }
    OBDal.getInstance().getSession()
        .createNativeQuery("DELETE FROM ad_user WHERE ad_user_id = :id")
        .setParameter("id", ownerUserId).executeUpdate();
    OBDal.getInstance().getSession()
        .createNativeQuery("DELETE FROM ad_preference WHERE ad_preference_id = :id")
        .setParameter("id", preferenceId).executeUpdate();
    OBDal.getInstance().getSession()
        .createNativeQuery("DELETE FROM etgo_account WHERE lower(email) LIKE :pattern")
        .setParameter("pattern", "%-itest-" + suffix + "@%").executeUpdate();
    OBDal.getInstance().commitAndClose();
  }

  @Test
  public void aGrantIsListedExtendedInPlaceAndRevoked() {
    AccessGrantAdmin.Result granted = admin.putGrant(accountId, clientId, TODAY.plusDays(10));
    assertEquals(AccessGrantAdmin.Outcome.OK, granted.outcome());

    AccessGrantAdmin.EnvironmentView environment = onlyEnvironment();
    assertEquals("productive", environment.type());
    assertNull(environment.demoExpiresAt());
    assertEquals(TODAY.plusDays(10), environment.accessGrant().grantedUntil());

    AccessGrantAdmin.Result extended = admin.putGrant(accountId, clientId, TODAY.plusDays(40));
    assertEquals(granted.grant().id(), extended.grant().id());
    assertEquals(TODAY.plusDays(40), onlyEnvironment().accessGrant().grantedUntil());

    assertTrue(admin.revokeGrant(accountId, clientId).changed());
    assertFalse(admin.revokeGrant(accountId, clientId).changed());
    assertNull(onlyEnvironment().accessGrant());
  }

  @Test
  public void aGrantWithoutADateLastsThirtyDays() {
    AccessGrantAdmin.Result granted = admin.putGrant(accountId, clientId, null);

    assertEquals(TODAY.plusDays(AccessGrantAdmin.DEFAULT_DAYS), granted.grant().grantedUntil());
  }

  @Test
  public void aCustomerAccountIsRefusedEvenForAnEnvironmentItOwns() {
    String customer = newAccount("grant-itest-" + suffix + "@customer.example");

    AccessGrantAdmin.Result refused = admin.putGrant(customer, clientId, TODAY.plusDays(10));

    assertEquals(AccessGrantAdmin.Outcome.REFUSED, refused.outcome());
    assertEquals(AccessGrantService.MSG_DOMAIN_NOT_ALLOWED, refused.refusal());
  }

  @Test
  public void anEnvironmentTheAccountDoesNotOwnIsRefused() {
    AccessGrantAdmin.Result refused = admin.putGrant(accountId, "0", TODAY.plusDays(10));

    assertEquals(AccessGrantService.MSG_NOT_OWNED_PRODUCTIVE, refused.refusal());
  }

  @Test
  public void anUnknownAccountIsNotFound() {
    assertEquals(AccessGrantAdmin.Outcome.ACCOUNT_NOT_FOUND,
        admin.putPass(newId(), null).outcome());
    assertNull(admin.environments(newId()));
    assertNull(admin.findAccountId("nobody-" + suffix + "@etendo.ai"));
    assertNull(admin.findAccountId(" "));
    assertEquals(accountId, admin.findAccountId(email.toUpperCase()));
    assertEquals(AccessGrantAdmin.Outcome.ACCOUNT_NOT_FOUND,
        admin.revokePass(newId()).outcome());
  }

  @Test
  public void aPendingPassIsRevokedOnce() {
    admin.putPass(accountId, TODAY.plusDays(5));

    assertTrue(admin.revokePass(accountId).changed());
    assertFalse(admin.revokePass(accountId).changed());
    assertNull(admin.pendingPass(accountId));
    // No environment named: nothing to revoke.
    assertFalse(admin.revokeGrant(accountId, null).changed());
  }

  @Test
  public void aPassIsReservedByAPurchaseAndBoundToTheEnvironmentItCreates() {
    AccessGrantAdmin.Result pass = admin.putPass(accountId, TODAY.plusDays(20));
    // Granting the pass again moves its date: still one pass.
    assertEquals(pass.grant().id(),
        admin.putPass(accountId, TODAY.plusDays(25)).grant().id());
    String passId = passes.usablePassId(account());
    assertEquals(pass.grant().id(), passId);

    String requestId = UUID.randomUUID().toString();
    checkoutRequestPk = newCheckoutRequest(requestId);
    assertFalse(passes.isPassPurchase(requestId));
    assertTrue(passes.reserve(passId, checkoutRequestPk));
    // A reserved pass cannot be taken twice, and is no longer pending.
    assertFalse(passes.reserve(passId, checkoutRequestPk));
    assertNull(passes.usablePassId(account()));
    assertNull(admin.pendingPass(accountId));
    assertTrue(passes.isPassPurchase(requestId));
    assertTrue(passes.passRequestIds(accountId).contains(checkoutRequestPk));

    setSystemAdministratorContext();
    assertTrue(passes.bindToEnvironment(requestId, clientId));
    OBDal.getInstance().commitAndClose();
    AccessGrantAdmin.GrantView bound = onlyEnvironment().accessGrant();
    assertNotNull(bound);
    assertEquals(TODAY.plusDays(25), bound.grantedUntil());
  }

  @Test
  public void anExpiredPassIsNotUsable() {
    admin.putPass(accountId, TODAY);
    setSystemAdministratorContext();
    OBDal.getInstance().getSession()
        .createNativeQuery("UPDATE etgo_env_access_grant SET granted_until = :day"
            + " WHERE etgo_account_id = :account")
        .setParameter("day", java.sql.Timestamp.valueOf(TODAY.minusDays(1).atStartOfDay()))
        .setParameter("account", accountId).executeUpdate();
    OBDal.getInstance().commitAndClose();

    assertNull(passes.usablePassId(account()));
  }

  private AccessGrantAdmin.EnvironmentView onlyEnvironment() {
    List<AccessGrantAdmin.EnvironmentView> environments = admin.environments(accountId);
    AccessGrantAdmin.EnvironmentView found = environments.stream()
        .filter(environment -> clientId.equals(environment.clientId())).findFirst().orElse(null);
    assertNotNull(found);
    return found;
  }

  private Account account() {
    setSystemAdministratorContext();
    return OBDal.getInstance().get(Account.class, accountId);
  }

  private String newAccount(String address) {
    setSystemAdministratorContext();
    Account account = OBProvider.getInstance().get(Account.class);
    account.setClient(OBDal.getInstance().getProxy(Client.class, "0"));
    account.setOrganization(OBDal.getInstance().getProxy(Organization.class, "0"));
    account.setEmail(address);
    account.setName("Grant Test");
    account.setStatus("active");
    account.setSignupSendEmails(false);
    account.setSupportAccount(false);
    account.setMarketingConsent(false);
    account.setEmailVerified(new Date());
    OBDal.getInstance().save(account);
    OBDal.getInstance().flush();
    String id = account.getId();
    OBDal.getInstance().commitAndClose();
    return id;
  }

  private String newCheckoutRequest(String requestId) {
    setSystemAdministratorContext();
    String pk = newId();
    OBDal.getInstance().getSession()
        .createNativeQuery("INSERT INTO etgo_checkout_request (etgo_checkout_request_id,"
            + " ad_client_id, ad_org_id, isactive, created, createdby, updated, updatedby,"
            + " request_id, etgo_account_id, account_email, client_name, checkout_status,"
            + " provisioning_attempts, creating_at, demo_selection_recorded, transfer_products,"
            + " transfer_contacts) VALUES (:pk, '0', '0', 'Y', now(), '100', now(), '100',"
            + " :request, :account, :email, 'Grant Test', 'PAID', 0, now(), 'N', 'N', 'N')")
        .setParameter("pk", pk)
        .setParameter("request", requestId)
        .setParameter("account", accountId)
        .setParameter("email", email)
        .executeUpdate();
    OBDal.getInstance().commitAndClose();
    return pk;
  }

  private static String newId() {
    return UUID.randomUUID().toString().replace("-", "").toUpperCase();
  }
}
