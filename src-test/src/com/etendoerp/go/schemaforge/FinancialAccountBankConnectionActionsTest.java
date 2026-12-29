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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.openbravo.dal.core.OBContext;
import org.openbravo.model.common.geography.Country;
import org.openbravo.model.financialmgmt.payment.FIN_FinancialAccount;

import com.etendoerp.go.common.PublicUrlResolver;
import com.etendoerp.go.schemaforge.util.NeoActionContract;
import com.etendoerp.psd2.bank.integration.data.FinaccConnection;
import com.etendoerp.psd2.bank.integration.utils.SaltEdgeAccountLinkHelper;

/**
 * Unit tests for the bank connection actions of {@code financial-account/account}
 * (disconnectBank, deleteBankConnection, and since ETP-6154 syncBank and bankSyncStatus). The
 * endpoint is stubbed: the tests read the exact context and body it would receive. Every action
 * is also gated on the role's access to the endpoint's report spec ({@code hasEndpointAccess}, a
 * spied seam granted by default here): POST access for the writes ({@code disconnectBank},
 * {@code deleteBankConnection}, {@code syncBank}), GET access for {@code bankSyncStatus}. The
 * {@code bankConnectionGuide} read and the {@code guide} an MCP {@code syncBank} carries when the
 * account has no live bank connection are covered in their own nested classes.
 *
 * @covers com.etendoerp.go.schemaforge.FinancialAccountBankConnectionActions
 * @covers com.etendoerp.go.schemaforge.FinancialAccountBankConnectionEndpoint
 * @covers com.etendoerp.go.schemaforge.BankConnectionState
 */
// Test methods live in the @Nested inner classes below; S2187 only inspects the outer class.
@SuppressWarnings("java:S2187")
@DisplayName("financial account bank connection actions")
class FinancialAccountBankConnectionActionsTest {

  private static final String ACCOUNT = "ACC1";

  private MockedStatic<OBContext> contextMock;
  private MockedStatic<TenantOwnership> ownershipMock;
  private final List<NeoContext> calls = new ArrayList<>();
  private NeoResponse endpointAnswer;
  private RuntimeException endpointFailure;
  private FinancialAccountBankConnectionActions actions;

  @BeforeEach
  void setUp() throws Exception {
    contextMock = mockStatic(OBContext.class);
    ownershipMock = mockStatic(TenantOwnership.class);
    FIN_FinancialAccount account = mock(FIN_FinancialAccount.class);
    when(account.getId()).thenReturn(ACCOUNT);
    ownershipMock.when(() -> TenantOwnership.loadOwned(FIN_FinancialAccount.class, ACCOUNT))
        .thenReturn(account);
    endpointAnswer = NeoResponse.ok(new JSONObject().put("response",
        new JSONObject().put("data", new JSONObject().put("disconnected", true)
            .put("permanent", false).put("reconnectable", true))));
    actions = spy(new FinancialAccountBankConnectionActions(context -> {
      calls.add(context);
      if (endpointFailure != null) {
        throw endpointFailure;
      }
      return endpointAnswer;
    }));
    // The real seam reads the role's report-spec access from the database.
    doReturn(true).when(actions).hasEndpointAccess(anyBoolean());
  }

  @AfterEach
  void tearDown() {
    ownershipMock.close();
    contextMock.close();
    Mockito.framework().clearInlineMocks();
  }

  private static NeoContext ctx(String action, String recordId, String method, boolean mcp) {
    return NeoContext.builder().specName("financial-account").entityName("account")
        .httpMethod(method).recordId(recordId).requestBody(new JSONObject())
        .endpointType(NeoEndpointType.ACTION).fieldName(action).mcpOrigin(mcp).build();
  }

  private NeoContext onlyCall() {
    assertEquals(1, calls.size(), "the endpoint must be called exactly once");
    return calls.get(0);
  }

  @Nested
  @DisplayName("contracts")
  class Contracts {

    @Test
    @DisplayName("five actions in order, no parameters; bankSyncStatus and bankConnectionGuide are reads")
    void declared() {
      Map<String, NeoActionContract> c = FinancialAccountBankConnectionActions.actionContracts();
      assertEquals(List.of("disconnectBank", "deleteBankConnection", "syncBank", "bankSyncStatus",
          "bankConnectionGuide"), new ArrayList<>(c.keySet()));
      for (NeoActionContract contract : c.values()) {
        assertTrue(contract.getParams().isEmpty());
      }
      assertTrue(c.get("disconnectBank").isMutating());
      assertTrue(c.get("deleteBankConnection").isMutating());
      assertTrue(c.get("syncBank").isMutating());
      assertFalse(c.get("bankSyncStatus").isMutating());
      assertFalse(c.get("bankConnectionGuide").isMutating());
    }

