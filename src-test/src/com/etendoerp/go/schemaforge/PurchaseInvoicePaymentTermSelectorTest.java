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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;

import javax.servlet.http.HttpServletRequest;

import org.codehaus.jettison.json.JSONObject;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.openbravo.client.kernel.RequestContext;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.dal.service.OBQuery;
import org.openbravo.model.common.enterprise.Organization;
import org.openbravo.model.financialmgmt.payment.PaymentTerm;

/**
 * Unit tests for {@link PurchaseInvoicePaymentTermSelector} (ETP-6360): the purchase invoice
 * header's payment-term SELECTOR serves terms without installments only when the caller asks for
 * them ({@code excludeInstallments=Y}); every other request falls through to the generic selector.
 *
 * @covers com.etendoerp.go.schemaforge.PurchaseInvoicePaymentTermSelector
 */
public class PurchaseInvoicePaymentTermSelectorTest {

  private static NeoContext selector(String field, Map<String, String> query) {
    return NeoContext.builder().httpMethod("GET").endpointType(NeoEndpointType.SELECTOR)
        .fieldName(field).queryParams(query).build();
  }

  private static PaymentTerm term(String id, String label) {
    PaymentTerm term = mock(PaymentTerm.class);
    when(term.getId()).thenReturn(id);
    when(term.getIdentifier()).thenReturn(label);
    return term;
  }

  /** The answer for {@code context}; {@code hql} receives the query the selector built. */
  @SuppressWarnings("unchecked")
  private static NeoResponse serve(NeoContext context, ArgumentCaptor<String> hql,
      ArgumentCaptor<Map<String, Object>> params) {
    OBContext obCtx = mock(OBContext.class);
    org.openbravo.dal.security.OrganizationStructureProvider tree =
        mock(org.openbravo.dal.security.OrganizationStructureProvider.class);
    when(obCtx.getOrganizationStructureProvider()).thenReturn(tree);
    when(tree.getParentList("org-1", true)).thenReturn(List.of("org-1", "parent"));
    OBQuery<PaymentTerm> query = mock(OBQuery.class);
    when(query.count()).thenReturn(2);
    List<PaymentTerm> terms = List.of(term("T1", "30 Días"), term("T2", "60 Días"));
    when(query.list()).thenReturn(terms);
    OBDal dal = mock(OBDal.class);
    when(dal.createQuery(eq(PaymentTerm.class), anyString())).thenReturn(query);
    try (MockedStatic<OBContext> obContext = mockStatic(OBContext.class);
        MockedStatic<OBDal> obDal = mockStatic(OBDal.class);
        MockedStatic<CurrencyOptionsHandler> options = mockStatic(CurrencyOptionsHandler.class);
        MockedStatic<RequestContext> request = mockStatic(RequestContext.class)) {
      obContext.when(OBContext::getOBContext).thenReturn(obCtx);
      obDal.when(OBDal::getInstance).thenReturn(dal);
      options.when(() -> CurrencyOptionsHandler.readableOrganization(any(), any()))
          .thenReturn("org-1");
      NeoResponse response = PurchaseInvoicePaymentTermSelector.handleIfPaymentTermSelector(context);
      if (hql != null && response != null) {
        verify(dal).createQuery(eq(PaymentTerm.class), hql.capture());
        verify(query).setNamedParameters(params.capture());
      }
      return response;
    }
  }

  @Test
  public void fallsThroughUnlessAskedForTermsWithoutInstallments() {
    Map<String, String> on = Map.of("excludeInstallments", "Y");

    assertNull("no parameter: the generic selector answers",
        serve(selector("paymentTerms", null), null, null));
    assertNull(serve(selector("paymentTerms", Map.of("excludeInstallments", "N")), null, null));
    assertNull("another field", serve(selector("priceList", on), null, null));
    assertNull("a value lookup by id stays generic",
        serve(selector("paymentTerms", Map.of("excludeInstallments", "Y", "id", "T1")), null, null));
    assertNull("not a selector request", serve(NeoContext.builder().httpMethod("GET")
        .endpointType(NeoEndpointType.CRUD).fieldName("paymentTerms").queryParams(on).build(),
        null, null));
  }

