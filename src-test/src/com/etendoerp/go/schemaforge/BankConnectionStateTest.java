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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import org.codehaus.jettison.json.JSONObject;
import org.junit.After;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.openbravo.model.common.geography.Country;
import org.openbravo.model.financialmgmt.payment.FIN_FinancialAccount;

import com.etendoerp.psd2.bank.integration.data.FinaccConnection;
import com.etendoerp.psd2.bank.integration.utils.SaltEdgeAccountLinkHelper;

/**
 * Unit tests for {@link BankConnectionState#of(FIN_FinancialAccount)}, the state's stable codes,
 * texts and {@code blocksSync()}, and for the answer {@link BankSyncAnswerComposer#composeNotConnected}
 * builds from it. The PSD2 link helper is mocked statically; the texts are the real catalog.
 *
 * @covers com.etendoerp.go.schemaforge.BankConnectionState
 * @covers com.etendoerp.go.schemaforge.BankSyncAnswerComposer
 */
public class BankConnectionStateTest {

  private static final String NAME = "Main account";

  @After
  public void tearDown() {
    Mockito.framework().clearInlineMocks();
  }

  /** An account in Spain (ISO "ES"), the only country the bank connection is offered in. */
  private static FIN_FinancialAccount account(String type, String status, String saltEdgeId) {
    return accountIn(type, status, saltEdgeId, "ES");
  }

  /** An account whose country has the given ISO code; {@code null} means no country at all. */
  private static FIN_FinancialAccount accountIn(String type, String status, String saltEdgeId,
      String iso) {
    FIN_FinancialAccount account = mock(FIN_FinancialAccount.class);
    if (iso != null) {
      Country country = mock(Country.class);
      when(country.getISOCountryCode()).thenReturn(iso);
      when(account.getCountry()).thenReturn(country);
    }
    when(account.getName()).thenReturn(NAME);
    when(account.getType()).thenReturn(type);
    when(account.getPSD2ConnectionStatus()).thenReturn(status);
    when(account.getPSD2SaltEdgeAccountID()).thenReturn(saltEdgeId);
    return account;
  }

  /** The state of a connected account whose active connection is {@code connection}, stale or not. */
  private static BankConnectionState stateWithConnection(FIN_FinancialAccount account,
      FinaccConnection connection, boolean stale) {
    try (MockedStatic<SaltEdgeAccountLinkHelper> helper =
        mockStatic(SaltEdgeAccountLinkHelper.class)) {
      helper.when(() -> SaltEdgeAccountLinkHelper.getActiveConnectionForFinAcc(account))
          .thenReturn(connection);
      helper.when(() -> SaltEdgeAccountLinkHelper.isConnectionStale(connection))
          .thenReturn(stale);
      return BankConnectionState.of(account);
    }
  }

  @Test
  public void aCashAccountIsCashEvenWhenItLooksConnected() {
    FIN_FinancialAccount cash = account("C", "CO", "SE-1");

    assertSame(BankConnectionState.CASH, BankConnectionState.of(cash));
  }

  @Test
  public void aConnectedAccountWithAFreshActiveConnectionIsConnected() {
    FIN_FinancialAccount account = account("B", "CO", "SE-1");

    assertSame(BankConnectionState.CONNECTED,
        stateWithConnection(account, mock(FinaccConnection.class), false));
  }

  @Test
  public void aConnectedAccountWithAStaleConnectionMustReauthorize() {
    FIN_FinancialAccount account = account("B", "CO", "SE-1");

    assertSame(BankConnectionState.REAUTHORIZE_REQUIRED,
        stateWithConnection(account, mock(FinaccConnection.class), true));
  }

  @Test
  public void aConnectedAccountWithNoActiveConnectionIsUnverified() {
    FIN_FinancialAccount account = account("B", "CO", "SE-1");

    assertSame(BankConnectionState.UNVERIFIED, stateWithConnection(account, null, false));
  }

  @Test
  public void aReadFailureOfTheActiveConnectionIsUnverified() {
    FIN_FinancialAccount account = account("B", "CO", "SE-1");
    try (MockedStatic<SaltEdgeAccountLinkHelper> helper =
        mockStatic(SaltEdgeAccountLinkHelper.class)) {
      helper.when(() -> SaltEdgeAccountLinkHelper.getActiveConnectionForFinAcc(account))
          .thenThrow(new IllegalStateException("db down"));

      assertSame(BankConnectionState.UNVERIFIED, BankConnectionState.of(account));
    }
  }

  @Test
  public void aFailureJudgingTheConnectionIsUnverified() {
    FIN_FinancialAccount account = account("B", "CO", "SE-1");
    FinaccConnection connection = mock(FinaccConnection.class);
    try (MockedStatic<SaltEdgeAccountLinkHelper> helper =
        mockStatic(SaltEdgeAccountLinkHelper.class)) {
      helper.when(() -> SaltEdgeAccountLinkHelper.getActiveConnectionForFinAcc(account))
          .thenReturn(connection);
      helper.when(() -> SaltEdgeAccountLinkHelper.isConnectionStale(connection))
          .thenThrow(new IllegalStateException("bad row"));

      assertSame(BankConnectionState.UNVERIFIED, BankConnectionState.of(account));
    }
  }

