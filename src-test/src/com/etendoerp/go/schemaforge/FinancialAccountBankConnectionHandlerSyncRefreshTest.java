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

import static com.etendoerp.go.schemaforge.BankConnectionHandlerTestSupport.ACCOUNT_ID;
import static com.etendoerp.go.schemaforge.BankConnectionHandlerTestSupport.PARAM_ACCOUNT_ID;
import static com.etendoerp.go.schemaforge.BankConnectionHandlerTestSupport.account;
import static com.etendoerp.go.schemaforge.BankConnectionHandlerTestSupport.postContext;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import org.codehaus.jettison.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.mockito.junit.MockitoJUnitRunner;
import org.openbravo.dal.core.OBContext;
import org.openbravo.erpCommon.utility.OBMessageUtils;
import org.openbravo.model.financialmgmt.payment.FIN_FinancialAccount;

import com.etendoerp.go.schemaforge.util.NeoLanguage;
import com.etendoerp.psd2.bank.integration.utils.AccountTransactionsSync;
import com.etendoerp.psd2.bank.integration.utils.AccountTransactionsSync.SyncResult;
import com.etendoerp.psd2.bank.integration.utils.BankIntegrationConstants;
import com.etendoerp.psd2.bank.integration.utils.ConnectionRefresher.Outcome;

/**
 * The {@code sync} action of {@link FinancialAccountBankConnectionHandler} with the
 * {@code psd2-sync-refresh} flag ({@link Psd2SyncRefreshFlag}): the refresh-first answer
 * ({@code putRefreshFirstAnswer}) and its flag-off twin.
 *
 * <p>Flag on: one case per row of the outcome table of the handler (refreshed with one, with many
 * and with no new movement, with and without a leftover module warning; cooldown with and without
 * minutes; refresh still running or already processing, which is never {@code IN_PROGRESS};
 * failed; reconnect required, which wins over an {@code ERROR} import; an {@code ERROR} import that
 * keeps the module's lines), the module's warning lines appended in every {@code WARNING} branch
 * with the benign ones ({@code PSD2_TransactionsObtained}, {@code PSD2_NoNewTransactionsFound})
 * dropped, {@code importedCount}, {@code refreshOutcome} and {@code nextRefreshInMinutes} always
 * present, and the code stored with the result so {@code syncStatus} shows it. Flag off: the
 * two-argument fetch, none of the new fields, no code stored.
 *
 * <p>The PSD2 module's sync, the flag and the language are mocked statically; the hint texts are
 * the real English catalog ones. The sibling classes of the handler cover the routing and the
 * other actions; this one is split off by behavior (the routing class is at its size limit).
 *
 * @covers com.etendoerp.go.schemaforge.FinancialAccountBankConnectionHandler
 * @covers com.etendoerp.go.schemaforge.BankSyncResultStore
 * @covers com.etendoerp.go.schemaforge.BankSyncAnswerComposer
 */
@RunWith(MockitoJUnitRunner.Silent.class)
public class FinancialAccountBankConnectionHandlerSyncRefreshTest {

  private static final String LANG = "en_US";
  private static final String KEY_STATUS = "status";
  private static final String KEY_CODE = "code";
  private static final String KEY_MESSAGE = "message";
  private static final String BENIGN_OBTAINED = "Transactions obtained for Main.";
  private static final String BENIGN_NO_NEWS = "No new transactions found for Main.";
  private static final String REASON = "The connection for account Main is stale.";

  private FinancialAccountBankConnectionHandler handler;

  @Before
  public void setUp() {
    handler = spy(new FinancialAccountBankConnectionHandler());
    doNothing().when(handler).doRollbackAndClose();
    BankSyncResultStore.clear();
  }

  @After
  public void tearDown() {
    BankSyncResultStore.clear();
    Mockito.framework().clearInlineMocks();
  }

  // ------------------------------------------------------------------ helpers

  /** What a run of the handler left: the data of the answer and how the module was called. */
  private static final class Run {
    private JSONObject data;
    private boolean usedThreeArgumentFetch;
    private boolean usedTwoArgumentFetch;
  }

  private static String text(String key, String... args) {
    return NeoHints.text(key, LANG, args);
  }