  @Test
  @SuppressWarnings("unchecked")
  public void servesActiveTermsWithoutInstallmentLinesInTheOrganizationTree() throws Exception {
    ArgumentCaptor<String> hql = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<Map<String, Object>> params = ArgumentCaptor.forClass(Map.class);

    for (String field : new String[] { "paymentTerms", "C_PaymentTerm_ID" }) {
      NeoResponse response = serve(selector(field, Map.of("excludeInstallments", "Y")), hql, params);

      JSONObject body = response.getBody();
      assertEquals(field, 2, body.getInt("totalCount"));
      assertEquals("T1", body.getJSONArray("items").getJSONObject(0).getString("id"));
      assertEquals("30 Días", body.getJSONArray("items").getJSONObject(0).getString("label"));
      assertFalse(body.getBoolean("hasMore"));
    }
    String query = hql.getValue();
    assertTrue(query, query.contains("pt.active = true"));
    assertTrue(query, query.contains("not exists (select 1 from FinancialMgmtPaymentTermLine"));
    assertTrue(query, query.contains("pt.organization.id in (:orgs)"));
    assertEquals("the organization, its ancestors and System", List.of("org-1", "parent", "0"),
        params.getValue().get("orgs"));
  }

  @Test
  @SuppressWarnings("unchecked")
  public void theSearchTermFiltersByNameIgnoringCase() {
    ArgumentCaptor<String> hql = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<Map<String, Object>> params = ArgumentCaptor.forClass(Map.class);

    serve(selector("paymentTerms", Map.of("excludeInstallments", "Y", "q", "30")), hql, params);

    assertTrue(hql.getValue().contains("lower(pt.name) like :search"));
    assertEquals("%30%", params.getValue().get("search"));
  }
  // ---------------------------------------------------------------- organization, paging, search

  /** What the selector asked the DAL for, and what it answered. */
  private static final class Served {
    NeoResponse response;
    String hql;
    Map<String, Object> params;
    Integer firstResult;
    Integer maxResult;
  }

  private static OBContext session(String sessionOrg, String[] readable,
      Map<String, List<String>> parents) {
    OBContext obCtx = mock(OBContext.class);
    Organization current = mock(Organization.class);
    when(current.getId()).thenReturn(sessionOrg);
    when(obCtx.getCurrentOrganization()).thenReturn(sessionOrg == null ? null : current);
    when(obCtx.getReadableOrganizations()).thenReturn(readable);
    org.openbravo.dal.security.OrganizationStructureProvider tree =
        mock(org.openbravo.dal.security.OrganizationStructureProvider.class);
    parents.forEach((org, ancestors) -> when(tree.getParentList(org, true)).thenReturn(ancestors));
    when(obCtx.getOrganizationStructureProvider()).thenReturn(tree);
    return obCtx;
  }

  /** Serves with the real {@code CurrencyOptionsHandler.readableOrganization}, so the fallback is the real one. */
  @SuppressWarnings("unchecked")
  private static Served serveAs(NeoContext context, OBContext obCtx, int total,
      Map<String, String> httpParams) {
    OBQuery<PaymentTerm> query = mock(OBQuery.class);
    when(query.count()).thenReturn(total);
    PaymentTerm listed = term("T1", "30 Días");
    when(query.list()).thenReturn(List.of(listed));
    OBDal dal = mock(OBDal.class);
    when(dal.createQuery(eq(PaymentTerm.class), anyString())).thenReturn(query);
    HttpServletRequest request = mock(HttpServletRequest.class);
    httpParams.forEach((name, value) -> when(request.getParameter(name)).thenReturn(value));
    RequestContext requestContext = mock(RequestContext.class);
    when(requestContext.getRequest()).thenReturn(request);
    Served served = new Served();
    try (MockedStatic<OBContext> obContext = mockStatic(OBContext.class);
        MockedStatic<OBDal> obDal = mockStatic(OBDal.class);
        MockedStatic<RequestContext> requests = mockStatic(RequestContext.class)) {
      obContext.when(OBContext::getOBContext).thenReturn(obCtx);
      obDal.when(OBDal::getInstance).thenReturn(dal);
      requests.when(RequestContext::get).thenReturn(requestContext);
      served.response = PurchaseInvoicePaymentTermSelector.handleIfPaymentTermSelector(context);
      ArgumentCaptor<String> hql = ArgumentCaptor.forClass(String.class);
      verify(dal).createQuery(eq(PaymentTerm.class), hql.capture());
      served.hql = hql.getValue();
      ArgumentCaptor<Map<String, Object>> params = ArgumentCaptor.forClass(Map.class);
      verify(query).setNamedParameters(params.capture());
      served.params = params.getValue();
      ArgumentCaptor<Integer> first = ArgumentCaptor.forClass(Integer.class);
      verify(query).setFirstResult(first.capture());
      served.firstResult = first.getValue();
      ArgumentCaptor<Integer> max = ArgumentCaptor.forClass(Integer.class);
      verify(query).setMaxResult(max.capture());
      served.maxResult = max.getValue();
    }
    return served;
  }