  @Test
  public void aDisconnectedAccountThatKeepsItsSaltEdgeIdCanBeReconnected() {
    assertSame(BankConnectionState.DISCONNECTED_RECONNECTABLE,
        BankConnectionState.of(account("B", "DC", "SE-1")));
  }

  @Test
  public void anAccountWithoutASaltEdgeIdIsNotConnected() {
    assertSame(BankConnectionState.NOT_CONNECTED, BankConnectionState.of(account("B", null, null)));
    assertSame(BankConnectionState.NOT_CONNECTED, BankConnectionState.of(account("B", "DC", "")));
    assertSame(BankConnectionState.NOT_CONNECTED, BankConnectionState.of(account("B", "DC", "  ")));
  }

  @Test
  public void aNeverConnectedAccountOutsideSpainIsNotAvailableForItsCountry() {
    assertSame(BankConnectionState.CONNECTION_NOT_AVAILABLE_COUNTRY,
        BankConnectionState.of(accountIn("B", null, null, "US")));
    assertSame(BankConnectionState.CONNECTION_NOT_AVAILABLE_COUNTRY,
        BankConnectionState.of(accountIn("B", "DC", "", "FR")));
  }

  @Test
  public void aNeverConnectedAccountWithoutACountryIsNotAvailableForItsCountry() {
    assertSame(BankConnectionState.CONNECTION_NOT_AVAILABLE_COUNTRY,
        BankConnectionState.of(accountIn("B", null, null, null)));
  }

  @Test
  public void aNeverConnectedAccountWhoseCountryHasNoIsoCodeIsNotAvailableForItsCountry() {
    FIN_FinancialAccount account = account("B", null, null);
    Country country = mock(Country.class);
    when(country.getISOCountryCode()).thenReturn(null);
    when(account.getCountry()).thenReturn(country);

    BankConnectionState state = BankConnectionState.of(account);

    assertSame(BankConnectionState.CONNECTION_NOT_AVAILABLE_COUNTRY, state);
    assertTrue(state.blocksSync());
  }

  @Test
  public void aNeverConnectedAccountWithABlankCountryIsNotAvailableForItsCountry() {
    assertSame(BankConnectionState.CONNECTION_NOT_AVAILABLE_COUNTRY,
        BankConnectionState.of(accountIn("B", null, null, "")));
    assertSame(BankConnectionState.CONNECTION_NOT_AVAILABLE_COUNTRY,
        BankConnectionState.of(accountIn("B", null, null, "   ")));
  }

  @Test
  public void theSpainIsoIsTrimmedAndCaseInsensitive() {
    for (String iso : new String[] {"ES", " es ", "Es", "es"}) {
      assertSame(iso, BankConnectionState.NOT_CONNECTED,
          BankConnectionState.of(accountIn("B", null, null, iso)));
    }
  }

  @Test
  public void aReconnectableAccountStaysReconnectableWhateverItsCountry() {
    for (String iso : new String[] {"US", null, "", "ES"}) {
      assertSame(String.valueOf(iso), BankConnectionState.DISCONNECTED_RECONNECTABLE,
          BankConnectionState.of(accountIn("B", "DC", "SE-1", iso)));
    }
  }

  @Test
  public void aCashAccountStaysCashWhateverItsCountry() {
    assertSame(BankConnectionState.CASH, BankConnectionState.of(accountIn("C", null, null, "US")));
  }

  @Test
  public void theCountryStateTextsMentionTheCountryFieldAndSpain() {
    String en = BankConnectionState.CONNECTION_NOT_AVAILABLE_COUNTRY.message(NAME, "en_US");
    String es = BankConnectionState.CONNECTION_NOT_AVAILABLE_COUNTRY.message(NAME, "es_ES");
    String enStep = BankConnectionState.CONNECTION_NOT_AVAILABLE_COUNTRY.nextStep("en_US");
    String esStep = BankConnectionState.CONNECTION_NOT_AVAILABLE_COUNTRY.nextStep("es_ES");

    assertTrue(en, en.contains(NAME) && en.contains("Spain"));
    assertTrue(es, es.contains(NAME) && es.contains("España"));
    assertTrue(enStep, enStep.contains("Country") && enStep.contains("Spain"));
    assertTrue(esStep, esStep.contains("País") && esStep.contains("España"));
  }

  @Test
  public void aMissingAccountIsUnverified() {
    assertSame(BankConnectionState.UNVERIFIED, BankConnectionState.of(null));
  }

  @Test
  public void anUnreadableAccountIsUnverifiedNeitherConnectedNorRefused() {
    FIN_FinancialAccount account = mock(FIN_FinancialAccount.class);
    when(account.getType()).thenThrow(new IllegalStateException("could not initialize proxy"));

    assertSame(BankConnectionState.UNVERIFIED, BankConnectionState.of(account));
    assertFalse(BankConnectionState.of(account).blocksSync());
  }