    @Test
    @DisplayName("syncBank tells the agent to poll bankSyncStatus on IN_PROGRESS and to retry the lock code")
    void syncDescribesInProgressAndRetry() {
      Map<String, NeoActionContract> c = FinancialAccountBankConnectionActions.actionContracts();
      String d = c.get("syncBank").getDescription();
      assertTrue(d.contains("IN_PROGRESS"), d);
      assertTrue(d.contains("bankSyncStatus"), d);
      assertTrue(d.contains("BANK_SYNC_LOCK_UNAVAILABLE"), d);
      assertTrue(d.contains("BANK_SYNC_DUPLICATE_CHECK_FAILED"), d);
      assertTrue(d.contains("calling syncBank again is safe"), d);
      String s = c.get("bankSyncStatus").getDescription();
      assertTrue(s.contains("inProgress"), s);
      assertTrue(s.contains("lastResult"), s);
      assertNotNull(c.get("syncBank").getIdDescription());
      assertNotNull(c.get("bankSyncStatus").getIdDescription());
    }

    @Test
    @DisplayName("the permanent deletion warns the agent to ask the user: irreversible")
    void deleteWarns() {
      String d = FinancialAccountBankConnectionActions.actionContracts()
          .get("deleteBankConnection").getDescription();
      assertTrue(d.contains("ask the user"), d);
      assertTrue(d.contains("irreversible") || d.contains("cannot be undone"), d);
    }

    @Test
    @DisplayName("disconnectBank states that repeating is safe only while soft-disconnected, then 404")
    void disconnectDescribesRepeatSemantics() {
      String d = FinancialAccountBankConnectionActions.actionContracts()
          .get("disconnectBank").getDescription();
      assertTrue(d.contains("still soft-disconnected"), d);
      assertTrue(d.contains("answers 404"), d);
    }

    @Test
    @DisplayName("deleteBankConnection names the UI option with its accented label")
    void deleteUsesTheAccentedUiLabel() {
      String d = FinancialAccountBankConnectionActions.actionContracts()
          .get("deleteBankConnection").getDescription();
      assertTrue(d.contains("Borrar conexi\u00f3n bancaria"), d);
    }

    @Test
    @DisplayName("an undeclared parameter is answered 422 by the shared validator")
    void undeclaredParameter() throws Exception {
      NeoResponse r = NeoActionContract.validate(
          FinancialAccountBankConnectionActions.actionContracts(), "disconnectBank",
          new JSONObject().put("permanentDeletion", true));
      assertNotNull(r);
      assertEquals(422, r.getHttpStatus());
      assertTrue(r.getBody().getJSONObject("error").getJSONArray("unknownParameters").toString()
          .contains("permanentDeletion"));
    }

    @Test
    @DisplayName("no parameters at all passes validation")
    void noParameters() {
      assertNull(NeoActionContract.validate(
          FinancialAccountBankConnectionActions.actionContracts(), "deleteBankConnection",
          new JSONObject()));
    }
  }

  @Nested
  @DisplayName("routing")
  class Routing {

    @Test
    @DisplayName("anything but POST is 405 and never reaches the endpoint")
    void notPost() {
      assertEquals(405, actions.handle(ctx("disconnectBank", ACCOUNT, "GET", true)).getHttpStatus());
      assertTrue(calls.isEmpty());
    }

    @Test
    @DisplayName("a missing or foreign account is 404 'Financial account not found'")
    void notFound() {
      NeoResponse r = actions.handle(ctx("disconnectBank", "OTHER", "POST", true));
      assertEquals(404, r.getHttpStatus());
      assertTrue(r.getBody().toString().contains("Financial account not found"));
      assertTrue(calls.isEmpty());
    }

    @Test
    @DisplayName("a non-ACTION context or a foreign action returns null")
    void notOurs() {
      NeoContext crud = NeoContext.builder().specName("financial-account").entityName("account")
          .httpMethod("POST").recordId(ACCOUNT).requestBody(new JSONObject())
          .endpointType(NeoEndpointType.CRUD).fieldName("disconnectBank").build();
      assertNull(actions.handle(crud));
      assertNull(actions.handle(ctx("transferFunds", ACCOUNT, "POST", true)));
      assertTrue(calls.isEmpty());
    }

    @Test
    @DisplayName("mcpOrigin is propagated to the endpoint")
    void mcpOrigin() {
      actions.handle(ctx("disconnectBank", ACCOUNT, "POST", true));
      assertTrue(onlyCall().isMcpOrigin());
      calls.clear();
      actions.handle(ctx("disconnectBank", ACCOUNT, "POST", false));
      assertFalse(onlyCall().isMcpOrigin());
    }
  }

  @Nested
  @DisplayName("dispatch")
  class Dispatch {

