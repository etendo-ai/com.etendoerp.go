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

package com.etendoerp.go.rest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.util.Date;
import java.util.List;
import java.util.Optional;

import org.codehaus.jettison.json.JSONObject;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.mockito.MockedStatic;
import org.openbravo.base.provider.OBProvider;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.dal.service.OBQuery;
import org.openbravo.model.ad.access.User;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.common.enterprise.Organization;

import com.etendoerp.go.schemaforge.data.Account;
import com.etendoerp.go.schemaforge.data.Invitation;
import com.etendoerp.go.schemaforge.util.OwnerSupport;
import com.etendoerp.go.supportaccess.SupportAccessGuard;
import com.etendoerp.go.usage.quota.QuotaEvaluation;
import com.etendoerp.go.usage.quota.SeatQuotaGuard;

/**
 * Unit tests for {@link CompanyInvitationService}.
 *
 * @covers com.etendoerp.go.rest.CompanyInvitationService
 * @covers com.etendoerp.go.rest.CompanyInvitationAnswers
 * @covers com.etendoerp.go.rest.CompanyInvitationRevocation
 * @covers com.etendoerp.go.rest.CompanyInvitationResendGate
 * @covers com.etendoerp.go.rest.CompanyInvitationStatus
 */
class CompanyInvitationServiceTest {

  @Test
  @DisplayName("token hashing produces reproducible sha256 base64 string")
  void testHashToken() {
    String token = "test-token-12345";
    String hash1 = CompanyInvitationService.hashToken(token);
    String hash2 = CompanyInvitationService.hashToken(token);
    assertNotNull(hash1);
    assertEquals(hash1, hash2);
  }

  @Test
  @DisplayName("maskEmail masks local part correctly")
  void testMaskEmail() {
    assertEquals("j***e@example.com", CompanyInvitationService.maskEmail("jane@example.com"));
    assertEquals("a***b@test.com", CompanyInvitationService.maskEmail("ab@test.com"));
    assertEquals("a***@test.com", CompanyInvitationService.maskEmail("a@test.com"));
    assertEquals("invalid", CompanyInvitationService.maskEmail("invalid"));
  }

  @Test
  @DisplayName("createInvitation rejects missing or invalid email")
  void testCreateInvitationValidation() throws Exception {
    CompanyInvitationService service = new CompanyInvitationService();
    Account account = mock(Account.class);
    JSONObject response1 = service.createInvitation(account, "", "https://app.test", "en_US");
    assertTrue(response1.optBoolean("error"));
    assertEquals("MISSING_EMAIL", response1.optString("code"));

    JSONObject response2 = service.createInvitation(account, "not-an-email", "https://app.test", "en_US");
    assertTrue(response2.optBoolean("error"));
    assertEquals("INVALID_EMAIL_FORMAT", response2.optString("code"));
  }

  @Test
  @DisplayName("createInvitation rejects missing auth token")
  void testCreateInvitationUnauthenticated() throws Exception {
    CompanyInvitationService service = new CompanyInvitationService();
    JSONObject response = service.createInvitation(null, "user@example.com", "https://app.test", "en_US");
    assertTrue(response.optBoolean("error"));
    assertEquals("UNAUTHORIZED", response.optString("code"));
  }

  /**
   * Companion to the {@link CompanyInvitationDalHelper#findInviterHomeUser} unit coverage
   * (ETP-4999 fix, Mystery #1): proves the caller side of the contract — when the platform
   * account has no home {@code AD_User} at all (the DAL helper's {@code null} branch, e.g. its
   * very first-ever {@code AD_User} was created by someone else inviting it before the account
   * ever onboarded its own company), {@link CompanyInvitationService#resolveInviter} must resolve
   * to a clean 403 rather than propagate a {@code NullPointerException} out of {@code
   * createInvitationForInviter}'s {@code inviter == null} guard.
   */
  @Test
  @DisplayName("createInvitation resolves a clean 403 FORBIDDEN, not an NPE, when the account has "
      + "no home AD_User (findInviterHomeUser returns null — ETP-4999)")
  void testCreateInvitationHandlesUnresolvedInviterGracefully() throws Exception {
    Account account = mock(Account.class);
    when(account.getEmail()).thenReturn("ghost@example.com");

    try (MockedStatic<CompanyInvitationDalHelper> dalHelperMock =
        mockStatic(CompanyInvitationDalHelper.class)) {
      dalHelperMock.when(() -> CompanyInvitationDalHelper.findInviterHomeUser("ghost@example.com"))
          .thenReturn(null);

      CompanyInvitationService service = new CompanyInvitationService();
      JSONObject response = service.createInvitation(account, "invitee@example.com",
          "https://app.test", "en_US");

      assertTrue(response.optBoolean("error"));
      assertEquals("FORBIDDEN", response.optString("code"));
    }
  }

  @Test
  @DisplayName("account invitation list requires authentication")
  void testListInvitationsRequiresAuthentication() throws Exception {
    CompanyInvitationService service = new CompanyInvitationService();
    JSONObject response = service.listInvitationsForAccount(null);

    assertTrue(response.optBoolean("error"));
    assertEquals("AUTHENTICATION_REQUIRED", response.optString("code"));
  }

  @Test
  void testListInvitationsRejectsAccountWithoutEmail() throws Exception {
    Account account = mock(Account.class);
    when(account.getEmail()).thenReturn(" ");

    JSONObject response = new CompanyInvitationService().listInvitationsForAccount(account);

    assertTrue(response.optBoolean("error"));
    assertEquals("AUTHENTICATION_REQUIRED", response.optString("code"));
  }

  @Test
  @DisplayName("account invitation list is email-scoped and includes invitations from multiple clients")
  void testListInvitationsForAccountIsEmailScopedAcrossClients() throws Exception {
    Account account = mock(Account.class);
    when(account.getEmail()).thenReturn("Member@Example.com");

    Client firstClient = mock(Client.class);
    when(firstClient.getName()).thenReturn("First Company");
    Client secondClient = mock(Client.class);
    when(secondClient.getName()).thenReturn("Second Company");

    Invitation firstInvitation = mock(Invitation.class);
    when(firstInvitation.getId()).thenReturn("invitation-1");
    when(firstInvitation.getEmail()).thenReturn("member@example.com");
    when(firstInvitation.getStatus()).thenReturn("SENT");
    when(firstInvitation.getClient()).thenReturn(firstClient);

    Invitation secondInvitation = mock(Invitation.class);
    when(secondInvitation.getId()).thenReturn("invitation-2");
    when(secondInvitation.getEmail()).thenReturn("member@example.com");
    when(secondInvitation.getStatus()).thenReturn("PENDING");
    when(secondInvitation.getClient()).thenReturn(secondClient);

    OBDal dal = mock(OBDal.class);
    OBQuery<Invitation> query = mock(OBQuery.class);
    when(dal.createQuery(eq(Invitation.class), anyString())).thenReturn(query);
    when(query.list()).thenReturn(List.of(firstInvitation, secondInvitation));

    try (MockedStatic<OBDal> obDal = org.mockito.Mockito.mockStatic(OBDal.class)) {
      obDal.when(OBDal::getInstance).thenReturn(dal);

      JSONObject response = new CompanyInvitationService().listInvitationsForAccount(account);

      assertFalse(response.optBoolean("error"));
      assertEquals(2, response.getJSONArray("invitations").length());
      assertEquals("First Company",
          response.getJSONArray("invitations").getJSONObject(0).getString("clientName"));
      assertEquals("Second Company",
          response.getJSONArray("invitations").getJSONObject(1).getString("clientName"));
      verify(dal).createQuery(eq(Invitation.class),
          org.mockito.ArgumentMatchers.contains("lower(i.email) = :email"));
      verify(query).setNamedParameter("email", "member@example.com");
      verify(query).setFilterOnReadableClients(false);
      verify(query).setFilterOnReadableOrganization(false);
    }
  }

  @Test
  @DisplayName("account invitation list carries the company id, the send date and the inviter "
      + "(ETP-5734)")
  void testListInvitationsForAccountCarriesInvitationOrigin() throws Exception {
    Account account = mock(Account.class);
    when(account.getEmail()).thenReturn("member@example.com");

    Client client = mock(Client.class);
    when(client.getId()).thenReturn("client-1");
    when(client.getName()).thenReturn("Ferreteria Sol");
    User inviter = mock(User.class);
    when(inviter.getName()).thenReturn("Marta Sol");
    when(inviter.getEmail()).thenReturn("marta@ferreteriasol.es");

    Invitation withOrigin = mock(Invitation.class);
    when(withOrigin.getId()).thenReturn("invitation-1");
    when(withOrigin.getStatus()).thenReturn("SENT");
    when(withOrigin.getClient()).thenReturn(client);
    when(withOrigin.getCreationDate()).thenReturn(new Date(0L));
    when(withOrigin.getCreatedBy()).thenReturn(inviter);

    // A record with no creator or creation date must still be listed, just without those keys.
    Invitation withoutOrigin = mock(Invitation.class);
    when(withoutOrigin.getId()).thenReturn("invitation-2");
    when(withoutOrigin.getStatus()).thenReturn("PENDING");

    OBDal dal = mock(OBDal.class);
    OBQuery<Invitation> query = mock(OBQuery.class);
    when(dal.createQuery(eq(Invitation.class), anyString())).thenReturn(query);
    when(query.list()).thenReturn(List.of(withOrigin, withoutOrigin));

    try (MockedStatic<OBDal> obDal = org.mockito.Mockito.mockStatic(OBDal.class)) {
      obDal.when(OBDal::getInstance).thenReturn(dal);

      JSONObject response = new CompanyInvitationService().listInvitationsForAccount(account);

      JSONObject first = response.getJSONArray("invitations").getJSONObject(0);
      assertEquals("client-1", first.getString("clientId"));
      assertEquals("1970-01-01T00:00:00Z", first.getString("invitedAt"));
      assertEquals("Marta Sol", first.getString("inviterName"));
      assertEquals("marta@ferreteriasol.es", first.getString("inviterEmail"));

      JSONObject second = response.getJSONArray("invitations").getJSONObject(1);
      assertEquals("invitation-2", second.getString("id"));
      assertFalse(second.has("clientId"));
      assertFalse(second.has("invitedAt"));
      assertFalse(second.has("inviterName"));
    }
  }