  /**
   * Runs the sync action.
   *
   * @param flag whether the flag reads on
   * @param result what the module answers
   * @param bufferLines the lines the module writes in the message buffer
   * @param benignLookupFails whether resolving the benign texts throws
   * @return the run
   */
  private Run run(boolean flag, SyncResult result, boolean benignLookupFails,
      String... bufferLines) throws Exception {
    FIN_FinancialAccount finAcc = account(ACCOUNT_ID);
    when(finAcc.getName()).thenReturn("Main");
    doReturn(finAcc).when(handler).loadAccount(ACCOUNT_ID);
    Run run = new Run();
    try (MockedStatic<OBContext> obContext = mockStatic(OBContext.class);
        MockedStatic<NeoLanguage> lang = mockStatic(NeoLanguage.class);
        MockedStatic<Psd2SyncRefreshFlag> gate = mockStatic(Psd2SyncRefreshFlag.class);
        MockedStatic<OBMessageUtils> msgs = mockStatic(OBMessageUtils.class);
        MockedStatic<AccountTransactionsSync> sync = mockStatic(AccountTransactionsSync.class)) {
      BankConnectionHandlerTestSupport.stubObContext(obContext);
      lang.when(NeoLanguage::currentCode).thenReturn(LANG);
      gate.when(Psd2SyncRefreshFlag::isEnabled).thenReturn(flag);
      if (benignLookupFails) {
        msgs.when(() -> OBMessageUtils.getI18NMessage(any(String.class), any(String[].class)))
            .thenThrow(new IllegalStateException("catalog unavailable"));
      } else {
        msgs.when(() -> OBMessageUtils.getI18NMessage(eq("PSD2_TransactionsObtained"),
            any(String[].class))).thenReturn(BENIGN_OBTAINED);
        msgs.when(() -> OBMessageUtils.getI18NMessage(eq("PSD2_NoNewTransactionsFound"),
            any(String[].class))).thenReturn(BENIGN_NO_NEWS);
      }
      sync.when(() -> AccountTransactionsSync.fetchAccountTransactionsWithResult(any(), any(),
          anyBoolean())).thenAnswer(inv -> {
            run.usedThreeArgumentFetch = Boolean.TRUE.equals(inv.getArgument(2));
            return fill(inv.getArgument(1), result, bufferLines);
          });
      sync.when(() -> AccountTransactionsSync.fetchAccountTransactionsWithResult(any(), any()))
          .thenAnswer(inv -> {
            run.usedTwoArgumentFetch = true;
            return fill(inv.getArgument(1), result, bufferLines);
          });

      NeoResponse response = handler.handle(postContext("sync",
          new JSONObject().put(PARAM_ACCOUNT_ID, ACCOUNT_ID)));

      assertEquals(200, response.getHttpStatus());
      run.data = response.getBody().getJSONObject("response").getJSONObject("data");
    }
    return run;
  }

  private static SyncResult fill(StringBuilder buffer, SyncResult result, String[] lines) {
    for (String line : lines) {
      buffer.append(line).append("\n");
    }
    return result;
  }

  private Run on(SyncResult result, String... bufferLines) throws Exception {
    return run(true, result, false, bufferLines);
  }

  private static SyncResult result(String status, int imported, Outcome outcome, Long minutes,
      boolean noNew) {
    return new SyncResult(status, false, imported, outcome, minutes, noNew);
  }

  private static void assertAnswer(Run run, String status, String code, String message)
      throws Exception {
    assertEquals(status, run.data.getString(KEY_STATUS));
    if (code == null) {
      assertFalse("no code expected: " + run.data, run.data.has(KEY_CODE));
    } else {
      assertEquals(code, run.data.getString(KEY_CODE));
    }
    assertEquals(message, run.data.getString(KEY_MESSAGE));
  }

  // ------------------------------------------------------------------ the module is asked to refresh

  /** Flag on: the module is called with refreshFirst true, once, and not the two-argument way. */
  @Test
  public void flagOnAsksTheModuleToRefreshFirst() throws Exception {
    Run run = on(result(BankIntegrationConstants.SUCCESS, 1, Outcome.REFRESHED, null, false),
        BENIGN_OBTAINED);

    assertTrue(run.usedThreeArgumentFetch);
    assertFalse(run.usedTwoArgumentFetch);
  }