  @Test
  public void onlyTheStatesWithoutALiveConnectionBlockTheSync() {
    assertTrue(BankConnectionState.CASH.blocksSync());
    assertTrue(BankConnectionState.DISCONNECTED_RECONNECTABLE.blocksSync());
    assertTrue(BankConnectionState.NOT_CONNECTED.blocksSync());
    assertTrue(BankConnectionState.CONNECTION_NOT_AVAILABLE_COUNTRY.blocksSync());
    assertFalse(BankConnectionState.CONNECTED.blocksSync());
    assertFalse(BankConnectionState.REAUTHORIZE_REQUIRED.blocksSync());
    assertFalse(BankConnectionState.UNVERIFIED.blocksSync());
  }

  @Test
  public void eachStateHasItsStableCode() {
    assertEquals("BANK_NOT_APPLICABLE_CASH", BankConnectionState.CASH.getCode());
    assertEquals("BANK_CONNECTED", BankConnectionState.CONNECTED.getCode());
    assertEquals("BANK_REAUTHORIZE_REQUIRED", BankConnectionState.REAUTHORIZE_REQUIRED.getCode());
    assertEquals("BANK_CONNECTION_NOT_AVAILABLE_COUNTRY",
        BankConnectionState.CONNECTION_NOT_AVAILABLE_COUNTRY.getCode());
    assertEquals(BankSyncAnswerComposer.CODE_CONNECTION_NOT_AVAILABLE_COUNTRY,
        BankConnectionState.CONNECTION_NOT_AVAILABLE_COUNTRY.getCode());
    assertEquals("BANK_CONNECTION_UNVERIFIED", BankConnectionState.UNVERIFIED.getCode());
    assertEquals("BANK_DISCONNECTED_RECONNECTABLE",
        BankConnectionState.DISCONNECTED_RECONNECTABLE.getCode());
    assertEquals("BANK_NOT_CONNECTED", BankConnectionState.NOT_CONNECTED.getCode());
    assertEquals(BankSyncAnswerComposer.CODE_NOT_CONNECTED,
        BankConnectionState.NOT_CONNECTED.getCode());
  }

  @Test
  public void everyMessageNamesTheAccountAndIsResolvedFromTheCatalog() {
    for (BankConnectionState state : BankConnectionState.values()) {
      String message = state.message(NAME, "en_US");
      assertTrue(state + ": " + message, message.contains(NAME));
      assertFalse("unresolved catalog key: " + message, message.startsWith("psd2Bank"));
      assertFalse(state + " next step is blank", state.nextStep("en_US").isBlank());
      assertFalse("unresolved catalog key", state.nextStep("en_US").startsWith("psd2Bank"));
    }
  }

  @Test
  public void theMessageIsTranslatedToTheRequestLanguage() {
    String english = BankConnectionState.NOT_CONNECTED.message(NAME, "en_US");
    String spanish = BankConnectionState.NOT_CONNECTED.message(NAME, "es_ES");

    assertNotEquals(english, spanish);
    assertTrue(spanish, spanish.contains(NAME));
    assertTrue(english, english.contains("Connect bank"));
    assertTrue(spanish, spanish.contains("Conectar banco"));
  }

  @Test
  public void reconnectStatesShareTheReconnectStep() {
    assertEquals(BankConnectionState.DISCONNECTED_RECONNECTABLE.nextStep("en_US"),
        BankConnectionState.REAUTHORIZE_REQUIRED.nextStep("en_US"));
    assertNotEquals(BankConnectionState.NOT_CONNECTED.nextStep("en_US"),
        BankConnectionState.REAUTHORIZE_REQUIRED.nextStep("en_US"));
  }

  @Test
  public void theUnverifiedStepDoesNotSendTheUserToReconnect() {
    for (String language : new String[] {"en_US", "es_ES"}) {
      String step = BankConnectionState.UNVERIFIED.nextStep(language);

      assertFalse(language + ": " + step, step.contains("Reconnect"));
      assertFalse(language + ": " + step, step.contains("Reconectar"));
      assertFalse(step.startsWith("psd2Bank"));
      assertNotEquals(BankConnectionState.REAUTHORIZE_REQUIRED.nextStep(language), step);
    }
    assertFalse(BankConnectionState.UNVERIFIED.message(NAME, "en_US").contains("Reconnect"));
  }

  @Test
  public void composeNotConnectedAnswersAnErrorWithTheStateCodeAndTheAccountName()
      throws Exception {
    for (BankConnectionState state : new BankConnectionState[] {BankConnectionState.CASH,
        BankConnectionState.DISCONNECTED_RECONNECTABLE, BankConnectionState.NOT_CONNECTED,
        BankConnectionState.CONNECTION_NOT_AVAILABLE_COUNTRY}) {
      JSONObject data = new JSONObject();

      BankSyncAnswerComposer.composeNotConnected(data, state, account("B", null, null), "en_US");

      assertEquals("ERROR", data.getString("status"));
      assertEquals(state.getCode(), data.getString("code"));
      assertEquals(state.message(NAME, "en_US"), data.getString("message"));
      assertTrue(data.getString("message").contains(NAME));
    }
  }
}
