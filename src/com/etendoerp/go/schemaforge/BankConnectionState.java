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

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.openbravo.model.common.geography.Country;
import org.openbravo.model.financialmgmt.payment.FIN_FinancialAccount;

import com.etendoerp.psd2.bank.integration.data.FinaccConnection;
import com.etendoerp.psd2.bank.integration.utils.BankIntegrationConstants;
import com.etendoerp.psd2.bank.integration.utils.SaltEdgeAccountLinkHelper;

/**
 * Where a financial account stands with its bank connection (PSD2 / Salt Edge), as the sync
 * endpoint and the {@code bankConnectionGuide} action tell it to the user and to agents.
 *
 * <p>Each state carries a stable {@code code}, a translated message for a person and a short next
 * step. The not-connected codes live in {@link BankSyncAnswerComposer}, next to the other codes of
 * the sync answer. The states, in the order {@link #of} decides them:</p>
 * <ul>
 *   <li>{@link #CASH} - a cash account: it has no bank connection;</li>
 *   <li>{@link #CONNECTED} - connected, with an active connection that is not stale;</li>
 *   <li>{@link #REAUTHORIZE_REQUIRED} - connected, with an active connection that is stale (the
 *       bank refuses its fetches): the account holder has to authenticate at the bank again;</li>
 *   <li>{@link #UNVERIFIED} - the account says connected but its active connection could not be
 *       found or read, or the state could not be read at all: nothing is claimed about it and a
 *       sync is not refused;</li>
 *   <li>{@link #DISCONNECTED_RECONNECTABLE} - not connected, but the Salt Edge link survives, so
 *       the account can be reconnected from the Etendo UI;</li>
 *   <li>{@link #NOT_CONNECTED} - never connected, and its country is Spain, so the Etendo UI
 *       offers "Conectar banco";</li>
 *   <li>{@link #CONNECTION_NOT_AVAILABLE_COUNTRY} - never connected, and its country is not Spain
 *       (or has none): the bank service is contracted for Spain only, so the Etendo UI does not
 *       offer "Conectar banco" until the account's country is Spain.</li>
 * </ul>
 */
enum BankConnectionState {

  CASH(BankSyncAnswerComposer.CODE_NOT_APPLICABLE_CASH, "psd2BankMsgNotApplicableCash",
      "psd2BankStepCash"),
  CONNECTED("BANK_CONNECTED", "psd2BankMsgConnected", "psd2BankStepConnected"),
  REAUTHORIZE_REQUIRED("BANK_REAUTHORIZE_REQUIRED", "psd2BankMsgReauthorizeRequired",
      "psd2BankStepReconnect"),
  UNVERIFIED("BANK_CONNECTION_UNVERIFIED", "psd2BankMsgUnverified", "psd2BankStepUnverified"),
  DISCONNECTED_RECONNECTABLE(BankSyncAnswerComposer.CODE_DISCONNECTED_RECONNECTABLE,
      "psd2BankMsgDisconnectedReconnectable", "psd2BankStepReconnect"),
  NOT_CONNECTED(BankSyncAnswerComposer.CODE_NOT_CONNECTED, "psd2BankMsgNotConnected",
      "psd2BankStepNotConnected"),
  CONNECTION_NOT_AVAILABLE_COUNTRY(BankSyncAnswerComposer.CODE_CONNECTION_NOT_AVAILABLE_COUNTRY,
      "psd2BankMsgNotAvailableCountry", "psd2BankStepNotAvailableCountry");

  private static final Logger log = LogManager.getLogger(BankConnectionState.class);

  /**
   * ISO code of the only country the bank connection service (Salt Edge) is contracted for. The
   * same rule as {@code SALT_EDGE_COUNTRY_ISO} in the SPA's {@code saltEdgeEligibility.js}
   * ({@code canConnectToSaltEdge}); keep both in lockstep.
   */
  private static final String BANK_CONNECTION_COUNTRY_ISO = "ES";

  /** The financial account type of a cash account. */
  private static final String TYPE_CASH = "C";

  private final String code;
  private final String messageKey;
  private final String nextStepKey;

