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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.etendoerp.go.schemaforge.AbstractAccountTreeReportHandlerTest.describeFailure;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.List;

import javax.inject.Named;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.hibernate.Session;
import org.hibernate.query.NativeQuery;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.dal.service.OBQuery;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.common.enterprise.Organization;
import org.openbravo.model.financialmgmt.accounting.coa.AcctSchema;

import com.etendoerp.go.schemaforge.util.NeoAccessHelper;
import com.etendoerp.go.schemaforge.util.NeoReportParam;

/**
 * Unit tests for {@link TrialBalanceReportHandler} (ETP-5483 slice 2) — the MCP report tool
 * {@code generate_report_trial_balance}, a faithful Java port of
 * {@code artifacts/report-trial-balance/report-contract.json}'s {@code sql.query} plus
 * {@link TrialBalanceFolding} (whose own folding rules are covered by
 * {@code TrialBalanceFoldingTest}, not here).
 *
 * @covers com.etendoerp.go.schemaforge.TrialBalanceReportHandler
 * @covers com.etendoerp.go.schemaforge.AbstractSqlReportHandler
 * @covers com.etendoerp.go.schemaforge.AccountTreeBreakdown
 * @covers com.etendoerp.go.schemaforge.TrialBalanceFolding
 */
class TrialBalanceReportHandlerTest {

  private final TrialBalanceReportHandler handler = new TrialBalanceReportHandler();

  private static NeoContext context(String method, JSONObject body) {
    return NeoContext.builder().specName("report").entityName("report").httpMethod(method)
        .requestBody(body).build();
  }

  // -------------------------------------------------------------------------
  // @Named qualifier
  // -------------------------------------------------------------------------

  @Test
  @DisplayName("carries its own @Named qualifier")
  void carriesOwnNamedQualifier() {
    Named named = TrialBalanceReportHandler.class.getAnnotation(Named.class);
    assertNotNull(named);
    assertEquals("trialBalanceReportHandler", named.value());
  }

  // -------------------------------------------------------------------------
  // reportParameters
  // -------------------------------------------------------------------------

  @Test
  @DisplayName("declares accountLevel as a closed C/D/E/S set")
  void reportParametersDeclaresAccountLevelEnum() {
    NeoReportParam accountLevel = handler.reportParameters().orElseThrow().stream()
        .filter(p -> "accountLevel".equals(p.getName())).findFirst().orElseThrow();

    assertEquals(List.of("C", "D", "E", "S"), accountLevel.getAllowedValues());
  }

  @Test
  @DisplayName("declares groupBy as a closed dimension set")
  void reportParametersDeclaresGroupByEnum() {
    NeoReportParam groupBy = handler.reportParameters().orElseThrow().stream()
        .filter(p -> "groupBy".equals(p.getName())).findFirst().orElseThrow();

    assertEquals(List.of("bpartner", "product", "project", "costcenter"),
        groupBy.getAllowedValues());
  }

  @Test
  @DisplayName("declares includeClosingEntries as an optional boolean")
  void reportParametersDeclaresIncludeClosingEntries() {
    NeoReportParam p = handler.reportParameters().orElseThrow().stream()
        .filter(x -> "includeClosingEntries".equals(x.getName())).findFirst().orElseThrow();

    assertFalse(p.isRequired());
  }

  @Test
  @DisplayName("activity leaves O/R/C out by default and counts every O/R/C in the range when asked")
  void activityPredicateIsClassicByDefault() {
    String a = TrialBalanceReportHandler.ACTIVITY_PREDICATE;

    assertTrue(a.contains("NOT (fa.factaccttype = 'O' OR fa.factaccttype IN ('R', 'C'))"));
    assertTrue(a.contains("OR :includeClosingEntries = true"));
    assertFalse(a.contains("< :dateTo"), "R/C dated on dateTo must count when the flag is on");
  }

  // -------------------------------------------------------------------------
  // GET — describe
  // -------------------------------------------------------------------------