  private static Map<String, String> asking(String... nameValue) {
    Map<String, String> query = new java.util.HashMap<>();
    query.put("excludeInstallments", "Y");
    for (int i = 0; i < nameValue.length; i += 2) {
      query.put(nameValue[i], nameValue[i + 1]);
    }
    return query;
  }

  private static Served serveWith(Map<String, String> query, int total) {
    return serveAs(selector("paymentTerms", query),
        session("org-session", new String[] { "org-session", "org-b" },
            Map.of("org-session", List.of("org-session", "root"),
                "org-b", List.of("org-b", "root-b"))),
        total, Map.of());
  }

  @Test
  @SuppressWarnings("unchecked")
  public void aReadableOrganizationParameterScopesTheTermsToThatOrganizationAndItsAncestors() {
    Served served = serveWith(asking("organization", "org-b"), 1);

    assertEquals(List.of("org-b", "root-b", "0"), served.params.get("orgs"));
    assertTrue(served.hql, served.hql.contains("pt.organization.id in (:orgs)"));
  }

  @Test
  public void theAdOrgIdParameterIsAnAliasOfTheOrganizationParameter() {
    Served served = serveWith(asking("AD_Org_ID", "org-b"), 1);

    assertEquals(List.of("org-b", "root-b", "0"), served.params.get("orgs"));
  }

  @Test
  public void theOrganizationParameterWinsOverAdOrgId() {
    Served served = serveWith(asking("organization", "org-b", "AD_Org_ID", "org-session"), 1);

    assertEquals(List.of("org-b", "root-b", "0"), served.params.get("orgs"));
  }

  @Test
  public void anOrganizationTheRoleCannotReadFallsBackToTheSessionOrganization() {
    for (String unreadable : new String[] { "org-not-readable", "org-of-another-client" }) {
      Served served = serveWith(asking("organization", unreadable), 1);

      assertEquals(unreadable, List.of("org-session", "root", "0"), served.params.get("orgs"));
    }
  }

  @Test
  public void withoutAnOrganizationParameterTheSessionOrganizationIsUsed() {
    Served served = serveWith(asking(), 1);

    assertEquals(List.of("org-session", "root", "0"), served.params.get("orgs"));
  }

  @Test
  public void theSystemOrganizationIsNotAddedTwiceWhenTheTreeAlreadyHasIt() {
    Served served = serveAs(selector("paymentTerms", asking()),
        session("org-session", new String[] { "org-session" },
            Map.of("org-session", List.of("org-session", "0"))), 1, Map.of());

    assertEquals(List.of("org-session", "0"), served.params.get("orgs"));
  }

  @Test
  public void whenNoOrganizationIsKnownThereIsNoOrganizationFilter() {
    Served noSessionOrganization = serveAs(selector("paymentTerms", asking()),
        session(null, new String[] { "org-b" }, Map.of()), 1, Map.of());
    Served noSession = serveAs(selector("paymentTerms", asking("organization", "org-b")), null, 1,
        Map.of());

    for (Served served : new Served[] { noSessionOrganization, noSession }) {
      assertFalse(served.hql, served.hql.contains("pt.organization.id in"));
      assertFalse(served.params.containsKey("orgs"));
      assertEquals(200, served.response.getHttpStatus());
    }
  }

