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

import java.util.Arrays;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.openbravo.dal.core.OBContext;
import org.openbravo.model.financialmgmt.payment.FIN_FinancialAccount;

/**
 * ETP-6148 / ETP-6247 — the account rules of the remittance header: which financial account can
 * hold a remittance and what a write does to a never-linked one. Split out of
 * {@link RemittanceHeaderHandler} by responsibility to keep the handler small: the handler keeps the
 * hooks and the DAL seams, this base holds the rules and the seams that belong to them. It is a base
 * class, not a collaborator, on purpose: every method stays an overridable instance seam of the
 * handler ({@code spy(handler)} / {@code doReturn} keep working as before) and the rules still read
 * the handler's own seams ({@link #loadAccount}).
 *
 * <p>No scope annotation and no state: the handler stays {@code @Dependent}-safe.
 */
abstract class RemittanceAccountRules {

  // Same logger as before the split, so existing log routing and filters keep matching.
  private static final Logger log = LogManager.getLogger(RemittanceHeaderHandler.class);

  /** Seam: the tenant-owned financial account, or {@code null}. */
  abstract FIN_FinancialAccount loadAccount(String id);

  /**
   * Why {@code account} cannot hold a remittance, or {@code null} when it can: a Bank account
   * ({@value RemittanceHeaderHandler#MSG_ACCOUNT_NOT_BANK}) in euros ({@value
   * RemittanceHeaderHandler#MSG_ACCOUNT_NOT_EUR}) with a valid IBAN for its country ({@value
   * RemittanceHeaderHandler#MSG_ACCOUNT_IBAN_REQUIRED}) and the remittance payment methods linked
   * ({@value RemittanceHeaderHandler#MSG_ACCOUNT_NOT_ALLOWED}). Checked in that order, cheapest
   * first; the link check is the only query.
   *
   * @param account the financial account
   * @return the {@code AD_MESSAGE} key of the refusal, or {@code null}
   */
  String accountRefusal(FIN_FinancialAccount account) {
    return accountRefusal(account, false);
  }

  /**
   * {@link #accountRefusal(FIN_FinancialAccount)}, skipping the IBAN rule when the remittance
   * itself carries a valid IBAN (ETP-6247: its file uses its own, the account need not have one).
   *
   * @param account       the financial account
   * @param remittanceHasIban whether the write gives the remittance a valid IBAN of its own
   * @return the {@code AD_MESSAGE} key of the refusal, or {@code null}
   */
  String accountRefusal(FIN_FinancialAccount account, boolean remittanceHasIban) {
    String kindRefusal = accountKindRefusal(account);
    if (kindRefusal != null) {
      return kindRefusal;
    }
    if (!remittanceHasIban && !RemittanceHeaderHandler.hasValidIban(account)) {
      return RemittanceHeaderHandler.MSG_ACCOUNT_IBAN_REQUIRED;
    }
    if (!hasRemittanceMethods(account)) {
      return RemittanceHeaderHandler.MSG_ACCOUNT_NOT_ALLOWED;
    }
    return null;
  }

  /**
   * Why {@code account} cannot be chosen for a remittance at all, or {@code null} when it can: the
   * account selector's rule, and the {@code sepaFileData} and {@code prepareRemittanceAccount}
   * actions'. A Bank account ({@value RemittanceHeaderHandler#MSG_ACCOUNT_NOT_BANK}) in euros
   * ({@value RemittanceHeaderHandler#MSG_ACCOUNT_NOT_EUR}) with the remittance payment methods
   * linked ({@value RemittanceHeaderHandler#MSG_ACCOUNT_NOT_ALLOWED}), or a never-linked Bank
   * account in euros that the first header write provisions (CP-16 of ETP-6148); the IBAN is NOT
   * required here, since the user can give the account one from the remittance header. Saving the
   * remittance still needs it ({@link #accountRefusal}).
   *
   * @param account the financial account
   * @return the {@code AD_MESSAGE} key of the refusal, or {@code null}
   */
  String eligibilityRefusal(FIN_FinancialAccount account) {
    String kindRefusal = accountKindRefusal(account);
    if (kindRefusal != null) {
      return kindRefusal;
    }
    // CP-16 of ETP-6148: a never-linked Bank account is eligible; the first write provisions it.
    return hasRemittanceMethods(account) || isNeverLinkedBankAccount(account) ? null
        : RemittanceHeaderHandler.MSG_ACCOUNT_NOT_ALLOWED;
  }

