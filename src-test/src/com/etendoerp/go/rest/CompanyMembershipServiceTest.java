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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.dal.service.OBQuery;
import org.openbravo.model.ad.access.User;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.common.enterprise.Organization;

import com.etendoerp.go.hubspot.HubSpotOutbox;
import com.etendoerp.go.schemaforge.data.Account;
import com.etendoerp.go.schemaforge.data.Invitation;
import com.etendoerp.go.schemaforge.util.OwnerSupport;
import com.etendoerp.go.supportaccess.SupportAccessGuard;

/**
 * ETP-6733 — renaming and leaving a company from "Mis empresas".
 *
 * @covers com.etendoerp.go.rest.CompanyMembershipService
 */
class CompanyMembershipServiceTest {

  private static final String EMAIL = "member@example.com";
  private static final String CLIENT_ID = "client-1";
  private static final String USER_ID = "user-1";
  private static final String OLD_NAME = "Acme";

  private MockedStatic<OBContext> obContextMock;
  private MockedStatic<OBDal> obDalMock;
  private MockedStatic<OwnerSupport> ownerMock;
  private MockedStatic<EtendoGoJwtDalHelper> jwtHelperMock;
  private MockedStatic<CompanyInvitationDalHelper> invitationHelperMock;
  private MockedStatic<SupportAccessGuard> supportMock;
  private MockedStatic<HubSpotOutbox> hubSpotMock;
  private OBDal dal;
  private Account account;
  private Client client;
  private User member;
  private Organization org;
  private final CompanyMembershipService service = new CompanyMembershipService();

  @BeforeEach
  void setUp() {
    obContextMock = mockStatic(OBContext.class);
    obDalMock = mockStatic(OBDal.class);
    ownerMock = mockStatic(OwnerSupport.class);
    jwtHelperMock = mockStatic(EtendoGoJwtDalHelper.class);
    invitationHelperMock = mockStatic(CompanyInvitationDalHelper.class);
    supportMock = mockStatic(SupportAccessGuard.class);
    hubSpotMock = mockStatic(HubSpotOutbox.class);
    dal = mock(OBDal.class);
    obDalMock.when(OBDal::getInstance).thenReturn(dal);

    account = mock(Account.class);
    when(account.getEmail()).thenReturn(EMAIL);
    when(account.getId()).thenReturn("account-1");
    client = mock(Client.class);
    when(client.getId()).thenReturn(CLIENT_ID);
    when(client.getName()).thenReturn(OLD_NAME);
    when(client.getDescription()).thenReturn(OLD_NAME);
    member = mock(User.class);
    when(member.getId()).thenReturn(USER_ID);
    when(member.getClient()).thenReturn(client);
    org = mock(Organization.class);
    when(org.getName()).thenReturn(OLD_NAME);
    jwtHelperMock.when(() -> EtendoGoJwtDalHelper.findEnvironmentUsersByAccountEmail(EMAIL))
        .thenReturn(Collections.singletonList(member));
    jwtHelperMock.when(() -> EtendoGoJwtDalHelper.findFirstOrganization(CLIENT_ID))
        .thenReturn(org);
  }

  @AfterEach
  void tearDown() {
    hubSpotMock.close();
    supportMock.close();
    invitationHelperMock.close();
    jwtHelperMock.close();
    ownerMock.close();
    obDalMock.close();
    obContextMock.close();
  }

  private void givenOwner(boolean owner) {
    ownerMock.when(() -> OwnerSupport.isOwner(USER_ID)).thenReturn(owner);
  }

  @SuppressWarnings("unchecked")
  private void givenNameTaken(boolean taken) {
    OBQuery<Client> query = mock(OBQuery.class);
    when(dal.createQuery(eq(Client.class), anyString())).thenReturn(query);
    when(query.list()).thenReturn(taken ? Collections.singletonList(mock(Client.class))
        : Collections.emptyList());
  }

  @Nested
  @DisplayName("shared checks")
  class SharedChecks {

    @Test
    @DisplayName("no account is 401, a blank company id is 400")
    void authenticationAndId() throws Exception {
      assertEquals(401, service.renameCompany(CLIENT_ID, "New", null).optInt("httpStatus"));
      assertEquals("MISSING_CLIENT_ID",
          service.leaveCompany(" ", account).optString("code"));
    }

    @Test
    @DisplayName("the support account is refused")
    void supportAccount() throws Exception {
      supportMock.when(() -> SupportAccessGuard.isSupportAccount(account)).thenReturn(true);

      assertEquals(403, service.leaveCompany(CLIENT_ID, account).optInt("httpStatus"));
      assertEquals(403, service.renameCompany(CLIENT_ID, "New", account).optInt("httpStatus"));
    }

    @Test
    @DisplayName("a company that is not one of the account's is 404")
    void foreignCompany() throws Exception {
      JSONObject rename = service.renameCompany("other-client", "New", account);
      JSONObject leave = service.leaveCompany("other-client", account);

      assertEquals("COMPANY_NOT_FOUND", rename.optString("code"));
      assertEquals("COMPANY_NOT_FOUND", leave.optString("code"));
      verify(dal, never()).commitAndClose();
    }
  }