  @Test
  @DisplayName("GET with the grant returns the descriptor")
  void getWithGrantReturnsDescriptor() throws Exception {
    try (MockedStatic<NeoAccessHelper> accessMock = mockStatic(NeoAccessHelper.class)) {
      accessMock.when(() -> NeoAccessHelper.hasWindowAccess(anyString())).thenReturn(true);

      NeoResponse response = handler.handle(context("GET", null));

      assertEquals(200, response.getHttpStatus());
      assertEquals("Trial Balance", response.getBody().getString("name"));
      assertTrue(response.getBody().getJSONArray("parameters").length() > 0);
    }
  }

  // -------------------------------------------------------------------------
  // Client scoping — from OBContext, never from the request body
  // -------------------------------------------------------------------------

  /**
   * The core scoping guarantee: even if a caller stuffs an {@code ad_client_id}-shaped value
   * somewhere in the body, the query is bound to the SESSION's client — there is no body key this
   * handler reads for it at all. Verified by asserting the exact bind value passed to the native
   * query, resolved only through {@link OBContext}.
   */
  @Test
  @DisplayName("binds the query to OBContext's client, with no client id read from the body")
  void clientIdComesFromObContextNotBody() throws Exception {
    Client client = mock(Client.class);
    when(client.getId()).thenReturn("sessionClientId1");

    Organization org = mock(Organization.class);
    when(org.getId()).thenReturn("sessionOrgId1");
    AcctSchema schema = mock(AcctSchema.class);
    when(schema.getId()).thenReturn("schemaId1");
    when(org.getGeneralLedger()).thenReturn(schema);

    OBContext obContext = mock(OBContext.class);
    when(obContext.getCurrentClient()).thenReturn(client);
    // ETP-5793: the org is resolved through TenantOwnership, which checks the readable clients.
    when(org.getClient()).thenReturn(client);
    when(obContext.getReadableClients()).thenReturn(new String[] { "sessionClientId1" });
    when(obContext.getCurrentOrganization()).thenReturn(org);

    Session session = mock(Session.class);
    NativeQuery<Object[]> query = mock(NativeQuery.class);
    when(session.createNativeQuery(anyString())).thenReturn(query);
    when(query.setParameter(anyString(), any())).thenReturn(query);
    when(query.list()).thenReturn(Collections.emptyList());

    OBDal dal = mock(OBDal.class);
    when(dal.getSession()).thenReturn(session);
    when(dal.get(Organization.class, "sessionOrgId1")).thenReturn(org);

    try (MockedStatic<NeoAccessHelper> accessMock = mockStatic(NeoAccessHelper.class);
         MockedStatic<OBContext> contextMock = mockStatic(OBContext.class);
         MockedStatic<OBDal> obDalMock = mockStatic(OBDal.class)) {
      accessMock.when(() -> NeoAccessHelper.hasWindowAccess(anyString())).thenReturn(true);
      contextMock.when(OBContext::getOBContext).thenReturn(obContext);
      // setAdminMode(boolean)/restorePreviousMode are void statics; mockStatic leaves them as
      // harmless no-ops by default, so no explicit stub is needed for them.
      obDalMock.when(OBDal::getInstance).thenReturn(dal);

      JSONObject body = new JSONObject();
      body.put("dateFrom", "2026-01-01");
      body.put("dateTo", "2026-09-24");
      body.put("clientId", "attacker-supplied-client-id");
      body.put("ad_client_id", "attacker-supplied-client-id");

      NeoResponse response = handler.handle(context("POST", body));

      assertEquals(200, response.getHttpStatus(), () -> {
        try {
          return "Unexpected error: " + response.getBody();
        } catch (Exception e) {
          return "Unexpected non-200 response";
        }
      });

      ArgumentCaptor<Object> valueCaptor = ArgumentCaptor.forClass(Object.class);
      ArgumentCaptor<String> nameCaptor = ArgumentCaptor.forClass(String.class);
      verify(query, atLeastOnce())
          .setParameter(nameCaptor.capture(), valueCaptor.capture());

      int clientIdParamIndex = nameCaptor.getAllValues().indexOf("clientId");
      assertTrue(clientIdParamIndex >= 0, "the query must bind a clientId parameter");
      assertEquals("sessionClientId1", valueCaptor.getAllValues().get(clientIdParamIndex),
          "clientId must come from OBContext's current client, never from the request body");

      JSONObject responseData = response.getBody().getJSONObject("response");
      assertEquals(0, responseData.getInt("count"));
      assertFalse(responseData.getJSONObject("meta").toString().contains("attacker-supplied"),
          "the body's spoofed client id must never reach the response either");
    }
  }