  @Test
  @DisplayName("resolveInvitation rejects blank token")
  void testResolveInvitationBlank() throws Exception {
    CompanyInvitationService service = new CompanyInvitationService();
    JSONObject response = service.resolveInvitation("   ");
    assertTrue(response.optBoolean("error"));
    assertEquals("MISSING_TOKEN", response.optString("code"));
  }

  @Test
  @DisplayName("acceptExistingAccount rejects blank token")
  void testAcceptBlankToken() throws Exception {
    CompanyInvitationService service = new CompanyInvitationService();
    JSONObject response = service.acceptExistingAccount("", null);
    assertTrue(response.optBoolean("error"));
    assertEquals("MISSING_TOKEN", response.optString("code"));
  }

  @Test
  @DisplayName("existing-account acceptance requires an authenticated session")
  void testAcceptRequiresAuthenticatedAccount() throws Exception {
    // ETP-4576 — the caller's account arrives already resolved by the servlet
    // (`runWithAuthenticatedAccount`, which accepts a session cookie or a bearer
    // header), so "not signed in" is now a null Account rather than a blank
    // bearer string.
    CompanyInvitationService service = new CompanyInvitationService();
    JSONObject response = service.acceptExistingAccount("invitation-token", null);
    assertTrue(response.optBoolean("error"));
    assertEquals("AUTHENTICATION_REQUIRED", response.optString("code"));
  }

  @Test
  @DisplayName("registerAndAccept rejects weak password and missing name")
  void testRegisterAndAcceptValidation() throws Exception {
    CompanyInvitationService service = new CompanyInvitationService();
    JSONObject response1 = service.registerAndAccept("token", "", "StrongPass1!", null);
    assertTrue(response1.optBoolean("error"));
    assertEquals("MISSING_NAME", response1.optString("code"));

    JSONObject response2 = service.registerAndAccept("token", "Name", "weak", null);
    assertTrue(response2.optBoolean("error"));
    assertEquals("WEAK_PASSWORD", response2.optString("code"));
  }

  // ─── registerAndAcceptInAdminMode (ETP-4830 lazy-init reordering fix) ────────

  /**
   * Regression test for the reported {@code LazyInitializationException}: before the fix,
   * {@code registerAndAcceptInAdminMode} created/updated the {@code etgo_account} FIRST and only
   * checked {@code invitation.getUser()} afterward. For a brand-new account, that account
   * creation calls {@link EtendoGoJwtDalHelper#createAccount} which commits and CLOSES the
   * Hibernate session, so the later {@code invitation.getUser()} touched an orphaned lazy proxy.
   * The fix moves the user/role validation before any account mutation, so an invalid invitation
   * user must now be rejected WITHOUT ever calling {@code findActiveAccountByEmail} or
   * {@code createAccount}.
   */
  @Test
  @DisplayName("registerAndAccept rejects an inactive invitation user before touching the account "
      + "(ETP-4830: validation must run before the session-closing createAccount call)")
  void testRegisterAndAcceptRejectsInvalidUserBeforeCreatingAccount() throws Exception {
    Invitation invitation = mock(Invitation.class);
    when(invitation.getStatus()).thenReturn("SENT");
    when(invitation.getExpiresAt()).thenReturn(new Date(System.currentTimeMillis() + 86_400_000L));
    Client client = mock(Client.class);
    when(client.getName()).thenReturn("Acme");
    when(invitation.getClient()).thenReturn(client);
    when(invitation.getEmail()).thenReturn("invitee@example.com");
    Organization org = mock(Organization.class);
    when(invitation.getOrganization()).thenReturn(org);

    User user = mock(User.class);
    when(user.isActive()).thenReturn(false); // inactive -> must be rejected
    when(invitation.getUser()).thenReturn(user);

    OBDal dal = mock(OBDal.class);

    try (MockedStatic<OBContext> obContextMock = mockStatic(OBContext.class);
        MockedStatic<OBDal> obDalMock = mockStatic(OBDal.class);
        MockedStatic<CompanyInvitationDalHelper> dalHelperMock =
            mockStatic(CompanyInvitationDalHelper.class);
        MockedStatic<EtendoGoJwtDalHelper> jwtHelperMock =
            mockStatic(EtendoGoJwtDalHelper.class)) {
      obDalMock.when(OBDal::getInstance).thenReturn(dal);
      dalHelperMock.when(() -> CompanyInvitationDalHelper.findInvitationByTokenHash(anyString()))
          .thenReturn(invitation);

      CompanyInvitationService service = new CompanyInvitationService();
      JSONObject response = service.registerAndAccept("token", "Jane Doe", "StrongPass1!", null);

      assertTrue(response.optBoolean("error"));
      assertEquals("INVITATION_USER_CONFIGURATION_INVALID", response.optString("code"));
      // The whole point of the reordering: an invalid invitation user is rejected BEFORE the
      // account is ever looked up or created.
      jwtHelperMock.verify(
          () -> EtendoGoJwtDalHelper.findActiveAccountByEmail(anyString()), never());
      jwtHelperMock.verify(() -> EtendoGoJwtDalHelper.createAccount(anyString(), anyString(),
          anyString(), anyString()), never());
      verify(invitation, never()).setEtgoAccount(any());
    }
  }

  /**
   * Happy-path companion to the test above: once the invitation user IS valid, the new-account
   * branch (the one that calls {@link EtendoGoJwtDalHelper#createAccount}, closing the session)
   * must still run to completion and produce a success response — proving the reordering didn't
   * just move the bug, it actually resolved it for the real "create a brand-new account" path
   * that triggered the original stack trace.
   */
  @Test
  @DisplayName("registerAndAccept creates a new account end-to-end once the invitation user is valid")
  void testRegisterAndAcceptCreatesAccountAfterValidatingUser() throws Exception {
    Invitation invitation = mock(Invitation.class);
    when(invitation.getStatus()).thenReturn("SENT");
    when(invitation.getExpiresAt()).thenReturn(new Date(System.currentTimeMillis() + 86_400_000L));
    Client client = mock(Client.class);
    when(client.getName()).thenReturn("Acme");
    when(invitation.getClient()).thenReturn(client);
    when(invitation.getEmail()).thenReturn("invitee@example.com");
    Organization org = mock(Organization.class);
    when(invitation.getOrganization()).thenReturn(org);

    User user = mock(User.class);
    when(user.isActive()).thenReturn(true);
    when(invitation.getUser()).thenReturn(user);

    Account createdAccount = mock(Account.class);
    when(createdAccount.getId()).thenReturn("account-1");
    when(createdAccount.getEmail()).thenReturn("invitee@example.com");
    when(createdAccount.getName()).thenReturn("Jane Doe");

    OBDal dal = mock(OBDal.class);

    try (MockedStatic<OBContext> obContextMock = mockStatic(OBContext.class);
        MockedStatic<OBDal> obDalMock = mockStatic(OBDal.class);
        MockedStatic<CompanyInvitationDalHelper> dalHelperMock =
            mockStatic(CompanyInvitationDalHelper.class);
        MockedStatic<EtendoGoJwtDalHelper> jwtHelperMock =
            mockStatic(EtendoGoJwtDalHelper.class)) {
      obDalMock.when(OBDal::getInstance).thenReturn(dal);
      dalHelperMock.when(() -> CompanyInvitationDalHelper.findInvitationByTokenHash(anyString()))
          .thenReturn(invitation);
      jwtHelperMock.when(() -> EtendoGoJwtDalHelper.findActiveAccountByEmail("invitee@example.com"))
          .thenReturn(null);
      jwtHelperMock.when(() -> EtendoGoJwtDalHelper.createAccount(eq("invitee@example.com"),
          anyString(), eq("Jane Doe"), anyString())).thenReturn(createdAccount);

      CompanyInvitationService service = new CompanyInvitationService();
      JSONObject response = service.registerAndAccept("token", "Jane Doe", "StrongPass1!", null);

      assertFalse(response.optBoolean("error"));
      assertEquals("account-1", response.getJSONObject("account").getString("id"));
      assertEquals("Acme", response.getString("clientName"));
      assertNotNull(response.getString("token"));

      verify(invitation).getUser();
      // ETP-4830: accept must succeed for a roleless-but-active invitation user — the
      // active-role-for-organization check is no longer part of the accept gate.
      dalHelperMock.verify(
          () -> CompanyInvitationDalHelper.hasActiveRoleForOrganization(any(), any()), never());
      jwtHelperMock.verify(() -> EtendoGoJwtDalHelper.createAccount(eq("invitee@example.com"),
          anyString(), eq("Jane Doe"), anyString()));
      verify(invitation).setEtgoAccount(createdAccount);
      verify(invitation).setStatus("ACCEPTED");
    }
  }

  // ─── acceptExistingAccountInAdminMode (ETP-4830: role check removed from accept) ─────

