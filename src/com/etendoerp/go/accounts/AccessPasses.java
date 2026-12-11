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
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hibernate.query.NativeQuery;
import org.openbravo.dal.service.OBDal;

import com.etendoerp.go.payment.AccountDemoExpiry;
import com.etendoerp.go.payment.SystemContext;
import com.etendoerp.go.schemaforge.data.Account;

/**
 * ETP-6515 — the pass that lets an internal account buy a productive environment without a card.
 *
 * <p>A pass is an {@code ETGO_ENV_ACCESS_GRANT} row with no environment. Its life:
 * <ol>
 * <li><b>pending</b>: no environment and no checkout request. An operator grants it (Classic or the
 * signup API), at most one per account;</li>
 * <li><b>reserved</b>: a checkout takes it ({@link #reserve}) and records the purchase as paid
 * without Stripe; the row now names that checkout request, so it can only be used once;</li>
 * <li><b>bound</b>: the paid onboarding creates the environment and the row gets it
 * ({@link #bindToEnvironment}). From then on it is that environment's extended access, until its
 * {@code GRANTED_UNTIL}.</li>
 * </ol>
 *
 * <p>A purchase made with a pass is a <i>pass purchase</i> ({@link #isPassPurchase}): its
 * subscription row opens canceled, so the grant is the only thing that lets the environment in,
 * and it does not count as the account having paid when the free trial is decided.
 */
public class AccessPasses {

  private static final Logger log = LogManager.getLogger(AccessPasses.class);
  private static final String OPERATION = "access pass";

  private static final String PENDING_PASSES_SQL = "SELECT g.etgo_env_access_grant_id,"
      + " g.granted_until FROM etgo_env_access_grant g WHERE g.etgo_account_id = :accountId"
      + " AND g.isactive = 'Y' AND g.environment_client_id IS NULL"
      + " AND g.etgo_checkout_request_id IS NULL ORDER BY g.created";

  private static final String RESERVE_SQL = "UPDATE etgo_env_access_grant"
      + " SET etgo_checkout_request_id = :requestPk, updated = now()"
      + " WHERE etgo_env_access_grant_id = :passId AND isactive = 'Y'"
      + " AND environment_client_id IS NULL AND etgo_checkout_request_id IS NULL";

  private static final String BY_REQUEST = " FROM etgo_env_access_grant g"
      + " JOIN etgo_checkout_request r ON r.etgo_checkout_request_id = g.etgo_checkout_request_id";

  private static final String IS_PASS_PURCHASE_SQL = "SELECT count(*)" + BY_REQUEST
      + " WHERE r.request_id = :requestId";

  private static final String PASS_REQUESTS_SQL = "SELECT r.etgo_checkout_request_id"
      + BY_REQUEST + " WHERE r.etgo_account_id = :accountId";

  private static final String BIND_SQL = "UPDATE etgo_env_access_grant"
      + " SET environment_client_id = :clientId, updated = now()"
      + " WHERE environment_client_id IS NULL AND etgo_checkout_request_id ="
      + " (SELECT r.etgo_checkout_request_id FROM etgo_checkout_request r"
      + " WHERE r.request_id = :requestId)";

  /**
   * The pass a purchase by this account may use now.
   *
   * <p>Checked again at use, not only when it was granted: the account must still have an internal,
   * verified email, and the pass must not have expired.
   *
   * <p>A read that fails answers null: the purchase then asks for a card, as it would without the
   * pass, instead of failing.
   *
   * @param account the buying account
   * @return the pass's id, or null when the purchase must go through Stripe
   */
  public String usablePassId(Account account) {
    if (account == null || account.getEmailVerified() == null
        || !AccessGrantService.isAllowedEmail(account.getEmail())) {
      return null;
    }
    try {
      return findUsablePass(account.getId());
    } catch (RuntimeException e) {
      log.warn("Could not read the access passes of account {}; the purchase goes through the "
          + "provider", account.getId(), e);
      return null;
    }
  }

