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

package com.etendoerp.go.schemaforge.email;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.model.ad.access.User;

import com.etendoerp.go.payment.TenantPlanService;

/**
 * ETP-6784: the recipient rule of a trial (free-plan) tenant for document emails.
 *
 * <p>On a trial tenant, a caller can add only the document's contacts or its own address. The
 * allowed set is the business partner's contacts, the operator's own address and the base address
 * already on the record. One address outside it refuses the whole send, so nothing goes out
 * partially. Removals are not checked: they only narrow the list. The refusal names no address, so
 * it is not an oracle to learn which addresses are contacts. Paying tenants are not restricted.</p>
 *
 * <p>The data reads are instance methods so unit tests can run the rule without the DAL.</p>
 */
class TrialRecipientRestriction {

  /** {@code reasonCode} of a send refused because a recipient is not a contact (ETP-6784). */
  public static final String REASON_RECIPIENT_NOT_CONTACT = "RECIPIENT_NOT_CONTACT";

  private static final Logger log = LogManager.getLogger();

  /**
   * @param name the contract name, for the log
   * @param document the document being sent
   * @param edits the caller's recipient edits
   * @param baseTo the addresses already on the document
   * @return the rejection, or {@code null} when the edits may go on
   */
  EmailRecipientResolution refuseNonContacts(String name, EmailDocumentRecord document,
      EmailRecipientEdits edits, List<String> baseTo) {
    List<String> added = new ArrayList<>(edits.getToAdd());
    added.addAll(edits.getCcAdd());
    if (added.isEmpty() || !isRestricted(document.getClientId())) {
      return null;
    }
    Set<String> allowed = new HashSet<>(
        BusinessPartnerContactEmails.comparableKeys(contactEmails(document)));
    allowed.addAll(BusinessPartnerContactEmails.comparableKeys(baseTo));
    allowed.addAll(BusinessPartnerContactEmails.comparableKeys(
        Collections.singletonList(operatorEmail())));
    int refused = 0;
    for (String address : added) {
      if (!allowed.contains(BusinessPartnerContactEmails.key(address))) {
        refused++;
      }
    }
    if (refused == 0) {
      return null;
    }
    // follow-up: Alert on document email abuse signals. No address, subject or message in the log.
    log.warn("Document email refused: recipient not a contact (tenant={}, user={}, contract={},"
        + " count={})", document.getClientId(), currentUserId(), name, refused);
    JSONObject extra = new JSONObject();
    try {
      extra.put("reasonCode", REASON_RECIPIENT_NOT_CONTACT);
    } catch (JSONException e) {
      extra = null; // degrade to no extra rather than fail the rejection
    }
    // follow-up: Verify non-contact recipient addresses for trial tenants
    return EmailRecipientResolution.rejected(400,
        "Recipient is not a contact of the document's business partner", extra);
  }

  /**
   * Whether this tenant is on a trial (free) plan, so its recipients and daily volume are limited.
   *
   * <p>Fails closed: {@link TenantPlanService#resolvePlan} degrades to free when the plan cannot be
   * read.</p>
   *
   * @param clientId the document's tenant
   * @return {@code true} when the tenant is on the free plan
   */
  boolean isRestricted(String clientId) {
    return TenantPlanService.PLAN_FREE.equals(new TenantPlanService().resolvePlan(clientId));
  }

  /**
   * The addresses of the document's business partner: its own email and its active contacts.
   * Empty when they cannot be read, so the restriction then allows only the base address and the
   * operator's own.
   *
   * @param document the document being sent
   * @return the addresses as stored; never {@code null}
   */
  List<String> contactEmails(EmailDocumentRecord document) {
    if (document == null) {
      return new ArrayList<>();
    }
    try {
      return readContactsAsAdmin(document);
    } catch (RuntimeException e) {
      // Safe to continue: the empty list refuses every added address (fail closed). This is a
      // plain SELECT, so nothing of ours is pending on the session; if the session were left
      // unusable, the audit write that precedes the provider call would fail and nothing is sent.
      log.warn("Could not read the contacts of the document's business partner: {}", e.getMessage());
      return new ArrayList<>();
    }
  }

  private static List<String> readContactsAsAdmin(EmailDocumentRecord document) {
    OBContext.setAdminMode(false);
    try {
      return BusinessPartnerContactEmails.find(document.getClientId(),
          document.getBusinessPartnerId());
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /**
   * The session user's own login address, which a trial user may copy. It is the user name the
   * account signed up with, not {@code AD_User.EMAIL}, which the user can change.
   *
   * @return the address, or {@code null} when the user name is not an email address
   */
  String operatorEmail() {
    OBContext context = OBContext.getOBContext();
    User user = context == null ? null : context.getUser();
    String login = user == null ? null : StringUtils.trimToNull(user.getUsername());
    return EmailContractCommandSupport.isValidEmail(login) ? login : null;
  }

  private static String currentUserId() {
    OBContext context = OBContext.getOBContext();
    return context == null || context.getUser() == null ? null : context.getUser().getId();
  }
}
