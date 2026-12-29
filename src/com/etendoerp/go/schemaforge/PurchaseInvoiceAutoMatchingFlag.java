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
package com.etendoerp.go.schemaforge;

import org.openbravo.dal.core.OBContext;

import com.etendoerp.go.common.GoAccountResolver;
import com.etendoerp.go.featureflags.FeatureFlagContext;
import com.etendoerp.go.featureflags.GoFeatureFlags;

/**
 * ETP-6520 — the one gate of the {@value GoFeatureFlags#FLAG_PURCHASE_INVOICE_AUTO_MATCHING}
 * flag. Retiring the flag is a grep for this class. It is the <b>only</b> reader of the flag: never
 * evaluate the key anywhere else.
 *
 * <p><b>Per account.</b> {@link #isEnabled()} evaluates for the {@code ETGO_ACCOUNT} email of the
 * user completing the invoice ({@link GoAccountResolver#currentAccountEmail()}, published
 * lowercase as the {@code email} attribute by {@link FeatureFlagContext#forAccount}) and the tenant
 * of the current {@link OBContext}. It is never evaluated with an environment-wide context: this
 * flag is rolled out to specific accounts.
 *
 * <p><b>Where it is read.</b> On the request thread of the user, which is where every completion
 * runs (the Inbox confirm, REST, batch, MCP and the classic window all call
 * {@code ProcessInvoiceUtil} synchronously, so the {@code OBContext} user is the account owner's):
 * in {@code InvoiceCompletionMatchingHook} and in {@code PurchaseInvoiceMatchingReport}'s
 * Inbox-facing read. A caller that does not run as the account owner passes the values captured at
 * request entry to {@link #isEnabled(String, String)}.
 *
 * <p><b>Off is the default.</b> {@link GoFeatureFlags#isEnabled} answers {@code false} for an
 * unconfigured flag, an unreachable control plane and any evaluation error; neither method throws.
 */
public final class PurchaseInvoiceAutoMatchingFlag {

  private PurchaseInvoiceAutoMatchingFlag() {
  }

  /**
   * Whether the auto-matching is enabled for the current request user and tenant.
   *
   * @return {@code true} only when the flag resolves to on; {@code false} otherwise
   */
  public static boolean isEnabled() {
    return isEnabled(GoAccountResolver.currentAccountEmail(), currentClientId());
  }

  /**
   * Whether the auto-matching is enabled for an explicit account and tenant.
   *
   * @param accountEmail the {@code ETGO_ACCOUNT} email; blank is omitted, so an email rule does not
   *     match and the default stays off
   * @param clientId the tenant, published as {@link FeatureFlagContext#ATTRIBUTE_CLIENT_ID}; blank
   *     is omitted
   * @return {@code true} only when the flag resolves to on; {@code false} otherwise
   */
  public static boolean isEnabled(String accountEmail, String clientId) {
    return GoFeatureFlags.isEnabled(GoFeatureFlags.FLAG_PURCHASE_INVOICE_AUTO_MATCHING,
        FeatureFlagContext.forAccount(accountEmail)
            .with(FeatureFlagContext.ATTRIBUTE_CLIENT_ID, clientId));
  }

  /** The tenant of the current {@link OBContext}, or {@code null} when there is none. */
  private static String currentClientId() {
    try {
      OBContext obContext = OBContext.getOBContext();
      return obContext == null || obContext.getCurrentClient() == null
          ? null
          : obContext.getCurrentClient().getId();
    } catch (RuntimeException e) {
      return null; // targeting enrichment must never fail the request
    }
  }
}
