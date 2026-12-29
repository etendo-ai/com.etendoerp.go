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

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

import org.apache.commons.lang3.StringUtils;
import org.hibernate.query.NativeQuery;
import org.openbravo.base.provider.OBProvider;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.common.enterprise.Organization;

import com.etendoerp.go.payment.AccountDemoExpiry;
import com.etendoerp.go.payment.EnvironmentAccessPolicy;
import com.etendoerp.go.payment.SystemContext;
import com.etendoerp.go.payment.TenantEnvironmentLifecycleService;
import com.etendoerp.go.schemaforge.data.Account;
import com.etendoerp.go.schemaforge.data.EnvAccessGrant;
import com.etendoerp.go.schemaforge.data.GrantableEnvironmentView;

/**
 * ETP-6515 — what the signup API does with extended access: list an account's productive
 * environments with their access, and grant, extend or revoke an extended access or a pass.
 *
 * <p>Every write is checked first with {@link AccessGrantService#refusalOf}, so the API answers a
 * precise code, and then again by {@code AccessGrantHandler} when the row is saved, as from Classic.
 * An environment has one active grant: granting again moves its date, so the call is idempotent.
 */
public class AccessGrantAdmin {

  /** Days a grant or a pass lasts when the caller gives no date. */
  public static final int DEFAULT_DAYS = 30;

  private static final String OPERATION = "access grant admin";
  private static final String ZERO = "0";

  private static final String ACCOUNT_BY_EMAIL_SQL = "SELECT a.etgo_account_id FROM etgo_account a"
      + " WHERE lower(a.email) = lower(:email) AND a.isactive = 'Y'";

  private static final String OWNED_PRODUCTIVES_SQL = "SELECT v.etgo_grantable_env_v_id,"
      + " v.client_name, EXISTS (SELECT 1 FROM etgo_subscription s"
      + " WHERE s.environment_client_id = v.etgo_grantable_env_v_id AND s.isactive = 'Y')"
      + " FROM etgo_grantable_env_v v WHERE v.owner_account_id = :accountId ORDER BY v.created";

  private static final String ACTIVE_GRANT_SQL = "SELECT g.etgo_env_access_grant_id"
      + " FROM etgo_env_access_grant g WHERE g.isactive = 'Y'"
      + " AND g.etgo_account_id = :accountId AND g.environment_client_id = :clientId"
      + " ORDER BY g.granted_until DESC";

  private static final String PENDING_PASS_SQL = "SELECT g.etgo_env_access_grant_id"
      + " FROM etgo_env_access_grant g WHERE g.isactive = 'Y' AND g.etgo_account_id = :accountId"
      + " AND g.environment_client_id IS NULL AND g.etgo_checkout_request_id IS NULL";

  /** How a write ended. */
  public enum Outcome {
    OK,
    ACCOUNT_NOT_FOUND,
    /** A rule refused it; {@link Result#refusal()} names which. */
    REFUSED
  }

  /**
   * A grant or a pass as the API shows it.
   *
   * @param id the row's id
   * @param clientId the environment; null for a pass
   * @param grantedUntil the last day of access, included
   */
  public record GrantView(String id, String clientId, LocalDate grantedUntil) {
  }

  /**
   * One environment of the account: a productive one, or a running demo.
   *
   * @param clientId its {@code AD_Client_ID}
   * @param name its name
   * @param type {@code productive} or {@code demo}
   * @param origin for a productive one, {@code subscription} when it has a subscription row and
   *     {@code legacy} when it predates them (the R37 backfill has not reached it); null for a demo
   * @param subscriptionStatus the status the access check reads
   * @param accessState the access check's decision for a member today
   * @param accessGrant its active extended access, or null; always null for a demo
   * @param demoExpiresAt the day a demo expires, as {@code PATCH /accounts/{id}} sets it (its access
   *     ends at the start of that day, in UTC); null for a productive one
   */
  public record EnvironmentView(String clientId, String name, String type, String origin,
      String subscriptionStatus, String accessState, GrantView accessGrant,
      LocalDate demoExpiresAt) {
  }

  /**
   * The result of a write.
   *
   * @param outcome how it ended
   * @param refusal the {@code AD_MESSAGE} key of the broken rule when {@code REFUSED}
   * @param grant the row as it is now; null when revoked or refused
   * @param changed whether anything was written
   */
  public record Result(Outcome outcome, String refusal, GrantView grant, boolean changed) {
    /**
     * A write a rule refused.
     *
     * @param refusal the {@code AD_MESSAGE} key of the broken rule
     * @return the refused result
     */
    public static Result refusedFor(String refusal) {
      return new Result(Outcome.REFUSED, refusal, null, false);
    }
  }