  // -------------------------------------------------------------------------
  // Accounting-schema fallback (AbstractSqlReportHandler#resolveAcctSchemaId)
  // -------------------------------------------------------------------------

  /**
   * ETP-5794: an org without a general ledger falls back to an {@link OBQuery} over
   * {@link AcctSchema}. OBQuery does not translate a bare {@code this} (it reached PostgreSQL
   * literally and aborted the transaction) nor the column name {@code ad_client}, so the HQL
   * must alias the root and qualify every root property with that alias.
   */
  @Test
  @DisplayName("org without general ledger: the fallback HQL aliases the root, no bare this")
  @SuppressWarnings("unchecked")
  void acctSchemaFallbackHqlAliasesTheRoot() {
    Client client = mock(Client.class);
    when(client.getId()).thenReturn("sessionClientId1");
    Organization org = mock(Organization.class);
    when(org.getClient()).thenReturn(client);
    when(org.getGeneralLedger()).thenReturn(null);

    OBContext obContext = mock(OBContext.class);
    when(obContext.getCurrentClient()).thenReturn(client);
    when(obContext.getReadableClients()).thenReturn(new String[] { "sessionClientId1" });

    AcctSchema linked = mock(AcctSchema.class);
    when(linked.getId()).thenReturn("linkedSchemaId");
    OBQuery<AcctSchema> schemaQuery = mock(OBQuery.class);
    when(schemaQuery.setNamedParameter(anyString(), any())).thenReturn(schemaQuery);
    when(schemaQuery.uniqueResult()).thenReturn(linked);

    OBDal dal = mock(OBDal.class);
    when(dal.get(Organization.class, "orgNoLedger")).thenReturn(org);
    when(dal.createQuery(eq(AcctSchema.class), anyString())).thenReturn(schemaQuery);

    try (MockedStatic<OBContext> contextMock = mockStatic(OBContext.class);
         MockedStatic<OBDal> obDalMock = mockStatic(OBDal.class)) {
      contextMock.when(OBContext::getOBContext).thenReturn(obContext);
      obDalMock.when(OBDal::getInstance).thenReturn(dal);

      assertEquals("linkedSchemaId", handler.resolveAcctSchemaId(new JSONObject(), "orgNoLedger"));

      ArgumentCaptor<String> hql = ArgumentCaptor.forClass(String.class);
      verify(dal).createQuery(eq(AcctSchema.class), hql.capture());
      assertEquals("as s where s.client.id = :clientId and s.active = true"
          + " and exists (from OrganizationAcctSchema oas where oas.accountingSchema = s"
          + " and oas.organization.id = :orgId and oas.active = true) order by s.id",
          hql.getValue());
      verify(schemaQuery).setNamedParameter("clientId", "sessionClientId1");
      verify(schemaQuery).setNamedParameter("orgId", "orgNoLedger");
    }
  }

  @Test
  @DisplayName("the outer join to c_elementvalue is scoped to the schema's account element")
  void outerElementValueJoinIsScopedToTheSchemaElement() throws Exception {
    AbstractAccountTreeReportHandlerTest.Captured c = AbstractAccountTreeReportHandlerTest.run(
        handler, new JSONObject().put("dateFrom", "2026-01-01").put("dateTo", "2026-09-24"));

    String sql = String.join(" ", c.sql).replaceAll("\\s+", " ");
    assertTrue(sql.contains("JOIN c_elementvalue ev ON ev.c_elementvalue_id = a.anc_id "
        + "AND ev.c_element_id = (SELECT ase.c_element_id FROM c_acctschema_element ase "
        + "WHERE ase.c_acctschema_id = :acctSchemaId AND ase.elementtype = 'AC' LIMIT 1)"), sql);
  }

  // -------------------------------------------------------------------------
  // breakdown (ETP-6293)
  // -------------------------------------------------------------------------