    @Test
    @DisplayName("disconnectBank sends the SPA's soft body to ?action=disconnect")
    void soft() throws Exception {
      actions.handle(ctx("disconnectBank", ACCOUNT, "POST", true));
      NeoContext c = onlyCall();
      assertEquals("financial-account-bank-connection", c.getSpecName());
      assertEquals("financial-account-bank-connection", c.getEntityName());
      assertEquals("POST", c.getHttpMethod());
      assertEquals("disconnect", c.getQueryParams().get("action"));
      assertEquals(ACCOUNT, c.getRequestBody().getString("financialAccountId"));
      assertFalse(c.getRequestBody().getBoolean("permanentDeletion"));
    }

    @Test
    @DisplayName("deleteBankConnection sends permanentDeletion=true")
    void permanent() throws Exception {
      actions.handle(ctx("deleteBankConnection", ACCOUNT, "POST", true));
      assertTrue(onlyCall().getRequestBody().getBoolean("permanentDeletion"));
    }

    @Test
    @DisplayName("endpoint errors 404, 400 and 500 propagate unchanged")
    void errorsPropagate() {
      for (int status : new int[] {404, 400, 500}) {
        endpointAnswer = NeoResponse.error(status, "boom " + status);
        NeoResponse r = actions.handle(ctx("disconnectBank", ACCOUNT, "POST", true));
        assertEquals(status, r.getHttpStatus());
        assertTrue(r.getBody().toString().contains("boom " + status));
      }
    }

    @Test
    @DisplayName("a 2xx is re-wrapped as response.data with the connection state")
    void successEnvelope() throws Exception {
      NeoResponse r = actions.handle(ctx("deleteBankConnection", ACCOUNT, "POST", true));
      assertEquals(200, r.getHttpStatus());
      JSONObject data = r.getBody().getJSONObject("response").getJSONObject("data");
      assertTrue(data.getBoolean("disconnected"));
      assertFalse(data.getBoolean("permanent"));
      assertTrue(data.getBoolean("reconnectable"));
    }

    @Test
    @DisplayName("a 2xx body without response.data is wrapped whole")
    void bareBody() throws Exception {
      endpointAnswer = NeoResponse.ok(new JSONObject().put("disconnected", true));
      NeoResponse r = actions.handle(ctx("disconnectBank", ACCOUNT, "POST", true));
      assertTrue(r.getBody().getJSONObject("response").getJSONObject("data")
          .getBoolean("disconnected"));
    }

    @Test
    @DisplayName("a null endpoint answer is passed through")
    void nullPassThrough() {
      endpointAnswer = null;
      assertNull(actions.handle(ctx("disconnectBank", ACCOUNT, "POST", true)));
    }

    @Test
    @DisplayName("an exception from the endpoint is a 500")
    void thrown() {
      endpointFailure = new IllegalStateException("down");
      assertEquals(500, actions.handle(ctx("disconnectBank", ACCOUNT, "POST", true))
          .getHttpStatus());
    }
  }

  @Nested
  @DisplayName("sync (ETP-6154)")
  class Sync {

    @Test
    @DisplayName("syncBank sends the SPA's body to ?action=sync and passes {status, message} through")
    void syncBank() throws Exception {
      endpointAnswer = NeoResponse.ok(new JSONObject().put("response", new JSONObject()
          .put("data", new JSONObject().put("status", "IN_PROGRESS")
              .put("message", "Fetching statements, please wait\u2026")
              .put("lastSyncDate", JSONObject.NULL))));

      NeoResponse r = actions.handle(ctx("syncBank", ACCOUNT, "POST", true));

      NeoContext c = onlyCall();
      assertEquals("financial-account-bank-connection", c.getSpecName());
      assertEquals("POST", c.getHttpMethod());
      assertEquals("sync", c.getQueryParams().get("action"));
      assertEquals(ACCOUNT, c.getRequestBody().getString("financialAccountId"));
      assertFalse(c.getRequestBody().has("permanentDeletion"));
      assertTrue(c.isMcpOrigin());
      assertEquals(200, r.getHttpStatus());
      JSONObject data = r.getBody().getJSONObject("response").getJSONObject("data");
      assertEquals("IN_PROGRESS", data.getString("status"));
      assertEquals("Fetching statements, please wait\u2026", data.getString("message"));
    }

    @Test
    @DisplayName("syncBank passes the endpoint's code through with its status and message")
    void syncBankPassesTheCodeThrough() throws Exception {
      endpointAnswer = NeoResponse.ok(new JSONObject().put("response", new JSONObject()
          .put("data", new JSONObject().put("status", "WARNING")
              .put("code", "BANK_SYNC_DUPLICATE_CHECK_FAILED")
              .put("message", "Some bank movements could not be checked")
              .put("lastSyncDate", JSONObject.NULL))));

      NeoResponse r = actions.handle(ctx("syncBank", ACCOUNT, "POST", true));

      JSONObject data = r.getBody().getJSONObject("response").getJSONObject("data");
      assertEquals("WARNING", data.getString("status"));
      assertEquals("BANK_SYNC_DUPLICATE_CHECK_FAILED", data.getString("code"));
      assertEquals("Some bank movements could not be checked", data.getString("message"));
    }

