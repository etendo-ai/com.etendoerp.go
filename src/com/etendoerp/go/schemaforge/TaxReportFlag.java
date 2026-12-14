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
 * All portions are Copyright © 2021–2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */

package com.etendoerp.go.schemaforge;

import com.etendoerp.go.common.GoAccountResolver;
import com.etendoerp.go.featureflags.FeatureFlagContext;
import com.etendoerp.go.featureflags.GoFeatureFlags;

/**
 * ETP-6618 — the one gate of the {@value GoFeatureFlags#FLAG_DYNAMIC_TAX_REPORT} flag (the Tax
 * Report on the dynamic report engine). Retiring the flag is a grep for this class. It is the
 * <b>only</b> reader of the flag: never evaluate the key anywhere else.
 *
 * <p><b>Evaluate at request entry.</b> {@link #isEnabled()} resolves the account from the
 * {@code OBContext} user, which exists only while the request runs as the account owner.
 *
 * <p><b>Off is the default.</b> {@link GoFeatureFlags#isEnabled} answers {@code false} for an
 * unconfigured flag, an unreachable control plane and any evaluation error; no method throws.
 *
 * <p><b>Per account.</b> The context is {@code FeatureFlagContext.forAccount(<ETGO_ACCOUNT email>)},
 * the same identity {@code SFWindowAccessMap} evaluates for {@code capabilities.dynamicTaxReport},
 * so the view the browser opens and the answer the handler builds always agree.
 *
 * <p><b>What it gates:</b> {@code TaxReportHandler} — on, it reads the view parameters
 * ({@code groupBy}, {@code taxIds}, {@code taxCategoryIds}, {@code search}, {@code sort},
 * {@code sortDirection}), answers the {@code view} block only (no classic {@code purchase} /
 * {@code sales} sections) and declares those parameters to the MCP ({@code generate_tax_report}),
 * dropping {@code taxId}, {@code showDetails}, {@code groupByBp}, {@code bpNameType},
 * {@code taxType} (always the deductible taxes) and {@code currencyId} (always the organization's
 * currency), with {@code transactionType} defaulting to {@code S}. Off, the
 * handler answers and declares exactly what it did before ETP-6618. Independent of
 * {@code dynamic-reports} and {@code dynamic-balance-reports}.
 */
public final class TaxReportFlag {

  private TaxReportFlag() {
  }

  /**
   * Whether the dynamic Tax Report is enabled for the current request user, targeted on the
   * {@code ETGO_ACCOUNT} email resolved by {@link GoAccountResolver#currentAccountEmail()}. Call it
   * at request entry only.
   *
   * @return {@code true} only when the flag resolves to on; {@code false} otherwise
   */
  public static boolean isEnabled() {
    return isEnabledFor(GoAccountResolver.currentAccountEmail());
  }

  /**
   * Whether the dynamic Tax Report is enabled for an account the caller has already resolved. Used
   * by {@code SFWindowAccessMap}, which republishes this answer as
   * {@code capabilities.dynamicTaxReport}, so the browser never evaluates the flag itself.
   *
   * @param accountEmail the {@code ETGO_ACCOUNT} email; blank or {@code null} means no account,
   *     which no per-account rule matches, so the default stays off
   * @return {@code true} only when the flag resolves to on; {@code false} otherwise
   */
  public static boolean isEnabledFor(String accountEmail) {
    return GoFeatureFlags.isEnabled(GoFeatureFlags.FLAG_DYNAMIC_TAX_REPORT,
        FeatureFlagContext.forAccount(accountEmail));
  }
}
