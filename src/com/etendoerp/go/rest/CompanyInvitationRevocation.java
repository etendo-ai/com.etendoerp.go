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

import static com.etendoerp.go.rest.CompanyInvitationService.FIELD_EMAIL;
import static com.etendoerp.go.rest.CompanyInvitationService.FIELD_INVITATION;
import static com.etendoerp.go.rest.CompanyInvitationService.FIELD_MESSAGE;
import static com.etendoerp.go.rest.CompanyInvitationService.FIELD_STATUS;
import static com.etendoerp.go.rest.CompanyInvitationService.FIELD_SUCCESS;
import static com.etendoerp.go.rest.CompanyInvitationService.STATUS_REVOKED;
import static com.etendoerp.go.rest.CompanyInvitationService.errorResponse;
import static com.etendoerp.go.rest.CompanyInvitationService.rejectInviter;
import static com.etendoerp.go.rest.CompanyInvitationService.resolveInviterFromContext;

import java.util.Locale;

import org.apache.commons.lang3.StringUtils;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.access.User;

import com.etendoerp.go.schemaforge.data.Invitation;
import com.etendoerp.go.schemaforge.util.OwnerSupport;

/**
 * ETP-6733 — "Revoke invitation" of the Users window. Split from
 * {@link CompanyInvitationService}, which owns the invitation flows.
 */
public class CompanyInvitationRevocation {

  /**
   * ETP-6733 — the owner (or an admin) withdraws an invitation the invitee has not answered: every
   * open invitation of the user ({@code PENDING}, {@code SENT}, {@code DELIVERY_FAILED}, expired or
   * not) becomes {@code REVOKED}, and the invited user is switched off. The seat it held is free at
   * once, the invitation's link stops working, and it leaves the invitee's "Mis empresas". An
   * accepted invitation is not revoked: that member is switched off in the Users window. Inviting
   * the user again is the same as after a decline: switch it back on, then resend.
   *
   * @param obContext the caller's context, which names the company
   * @param userId    the invited {@code AD_User_ID}
   * @return {@code {status: success, invitation}} or an error response
   * @throws JSONException when the response cannot be serialized
   */
  public JSONObject revokeInvitation(OBContext obContext, String userId) throws JSONException {
    CompanyInvitationService.InviterContext inviter = resolveInviterFromContext(obContext);
    JSONObject inviterError = rejectInviter(inviter);
    if (inviterError != null) {
      return inviterError;
    }
    if (!CompanyActionsFlag.isEnabledForCurrentUser()) {
      return errorResponse(403, CompanyActionsFlag.CODE_FEATURE_DISABLED,
          CompanyActionsFlag.MESSAGE_DISABLED);
    }
    if (StringUtils.isBlank(userId)) {
      return errorResponse(400, "MISSING_USER_ID", "AD_User_ID is required");
    }
    User invitedUser = OBDal.getInstance().get(User.class, userId);
    if (invitedUser == null || invitedUser.getClient() == null
        || !inviter.client.getId().equals(invitedUser.getClient().getId())) {
      return errorResponse(404, "USER_NOT_FOUND", "User not found for this client");
    }
    if (OwnerSupport.isOwner(userId)) {
      return errorResponse(409, "OWNER_NOT_REVOCABLE", "The owner has no invitation to revoke");
    }
    String email = StringUtils.trimToEmpty(invitedUser.getEmail()).toLowerCase(Locale.ROOT);
    Invitation latest = email.isEmpty() ? null
        : CompanyInvitationDalHelper.findLatestInvitation(inviter.client.getId(), email);
    if (latest == null
        || !CompanyInvitationDalHelper.existsInvitationForUser(inviter.client.getId(), userId)) {
      return errorResponse(400, "NO_INVITATION_TO_REVOKE",
          "No invitation has ever been sent to this user");
    }
    String status = CompanyInvitationStatus.effective(latest);
    if (!CompanyInvitationStatus.isUnanswered(status)) {
      return errorResponse(409, "INVITATION_NOT_REVOCABLE",
          "Invitation status '" + status + "' cannot be revoked");
    }
    for (Invitation invitation : CompanyInvitationDalHelper.findInvitationsForUser(
        inviter.client.getId(), userId)) {
      if (CompanyInvitationStatus.isUnanswered(invitation.getStatus())) {
        invitation.setStatus(STATUS_REVOKED);
        OBDal.getInstance().save(invitation);
      }
    }
    invitedUser.setActive(false);
    OBDal.getInstance().save(invitedUser);
    OBDal.getInstance().flush();
    OBDal.getInstance().commitAndClose();

    JSONObject result = new JSONObject();
    result.put(FIELD_STATUS, FIELD_SUCCESS);
    result.put(FIELD_MESSAGE, "Invitation revoked");
    result.put(FIELD_INVITATION,
        new JSONObject().put(FIELD_EMAIL, email).put(FIELD_STATUS, STATUS_REVOKED));
    return result;
  }
}