  /** Flag off: the exact two-argument call, no refresh, none of the new fields, no code stored. */
  @Test
  public void flagOffKeepsTheTwoArgumentCallAndTheAnswerOfBefore() throws Exception {
    Run run = run(false, result(BankIntegrationConstants.SUCCESS, 3, Outcome.NOT_REQUESTED, null,
        false), false, "  3 transactions imported  ");

    assertTrue(run.usedTwoArgumentFetch);
    assertFalse(run.usedThreeArgumentFetch);
    assertAnswer(run, "OK", null, "3 transactions imported");
    assertFalse(run.data.has("importedCount"));
    assertFalse(run.data.has("refreshOutcome"));
    assertFalse(run.data.has("nextRefreshInMinutes"));
    BankSyncResultStore.Result stored = BankSyncResultStore.last(ACCOUNT_ID);
    assertEquals("OK", stored.getStatus());
    assertNull(stored.getCode());
  }

  /** Flag off: a WARNING keeps its module message, as before the flag. */
  @Test
  public void flagOffKeepsAWarningWithTheModuleMessage() throws Exception {
    Run run = run(false, result(BankIntegrationConstants.WARNING, 0, Outcome.NOT_REQUESTED, null,
        true), false, BENIGN_NO_NEWS);

    assertAnswer(run, "WARNING", null, BENIGN_NO_NEWS);
    assertNull(BankSyncResultStore.last(ACCOUNT_ID).getCode());
  }

  // ------------------------------------------------------------------ refreshed

  /** Refreshed, one movement imported: OK, no code, the "one movement" sentence only. */
  @Test
  public void refreshedWithOneImportedIsOkWithoutACode() throws Exception {
    Run run = on(result(BankIntegrationConstants.SUCCESS, 1, Outcome.REFRESHED, null, false),
        BENIGN_OBTAINED);

    assertAnswer(run, "OK", null, "One new bank movement was imported.");
    assertEquals(1, run.data.getInt("importedCount"));
    assertEquals("REFRESHED", run.data.getString("refreshOutcome"));
    assertTrue(run.data.isNull("nextRefreshInMinutes"));
  }

  /** Refreshed, several imported: OK, the count in the sentence. */
  @Test
  public void refreshedWithManyImportedIsOkWithTheCount() throws Exception {
    Run run = on(result(BankIntegrationConstants.SUCCESS, 3, Outcome.REFRESHED, null, false),
        BENIGN_OBTAINED);

    assertAnswer(run, "OK", null, "3 new bank movements were imported.");
    assertEquals(3, run.data.getInt("importedCount"));
  }

  /** Imported, but the module also warned (fetch interval): WARNING with the reason after it. */
  @Test
  public void importedWithALeftoverModuleWarningIsAWarningThatStatesIt() throws Exception {
    Run run = on(result(BankIntegrationConstants.WARNING, 2, Outcome.REFRESHED, null, false),
        BENIGN_OBTAINED, REASON);

    assertAnswer(run, "WARNING", null, "2 new bank movements were imported. " + REASON);
  }

  /** Refreshed, nothing new, nothing else wrong: OK with the no-news code (never a WARNING). */
  @Test
  public void refreshedWithNothingNewIsOkWithTheNoNewTransactionsCode() throws Exception {
    Run run = on(result(BankIntegrationConstants.WARNING, 0, Outcome.REFRESHED, null, true),
        BENIGN_NO_NEWS);

    assertAnswer(run, "OK", "BANK_SYNC_NO_NEW_TRANSACTIONS", text("psd2BankSyncNoNewTransactions"));
    assertEquals(0, run.data.getInt("importedCount"));
  }

  /** Nothing new with a module warning of its own: WARNING, same code, the reason follows. */
  @Test
  public void nothingNewWithALeftoverModuleWarningIsAWarningWithTheReason() throws Exception {
    Run run = on(result(BankIntegrationConstants.WARNING, 0, Outcome.REFRESHED, null, true),
        REASON, BENIGN_NO_NEWS);

    assertAnswer(run, "WARNING", "BANK_SYNC_NO_NEW_TRANSACTIONS",
        text("psd2BankSyncNoNewTransactions") + " " + REASON);
  }

  /** Refreshed, nothing imported and not the benign case (stale connection): the module's answer. */
  @Test
  public void refreshedWithoutImportsAndNotNoNewsKeepsTheModuleStatusAndMessage() throws Exception {
    Run run = on(result(BankIntegrationConstants.WARNING, 0, Outcome.REFRESHED, null, false),
        REASON);

    assertAnswer(run, "WARNING", null, REASON);
  }

  // ------------------------------------------------------------------ cooldown / running / failed