  @Nested
  @DisplayName("renameCompany")
  class RenameCompany {

    @Test
    @DisplayName("renames the client, its description and the main org, not the legal name")
    void renamesClientAndOrg() throws Exception {
      givenOwner(true);
      givenNameTaken(false);

      JSONObject result = service.renameCompany(CLIENT_ID, "  Acme Labs  ", account);

      assertEquals("success", result.getString("status"));
      assertEquals("Acme Labs", result.getString("clientName"));
      verify(client).setName("Acme Labs");
      verify(client).setDescription("Acme Labs");
      verify(org).setName("Acme Labs");
      verify(org, never()).setSocialName(anyString());
      verify(dal).commitAndClose();
      hubSpotMock.verify(() -> HubSpotOutbox.companyRenamed("account-1", CLIENT_ID, OLD_NAME,
          "Acme Labs"));
    }

    @Test
    @DisplayName("keeps an org name that no longer repeats the company name")
    void keepsCustomOrgName() throws Exception {
      givenOwner(true);
      givenNameTaken(false);
      when(org.getName()).thenReturn("Acme Spain");

      service.renameCompany(CLIENT_ID, "Acme Labs", account);

      verify(org, never()).setName(anyString());
    }

    @Test
    @DisplayName("only the owner can rename")
    void notOwner() throws Exception {
      givenOwner(false);

      JSONObject result = service.renameCompany(CLIENT_ID, "Acme Labs", account);

      assertEquals("NOT_COMPANY_OWNER", result.optString("code"));
      assertEquals(403, result.optInt("httpStatus"));
      verify(client, never()).setName(anyString());
      hubSpotMock.verifyNoInteractions();
    }

    @Test
    @DisplayName("a blank or too long name is refused before any lookup")
    void invalidNames() throws Exception {
      assertEquals("COMPANY_NAME_REQUIRED",
          service.renameCompany(CLIENT_ID, "   ", account).optString("code"));
      assertEquals("COMPANY_NAME_TOO_LONG",
          service.renameCompany(CLIENT_ID, "x".repeat(61), account).optString("code"));
      jwtHelperMock.verify(
          () -> EtendoGoJwtDalHelper.findEnvironmentUsersByAccountEmail(anyString()), never());
    }

    @Test
    @DisplayName("a name another company already has is 409")
    void nameInUse() throws Exception {
      givenOwner(true);
      givenNameTaken(true);

      JSONObject result = service.renameCompany(CLIENT_ID, "Taken", account);

      assertEquals("CLIENT_NAME_IN_USE", result.optString("code"));
      assertEquals(409, result.optInt("httpStatus"));
      verify(client, never()).setName(anyString());
    }

    @Test
    @DisplayName("the same name answers success without writing")
    void sameName() throws Exception {
      givenOwner(true);

      JSONObject result = service.renameCompany(CLIENT_ID, OLD_NAME, account);

      assertFalse(result.optBoolean("error"));
      verify(client, never()).setName(anyString());
      verify(dal, never()).commitAndClose();
    }
  }

  @Nested
  @DisplayName("leaveCompany")
  class LeaveCompany {

    @Test
    @DisplayName("deactivates the member and marks the accepted invitation LEFT")
    void leaves() throws Exception {
      givenOwner(false);
      ownerMock.when(() -> OwnerSupport.clientHasOwner(CLIENT_ID)).thenReturn(true);
      Invitation accepted = mock(Invitation.class);
      when(accepted.getStatus()).thenReturn("ACCEPTED");
      Invitation revoked = mock(Invitation.class);
      when(revoked.getStatus()).thenReturn("REVOKED");
      List<Invitation> invitations = Arrays.asList(accepted, revoked);
      invitationHelperMock.when(
          () -> CompanyInvitationDalHelper.findInvitationsForUser(CLIENT_ID, USER_ID))
          .thenReturn(invitations);

      JSONObject result = service.leaveCompany(CLIENT_ID, account);

      assertEquals("success", result.getString("status"));
      assertEquals(OLD_NAME, result.getString("clientName"));
      verify(member).setActive(false);
      verify(accepted).setStatus("LEFT");
      verify(revoked, never()).setStatus(anyString());
      verify(dal).commitAndClose();
    }

    @Test
    @DisplayName("the owner cannot leave")
    void ownerCannotLeave() throws Exception {
      givenOwner(true);

      JSONObject result = service.leaveCompany(CLIENT_ID, account);

      assertEquals("OWNER_CANNOT_LEAVE", result.optString("code"));
      verify(member, never()).setActive(false);
    }

    @Test
    @DisplayName("a legacy company with no owner on record cannot be left")
    void ownerUnknown() throws Exception {
      givenOwner(false);
      ownerMock.when(() -> OwnerSupport.clientHasOwner(CLIENT_ID)).thenReturn(false);

      JSONObject result = service.leaveCompany(CLIENT_ID, account);

      assertEquals("COMPANY_OWNER_UNKNOWN", result.optString("code"));
      assertEquals(409, result.optInt("httpStatus"));
      verify(member, never()).setActive(false);
    }
  }
}
