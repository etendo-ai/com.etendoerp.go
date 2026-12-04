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

package com.etendoerp.go.accounts;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

import org.apache.commons.lang3.StringUtils;
import org.hibernate.query.NativeQuery;
import org.openbravo.dal.service.OBDal;

import com.etendoerp.go.common.GoRuntimeProperties;
import com.etendoerp.go.payment.AccountDemoExpiry;
import com.etendoerp.go.payment.SystemContext;
import com.etendoerp.go.payment.TenantEnvironmentLifecycleService;
import com.etendoerp.go.schemaforge.data.Account;

/**
 * ETP-6515 — the rules of an extended access ({@code ETGO_ENV_ACCESS_GRANT}), shared by
 * Classic ({@code AccessGrantHandler}) and the signup API so both refuse the same grants.
 *
 * <p>A grant lets an internal productive environment in whatever its subscription says. So that
 * it can never unblock a customer that does not pay:
 * <ul>
 * <li>the account must have an email of an internal domain ({@link #ALLOWED_DOMAINS_PROPERTY}),
 * already verified;</li>
 * <li>the environment must be one the account <b>owns</b> (an invited account does not count: an
 * internal user invited to a customer's environment would otherwise unblock it) and must be
 * productive (a demo's end is edited with its expiry date, ETP-6223);</li>
 * <li>a new or moved date cannot be in the past;</li>
 * <li>an environment has at most one active grant (extending it is editing its date), and an
 * account at most one pending pass (a grant with no environment yet).</li>
 * </ul>
 */
public class AccessGrantService {

  /** Comma-separated email domains whose accounts may receive grants; exact match. */
  public static final String ALLOWED_DOMAINS_PROPERTY = "etendo.go.access.grant.allowedDomains";
  public static final String ALLOWED_DOMAINS_ENV = "ETGO_ACCESS_GRANT_ALLOWED_DOMAINS";
  static final String DEFAULT_ALLOWED_DOMAINS = "smfconsulting.es,etendo.software,etendo.ai";

  static final String MSG_DOMAIN_NOT_ALLOWED = "ETGO_AccessGrantDomainNotAllowed";
  static final String MSG_EMAIL_NOT_VERIFIED = "ETGO_AccessGrantEmailNotVerified";
  static final String MSG_NOT_OWNED_PRODUCTIVE = "ETGO_AccessGrantNotOwnedProductive";
  static final String MSG_PAST_DATE = "ETGO_AccessGrantPastDate";
  static final String MSG_DUPLICATE_GRANT = "ETGO_AccessGrantDuplicate";
  static final String MSG_DUPLICATE_PASS = "ETGO_AccessGrantDuplicatePass";

  private static final String OPERATION = "access grant";

  private static final String OTHER_ACTIVE_GRANT_SQL = "SELECT count(*)"
      + " FROM etgo_env_access_grant g WHERE g.isactive = 'Y'"
      + " AND g.environment_client_id = :clientId AND g.etgo_env_access_grant_id <> :rowId";

  private static final String OTHER_PENDING_PASS_SQL = "SELECT count(*)"
      + " FROM etgo_env_access_grant g WHERE g.isactive = 'Y'"
      + " AND g.environment_client_id IS NULL AND g.etgo_checkout_request_id IS NULL"
      + " AND g.etgo_account_id = :accountId"
      + " AND g.etgo_env_access_grant_id <> :rowId";

  /**
   * What is being saved.
   *
   * @param rowId the grant's id; any value that matches no row for a new one
   * @param clientId the environment; null for a pending pass
   * @param grantedUntil the last day of access
   * @param dateChanged whether the date is new or moved (an untouched past date is not refused)
   * @param active whether the grant is active (an inactive one is history and is not checked)
   */
  public record Grant(String rowId, String clientId, LocalDate grantedUntil, boolean dateChanged,
      boolean active) {
  }

  private final TenantEnvironmentLifecycleService lifecycle;
  private final AccountDemoExpiry ownership;

  /** Creates the service on the runtime lifecycle. */
  public AccessGrantService() {
    this(new TenantEnvironmentLifecycleService(), new AccountDemoExpiry());
  }