  BankConnectionState(String code, String messageKey, String nextStepKey) {
    this.code = code;
    this.messageKey = messageKey;
    this.nextStepKey = nextStepKey;
  }

  /**
   * The state of an account. Total: it never throws. Whatever cannot be established is
   * {@link #UNVERIFIED} rather than a guess either way: a {@code null} account, a read that
   * fails, and an account that says connected but has no active connection row. Note that
   * {@code SaltEdgeAccountLinkHelper#getActiveConnectionForFinAcc} swallows its own errors and
   * answers {@code null}, so a failed read of the connection and a missing connection are the same
   * case here.
   *
   * @param account the financial account, may be {@code null}
   * @return the state, never {@code null}
   */
  static BankConnectionState of(FIN_FinancialAccount account) {
    if (account == null) {
      return UNVERIFIED;
    }
    try {
      if (TYPE_CASH.equals(account.getType())) {
        return CASH;
      }
      boolean connected = BankIntegrationConstants.FA_CONNECTION_STATUS_CONNECTED
          .equals(account.getPSD2ConnectionStatus());
      if (connected) {
        return connectedState(account);
      }
      if (StringUtils.isNotBlank(account.getPSD2SaltEdgeAccountID())) {
        // The Etendo UI offers Reconectar whatever the country.
        return DISCONNECTED_RECONNECTABLE;
      }
      return isConnectableCountry(account) ? NOT_CONNECTED : CONNECTION_NOT_AVAILABLE_COUNTRY;
    } catch (RuntimeException e) {
      // The class only: the message of a persistence error can carry data.
      log.debug("Could not read the bank connection state of an account ({})",
          e.getClass().getSimpleName());
      return UNVERIFIED;
    }
  }

  /**
   * Whether the account's stored country is the one the bank service is contracted for. A missing
   * country is not: it is unknown, not implicitly Spain (same reading as the SPA).
   */
  private static boolean isConnectableCountry(FIN_FinancialAccount account) {
    Country country = account.getCountry();
    String iso = country == null ? null : country.getISOCountryCode();
    return iso != null && BANK_CONNECTION_COUNTRY_ISO.equalsIgnoreCase(iso.trim());
  }

  /**
   * The state of an account that says connected: {@link #UNVERIFIED} when it has no active
   * connection row (or the row could not be read), {@link #REAUTHORIZE_REQUIRED} when that
   * connection is stale (Salt Edge still says active but the last fetch failed after the last
   * success), else {@link #CONNECTED}. A failure while judging the connection also gives
   * {@link #UNVERIFIED}.
   */
  private static BankConnectionState connectedState(FIN_FinancialAccount account) {
    try {
      FinaccConnection connection = SaltEdgeAccountLinkHelper.getActiveConnectionForFinAcc(account);
      if (connection == null) {
        return UNVERIFIED;
      }
      return SaltEdgeAccountLinkHelper.isConnectionStale(connection) ? REAUTHORIZE_REQUIRED
          : CONNECTED;
    } catch (RuntimeException e) {
      log.debug("Could not read the active bank connection of an account ({})",
          e.getClass().getSimpleName());
      return UNVERIFIED;
    }
  }

  /** The stable code of this state, as the sync answer and the guide carry it. */
  String getCode() {
    return code;
  }

  /**
   * Whether a sync of an account in this state has a live bank connection to run on. {@code false}
   * for the four states where it is refused before any call to the bank.
   */
  boolean blocksSync() {
    return this == CASH || this == DISCONNECTED_RECONNECTABLE || this == NOT_CONNECTED
        || this == CONNECTION_NOT_AVAILABLE_COUNTRY;
  }

  /**
   * The translated sentence for a person that says where the account stands and, when something
   * is needed, the menu option to use (Conectar banco, Reconectar).
   *
   * @param accountName the account's name
   * @param language    the request language
   * @return the message
   */
  String message(String accountName, String language) {
    return NeoHints.text(messageKey, language, accountName);
  }

  /**
   * The translated short sentence that says what the user does next.
   *
   * @param language the request language
   * @return the next step
   */
  String nextStep(String language) {
    return NeoHints.text(nextStepKey, language);
  }
}
