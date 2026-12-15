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

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.erpCommon.utility.OBMessageUtils;
import org.openbravo.model.financialmgmt.payment.FIN_FinancialAccount;

import com.etendoerp.psd2.bank.integration.utils.AccountTransactionsSync;
import com.etendoerp.psd2.bank.integration.utils.BankIntegrationConstants;
import com.etendoerp.psd2.bank.integration.utils.ConnectionRefresher.Outcome;

/**
 * Composes the answer of a bank sync that asked Salt Edge to refresh first (ETP-6500): the status,
 * the stable code and the translated message that go with the PSD2 module's classified result, plus
 * the module's own warning lines. Split out of {@code FinancialAccountBankConnectionHandler}, which
 * keeps the sync entry point.
 */
final class BankSyncAnswerComposer {

  private static final Logger log = LogManager.getLogger(BankSyncAnswerComposer.class);

  static final String KEY_IMPORTED_COUNT = "importedCount";
  static final String KEY_REFRESH_OUTCOME = "refreshOutcome";
  static final String KEY_NEXT_REFRESH_IN_MINUTES = "nextRefreshInMinutes";
  /** Stable codes of the answer. */
  static final String CODE_NO_NEW_TRANSACTIONS = "BANK_SYNC_NO_NEW_TRANSACTIONS";
  static final String CODE_REFRESH_IN_PROGRESS = "BANK_REFRESH_IN_PROGRESS";
  static final String CODE_REFRESH_COOLDOWN = "BANK_REFRESH_COOLDOWN";
  static final String CODE_RECONNECT_REQUIRED = "BANK_RECONNECT_REQUIRED";
  static final String CODE_REFRESH_FAILED = "BANK_REFRESH_FAILED";
  /** The account is a cash account: it has no bank connection to sync. */
  static final String CODE_NOT_APPLICABLE_CASH = "BANK_NOT_APPLICABLE_CASH";
  /** The account was never connected to a bank. */
  static final String CODE_NOT_CONNECTED = "BANK_NOT_CONNECTED";
  /** The account was never connected and its country is not one the bank service is contracted for. */
  static final String CODE_CONNECTION_NOT_AVAILABLE_COUNTRY = "BANK_CONNECTION_NOT_AVAILABLE_COUNTRY";
  /** The account was connected and then disconnected, but its bank link survives: it can be reconnected. */
  static final String CODE_DISCONNECTED_RECONNECTABLE = "BANK_DISCONNECTED_RECONNECTABLE";

  private BankSyncAnswerComposer() {
  }

  /**
   * The answer of a refresh-first sync (ETP-6500) that ran, over the PSD2 module's classified
   * result. A failed import ({@code ERROR}) and a connection that must be reconnected win over the
   * refresh outcome; otherwise the outcome picks the code and the translated message, and a
   * non-zero {@code importedCount} is always reported first.
   *
   * <table>
   * <caption>Answer per case</caption>
   * <tr><td>refreshed, X &gt; 0 imported</td><td>OK</td><td>no code</td></tr>
   * <tr><td>refreshed, nothing new</td><td>OK</td><td>{@code BANK_SYNC_NO_NEW_TRANSACTIONS}</td></tr>
   * <tr><td>still running (20 s) or 409</td><td>WARNING</td><td>{@code BANK_REFRESH_IN_PROGRESS}</td></tr>
   * <tr><td>cooldown (406)</td><td>WARNING</td><td>{@code BANK_REFRESH_COOLDOWN}</td></tr>
   * <tr><td>refresh failed</td><td>WARNING</td><td>{@code BANK_REFRESH_FAILED}</td></tr>
   * <tr><td>must reconnect</td><td>ERROR</td><td>{@code BANK_RECONNECT_REQUIRED}</td></tr>
   * </table>
   *
   * <p>Any other result (the import itself failed, or the connection is stale or went inactive)
   * keeps the run's status and the module's message, as without the flag. When the module warned
   * for a reason of its own (stale or inactive connection, fetch-interval warning on a run that
   * imported nothing) and the refresh outcome has its own code (cooldown, in progress, failed), the
   * module's line is appended to the refresh sentence so the reason reaches the user. The line is
   * reworded into the request language by {@code ClassicMessageRemap} (group D), not here.</p>
   */
  static void compose(JSONObject data, AccountTransactionsSync.SyncResult result,
      StringBuilder messages, String language, FIN_FinancialAccount finAcc) throws JSONException {
    Outcome outcome = result.getRefreshOutcome();
    int imported = result.getImportedCount();
    Long minutes = result.getMinutesUntilNextRefresh();
    data.put(KEY_IMPORTED_COUNT, imported);
    data.put(KEY_REFRESH_OUTCOME, outcome.name());
    data.put(KEY_NEXT_REFRESH_IN_MINUTES, minutes != null ? minutes : JSONObject.NULL);
    String status = result.getStatus();
    String importedText = importedCountText(imported, language);
    // A WARNING toast must always carry its reason: the module's own warning lines (stale or
    // inactive connection, fetch error, the ETP-5181 fetch-interval warning...) follow the sentence
    // of the answer instead of being dropped, in EVERY branch whose final status is WARNING. The
    // purely success or count lines are not reasons and are removed (moduleWarningLines). The lines
    // are reworded into the request language on the way out by ClassicMessageRemap (group D).
    String moduleReason = moduleWarningLines(messages, finAcc);
    String warning = BankIntegrationConstants.WARNING;
    if (outcome == Outcome.RECONNECT_REQUIRED) {
      putAnswer(data, FinancialAccountBankConnectionHandler.SYNC_STATUS_ERROR, CODE_RECONNECT_REQUIRED,
          importedText + NeoHints.text("psd2BankSyncReconnectRequired", language));
    } else if (BankIntegrationConstants.ERROR.equals(status)) {
      putAnswer(data, FinancialAccountBankConnectionHandler.SYNC_STATUS_ERROR, null, messages.toString().trim());
    } else if (outcome == Outcome.COOLDOWN) {
      putAnswer(data, warning, CODE_REFRESH_COOLDOWN,
          importedText + cooldownText(minutes, language) + moduleReason);
    } else if (outcome == Outcome.STILL_RUNNING || outcome == Outcome.ALREADY_PROCESSING) {
      putAnswer(data, warning, CODE_REFRESH_IN_PROGRESS,
          importedText + NeoHints.text("psd2BankSyncRefreshInProgress", language) + moduleReason);
    } else if (outcome == Outcome.FAILED) {
      putAnswer(data, warning, CODE_REFRESH_FAILED,
          importedText + NeoHints.text("psd2BankSyncRefreshFailed", language) + moduleReason);
    } else if (imported > 0) {
      putAnswer(data, FinancialAccountBankConnectionHandler.wireSyncStatus(status), null, importedText.trim() + moduleReason);
    } else if (result.isNoNewTransactions()) {
      // Nothing new is OK, unless the module warned about something else (the fetch-interval
      // warning): then it is a WARNING that states it.
      putAnswer(data, moduleReason.isEmpty() ? FinancialAccountBankConnectionHandler.SYNC_STATUS_OK : warning, CODE_NO_NEW_TRANSACTIONS,
          NeoHints.text("psd2BankSyncNoNewTransactions", language) + moduleReason);
    } else {
      putAnswer(data, FinancialAccountBankConnectionHandler.wireSyncStatus(status), null, messages.toString().trim());
    }
  }

