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

import java.util.Locale;

import org.apache.commons.lang3.StringUtils;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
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
 * ETP-6733 — the per-company actions of "Mis empresas" that are not about invitations: the owner
 * renames a company, and a member who joined by invitation leaves one.
 *
 * <p>The company is always resolved through the signed-in account's own environment users
 * ({@link EtendoGoJwtDalHelper#findEnvironmentUsersByAccountEmail}), so another account's company
 * and one the account is only invited to (not yet accepted) both answer 404: company ids cannot be
 * probed.
 *
 * <p>Results follow the {@link CompanyInvitationService} convention: a success object, or one with
 * {@code error = true}, {@code code}, {@code message} and {@code httpStatus}.
 */
class CompanyMembershipService {

  /** Length of {@code AD_CLIENT.NAME}. */
  static final int MAX_COMPANY_NAME_LENGTH = 60;

  static final String CODE_AUTHENTICATION_REQUIRED = "AUTHENTICATION_REQUIRED";
  static final String CODE_MISSING_CLIENT_ID = "MISSING_CLIENT_ID";
  static final String CODE_COMPANY_NOT_FOUND = "COMPANY_NOT_FOUND";
  static final String CODE_NOT_COMPANY_OWNER = "NOT_COMPANY_OWNER";
  static final String CODE_COMPANY_NAME_REQUIRED = "COMPANY_NAME_REQUIRED";
  static final String CODE_COMPANY_NAME_TOO_LONG = "COMPANY_NAME_TOO_LONG";
  static final String CODE_CLIENT_NAME_IN_USE = "CLIENT_NAME_IN_USE";
  static final String CODE_OWNER_CANNOT_LEAVE = "OWNER_CANNOT_LEAVE";
  static final String CODE_COMPANY_OWNER_UNKNOWN = "COMPANY_OWNER_UNKNOWN";

  private static final String STATUS_ACCEPTED = "ACCEPTED";
  private static final String FIELD_STATUS = "status";
  private static final String FIELD_SUCCESS = "success";
  private static final String FIELD_ERROR = "error";
  private static final String FIELD_MESSAGE = "message";
  private static final String FIELD_HTTP_STATUS = "httpStatus";
  private static final String FIELD_CLIENT_ID = "clientId";
  private static final String FIELD_CLIENT_NAME = "clientName";

  @FunctionalInterface
  private interface Operation {
    JSONObject execute() throws JSONException;
  }

  /**
   * Renames a company the account owns. The {@code AD_Client} name changes, its description when
   * it still repeated the old name, and the main organization's name when it still repeated it.
   * The organization's legal name is fiscal data and is never touched, nor are the internal names
   * provisioning derived from the original name (admin role, trees, ledger). Nothing is sent to
   * Stripe or HubSpot: both track the company by id.
   *
   * @param clientId the company, as {@code /environments} lists it
   * @param requestedName the new name; trimmed, at most {@link #MAX_COMPANY_NAME_LENGTH}
   * @param account the signed-in account
   * @return the result object
   * @throws JSONException when the result cannot be built
   */
  JSONObject renameCompany(String clientId, String requestedName, Account account)
      throws JSONException {
    JSONObject rejection = rejectRequest(clientId, account);
    if (rejection != null) {
      return rejection;
    }
    String name = StringUtils.trimToEmpty(requestedName);
    if (name.isEmpty()) {
      return errorResponse(400, CODE_COMPANY_NAME_REQUIRED, "The company name is required");
    }
    if (name.length() > MAX_COMPANY_NAME_LENGTH) {
      return errorResponse(400, CODE_COMPANY_NAME_TOO_LONG,
          "The company name cannot exceed " + MAX_COMPANY_NAME_LENGTH + " characters");
    }
    return withAdminMode(() -> {
      User member = findAccountUser(clientId, account);
      if (member == null) {
        return companyNotFound();
      }
      if (!OwnerSupport.isOwner(member.getId())) {
        return errorResponse(403, CODE_NOT_COMPANY_OWNER,
            "Only the owner can rename the company");
      }
      Client client = member.getClient();
      String previousName = client.getName();
      if (!StringUtils.equals(previousName, name)) {
        if (isNameTakenByAnotherClient(client.getId(), name)) {
          return errorResponse(409, CODE_CLIENT_NAME_IN_USE, "That company name is not available");
        }
        applyName(client, previousName, name);
        OBDal.getInstance().flush();
        // The deal and company in HubSpot follow, in the same commit as the rename.
        HubSpotOutbox.companyRenamed(account.getId(), client.getId(), previousName, name);
        OBDal.getInstance().commitAndClose();
      }
      return success("Company renamed", clientId, name);
    });
  }

  /**
   * The account leaves a company it joined by invitation: its {@code AD_User} there is deactivated
   * (it stops being a member and frees its seat) and the accepted invitation becomes
   * {@code LEFT}. The owner can never leave, and neither can anyone in a legacy company with no
   * flagged owner, where nobody can tell the creator from a guest.
   *
   * @param clientId the company, as {@code /environments} lists it
   * @param account the signed-in account
   * @return the result object
   * @throws JSONException when the result cannot be built
   */
  JSONObject leaveCompany(String clientId, Account account) throws JSONException {
    JSONObject rejection = rejectRequest(clientId, account);
    if (rejection != null) {
      return rejection;
    }
    return withAdminMode(() -> {
      User member = findAccountUser(clientId, account);
      if (member == null) {
        return companyNotFound();
      }
      if (OwnerSupport.isOwner(member.getId())) {
        return errorResponse(403, CODE_OWNER_CANNOT_LEAVE, "The owner cannot leave the company");
      }
      String companyId = member.getClient().getId();
      if (!OwnerSupport.clientHasOwner(companyId)) {
        return errorResponse(409, CODE_COMPANY_OWNER_UNKNOWN,
            "This company has no owner on record, so it cannot be left from here");
      }
      String companyName = member.getClient().getName();
      member.setActive(false);
      OBDal.getInstance().save(member);
      for (Invitation invitation : CompanyInvitationDalHelper.findInvitationsForUser(companyId,
          member.getId())) {
        if (STATUS_ACCEPTED.equalsIgnoreCase(invitation.getStatus())) {
          invitation.setStatus(CompanyInvitationService.STATUS_LEFT);
          OBDal.getInstance().save(invitation);
        }
      }
      OBDal.getInstance().flush();
      OBDal.getInstance().commitAndClose();
      return success("Company left", clientId, companyName);
    });
  }

  private static void applyName(Client client, String previousName, String name) {
    client.setName(name);
    if (StringUtils.isBlank(client.getDescription())
        || StringUtils.equals(previousName, client.getDescription())) {
      client.setDescription(name);
    }
    OBDal.getInstance().save(client);
    Organization org = EtendoGoJwtDalHelper.findFirstOrganization(client.getId());
    if (org != null && StringUtils.equals(previousName, org.getName())) {
      org.setName(name);
      OBDal.getInstance().save(org);
    }
  }

  /** The account's member user in {@code clientId}, or {@code null}. */
  private static User findAccountUser(String clientId, Account account) {
    String id = clientId.trim();
    for (User user : EtendoGoJwtDalHelper.findEnvironmentUsersByAccountEmail(account.getEmail())) {
      if (user.getClient() != null && id.equals(user.getClient().getId())) {
        return user;
      }
    }
    return null;
  }

  /**
   * Whether another company already carries {@code name}, case ignored. Production holds
   * {@code AD_CLIENT.NAME} unique, so the rename would fail at commit anyway; answering it here
   * gives the user a clear message. Which company has the name is never revealed.
   */
  static boolean isNameTakenByAnotherClient(String clientId, String name) {
    OBQuery<Client> query = OBDal.getInstance().createQuery(Client.class,
        "as c where lower(c.name) = :name and c.id <> :clientId");
    query.setNamedParameter("name", name.toLowerCase(Locale.ROOT));
    query.setNamedParameter(FIELD_CLIENT_ID, clientId);
    query.setFilterOnReadableClients(false);
    query.setFilterOnReadableOrganization(false);
    query.setFilterOnActive(false);
    query.setMaxResult(1);
    return !query.list().isEmpty();
  }

  /** The checks every action shares, before any lookup; {@code null} when they pass. */
  private static JSONObject rejectRequest(String clientId, Account account) throws JSONException {
    if (account == null || StringUtils.isBlank(account.getEmail())) {
      return errorResponse(401, CODE_AUTHENTICATION_REQUIRED, "Authentication required");
    }
    if (StringUtils.isBlank(clientId)) {
      return errorResponse(400, CODE_MISSING_CLIENT_ID, "Company id is required");
    }
    if (SupportAccessGuard.isSupportAccount(account)) {
      // ETP-5351 (T5): the technical support account never manages a company's membership.
      return errorResponse(403, SupportAccessGuard.ERROR_CODE_FORBIDDEN,
          SupportAccessGuard.MESSAGE_FORBIDDEN);
    }
    return null;
  }

  private static JSONObject withAdminMode(Operation operation) throws JSONException {
    OBContext.setOBContext("0", "0", "0", "0");
    OBContext.setAdminMode(true);
    try {
      return operation.execute();
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  private static JSONObject companyNotFound() throws JSONException {
    return errorResponse(404, CODE_COMPANY_NOT_FOUND, "Company not found");
  }

  private static JSONObject success(String message, String clientId, String clientName)
      throws JSONException {
    JSONObject result = new JSONObject();
    result.put(FIELD_STATUS, FIELD_SUCCESS);
    result.put(FIELD_MESSAGE, message);
    result.put(FIELD_CLIENT_ID, clientId.trim());
    result.put(FIELD_CLIENT_NAME, clientName);
    return result;
  }

  private static JSONObject errorResponse(int status, String code, String message)
      throws JSONException {
    JSONObject json = new JSONObject();
    json.put(FIELD_ERROR, true);
    json.put("code", code);
    json.put(FIELD_MESSAGE, message);
    json.put(FIELD_HTTP_STATUS, status);
    return json;
  }
}
