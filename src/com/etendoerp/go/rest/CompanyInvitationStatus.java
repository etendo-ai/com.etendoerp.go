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

import java.util.Date;

import com.etendoerp.go.schemaforge.data.Invitation;

/**
 * What the stored status of an invitation means at the time it is read. Split from
 * {@link CompanyInvitationService}, which owns the invitation flows.
 */
final class CompanyInvitationStatus {

  private CompanyInvitationStatus() {
  }

  /**
   * Returns {@code invitation}'s status as it should be OBSERVED, without requiring a
   * scheduled sweep to have already flipped the stored {@code STATUS} column (ETP-4830). {@code
   * EXPIRED} is only stored when the invitation is reissued (ETP-6973); until then a {@code
   * PENDING}/{@code SENT} row stays that way in the DB past its deadline, even though {@link
   * #isClosed} already correctly rejects an accept attempt against it via the same
   * {@code expiresAt} check. Computing this at read time (instead of a batch job) means there is
   * no missed-sweep window where the exposed status lags reality.
   */
  static String effective(Invitation invitation) {
    String status = invitation.getStatus();
    boolean pendingOrSent = STATUS_PENDING.equalsIgnoreCase(status)
        || STATUS_SENT.equalsIgnoreCase(status);
    if (pendingOrSent && invitation.getExpiresAt() != null
        && invitation.getExpiresAt().before(new Date())) {
      return STATUS_EXPIRED;
    }
    return status;
  }

  /** Whether the invitation can no longer be answered: withdrawn, answered or past its deadline. */
  static boolean isClosed(Invitation invitation) {
    return STATUS_REVOKED.equalsIgnoreCase(invitation.getStatus())
        || STATUS_EXPIRED.equalsIgnoreCase(invitation.getStatus())
        || STATUS_DECLINED.equalsIgnoreCase(invitation.getStatus())
        || STATUS_LEFT.equalsIgnoreCase(invitation.getStatus())
        || (invitation.getExpiresAt() != null && invitation.getExpiresAt().before(new Date()));
  }

  /** An invitation the invitee has not answered yet, expired or not. */
  static boolean isUnanswered(String status) {
    return STATUS_PENDING.equalsIgnoreCase(status) || STATUS_SENT.equalsIgnoreCase(status)
        || STATUS_DELIVERY_FAILED.equalsIgnoreCase(status)
        || STATUS_EXPIRED.equalsIgnoreCase(status);
  }
}
