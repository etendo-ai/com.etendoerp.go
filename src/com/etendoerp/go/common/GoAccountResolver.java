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

package com.etendoerp.go.common;

import java.util.Optional;
import java.util.function.Supplier;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.dal.service.OBQuery;
import org.openbravo.model.ad.access.User;

import com.etendoerp.go.schemaforge.data.Account;
import com.etendoerp.go.schemaforge.util.OwnerSupport;

/**
 * Resolves the platform account ({@code ETGO_ACCOUNT}) that owns an environment user.
 *
 * <p>This is the reverse of the lookup onboarding performs. Onboarding names the environment's
 * AD_User after the account email, appending a client-derived suffix when that username is already
 * taken (see {@code EtendoGoJwtSupport.buildClientUsername}):
 *
 * <pre>
 *   first environment  -> "user@example.com"
 *   later environments -> "user@example.com+acmeltd"
 *   same slug again    -> "user@example.com+acmeltd2"   (ETP-5548)
 * </pre>
 *
 * <p>The suffix alphabet is {@code [a-z0-9]} only — the client name is lowercased and stripped of
 * everything else — so it can never itself contain {@code '+'}. Splitting on the <strong>last</strong>
 * {@code '+'} therefore recovers the email exactly, even for an account that legitimately uses
 * plus-addressing ({@code "user+tag@example.com+acmeltd"} resolves to {@code "user+tag@example.com"}).
 * Splitting on the <em>first</em> {@code '+'} would corrupt exactly those users, which is why this
 * resolves by candidate lookup rather than by naive string manipulation.
 *
 * <p>Both lookups are exact-match on the email, so no LIKE pattern is built from user-controlled
 * text and there are no wildcards to escape.
 *
 * <p>An AD_User without a platform account, such as a manually created ERP user or system user,
 * resolves to an empty account result.
 */
public final class GoAccountResolver {

  private static final Logger log = LogManager.getLogger(GoAccountResolver.class);

  private static final String PARAM_EMAIL = "email";
  private static final String ACCOUNT_BY_EMAIL_QUERY =
      "as account where lower(account.email) = :" + PARAM_EMAIL + " and account.active = true";

  private GoAccountResolver() {
  }

  /**
   * Resolves the platform account behind an environment username.
   *
   * @param username the AD_User username, which onboarding derives from the account email
   * @return the owning account, or empty when no active account matches or the lookup fails
   */
  public static Optional<Account> findAccountByUsername(String username) {
    return findAccountByUsername(username, OBDal::getReadOnlyInstance);
  }

  private static Optional<Account> findAccountByUsername(String username, Supplier<OBDal> dalSupplier) {
    String normalized = StringUtils.trimToNull(username);
    if (normalized == null) {
      return Optional.empty();
    }
    try {
      OBDal dal = dalSupplier.get();
      Account exact = findActiveAccountByEmail(dal, normalized);
      if (exact != null) {
        return Optional.of(exact);
      }
      // Not a direct match, so this is a later environment whose username carries the
      // client-derived suffix. Strip it and retry; see the class javadoc for why the LAST '+'.
      int suffixStart = normalized.lastIndexOf('+');
      if (suffixStart <= 0) {
        return Optional.empty();
      }
      return Optional.ofNullable(findActiveAccountByEmail(dal, normalized.substring(0, suffixStart)));
    } catch (RuntimeException e) {
      log.warn("Could not resolve the platform account for username {}: {}",
          maskUsername(normalized), e.getMessage(), e);
      return Optional.empty();
    }
  }