    @Test
    @DisplayName("syncBank passes an endpoint error through unchanged")
    void syncBankError() {
      endpointAnswer = NeoResponse.error(400, "boom sync");
      NeoResponse r = actions.handle(ctx("syncBank", ACCOUNT, "POST", false));
      assertEquals(400, r.getHttpStatus());
      assertTrue(r.getBody().toString().contains("boom sync"));
      assertFalse(onlyCall().isMcpOrigin());
    }

    @Test
    @DisplayName("bankSyncStatus asks ?action=syncStatus for this one account and unwraps its entry")
    void syncStatus() throws Exception {
      JSONObject entry = new JSONObject().put("inProgress", true)
          .put("lastSyncDate", "2026-11-01T08:00:00Z")
          .put("lastResult", new JSONObject().put("status", "OK"));
      endpointAnswer = NeoResponse.ok(new JSONObject().put("response", new JSONObject()
          .put("data", new JSONObject().put("accounts", new JSONObject().put(ACCOUNT, entry)))));

      NeoResponse r = actions.handle(ctx("bankSyncStatus", ACCOUNT, "POST", true));

      NeoContext c = onlyCall();
      assertEquals("syncStatus", c.getQueryParams().get("action"));
      assertEquals(1, c.getRequestBody().getJSONArray("financialAccountIds").length());
      assertEquals(ACCOUNT, c.getRequestBody().getJSONArray("financialAccountIds").getString(0));
      assertEquals(200, r.getHttpStatus());
      JSONObject data = r.getBody().getJSONObject("response").getJSONObject("data");
      assertTrue(data.getBoolean("inProgress"));
      assertEquals("2026-11-01T08:00:00Z", data.getString("lastSyncDate"));
      assertEquals("OK", data.getJSONObject("lastResult").getString("status"));
      assertFalse(data.has("accounts"));
    }

    @Test
    @DisplayName("bankSyncStatus is 404 when the endpoint omitted the account or sent no accounts")
    void syncStatusOmitted() throws Exception {
      endpointAnswer = NeoResponse.ok(new JSONObject().put("response", new JSONObject()
          .put("data", new JSONObject().put("accounts", new JSONObject()))));
      NeoResponse omitted = actions.handle(ctx("bankSyncStatus", ACCOUNT, "POST", true));
      endpointAnswer = NeoResponse.ok(new JSONObject().put("response", new JSONObject()
          .put("data", new JSONObject())));
      NeoResponse noAccounts = actions.handle(ctx("bankSyncStatus", ACCOUNT, "POST", true));

      assertEquals(404, omitted.getHttpStatus());
      assertTrue(omitted.getBody().toString().contains("Financial account not found"));
      assertEquals(404, noAccounts.getHttpStatus());
    }

    @Test
    @DisplayName("bankSyncStatus passes an endpoint error through unchanged")
    void syncStatusError() {
      endpointAnswer = NeoResponse.error(500, "boom status");
      NeoResponse r = actions.handle(ctx("bankSyncStatus", ACCOUNT, "POST", true));
      assertEquals(500, r.getHttpStatus());
      assertTrue(r.getBody().toString().contains("boom status"));
    }

    @Test
    @DisplayName("syncBank checks POST access to the endpoint spec; without it, 403 and no call")
    void syncBankNeedsPostAccess() {
      doReturn(false).when(actions).hasEndpointAccess(true);

      NeoResponse r = actions.handle(ctx("syncBank", ACCOUNT, "POST", true));

      assertEquals(403, r.getHttpStatus());
      assertTrue(r.getBody().toString()
          .contains(FinancialAccountBankConnectionActions.MSG_ACCESS_DENIED));
      verify(actions).hasEndpointAccess(true);
      assertTrue(calls.isEmpty());
    }

    @Test
    @DisplayName("bankSyncStatus checks GET access to the endpoint spec; without it, 403 and no call")
    void bankSyncStatusNeedsGetAccess() {
      doReturn(false).when(actions).hasEndpointAccess(false);

      NeoResponse r = actions.handle(ctx("bankSyncStatus", ACCOUNT, "POST", true));

      assertEquals(403, r.getHttpStatus());
      verify(actions).hasEndpointAccess(false);
      verify(actions, never()).hasEndpointAccess(true);
      assertTrue(calls.isEmpty());
    }

    @Test
    @DisplayName("granted access lets both sync actions through, each checked with its own mode")
    void grantedAccessPasses() {
      actions.handle(ctx("syncBank", ACCOUNT, "POST", true));
      actions.handle(ctx("bankSyncStatus", ACCOUNT, "POST", true));

      verify(actions).hasEndpointAccess(true);
      verify(actions).hasEndpointAccess(false);
      assertEquals(2, calls.size());
    }

