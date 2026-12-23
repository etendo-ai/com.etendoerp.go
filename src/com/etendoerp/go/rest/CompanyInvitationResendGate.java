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

import static com.etendoerp.go.rest.CompanyInvitationService.STATUS_DECLINED;
import static com.etendoerp.go.rest.CompanyInvitationService.STATUS_DELIVERY_FAILED;
import static com.etendoerp.go.rest.CompanyInvitationService.STATUS_EXPIRED;
import static com.etendoerp.go.rest.CompanyInvitationService.STATUS_LEFT;
import static com.etendoerp.go.rest.CompanyInvitationService.STATUS_PENDING;
import static com.etendoerp.go.rest.CompanyInvitationService.STATUS_REVOKED;
import static com.etendoerp.go.rest.CompanyInvitationService.STATUS_SENT;
import static com.etendoerp.go.rest.CompanyInvitationService.errorResponse;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.model.ad.access.User;

import com.etendoerp.go.usage.quota.SeatQuotaGuard;

/**
 * ETP-6733 — which invitations an admin may send again, and what has to happen first. Split from
 * {@link CompanyInvitationService#resendInvitation}, which issues the fresh invitation.
 */
final class CompanyInvitationResendGate {

  private static final Logger log = LogManager.getLogger(CompanyInvitationResendGate.class);

  private CompanyInvitationResendGate() {
  }

  /**
   * Decides whether an invitation in {@code status} may be issued again.
   *
   * @param status      the observed status of the user's latest invitation
   * @param invitedUser the invited user
   * @param clientId    the inviting company
   * @return the refusal, or {@code null} when a fresh invitation may be sent
   * @throws JSONException when the refusal cannot be serialized
   */
  static JSONObject refusal(String status, User invitedUser, String clientId)
      throws JSONException {
    if (!isResendable(status)) {
      return errorResponse(400, "INVITATION_NOT_RESENDABLE",
          "Invitation status '" + status + "' cannot be resent");
    }
    // Declining, leaving and being revoked deactivate the invited user, and accepting requires an
    // active one. The resend does not reactivate it on its own: the admin turns the user back on
    // first, and only then can a fresh invitation be accepted.
    if (StringUtils.equalsAnyIgnoreCase(status, STATUS_DECLINED, STATUS_LEFT, STATUS_REVOKED)
        && !Boolean.TRUE.equals(invitedUser.isActive())) {
      return errorResponse(409, "INVITED_USER_INACTIVE",
          "Activate the user before inviting them again");
    }
    // A user whose invitations were all revoked holds no seat, so switching it back on was not
    // checked against the plan (SeatQuotaGuard#refusalForReactivation): the fresh invitation is
    // what takes the seat again, and it is checked here.
    return STATUS_REVOKED.equalsIgnoreCase(status) ? refuseOverSeatQuota(clientId) : null;
  }

  /**
   * Resending a revoked invitation belongs to "Revoke invitation", behind the company-actions
   * flag; off, a revoked invitation stays closed as before.
   */
  private static boolean isResendable(String status) {
    return StringUtils.equalsAnyIgnoreCase(status, STATUS_PENDING, STATUS_SENT, STATUS_EXPIRED,
        STATUS_DELIVERY_FAILED, STATUS_DECLINED, STATUS_LEFT)
        || (STATUS_REVOKED.equalsIgnoreCase(status)
            && CompanyActionsFlag.isEnabledForCurrentUser());
  }

  /**
   * The 403 {@code QUOTA_EXCEEDED} when the client has no free seat, the 500
   * {@code QUOTA_CHECK_FAILED} when the check itself failed (fail closed, like the Users window's
   * create path), or null when a seat is free.
   */
  private static JSONObject refuseOverSeatQuota(String clientId) throws JSONException {
    try {
      if (SeatQuotaGuard.refusalForNewSeat(clientId).isPresent()) {
        return errorResponse(403, "QUOTA_EXCEEDED",
            "The plan has no free user seat for a new invitation");
      }
      return null;
    } catch (RuntimeException e) {
      log.error("Seat quota check failed for client {}", clientId, e);
      return errorResponse(500, "QUOTA_CHECK_FAILED", "Could not check the plan's user seats");
    }
  }
}