  private static Object[] sqlRow(String accountNo, String accountId, String closing) {
    return new Object[] { accountNo, accountId, "Name " + accountNo, null, null, null, null, null,
        null, null, null, BigDecimal.ZERO, new BigDecimal(closing), BigDecimal.ZERO,
        new BigDecimal(closing) };
  }

  @Test
  @DisplayName("declares breakdown as a closed none/month/quarter set")
  void reportParametersDeclaresBreakdownEnum() {
    NeoReportParam breakdown = handler.reportParameters().orElseThrow().stream()
        .filter(p -> "breakdown".equals(p.getName())).findFirst().orElseThrow();

    assertEquals(List.of("none", "month", "quarter"), breakdown.getAllowedValues());
  }

  @Test
  @DisplayName("an unknown breakdown is refused with 400 before any query runs")
  void unknownBreakdownIsRefusedBeforeQuerying() throws Exception {
    try (MockedStatic<NeoAccessHelper> accessMock = mockStatic(NeoAccessHelper.class);
         MockedStatic<OBContext> contextMock = mockStatic(OBContext.class);
         MockedStatic<OBDal> obDalMock = mockStatic(OBDal.class)) {
      accessMock.when(() -> NeoAccessHelper.hasWindowAccess(anyString())).thenReturn(true);
      AbstractAccountTreeReportHandlerTest.stubHappyPathObContextAndDal(contextMock, obDalMock,
          Collections.emptyList());

      NeoResponse response = handler.handle(context("POST", new JSONObject()
          .put("dateFrom", "2026-01-01").put("dateTo", "2026-03-31").put("breakdown", "week")));

      assertEquals(400, response.getHttpStatus());
      assertEquals("breakdown_invalid", response.getBody().getString("error"));
      verify(OBDal.getInstance().getSession(), never()).createNativeQuery(anyString());
    }
  }

  @Test
  @DisplayName("a breakdown over more than 24 periods is refused with 400 before any query runs")
  void tooManyBreakdownPeriodsAreRefusedBeforeQuerying() throws Exception {
    try (MockedStatic<NeoAccessHelper> accessMock = mockStatic(NeoAccessHelper.class);
         MockedStatic<OBContext> contextMock = mockStatic(OBContext.class);
         MockedStatic<OBDal> obDalMock = mockStatic(OBDal.class)) {
      accessMock.when(() -> NeoAccessHelper.hasWindowAccess(anyString())).thenReturn(true);
      AbstractAccountTreeReportHandlerTest.stubHappyPathObContextAndDal(contextMock, obDalMock,
          Collections.emptyList());

      NeoResponse response = handler.handle(context("POST", new JSONObject()
          .put("dateFrom", "2024-01-01").put("dateTo", "2026-03-31").put("breakdown", "month")));

      assertEquals(400, response.getHttpStatus());
      assertEquals("breakdown_too_many_periods", response.getBody().getString("error"));
      verify(OBDal.getInstance().getSession(), never()).createNativeQuery(anyString());
    }
  }