    @Test
    @DisplayName("the disconnect actions are writes: each checks POST access to the endpoint spec")
    void disconnectIsGatedAsAWrite() {
      actions.handle(ctx("disconnectBank", ACCOUNT, "POST", true));
      actions.handle(ctx("deleteBankConnection", ACCOUNT, "POST", true));

      verify(actions, org.mockito.Mockito.times(2)).hasEndpointAccess(true);
      verify(actions, never()).hasEndpointAccess(false);
      assertEquals(2, calls.size());
    }

    @Test
    @DisplayName("without POST access both disconnect actions are 403 and never reach the endpoint")
    void disconnectWithoutAccessIsForbidden() {
      doReturn(false).when(actions).hasEndpointAccess(true);

      NeoResponse soft = actions.handle(ctx("disconnectBank", ACCOUNT, "POST", true));
      NeoResponse permanent = actions.handle(ctx("deleteBankConnection", ACCOUNT, "POST", true));

      for (NeoResponse r : new NeoResponse[] {soft, permanent}) {
        assertEquals(403, r.getHttpStatus());
        assertTrue(r.getBody().toString()
            .contains(FinancialAccountBankConnectionActions.MSG_ACCESS_DENIED));
      }
      assertTrue(calls.isEmpty());
    }

    @Test
    @DisplayName("sync actions on a missing or foreign account are 404 and never reach the endpoint")
    void notFound() {
      assertEquals(404, actions.handle(ctx("syncBank", "OTHER", "POST", true)).getHttpStatus());
      assertEquals(404,
          actions.handle(ctx("bankSyncStatus", "OTHER", "POST", true)).getHttpStatus());
      assertTrue(calls.isEmpty());
    }
  }

  @Nested
  @DisplayName("bank connection guide")
  class Guide {

    private MockedStatic<PublicUrlResolver> urls;

    @BeforeEach
    void openUrls() {
      urls = mockStatic(PublicUrlResolver.class, Mockito.CALLS_REAL_METHODS);
      urls.when(PublicUrlResolver::resolveConfiguredAppBaseUrl).thenReturn("https://app.test/");
    }

    @AfterEach
    void closeUrls() {
      urls.close();
    }

    /** Makes the account the actions load an account with the given connection data. */
    private FIN_FinancialAccount loaded(String type, String status, String saltEdgeId) {
      return loadedIn(type, status, saltEdgeId, "ES");
    }

    /** Same, with the account's country ISO code ({@code null}: no country). */
    private FIN_FinancialAccount loadedIn(String type, String status, String saltEdgeId,
        String iso) {
      FIN_FinancialAccount account = mock(FIN_FinancialAccount.class);
      if (iso != null) {
        Country country = mock(Country.class);
        when(country.getISOCountryCode()).thenReturn(iso);
        when(account.getCountry()).thenReturn(country);
      }
      when(account.getId()).thenReturn(ACCOUNT);
      when(account.getName()).thenReturn("Main");
      when(account.getType()).thenReturn(type);
      when(account.getPSD2ConnectionStatus()).thenReturn(status);
      when(account.getPSD2SaltEdgeAccountID()).thenReturn(saltEdgeId);
      ownershipMock.when(() -> TenantOwnership.loadOwned(FIN_FinancialAccount.class, ACCOUNT))
          .thenReturn(account);
      return account;
    }

    private JSONObject data(NeoResponse response) throws Exception {
      assertEquals(200, response.getHttpStatus());
      return response.getBody().getJSONObject("response").getJSONObject("data");
    }

    private JSONObject guideOfAccount(String type, String status, String saltEdgeId)
        throws Exception {
      loaded(type, status, saltEdgeId);
      return data(actions.handle(ctx("bankConnectionGuide", ACCOUNT, "POST", true)));
    }

    private void assertAnswer(JSONObject d, BankConnectionState state) throws Exception {
      assertEquals(state.name(), d.getString("state"));
      assertEquals(state.getCode(), d.getString("code"));
      assertEquals("Main", d.getString("accountName"));
      assertEquals(state.message("Main", null), d.getString("message"));
      assertEquals(state.nextStep(null), d.getString("nextStep"));
      assertEquals("bank connection", d.getString("docsTopic"));
      assertFalse(d.getBoolean("agentCanConnect"));
      assertFalse(d.getBoolean("bankPaymentByAgent"));
      assertEquals("https://app.test/financial-account", d.getString("windowUrl"));
      assertTrue(calls.isEmpty(), "the guide never calls the endpoint");
    }

    @Test
    @DisplayName("a never-connected account answers NOT_CONNECTED with its guide")
    void notConnected() throws Exception {
      assertAnswer(guideOfAccount("B", null, null), BankConnectionState.NOT_CONNECTED);
    }