  /**
   * Confirms the fix for the design conflict found in manual testing: accepting an invitation
   * must succeed for a roleless-but-active invitation user. An admin-created {@code AD_User} has
   * zero roles at invite time by construction (role assignment happens later, independently, via
   * the "Roles del usuario" tab), so gating accept on a pre-existing role made every such
   * invitation permanently un-acceptable with a 409 {@code INVITATION_USER_CONFIGURATION_INVALID}.
   */
  @Test
  @DisplayName("acceptExistingAccount succeeds for a roleless-but-active invitation user")
  void testAcceptExistingAccountSucceedsForRolelessActiveUser() throws Exception {
    Invitation invitation = mock(Invitation.class);
    when(invitation.getStatus()).thenReturn("SENT");
    when(invitation.getExpiresAt()).thenReturn(new Date(System.currentTimeMillis() + 86_400_000L));
    Client client = mock(Client.class);
    when(client.getName()).thenReturn("Acme");
    when(invitation.getClient()).thenReturn(client);
    when(invitation.getEmail()).thenReturn("invitee@example.com");
    Organization org = mock(Organization.class);
    when(invitation.getOrganization()).thenReturn(org);

    User user = mock(User.class);
    when(user.isActive()).thenReturn(true); // active but no role stubbed anywhere
    when(invitation.getUser()).thenReturn(user);

    Account platformAccount = mock(Account.class);
    when(platformAccount.getId()).thenReturn("account-1");
    when(platformAccount.getEmail()).thenReturn("invitee@example.com");

    OBDal dal = mock(OBDal.class);

    try (MockedStatic<OBContext> obContextMock = mockStatic(OBContext.class);
        MockedStatic<OBDal> obDalMock = mockStatic(OBDal.class);
        MockedStatic<CompanyInvitationDalHelper> dalHelperMock =
            mockStatic(CompanyInvitationDalHelper.class);
        MockedStatic<EtendoGoJwtDalHelper> jwtHelperMock =
            mockStatic(EtendoGoJwtDalHelper.class)) {
      obDalMock.when(OBDal::getInstance).thenReturn(dal);
      dalHelperMock.when(() -> CompanyInvitationDalHelper.findInvitationByTokenHash(anyString()))
          .thenReturn(invitation);
      jwtHelperMock.when(() -> EtendoGoJwtDalHelper.findActiveAccountByEmail("invitee@example.com"))
          .thenReturn(platformAccount);

      CompanyInvitationService service = new CompanyInvitationService();
      JSONObject response = service.acceptExistingAccount("invitation-token", platformAccount);

      assertFalse(response.optBoolean("error"));
      assertEquals("Acme", response.getString("clientName"));
      dalHelperMock.verify(
          () -> CompanyInvitationDalHelper.hasActiveRoleForOrganization(any(), any()), never());
      verify(invitation).setEtgoAccount(platformAccount);
      verify(invitation).setStatus("ACCEPTED");
    }
  }

  @Test
  @DisplayName("acceptExistingAccount still rejects an inactive invitation user")
  void testAcceptExistingAccountRejectsInactiveUser() throws Exception {
    Invitation invitation = mock(Invitation.class);
    when(invitation.getStatus()).thenReturn("SENT");
    when(invitation.getExpiresAt()).thenReturn(new Date(System.currentTimeMillis() + 86_400_000L));
    Client client = mock(Client.class);
    when(client.getName()).thenReturn("Acme");
    when(invitation.getClient()).thenReturn(client);
    when(invitation.getEmail()).thenReturn("invitee@example.com");
    Organization org = mock(Organization.class);
    when(invitation.getOrganization()).thenReturn(org);

    User user = mock(User.class);
    when(user.isActive()).thenReturn(false); // inactive -> must still be rejected
    when(invitation.getUser()).thenReturn(user);

    Account platformAccount = mock(Account.class);
    when(platformAccount.getId()).thenReturn("account-1");
    when(platformAccount.getEmail()).thenReturn("invitee@example.com");

    OBDal dal = mock(OBDal.class);

    try (MockedStatic<OBContext> obContextMock = mockStatic(OBContext.class);
        MockedStatic<OBDal> obDalMock = mockStatic(OBDal.class);
        MockedStatic<CompanyInvitationDalHelper> dalHelperMock =
            mockStatic(CompanyInvitationDalHelper.class);
        MockedStatic<EtendoGoJwtDalHelper> jwtHelperMock =
            mockStatic(EtendoGoJwtDalHelper.class)) {
      obDalMock.when(OBDal::getInstance).thenReturn(dal);
      dalHelperMock.when(() -> CompanyInvitationDalHelper.findInvitationByTokenHash(anyString()))
          .thenReturn(invitation);
      jwtHelperMock.when(() -> EtendoGoJwtDalHelper.findActiveAccountByEmail("invitee@example.com"))
          .thenReturn(platformAccount);

      CompanyInvitationService service = new CompanyInvitationService();
      JSONObject response = service.acceptExistingAccount("invitation-token", platformAccount);

      assertTrue(response.optBoolean("error"));
      assertEquals("INVITATION_USER_CONFIGURATION_INVALID", response.optString("code"));
      verify(invitation, never()).setEtgoAccount(any());
    }
  }

  @Test
  @DisplayName("acceptExistingAccount rejects a signed-in account that does not match the invitation email")
  void testAcceptExistingAccountRejectsMismatchedAccount() throws Exception {
    Invitation invitation = mock(Invitation.class);
    when(invitation.getStatus()).thenReturn("SENT");
    when(invitation.getExpiresAt()).thenReturn(new Date(System.currentTimeMillis() + 86_400_000L));
    when(invitation.getClient()).thenReturn(mock(Client.class));
    when(invitation.getEmail()).thenReturn("invitee@example.com");

    Account otherAccount = mock(Account.class);
    when(otherAccount.getEmail()).thenReturn("someone-else@example.com");

    try (MockedStatic<OBContext> obContextMock = mockStatic(OBContext.class);
        MockedStatic<CompanyInvitationDalHelper> dalHelperMock =
            mockStatic(CompanyInvitationDalHelper.class);
        MockedStatic<EtendoGoJwtDalHelper> jwtHelperMock =
            mockStatic(EtendoGoJwtDalHelper.class)) {
      dalHelperMock.when(() -> CompanyInvitationDalHelper.findInvitationByTokenHash(anyString()))
          .thenReturn(invitation);

      CompanyInvitationService service = new CompanyInvitationService();
      JSONObject response = service.acceptExistingAccount("invitation-token", otherAccount);

      assertTrue(response.optBoolean("error"));
      assertEquals("INVITATION_ACCOUNT_MISMATCH", response.optString("code"));
      verify(invitation, never()).getUser();
    }
  }

  // ─── createInvitationForNewlyCreatedUser (ETP-4830) ──────────────────────────

  @Test
  @DisplayName("createInvitationForNewlyCreatedUser rejects a blank email")
  void testCreateInvitationForNewlyCreatedUserRejectsBlankEmail() throws Exception {
    CompanyInvitationService service = new CompanyInvitationService();
    JSONObject response = service.createInvitationForNewlyCreatedUser(mock(OBContext.class), "  ",
        "https://app.test", "en_US");
    assertTrue(response.optBoolean("error"));
    assertEquals("MISSING_EMAIL", response.optString("code"));
  }

  @Test
  @DisplayName("createInvitationForNewlyCreatedUser rejects a null OBContext as an unprivileged inviter")
  void testCreateInvitationForNewlyCreatedUserRejectsNullContext() throws Exception {
    CompanyInvitationService service = new CompanyInvitationService();
    JSONObject response = service.createInvitationForNewlyCreatedUser(null,
        "new.user@example.com", "https://app.test", "en_US");
    assertTrue(response.optBoolean("error"));
    assertEquals("FORBIDDEN", response.optString("code"));
  }

  @Test
  @DisplayName("createInvitationForNewlyCreatedUser rejects the System client (id '0')")
  void testCreateInvitationForNewlyCreatedUserRejectsSystemClient() throws Exception {
    Client systemClient = mock(Client.class);
    when(systemClient.getId()).thenReturn("0");
    OBContext obContext = mock(OBContext.class);
    when(obContext.getCurrentClient()).thenReturn(systemClient);

    CompanyInvitationService service = new CompanyInvitationService();
    JSONObject response = service.createInvitationForNewlyCreatedUser(obContext,
        "new.user@example.com", "https://app.test", "en_US");
    assertTrue(response.optBoolean("error"));
    assertEquals("FORBIDDEN", response.optString("code"));
  }

  @Test
  @DisplayName("createInvitationForNewlyCreatedUser resolves the inviter from OBContext and "
      + "skips the active-role check that createInvitation enforces")
  void testCreateInvitationForNewlyCreatedUserSkipsRoleCheck() throws Exception {
    Client client = mock(Client.class);
    when(client.getId()).thenReturn("client-1");
    Organization org = mock(Organization.class);
    OBContext obContext = mock(OBContext.class);
    when(obContext.getCurrentClient()).thenReturn(client);
    when(obContext.getCurrentOrganization()).thenReturn(org);

    User invitedUser = mock(User.class);
    Invitation savedInvitation = mock(Invitation.class);
    when(savedInvitation.getEmail()).thenReturn("new.user@example.com");
    when(savedInvitation.getStatus()).thenReturn("SENT");

    TransactionalAuthEmailSender sender = mock(TransactionalAuthEmailSender.class);
    when(sender.sendCompanyInvitation(any(), any(), any())).thenReturn(true);

    OBDal dal = mock(OBDal.class);
    OBProvider provider = mock(OBProvider.class);
    when(provider.get(Invitation.class)).thenReturn(savedInvitation);

    try (MockedStatic<OBDal> obDalMock = mockStatic(OBDal.class);
        MockedStatic<OBProvider> obProviderMock = mockStatic(OBProvider.class);
        MockedStatic<CompanyInvitationDalHelper> dalHelperMock =
            mockStatic(CompanyInvitationDalHelper.class)) {
      obDalMock.when(OBDal::getInstance).thenReturn(dal);
      obProviderMock.when(OBProvider::getInstance).thenReturn(provider);
      dalHelperMock.when(() -> CompanyInvitationDalHelper.findUserForClientEmail(client,
          "new.user@example.com")).thenReturn(invitedUser);
      dalHelperMock.when(() -> CompanyInvitationDalHelper.findOpenInvitation("client-1",
          "new.user@example.com")).thenReturn(null);

      CompanyInvitationService service = new CompanyInvitationService(sender);
      JSONObject response = service.createInvitationForNewlyCreatedUser(obContext,
          "New.User@Example.com", "https://app.test", "en_US");

      assertFalse(response.optBoolean("error"));
      assertEquals("SENT", response.getJSONObject("invitation").getString("status"));
      // The whole point of this entry point (ETP-4830): a freshly admin-created AD_User has no
      // role yet, so the active-role-for-organization check must never even run.
      dalHelperMock.verify(() -> CompanyInvitationDalHelper.hasActiveRoleForOrganization(any(),
          any()), never());
    }
  }