  /**
   * The answer of a sync that was refused because the account has no live bank connection to sync
   * (never connected, disconnected but reconnectable, or a cash account): {@code status ERROR},
   * the state's stable {@code code} and a translated message that names the account and the menu
   * option that fixes it. The message is written for a person (the SPA shows it as it is).
   *
   * @param data     the answer being built
   * @param state    the account's state, one that {@link BankConnectionState#blocksSync()}
   * @param finAcc   the account
   * @param language the request language
   * @throws JSONException when the answer cannot be built
   */
  static void composeNotConnected(JSONObject data, BankConnectionState state,
      FIN_FinancialAccount finAcc, String language) throws JSONException {
    putAnswer(data, FinancialAccountBankConnectionHandler.SYNC_STATUS_ERROR, state.getCode(),
        state.message(finAcc.getName(), language));
  }

  /**
   * Puts the {@code status}, the {@code code} (only when there is one) and the {@code message} of
   * a sync answer.
   */
  private static void putAnswer(JSONObject data, String status, String code, String message)
      throws JSONException {
    data.put(FinancialAccountBankConnectionHandler.ACTION_STATUS, status);
    if (code != null) {
      data.put(FinancialAccountBankConnectionHandler.KEY_CODE, code);
    }
    data.put(FinancialAccountBankConnectionHandler.KEY_MESSAGE, message);
  }

  /**
   * The "N movements were imported" sentence of a refresh-first answer followed by a space, or
   * empty when nothing was imported.
   */
  private static String importedCountText(int imported, String language) {
    if (imported <= 0) {
      return "";
    }
    String key = imported == 1 ? "psd2BankSyncImportedOne" : "psd2BankSyncImportedMany";
    return NeoHints.text(key, language, String.valueOf(imported)) + " ";
  }

  /**
   * The cooldown sentence: with the minutes Salt Edge reported when it did, without them
   * otherwise.
   */
  private static String cooldownText(Long minutes, String language) {
    return minutes != null
        ? NeoHints.text("psd2BankSyncCooldown", language, String.valueOf(minutes))
        : NeoHints.text("psd2BankSyncCooldownUnknown", language);
  }

  /**
   * The module's warning lines of a run, minus the purely success or count ones, as a suffix (a
   * leading space) for the sentence of the answer; empty when nothing remains. Dropped, because they
   * only repeat what the answer already says: {@code PSD2_TransactionsObtained} ("transactions
   * obtained") and {@code PSD2_NoNewTransactionsFound}. They are recognised by their resolved text
   * for this account, line by line. Everything else the module wrote stays: the fetch-interval
   * warning, the stale or inactive connection, a per-connection fetch error, the line-date warning.
   * Never throws: when the benign texts cannot be resolved the lines are kept.
   */
  private static String moduleWarningLines(StringBuilder messages, FIN_FinancialAccount finAcc) {
    if (StringUtils.isBlank(messages)) {
      return "";
    }
    Set<String> benign = new LinkedHashSet<>();
    try {
      String[] args = { finAcc.getName() };
      benign.add(StringUtils.trimToEmpty(OBMessageUtils.getI18NMessage("PSD2_TransactionsObtained", args)));
      benign.add(StringUtils.trimToEmpty(
          OBMessageUtils.getI18NMessage("PSD2_NoNewTransactionsFound", args)));
    } catch (RuntimeException e) {
      log.debug("Could not resolve the benign PSD2 sync lines: {}", e.getMessage());
    }
    List<String> kept = new ArrayList<>();
    for (String line : messages.toString().split("\\n")) {
      String trimmed = line.trim();
      if (!trimmed.isEmpty() && !benign.contains(trimmed)) {
        kept.add(trimmed);
      }
    }
    return kept.isEmpty() ? "" : " " + String.join(" ", kept);
  }
}