  @Test
  @DisplayName("a month breakdown writes each row's closing per slice, 0 where a slice lacks it")
  void monthBreakdownWritesByPeriodPerRow() throws Exception {
    try (MockedStatic<NeoAccessHelper> accessMock = mockStatic(NeoAccessHelper.class);
         MockedStatic<OBContext> contextMock = mockStatic(OBContext.class);
         MockedStatic<OBDal> obDalMock = mockStatic(OBDal.class)) {
      accessMock.when(() -> NeoAccessHelper.hasWindowAccess(anyString())).thenReturn(true);
      NativeQuery<Object[]> query = AbstractAccountTreeReportHandlerTest
          .stubHappyPathObContextAndDal(contextMock, obDalMock, Collections.emptyList());
      // 1st call: the whole range; then one per slice (Jan, Feb, Mar). Account B has no Feb entry.
      when(query.list()).thenReturn(
          List.of(sqlRow("1", "A", "130"), sqlRow("2", "B", "60")),
          List.of(sqlRow("1", "A", "100"), sqlRow("2", "B", "50")),
          Collections.singletonList(sqlRow("1", "A", "120")),
          List.of(sqlRow("1", "A", "130"), sqlRow("2", "B", "60")));

      NeoResponse response = handler.handle(context("POST", new JSONObject()
          .put("dateFrom", "2026-01-01").put("dateTo", "2026-03-31").put("breakdown", "month")));

      assertEquals(200, response.getHttpStatus(), () -> describeFailure(response));
      JSONObject out = response.getBody().getJSONObject("response");
      JSONArray data = out.getJSONArray("data");
      assertEquals(2, data.length());
      JSONObject a = data.getJSONObject(0).getJSONObject("byPeriod");
      JSONObject b = data.getJSONObject(1).getJSONObject("byPeriod");
      assertEquals(3, a.length());
      assertEquals(0, new BigDecimal("100").compareTo(new BigDecimal(a.getString("2026-01"))));
      assertEquals(0, new BigDecimal("120").compareTo(new BigDecimal(a.getString("2026-02"))));
      assertEquals(0, new BigDecimal("130").compareTo(new BigDecimal(a.getString("2026-03"))));
      assertEquals(0, new BigDecimal("50").compareTo(new BigDecimal(b.getString("2026-01"))));
      assertEquals(0, BigDecimal.ZERO.compareTo(new BigDecimal(b.getString("2026-02"))));
      assertEquals(0, new BigDecimal("60").compareTo(new BigDecimal(b.getString("2026-03"))));

      JSONObject meta = out.getJSONObject("meta");
      assertEquals("month", meta.getString("breakdown"));
      JSONArray periods = meta.getJSONArray("periods");
      assertEquals(3, periods.length());
      assertEquals("2026-02", periods.getJSONObject(1).getString("key"));
      assertEquals("2026-02-01", periods.getJSONObject(1).getString("dateFrom"));
      assertEquals("2026-02-28", periods.getJSONObject(1).getString("dateTo"));
    }
  }

  @Test
  @DisplayName("an account only a slice carries is listed in account order with zero range amounts")
  void monthBreakdownListsAccountsOnlyASliceCarries() throws Exception {
    JSONArray data = runMonthBreakdown(new JSONObject(), List.of(
        List.of(sqlRow("100", "A", "10"), sqlRow("300", "C", "30")),
        Collections.singletonList(sqlRow("100", "A", "10")),
        Collections.singletonList(sqlRow("129", "R", "-40"))));

    assertEquals(3, data.length());
    JSONObject result = data.getJSONObject(1);
    assertEquals("129", result.getString("account_no"));
    for (String column : List.of("opening_balance", "activity_debit", "activity_credit",
        "closing_balance")) {
      assertAmount("0", result, column);
    }
    assertAmount("0", result.getJSONObject("byPeriod"), "2026-01");
    assertAmount("-40", result.getJSONObject("byPeriod"), "2026-02");
  }

  @Test
  @DisplayName("same-named partners share one row, whichever partner id a slice brings")
  void monthBreakdownKeysSameNamedPartnersIntoOneRow() throws Exception {
    JSONArray data = runMonthBreakdown(new JSONObject().put("groupBy", "bpartner"), List.of(
        List.of(partnerRow("bp-1", "10"), partnerRow("bp-2", "5")),
        Collections.singletonList(partnerRow("bp-1", "10")),
        Collections.singletonList(partnerRow("bp-2", "15"))));

    assertEquals(1, data.length());
    JSONObject row = data.getJSONObject(0);
    assertEquals("bp-1", row.getString("dimensionId"));
    assertAmount("10", row.getJSONObject("byPeriod"), "2026-01");
    assertAmount("15", row.getJSONObject("byPeriod"), "2026-02");
  }

  private static Object[] partnerRow(String partnerId, String closing) {
    Object[] row = sqlRow("430", "A", closing);
    row[3] = partnerId;
    row[4] = "Acme";
    return row;
  }

  private static void assertAmount(String expected, JSONObject json, String key) throws Exception {
    assertEquals(0, new BigDecimal(expected).compareTo(new BigDecimal(json.getString(key))),
        key + " = " + json.getString(key));
  }

