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
package com.etendoerp.go.schemaforge.webhooks;

import java.util.Map;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.model.ad.access.Role;

import com.etendoerp.go.rest.CompanyInvitationRevocation;
import com.etendoerp.go.schemaforge.util.NeoAccessHelper;
import com.etendoerp.webhookevents.services.BaseWebhookService;

/**
 * ETP-6733 — admin-triggered "Revoke invitation" webhook, backing the action of the same name on
 * the {@code user} window's detail header. Withdraws the invitation the user has not answered and
 * switches the user off, freeing its seat; see {@link CompanyInvitationRevocation#revokeInvitation}
 * for the rules. This class only marshals the parameter and gates access, like
 * {@link SFResendInvitation}.
 *
 * <p><b>Reached through the NEO pseudo-spec bridge</b> ({@code docs/neo-headless.md} §4.10–4.11).
 * The admin/client-admin role check in {@link #get} is the access boundary;
 * {@link CompanyInvitationRevocation#revokeInvitation} also scopes the user to the caller's client.
 *
 * <p><b>Endpoint:</b> {@code GET /sws/neo/revokeinvitation?AdUserId=...}, a write reached as
 * {@code GET} like every other configuration webhook on this bridge.
 *
 * <pre>{@code
 * // success:
 * {"status": "success", "invitation": {"email": "...", "status": "REVOKED"}}
 * // refusal (still HTTP 200):
 * {"error": true, "code": "...", "message": "...", "httpStatus": 409}
 * }</pre>
 */
public class SFRevokeInvitation extends BaseWebhookService {

  private static final Logger log = LogManager.getLogger(SFRevokeInvitation.class);

  private static final String PARAM_AD_USER_ID = "AdUserId";

  private static final String RESPONSE_VAR_RESULT = "result";
  private static final String FIELD_ERROR = "error";
  private static final String FIELD_MESSAGE = "message";

  private final CompanyInvitationRevocation revocation;

  /**
   * No-arg constructor the webhook engine actually instantiates in production; delegates to the
   * package-private constructor below with a real {@link CompanyInvitationRevocation} so tests can
   * inject a mock instead.
   */
  public SFRevokeInvitation() {
    this(new CompanyInvitationRevocation());
  }

  SFRevokeInvitation(CompanyInvitationRevocation revocation) {
    this.revocation = revocation;
  }

  @Override
  public void get(Map<String, String> parameter, Map<String, String> responseVars) {
    Role currentRole = NeoAccessHelper.resolveCurrentRole();
    if (currentRole == null || !NeoAccessHelper.isAdminOrClientAdmin(currentRole)) {
      responseVars.put(RESPONSE_VAR_RESULT, denied().toString());
      return;
    }

    String userId = StringUtils.trimToEmpty(parameter.get(PARAM_AD_USER_ID));
    try {
      OBContext obContext = OBContext.getOBContext();
      JSONObject result = revocation.revokeInvitation(obContext, userId);
      responseVars.put(RESPONSE_VAR_RESULT, result.toString());
    } catch (JSONException e) {
      log.error("Error building SFRevokeInvitation response for AdUserId {}", userId, e);
      responseVars.put(FIELD_ERROR, e.getMessage());
    } catch (RuntimeException e) {
      log.error("Unexpected error in SFRevokeInvitation for AdUserId {}", userId, e);
      responseVars.put(FIELD_ERROR, e.getMessage());
    }
  }

  private JSONObject denied() {
    try {
      JSONObject result = new JSONObject();
      result.put(FIELD_ERROR, true);
      result.put(FIELD_MESSAGE, "Not authorized");
      return result;
    } catch (JSONException e) {
      throw new IllegalStateException("Unable to build denied result", e);
    }
  }
}