  @Test
  @DisplayName("createInvitationForNewlyCreatedUser still 400s when the created user cannot be "
      + "resolved back by email")
  void testCreateInvitationForNewlyCreatedUserRequiresResolvableUser() throws Exception {
    Client client = mock(Client.class);
    when(client.getId()).thenReturn("client-1");
    OBContext obContext = mock(OBContext.class);
    when(obContext.getCurrentClient()).thenReturn(client);
    when(obContext.getCurrentOrganization()).thenReturn(mock(Organization.class));

    try (MockedStatic<CompanyInvitationDalHelper> dalHelperMock =
        mockStatic(CompanyInvitationDalHelper.class)) {
      dalHelperMock.when(() -> CompanyInvitationDalHelper.findUserForClientEmail(client,
          "ghost@example.com")).thenReturn(null);

      CompanyInvitationService service = new CompanyInvitationService();
      JSONObject response = service.createInvitationForNewlyCreatedUser(obContext,
          "ghost@example.com", "https://app.test", "en_US");

      assertTrue(response.optBoolean("error"));
      assertEquals("INVITED_USER_NOT_FOUND", response.optString("code"));
    }
  }

  // ─── findLatestInvitationStatus (ETP-4830) ────────────────────────────────────

  @Test
  @DisplayName("findLatestInvitationStatus returns null without querying for a blank clientId or email")
  void testFindLatestInvitationStatusRejectsBlankArguments() {
    assertNull(CompanyInvitationService.findLatestInvitationStatus(null, "user@example.com"));
    assertNull(CompanyInvitationService.findLatestInvitationStatus("client-1", " "));
  }

  @Test
  @DisplayName("findLatestInvitationStatus returns the latest invitation's status")
  void testFindLatestInvitationStatusReturnsStatus() {
    Invitation invitation = mock(Invitation.class);
    when(invitation.getStatus()).thenReturn("ACCEPTED");

    try (MockedStatic<CompanyInvitationDalHelper> dalHelperMock =
        mockStatic(CompanyInvitationDalHelper.class)) {
      dalHelperMock.when(() -> CompanyInvitationDalHelper.findLatestInvitation("client-1",
          "user@example.com")).thenReturn(invitation);

      assertEquals("ACCEPTED",
          CompanyInvitationService.findLatestInvitationStatus("client-1", "user@example.com"));
    }
  }

  @Test
  @DisplayName("findLatestInvitationStatus returns null when no invitation was ever sent")
  void testFindLatestInvitationStatusReturnsNullWhenNoneExists() {
    try (MockedStatic<CompanyInvitationDalHelper> dalHelperMock =
        mockStatic(CompanyInvitationDalHelper.class)) {
      dalHelperMock.when(() -> CompanyInvitationDalHelper.findLatestInvitation("client-1",
          "user@example.com")).thenReturn(null);

      assertNull(CompanyInvitationService.findLatestInvitationStatus("client-1",
          "user@example.com"));
    }
  }

  // ─── findLatestInvitationStatus live-computed EXPIRED (ETP-4830) ──────────────
  //
  // EXPIRED is stored only when the invitation is reissued (ETP-6973); otherwise a PENDING/SENT
  // row past its deadline keeps its stored status and EXPIRED is computed on read, so the
  // grid/detail pill does not show "pending" for a dead invite. These tests lock in that
  // read-time computation.

  private static Invitation invitationWith(String status, Date expiresAt) {
    Invitation invitation = mock(Invitation.class);
    when(invitation.getStatus()).thenReturn(status);
    when(invitation.getExpiresAt()).thenReturn(expiresAt);
    return invitation;
  }

  @Test
  @DisplayName("findLatestInvitationStatus reports EXPIRED for a PENDING invitation past its deadline")
  void testFindLatestInvitationStatusComputesExpiredForPastPending() {
    Invitation invitation = invitationWith("PENDING", new Date(System.currentTimeMillis() - 1000));

    try (MockedStatic<CompanyInvitationDalHelper> dalHelperMock =
        mockStatic(CompanyInvitationDalHelper.class)) {
      dalHelperMock.when(() -> CompanyInvitationDalHelper.findLatestInvitation("client-1",
          "user@example.com")).thenReturn(invitation);

      assertEquals("EXPIRED",
          CompanyInvitationService.findLatestInvitationStatus("client-1", "user@example.com"));
    }
  }

  @Test
  @DisplayName("findLatestInvitationStatus reports EXPIRED for a SENT invitation past its deadline")
  void testFindLatestInvitationStatusComputesExpiredForPastSent() {
    Invitation invitation = invitationWith("SENT", new Date(System.currentTimeMillis() - 1000));

    try (MockedStatic<CompanyInvitationDalHelper> dalHelperMock =
        mockStatic(CompanyInvitationDalHelper.class)) {
      dalHelperMock.when(() -> CompanyInvitationDalHelper.findLatestInvitation("client-1",
          "user@example.com")).thenReturn(invitation);

      assertEquals("EXPIRED",
          CompanyInvitationService.findLatestInvitationStatus("client-1", "user@example.com"));
    }
  }

  @Test
  @DisplayName("findLatestInvitationStatus keeps PENDING when the deadline has not passed yet")
  void testFindLatestInvitationStatusKeepsPendingBeforeDeadline() {
    Invitation invitation = invitationWith("PENDING", new Date(System.currentTimeMillis() + 60000));

    try (MockedStatic<CompanyInvitationDalHelper> dalHelperMock =
        mockStatic(CompanyInvitationDalHelper.class)) {
      dalHelperMock.when(() -> CompanyInvitationDalHelper.findLatestInvitation("client-1",
          "user@example.com")).thenReturn(invitation);

      assertEquals("PENDING",
          CompanyInvitationService.findLatestInvitationStatus("client-1", "user@example.com"));
    }
  }

  @Test
  @DisplayName("findLatestInvitationStatus keeps PENDING when expiresAt is null")
  void testFindLatestInvitationStatusKeepsPendingWhenExpiresAtNull() {
    Invitation invitation = invitationWith("PENDING", null);

    try (MockedStatic<CompanyInvitationDalHelper> dalHelperMock =
        mockStatic(CompanyInvitationDalHelper.class)) {
      dalHelperMock.when(() -> CompanyInvitationDalHelper.findLatestInvitation("client-1",
          "user@example.com")).thenReturn(invitation);

      assertEquals("PENDING",
          CompanyInvitationService.findLatestInvitationStatus("client-1", "user@example.com"));
    }
  }

  @Test
  @DisplayName("findLatestInvitationStatus does not override a REVOKED status past its deadline")
  void testFindLatestInvitationStatusDoesNotOverrideRevoked() {
    Invitation invitation = invitationWith("REVOKED", new Date(System.currentTimeMillis() - 1000));

    try (MockedStatic<CompanyInvitationDalHelper> dalHelperMock =
        mockStatic(CompanyInvitationDalHelper.class)) {
      dalHelperMock.when(() -> CompanyInvitationDalHelper.findLatestInvitation("client-1",
          "user@example.com")).thenReturn(invitation);

      assertEquals("REVOKED",
          CompanyInvitationService.findLatestInvitationStatus("client-1", "user@example.com"));
    }
  }

  @Test
  @DisplayName("findLatestInvitationStatus does not override an ACCEPTED status past its deadline")
  void testFindLatestInvitationStatusDoesNotOverrideAccepted() {
    Invitation invitation = invitationWith("ACCEPTED", new Date(System.currentTimeMillis() - 1000));

    try (MockedStatic<CompanyInvitationDalHelper> dalHelperMock =
        mockStatic(CompanyInvitationDalHelper.class)) {
      dalHelperMock.when(() -> CompanyInvitationDalHelper.findLatestInvitation("client-1",
          "user@example.com")).thenReturn(invitation);

      assertEquals("ACCEPTED",
          CompanyInvitationService.findLatestInvitationStatus("client-1", "user@example.com"));
    }
  }

  // ─── resendInvitation (ETP-4830 item #2) ───────────────────────────────────

  @Test
  @DisplayName("resendInvitation rejects a null OBContext as an unprivileged inviter")
  void testResendInvitationRejectsNullContext() throws Exception {
    CompanyInvitationService service = new CompanyInvitationService();
    JSONObject response = service.resendInvitation(null, "user-1", "https://app.test", "en_US");
    assertTrue(response.optBoolean("error"));
    assertEquals("FORBIDDEN", response.optString("code"));
  }