  AccessGrantService(TenantEnvironmentLifecycleService lifecycle, AccountDemoExpiry ownership) {
    this.lifecycle = lifecycle;
    this.ownership = ownership;
  }

  /**
   * The configured internal domains, lowercased.
   *
   * @return the domains whose accounts may receive grants
   */
  public static Set<String> allowedDomains() {
    String configured = GoRuntimeProperties.readValue(ALLOWED_DOMAINS_PROPERTY,
        ALLOWED_DOMAINS_ENV, DEFAULT_ALLOWED_DOMAINS);
    return Arrays.stream(StringUtils.defaultString(configured).split(","))
        .map(domain -> StringUtils.lowerCase(StringUtils.trimToEmpty(domain), Locale.ROOT))
        .filter(StringUtils::isNotEmpty)
        .collect(Collectors.toCollection(LinkedHashSet::new));
  }

  /**
   * Whether an email belongs to an internal domain: the part after its last {@code @} equals one of
   * {@link #allowedDomains()}, ignoring case. A subdomain does not match.
   *
   * @param email the account email
   * @return true for an internal email
   */
  public static boolean isAllowedEmail(String email) {
    String trimmed = StringUtils.trimToEmpty(email);
    int at = trimmed.lastIndexOf('@');
    if (at <= 0 || at == trimmed.length() - 1) {
      return false;
    }
    return allowedDomains().contains(trimmed.substring(at + 1).toLowerCase(Locale.ROOT));
  }

  /**
   * The environments an account may receive a grant for: those it owns that are productive.
   *
   * @param account the account
   * @return their {@code AD_Client_ID}s, oldest first; empty for an account outside the internal
   *     domains
   */
  public List<String> grantableClientIds(Account account) {
    if (account == null || !isAllowedEmail(account.getEmail())) {
      return List.of();
    }
    return SystemContext.call(OPERATION, () -> {
      List<String> grantable = new ArrayList<>();
      for (String clientId : ownership.findOwnedClientIds(account.getEmail())) {
        if (lifecycle.isProductiveEnvironment(clientId)) {
          grantable.add(clientId);
        }
      }
      return grantable;
    });
  }

  /**
   * Checks a grant before it is saved.
   *
   * @param account the account it hangs from
   * @param grant what is being saved
   * @return the {@code AD_MESSAGE} key of the first rule it breaks, or null when it is valid
   */
  public String refusalOf(Account account, Grant grant) {
    if (!grant.active()) {
      return null;
    }
    if (account == null || !isAllowedEmail(account.getEmail())) {
      return MSG_DOMAIN_NOT_ALLOWED;
    }
    if (account.getEmailVerified() == null) {
      return MSG_EMAIL_NOT_VERIFIED;
    }
    if (grant.dateChanged() && grant.grantedUntil() != null
        && grant.grantedUntil().isBefore(LocalDate.now(ZoneOffset.UTC))) {
      return MSG_PAST_DATE;
    }
    if (StringUtils.isBlank(grant.clientId())) {
      return countOf(OTHER_PENDING_PASS_SQL, "accountId", account.getId(), grant.rowId()) > 0
          ? MSG_DUPLICATE_PASS
          : null;
    }
    if (!grantableClientIds(account).contains(grant.clientId())) {
      return MSG_NOT_OWNED_PRODUCTIVE;
    }
    return countOf(OTHER_ACTIVE_GRANT_SQL, "clientId", grant.clientId(), grant.rowId()) > 0
        ? MSG_DUPLICATE_GRANT
        : null;
  }

  private static long countOf(String sql, String keyName, String key, String rowId) {
    return SystemContext.call(OPERATION, () -> {
      NativeQuery<?> query = OBDal.getInstance().getSession().createNativeQuery(sql);
      query.setParameter(keyName, key);
      query.setParameter("rowId", StringUtils.defaultString(rowId));
      Object count = query.getSingleResult();
      return count instanceof Number ? ((Number) count).longValue() : 0L;
    });
  }
}