  /**
   * The first two account rules, shared by {@link #accountRefusal} and {@link #eligibilityRefusal}
   * so they cannot disagree: a Bank account ({@value
   * RemittanceHeaderHandler#MSG_ACCOUNT_NOT_BANK}), then in euros ({@value
   * RemittanceHeaderHandler#MSG_ACCOUNT_NOT_EUR}, ETP-6247). No query.
   *
   * @param account the financial account
   * @return the {@code AD_MESSAGE} key of the refusal, or {@code null}
   */
  private String accountKindRefusal(FIN_FinancialAccount account) {
    if (!RemittanceHeaderHandler.TYPE_BANK.equals(account.getType())) {
      return RemittanceHeaderHandler.MSG_ACCOUNT_NOT_BANK;
    }
    return isEurAccount(account) ? null : RemittanceHeaderHandler.MSG_ACCOUNT_NOT_EUR;
  }

  boolean hasRemittanceMethods(FIN_FinancialAccount account) {
    return RemittanceSepaProvisioning.hasRemittanceMethodLink(account);
  }

  /** Seam over {@link RemittanceSepaProvisioning#isEurAccount} (ETP-6247). */
  boolean isEurAccount(FIN_FinancialAccount account) {
    return RemittanceSepaProvisioning.isEurAccount(account);
  }

  /**
   * Seam: whether {@code account} is a never-linked Bank account
   * ({@link RemittanceLazyProvisioning#isNeverLinkedBankAccount}). A pure read; the type selector
   * uses it to offer the client's remittance types for such an account.
   */
  boolean isNeverLinkedBankAccount(FIN_FinancialAccount account) {
    return RemittanceLazyProvisioning.isNeverLinkedBankAccount(account);
  }

  /**
   * Whether the caller's role can read the account's organization
   * ({@code OBContext.getReadableOrganizations()}), the rule the account selector applies. The
   * provisioning runs in admin mode, so this is checked before it, on top of the tenant check of
   * {@link #loadAccount}.
   *
   * @param account the financial account
   * @return whether its organization is readable
   */
  boolean canReadAccountOrganization(FIN_FinancialAccount account) {
    String orgId = account.getOrganization() != null ? account.getOrganization().getId() : null;
    return orgId != null && Arrays.asList(
        OBContext.getOBContext().getReadableOrganizations()).contains(orgId);
  }

  /**
   * Seam over {@link RemittanceLazyProvisioning#provisionIfNeverLinked}, shared by the header write
   * fallback ({@link #provisionIfNeverLinked}) and the {@code prepareRemittanceAccount} action
   * ({@link RemittanceAccountPreparation}). May throw; each caller handles a failure.
   *
   * @param account the financial account, may be {@code null}
   * @return what was done
   */
  RemittanceLazyProvisioning.LazyProvisioning provisionAccountForRemittances(
      FIN_FinancialAccount account) {
    return RemittanceLazyProvisioning.provisionIfNeverLinked(account);
  }

  /**
   * Seam, CP-16 of ETP-6148: provisions the account a header write names when it is a never-linked
   * Bank account ({@link RemittanceLazyProvisioning#provisionIfNeverLinked}). Never throws: a
   * failure, an account still unlinked afterwards, or a never-linked account of an organization the
   * caller cannot read ({@link #canReadAccountOrganization}; the provisioning runs in admin mode)
   * answers {@code false}, and the caller refuses the write with {@value
   * RemittanceHeaderHandler#MSG_ACCOUNT_NOT_ALLOWED} and rolls back. A linked account is never
   * refused here. An account not in euros is never provisioned (ETP-6247: the provisioning answers
   * {@code NOT_NEEDED} without writing) and passes here, so the write's own account rule ({@link
   * #accountRefusal}) refuses it with {@value RemittanceHeaderHandler#MSG_ACCOUNT_NOT_EUR}.
   *
   * @param accountId the account id the write body names
   * @return {@code false} only when the account needed the methods and did not get them
   */
  boolean provisionIfNeverLinked(String accountId) {
    try {
      FIN_FinancialAccount account = loadAccount(accountId);
      if (account != null && !canReadAccountOrganization(account)) {
        return !isNeverLinkedBankAccount(account);
      }
      return provisionAccountForRemittances(account)
          != RemittanceLazyProvisioning.LazyProvisioning.UNLINKABLE;
    } catch (RuntimeException e) {
      log.warn("Lazy remittance provisioning failed for account {}", accountId, e);
      return false;
    }
  }
}