  /** Cooldown with the minutes Salt Edge reported. */
  @Test
  public void cooldownWithMinutesIsAWarningWithTheMinutes() throws Exception {
    Run run = on(result(BankIntegrationConstants.WARNING, 0, Outcome.COOLDOWN, 4L, true),
        BENIGN_NO_NEWS);

    assertAnswer(run, "WARNING", "BANK_REFRESH_COOLDOWN", text("psd2BankSyncCooldown", "4"));
    assertTrue(run.data.getString(KEY_MESSAGE).contains("4 minutes"));
    assertEquals("COOLDOWN", run.data.getString("refreshOutcome"));
    assertEquals(4, run.data.getInt("nextRefreshInMinutes"));
  }

  /** Cooldown without minutes: the generic sentence and a null countdown. */
  @Test
  public void cooldownWithoutMinutesIsAWarningWithTheGenericSentence() throws Exception {
    Run run = on(result(BankIntegrationConstants.WARNING, 0, Outcome.COOLDOWN, null, true),
        BENIGN_NO_NEWS);

    assertAnswer(run, "WARNING", "BANK_REFRESH_COOLDOWN", text("psd2BankSyncCooldownUnknown"));
    assertTrue(run.data.isNull("nextRefreshInMinutes"));
  }

  /** A refresh still running, or already being processed, is WARNING, never IN_PROGRESS. */
  @Test
  public void aRefreshInProgressIsAWarningNeverInProgress() throws Exception {
    for (Outcome outcome : new Outcome[] {Outcome.STILL_RUNNING, Outcome.ALREADY_PROCESSING}) {
      BankSyncResultStore.clear();
      Run run = on(result(BankIntegrationConstants.WARNING, 0, outcome, null, true),
          BENIGN_NO_NEWS);

      assertAnswer(run, "WARNING", "BANK_REFRESH_IN_PROGRESS",
          text("psd2BankSyncRefreshInProgress"));
      assertFalse("IN_PROGRESS".equals(run.data.getString(KEY_STATUS)));
      assertEquals(outcome.name(), run.data.getString("refreshOutcome"));
      // being a real result, it is stored (an IN_PROGRESS answer never is)
      assertEquals("BANK_REFRESH_IN_PROGRESS", BankSyncResultStore.last(ACCOUNT_ID).getCode());
    }
  }

  /** A failed refresh: WARNING with its own code; what Salt Edge held was imported. */
  @Test
  public void aFailedRefreshIsAWarningWithTheRefreshFailedCode() throws Exception {
    Run run = on(result(BankIntegrationConstants.SUCCESS, 2, Outcome.FAILED, null, false),
        BENIGN_OBTAINED);

    assertAnswer(run, "WARNING", "BANK_REFRESH_FAILED",
        "2 new bank movements were imported. " + text("psd2BankSyncRefreshFailed"));
  }

  /** Every WARNING branch appends the module's reason, and drops the benign lines. */
  @Test
  public void everyWarningBranchAppendsTheModuleReasonAndDropsTheBenignLines() throws Exception {
    String[][] cases = {
        {"COOLDOWN", text("psd2BankSyncCooldown", "4")},
        {"STILL_RUNNING", text("psd2BankSyncRefreshInProgress")},
        {"ALREADY_PROCESSING", text("psd2BankSyncRefreshInProgress")},
        {"FAILED", text("psd2BankSyncRefreshFailed")}};
    for (String[] c : cases) {
      Run run = on(result(BankIntegrationConstants.WARNING, 0, Outcome.valueOf(c[0]), 4L, false),
          BENIGN_OBTAINED, REASON, BENIGN_NO_NEWS);

      assertEquals(c[0], c[1] + " " + REASON, run.data.getString(KEY_MESSAGE));
    }
  }

  /** Several module lines are all kept, in order, on one line, whitespace trimmed. */
  @Test
  public void severalModuleLinesAreKeptInOrderOnOneLine() throws Exception {
    Run run = on(result(BankIntegrationConstants.WARNING, 0, Outcome.FAILED, null, false),
        "  first line  ", BENIGN_NO_NEWS, "", "second line");

    assertEquals(text("psd2BankSyncRefreshFailed") + " first line second line",
        run.data.getString(KEY_MESSAGE));
  }

  /** When the benign texts cannot be resolved the lines are kept rather than lost. */
  @Test
  public void whenTheBenignTextsCannotBeResolvedTheLinesAreKept() throws Exception {
    Run run = run(true, result(BankIntegrationConstants.WARNING, 0, Outcome.FAILED, null, false),
        true, BENIGN_NO_NEWS);

    assertEquals(text("psd2BankSyncRefreshFailed") + " " + BENIGN_NO_NEWS,
        run.data.getString(KEY_MESSAGE));
  }

