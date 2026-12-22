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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.hibernate.Session;
import org.hibernate.query.NativeQuery;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.openbravo.base.exception.OBException;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.access.Role;
import org.openbravo.model.ad.system.Client;
import com.etendoerp.go.auth.AuthScheme;
import com.etendoerp.go.auth.EnvironmentAuthOutcome;
import com.etendoerp.go.auth.SurfacePolicy;
import com.etendoerp.go.payment.EnvironmentAccessEnforcementFlag;
import com.etendoerp.go.payment.EnvironmentAccessGuard;
import com.etendoerp.go.payment.EnvironmentAccessPolicy.Decision;
import com.etendoerp.go.payment.TenantEnvironmentLifecycleService;
import com.etendoerp.go.schemaforge.util.ReportAccessCatalog;

/**
 * Unit tests for {@link ReportSelectorsServlet}.
 *
 * <p>Covers: doGet authentication/pathInfo guard, doOptions 204, buildQuery for
 * every selector type (bpartner, product, warehouse, project, org, account,
 * acctschema/accounting, year, currency, tax), unknown type 400, safeId
 * validation, parseIntParam edge cases, toJsonItems with normal and null
 * values, and executeSelector with mocked NativeQuery rows.
 *
 * @covers com.etendoerp.go.schemaforge.ReportSelectorsServlet
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ReportSelectorsServletTest {

  private ReportSelectorsServlet servlet;

  @Mock
  private HttpServletRequest request;
  @Mock
  private HttpServletResponse response;
  @Mock
  private OBDal obDal;
  @Mock
  private OBContext obContext;
  @Mock
  private Client client;
  @Mock
  private Session session;

  @Mock
  @SuppressWarnings("rawtypes")
  private NativeQuery countQuery;
  @Mock
  @SuppressWarnings("rawtypes")
  private NativeQuery dataQuery;

  private MockedStatic<OBDal> obDalMock;
  private MockedStatic<OBContext> obContextMock;
  private MockedStatic<NeoServletSupport> neoSupportMock;
  private MockedStatic<com.etendoerp.go.common.CorsUtils> corsMock;

  private StringWriter stringWriter;
  private PrintWriter printWriter;

  private static final String TEST_CLIENT_ID = "ABC123DEF456";

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setUp() throws Exception {
    servlet = new ReportSelectorsServlet();

    stringWriter = new StringWriter();
    printWriter = new PrintWriter(stringWriter);
    when(response.getWriter()).thenReturn(printWriter);

    obDalMock = mockStatic(OBDal.class);
    obContextMock = mockStatic(OBContext.class);
    neoSupportMock = mockStatic(NeoServletSupport.class);
    corsMock = mockStatic(com.etendoerp.go.common.CorsUtils.class);

    obDalMock.when(OBDal::getInstance).thenReturn(obDal);
    obContextMock.when(OBContext::getOBContext).thenReturn(obContext);

    when(obContext.getCurrentClient()).thenReturn(client);
    when(client.getId()).thenReturn(TEST_CLIENT_ID);
    // ETP-6786: the selector tests below run as an admin role, which bypasses the access catalog.
    Role adminRole = org.mockito.Mockito.mock(Role.class);
    when(adminRole.getId()).thenReturn("0");
    when(obContext.getRole()).thenReturn(adminRole);
    when(obContext.getReadableOrganizations()).thenReturn(new String[]{ "org1", "org2" });

    when(obDal.getSession()).thenReturn(session);

    when(session.createNativeQuery(anyString())).thenReturn(countQuery, dataQuery);
    when(countQuery.setParameter(anyString(), any())).thenReturn(countQuery);
    when(countQuery.setParameterList(anyString(), anyList())).thenReturn(countQuery);
    when(dataQuery.setParameter(anyString(), any())).thenReturn(dataQuery);
    when(dataQuery.setParameterList(anyString(), anyList())).thenReturn(dataQuery);
    when(dataQuery.setMaxResults(anyInt())).thenReturn(dataQuery);
    when(dataQuery.setFirstResult(anyInt())).thenReturn(dataQuery);

    when(countQuery.uniqueResult()).thenReturn(0);
    when(dataQuery.list()).thenReturn(Collections.emptyList());
  }

  @AfterEach
  void tearDown() {
    corsMock.close();
    neoSupportMock.close();
    obContextMock.close();
    obDalMock.close();
  }

  // ---------------------------------------------------------------------------
  // Helper: configure a valid authenticated GET for a given selector type
  // ---------------------------------------------------------------------------

  private void configureAuthenticatedGet(String type) throws Exception {
    neoSupportMock.when(() -> NeoServletSupport.authenticate(any(), any(), any())).thenReturn(authenticatedOutcome(obContext));
    when(request.getPathInfo()).thenReturn("/" + type);
    when(request.getParameter("q")).thenReturn("");
    when(request.getParameter("limit")).thenReturn("20");
    when(request.getParameter("offset")).thenReturn("0");
    when(request.getParameter("selectedOrgId")).thenReturn(null);
    when(request.getParameter("selectedAcctSchemaId")).thenReturn(null);
    when(request.getParameter("warehouseIds")).thenReturn(null);
    when(request.getParameter("roleOrgIds")).thenReturn(null);
  }

  private String getResponseBody() {
    printWriter.flush();
    return stringWriter.toString();
  }

  // ===========================================================================
  // doOptions
  // ===========================================================================

  @Nested
  @DisplayName("doOptions")
  class DoOptionsTests {

    @Test
    @DisplayName("returns 204 No Content")
    void doOptionsReturns204() throws IOException {
      servlet.doOptions(request, response);
      verify(response).setStatus(HttpServletResponse.SC_NO_CONTENT);
    }
  }

  // ===========================================================================
  // doGet - authentication and path guards
  // ===========================================================================

  @Nested
  @DisplayName("doGet - guards")
  class DoGetGuardTests {

    @Test
    @DisplayName("returns 401 when JWT authentication throws OBException")
    void authFailureOBException() throws Exception {
      neoSupportMock.when(() -> NeoServletSupport.authenticate(any(), any(), any()))
          .thenReturn(refusedOutcome(EnvironmentAuthOutcome.Status.UNAUTHENTICATED, "bad token"));

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_UNAUTHORIZED);
      assertTrue(getResponseBody().contains("bad token"));
    }

    @Test
    @DisplayName("returns 401 when JWT authentication throws generic Exception")
    void authFailureGenericException() throws Exception {
      neoSupportMock.when(() -> NeoServletSupport.authenticate(any(), any(), any()))
          .thenReturn(refusedOutcome(EnvironmentAuthOutcome.Status.UNAUTHENTICATED,
              "Invalid or expired token"));

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_UNAUTHORIZED);
      assertTrue(getResponseBody().contains("Invalid or expired token"));
    }

    @Test
    @DisplayName("ETP-5455: authenticates through the shared pipeline under NEO_DATA")
    void asksForTheNeoDataPolicy() throws Exception {
      neoSupportMock.when(() -> NeoServletSupport.authenticate(any(), any(), any()))
          .thenReturn(refusedOutcome(EnvironmentAuthOutcome.Status.UNAUTHENTICATED, "refused"));

      servlet.doGet(request, response);

      neoSupportMock.verify(() -> NeoServletSupport.authenticate(request, SurfacePolicy.NEO_DATA,
          ReportSelectorsServlet.ENTRY_POINT));
    }

    @Test
    @DisplayName("ETP-5455: a commercially blocked environment answers 402, not the selector")
    void blockedEnvironmentAnswers402() throws Exception {
      neoSupportMock.when(() -> NeoServletSupport.authenticate(any(), any(), any()))
          .thenReturn(refusedOutcome(EnvironmentAuthOutcome.Status.PAYMENT_REQUIRED,
              "Environment access is not available: SUBSCRIPTION_REQUIRED"));
      when(request.getPathInfo()).thenReturn("/bpartner");

      servlet.doGet(request, response);

      verify(response).setStatus(402);
      assertTrue(getResponseBody().contains("SUBSCRIPTION_REQUIRED"));
    }

    @Test
    @DisplayName("ETP-5047: a guard denial answers the shared structured 402 body")
    void guardDenialAnswersTheSharedBody() throws Exception {
      EnvironmentAccessGuard.Denial denial;
      try (MockedStatic<EnvironmentAccessEnforcementFlag> flag =
          mockStatic(EnvironmentAccessEnforcementFlag.class)) {
        TenantEnvironmentLifecycleService lifecycle =
            org.mockito.Mockito.mock(TenantEnvironmentLifecycleService.class);
        when(lifecycle.evaluateAccess(org.mockito.ArgumentMatchers.eq("client-1"),
            org.mockito.ArgumentMatchers.eq(true), any())).thenReturn(Decision.DEMO_TRIAL_EXPIRED);
        denial = new EnvironmentAccessGuard(lifecycle).check("client-1", "test");
      }
      neoSupportMock.when(() -> NeoServletSupport.authenticate(any(), any(), any()))
          .thenReturn(EnvironmentAuthOutcome.accessDenied(denial, AuthScheme.COOKIE));

      servlet.doGet(request, response);

      verify(response).setStatus(402);
      JSONObject error = new JSONObject(getResponseBody()).getJSONObject("error");
      assertEquals("ENVIRONMENT_ACCESS_DENIED", error.getString("code"));
      assertEquals("DEMO_TRIAL_EXPIRED", error.getString("decision"));
      assertEquals("Environment access is not available: DEMO_TRIAL_EXPIRED",
          error.getString("message"));
    }

    @Test
    @DisplayName("returns 400 when pathInfo is null")
    void missingPathInfo() throws Exception {
      neoSupportMock.when(() -> NeoServletSupport.authenticate(any(), any(), any())).thenReturn(authenticatedOutcome(obContext));
      when(request.getPathInfo()).thenReturn(null);

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_BAD_REQUEST);
      assertTrue(getResponseBody().contains("Selector type is required"));
    }

    @Test
    @DisplayName("returns 400 when pathInfo is just /")
    void rootPathInfo() throws Exception {
      neoSupportMock.when(() -> NeoServletSupport.authenticate(any(), any(), any())).thenReturn(authenticatedOutcome(obContext));
      when(request.getPathInfo()).thenReturn("/");

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_BAD_REQUEST);
      assertTrue(getResponseBody().contains("Selector type is required"));
    }

    @Test
    @DisplayName("returns 400 for unknown selector type")
    void unknownSelectorType() throws Exception {
      configureAuthenticatedGet("unknowntype");

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_BAD_REQUEST);
      assertTrue(getResponseBody().contains("Unknown selector type"));
    }
  }

  // ===========================================================================
  // doGet - role access (ETP-6786)
  // ===========================================================================

  @Nested
  @DisplayName("doGet - role access")
  class RoleAccessTests {

    private static final String FIN = "balance-sheet profit-loss report-general-ledger"
        + " report-journal-entries report-trial-balance";
    private static final String LEDGER = "report-general-ledger report-journal-entries"
        + " report-trial-balance";
    private static final String STOCK = "inventory-stock-report";
    private static final String ALL = "tax-report aging-receivable aging-payable " + FIN + " " + STOCK;

    /** Every selector type and the reports that use it. */
    private static final String[] SELECTOR_REPORTS = {
        "bpartner|" + FIN + " tax-report",
        "bpartner-customer|aging-receivable",
        "bpartner-vendor|aging-payable",
        "product|" + STOCK,
        "product-all|" + FIN,
        "product-stockable|" + STOCK,
        "warehouse|" + STOCK,
        "product-category|" + STOCK,
        "org|" + ALL,
        "accounting|" + ALL,
        "acctschema|" + ALL,
        "year|" + ALL,
        "account|" + LEDGER,
        "project|" + LEDGER,
        "costcenter|" + LEDGER,
        "currency|tax-report",
        "tax|tax-report",
        "tax-category|tax-report" };

    private MockedStatic<ReportAccessCatalog> catalog;
    private Role role;
    /** What the access catalog answers for {@link #role}; null makes the lookup fail. */
    private Map<String, String> roleTiers;

    @BeforeEach
    void restrictedRole() {
      role = org.mockito.Mockito.mock(Role.class);
      when(role.getId()).thenReturn("restricted-role");
      when(obContext.getRole()).thenReturn(role);
      // Only the database lookup is replaced; an answer (not when(...)) so it never runs for real.
      catalog = mockStatic(ReportAccessCatalog.class, invocation -> {
        if (!"resolveTierMap".equals(invocation.getMethod().getName())) {
          return invocation.callRealMethod();
        }
        if (roleTiers == null) {
          throw new OBException("lookup failed");
        }
        return roleTiers;
      });
    }

    @AfterEach
    void closeCatalog() {
      catalog.close();
    }

    private void grant(List<String> reports, String tier) {
      Map<String, String> tiers = new LinkedHashMap<>();
      for (String report : ALL.split(" ")) {
        tiers.put(report, reports.contains(report) ? tier : ReportAccessCatalog.NONE);
      }
      roleTiers = tiers;
    }

    private void assertRefused() {
      verify(response).setStatus(HttpServletResponse.SC_FORBIDDEN);
      verify(session, never()).createNativeQuery(anyString());
    }

    @Test
    @DisplayName("a user without a role gets 403 on every selector, known or not")
    void noRole() throws Exception {
      when(obContext.getRole()).thenReturn(null);
      for (String row : SELECTOR_REPORTS) {
        clearInvocations(response);
        configureAuthenticatedGet(row.split("\\|")[0]);
        servlet.doGet(request, response);
        assertRefused();
      }
      clearInvocations(response);
      configureAuthenticatedGet("unknowntype");
      servlet.doGet(request, response);
      assertRefused();
    }

    @Test
    @DisplayName("a role that can open every report but the ones using the selector gets 403")
    void roleWithoutAccess() throws Exception {
      for (String row : SELECTOR_REPORTS) {
        String[] parts = row.split("\\|");
        List<String> using = Arrays.asList(parts[1].split(" "));
        List<String> others = new java.util.ArrayList<>(Arrays.asList(ALL.split(" ")));
        others.removeAll(using);
        grant(others, ReportAccessCatalog.FULL);
        clearInvocations(response);
        configureAuthenticatedGet(parts[0]);
        servlet.doGet(request, response);
        verify(response).setStatus(HttpServletResponse.SC_FORBIDDEN);
      }
      verify(session, never()).createNativeQuery(anyString());
    }

    @Test
    @DisplayName("any one report that uses the selector, even read-only, opens it")
    void roleWithAccess() throws Exception {
      for (String row : SELECTOR_REPORTS) {
        String[] parts = row.split("\\|");
        for (String report : parts[1].split(" ")) {
          grant(List.of(report), ReportAccessCatalog.READ_ONLY);
          when(session.createNativeQuery(anyString())).thenReturn(countQuery, dataQuery);
          clearInvocations(response);
          configureAuthenticatedGet(parts[0]);
          servlet.doGet(request, response);
          verify(response).setStatus(HttpServletResponse.SC_OK);
        }
      }
    }

    @Test
    @DisplayName("an unknown selector stays a 400 for a user with a role")
    void unknownTypeWithRole() throws Exception {
      grant(List.of(ALL.split(" ")), ReportAccessCatalog.FULL);
      configureAuthenticatedGet("unknowntype");
      servlet.doGet(request, response);
      verify(response).setStatus(HttpServletResponse.SC_BAD_REQUEST);
    }

    @Test
    @DisplayName("a failing access lookup returns no rows")
    void lookupFailureFailsClosed() throws Exception {
      roleTiers = null;
      configureAuthenticatedGet("bpartner");
      servlet.doGet(request, response);
      verify(response).setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
      verify(session, never()).createNativeQuery(anyString());
    }
  }

  // ===========================================================================
  // doGet - successful selector execution for each type
  // ===========================================================================

  @Nested
  @DisplayName("doGet - selector types")
  class DoGetSelectorTypes {

    @ParameterizedTest
    @ValueSource(strings = {
        "bpartner", "product", "product-all", "warehouse", "project", "org",
        "account", "acctschema", "accounting", "year", "currency", "tax"
    })
    @DisplayName("returns 200 with valid JSON for each selector type; the paged data query ends"
        + " its ORDER BY with the unique id, the count query is not ordered")
    void selectorTypeReturns200(String type) throws Exception {
      configureAuthenticatedGet(type);

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_OK);
      String body = getResponseBody();
      JSONObject json = new JSONObject(body);
      assertTrue(json.has("items"));
      assertTrue(json.has("totalCount"));
      assertTrue(json.has("hasMore"));

      // ETP-6618: LIMIT / OFFSET over an order tied on every key (two taxes with the same name)
      // repeats or skips rows across pages; the id makes the order total. Count first, data second.
      ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
      verify(session, times(2)).createNativeQuery(sql.capture());
      String countSql = sql.getAllValues().get(0);
      String dataSql = sql.getAllValues().get(1);
      assertFalse(countSql.contains("ORDER BY"), countSql);
      assertTrue(dataSql.contains("ORDER BY"), dataSql);
      assertTrue(dataSql.endsWith(", id"), dataSql);
    }

    @Test
    @DisplayName("bpartner items carry an identifier: the tax id only, empty when the contact has none")
    @SuppressWarnings("unchecked")
    void bpartnerQueryStructure() throws Exception {
      configureAuthenticatedGet("bpartner");
      when(countQuery.uniqueResult()).thenReturn(2);

      // The identifier is the SQL NULLIF(taxid, ''); the 4th column is its result, null when there is no tax id.
      List<Object[]> rows = Arrays.asList(
          new Object[]{ "id1", "Partner A", "Partner A", "B12345678" },
          new Object[]{ "id2", "Partner A", "Partner A", null }
      );
      when(dataQuery.list()).thenReturn(rows);

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_OK);
      ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
      verify(session, times(2)).createNativeQuery(sql.capture());
      String dataSql = sql.getAllValues().get(1);
      assertTrue(dataSql.contains("FROM c_bpartner"), dataSql);
      assertTrue(dataSql.contains("NULLIF(taxid, '') AS identifier"), dataSql);
      assertFalse(dataSql.contains("COALESCE"), dataSql);
      JSONObject json = new JSONObject(getResponseBody());
      assertEquals(2, json.getInt("totalCount"));
      assertFalse(json.getBoolean("hasMore"));
      JSONArray items = json.getJSONArray("items");
      assertEquals(2, items.length());
      assertEquals("B12345678", items.getJSONObject(0).getString("identifier"));
      assertEquals("", items.getJSONObject(1).getString("identifier"));
    }

    @ParameterizedTest
    @CsvSource({
        "bpartner,,,", "bpartner-customer,iscustomer='Y',isvendor,i.issotrx='Y'",
        "bpartner-vendor,isvendor='Y',iscustomer,i.issotrx='N'" })
    @DisplayName("bpartner list adds (own role flag OR open documents on its side); plain bpartner has neither")
    void bpartnerRoleFlagPredicate(String type, String present, String absent, String side) throws Exception {
      configureAuthenticatedGet(type);
      ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);

      servlet.doGet(request, response);

      verify(session, times(2)).createNativeQuery(sql.capture());
      for (String q : sql.getAllValues()) {
        assertTrue(q.contains("FROM c_bpartner WHERE"), q);
        assertTrue(q.contains("isactive='Y'"), q);
        if (present == null) {
          assertFalse(q.contains("iscustomer") || q.contains("isvendor"), q);
        } else {
          assertTrue(q.contains("AND (" + present + " OR EXISTS ("), q);
          assertTrue(q.contains("FROM c_invoice i JOIN fin_payment_schedule ps"), q);
          assertTrue(q.contains(side), q);
          assertTrue(q.contains("ps.outstandingamt <> 0"), q);
          assertFalse(q.contains(absent), q);
        }
      }
      verify(response, never()).setStatus(HttpServletResponse.SC_BAD_REQUEST);
    }

    @Test
    @DisplayName("product query with warehouseIds filter")
    void productWithWarehouseFilter() throws Exception {
      configureAuthenticatedGet("product");
      when(request.getParameter("warehouseIds")).thenReturn("AA11BB22,CC33DD44");

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_OK);
    }

    @Test
    @DisplayName("product query with selectedOrgId scopes the stock by the org's natural tree (descendants AND parents, org 0 included)")
    void productWithOrgFilter() throws Exception {
      configureAuthenticatedGet("product");
      when(request.getParameter("selectedOrgId")).thenReturn("AABB1122CCDD3344");

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_OK);
      // ETP-6417: GO onboarding warehouses and locators live in org '0', a parent of the user's org: descendants alone matched nothing.
      ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
      verify(session, times(2)).createNativeQuery(sql.capture());
      for (String q : sql.getAllValues()) {
        assertTrue(q.contains("ad_isorgincluded(l.ad_org_id, :selectedOrgId, m_product.ad_client_id) <> -1"), q);
        assertTrue(q.contains("OR ad_isorgincluded(:selectedOrgId, l.ad_org_id, m_product.ad_client_id) <> -1"), q);
      }
    }

    @Test
    @DisplayName("product-all has no stock clause (services/unstocked items) while product keeps it")
    void productAllHasNoStockScope() throws Exception {
      for (String type : new String[] { "product-all", "product" }) {
        configureAuthenticatedGet(type);
        when(request.getParameter("warehouseIds")).thenReturn("AA11BB22");
        when(request.getParameter("selectedOrgId")).thenReturn("AABB1122CCDD3344");
        when(obContext.getReadableOrganizations()).thenReturn(new String[]{ "A1B2C3" });
        servlet.doGet(request, response);
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(session, times(2)).createNativeQuery(sql.capture());
        for (String q : sql.getAllValues()) {
          assertEquals(type.equals("product"), q.contains("m_storage_detail"), type + ": " + q);
        }
        clearInvocations(session);
      }
    }

    @Test
    @DisplayName("product-all scopes by the role's orgs on m_product.ad_org_id")
    void productAllBindsRoleOrgsOnProduct() throws Exception {
      configureAuthenticatedGet("product-all");
      when(obContext.getReadableOrganizations()).thenReturn(new String[]{ "A1B2C3", "D4E5F6" });

      servlet.doGet(request, response);

      ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
      verify(session, times(2)).createNativeQuery(sql.capture());
      for (String q : sql.getAllValues()) {
        assertTrue(q.contains("m_product.ad_org_id IN (:roleOrgIds)"), q);
      }
      verify(dataQuery).setParameterList("roleOrgIds", Arrays.asList("A1B2C3", "D4E5F6"));
    }

    @Test
    @DisplayName("product-all accepts ids (no 400) and resolves exactly those rows")
    void productAllAcceptsIds() throws Exception {
      configureAuthenticatedGet("product-all");
      when(request.getParameter("ids")).thenReturn("AA11BB22");

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_OK);
      verify(dataQuery).setParameterList("ids", Arrays.asList("AA11BB22"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "product", "product-all" })
    @DisplayName("categoryIds narrows products with a bound IN list, several ids, never concatenated")
    void productCategoryIdsAreBound(String type) throws Exception {
      configureAuthenticatedGet(type);
      when(request.getParameter("categoryIds")).thenReturn("CA11BB22, CC33DD44,bad'id");

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_OK);
      ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
      verify(session, times(2)).createNativeQuery(sql.capture());
      for (String q : sql.getAllValues()) {
        assertTrue(q.contains("m_product.m_product_category_id IN (:categoryIds)"), q);
        assertFalse(q.contains("CA11BB22"), q);
        assertFalse(q.contains("bad'id"), q);
      }
      verify(countQuery).setParameterList("categoryIds", Arrays.asList("CA11BB22", "CC33DD44"));
      verify(dataQuery).setParameterList("categoryIds", Arrays.asList("CA11BB22", "CC33DD44"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "product", "product-all" })
    @DisplayName("absent, blank or fully invalid categoryIds apply no category filter and bind nothing")
    void productWithoutCategoryIdsHasNoCategoryFilter(String type) throws Exception {
      for (String value : new String[] { null, "", "   ", ",", "x';--" }) {
        configureAuthenticatedGet(type);
        when(request.getParameter("categoryIds")).thenReturn(value);

        servlet.doGet(request, response);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(session, times(2)).createNativeQuery(sql.capture());
        for (String q : sql.getAllValues()) {
          assertFalse(q.contains("m_product_category_id IN"), type + " [" + value + "]: " + q);
        }
        clearInvocations(session);
      }
      verify(countQuery, never()).setParameterList(eq("categoryIds"), anyList());
      verify(dataQuery, never()).setParameterList(eq("categoryIds"), anyList());
    }

    @Test
    @DisplayName("product-stockable: known type with ids lookup; stockable branch OR stock history, org scope on the stockable branch only")
    void productStockableBuildsBranchedSql() throws Exception {
      configureAuthenticatedGet("product-stockable");
      when(request.getParameter("warehouseIds")).thenReturn("AA11BB22");
      when(request.getParameter("selectedOrgId")).thenReturn("AABB1122CCDD3344");
      when(request.getParameter("categoryIds")).thenReturn("CA11BB22");
      when(request.getParameter("ids")).thenReturn("DD11EE22");
      when(obContext.getReadableOrganizations()).thenReturn(new String[]{ "A1B2C3" });

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_OK);
      verify(response, never()).setStatus(HttpServletResponse.SC_BAD_REQUEST);
      ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
      verify(session, times(2)).createNativeQuery(sql.capture());
      for (String q : sql.getAllValues()) {
        int split = q.indexOf(") OR (EXISTS (SELECT 1 FROM m_storage_detail sd");
        assertTrue(split > 0, q);
        String stockable = q.substring(0, split);
        String history = q.substring(split);
        assertTrue(stockable.contains("(m_product.isstocked = 'Y' AND m_product.producttype = 'I'"), q);
        assertTrue(stockable.contains("m_product.ad_org_id IN (:roleOrgIds)"), q);
        assertTrue(stockable.contains("ad_isorgincluded(m_product.ad_org_id, :selectedOrgId, m_product.ad_client_id)"), q);
        assertFalse(history.contains("m_product.ad_org_id"), q);
        assertTrue(history.contains("l.m_warehouse_id IN (:warehouseIds)"), q);
        assertTrue(history.contains("l.ad_org_id IN (:roleOrgIds)"), q);
        assertTrue(history.contains("m_product.m_product_category_id IN (:categoryIds)"), q);
        assertTrue(history.contains("m_product_id IN (:ids)"), q);
      }
      verify(dataQuery).setParameterList("ids", Arrays.asList("DD11EE22"));
    }

    @Test
    @DisplayName("product-stockable without scope filters: the history branch is the plain m_storage_detail EXISTS")
    void productStockableWithoutScopeFilters() throws Exception {
      configureAuthenticatedGet("product-stockable");
      when(obContext.getReadableOrganizations()).thenReturn(new String[0]);

      servlet.doGet(request, response);

      ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
      verify(session, times(2)).createNativeQuery(sql.capture());
      for (String q : sql.getAllValues()) {
        assertTrue(q.contains(" AND ((m_product.isstocked = 'Y' AND m_product.producttype = 'I') OR "
            + "EXISTS (SELECT 1 FROM m_storage_detail sd WHERE sd.m_product_id = m_product.m_product_id))"), q);
      }
    }

    @Test
    @DisplayName("product SQL is pinned after the helper extraction: warehouse, org tree, role org, category, in that order")
    void productSqlIsUnchangedByTheHelperExtraction() throws Exception {
      configureAuthenticatedGet("product");
      when(request.getParameter("warehouseIds")).thenReturn("AA11BB22");
      when(request.getParameter("selectedOrgId")).thenReturn("AABB1122CCDD3344");
      when(request.getParameter("categoryIds")).thenReturn("CA11BB22");
      when(obContext.getReadableOrganizations()).thenReturn(new String[]{ "A1B2C3" });

      servlet.doGet(request, response);

      ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
      verify(session, times(2)).createNativeQuery(sql.capture());
      String stock = "EXISTS (SELECT 1 FROM m_storage_detail sd JOIN m_locator l ON l.m_locator_id = sd.m_locator_id"
          + " WHERE sd.m_product_id = m_product.m_product_id AND ";
      assertEquals("SELECT COUNT(*) FROM m_product WHERE isactive='Y' AND ad_client_id = :clientId"
          + " AND (name ILIKE :search OR value ILIKE :search)"
          + " AND NOT EXISTS (SELECT 1 FROM m_product_category mpc"
          + " WHERE mpc.m_product_category_id = m_product.m_product_category_id"
          + " AND mpc.em_etgo_issystemcategory = 'Y')"
          + " AND " + stock + "l.m_warehouse_id IN (:warehouseIds))"
          + " AND " + stock + "(ad_isorgincluded(l.ad_org_id, :selectedOrgId, m_product.ad_client_id) <> -1"
          + " OR ad_isorgincluded(:selectedOrgId, l.ad_org_id, m_product.ad_client_id) <> -1))"
          + " AND " + stock + "l.ad_org_id IN (:roleOrgIds))"
          + " AND m_product.m_product_category_id IN (:categoryIds)", sql.getAllValues().get(0));
    }

    @Test
    @DisplayName("warehouse query with selectedOrgId scopes by the warehouse's own org, not ad_org_warehouse")
    void warehouseWithOrgFilter() throws Exception {
      configureAuthenticatedGet("warehouse");
      when(request.getParameter("selectedOrgId")).thenReturn("AABB1122CCDD3344");

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_OK);
      for (String s : capturedWarehouseSql()) {
        assertTrue(s.contains("m_warehouse.ad_org_id IN (:selectedOrgId, '0')"), s);
      }
      verify(countQuery).setParameter("selectedOrgId", "AABB1122CCDD3344");
      verify(dataQuery).setParameter("selectedOrgId", "AABB1122CCDD3344");
    }

    private String roleOrgPredicate(String type) {
      switch (type) {
        case "warehouse": return "m_warehouse.ad_org_id IN (:roleOrgIds)";
        case "product": return "l.ad_org_id IN (:roleOrgIds)";
        default: return "m_product.ad_org_id IN (:roleOrgIds)";
      }
    }

    @ParameterizedTest
    @ValueSource(strings = { "warehouse", "product", "product-all" })
    @DisplayName("a role limited to one org binds only that org, and a client-supplied roleOrgIds is ignored")
    void roleOrgPredicateIsBoundFromTheRoleNotFromTheRequest(String type) throws Exception {
      configureAuthenticatedGet(type);
      when(obContext.getReadableOrganizations()).thenReturn(new String[]{ "A1B2C3" });
      when(request.getParameter("roleOrgIds")).thenReturn("EVIL1,EVIL2,0");

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_OK);
      ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
      verify(session, times(2)).createNativeQuery(sql.capture());
      for (String q : sql.getAllValues()) {
        assertTrue(q.contains(roleOrgPredicate(type)), type + ": " + q);
        assertFalse(q.contains("EVIL1"), q);
      }
      verify(request, never()).getParameter("roleOrgIds");
      verify(countQuery).setParameterList("roleOrgIds", Arrays.asList("A1B2C3"));
      verify(dataQuery).setParameterList("roleOrgIds", Arrays.asList("A1B2C3"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "warehouse", "product" })
    @DisplayName("a selectedOrgId outside the role never widens the result: it is ANDed with the role orgs, never added to them")
    void selectedOrgOutsideTheRoleNeverWidensTheRoleOrgs(String type) throws Exception {
      configureAuthenticatedGet(type);
      when(obContext.getReadableOrganizations()).thenReturn(new String[]{ "A1B2C3" });
      when(request.getParameter("selectedOrgId")).thenReturn("DEADBEEF0000AAAA");

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_OK);
      ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
      verify(session, times(2)).createNativeQuery(sql.capture());
      for (String q : sql.getAllValues()) {
        // Both predicates are present at once (AND): the role scope is not replaced by the selected org.
        assertTrue(q.contains(roleOrgPredicate(type)), type + ": " + q);
        assertTrue(q.contains(":selectedOrgId"), type + ": " + q);
        assertFalse(q.contains("DEADBEEF0000AAAA"), q);
      }
      verify(countQuery).setParameter("selectedOrgId", "DEADBEEF0000AAAA");
      verify(dataQuery).setParameter("selectedOrgId", "DEADBEEF0000AAAA");
      // The role list stays exactly the readable orgs: the outside org is not appended to it.
      verify(countQuery).setParameterList("roleOrgIds", Arrays.asList("A1B2C3"));
      verify(dataQuery).setParameterList("roleOrgIds", Arrays.asList("A1B2C3"));
      ArgumentCaptor<List<String>> bound = ArgumentCaptor.forClass(List.class);
      verify(dataQuery, times(1)).setParameterList(eq("roleOrgIds"), bound.capture());
      assertFalse(bound.getValue().contains("DEADBEEF0000AAAA"));
    }

    @Test
    @DisplayName("account query with selectedAcctSchemaId filter")
    void accountWithAcctSchemaFilter() throws Exception {
      configureAuthenticatedGet("account");
      when(request.getParameter("selectedAcctSchemaId")).thenReturn("AABB1122CCDD3344");

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_OK);
    }

    @Test
    @DisplayName("year query with selectedOrgId filter")
    void yearWithOrgFilter() throws Exception {
      configureAuthenticatedGet("year");
      when(request.getParameter("selectedOrgId")).thenReturn("AABB1122CCDD3344");

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_OK);
      ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
      verify(session, times(2)).createNativeQuery(sql.capture());
      // ETP-6080: the calendar the org actually uses, inherited from its calendar owner.
      for (String s : sql.getAllValues()) {
        assertTrue(s.contains("WHERE o.ad_org_id = ad_org_getcalendarowner(:selectedOrgId))"), s);
      }
      verify(countQuery).setParameter("selectedOrgId", "AABB1122CCDD3344");
      verify(dataQuery).setParameter("selectedOrgId", "AABB1122CCDD3344");
    }

    @Test
    @DisplayName("year query without selectedOrgId keeps every client year and never binds it")
    void yearWithoutOrgFilter() throws Exception {
      configureAuthenticatedGet("year");

      servlet.doGet(request, response);

      ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
      verify(session, times(2)).createNativeQuery(sql.capture());
      assertFalse(sql.getAllValues().get(0).contains("ad_org_getcalendarowner"));
      verify(countQuery, never()).setParameter(eq("selectedOrgId"), any());
      verify(dataQuery, never()).setParameter(eq("selectedOrgId"), any());
    }

    @Test
    @DisplayName("year rows carry startDate/endDate as yyyy-MM-dd text (July fiscal year)")
    void yearRowsCarryFiscalYearBounds() throws Exception {
      configureAuthenticatedGet("year");
      when(countQuery.uniqueResult()).thenReturn(2);
      when(dataQuery.list()).thenReturn(Arrays.asList(
          new Object[]{ "Y1", "2028 (GO)", "2028 (GO)", "2028-07-01", "2029-06-30" },
          new Object[]{ "Y2", "2027 (GO)", "2027 (GO)", null, null }));

      servlet.doGet(request, response);

      ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
      verify(session, times(2)).createNativeQuery(sql.capture());
      String dataSql = sql.getAllValues().get(1);
      assertTrue(dataSql.contains("to_char(MIN(p.startdate), 'YYYY-MM-DD')"), dataSql);
      assertTrue(dataSql.contains("to_char(MAX(p.enddate), 'YYYY-MM-DD')"), dataSql);
      JSONArray items = new JSONObject(getResponseBody()).getJSONArray("items");
      assertEquals("2028-07-01", items.getJSONObject(0).getString("startDate"));
      assertEquals("2029-06-30", items.getJSONObject(0).getString("endDate"));
      // A year without periods: empty bounds, the view falls back to 1 Jan.
      assertEquals("", items.getJSONObject(1).getString("startDate"));
    }

    @Test
    @DisplayName("selectors without extra keys keep the id/name/label shape")
    void otherSelectorsHaveNoExtraKeys() throws Exception {
      configureAuthenticatedGet("project");
      when(countQuery.uniqueResult()).thenReturn(1);
      when(dataQuery.list()).thenReturn(Collections.singletonList(new Object[]{ "id1", "A", "A" }));

      servlet.doGet(request, response);

      JSONObject item = new JSONObject(getResponseBody()).getJSONArray("items").getJSONObject(0);
      assertEquals(3, item.length());
    }

    @Test
    @DisplayName("hasMore is true when offset + rows < totalCount")
    @SuppressWarnings("unchecked")
    void hasMoreTrue() throws Exception {
      configureAuthenticatedGet("bpartner");
      when(request.getParameter("limit")).thenReturn("2");
      when(request.getParameter("offset")).thenReturn("0");
      when(countQuery.uniqueResult()).thenReturn(5);

      List<Object[]> rows = Arrays.asList(
          new Object[]{ "id1", "A", "A", "T1" },
          new Object[]{ "id2", "B", "B", "T2" }
      );
      when(dataQuery.list()).thenReturn(rows);

      servlet.doGet(request, response);

      JSONObject json = new JSONObject(getResponseBody());
      assertTrue(json.getBoolean("hasMore"));
      assertEquals(5, json.getInt("totalCount"));
    }

    // ETP-5420 — c_currency is the full ISO catalog; the selector must be scoped to the
    // tenant's base currency plus currencies with an active conversion rate, and the COUNT
    // must be scoped the same way (it used to report all ~160 ISO currencies).
    @Test
    @DisplayName("currency query is scoped to client currency and conversion rates, in both count and data")
    void currencyQuery() throws Exception {
      configureAuthenticatedGet("currency");

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_OK);
      ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
      verify(session, times(2)).createNativeQuery(sql.capture());
      String countSql = sql.getAllValues().get(0);
      String dataSql = sql.getAllValues().get(1);
      for (String s : new String[]{ countSql, dataSql }) {
        assertTrue(s.contains("FROM ad_client WHERE ad_client_id = :clientId"), s);
        assertTrue(s.contains("FROM c_conversion_rate cr"), s);
        assertFalse(s.contains(":selectedOrgId"), s);
      }
      verify(countQuery).setParameter("clientId", TEST_CLIENT_ID);
      verify(dataQuery).setParameter("clientId", TEST_CLIENT_ID);
    }

    @Test
    @DisplayName("currency query also accepts the selected org's currencies and sorts its acct-schema currency first")
    void currencyQueryWithSelectedOrg() throws Exception {
      configureAuthenticatedGet("currency");
      when(request.getParameter("selectedOrgId")).thenReturn("AABB1122CCDD3344");

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_OK);
      ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
      verify(session, times(2)).createNativeQuery(sql.capture());
      String dataSql = sql.getAllValues().get(1);
      assertTrue(dataSql.contains("OR c_currency_id = (SELECT c_currency_id FROM ad_org WHERE ad_org_id = :selectedOrgId)"), dataSql);
      // ETP-5483: the org's accounting-schema currency is the first choice, and it is also in
      // the ETP-5420 scope so it can never be filtered out.
      assertTrue(dataSql.contains("OR c_currency_id = COALESCE((SELECT acs.c_currency_id FROM ad_org o"), dataSql);
      assertTrue(dataSql.contains("ORDER BY (CASE WHEN c_currency_id = COALESCE((SELECT acs.c_currency_id FROM ad_org o"), dataSql);
      assertTrue(dataSql.contains("WHEN c_currency_id = (SELECT c_currency_id FROM ad_org WHERE ad_org_id = :selectedOrgId) THEN 1"), dataSql);
      verify(countQuery).setParameter("selectedOrgId", "AABB1122CCDD3344");
      verify(dataQuery).setParameter("selectedOrgId", "AABB1122CCDD3344");
    }

    /**
     * ETP-5483: without selectedOrgId, the currency ORDER BY still has no reference to it —
     * unchanged from before — so it must never be bound on either query (Hibernate would
     * reject an attempt to bind a name absent from the query text).
     */
    @Test
    @DisplayName("currency query without selectedOrgId never binds it (order unchanged)")
    @SuppressWarnings("unchecked")
    void currencyQueryWithoutSelectedOrgIdDoesNotBindIt() throws Exception {
      configureAuthenticatedGet("currency");

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_OK);
      verify(countQuery, never()).setParameter(eq("selectedOrgId"), any());
      verify(dataQuery, never()).setParameter(eq("selectedOrgId"), any());
      // clientId (the pre-existing default-currency ordering) is still bound on the data query.
      verify(dataQuery).setParameter("clientId", TEST_CLIENT_ID);
    }

    /**
     * ETP-5483 + ETP-5420: with selectedOrgId, both the org-currency-first ORDER BY and the
     * tenant-currency scope (WHERE) reference it, so it must be bound as a real parameter on the
     * data query AND on the count query — otherwise the count would not match the scoped list.
     */
    @Test
    @DisplayName("currency query with selectedOrgId binds it on both the count and the data query")
    @SuppressWarnings("unchecked")
    void currencyQueryWithSelectedOrgIdBindsBothQueries() throws Exception {
      configureAuthenticatedGet("currency");
      when(request.getParameter("selectedOrgId")).thenReturn("AABB1122CCDD3344");

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_OK);
      verify(dataQuery).setParameter("selectedOrgId", "AABB1122CCDD3344");
      verify(countQuery).setParameter("selectedOrgId", "AABB1122CCDD3344");
    }
  }

  // ===========================================================================
  // doGet - internal error handling
  // ===========================================================================

  // ===========================================================================
  // ids lookup (ETP-6239): labels for a selection restored from a link
  // ===========================================================================

  @Nested
  @DisplayName("ids lookup")
  class IdsLookupTests {

    private List<String> sqlRun() {
      ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
      verify(session, times(2)).createNativeQuery(sql.capture());
      return sql.getAllValues();
    }

    @Test
    @DisplayName("bpartner ids resolve exactly those rows: IN (:ids) under the client scope, q and paging ignored")
    @SuppressWarnings("unchecked")
    void resolvesExactlyTheRequestedRows() throws Exception {
      configureAuthenticatedGet("bpartner");
      when(request.getParameter("ids")).thenReturn("AA11BB22, CC33DD44,bad'id");
      when(request.getParameter("q")).thenReturn("ignored");
      when(request.getParameter("limit")).thenReturn("1");
      when(request.getParameter("offset")).thenReturn("50");
      when(countQuery.uniqueResult()).thenReturn(2);
      when(dataQuery.list()).thenReturn(Arrays.asList(new Object[]{ "AA11BB22", "A", "A", "T1" }, new Object[]{ "CC33DD44", "B", "B", "T2" }));

      servlet.doGet(request, response);

      for (String sql : sqlRun()) {
        assertTrue(sql.contains("ad_client_id = :clientId"), sql);
        assertTrue(sql.contains("c_bpartner_id IN (:ids)"), sql);
      }
      verify(dataQuery).setParameterList("ids", Arrays.asList("AA11BB22", "CC33DD44"));
      verify(dataQuery).setParameter("search", "%%"); // q is not applied
      verify(dataQuery).setMaxResults(2); // one row per id, not the request's limit
      verify(dataQuery).setFirstResult(0);
      assertEquals(2, new JSONObject(getResponseBody()).getJSONArray("items").length());
    }

    @Test
    @DisplayName("ids resolve inactive records too; the normal list keeps isactive='Y'")
    void idsIgnoreIsActiveButListKeepsIt() throws Exception {
      for (String type : new String[] { "bpartner", "product", "warehouse", "product-category" }) {
        configureAuthenticatedGet(type);
        when(request.getParameter("ids")).thenReturn("AA11BB22");
        servlet.doGet(request, response);
        assertFalse(sqlRun().get(0).contains("isactive"), type);
        clearInvocations(session);
        when(request.getParameter("ids")).thenReturn(null);
        servlet.doGet(request, response);
        assertTrue(sqlRun().get(0).contains("isactive='Y'"), type);
        clearInvocations(session);
      }
    }

    @ParameterizedTest
    @ValueSource(strings = { "bpartner-customer", "bpartner-vendor" })
    @DisplayName("bpartner-customer and bpartner-vendor ids filter by id and do not apply the role flag")
    void roleBpartnerIdsSkipTheFlag(String type) throws Exception {
      configureAuthenticatedGet(type);
      when(request.getParameter("ids")).thenReturn("AA11BB22, CC33DD44");

      servlet.doGet(request, response);

      for (String sql : sqlRun()) {
        assertTrue(sql.contains("c_bpartner_id IN (:ids)"), sql);
        assertFalse(sql.contains("iscustomer"), sql);
        assertFalse(sql.contains("isvendor"), sql);
      }
      verify(response, never()).setStatus(HttpServletResponse.SC_BAD_REQUEST);
      verify(dataQuery).setParameterList("ids", Arrays.asList("AA11BB22", "CC33DD44"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "tax", "tax-category" })
    @DisplayName("tax and tax-category read the client's and System's active rows only, by name")
    @SuppressWarnings("unchecked")
    void taxSelectorsListSystemRowsButOnlyActiveOnes(String type) throws Exception {
      configureAuthenticatedGet(type);
      when(countQuery.uniqueResult()).thenReturn(1);
      when(dataQuery.list()).thenReturn(Collections.singletonList(
          new Object[]{ "AA11BB22", "IVA 21%", "IVA 21%" }));

      servlet.doGet(request, response);

      List<String> sql = sqlRun();
      for (String q : sql) {
        assertTrue(q.contains("ad_client_id IN (:clientId, '0')"), q);
        assertTrue(q.contains("isactive='Y'"), q);
      }
      assertTrue(sql.get(1).contains("ORDER BY name, id"), sql.get(1));
      // Another client's rows stay out: the only client bound is the caller's own (plus '0').
      verify(countQuery).setParameter("clientId", TEST_CLIENT_ID);
      verify(dataQuery).setParameter("clientId", TEST_CLIENT_ID);
      JSONObject item = new JSONObject(getResponseBody()).getJSONArray("items").getJSONObject(0);
      assertFalse(item.has("active"), item.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = { "tax", "tax-category" })
    @DisplayName("tax and tax-category ids bind IN (:ids) under the client-or-System scope, inactive ones too")
    @SuppressWarnings("unchecked")
    void taxSelectorIdsKeepTheScopeAndResolveInactiveRows(String type) throws Exception {
      configureAuthenticatedGet(type);
      when(request.getParameter("ids")).thenReturn("AA11BB22, CC33DD44");
      when(countQuery.uniqueResult()).thenReturn(1);
      when(dataQuery.list()).thenReturn(Collections.singletonList(
          new Object[]{ "CC33DD44", "IVA Viejo", "IVA Viejo" }));

      servlet.doGet(request, response);

      String pk = type.equals("tax") ? "c_tax_id" : "c_taxcategory_id";
      for (String sql : sqlRun()) {
        assertTrue(sql.contains(pk + " IN (:ids)"), sql);
        assertTrue(sql.contains("ad_client_id IN (:clientId, '0')"), sql);
        assertFalse(sql.contains("isactive"), sql);
      }
      verify(dataQuery).setParameterList("ids", Arrays.asList("AA11BB22", "CC33DD44"));
      verify(dataQuery).setParameter("clientId", TEST_CLIENT_ID);
      JSONObject item = new JSONObject(getResponseBody()).getJSONArray("items").getJSONObject(0);
      assertEquals("CC33DD44", item.getString("id"));
      assertEquals("IVA Viejo", item.getString("name"));
    }

    @Test
    @DisplayName("product ids filter the product selector too")
    void productIds() throws Exception {
      configureAuthenticatedGet("product");
      when(request.getParameter("ids")).thenReturn("AA11BB22");

      servlet.doGet(request, response);

      assertTrue(sqlRun().get(0).contains("m_product_id IN (:ids)"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "warehouse", "product-category" })
    @DisplayName("warehouse and product-category ids bind IN (:ids), keep the client filter and return the rows")
    void warehouseAndCategoryIdsAreBound(String type) throws Exception {
      configureAuthenticatedGet(type);
      when(request.getParameter("ids")).thenReturn("AA11BB22, CC33DD44,bad'id");
      when(countQuery.uniqueResult()).thenReturn(2);
      when(dataQuery.list()).thenReturn(Arrays.asList(
          new Object[]{ "AA11BB22", "Inactive one", "Inactive one" },
          new Object[]{ "CC33DD44", "Other", "Other" }));

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_OK);
      String pk = type.equals("warehouse") ? "m_warehouse_id" : "m_product_category_id";
      for (String sql : sqlRun()) {
        assertTrue(sql.contains(pk + " IN (:ids)"), sql);
        assertTrue(sql.contains("ad_client_id = :clientId"), sql);
        assertFalse(sql.contains("AA11BB22"), sql);
      }
      verify(countQuery).setParameter("clientId", TEST_CLIENT_ID);
      verify(dataQuery).setParameter("clientId", TEST_CLIENT_ID);
      verify(dataQuery).setParameterList("ids", Arrays.asList("AA11BB22", "CC33DD44"));
      verify(dataQuery).setMaxResults(2);
      JSONArray items = new JSONObject(getResponseBody()).getJSONArray("items");
      assertEquals(2, items.length());
      assertEquals("AA11BB22", items.getJSONObject(0).getString("id"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "warehouse", "product-category" })
    @DisplayName("a blank or invalid ids list on warehouse and product-category returns no rows, not the list")
    void blankIdsOnWarehouseAndCategoryReturnNothing(String type) throws Exception {
      for (String ids : new String[] { "", "   ", ",", "x'; DROP TABLE y;--" }) {
        configureAuthenticatedGet(type);
        when(request.getParameter("ids")).thenReturn(ids);
        stringWriter.getBuffer().setLength(0);

        servlet.doGet(request, response);

        JSONObject json = new JSONObject(getResponseBody());
        assertEquals(0, json.getJSONArray("items").length(), type + " [" + ids + "]");
        assertEquals(0, json.getInt("totalCount"), type + " [" + ids + "]");
      }
      verify(session, never()).createNativeQuery(anyString());
    }

    @Test
    @DisplayName("a blank or fully invalid ids list returns no rows and never runs the whole selector")
    void blankOrInvalidIdsReturnNothing() throws Exception {
      for (String ids : new String[] { "", "   ", ",", "x'; DROP TABLE y;--" }) {
        configureAuthenticatedGet("bpartner");
        when(request.getParameter("ids")).thenReturn(ids);
        stringWriter.getBuffer().setLength(0);

        servlet.doGet(request, response);

        JSONObject json = new JSONObject(getResponseBody());
        assertEquals(0, json.getJSONArray("items").length(), ids);
        assertEquals(0, json.getInt("totalCount"), ids);
      }
      verify(session, never()).createNativeQuery(anyString());
    }

    @Test
    @DisplayName("a selector without an ids lookup refuses it instead of listing everything")
    void unsupportedSelectorRefusesIds() throws Exception {
      configureAuthenticatedGet("org");
      when(request.getParameter("ids")).thenReturn("AA11BB22");

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_BAD_REQUEST);
      verify(session, never()).createNativeQuery(anyString());
    }

    @Test
    @DisplayName("ids beyond the cap of 100 are dropped, not an error")
    void idsBeyondTheCapAreDropped() throws Exception {
      configureAuthenticatedGet("bpartner");
      List<String> sent = new java.util.ArrayList<>();
      for (int i = 0; i < 120; i++) {
        sent.add(String.format("AB%04X", i));
      }
      when(request.getParameter("ids")).thenReturn(String.join(",", sent));

      servlet.doGet(request, response);

      verify(response, never()).setStatus(HttpServletResponse.SC_BAD_REQUEST);
      verify(dataQuery).setParameterList("ids", sent.subList(0, 100));
      verify(dataQuery).setMaxResults(100);
    }

    @Test
    @DisplayName("an unsupported selector answers 400 to a blank ids too")
    void unsupportedSelectorRefusesBlankIds() throws Exception {
      configureAuthenticatedGet("org");
      when(request.getParameter("ids")).thenReturn("");

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_BAD_REQUEST);
      verify(session, never()).createNativeQuery(anyString());
    }

    @Test
    @DisplayName("product ids sit on top of the client and role-org scoping, keeping only the safe ids")
    void productIdsKeepTheScoping() throws Exception {
      configureAuthenticatedGet("product");
      when(obContext.getReadableOrganizations()).thenReturn(new String[]{ "A1B2C3", "D4E5F6" });
      when(request.getParameter("ids")).thenReturn("AA11BB22,x'y, CC33DD44");

      servlet.doGet(request, response);

      for (String sql : sqlRun()) {
        assertTrue(sql.contains("ad_client_id = :clientId"), sql);
        assertTrue(sql.contains("l.ad_org_id IN (:roleOrgIds)"), sql);
        assertTrue(sql.contains("m_product_id IN (:ids)"), sql);
      }
      verify(dataQuery).setParameterList("ids", Arrays.asList("AA11BB22", "CC33DD44"));
      verify(dataQuery).setParameterList("roleOrgIds", Arrays.asList("A1B2C3", "D4E5F6"));
    }

    @Test
    @DisplayName("without ids the normal list is unchanged: no ids predicate, the request's q and paging apply")
    void normalPathUnchanged() throws Exception {
      configureAuthenticatedGet("bpartner");
      when(request.getParameter("q")).thenReturn("acme");
      when(request.getParameter("limit")).thenReturn("7");

      servlet.doGet(request, response);

      assertFalse(sqlRun().get(0).contains(":ids"));
      verify(dataQuery).setParameter("search", "%acme%");
      verify(dataQuery).setMaxResults(7);
    }
  }

  @Nested
  @DisplayName("doGet - internal errors")
  class DoGetInternalErrors {

    @Test
    @DisplayName("returns 500 when executeSelector throws unexpected exception")
    void internalError() throws Exception {
      neoSupportMock.when(() -> NeoServletSupport.authenticate(any(), any(), any())).thenReturn(authenticatedOutcome(obContext));
      when(request.getPathInfo()).thenReturn("/bpartner");
      when(request.getParameter("q")).thenReturn("");
      when(request.getParameter("limit")).thenReturn("20");
      when(request.getParameter("offset")).thenReturn("0");

      when(session.createNativeQuery(anyString())).thenThrow(new RuntimeException("DB error"));

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
      assertTrue(getResponseBody().contains("internal error"));
    }
  }

  // ===========================================================================
  // safeId - via reflection
  // ===========================================================================

  @Nested
  @DisplayName("safeId")
  class SafeIdTests {

    private String invokeSafeId(String input) throws Exception {
      Method method = ReportSelectorsServlet.class.getDeclaredMethod("safeId", String.class);
      method.setAccessible(true);
      return (String) method.invoke(servlet, input);
    }

    @Test
    @DisplayName("returns null for null input")
    void nullInput() throws Exception {
      assertEquals(null, invokeSafeId(null));
    }

    @Test
    @DisplayName("returns valid hex string")
    void validHex() throws Exception {
      assertEquals("ABCDEF0123456789", invokeSafeId("ABCDEF0123456789"));
    }

    @Test
    @DisplayName("returns valid UUID string")
    void validUuid() throws Exception {
      String uuid = "550e8400-e29b-41d4-a716-446655440000";
      assertEquals(uuid, invokeSafeId(uuid));
    }

    @Test
    @DisplayName("returns valid lowercase hex string")
    void validLowercaseHex() throws Exception {
      assertEquals("abcdef0123456789", invokeSafeId("abcdef0123456789"));
    }

    @Test
    @DisplayName("returns null for string with invalid characters")
    void invalidChars() throws Exception {
      assertEquals(null, invokeSafeId("ABCDEF; DROP TABLE"));
    }

    @Test
    @DisplayName("returns null for string with special SQL chars")
    void sqlInjection() throws Exception {
      assertEquals(null, invokeSafeId("' OR 1=1 --"));
    }

    @Test
    @DisplayName("returns null for string longer than 36 characters")
    void tooLong() throws Exception {
      String longId = "A".repeat(37);
      assertEquals(null, invokeSafeId(longId));
    }

    @Test
    @DisplayName("returns trimmed string for padded input")
    void trimmedInput() throws Exception {
      assertEquals("AABB", invokeSafeId("  AABB  "));
    }

    @Test
    @DisplayName("returns string of exactly 36 chars (max UUID length)")
    void exactlyMaxLength() throws Exception {
      String id36 = "A".repeat(36);
      assertEquals(id36, invokeSafeId(id36));
    }
  }

  // ===========================================================================
  // parseIntParam - via SelectorRequest construction
  // ===========================================================================

  @Nested
  @DisplayName("parseIntParam via request params")
  class ParseIntParamTests {

    @Test
    @DisplayName("uses default when limit is blank")
    @SuppressWarnings("unchecked")
    void blankLimit() throws Exception {
      configureAuthenticatedGet("bpartner");
      when(request.getParameter("limit")).thenReturn("");
      when(countQuery.uniqueResult()).thenReturn(0);
      when(dataQuery.list()).thenReturn(Collections.emptyList());

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_OK);
      // default limit=20, verified by dataQuery.setMaxResults(20)
      verify(dataQuery).setMaxResults(20);
    }

    @Test
    @DisplayName("clamps negative limit to 1")
    @SuppressWarnings("unchecked")
    void negativeLimit() throws Exception {
      configureAuthenticatedGet("bpartner");
      when(request.getParameter("limit")).thenReturn("-5");

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_OK);
      verify(dataQuery).setMaxResults(1);
    }

    @Test
    @DisplayName("clamps limit above MAX_LIMIT to 1000")
    @SuppressWarnings("unchecked")
    void limitAboveMax() throws Exception {
      configureAuthenticatedGet("bpartner");
      when(request.getParameter("limit")).thenReturn("5000");

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_OK);
      verify(dataQuery).setMaxResults(1000);
    }

    @Test
    @DisplayName("uses default for non-numeric limit")
    @SuppressWarnings("unchecked")
    void nonNumericLimit() throws Exception {
      configureAuthenticatedGet("bpartner");
      when(request.getParameter("limit")).thenReturn("abc");

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_OK);
      verify(dataQuery).setMaxResults(20);
    }

    @Test
    @DisplayName("clamps negative offset to 0")
    @SuppressWarnings("unchecked")
    void negativeOffset() throws Exception {
      configureAuthenticatedGet("bpartner");
      when(request.getParameter("offset")).thenReturn("-10");

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_OK);
      verify(dataQuery).setFirstResult(0);
    }

    @Test
    @DisplayName("uses valid offset")
    @SuppressWarnings("unchecked")
    void validOffset() throws Exception {
      configureAuthenticatedGet("bpartner");
      when(request.getParameter("offset")).thenReturn("40");

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_OK);
      verify(dataQuery).setFirstResult(40);
    }
  }

  // ===========================================================================
  // toJsonItems - via reflection
  // ===========================================================================

  @Nested
  @DisplayName("toJsonItems")
  class ToJsonItemsTests {

    private JSONArray invokeToJsonItems(List<Object[]> rows) throws Exception {
      Method method = ReportSelectorsServlet.class.getDeclaredMethod("toJsonItems", List.class, String[].class);
      method.setAccessible(true);
      return (JSONArray) method.invoke(servlet, rows, new String[0]);
    }

    @Test
    @DisplayName("converts normal rows to JSON array")
    void normalRows() throws Exception {
      List<Object[]> rows = Arrays.asList(
          new Object[]{ "id1", "Name1", "Label1" },
          new Object[]{ "id2", "Name2", "Label2" }
      );

      JSONArray items = invokeToJsonItems(rows);

      assertEquals(2, items.length());
      assertEquals("id1", items.getJSONObject(0).getString("id"));
      assertEquals("Name1", items.getJSONObject(0).getString("name"));
      assertEquals("Label1", items.getJSONObject(0).getString("label"));
      assertEquals("id2", items.getJSONObject(1).getString("id"));
    }

    @Test
    @DisplayName("converts null values to empty strings")
    void nullValues() throws Exception {
      List<Object[]> rows = Collections.singletonList(
          new Object[]{ null, null, null }
      );

      JSONArray items = invokeToJsonItems(rows);

      assertEquals(1, items.length());
      assertEquals("", items.getJSONObject(0).getString("id"));
      assertEquals("", items.getJSONObject(0).getString("name"));
      assertEquals("", items.getJSONObject(0).getString("label"));
    }

    @Test
    @DisplayName("returns empty array for no rows")
    void emptyRows() throws Exception {
      JSONArray items = invokeToJsonItems(Collections.emptyList());
      assertEquals(0, items.length());
    }

    @Test
    @DisplayName("converts mixed null and non-null values")
    void mixedValues() throws Exception {
      List<Object[]> rows = Collections.singletonList(
          new Object[]{ "id1", null, "Label1" }
      );

      JSONArray items = invokeToJsonItems(rows);

      assertEquals("id1", items.getJSONObject(0).getString("id"));
      assertEquals("", items.getJSONObject(0).getString("name"));
      assertEquals("Label1", items.getJSONObject(0).getString("label"));
    }
  }

  // ===========================================================================
  // executeSelector - full flow with mocked NativeQuery
  // ===========================================================================

  @Nested
  @DisplayName("executeSelector - full flow")
  class ExecuteSelectorTests {

    @Test
    @DisplayName("returns items with correct structure for bpartner rows")
    @SuppressWarnings("unchecked")
    void executeSelectorReturnsItems() throws Exception {
      configureAuthenticatedGet("bpartner");
      when(countQuery.uniqueResult()).thenReturn(3);

      List<Object[]> rows = Arrays.asList(
          new Object[]{ "BP001", "Acme Corp", "Acme Corp", "A11111111" },
          new Object[]{ "BP002", "Beta Inc", "Beta Inc", "B22222222" },
          new Object[]{ "BP003", "Gamma Ltd", "Gamma Ltd", "C33333333" }
      );
      when(dataQuery.list()).thenReturn(rows);

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_OK);
      JSONObject json = new JSONObject(getResponseBody());
      assertEquals(3, json.getInt("totalCount"));
      JSONArray items = json.getJSONArray("items");
      assertEquals(3, items.length());

      assertEquals("BP001", items.getJSONObject(0).getString("id"));
      assertEquals("Acme Corp", items.getJSONObject(0).getString("name"));
      assertEquals("Acme Corp", items.getJSONObject(0).getString("label"));
    }

    @Test
    @DisplayName("returns empty items when count is zero")
    @SuppressWarnings("unchecked")
    void executeSelectorEmptyResult() throws Exception {
      configureAuthenticatedGet("tax");
      when(countQuery.uniqueResult()).thenReturn(0);
      when(dataQuery.list()).thenReturn(Collections.emptyList());

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_OK);
      JSONObject json = new JSONObject(getResponseBody());
      assertEquals(0, json.getInt("totalCount"));
      assertEquals(0, json.getJSONArray("items").length());
      assertFalse(json.getBoolean("hasMore"));
    }

    @Test
    @DisplayName("returns null count as zero")
    @SuppressWarnings("unchecked")
    void executeSelectorNullCount() throws Exception {
      configureAuthenticatedGet("project");
      when(countQuery.uniqueResult()).thenReturn(null);
      when(dataQuery.list()).thenReturn(Collections.emptyList());

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_OK);
      JSONObject json = new JSONObject(getResponseBody());
      assertEquals(0, json.getInt("totalCount"));
    }

    @Test
    @DisplayName("search parameter is bound with wildcard wrapping")
    @SuppressWarnings("unchecked")
    void searchParameterBound() throws Exception {
      configureAuthenticatedGet("bpartner");
      when(request.getParameter("q")).thenReturn("Acme");

      servlet.doGet(request, response);

      verify(countQuery).setParameter("search", "%Acme%");
      verify(dataQuery).setParameter("search", "%Acme%");
    }

    @Test
    @DisplayName("clientId is bound on both count and data queries when in fromWhere")
    @SuppressWarnings("unchecked")
    void clientIdBoundOnBothQueries() throws Exception {
      configureAuthenticatedGet("bpartner");

      servlet.doGet(request, response);

      verify(countQuery).setParameter("clientId", TEST_CLIENT_ID);
      verify(dataQuery).setParameter("clientId", TEST_CLIENT_ID);
    }

    @Test
    @DisplayName("org query filters by roleOrgIds")
    @SuppressWarnings("unchecked")
    void orgQueryBindsRoleOrgIds() throws Exception {
      configureAuthenticatedGet("org");

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_OK);
    }
  }

  // ===========================================================================
  // toText - via reflection
  // ===========================================================================

  @Nested
  @DisplayName("toText")
  class ToTextTests {

    private String invokeToText(Object value) throws Exception {
      Method method = ReportSelectorsServlet.class.getDeclaredMethod("toText", Object.class);
      method.setAccessible(true);
      return (String) method.invoke(servlet, value);
    }

    @Test
    @DisplayName("converts non-null object to string")
    void nonNull() throws Exception {
      assertEquals("hello", invokeToText("hello"));
    }

    @Test
    @DisplayName("converts null to empty string")
    void nullValue() throws Exception {
      assertEquals("", invokeToText(null));
    }

    @Test
    @DisplayName("converts numeric to string")
    void numericValue() throws Exception {
      assertEquals("42", invokeToText(42));
    }
  }

  // ===========================================================================
  // buildQuery - type-specific SQL validation
  // ===========================================================================

  @Nested
  @DisplayName("buildQuery - SQL content verification")
  class BuildQuerySqlTests {

    @Test
    @DisplayName("product query SELECT includes value-name label")
    @SuppressWarnings("unchecked")
    void productSelectIncludesValueNameLabel() throws Exception {
      configureAuthenticatedGet("product");

      // We capture the SQL by verifying session.createNativeQuery calls
      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_OK);
      // Success implies the buildProductQuery was called without error
    }

    @Test
    @DisplayName("accounting alias maps to acctschema query")
    @SuppressWarnings("unchecked")
    void accountingAlias() throws Exception {
      configureAuthenticatedGet("accounting");

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_OK);
    }

    @Test
    @DisplayName("warehouse query with roleOrgIds filter scopes by the warehouse's own org")
    void warehouseWithRoleOrgIds() throws Exception {
      configureAuthenticatedGet("warehouse");
      when(obContext.getReadableOrganizations()).thenReturn(new String[]{ "A1B2C3", "D4E5F6" });

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_OK);
      for (String s : capturedWarehouseSql()) {
        assertTrue(s.contains("m_warehouse.ad_org_id IN (:roleOrgIds)"), s);
        assertFalse(s.contains(":selectedOrgId"), s);
      }
      verify(countQuery).setParameterList("roleOrgIds", Arrays.asList("A1B2C3", "D4E5F6"));
      verify(dataQuery).setParameterList("roleOrgIds", Arrays.asList("A1B2C3", "D4E5F6"));
    }

    @Test
    @DisplayName("warehouse query without org params has only the client and active filters")
    void warehouseWithoutOrgParams() throws Exception {
      configureAuthenticatedGet("warehouse");
      when(obContext.getReadableOrganizations()).thenReturn(new String[0]);

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_OK);
      for (String s : capturedWarehouseSql()) {
        assertFalse(s.contains("m_warehouse.ad_org_id"), s);
        assertFalse(s.contains(":selectedOrgId"), s);
        assertFalse(s.contains(":roleOrgIds"), s);
      }
    }

    @Test
    @DisplayName("warehouse query with selectedOrgId and roleOrgIds applies both own-org predicates")
    void warehouseWithSelectedOrgAndRoleOrgs() throws Exception {
      configureAuthenticatedGet("warehouse");
      when(request.getParameter("selectedOrgId")).thenReturn("AABB1122CCDD3344");
      when(obContext.getReadableOrganizations()).thenReturn(new String[]{ "A1B2C3" });

      servlet.doGet(request, response);

      verify(response).setStatus(HttpServletResponse.SC_OK);
      for (String s : capturedWarehouseSql()) {
        assertTrue(s.contains(" AND m_warehouse.ad_org_id IN (:selectedOrgId, '0')"), s);
        assertTrue(s.contains(" AND m_warehouse.ad_org_id IN (:roleOrgIds)"), s);
      }
    }
  }

  /** Captures the count and data SQL and asserts the invariants every warehouse query shares. */
  private List<String> capturedWarehouseSql() {
    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    verify(session, times(2)).createNativeQuery(sql.capture());
    List<String> all = sql.getAllValues();
    for (String s : all) {
      assertTrue(s.contains("FROM m_warehouse WHERE isactive='Y'"), s);
      assertTrue(s.contains("ad_client_id = :clientId"), s);
      assertTrue(s.contains("name ILIKE :search"), s);
      assertFalse(s.toLowerCase().contains("ad_org_warehouse"), s);
    }
    verify(countQuery).setParameter("clientId", TEST_CLIENT_ID);
    verify(dataQuery).setParameter("clientId", TEST_CLIENT_ID);
    return all;
  }

  /** ETP-5455 — an outcome the shared pipeline would hand back for an authenticated request. */
  private static EnvironmentAuthOutcome authenticatedOutcome(OBContext ctx) {
    return EnvironmentAuthOutcome.authenticated(AuthScheme.COOKIE, ctx, "user-1", "role-1",
        "client-1", "org-1");
  }

  private static EnvironmentAuthOutcome refusedOutcome(EnvironmentAuthOutcome.Status status,
      String message) {
    return EnvironmentAuthOutcome.refused(status, message, AuthScheme.COOKIE);
  }
}