  /** Jan-Feb 2026 by month; {@code answers} are the range query's rows, then each slice's. */
  private JSONArray runMonthBreakdown(JSONObject body, List<List<Object[]>> answers)
      throws Exception {
    try (MockedStatic<NeoAccessHelper> accessMock = mockStatic(NeoAccessHelper.class);
         MockedStatic<OBContext> contextMock = mockStatic(OBContext.class);
         MockedStatic<OBDal> obDalMock = mockStatic(OBDal.class)) {
      accessMock.when(() -> NeoAccessHelper.hasWindowAccess(anyString())).thenReturn(true);
      NativeQuery<Object[]> query = AbstractAccountTreeReportHandlerTest
          .stubHappyPathObContextAndDal(contextMock, obDalMock, Collections.emptyList());
      when(query.list()).thenReturn(answers.get(0), answers.get(1), answers.get(2));

      NeoResponse response = handler.handle(context("POST", body.put("dateFrom", "2026-01-01")
          .put("dateTo", "2026-02-28").put("breakdown", "month")));

      assertEquals(200, response.getHttpStatus(), () -> describeFailure(response));
      return response.getBody().getJSONObject("response").getJSONArray("data");
    }
  }

  @Test
  @DisplayName("a quarter breakdown counts from dateFrom's month and its flags reach every query")
  void quarterBreakdownSlicesFromDateFromAndKeepsFlagsPerPeriod() throws Exception {
    try (MockedStatic<NeoAccessHelper> accessMock = mockStatic(NeoAccessHelper.class);
         MockedStatic<OBContext> contextMock = mockStatic(OBContext.class);
         MockedStatic<OBDal> obDalMock = mockStatic(OBDal.class)) {
      accessMock.when(() -> NeoAccessHelper.hasWindowAccess(anyString())).thenReturn(true);
      NativeQuery<Object[]> query = AbstractAccountTreeReportHandlerTest
          .stubHappyPathObContextAndDal(contextMock, obDalMock, Collections.emptyList());
      when(query.list()).thenReturn(
          List.of(sqlRow("100", "A", "30"), sqlRow("200", "B", "5")),
          List.of(sqlRow("100", "A", "10"), sqlRow("200", "B", "5")),
          Collections.singletonList(sqlRow("100", "A", "30")));

      // Both flags are the opposite of their defaults.
      NeoResponse response = handler.handle(context("POST", new JSONObject()
          .put("dateFrom", "2026-02-01").put("dateTo", "2026-07-31").put("breakdown", "quarter")
          .put("openingEntryAmount", false).put("includeClosingEntries", true)));

      assertEquals(200, response.getHttpStatus(), () -> describeFailure(response));
      JSONObject out = response.getBody().getJSONObject("response");
      JSONArray periods = out.getJSONObject("meta").getJSONArray("periods");
      assertEquals(2, periods.length());
      assertEquals("2026-02/2026-04", periods.getJSONObject(0).getString("key"));
      assertEquals("2026-05/2026-07", periods.getJSONObject(1).getString("key"));

      JSONArray data = out.getJSONArray("data");
      assertEquals(2, data.length());
      assertAmount("10", data.getJSONObject(0).getJSONObject("byPeriod"), "2026-02/2026-04");
      assertAmount("30", data.getJSONObject(0).getJSONObject("byPeriod"), "2026-05/2026-07");
      assertAmount("5", data.getJSONObject(1).getJSONObject("byPeriod"), "2026-02/2026-04");
      assertAmount("0", data.getJSONObject(1).getJSONObject("byPeriod"), "2026-05/2026-07");

      // One binding per query: the range, then each period.
      assertEquals(List.of(false, false, false), boundValues(query, "openingEntryAmount"));
      assertEquals(List.of(true, true, true), boundValues(query, "includeClosingEntries"));
      assertEquals(List.of("2026-02-01", "2026-02-01", "2026-05-01"),
          boundValues(query, "dateFrom").stream().map(String::valueOf).toList());
    }
  }

  private static List<Object> boundValues(NativeQuery<Object[]> query, String name) {
    ArgumentCaptor<Object> values = ArgumentCaptor.forClass(Object.class);
    verify(query, atLeastOnce()).setParameter(eq(name), values.capture());
    return values.getAllValues();
  }
}