    @Test
    @DisplayName("a disconnected account that keeps its bank link answers DISCONNECTED_RECONNECTABLE")
    void disconnectedReconnectable() throws Exception {
      assertAnswer(guideOfAccount("B", "DC", "SE-1"),
          BankConnectionState.DISCONNECTED_RECONNECTABLE);
    }

    @Test
    @DisplayName("a cash account answers CASH")
    void cash() throws Exception {
      assertAnswer(guideOfAccount("C", null, null), BankConnectionState.CASH);
    }

    @Test
    @DisplayName("a connected account with a fresh connection answers CONNECTED")
    void connected() throws Exception {
      FIN_FinancialAccount account = loaded("B", "CO", "SE-1");
      FinaccConnection connection = mock(FinaccConnection.class);
      try (MockedStatic<SaltEdgeAccountLinkHelper> link =
          mockStatic(SaltEdgeAccountLinkHelper.class)) {
        link.when(() -> SaltEdgeAccountLinkHelper.getActiveConnectionForFinAcc(account))
            .thenReturn(connection);
        link.when(() -> SaltEdgeAccountLinkHelper.isConnectionStale(connection)).thenReturn(false);

        assertAnswer(data(actions.handle(ctx("bankConnectionGuide", ACCOUNT, "POST", true))),
            BankConnectionState.CONNECTED);
      }
    }

    @Test
    @DisplayName("a connected account with a stale connection answers REAUTHORIZE_REQUIRED")
    void reauthorize() throws Exception {
      FIN_FinancialAccount account = loaded("B", "CO", "SE-1");
      FinaccConnection connection = mock(FinaccConnection.class);
      try (MockedStatic<SaltEdgeAccountLinkHelper> link =
          mockStatic(SaltEdgeAccountLinkHelper.class)) {
        link.when(() -> SaltEdgeAccountLinkHelper.getActiveConnectionForFinAcc(account))
            .thenReturn(connection);
        link.when(() -> SaltEdgeAccountLinkHelper.isConnectionStale(connection)).thenReturn(true);

        assertAnswer(data(actions.handle(ctx("bankConnectionGuide", ACCOUNT, "POST", true))),
            BankConnectionState.REAUTHORIZE_REQUIRED);
      }
    }

    @Test
    @DisplayName("a never-connected account outside Spain answers CONNECTION_NOT_AVAILABLE_COUNTRY")
    void notAvailableForTheCountry() throws Exception {
      loadedIn("B", null, null, "US");

      JSONObject d = data(actions.handle(ctx("bankConnectionGuide", ACCOUNT, "POST", true)));

      assertAnswer(d, BankConnectionState.CONNECTION_NOT_AVAILABLE_COUNTRY);
      assertEquals("BANK_CONNECTION_NOT_AVAILABLE_COUNTRY", d.getString("code"));
      assertTrue(d.getString("message").contains("Main"), d.getString("message"));
      assertTrue(d.getString("message").contains("Spain"), d.getString("message"));
      assertTrue(d.getString("nextStep").contains("Country"), d.getString("nextStep"));
    }

    @Test
    @DisplayName("a never-connected account with no country answers the same, one in Spain is NOT_CONNECTED")
    void noCountryAndSpain() throws Exception {
      loadedIn("B", null, null, null);
      assertEquals("CONNECTION_NOT_AVAILABLE_COUNTRY", data(actions.handle(
          ctx("bankConnectionGuide", ACCOUNT, "POST", true))).getString("state"));

      loadedIn("B", null, null, " es ");
      assertEquals("NOT_CONNECTED", data(actions.handle(
          ctx("bankConnectionGuide", ACCOUNT, "POST", true))).getString("state"));
    }

    @Test
    @DisplayName("a connected account with no active connection answers UNVERIFIED, not reconnect")
    void unverified() throws Exception {
      FIN_FinancialAccount account = loaded("B", "CO", "SE-1");
      try (MockedStatic<SaltEdgeAccountLinkHelper> link =
          mockStatic(SaltEdgeAccountLinkHelper.class)) {
        link.when(() -> SaltEdgeAccountLinkHelper.getActiveConnectionForFinAcc(account))
            .thenReturn(null);

        JSONObject d = data(actions.handle(ctx("bankConnectionGuide", ACCOUNT, "POST", true)));

        assertAnswer(d, BankConnectionState.UNVERIFIED);
        assertEquals("BANK_CONNECTION_UNVERIFIED", d.getString("code"));
        assertTrue(d.getString("message").contains("Main"), d.getString("message"));
        assertFalse(d.getString("nextStep").contains("Reconectar"), d.getString("nextStep"));
        assertFalse(d.getString("nextStep").contains("Reconnect"), d.getString("nextStep"));
      }
    }

    @Test
    @DisplayName("windowUrl is left out when the instance has no public Etendo address")
    void noWindowUrlWithoutAnAppBaseUrl() throws Exception {
      urls.when(PublicUrlResolver::resolveConfiguredAppBaseUrl).thenReturn(null);

      JSONObject d = guideOfAccount("B", null, null);

      assertFalse(d.has("windowUrl"));
      assertEquals("NOT_CONNECTED", d.getString("state"));
      assertEquals("bank connection", d.getString("docsTopic"));
    }