  private final AccessGrantService rules;
  private final TenantEnvironmentLifecycleService lifecycle;
  private final DemoExpiryService demos;

  /** Creates the service on the runtime rules and lifecycle. */
  public AccessGrantAdmin() {
    this(new AccessGrantService(), new TenantEnvironmentLifecycleService(),
        new DemoExpiryService());
  }

  AccessGrantAdmin(AccessGrantService rules, TenantEnvironmentLifecycleService lifecycle,
      DemoExpiryService demos) {
    this.rules = rules;
    this.lifecycle = lifecycle;
    this.demos = demos;
  }

  /**
   * The active account with this email, whatever way it was created.
   *
   * @param email the email, case ignored
   * @return its id, or null
   */
  public String findAccountId(String email) {
    if (StringUtils.isBlank(email)) {
      return null;
    }
    return SystemContext.call(OPERATION, () -> {
      NativeQuery<?> query = OBDal.getInstance().getSession()
          .createNativeQuery(ACCOUNT_BY_EMAIL_SQL);
      query.setParameter("email", email.trim());
      List<?> rows = query.getResultList();
      return rows.isEmpty() ? null : String.valueOf(rows.get(0));
    });
  }

  /**
   * The environments the account owns: its productive ones, old and new, with their access and
   * extended access, then its running demos with the day they expire.
   *
   * @param accountId the account's id
   * @return the productive ones oldest first, then the demos; null when the account does not exist
   */
  public List<EnvironmentView> environments(String accountId) {
    return SystemContext.call(OPERATION, () -> {
      Account account = activeAccount(accountId);
      if (account == null) {
        return null;
      }
      NativeQuery<?> query = OBDal.getInstance().getSession()
          .createNativeQuery(OWNED_PRODUCTIVES_SQL);
      query.setParameter("accountId", account.getId());
      List<EnvironmentView> environments = new ArrayList<>();
      Instant now = Instant.now();
      for (Object row : query.getResultList()) {
        environments.add(productiveView(account, (Object[]) row, now));
      }
      for (String clientId : demos.demoClientIds(account)) {
        environments.add(demoView(clientId, now));
      }
      return environments;
    });
  }

  private EnvironmentView productiveView(Account account, Object[] columns, Instant now) {
    String clientId = String.valueOf(columns[0]);
    String origin = Boolean.TRUE.equals(columns[2]) ? "subscription" : "legacy";
    return new EnvironmentView(clientId, String.valueOf(columns[1]), "productive", origin,
        subscriptionStatusOf(clientId), accessStateOf(clientId, now),
        view(activeGrant(account.getId(), clientId)), null);
  }

  private EnvironmentView demoView(String clientId, Instant now) {
    Client client = OBDal.getInstance().get(Client.class, clientId);
    String name = client == null ? clientId : client.getName();
    return new EnvironmentView(clientId, name, "demo", null, subscriptionStatusOf(clientId),
        accessStateOf(clientId, now), null, demos.expiryOf(clientId));
  }

  private String subscriptionStatusOf(String clientId) {
    TenantEnvironmentLifecycleService.EnvironmentSnapshot snapshot = lifecycle.resolve(clientId);
    return snapshot == null ? null : snapshot.getSubscriptionStatus().name();
  }

  private String accessStateOf(String clientId, Instant now) {
    EnvironmentAccessPolicy.Decision decision = lifecycle.evaluateAccess(clientId, true, now);
    return decision == null ? null : decision.name();
  }

  /**
   * The account's pending pass.
   *
   * @param accountId the account's id
   * @return it, or null when it has none
   */
  public GrantView pendingPass(String accountId) {
    return SystemContext.call(OPERATION,
        () -> view(firstGrant(PENDING_PASS_SQL, accountId, null)));
  }

  /**
   * Extends the access of an environment, or moves the date of its extended access.
   *
   * @param accountId the owner account's id
   * @param clientId the environment
   * @param grantedUntil its last day; null for {@value #DEFAULT_DAYS} days from today
   * @return the result
   */
  public Result putGrant(String accountId, String clientId, LocalDate grantedUntil) {
    return write(accountId, account -> activeGrant(account.getId(), clientId), clientId,
        grantedUntil);
  }

  /**
   * Grants, or moves the date of, the account's pass for a purchase without a card.
   *
   * @param accountId the account's id
   * @param grantedUntil the last day of the access the purchase will get; null for
   *     {@value #DEFAULT_DAYS} days from today
   * @return the result
   */
  public Result putPass(String accountId, LocalDate grantedUntil) {
    return write(accountId, account -> firstGrant(PENDING_PASS_SQL, account.getId(), null), null,
        grantedUntil);
  }