  @Test
  @DisplayName("resendInvitation rejects the System client (id '0')")
  void testResendInvitationRejectsSystemClient() throws Exception {
    Client systemClient = mock(Client.class);
    when(systemClient.getId()).thenReturn("0");
    OBContext obContext = mock(OBContext.class);
    when(obContext.getCurrentClient()).thenReturn(systemClient);

    CompanyInvitationService service = new CompanyInvitationService();
    JSONObject response = service.resendInvitation(obContext, "user-1", "https://app.test", "en_US");
    assertTrue(response.optBoolean("error"));
    assertEquals("FORBIDDEN", response.optString("code"));
  }

  @Test
  @DisplayName("resendInvitation rejects a blank AD_User_ID")
  void testResendInvitationRejectsBlankUserId() throws Exception {
    Client client = mock(Client.class);
    when(client.getId()).thenReturn("client-1");
    OBContext obContext = mock(OBContext.class);
    when(obContext.getCurrentClient()).thenReturn(client);

    CompanyInvitationService service = new CompanyInvitationService();
    JSONObject response = service.resendInvitation(obContext, " ", "https://app.test", "en_US");
    assertTrue(response.optBoolean("error"));
    assertEquals("MISSING_USER_ID", response.optString("code"));
  }

  @Test
  @DisplayName("resendInvitation rejects a user that does not belong to the inviter's client")
  void testResendInvitationRejectsUserFromAnotherClient() throws Exception {
    Client client = mock(Client.class);
    when(client.getId()).thenReturn("client-1");
    OBContext obContext = mock(OBContext.class);
    when(obContext.getCurrentClient()).thenReturn(client);

    Client otherClient = mock(Client.class);
    when(otherClient.getId()).thenReturn("client-2");
    User user = mock(User.class);
    when(user.getClient()).thenReturn(otherClient);

    OBDal dal = mock(OBDal.class);
    when(dal.get(User.class, "user-1")).thenReturn(user);

    try (MockedStatic<OBDal> obDalMock = mockStatic(OBDal.class)) {
      obDalMock.when(OBDal::getInstance).thenReturn(dal);

      CompanyInvitationService service = new CompanyInvitationService();
      JSONObject response = service.resendInvitation(obContext, "user-1", "https://app.test", "en_US");
      assertTrue(response.optBoolean("error"));
      assertEquals("USER_NOT_FOUND", response.optString("code"));
    }
  }

  @Test
  @DisplayName("resendInvitation rejects a user with no email on file")
  void testResendInvitationRejectsUserWithoutEmail() throws Exception {
    Client client = mock(Client.class);
    when(client.getId()).thenReturn("client-1");
    OBContext obContext = mock(OBContext.class);
    when(obContext.getCurrentClient()).thenReturn(client);

    User user = mock(User.class);
    when(user.getClient()).thenReturn(client);
    when(user.getEmail()).thenReturn(" ");

    OBDal dal = mock(OBDal.class);
    when(dal.get(User.class, "user-1")).thenReturn(user);

    try (MockedStatic<OBDal> obDalMock = mockStatic(OBDal.class)) {
      obDalMock.when(OBDal::getInstance).thenReturn(dal);

      CompanyInvitationService service = new CompanyInvitationService();
      JSONObject response = service.resendInvitation(obContext, "user-1", "https://app.test", "en_US");
      assertTrue(response.optBoolean("error"));
      assertEquals("MISSING_EMAIL", response.optString("code"));
    }
  }

  @Test
  @DisplayName("resendInvitation rejects when no invitation has ever been sent to this user")
  void testResendInvitationRejectsWhenNoInvitationExists() throws Exception {
    Client client = mock(Client.class);
    when(client.getId()).thenReturn("client-1");
    OBContext obContext = mock(OBContext.class);
    when(obContext.getCurrentClient()).thenReturn(client);

    User user = mock(User.class);
    when(user.getClient()).thenReturn(client);
    when(user.getEmail()).thenReturn("user@example.com");

    OBDal dal = mock(OBDal.class);
    when(dal.get(User.class, "user-1")).thenReturn(user);

    try (MockedStatic<OBDal> obDalMock = mockStatic(OBDal.class);
        MockedStatic<CompanyInvitationDalHelper> dalHelperMock =
            mockStatic(CompanyInvitationDalHelper.class)) {
      obDalMock.when(OBDal::getInstance).thenReturn(dal);
      dalHelperMock.when(() -> CompanyInvitationDalHelper.findLatestInvitation("client-1",
          "user@example.com")).thenReturn(null);

      CompanyInvitationService service = new CompanyInvitationService();
      JSONObject response = service.resendInvitation(obContext, "user-1", "https://app.test", "en_US");
      assertTrue(response.optBoolean("error"));
      assertEquals("NO_INVITATION_TO_RESEND", response.optString("code"));
    }
  }

  @Test
  @DisplayName("resendInvitation rejects a REVOKED invitation with the company-actions flag off")
  void testResendInvitationRejectsRevoked() throws Exception {
    try (MockedStatic<CompanyActionsFlag> flag = companyActions(false)) {
      JSONObject response = runResendInvitationWithExistingStatus("REVOKED", null);
      assertTrue(response.optBoolean("error"));
      assertEquals("INVITATION_NOT_RESENDABLE", response.optString("code"));
    }
  }

  @Test
  @DisplayName("resendInvitation rejects an ACCEPTED invitation — nothing left to resend")
  void testResendInvitationRejectsAccepted() throws Exception {
    JSONObject response = runResendInvitationWithExistingStatus("ACCEPTED", null);
    assertTrue(response.optBoolean("error"));
    assertEquals("INVITATION_NOT_RESENDABLE", response.optString("code"));
  }

  @Test
  @DisplayName("resendInvitation revokes a still-open PENDING invitation before minting a new one")
  void testResendInvitationRevokesStillOpenInvitationBeforeReissuing() throws Exception {
    Invitation latest = invitationWith("PENDING", new Date(System.currentTimeMillis() + 60000));

    JSONObject response = runResendInvitationSuccess(latest);

    assertFalse(response.optBoolean("error"));
    verify(latest).setStatus("REVOKED");
    assertEquals("SENT", response.getJSONObject("invitation").getString("status"));
  }

  @Test
  @DisplayName("resendInvitation does not revoke an already-EXPIRED invitation before minting a new one")
  void testResendInvitationDoesNotRevokeAlreadyExpiredInvitation() throws Exception {
    Invitation latest = invitationWith("EXPIRED", new Date(System.currentTimeMillis() - 1000));

    JSONObject response = runResendInvitationSuccess(latest);

    assertFalse(response.optBoolean("error"));
    verify(latest, never()).setStatus(anyString());
    assertEquals("SENT", response.getJSONObject("invitation").getString("status"));
  }

  @Test
  @DisplayName("resendInvitation reissues a DELIVERY_FAILED invitation without revoking anything")
  void testResendInvitationReissuesDeliveryFailedInvitation() throws Exception {
    Invitation latest = invitationWith("DELIVERY_FAILED", null);

    JSONObject response = runResendInvitationSuccess(latest);

    assertFalse(response.optBoolean("error"));
    verify(latest, never()).setStatus(anyString());
    assertEquals("SENT", response.getJSONObject("invitation").getString("status"));
  }

  /** Runs resendInvitation for a source invitation whose status makes it ineligible. */
  private JSONObject runResendInvitationWithExistingStatus(String status, Date expiresAt)
      throws Exception {
    return runResendInvitationWithExistingStatus(status, expiresAt, true);
  }

  private JSONObject runResendInvitationWithExistingStatus(String status, Date expiresAt,
      boolean userHasOwnInvitation) throws Exception {
    Client client = mock(Client.class);
    when(client.getId()).thenReturn("client-1");
    OBContext obContext = mock(OBContext.class);
    when(obContext.getCurrentClient()).thenReturn(client);

    User user = mock(User.class);
    when(user.getClient()).thenReturn(client);
    when(user.getEmail()).thenReturn("user@example.com");

    Invitation latest = invitationWith(status, expiresAt);

    OBDal dal = mock(OBDal.class);
    when(dal.get(User.class, "user-1")).thenReturn(user);

    try (MockedStatic<OBDal> obDalMock = mockStatic(OBDal.class);
        MockedStatic<CompanyInvitationDalHelper> dalHelperMock =
            mockStatic(CompanyInvitationDalHelper.class)) {
      obDalMock.when(OBDal::getInstance).thenReturn(dal);
      dalHelperMock.when(() -> CompanyInvitationDalHelper.findLatestInvitation("client-1",
          "user@example.com")).thenReturn(latest);
      dalHelperMock.when(() -> CompanyInvitationDalHelper.existsInvitationForUser("client-1",
          "user-1")).thenReturn(userHasOwnInvitation);

      CompanyInvitationService service = new CompanyInvitationService();
      return service.resendInvitation(obContext, "user-1", "https://app.test", "en_US");
    }
  }

  /**
   * Runs resendInvitation through a full eligible/success path — inviter, target user, source
   * invitation lookup, then the mint-and-send mechanics shared with {@code createInvitation}.
   */
  private JSONObject runResendInvitationSuccess(Invitation latest) throws Exception {
    return new MintFixture(latest, null).resend();
  }

  /**
   * A client-1 admin and the eligible user-1 (user@example.com), for the paths that mint an
   * invitation. {@code latest} is what a resend starts from, {@code open} the row still holding the
   * PENDING/SENT unique index for that email ({@code null}: none).
   */
  private static final class MintFixture {
    private final Invitation latest;
    private final Invitation open;
    private final Client client = mock(Client.class);
    private final OBContext obContext = mock(OBContext.class);
    private final User user = mock(User.class);
    private final Invitation fresh = mock(Invitation.class);
    private final TransactionalAuthEmailSender sender = mock(TransactionalAuthEmailSender.class);
    private final OBDal dal = mock(OBDal.class);
    private final OBProvider provider = mock(OBProvider.class);

