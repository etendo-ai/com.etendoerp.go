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

import static com.etendoerp.go.rest.CompanyInvitationService.FIELD_CLIENT_NAME;
import static com.etendoerp.go.rest.CompanyInvitationService.FIELD_MESSAGE;
import static com.etendoerp.go.rest.CompanyInvitationService.FIELD_STATUS;
import static com.etendoerp.go.rest.CompanyInvitationService.FIELD_SUCCESS;
import static com.etendoerp.go.rest.CompanyInvitationService.STATUS_ACCEPTED;
import static com.etendoerp.go.rest.CompanyInvitationService.STATUS_DECLINED;
import static com.etendoerp.go.rest.CompanyInvitationService.errorResponse;
import static com.etendoerp.go.rest.CompanyInvitationService.companyName;
import static com.etendoerp.go.rest.CompanyInvitationService.withAdminMode;

import org.apache.commons.lang3.StringUtils;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.access.User;

import com.etendoerp.go.schemaforge.data.Account;
import com.etendoerp.go.schemaforge.data.Invitation;
import com.etendoerp.go.schemaforge.util.OwnerSupport;
import com.etendoerp.go.supportaccess.SupportAccessGuard;

/**
 * ETP-6733 — the invitee's answers from "Mis empresas", without the email link. Split from
 * {@link CompanyInvitationService}, which owns the acceptance both paths share.
 */
class CompanyInvitationAnswers {

  private final CompanyInvitationService invitationService;

  CompanyInvitationAnswers(CompanyInvitationService invitationService) {
    this.invitationService = invitationService;
  }

  /**
   * ETP-6733 — accepts, from "Mis empresas", an invitation addressed to the signed-in account,
   * without the email link. The list cannot hand out the raw token (only its hash is stored), so
   * the invitation is named by id and tied to the caller by its email instead: an id that is not
   * the caller's answers exactly like one that does not exist, so ids cannot be probed.
   *
   * @param invitationId the {@code ETGO_INVITATION_ID}, as {@code /company-invitations/mine}
   *     lists it
   * @param authenticatedAccount the caller's already-resolved Etendo Go account
   * @return response JSON, same shape as
   *     {@link CompanyInvitationService#acceptExistingAccount}
   * @throws JSONException when the response cannot be serialized
   */
  JSONObject accept(String invitationId, Account authenticatedAccount) throws JSONException {
    JSONObject rejection = rejectAnswer(invitationId, authenticatedAccount);
    if (rejection != null) {
      return rejection;
    }
    return withAdminMode(() -> {
      Invitation invitation = findOwnInvitation(invitationId, authenticatedAccount);
      if (invitation == null) {
        return invitationNotFound();
      }
      return invitationService.acceptInvitation(invitation, authenticatedAccount);
    });
  }

  /**
   * ETP-6733 — declines, from "Mis empresas", an invitation addressed to the signed-in account.
   * The invitation becomes {@code DECLINED} (its email link stops working) and the inactive
   * {@code AD_User} it was created for stops showing as a live member or taking a seat: the user is
   * deactivated unless it is the company's owner or already joined through another invitation.
   * Declining twice answers success again; declining an accepted, expired or revoked invitation is
   * refused.
   *
   * @param invitationId the {@code ETGO_INVITATION_ID}, as {@code /company-invitations/mine}
   *     lists it
   * @param authenticatedAccount the caller's already-resolved Etendo Go account
   * @return response JSON with {@code status: success} and the company name, or an error
   * @throws JSONException when the response cannot be serialized
   */
  JSONObject decline(String invitationId, Account authenticatedAccount) throws JSONException {
    JSONObject rejection = rejectAnswer(invitationId, authenticatedAccount);
    if (rejection != null) {
      return rejection;
    }
    return withAdminMode(() -> {
      Invitation invitation = findOwnInvitation(invitationId, authenticatedAccount);
      if (invitation == null) {
        return invitationNotFound();
      }
      return declineInvitation(invitation);
    });
  }

  private static JSONObject declineInvitation(Invitation invitation) throws JSONException {
    String companyName = companyName(invitation);
    if (STATUS_ACCEPTED.equalsIgnoreCase(invitation.getStatus())) {
      return errorResponse(409, "INVITATION_ALREADY_ACCEPTED",
          "This invitation was already accepted");
    }
    if (!STATUS_DECLINED.equalsIgnoreCase(invitation.getStatus())) {
      if (CompanyInvitationStatus.isClosed(invitation)) {
        return errorResponse(400, "INVITATION_CLOSED",
            "This invitation has expired or has been revoked");
      }
      invitation.setStatus(STATUS_DECLINED);
      OBDal.getInstance().save(invitation);
      deactivateDeclinedUser(invitation);
      OBDal.getInstance().flush();
      OBDal.getInstance().commitAndClose();
    }

    JSONObject result = new JSONObject();
    result.put(FIELD_STATUS, FIELD_SUCCESS);
    result.put(FIELD_MESSAGE, "Invitation declined");
    result.put(FIELD_CLIENT_NAME, companyName);
    return result;
  }

  /**
   * Deactivates the {@code AD_User} a declined invitation was issued to, so the inviting company
   * does not keep a member nobody will ever use (nor count it as a seat). Never touches the
   * company's owner, nor a user that already joined through an earlier accepted invitation: for
   * those the decline only closes this invitation.
   */
  private static void deactivateDeclinedUser(Invitation invitation) {
    User user = invitation.getUser();
    if (user == null || !Boolean.TRUE.equals(user.isActive()) || invitation.getClient() == null) {
      return;
    }
    if (OwnerSupport.isOwner(user.getId())
        || CompanyInvitationDalHelper.existsAcceptedInvitation(invitation.getClient().getId(),
            user.getId(), StringUtils.defaultString(invitation.getEmail()))) {
      return;
    }
    user.setActive(false);
    OBDal.getInstance().save(user);
  }

  /** The checks both in-app answers share, before any lookup; {@code null} when they pass. */
  private static JSONObject rejectAnswer(String invitationId, Account authenticatedAccount)
      throws JSONException {
    if (authenticatedAccount == null || StringUtils.isBlank(authenticatedAccount.getEmail())) {
      return errorResponse(401, "AUTHENTICATION_REQUIRED", "Authentication required");
    }
    if (StringUtils.isBlank(invitationId)) {
      return errorResponse(400, "MISSING_INVITATION_ID", "Invitation id is required");
    }
    if (SupportAccessGuard.isSupportAccount(authenticatedAccount)) {
      // ETP-5351 (T5): the technical support account never joins a company.
      return errorResponse(403, SupportAccessGuard.ERROR_CODE_FORBIDDEN,
          SupportAccessGuard.MESSAGE_FORBIDDEN);
    }
    return null;
  }

  /**
   * The active invitation {@code invitationId} when it is addressed to {@code account}'s email, or
   * {@code null}: someone else's invitation and a missing one look the same to the caller.
   */
  private static Invitation findOwnInvitation(String invitationId, Account account) {
    Invitation invitation = OBDal.getInstance().get(Invitation.class, invitationId.trim());
    if (invitation == null || !Boolean.TRUE.equals(invitation.isActive())
        || !StringUtils.equalsIgnoreCase(StringUtils.trimToEmpty(invitation.getEmail()),
            account.getEmail().trim())) {
      return null;
    }
    return invitation;
  }

  private static JSONObject invitationNotFound() throws JSONException {
    return errorResponse(404, "INVITATION_NOT_FOUND", "Invitation not found");
  }
}
