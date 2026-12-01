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

import java.util.Map;

import javax.servlet.http.HttpServletResponse;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.model.financialmgmt.payment.FIN_FinancialAccount;

import com.etendoerp.go.schemaforge.RemittanceLazyProvisioning.LazyProvisioning;
import com.etendoerp.go.schemaforge.util.NeoActionContract;
import com.etendoerp.go.schemaforge.util.NeoActionContract.Param;

/**
 * CP-16 of ETP-6148 — declared write action {@value #ACTION} of the remittance header: sets up a
 * never-linked Bank account for remittances (a Bank account created before the
 * {@code sepa-remittances} flag was on, or with it off, that never got the two remittance payment
 * methods). The SPA calls it when the user picks such an account in the header, and an agent
 * before saving a remittance with one, so the type selector then offers the types: for a client
 * that was never set up, the type selector has nothing to offer until this runs.
 *
 * <p>It runs {@link RemittanceLazyProvisioning#provisionIfNeverLinked}: the client setup only
 * when the client has no remittance types yet, then the account's two links. Idempotent: an
 * account already linked answers {@code NOT_NEEDED} after one count query. The header write keeps
 * the same provisioning as a fallback ({@link RemittanceHeaderWrites}).
 *
 * <p>POST only (405), behind the flag like the whole header (403), the contract's 422 without
 * {@value #P_ACCOUNT_ID}, 404 for an account the tenant does not own or whose organization the
 * caller cannot read (the account selector's rule; the provisioning runs in admin mode). The
 * record id is the
 * remittance or {@code new}; it is not read. Answers {@code {status, accountId}} with
 * {@code status} {@code NOT_NEEDED} or {@code PROVISIONED}. An account that is not, or cannot be
 * made, a remittance account answers 422 with the account rule's key
 * ({@value RemittanceHeaderHandler#MSG_ACCOUNT_NOT_BANK} for a Cash or Card account,
 * {@value RemittanceHeaderHandler#MSG_ACCOUNT_NOT_EUR} for an account not in euros, which the
 * provisioning never touches (ETP-6247, {@link RemittanceSepaProvisioning#isEurAccount}),
 * {@value RemittanceHeaderHandler#MSG_ACCOUNT_NOT_ALLOWED} otherwise: provisioning failed, left it
 * unlinked, or its links were deactivated when it left Bank), and nothing it wrote is kept: the
 * refusal is built first, then the transaction is rolled back unless a batch owns it (the batch
 * then rolls the whole set back).
 */
final class RemittanceAccountPreparation {

  private static final Logger log = LogManager.getLogger(RemittanceAccountPreparation.class);

  static final String ACTION = "prepareRemittanceAccount";
  static final String P_ACCOUNT_ID = "accountId";
  static final String KEY_STATUS = "status";
  static final String KEY_ACCOUNT_ID = "accountId";

  private static final int SC_UNPROCESSABLE = NeoActionContract.SC_UNPROCESSABLE;

  private RemittanceAccountPreparation() {
  }

  /** Declares {@value #ACTION} on the remittance header. */
  static void addContract(Map<String, NeoActionContract> contracts) {
    contracts.put(ACTION, NeoActionContract.write(ACTION,
        "Sets up a Bank account for SEPA remittances: creates the client's remittance setup when "
            + "it has none, then links the account to the two remittance payment methods. Call it "
            + "before saving a remittance with a financialAccount the remittanceType selector "
            + "offers no type for (a Bank account created before remittances were enabled). "
            + "Only accounts in euros (EUR) can be used for remittances. "
            + "Idempotent. Returns status NOT_NEEDED (already set up) or PROVISIONED, and "
            + "accountId. 422 ETGO_RemittanceAccountNotBank for a Cash or Card account, "
            + "ETGO_RemittanceAccountNotEur for an account not in euros (nothing is set up), "
            + "ETGO_RemittanceAccountNotAllowed when the account cannot be set up; nothing is "
            + "kept then.",
        Param.required(P_ACCOUNT_ID, NeoActionContract.TYPE_STRING,
            "Id of the financial account (the remittance's financialAccount)."))
        .withIdDescription("the id of the remittance, or new for one not saved yet"));
  }

  /** @return whether {@code action} is {@value #ACTION} */
  static boolean serves(String action) {
    return ACTION.equals(action);
  }

  /**
   * Runs {@value #ACTION}.
   *
   * @param handler the remittance header customization (its seams)
   * @param context the action request
   * @return the answer
   */
  static NeoResponse handle(RemittanceHeaderHandler handler, NeoContext context) {
    if (!"POST".equals(context.getHttpMethod())) {
      return NeoResponse.error(HttpServletResponse.SC_METHOD_NOT_ALLOWED,
          ACTION + " only supports POST");
    }
    OBContext.setAdminMode(true);
    try {
      JSONObject params = context.getRequestBody() != null ? context.getRequestBody()
          : new JSONObject();
      NeoResponse invalid = NeoActionContract.validate(handler.actionContracts(), ACTION,
          RemittanceHeaderActions.actionParams(handler, ACTION, params));
      if (invalid != null) {
        return invalid;
      }
      String accountId = StringUtils.trimToNull(params.optString(P_ACCOUNT_ID, null));
      FIN_FinancialAccount account = accountId != null ? handler.loadAccount(accountId) : null;
      // Provisioning runs in admin mode: an account of an organization the caller cannot read is
      // answered like one of another tenant (the account selector's rule).
      if (account == null || !handler.canReadAccountOrganization(account)) {
        return NeoResponse.error(HttpServletResponse.SC_NOT_FOUND, "Financial account not found");
      }
      return prepare(handler, account);
    } catch (JSONException e) {
      log.warn("{}: unreadable answer: {}", ACTION, e.getMessage());
      return NeoResponse.error(HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
          "Could not run " + ACTION + ". Please check logs for details.");
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /**
   * Provisions {@code account} and answers. Every refusal is built BEFORE the rollback (which
   * closes the session) and nothing loaded before it is used after it.
   */
  private static NeoResponse prepare(RemittanceHeaderHandler handler,
      FIN_FinancialAccount account) throws JSONException {
    String accountId = account.getId();
    LazyProvisioning outcome;
    try {
      outcome = handler.provisionAccountForRemittances(account);
    } catch (RuntimeException e) {
      log.warn("{} failed for account {}", ACTION, accountId, e);
      return refuse(handler, RemittanceHeaderHandler.MSG_ACCOUNT_NOT_ALLOWED);
    }
    if (outcome == LazyProvisioning.UNLINKABLE) {
      return refuse(handler, RemittanceHeaderHandler.MSG_ACCOUNT_NOT_ALLOWED);
    }
    // NOT_NEEDED also covers a Cash/Card account, an account not in euros (ETP-6247) and one whose
    // links were deactivated when it left Bank: none can be remitted on, so say so instead of
    // answering "nothing to do".
    String refusal = handler.eligibilityRefusal(account);
    if (refusal != null) {
      return refuse(handler, refusal);
    }
    JSONObject body = new JSONObject();
    body.put(KEY_STATUS, outcome.name());
    body.put(KEY_ACCOUNT_ID, accountId);
    return NeoResponse.ok(body);
  }

  private static NeoResponse refuse(RemittanceHeaderHandler handler, String key) {
    NeoResponse refusal = NeoMessageText.error(SC_UNPROCESSABLE, key);
    handler.rollbackRefusedWrite();
    return refusal;
  }
}