    MintFixture(Invitation latest, Invitation open) {
      this.latest = latest;
      this.open = open;
      when(client.getId()).thenReturn("client-1");
      Organization org = mock(Organization.class);
      when(obContext.getCurrentClient()).thenReturn(client);
      when(obContext.getCurrentOrganization()).thenReturn(org);
      when(user.getClient()).thenReturn(client);
      when(user.getOrganization()).thenReturn(org);
      when(user.getEmail()).thenReturn("user@example.com");
      when(user.isActive()).thenReturn(true);
      when(fresh.getEmail()).thenReturn("user@example.com");
      when(fresh.getStatus()).thenReturn("SENT");
      when(sender.sendCompanyInvitation(any(), any(), any())).thenReturn(true);
      when(dal.get(User.class, "user-1")).thenReturn(user);
      when(provider.get(Invitation.class)).thenReturn(fresh);
    }

    JSONObject resend() throws Exception {
      return run(service -> service.resendInvitation(obContext, "user-1", "https://app.test",
          "en_US"));
    }

    JSONObject create() throws Exception {
      Account account = mock(Account.class);
      when(account.getEmail()).thenReturn("admin@example.com");
      return run(service -> service.createInvitation(account, "user@example.com",
          "https://app.test", "en_US"));
    }

    JSONObject createForNewUser() throws Exception {
      return run(service -> service.createInvitationForNewlyCreatedUser(obContext,
          "user@example.com", "https://app.test", "en_US"));
    }

    private JSONObject run(MintCall call) throws Exception {
      try (MockedStatic<OBDal> obDalMock = mockStatic(OBDal.class);
          MockedStatic<OBProvider> obProviderMock = mockStatic(OBProvider.class);
          MockedStatic<CompanyInvitationDalHelper> dalHelperMock =
              mockStatic(CompanyInvitationDalHelper.class)) {
        obDalMock.when(OBDal::getInstance).thenReturn(dal);
        obProviderMock.when(OBProvider::getInstance).thenReturn(provider);
        dalHelperMock.when(() -> CompanyInvitationDalHelper.findLatestInvitation("client-1",
            "user@example.com")).thenReturn(latest);
        dalHelperMock.when(() -> CompanyInvitationDalHelper.findOpenInvitation("client-1",
            "user@example.com")).thenReturn(open);
        dalHelperMock.when(() -> CompanyInvitationDalHelper.existsInvitationForUser("client-1",
            "user-1")).thenReturn(true);
        dalHelperMock.when(() -> CompanyInvitationDalHelper.findInviterHomeUser(
            "admin@example.com")).thenReturn(user);
        dalHelperMock.when(() -> CompanyInvitationDalHelper.findUserForClientEmail(client,
            "user@example.com")).thenReturn(user);
        dalHelperMock.when(() -> CompanyInvitationDalHelper.hasActiveRoleForOrganization(any(),
            any())).thenReturn(true);

        return call.apply(new CompanyInvitationService(sender));
      }
    }

    void assertNoMail() {
      verify(sender, never()).sendCompanyInvitation(any(), any(), any());
    }
  }

  @FunctionalInterface
  private interface MintCall {
    JSONObject apply(CompanyInvitationService service) throws Exception;
  }

  // ─── ETP-6973: reissuing over a dead or contended open invitation ─────────────

  private static Date past() {
    return new Date(System.currentTimeMillis() - 1000);
  }

  private static RuntimeException duplicateOpenInvitation() {
    return new ConstraintViolationException("duplicate open invitation",
        new SQLException("duplicate key", "23505"), "open_invitation_unique");
  }

  private static void assertResendConflict(MintFixture fixture, JSONObject response) {
    assertTrue(response.optBoolean("error"));
    assertEquals(409, response.optInt("httpStatus"));
    assertEquals("INVITATION_RESEND_CONFLICT", response.optString("code"));
    verify(fixture.dal).rollbackAndClose();
  }

  private void assertResendStoresExpired(String storedStatus) throws Exception {
    Invitation old = invitationWith(storedStatus, past());

    JSONObject response = new MintFixture(old, old).resend();

    assertEquals("SENT", response.getJSONObject("invitation").getString("status"));
    verify(old).setStatus("EXPIRED");
    verify(old, never()).setStatus("REVOKED");
  }

  @Test
  @DisplayName("resendInvitation stores EXPIRED on a PENDING row past its deadline")
  void resendInvitationStoresExpiredOnAPastPendingInvitation() throws Exception {
    assertResendStoresExpired("PENDING");
  }

  @Test
  @DisplayName("resendInvitation stores EXPIRED on a SENT row past its deadline")
  void resendInvitationStoresExpiredOnAPastSentInvitation() throws Exception {
    assertResendStoresExpired("SENT");
  }

  @Test
  @DisplayName("an expired open invitation is flushed as EXPIRED before the new row is inserted")
  void expiredOpenInvitationIsFlushedBeforeTheNewRowIsInserted() throws Exception {
    Invitation old = invitationWith("SENT", past());
    MintFixture fixture = new MintFixture(old, old);

    JSONObject response = fixture.createForNewUser();

    assertFalse(response.optBoolean("error"));
    // Hibernate runs inserts before updates, so without its own flush the old row would still
    // hold the unique index when the new one is inserted.
    InOrder order = inOrder(old, fixture.dal);
    order.verify(old).setStatus("EXPIRED");
    order.verify(fixture.dal).save(old);
    order.verify(fixture.dal).flush();
    order.verify(fixture.dal).save(fixture.fresh);
  }

  @Test
  @DisplayName("createInvitation leaves a still-valid open invitation alone")
  void createInvitationLeavesAValidOpenInvitationAlone() throws Exception {
    Invitation open = invitationWith("SENT", new Date(System.currentTimeMillis() + 60000));
    MintFixture fixture = new MintFixture(open, open);

    JSONObject response = fixture.create();

    assertEquals("success", response.getString("status"));
    assertEquals("An invitation is already pending for this email",
        response.getString("message"));
    verify(fixture.provider, never()).get(Invitation.class);
    verify(fixture.dal, never()).save(any());
    fixture.assertNoMail();
    verify(open, never()).setStatus(anyString());
  }

  @Test
  @DisplayName("resendInvitation answers 409 when the new row collides on insert")
  void resendInvitationAnswersConflictWhenTheInsertCollides() throws Exception {
    MintFixture fixture = new MintFixture(invitationWith("DELIVERY_FAILED", null), null);
    doThrow(duplicateOpenInvitation()).when(fixture.dal).flush();

    JSONObject response = fixture.resend();

    assertResendConflict(fixture, response);
    fixture.assertNoMail();
  }

  @Test
  @DisplayName("resendInvitation answers 409 when the flush after the mail collides")
  void resendInvitationAnswersConflictWhenTheFlushAfterTheMailCollides() throws Exception {
    MintFixture fixture = new MintFixture(invitationWith("DELIVERY_FAILED", null), null);
    doNothing().doThrow(duplicateOpenInvitation()).when(fixture.dal).flush();

    JSONObject response = fixture.resend();

    assertResendConflict(fixture, response);
    verify(fixture.sender).sendCompanyInvitation(any(), any(), any());
  }

  @Test
  @DisplayName("resendInvitation rethrows a failure that is not a concurrency one")
  void resendInvitationRethrowsAnUnrelatedFailure() {
    MintFixture fixture = new MintFixture(invitationWith("DELIVERY_FAILED", null), null);
    IllegalStateException failure = new IllegalStateException("boom");
    doThrow(failure).when(fixture.dal).flush();

    assertSame(failure, assertThrows(IllegalStateException.class, fixture::resend));

    verify(fixture.dal, never()).rollbackAndClose();
  }

  @Test
  @DisplayName("createInvitation answers 409 when the new row collides on insert")
  void createInvitationAnswersConflictWhenTheInsertCollides() throws Exception {
    MintFixture fixture = new MintFixture(null, null);
    doThrow(duplicateOpenInvitation()).when(fixture.dal).flush();

    JSONObject response = fixture.create();

    assertResendConflict(fixture, response);
    fixture.assertNoMail();
  }

  @Test
  @DisplayName("createInvitationForNewlyCreatedUser rethrows a collision, its callers swallow it")
  void createInvitationForNewlyCreatedUserRethrowsACollision() {
    MintFixture fixture = new MintFixture(null, null);
    RuntimeException failure = duplicateOpenInvitation();
    doThrow(failure).when(fixture.dal).flush();

    assertSame(failure, assertThrows(RuntimeException.class, fixture::createForNewUser));

    verify(fixture.dal, never()).rollbackAndClose();
  }

  // ─── ETP-5194: resend never invites a contact ─────────────────────────────────

  @Test
  @DisplayName("resendInvitation never invites a contact that only shares an invitee's email")
  void resendInvitationRejectsAUserWithNoInvitationOfItsOwn() throws Exception {
    JSONObject response = runResendInvitationWithExistingStatus("EXPIRED", null, false);

    assertTrue(response.optBoolean("error"));
    assertEquals("NO_INVITATION_TO_RESEND", response.optString("code"));
  }

  // ─── ETP-6733: answering an invitation from "Mis empresas" ────────────────────

  private static final String INVITEE_EMAIL = "invitee@example.com";
  private static final String INVITATION_ID = "invitation-1";

  @Test
  @DisplayName("in-app answers require an authenticated account and an invitation id")
  void inAppAnswersRejectMissingAccountOrId() throws Exception {
    CompanyInvitationAnswers answers = newAnswers();
    Account account = inviteeAccount();

    assertEquals("AUTHENTICATION_REQUIRED",
        answers.accept(INVITATION_ID, null).optString("code"));
    assertEquals("AUTHENTICATION_REQUIRED",
        answers.decline(INVITATION_ID, null).optString("code"));
    assertEquals("MISSING_INVITATION_ID",
        answers.accept(" ", account).optString("code"));
    assertEquals("MISSING_INVITATION_ID",
        answers.decline("", account).optString("code"));
  }