  /**
   * Resolves the {@code ETGO_ACCOUNT} email of the user bound to the current {@link OBContext} —
   * the identity a per-account feature flag targets on. Every channel (REST single, REST batch,
   * MCP) binds the authenticated AD user to the OBContext, so every channel resolves the same
   * account for the same person. The lookup uses the request's default DAL session to share its
   * database connection.
   *
   * <p>Runs in admin mode because {@code ETGO_ACCOUNT} is a platform table the caller's own role
   * has no reason to be able to read; the account looked up is the caller's own.
   *
   * <p>A missing context, user, or active account yields {@code null}. Lookup failures also yield
   * {@code null}. Flag evaluation then has no account identity for targeting. A database error in
   * this read can mark the request transaction for rollback.
   *
   * @return the account email, or {@code null} when no active account resolves
   */
  public static String currentAccountEmail() {
    if (OBContext.getOBContext() == null) {
      return null;
    }
    try {
      OBContext.setAdminMode(true);
      OBContext ctx = OBContext.getOBContext();
      User user = ctx == null ? null : ctx.getUser();
      if (user == null) {
        return null;
      }
      return findAccountByUsername(user.getUsername(), OBDal::getInstance)
          .map(Account::getEmail).orElse(null);
    } catch (RuntimeException e) {
      log.warn("Could not resolve the platform account of the current user: {}", e.getMessage(), e);
      return null;
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /**
   * ETP-6831 — resolves the {@code ETGO_ACCOUNT} email of a tenant's owner: the one
   * {@code AD_User} of the client flagged {@code EM_ETGO_IS_OWNER} ({@link
   * OwnerSupport#findOwnerUserId(String)}), mapped to its account like
   * {@link #currentAccountEmail()} maps the request user. It is the identity a per-account flag
   * targets when the decision belongs to the tenant rather than to the person calling, such as a
   * public API key, so that every key of the tenant gets the same answer whoever its user is.
   *
   * <p>Runs in admin mode: the owner is another user of the caller's tenant and
   * {@code ETGO_ACCOUNT} is a platform table. A blank client, a tenant with no owner, an inactive
   * owner user, an owner without an active account and any lookup failure all yield {@code null};
   * the caller must then evaluate with no account, which no per-account rule matches. It never
   * falls back to the request user.
   *
   * <p>{@link OwnerSupport#findOwnerUserId(String)} is a native {@code SELECT} on the request's
   * default DAL session, and the account lookup shares it too. A database error in either read can
   * mark the request transaction for rollback, as with {@link #currentAccountEmail()}.
   *
   * @param clientId the {@code AD_Client_ID} of the tenant
   * @return the owner's account email, or {@code null} when none resolves
   */
  public static String tenantOwnerAccountEmail(String clientId) {
    if (StringUtils.isBlank(clientId)) {
      return null;
    }
    try {
      OBContext.setAdminMode(true);
      String ownerUserId = OwnerSupport.findOwnerUserId(clientId);
      if (ownerUserId == null) {
        return null;
      }
      User owner = OBDal.getInstance().get(User.class, ownerUserId);
      if (owner == null || !Boolean.TRUE.equals(owner.isActive())) {
        return null;
      }
      return findAccountByUsername(owner.getUsername(), OBDal::getInstance)
          .map(Account::getEmail).orElse(null);
    } catch (RuntimeException e) {
      log.warn("Could not resolve the owner account of tenant {}: {}", clientId, e.getMessage(), e);
      return null;
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  private static Account findActiveAccountByEmail(OBDal dal, String email) {
    OBQuery<Account> query = dal.createQuery(Account.class, ACCOUNT_BY_EMAIL_QUERY);
    query.setNamedParameter(PARAM_EMAIL, email.toLowerCase());
    query.setFilterOnReadableClients(false);
    query.setFilterOnReadableOrganization(false);
    query.setMaxResult(1);
    return query.uniqueResult();
  }

  /**
   * Masks a username for logging so no address lands in the logs, mirroring the masking the JWT
   * servlet applies to account emails.
   */
  private static String maskUsername(String username) {
    int at = username.indexOf('@');
    if (at <= 0) {
      return username.charAt(0) + "***";
    }
    return username.charAt(0) + "***" + username.substring(at);
  }
}