  /**
   * Revokes an environment's extended access: it is deactivated and kept as history.
   *
   * @param accountId the owner account's id
   * @param clientId the environment
   * @return the result; {@code changed} false when it had none (idempotent)
   */
  public Result revokeGrant(String accountId, String clientId) {
    return revoke(accountId, account -> activeGrant(account.getId(), clientId));
  }

  /**
   * Revokes the account's pending pass. A pass already used by a purchase is the extended access of
   * its environment and is revoked as such.
   *
   * @param accountId the account's id
   * @return the result; {@code changed} false when it had none (idempotent)
   */
  public Result revokePass(String accountId) {
    return revoke(accountId, account -> firstGrant(PENDING_PASS_SQL, account.getId(), null));
  }

  @FunctionalInterface
  private interface Lookup {
    EnvAccessGrant find(Account account);
  }

  private Result write(String accountId, Lookup lookup, String clientId,
      LocalDate grantedUntil) {
    LocalDate until = grantedUntil != null ? grantedUntil
        : LocalDate.now(ZoneOffset.UTC).plusDays(DEFAULT_DAYS);
    return SystemContext.call(OPERATION, () -> {
      Account account = activeAccount(accountId);
      if (account == null) {
        return new Result(Outcome.ACCOUNT_NOT_FOUND, null, null, false);
      }
      EnvAccessGrant grant = lookup.find(account);
      String refusal = rules.refusalOf(account, new AccessGrantService.Grant(
          grant == null ? "" : grant.getId(), clientId, until, true, true));
      if (refusal != null) {
        return Result.refusedFor(refusal);
      }
      if (grant == null) {
        grant = OBProvider.getInstance().get(EnvAccessGrant.class);
        grant.setClient(OBDal.getInstance().get(Client.class, ZERO));
        grant.setOrganization(OBDal.getInstance().get(Organization.class, ZERO));
        grant.setAccount(account);
        if (clientId != null) {
          grant.setEnvironmentClient(
              OBDal.getInstance().get(GrantableEnvironmentView.class, clientId));
        }
      }
      grant.setGrantedUntil(AccountDemoExpiry.toStored(until));
      OBDal.getInstance().save(grant);
      OBDal.getInstance().flush();
      GrantView view = view(grant);
      OBDal.getInstance().commitAndClose();
      return new Result(Outcome.OK, null, view, true);
    });
  }

  private Result revoke(String accountId, Lookup lookup) {
    return SystemContext.call(OPERATION, () -> {
      Account account = activeAccount(accountId);
      if (account == null) {
        return new Result(Outcome.ACCOUNT_NOT_FOUND, null, null, false);
      }
      EnvAccessGrant grant = lookup.find(account);
      if (grant == null) {
        return new Result(Outcome.OK, null, null, false);
      }
      grant.setActive(false);
      OBDal.getInstance().save(grant);
      OBDal.getInstance().flush();
      OBDal.getInstance().commitAndClose();
      return new Result(Outcome.OK, null, null, true);
    });
  }

  private static Account activeAccount(String accountId) {
    if (StringUtils.isBlank(accountId)) {
      return null;
    }
    Account account = OBDal.getInstance().get(Account.class, accountId);
    return account != null && Boolean.TRUE.equals(account.isActive()) ? account : null;
  }

  private static EnvAccessGrant activeGrant(String accountId, String clientId) {
    return StringUtils.isBlank(clientId) ? null
        : firstGrant(ACTIVE_GRANT_SQL, accountId, clientId);
  }

  private static EnvAccessGrant firstGrant(String sql, String accountId, String clientId) {
    NativeQuery<?> query = OBDal.getInstance().getSession().createNativeQuery(sql);
    query.setParameter("accountId", accountId);
    if (clientId != null) {
      query.setParameter("clientId", clientId);
    }
    List<?> rows = query.getResultList();
    return rows.isEmpty() ? null
        : OBDal.getInstance().get(EnvAccessGrant.class, String.valueOf(rows.get(0)));
  }

  private static GrantView view(EnvAccessGrant grant) {
    if (grant == null) {
      return null;
    }
    Date until = grant.getGrantedUntil();
    return new GrantView(grant.getId(),
        grant.getEnvironmentClient() == null ? null : grant.getEnvironmentClient().getId(),
        until == null ? null : AccountDemoExpiry.dateOf(until));
  }
}
