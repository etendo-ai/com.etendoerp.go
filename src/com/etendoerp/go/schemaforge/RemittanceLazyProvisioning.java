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
 * All portions are Copyright © 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */

package com.etendoerp.go.schemaforge;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.financialmgmt.payment.FIN_FinancialAccount;
import org.openbravo.model.financialmgmt.payment.FinAccPaymentMethod;
import org.openbravo.module.remittance.RemittanceType;
import org.openbravo.module.remittance.RemittanceTypeParameter;

/**
 * ETP-6148 CP-16 — the lazy provisioning of the <i>never-linked</i> Bank accounts, split out of
 * {@link RemittanceSepaProvisioning} (the per-client setup and the account links) to keep that
 * class small. A never-linked Bank account is one created before the {@code sepa-remittances} flag
 * was on, or with it off, since {@link FinancialAccountRemittanceSupport} only provisions on create:
 * the remittance selectors offer it and the first header write that names it gives it the
 * remittance payment methods ({@link #provisionIfNeverLinked}).
 *
 * <p>Plain static utility; the DAL is the only collaborator. Callers run in admin mode.
 */
final class RemittanceLazyProvisioning {

  // Same logger as before the split, so existing log routing and filters keep matching.
  private static final Logger log = LogManager.getLogger(RemittanceSepaProvisioning.class);
  /** HQL parameter of the account id. */
  private static final String Q_ACCOUNT = "account";

  private RemittanceLazyProvisioning() {
  }

  /**
   * The HQL condition true when the account aliased {@code accountAlias} has ANY link, active or
   * not, to a method a marked remittance type points at: the account was provisioned once. The
   * caller binds {@value RemittanceSepaProvisioning#PARAM_MARKER} to
   * {@link RemittanceSepaProvisioning#PARAM_SCHEME}. An account without one is a
   * <i>never-linked</i> Bank account (CP-16 of ETP-6148): the remittance selectors offer it and the
   * header write provisions it ({@link #provisionIfNeverLinked}). An account whose links were
   * deactivated when it left Bank has links, so it stays out (the decision documented on
   * {@link RemittanceSepaProvisioning#deactivateAccountLinks}).
   *
   * @param accountAlias the HQL alias of the {@code FIN_Financial_Account} in the outer query
   * @return the {@code exists (…)} condition
   */
  static String anyRemittanceLinkExists(String accountAlias) {
    return "exists (select 1 from " + FinAccPaymentMethod.ENTITY_NAME + " as al, "
        + RemittanceTypeParameter.ENTITY_NAME + " as ap"
        + " where al.account.id = " + accountAlias + ".id"
        + " and ap.remittanceType.paymentMethod.id = al.paymentMethod.id"
        + " and ap.name = :" + RemittanceSepaProvisioning.PARAM_MARKER + ")";
  }

  /**
   * Whether {@code account} is a never-linked Bank account: active, type Bank and without any
   * remittance-method link ({@link #anyRemittanceLinkExists}). Created before the
   * {@code sepa-remittances} flag was on, or with it off, since
   * {@link FinancialAccountRemittanceSupport} only provisions on create. A pure read.
   *
   * @param account the financial account, may be {@code null}
   * @return whether it never had the remittance methods
   */
  static boolean isNeverLinkedBankAccount(FIN_FinancialAccount account) {
    if (account == null || StringUtils.isBlank(account.getId())
        || !Boolean.TRUE.equals(account.isActive())
        || !RemittanceSepaProvisioning.TYPE_BANK.equals(account.getType())) {
      return false;
    }
    Long count = OBDal.getInstance().getSession().createQuery(
        "select count(a.id) from " + FIN_FinancialAccount.ENTITY_NAME + " as a"
            + " where a.id = :" + Q_ACCOUNT + " and " + anyRemittanceLinkExists("a"), Long.class)
        .setParameter(Q_ACCOUNT, account.getId())
        .setParameter(RemittanceSepaProvisioning.PARAM_MARKER,
            RemittanceSepaProvisioning.PARAM_SCHEME)
        .uniqueResult();
    return count == null || count == 0;
  }

  /** What {@link #provisionIfNeverLinked} did. */
  enum LazyProvisioning {
    /**
     * Not a never-linked Bank account in euros (already linked, not Bank, inactive, or not in
     * euros): nothing to do.
     */
    NOT_NEEDED,
    /** Linked now. */
    PROVISIONED,
    /** Still without an active remittance-method link after the attempt. */
    UNLINKABLE
  }

  /**
   * CP-16 of ETP-6148 — provisions a never-linked Bank account ({@link #isNeverLinkedBankAccount})
   * the first time a remittance header write names it. The client setup
   * ({@link RemittanceSepaProvisioning#ensureClient}, per-client lock and a dozen lookups) runs ONLY
   * when the client has no remittance types yet ({@link #isClientProvisioned}); otherwise only the
   * account's links are created ({@link RemittanceSepaProvisioning#ensureAccountLinks}), so a write
   * never pays the full client setup twice. Idempotent: an account with links answers
   * {@link LazyProvisioning#NOT_NEEDED} after one count query. ETP-6247: only an account in euros
   * ({@link RemittanceSepaProvisioning#isEurAccount}) is provisioned; any other answers
   * {@link LazyProvisioning#NOT_NEEDED} with nothing written, and the caller refuses it through
   * {@link RemittanceHeaderHandler#eligibilityRefusal} / {@link RemittanceHeaderHandler#accountRefusal}
   * ({@value RemittanceHeaderHandler#MSG_ACCOUNT_NOT_EUR}). The caller (the header write) checks
   * the flag and handles a failure.
   *
   * @param account the financial account, may be {@code null}
   * @return what was done
   */
  static LazyProvisioning provisionIfNeverLinked(FIN_FinancialAccount account) {
    if (!RemittanceSepaProvisioning.isEurAccount(account) || !isNeverLinkedBankAccount(account)) {
      return LazyProvisioning.NOT_NEEDED;
    }
    if (!isClientProvisioned(account.getClient())) {
      RemittanceSepaProvisioning.ensureClient(account.getClient());
    }
    RemittanceSepaProvisioning.ensureAccountLinks(account);
    if (!RemittanceSepaProvisioning.hasRemittanceMethodLink(account)) {
      log.warn("Lazy remittance provisioning left account {} without remittance methods",
          account.getId());
      return LazyProvisioning.UNLINKABLE;
    }
    log.info("Provisioned remittance methods lazily on account {}", account.getId());
    return LazyProvisioning.PROVISIONED;
  }

  /**
   * Whether the client already has both remittance types
   * ({@link RemittanceSepaProvisioning#findType} for {@value RemittanceSepaProvisioning#SCHEME_CORE}
   * and {@value RemittanceSepaProvisioning#SCHEME_SCT}), each with a payment method: what
   * {@link RemittanceSepaProvisioning#ensureAccountLinks} needs.
   *
   * @param client the tenant
   * @return whether {@link RemittanceSepaProvisioning#ensureClient} has run for it
   */
  static boolean isClientProvisioned(Client client) {
    for (String scheme : RemittanceSepaProvisioning.SCHEMES) {
      RemittanceType type = RemittanceSepaProvisioning.findType(client, scheme);
      if (type == null || type.getPaymentMethod() == null) {
        return false;
      }
    }
    return true;
  }
}