  @Test
  @DisplayName("the support account cannot answer an invitation in app")
  void inAppAnswersRejectSupportAccount() throws Exception {
    Account account = inviteeAccount();
    try (MockedStatic<SupportAccessGuard> guard = mockStatic(SupportAccessGuard.class)) {
      guard.when(() -> SupportAccessGuard.isSupportAccount(account)).thenReturn(true);

      JSONObject response = newAnswers().decline(INVITATION_ID, account);

      assertEquals(403, response.optInt("httpStatus"));
    }
  }

  @Test
  @DisplayName("someone else's invitation answers 404, exactly like a missing one")
  void inAppAnswersHideOtherAccountsInvitations() throws Exception {
    Invitation invitation = openInvitation("SENT");
    when(invitation.getEmail()).thenReturn("someone-else@example.com");

    JSONObject accept = runAnswer(invitation, true, inviteeAccount());
    JSONObject decline = runAnswer(null, false, inviteeAccount());

    assertEquals("INVITATION_NOT_FOUND", accept.optString("code"));
    assertEquals(404, accept.optInt("httpStatus"));
    assertEquals("INVITATION_NOT_FOUND", decline.optString("code"));
    verify(invitation, never()).setStatus(anyString());
  }

  @Test
  @DisplayName("accepting in app by id accepts the caller's open invitation")
  void acceptInAppAcceptsById() throws Exception {
    Invitation invitation = openInvitation("SENT");
    User user = mock(User.class);
    when(user.isActive()).thenReturn(true);
    when(invitation.getUser()).thenReturn(user);
    Account account = inviteeAccount();

    JSONObject response = runAnswer(invitation, true, account);

    assertFalse(response.optBoolean("error"));
    assertEquals("Acme", response.getString("clientName"));
    verify(invitation).setEtgoAccount(account);
    verify(invitation).setStatus("ACCEPTED");
  }

  @Test
  @DisplayName("a declined invitation can no longer be accepted")
  void acceptInAppRefusesDeclined() throws Exception {
    Invitation invitation = openInvitation("DECLINED");

    JSONObject response = runAnswer(invitation, true, inviteeAccount());

    assertEquals("EXPIRED_TOKEN", response.optString("code"));
    verify(invitation, never()).setStatus(anyString());
  }

  @Test
  @DisplayName("declining marks the invitation DECLINED and deactivates its never-used user")
  void declineInAppDeactivatesUser() throws Exception {
    Invitation invitation = openInvitation("SENT");
    User user = mock(User.class);
    when(user.getId()).thenReturn("user-1");
    when(user.isActive()).thenReturn(true);
    when(invitation.getUser()).thenReturn(user);

    JSONObject response = runAnswer(invitation, false, inviteeAccount());

    assertFalse(response.optBoolean("error"));
    assertEquals("Acme", response.getString("clientName"));
    verify(invitation).setStatus("DECLINED");
    verify(user).setActive(false);
  }

  @Test
  @DisplayName("declining never deactivates the owner nor a user that already joined")
  void declineInAppKeepsOwnerAndJoinedUsers() throws Exception {
    Invitation ownerInvitation = openInvitation("SENT");
    User owner = mock(User.class);
    when(owner.getId()).thenReturn("owner-1");
    when(owner.isActive()).thenReturn(true);
    when(ownerInvitation.getUser()).thenReturn(owner);

    Invitation joinedInvitation = openInvitation("SENT");
    User joined = mock(User.class);
    when(joined.getId()).thenReturn("joined-1");
    when(joined.isActive()).thenReturn(true);
    when(joinedInvitation.getUser()).thenReturn(joined);

    runAnswer(ownerInvitation, false, inviteeAccount(), "owner-1", null);
    runAnswer(joinedInvitation, false, inviteeAccount(), null, "joined-1");

    verify(ownerInvitation).setStatus("DECLINED");
    verify(joinedInvitation).setStatus("DECLINED");
    verify(owner, never()).setActive(false);
    verify(joined, never()).setActive(false);
  }

  @Test
  @DisplayName("declining twice succeeds without writing again")
  void declineInAppIsIdempotent() throws Exception {
    Invitation invitation = openInvitation("DECLINED");

    JSONObject response = runAnswer(invitation, false, inviteeAccount());

    assertFalse(response.optBoolean("error"));
    verify(invitation, never()).setStatus(anyString());
  }

  @Test
  @DisplayName("an accepted, revoked or expired invitation cannot be declined")
  void declineInAppRefusesClosedInvitations() throws Exception {
    Invitation accepted = openInvitation("ACCEPTED");
    Invitation revoked = openInvitation("REVOKED");
    Invitation expired = openInvitation("SENT");
    when(expired.getExpiresAt()).thenReturn(new Date(System.currentTimeMillis() - 1000));

    assertEquals("INVITATION_ALREADY_ACCEPTED",
        runAnswer(accepted, false, inviteeAccount()).optString("code"));
    assertEquals("INVITATION_CLOSED",
        runAnswer(revoked, false, inviteeAccount()).optString("code"));
    assertEquals("INVITATION_CLOSED",
        runAnswer(expired, false, inviteeAccount()).optString("code"));
    verify(accepted, never()).setStatus(anyString());
    verify(revoked, never()).setStatus(anyString());
    verify(expired, never()).setStatus(anyString());
  }

  @Test
  @DisplayName("an invitation link that was declined resolves as closed")
  void resolveInvitationTreatsDeclinedAsClosed() throws Exception {
    Invitation invitation = openInvitation("DECLINED");
    try (MockedStatic<OBContext> obContextMock = mockStatic(OBContext.class);
        MockedStatic<CompanyInvitationDalHelper> dalHelperMock =
            mockStatic(CompanyInvitationDalHelper.class)) {
      dalHelperMock.when(() -> CompanyInvitationDalHelper.findInvitationByTokenHash(anyString()))
          .thenReturn(invitation);

      JSONObject response = new CompanyInvitationService().resolveInvitation("invitation-token");

      assertEquals("EXPIRED_TOKEN", response.optString("code"));
    }
  }

  @Test
  @DisplayName("resendInvitation reissues a DECLINED invitation once the user is active again")
  void resendInvitationReissuesDeclinedInvitationForActiveUser() throws Exception {
    Invitation latest = invitationWith("DECLINED", null);

    JSONObject response = runResendInvitationSuccess(latest);

    assertFalse(response.optBoolean("error"));
    verify(latest, never()).setStatus(anyString());
    assertEquals("SENT", response.getJSONObject("invitation").getString("status"));
  }

  @Test
  @DisplayName("resendInvitation asks to activate the user first after a decline")
  void resendInvitationRefusesDeclinedInvitationForInactiveUser() throws Exception {
    JSONObject response = runResendInvitationWithExistingStatus("DECLINED", null);

    assertEquals("INVITED_USER_INACTIVE", response.optString("code"));
    assertEquals(409, response.optInt("httpStatus"));
  }

  @Test
  @DisplayName("resendInvitation asks to activate the user first after they left the company")
  void resendInvitationRefusesLeftInvitationForInactiveUser() throws Exception {
    JSONObject response = runResendInvitationWithExistingStatus("LEFT", null);

    assertEquals("INVITED_USER_INACTIVE", response.optString("code"));
    assertEquals(409, response.optInt("httpStatus"));
  }

  @Test
  @DisplayName("resendInvitation reissues a LEFT invitation once the user is active again")
  void resendInvitationReissuesLeftInvitationForActiveUser() throws Exception {
    Invitation latest = invitationWith("LEFT", null);

    JSONObject response = runResendInvitationSuccess(latest);

    assertFalse(response.optBoolean("error"));
    assertEquals("SENT", response.getJSONObject("invitation").getString("status"));
  }

  @Test
  @DisplayName("resendInvitation asks to activate a user whose invitation was revoked first")
  void resendInvitationRefusesRevokedInvitationForInactiveUser() throws Exception {
    try (MockedStatic<CompanyActionsFlag> flag = companyActions(true)) {
      JSONObject response = runResendInvitationWithExistingStatus("REVOKED", null);

      assertEquals("INVITED_USER_INACTIVE", response.optString("code"));
      assertEquals(409, response.optInt("httpStatus"));
    }
  }

  @Test
  @DisplayName("resendInvitation checks the seats before reissuing a revoked invitation")
  void resendInvitationOfRevokedInvitationIsRefusedWithoutAFreeSeat() throws Exception {
    try (MockedStatic<CompanyActionsFlag> flag = companyActions(true);
        MockedStatic<SeatQuotaGuard> seats = mockStatic(SeatQuotaGuard.class)) {
      seats.when(() -> SeatQuotaGuard.refusalForNewSeat("client-1"))
          .thenReturn(Optional.of(mock(QuotaEvaluation.class)));

      JSONObject response = runResendInvitationSuccess(invitationWith("REVOKED", null));

      assertEquals("QUOTA_EXCEEDED", response.optString("code"));
      assertEquals(403, response.optInt("httpStatus"));
    }
  }

  @Test
  @DisplayName("resendInvitation reissues a revoked invitation when a seat is free")
  void resendInvitationReissuesRevokedInvitationWithAFreeSeat() throws Exception {
    try (MockedStatic<CompanyActionsFlag> flag = companyActions(true);
        MockedStatic<SeatQuotaGuard> seats = mockStatic(SeatQuotaGuard.class)) {
      seats.when(() -> SeatQuotaGuard.refusalForNewSeat("client-1")).thenReturn(Optional.empty());

      JSONObject response = runResendInvitationSuccess(invitationWith("REVOKED", null));

      assertFalse(response.optBoolean("error"));
      assertEquals("SENT", response.getJSONObject("invitation").getString("status"));
    }
  }