  // ------------------------------------------------------------------ reconnect / import error

  /** Reconnect required wins over an ERROR import: ERROR with the reconnect code and sentence. */
  @Test
  public void reconnectRequiredWinsOverAnErrorImport() throws Exception {
    Run run = on(result(BankIntegrationConstants.ERROR, 0, Outcome.RECONNECT_REQUIRED, null,
        false), "bank said no");

    assertAnswer(run, "ERROR", "BANK_RECONNECT_REQUIRED", text("psd2BankSyncReconnectRequired"));
    assertEquals("RECONNECT_REQUIRED", run.data.getString("refreshOutcome"));
  }

  /** An expired consent (the module reports WARNING + reconnect) is ERROR with the reconnect code. */
  @Test
  public void anExpiredConsentIsAnErrorWithTheReconnectCode() throws Exception {
    Run run = on(result(BankIntegrationConstants.WARNING, 0, Outcome.RECONNECT_REQUIRED, null,
        false), "Consent expired, reconnect Main.");

    assertAnswer(run, "ERROR", "BANK_RECONNECT_REQUIRED", text("psd2BankSyncReconnectRequired"));
  }

  /** An import that failed keeps the module's status and lines, with no code. */
  @Test
  public void anErrorImportKeepsTheModuleLinesAndHasNoCode() throws Exception {
    Run run = on(result(BankIntegrationConstants.ERROR, 0, Outcome.REFRESHED, null, false),
        "Transactions of Main could not be obtained.", "Error: boom.");

    assertAnswer(run, "ERROR", null,
        "Transactions of Main could not be obtained.\nError: boom.");
    assertEquals("REFRESHED", run.data.getString("refreshOutcome"));
  }

  /** An ERROR import wins over a cooldown, and the module's lines are the answer. */
  @Test
  public void anErrorImportWinsOverACooldown() throws Exception {
    Run run = on(result(BankIntegrationConstants.ERROR, 0, Outcome.COOLDOWN, 4L, false),
        "bank said no");

    assertAnswer(run, "ERROR", null, "bank said no");
  }

  // ------------------------------------------------------------------ the stored result

  /** The code of a refresh-first answer is stored with the result, and syncStatus shows it. */
  @Test
  public void theCodeIsStoredWithTheResultAndSyncStatusShowsIt() throws Exception {
    on(result(BankIntegrationConstants.WARNING, 0, Outcome.COOLDOWN, 4L, true), BENIGN_NO_NEWS);

    BankSyncResultStore.Result stored = BankSyncResultStore.last(ACCOUNT_ID);
    assertEquals("WARNING", stored.getStatus());
    assertEquals("BANK_REFRESH_COOLDOWN", stored.getCode());
    JSONObject lastResult = FinancialAccountBankConnectionHandler.lastResultJson(ACCOUNT_ID, null);
    assertEquals("BANK_REFRESH_COOLDOWN", lastResult.getString(KEY_CODE));
    assertEquals("WARNING", lastResult.getString(KEY_STATUS));
  }

  /** A result stored without a code (flag off, or no code to give) shows none in syncStatus. */
  @Test
  public void aResultWithoutACodeShowsNoCodeInSyncStatus() throws Exception {
    BankSyncResultStore.saveResult(ACCOUNT_ID, "OK", "done");
    on(result(BankIntegrationConstants.SUCCESS, 1, Outcome.REFRESHED, null, false),
        BENIGN_OBTAINED);

    JSONObject lastResult = FinancialAccountBankConnectionHandler.lastResultJson(ACCOUNT_ID, null);
    assertEquals("OK", lastResult.getString(KEY_STATUS));
    assertFalse(lastResult.has(KEY_CODE));
  }

  /** The lock-taken answer is still IN_PROGRESS with the flag on, and is not stored. */
  @Test
  public void aTakenLockIsStillInProgressWithTheFlagOn() throws Exception {
    Run run = on(new SyncResult(BankIntegrationConstants.SYNC_IN_PROGRESS, false));

    assertEquals("IN_PROGRESS", run.data.getString(KEY_STATUS));
    assertFalse(run.data.has("refreshOutcome"));
    assertNull(BankSyncResultStore.last(ACCOUNT_ID));
  }
}
