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
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.apache.commons.lang3.StringUtils;
import org.hibernate.Session;
import org.openbravo.dal.service.OBDal;

/**
 * The addresses that belong to a business partner: its own email
 * ({@code C_BPartner.EM_ETGO_EMAIL}) and the email of each of its active contact persons
 * ({@code AD_User} of that business partner, same tenant).
 *
 * <p>Shared by the two places that restrict a send to "the customer's own addresses": the renewal
 * of a portal link (ETP-6209) and the document send of a trial tenant (ETP-6784). One rule, one
 * place, so the two cannot drift.</p>
 */
public final class BusinessPartnerContactEmails {

  /** {@code C_BPartner.EM_ETGO_EMAIL}, the email the Contacts form edits. */
  private static final String PROPERTY_CONTACT_EMAIL = "etgoEmail";
  private static final String PARAM_CLIENT_ID = "clientId";
  private static final String PARAM_BPARTNER_ID = "bpartnerId";

  /** What may separate several addresses stored in one email field: commas, semicolons, blanks. */
  private static final Pattern STORED_SEPARATORS = Pattern.compile("[,;\\s]+");

  private BusinessPartnerContactEmails() {
  }

  /**
   * Reads the addresses of a business partner as stored.
   *
   * <p>Needs the caller to be in admin mode when the business partner's tenant is not the session's.
   * </p>
   *
   * @param clientId the tenant that owns the business partner
   * @param bpartnerId the business partner
   * @return the addresses as stored, blanks left out; empty when there are none
   */
  public static List<String> find(String clientId, String bpartnerId) {
    List<String> emails = new ArrayList<>();
    if (StringUtils.isBlank(clientId) || StringUtils.isBlank(bpartnerId)) {
      return emails;
    }
    Session session = OBDal.getInstance().getSession();
    emails.addAll(session.createQuery("select bp." + PROPERTY_CONTACT_EMAIL
            + " from BusinessPartner bp where bp.id = :bpartnerId and bp.client.id = :clientId",
        String.class)
        .setParameter(PARAM_BPARTNER_ID, bpartnerId)
        .setParameter(PARAM_CLIENT_ID, clientId)
        .list());
    emails.addAll(session.createQuery("select u.email from ADUser u"
            + " where u.businessPartner.id = :bpartnerId and u.client.id = :clientId"
            + " and u.active = true", String.class)
        .setParameter(PARAM_BPARTNER_ID, bpartnerId)
        .setParameter(PARAM_CLIENT_ID, clientId)
        .list());
    emails.removeIf(StringUtils::isBlank);
    return emails;
  }

  /**
   * The keys addresses are compared by. A stored field may hold several addresses, so each is split
   * out; every one is trimmed and lower-cased.
   *
   * @param stored the addresses as stored; may be {@code null}
   * @return the comparable keys, never {@code null}, without blanks
   */
  public static Set<String> comparableKeys(Collection<String> stored) {
    if (stored == null) {
      return Collections.emptySet();
    }
    return stored.stream().filter(Objects::nonNull).flatMap(STORED_SEPARATORS::splitAsStream)
        .map(BusinessPartnerContactEmails::key).filter(StringUtils::isNotEmpty)
        .collect(Collectors.toSet());
  }

  /**
   * The key one address is compared by: trimmed and lower-cased.
   *
   * @param email an address, may be {@code null}
   * @return the key, {@code ""} for a blank address
   */
  public static String key(String email) {
    return StringUtils.trimToEmpty(email).toLowerCase(Locale.ROOT);
  }
}
