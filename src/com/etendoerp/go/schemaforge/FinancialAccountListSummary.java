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

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import org.openbravo.model.financialmgmt.payment.FIN_FinancialAccount;

/**
 * Whole-set query behind the Cuentas list sidebar ({@code response.summary} of the
 * {@code financial-account} list). One grouped query over the very same filters as the list
 * ({@link NeoListAggregateQuery}), so the sidebar reflects the whole filtered set instead of the
 * loaded page. Folding into the organization currency and the JSON shape stay in
 * {@link FinancialAccountsPageHandler#buildSummaryFromGroups}.
 *
 * <p>Follows the filter literally: it does not skip inactive accounts. The list's default
 * "Estado = Activa" criterion already leaves archived accounts out; selecting "Archivada" makes the
 * sidebar show the archived balances.
 */
final class FinancialAccountListSummary {

  /** Server-side constant select for {@link NeoListAggregateQuery#groupBy}; alias {@code e}. */
  static final String SELECT = "e.currency.id, e.currency.iSOCode, sum(e.currentBalance), "
      + "count(case when e." + FIN_FinancialAccount.PROPERTY_ETGOPENDINGCOUNT
      + " > 0 then 1 end)";

  /** Server-side constant group-by matching {@link #SELECT}. */
  static final String GROUP_BY = "e.currency.id, e.currency.iSOCode";

  private FinancialAccountListSummary() {
  }

  /** One group of the grouped query: a currency of the filtered set. */
  static final class Group {
    /** The {@code C_Currency_ID} of the accounts in this group. */
    final String currencyId;
    /** The ISO code of that currency. */
    final String currencyIso;
    /** Sum of the accounts' current balance, in the original currency; never {@code null}. */
    final BigDecimal balance;
    /** Number of accounts of the group whose stored pending counter is greater than zero. */
    final long pendingAccounts;

    Group(String currencyId, String currencyIso, BigDecimal balance, long pendingAccounts) {
      this.currencyId = currencyId;
      this.currencyIso = currencyIso;
      this.balance = balance == null ? BigDecimal.ZERO : balance;
      this.pendingAccounts = pendingAccounts;
    }
  }

  /**
   * Runs the grouped query over the filtered set. Groups come back ordered by balance descending
   * and then by ISO code, so the sidebar's currency list is deterministic (the grouped query has
   * no inherent order).
   *
   * @param query the aggregate query of the list request
   * @return one group per currency
   */
  static List<Group> load(NeoListAggregateQuery query) {
    List<Group> groups = new ArrayList<>();
    for (Object[] row : query.groupBy(SELECT, GROUP_BY)) {
      groups.add(new Group((String) row[0], (String) row[1], (BigDecimal) row[2],
          row[3] == null ? 0L : ((Number) row[3]).longValue()));
    }
    groups.sort(Comparator.comparing((Group g) -> g.balance).reversed()
        .thenComparing(g -> g.currencyIso, Comparator.nullsLast(String::compareTo)));
    return groups;
  }
}
