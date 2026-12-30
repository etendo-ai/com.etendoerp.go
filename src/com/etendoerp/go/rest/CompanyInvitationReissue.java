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

import static com.etendoerp.go.rest.CompanyInvitationService.STATUS_EXPIRED;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.service.OBDal;

import com.etendoerp.go.rest.CompanyInvitationService.InvitationOperation;
import com.etendoerp.go.roles.RoleWriteConflicts;
import com.etendoerp.go.schemaforge.data.Invitation;

/**
 * Keeps a single open invitation per user when one is issued again (ETP-6973). Split from
 * {@link CompanyInvitationService}, which owns the invitation flows.
 */
final class CompanyInvitationReissue {

  private static final Logger log = LogManager.getLogger(CompanyInvitationReissue.class);

  private CompanyInvitationReissue() {
  }

  /** An expired row keeps its PENDING/SENT status, and with it the open-invitation unique index. */
  static void closeExpired(String clientId, String email) {
    Invitation open = CompanyInvitationDalHelper.findOpenInvitation(clientId, email);
    if (open == null || !STATUS_EXPIRED.equals(CompanyInvitationStatus.effective(open))) {
      return;
    }
    open.setStatus(STATUS_EXPIRED);
    OBDal.getInstance().save(open);
    // Hibernate runs inserts before updates, so the index must be freed in its own flush.
    OBDal.getInstance().flush();
  }

  /**
   * Answers 409 when another request issued an invitation for the same user first. Not for the
   * user window's post-hooks: they swallow the error, so nobody would get the 409.
   */
  static JSONObject rejectingConcurrent(InvitationOperation operation) throws JSONException {
    try {
      return operation.execute();
    } catch (RuntimeException e) {
      if (!RoleWriteConflicts.isConcurrencyFailure(e)) {
        throw e;
      }
      // No throwable: its message carries the full INSERT, with the email and the token hash.
      log.warn("Concurrent company invitation rejected");
      OBDal.getInstance().rollbackAndClose();
      return CompanyInvitationService.errorResponse(409, "INVITATION_RESEND_CONFLICT",
          "Another invitation for this user is being sent; refresh and try again");
    }
  }
}