  @Test
  @DisplayName("revokeInvitation revokes every unanswered invitation and switches the user off")
  void revokeInvitationRevokesOpenInvitationsAndDeactivatesTheUser() throws Exception {
    Invitation sent = invitationWith("SENT", null);
    Invitation expired = invitationWith("EXPIRED", null);
    Invitation accepted = invitationWith("ACCEPTED", null);
    RevokeFixture fixture = new RevokeFixture(sent, List.of(sent, expired, accepted));

    JSONObject response = fixture.run(false);

    assertEquals("success", response.getString("status"));
    assertEquals("REVOKED", response.getJSONObject("invitation").getString("status"));
    verify(sent).setStatus("REVOKED");
    verify(expired).setStatus("REVOKED");
    verify(accepted, never()).setStatus(anyString());
    verify(fixture.user).setActive(false);
    verify(fixture.dal).commitAndClose();
  }

  @Test
  @DisplayName("revokeInvitation refuses an invitation the invitee already accepted")
  void revokeInvitationRefusesAnAcceptedInvitation() throws Exception {
    Invitation accepted = invitationWith("ACCEPTED", null);
    RevokeFixture fixture = new RevokeFixture(accepted, List.of(accepted));

    JSONObject response = fixture.run(false);

    assertEquals("INVITATION_NOT_REVOCABLE", response.optString("code"));
    assertEquals(409, response.optInt("httpStatus"));
    verify(fixture.user, never()).setActive(anyBoolean());
    verify(fixture.dal, never()).commitAndClose();
  }

  @Test
  @DisplayName("revokeInvitation never touches the owner")
  void revokeInvitationRefusesTheOwner() throws Exception {
    Invitation sent = invitationWith("SENT", null);
    RevokeFixture fixture = new RevokeFixture(sent, List.of(sent));

    JSONObject response = fixture.run(true);

    assertEquals("OWNER_NOT_REVOCABLE", response.optString("code"));
    verify(fixture.user, never()).setActive(anyBoolean());
  }

  @Test
  @DisplayName("revokeInvitation answers 404 for a user of another company")
  void revokeInvitationRefusesAUserOfAnotherCompany() throws Exception {
    Invitation sent = invitationWith("SENT", null);
    RevokeFixture fixture = new RevokeFixture(sent, List.of(sent));
    Client other = mock(Client.class);
    when(other.getId()).thenReturn("client-2");
    when(fixture.user.getClient()).thenReturn(other);

    JSONObject response = fixture.run(false);

    assertEquals("USER_NOT_FOUND", response.optString("code"));
    assertEquals(404, response.optInt("httpStatus"));
    verify(sent, never()).setStatus(anyString());
  }

  @Test
  @DisplayName("revokeInvitation is refused with the company-actions flag off")
  void revokeInvitationIsRefusedWithTheFlagOff() throws Exception {
    Invitation sent = invitationWith("SENT", null);
    RevokeFixture fixture = new RevokeFixture(sent, List.of(sent));
    fixture.companyActions = false;

    JSONObject response = fixture.run(false);

    assertEquals(CompanyActionsFlag.CODE_FEATURE_DISABLED, response.optString("code"));
    assertEquals(403, response.optInt("httpStatus"));
    verify(sent, never()).setStatus(anyString());
    verify(fixture.user, never()).setActive(anyBoolean());
    verify(fixture.dal, never()).commitAndClose();
  }

  /** The {@code company-actions} flag forced to {@code enabled} for the calling account. */
  private static MockedStatic<CompanyActionsFlag> companyActions(boolean enabled) {
    MockedStatic<CompanyActionsFlag> flag = mockStatic(CompanyActionsFlag.class);
    flag.when(CompanyActionsFlag::isEnabledForCurrentUser).thenReturn(enabled);
    return flag;
  }

  /** A client-1 admin revoking the invitation of user-1 (user@example.com). */
  private static final class RevokeFixture {
    private boolean companyActions = true;
    private final Invitation latest;
    private final List<Invitation> ofUser;
    private final User user = mock(User.class);
    private final OBDal dal = mock(OBDal.class);
    private final OBContext obContext = mock(OBContext.class);

    RevokeFixture(Invitation latest, List<Invitation> ofUser) {
      this.latest = latest;
      this.ofUser = ofUser;
      Client client = mock(Client.class);
      when(client.getId()).thenReturn("client-1");
      when(obContext.getCurrentClient()).thenReturn(client);
      when(user.getClient()).thenReturn(client);
      when(user.getEmail()).thenReturn("User@Example.com");
      when(dal.get(User.class, "user-1")).thenReturn(user);
    }

    JSONObject run(boolean owner) throws Exception {
      try (MockedStatic<CompanyActionsFlag> flag = companyActions(companyActions);
          MockedStatic<OBDal> obDalMock = mockStatic(OBDal.class);
          MockedStatic<OwnerSupport> ownerMock = mockStatic(OwnerSupport.class);
          MockedStatic<CompanyInvitationDalHelper> dalHelperMock =
              mockStatic(CompanyInvitationDalHelper.class)) {
        obDalMock.when(OBDal::getInstance).thenReturn(dal);
        ownerMock.when(() -> OwnerSupport.isOwner("user-1")).thenReturn(owner);
        dalHelperMock.when(() -> CompanyInvitationDalHelper.findLatestInvitation("client-1",
            "user@example.com")).thenReturn(latest);
        dalHelperMock.when(() -> CompanyInvitationDalHelper.existsInvitationForUser("client-1",
            "user-1")).thenReturn(true);
        dalHelperMock.when(() -> CompanyInvitationDalHelper.findInvitationsForUser("client-1",
            "user-1")).thenReturn(ofUser);

        return new CompanyInvitationRevocation().revokeInvitation(obContext, "user-1");
      }
    }
  }

  @Test
  @DisplayName("an invitation link of a member who left resolves as closed")
  void resolveInvitationTreatsLeftAsClosed() throws Exception {
    Invitation invitation = openInvitation("LEFT");
    try (MockedStatic<OBContext> obContextMock = mockStatic(OBContext.class);
        MockedStatic<CompanyInvitationDalHelper> dalHelperMock =
            mockStatic(CompanyInvitationDalHelper.class)) {
      dalHelperMock.when(() -> CompanyInvitationDalHelper.findInvitationByTokenHash(anyString()))
          .thenReturn(invitation);

      JSONObject response = new CompanyInvitationService().resolveInvitation("invitation-token");

      assertEquals("EXPIRED_TOKEN", response.optString("code"));
    }
  }

  private static Account inviteeAccount() {
    Account account = mock(Account.class);
    when(account.getId()).thenReturn("account-1");
    when(account.getEmail()).thenReturn(INVITEE_EMAIL);
    return account;
  }

  private static Invitation openInvitation(String status) {
    Invitation invitation = mock(Invitation.class);
    when(invitation.getId()).thenReturn(INVITATION_ID);
    when(invitation.isActive()).thenReturn(true);
    when(invitation.getStatus()).thenReturn(status);
    when(invitation.getExpiresAt()).thenReturn(new Date(System.currentTimeMillis() + 86_400_000L));
    when(invitation.getEmail()).thenReturn(INVITEE_EMAIL);
    Client client = mock(Client.class);
    when(client.getId()).thenReturn("client-1");
    when(client.getName()).thenReturn("Acme");
    when(invitation.getClient()).thenReturn(client);
    return invitation;
  }

  private static CompanyInvitationAnswers newAnswers() {
    return new CompanyInvitationAnswers(new CompanyInvitationService());
  }

  private JSONObject runAnswer(Invitation invitation, boolean accept, Account account)
      throws Exception {
    return runAnswer(invitation, accept, account, null, null);
  }

  /**
   * Runs an in-app answer with {@code invitation} as what the id resolves to ({@code null}: no
   * row). {@code ownerUserId} is reported as the company owner; {@code joinedUserId} as a user
   * with an earlier accepted invitation.
   */
  private JSONObject runAnswer(Invitation invitation, boolean accept, Account account,
      String ownerUserId, String joinedUserId) throws Exception {
    OBDal dal = mock(OBDal.class);
    when(dal.get(Invitation.class, INVITATION_ID)).thenReturn(invitation);
    try (MockedStatic<OBContext> obContextMock = mockStatic(OBContext.class);
        MockedStatic<OBDal> obDalMock = mockStatic(OBDal.class);
        MockedStatic<OwnerSupport> ownerMock = mockStatic(OwnerSupport.class);
        MockedStatic<CompanyInvitationDalHelper> dalHelperMock =
            mockStatic(CompanyInvitationDalHelper.class);
        MockedStatic<EtendoGoJwtDalHelper> jwtHelperMock =
            mockStatic(EtendoGoJwtDalHelper.class)) {
      obDalMock.when(OBDal::getInstance).thenReturn(dal);
      if (ownerUserId != null) {
        ownerMock.when(() -> OwnerSupport.isOwner(ownerUserId)).thenReturn(true);
      }
      if (joinedUserId != null) {
        dalHelperMock.when(() -> CompanyInvitationDalHelper.existsAcceptedInvitation("client-1",
            joinedUserId, INVITEE_EMAIL)).thenReturn(true);
      }
      jwtHelperMock.when(() -> EtendoGoJwtDalHelper.findActiveAccountByEmail(INVITEE_EMAIL))
          .thenReturn(account);

      CompanyInvitationAnswers answers = newAnswers();
      return accept ? answers.accept(INVITATION_ID, account)
          : answers.decline(INVITATION_ID, account);
    }
  }
}