  private String findUsablePass(String accountId) {
    return SystemContext.call(OPERATION, () -> {
      NativeQuery<?> query = OBDal.getInstance().getSession()
          .createNativeQuery(PENDING_PASSES_SQL);
      query.setParameter("accountId", accountId);
      LocalDate today = LocalDate.now(ZoneOffset.UTC);
      for (Object row : query.getResultList()) {
        Object[] columns = (Object[]) row;
        if (columns[1] instanceof Date
            && !AccountDemoExpiry.dateOf((Date) columns[1]).isBefore(today)) {
          return String.valueOf(columns[0]);
        }
      }
      return null;
    });
  }

  /**
   * Takes a pending pass for a checkout request, so no other purchase can use it. Atomic: of two
   * purchases racing for the same pass only one reserves it. Committed at once.
   *
   * @param passId the pass, as {@link #usablePassId} answered it
   * @param checkoutRequestPk the {@code ETGO_CHECKOUT_REQUEST_ID} of the purchase
   * @return true when this purchase now holds the pass
   */
  public boolean reserve(String passId, String checkoutRequestPk) {
    return SystemContext.call(OPERATION, () -> {
      NativeQuery<?> update = OBDal.getInstance().getSession().createNativeQuery(RESERVE_SQL);
      update.setParameter("requestPk", checkoutRequestPk);
      update.setParameter("passId", passId);
      boolean reserved = update.executeUpdate() == 1;
      OBDal.getInstance().commitAndClose();
      return reserved;
    });
  }

  /**
   * Whether a purchase was made with a pass.
   *
   * @param requestId the checkout request's {@code REQUEST_ID} (the onboarding's payment token)
   * @return true for a pass purchase
   */
  public boolean isPassPurchase(String requestId) {
    if (StringUtils.isBlank(requestId)) {
      return false;
    }
    return SystemContext.call(OPERATION, () -> {
      NativeQuery<?> query = OBDal.getInstance().getSession().createNativeQuery(IS_PASS_PURCHASE_SQL);
      query.setParameter("requestId", requestId.trim());
      Object count = query.getSingleResult();
      return count instanceof Number && ((Number) count).longValue() > 0;
    });
  }

  /**
   * The account's purchases made with a pass, which do not count as the account having paid.
   *
   * <p>A read that fails answers none: every paid purchase then counts, so the free trial is never
   * granted by mistake.
   *
   * @param accountId the account's id
   * @return their {@code ETGO_CHECKOUT_REQUEST_ID}s
   */
  public Set<String> passRequestIds(String accountId) {
    if (StringUtils.isBlank(accountId)) {
      return Set.of();
    }
    try {
      return readPassRequestIds(accountId);
    } catch (RuntimeException e) {
      log.warn("Could not read the pass purchases of account {}; every paid purchase counts",
          accountId, e);
      return Set.of();
    }
  }

  private Set<String> readPassRequestIds(String accountId) {
    return SystemContext.call(OPERATION, () -> {
      NativeQuery<?> query = OBDal.getInstance().getSession()
          .createNativeQuery(PASS_REQUESTS_SQL);
      query.setParameter("accountId", accountId);
      Set<String> ids = new HashSet<>();
      for (Object row : (List<?>) query.getResultList()) {
        ids.add(String.valueOf(row));
      }
      return ids;
    });
  }

  /**
   * Gives the pass its environment once the pass purchase is provisioned: from now on it is
   * that environment's extended access. Runs in the onboarding's transaction, which commits it with
   * the environment, and goes straight to the database: the rules were checked when the pass was
   * granted and when it was used.
   *
   * @param requestId the checkout request's {@code REQUEST_ID}
   * @param clientId the new environment's {@code AD_Client_ID}
   * @return true when a pass was bound
   */
  public boolean bindToEnvironment(String requestId, String clientId) {
    NativeQuery<?> update = OBDal.getInstance().getSession().createNativeQuery(BIND_SQL);
    update.setParameter("clientId", clientId);
    update.setParameter("requestId", requestId);
    return update.executeUpdate() > 0;
  }
}