    @Test
    @DisplayName("without GET access to the endpoint spec it is 403 and reads nothing")
    void needsReadAccess() {
      doReturn(false).when(actions).hasEndpointAccess(false);

      NeoResponse r = actions.handle(ctx("bankConnectionGuide", ACCOUNT, "POST", true));

      assertEquals(403, r.getHttpStatus());
      verify(actions).hasEndpointAccess(false);
      verify(actions, never()).hasEndpointAccess(true);
      assertTrue(calls.isEmpty());
    }

    @Test
    @DisplayName("an unknown or foreign account is 404")
    void unknownAccount() {
      NeoResponse r = actions.handle(ctx("bankConnectionGuide", "OTHER", "POST", true));

      assertEquals(404, r.getHttpStatus());
      assertTrue(r.getBody().toString().contains("Financial account not found"));
    }

    @Test
    @DisplayName("the description names every state and the nothing-invented rule")
    void describesTheStates() {
      String d = FinancialAccountBankConnectionActions.actionContracts()
          .get("bankConnectionGuide").getDescription();
      for (BankConnectionState state : BankConnectionState.values()) {
        assertTrue(d.contains(state.name()), d);
        assertTrue(d.contains(state.getCode()), d);
      }
      assertTrue(d.contains("never invent"), d);
      assertNotNull(FinancialAccountBankConnectionActions.actionContracts()
          .get("bankConnectionGuide").getIdDescription());
    }
  }

  @Nested
  @DisplayName("syncBank guide")
  class SyncGuide {

    private MockedStatic<PublicUrlResolver> urls;

    @BeforeEach
    void openUrls() {
      urls = mockStatic(PublicUrlResolver.class, Mockito.CALLS_REAL_METHODS);
      urls.when(PublicUrlResolver::resolveConfiguredAppBaseUrl).thenReturn("https://app.test");
    }

    @AfterEach
    void closeUrls() {
      urls.close();
    }

    private void endpointSays(String code) throws Exception {
      JSONObject data = new JSONObject().put("status", "ERROR").put("message", "nope");
      if (code != null) {
        data.put("code", code);
      }
      endpointAnswer = NeoResponse.ok(new JSONObject().put("response",
          new JSONObject().put("data", data)));
    }

    private JSONObject sync(boolean mcp) {
      NeoResponse r = actions.handle(ctx("syncBank", ACCOUNT, "POST", mcp));
      assertEquals(200, r.getHttpStatus());
      try {
        return r.getBody().getJSONObject("response").getJSONObject("data");
      } catch (Exception e) {
        throw new AssertionError(e);
      }
    }

    private void accountOf(String type, String status, String saltEdgeId) {
      accountIn(type, status, saltEdgeId, "ES");
    }

    private void accountIn(String type, String status, String saltEdgeId, String iso) {
      FIN_FinancialAccount account = mock(FIN_FinancialAccount.class);
      if (iso != null) {
        Country country = mock(Country.class);
        when(country.getISOCountryCode()).thenReturn(iso);
        when(account.getCountry()).thenReturn(country);
      }
      when(account.getId()).thenReturn(ACCOUNT);
      when(account.getName()).thenReturn("Main");
      when(account.getType()).thenReturn(type);
      when(account.getPSD2ConnectionStatus()).thenReturn(status);
      when(account.getPSD2SaltEdgeAccountID()).thenReturn(saltEdgeId);
      ownershipMock.when(() -> TenantOwnership.loadOwned(FIN_FinancialAccount.class, ACCOUNT))
          .thenReturn(account);
    }

    @Test
    @DisplayName("an MCP sync refused for a missing connection carries the guide of each state")
    void mcpCarriesTheGuide() throws Exception {
      Object[][] cases = {
          {"BANK_NOT_CONNECTED", "B", null, null, "NOT_CONNECTED"},
          {"BANK_DISCONNECTED_RECONNECTABLE", "B", "DC", "SE-1", "DISCONNECTED_RECONNECTABLE"},
          {"BANK_NOT_APPLICABLE_CASH", "C", null, null, "CASH"},
          {"BANK_CONNECTION_NOT_AVAILABLE_COUNTRY", "B", null, null,
              "CONNECTION_NOT_AVAILABLE_COUNTRY"}};
      for (Object[] c : cases) {
        endpointSays((String) c[0]);
        accountIn((String) c[1], (String) c[2], (String) c[3],
            "BANK_CONNECTION_NOT_AVAILABLE_COUNTRY".equals(c[0]) ? "US" : "ES");

        JSONObject data = sync(true);

        JSONObject guide = data.getJSONObject("guide");
        assertEquals(c[4], guide.getString("state"));
        assertEquals("bank connection", guide.getString("docsTopic"));
        assertFalse(guide.getBoolean("agentCanConnect"));
        assertEquals("https://app.test/financial-account", guide.getString("windowUrl"));
        assertEquals(BankConnectionState.valueOf((String) c[4]).nextStep(null),
            guide.getString("nextStep"));
        assertEquals(c[0], data.getString("code"));
        assertEquals("nope", data.getString("message"));
      }
    }