  @Test
  public void theParametersAreReadFromTheHttpRequestWhenTheContextCarriesNone() {
    Served served = serveAs(selector("paymentTerms", null),
        session("org-session", new String[] { "org-session", "org-b" },
            Map.of("org-session", List.of("org-session"), "org-b", List.of("org-b"))), 50,
        Map.of("excludeInstallments", "Y", "organization", "org-b", "limit", "5", "offset", "10",
            "q", "Net"));

    assertEquals(List.of("org-b", "0"), served.params.get("orgs"));
    assertEquals(Integer.valueOf(5), served.maxResult);
    assertEquals(Integer.valueOf(10), served.firstResult);
    assertEquals("%net%", served.params.get("search"));
  }

  @Test
  public void theLimitAndOffsetAreClampedAndNonNumericValuesFallBackToTheDefaults() {
    Object[][] cases = {
        // limit, offset, expected max result, expected first result
        { null, null, 20, 0 },
        { "0", "0", 1, 0 },
        { "-5", "-3", 1, 0 },
        { "1000", "7", 1000, 7 },
        { "1001", "7", 1000, 7 },
        { "999999999999", "999999999999", 20, 0 },
        { "abc", "abc", 20, 0 },
        { "", " ", 20, 0 },
        { "7.5", "2.5", 20, 0 },
        { "7", "40", 7, 40 } };
    for (Object[] c : cases) {
      Map<String, String> query = asking();
      if (c[0] != null) {
        query.put("limit", (String) c[0]);
      }
      if (c[1] != null) {
        query.put("offset", (String) c[1]);
      }

      Served served = serveWith(query, 100);

      String label = "limit=" + c[0] + " offset=" + c[1];
      assertEquals(label, c[2], served.maxResult);
      assertEquals(label, c[3], served.firstResult);
    }
  }

  @Test
  public void totalCountIsTheQueryCountAndHasMoreIsWhetherAnotherPageExists() throws Exception {
    Object[][] cases = {
        // total, limit, offset, expected hasMore
        { 45, "20", "0", true },
        { 45, "20", "20", true },
        { 45, "20", "40", false },
        { 20, "20", "0", false },
        { 21, "20", "0", true },
        { 0, "20", "0", false },
        { 3, "1000", "2147483647", false } };
    for (Object[] c : cases) {
      Served served = serveWith(asking("limit", (String) c[1], "offset", (String) c[2]),
          (Integer) c[0]);

      JSONObject body = served.response.getBody();
      String label = "total=" + c[0] + " limit=" + c[1] + " offset=" + c[2];
      assertEquals(label, ((Integer) c[0]).intValue(), body.getInt("totalCount"));
      assertEquals(label, c[3], body.getBoolean("hasMore"));
    }
  }

  @Test
  public void thePageHasTheShapeOfTheGenericSelector() throws Exception {
    Served served = serveWith(asking(), 1);

    JSONObject body = served.response.getBody();
    JSONObject item = body.getJSONArray("items").getJSONObject(0);
    assertEquals("T1", item.getString("id"));
    assertEquals("30 Días", item.getString("label"));
    assertEquals("30 Días", item.getString("name"));
    assertEquals(0, body.getJSONArray("columns").length());
  }

  @Test
  public void theSearchTextTravelsAsABoundParameterAndNeverAsPartOfTheQuery() {
    String hostile = "x' or 1=1 --";

    Served served = serveWith(asking("q", hostile), 1);

    assertFalse(served.hql, served.hql.contains("1=1"));
    assertFalse(served.hql, served.hql.contains(hostile));
    assertTrue(String.valueOf(served.params.get("search")).contains(hostile));
    assertTrue(served.hql, served.hql.contains("lower(pt.name) like :search"));
  }

  @Test
  public void aBlankSearchTextAddsNoNameFilter() {
    Served served = serveWith(asking("q", "   "), 1);

    assertFalse(served.hql, served.hql.contains("like :search"));
    assertFalse(served.params.containsKey("search"));
  }
}
