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

package com.etendoerp.go.payment;

import com.etendoerp.go.featureflags.FeatureFlagContext;
import com.etendoerp.go.featureflags.GoFeatureFlags;

/**
 * ETP-6322 — the one gate of Stripe Tax at the checkout (flag
 * {@value GoFeatureFlags#FLAG_STRIPE_TAX_CHECKOUT}).
 *
 * <p>Only {@link HostedCheckoutService} asks it, once per session it creates. On, the session asks
 * Stripe to charge the VAT and the buyer for a billing address and a tax id. Off, which is the
 * default and what every failure of the flag layer reads, the session is the one sold before
 * ETP-6322: no VAT, and Stripe Tax does not have to be configured.
 *
 * <p><b>It decides new sessions only.</b> What was paid with is told by each Stripe invoice
 * ({@code automatic_tax.enabled}), never by this flag: invoices with and without tax live together
 * whatever it says now, renewals of earlier subscriptions among them.
 */
final class StripeTaxCheckoutFlag {

  private StripeTaxCheckoutFlag() {
  }

  /**
   * Whether the checkout of an account charges the VAT through Stripe Tax.
   *
   * @param accountEmail the buyer's {@code ETGO_ACCOUNT} email, which a targeting rule can name;
   *     blank reads as no account
   * @return {@code true} only when the control plane positively switches it on for the account
   */
  static boolean isEnabled(String accountEmail) {
    return GoFeatureFlags.isEnabled(GoFeatureFlags.FLAG_STRIPE_TAX_CHECKOUT,
        FeatureFlagContext.forAccount(accountEmail));
  }
}