    @Test
    @DisplayName("a REST sync with the same code has no guide")
    void restHasNoGuide() throws Exception {
      endpointSays("BANK_NOT_CONNECTED");
      accountOf("B", null, null);

      JSONObject data = sync(false);

      assertFalse(data.has("guide"));
      assertEquals("BANK_NOT_CONNECTED", data.getString("code"));
    }

    @Test
    @DisplayName("an MCP sync with any other code, or none, has no guide")
    void otherCodesHaveNoGuide() throws Exception {
      accountOf("B", null, null);
      for (String code : new String[] {"BANK_SYNC_LOCK_UNAVAILABLE", "BANK_RECONNECT_REQUIRED",
          "BANK_REFRESH_COOLDOWN", "BANK_CONNECTION_UNVERIFIED", null}) {
        endpointSays(code);

        assertFalse(sync(true).has("guide"), String.valueOf(code));
      }
    }

    @Test
    @DisplayName("the guide of a sync leaves out windowUrl when no public address is configured")
    void guideWithoutAWindowUrl() throws Exception {
      urls.when(PublicUrlResolver::resolveConfiguredAppBaseUrl).thenReturn(" ");
      endpointSays("BANK_NOT_CONNECTED");
      accountOf("B", null, null);

      JSONObject guide = sync(true).getJSONObject("guide");

      assertFalse(guide.has("windowUrl"));
      assertEquals("NOT_CONNECTED", guide.getString("state"));
    }

    @Test
    @DisplayName("the syncBank description tells the agent about the three codes and the guide")
    void syncDescribesTheGuide() {
      String d = FinancialAccountBankConnectionActions.actionContracts().get("syncBank")
          .getDescription();
      assertTrue(d.contains("BANK_NOT_CONNECTED"), d);
      assertTrue(d.contains("BANK_DISCONNECTED_RECONNECTABLE"), d);
      assertTrue(d.contains("BANK_NOT_APPLICABLE_CASH"), d);
      assertTrue(d.contains("BANK_CONNECTION_NOT_AVAILABLE_COUNTRY"), d);
      assertTrue(d.contains("bankConnectionGuide"), d);
    }
  }

  @Nested
  @DisplayName("wiring")
  class Wiring {

    @Test
    @DisplayName("FinancialAccountHandler declares the four actions and routes them to its stub")
    void wired() throws Exception {
      FinancialAccountHandler handler = new FinancialAccountHandler();
      assertTrue(handler.actionContracts().keySet()
          .containsAll(List.of("disconnectBank", "deleteBankConnection", "syncBank",
              "bankSyncStatus")));
      FinancialAccountBankConnectionActions stub = mock(FinancialAccountBankConnectionActions.class);
      NeoResponse answer = NeoResponse.ok(new JSONObject());
      NeoContext context = ctx("disconnectBank", ACCOUNT, "POST", true);
      when(stub.handle(context)).thenReturn(answer);
      handler.bankConnectionActions = stub;
      assertEquals(answer, handler.handle(context));
    }

    @Test
    @DisplayName("the endpoint SPEC is the spec the handler serves and the one in ETGO_SF_SPEC")
    void specAndHandler() throws Exception {
      assertEquals("financial-account-bank-connection",
          FinancialAccountBankConnectionEndpoint.SPEC);
      assertTrue(source("FinancialAccountBankConnectionHandler.java").contains("\"disconnect\""));
      java.nio.file.Path rel = java.nio.file.Path.of(
          "src-db/database/sourcedata/ETGO_SF_SPEC.xml");
      java.nio.file.Path fromRoot = java.nio.file.Path.of("modules/com.etendoerp.go").resolve(rel);
      String xml = java.nio.file.Files.readString(
          java.nio.file.Files.exists(fromRoot) ? fromRoot : rel);
      assertTrue(xml.contains("<![CDATA[" + FinancialAccountBankConnectionEndpoint.SPEC + "]]>"));
    }
  }

  /** A source of this package, from the Etendo root or from the module directory. */
  private static String source(String file) throws java.io.IOException {
    String rel = "src/com/etendoerp/go/schemaforge/" + file;
    java.nio.file.Path fromRoot = java.nio.file.Path.of("modules/com.etendoerp.go", rel);
    return java.nio.file.Files.readString(java.nio.file.Files.exists(fromRoot) ? fromRoot
        : java.nio.file.Path.of(rel));
  }
}
