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

import java.util.Date;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.model.financialmgmt.payment.FIN_FinancialAccount;

import com.etendoerp.psd2.bank.integration.data.FinaccConnection;

/**
 * Small readers behind the {@code sync} and {@code syncStatus} answers of
 * {@code FinancialAccountBankConnectionHandler}: the id list of a status request, whether a recorded
 * result is stale, and the last sync date of an account.
 */
final class BankSyncStatusSupport {

  private BankSyncStatusSupport() {
  }

  /**
   * Adds {@code id} to {@code ids}, trimmed, unless it is blank.
   *
   * @param ids the target set
   * @param id  the raw id, possibly {@code null}
   */
  static void addTrimmed(Set<String> ids, String id) {
    String trimmed = StringUtils.trimToNull(id);
    if (trimmed != null) {
      ids.add(trimmed);
    }
  }

  /**
   * Whether the connection recorded a fetch (success or failure) after the recorded result.
   * Null dates, or no connection, never make the recorded result stale.
   */
  static boolean isOlderThanConnection(BankSyncResultStore.Result recorded,
      FinaccConnection connection) {
    if (connection == null) {
      return false;
    }
    Date newest = connection.getLastSuccessAt();
    Date failAt = connection.getLastFailAt();
    if (newest == null || (failAt != null && failAt.after(newest))) {
      newest = failAt;
    }
    return newest != null && recorded.getAt().isBefore(newest.toInstant());
  }

  /** ISO instant of the account's last successful sync, or JSON null when it never synced. */
  static Object lastSyncJson(FIN_FinancialAccount finAcc) {
    Date lastSync = finAcc.getPSD2LastSyncDate();
    return lastSync != null
        ? FinancialAccountBankConnectionSupport.formatInstant(lastSync)
        : JSONObject.NULL;
  }
}
