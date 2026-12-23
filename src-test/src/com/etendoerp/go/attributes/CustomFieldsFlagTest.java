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

package com.etendoerp.go.attributes;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.servlet.http.HttpServletRequest;

import org.codehaus.jettison.json.JSONArray;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.openbravo.client.kernel.RequestContext;
import org.openbravo.dal.core.OBContext;
import org.openbravo.model.ad.system.Client;

import com.etendoerp.go.common.GoAccountResolver;
import com.etendoerp.go.featureflags.FeatureFlagContext;
import com.etendoerp.go.featureflags.GoFeatureFlags;
import com.etendoerp.go.oauth2.PublicApiKeyAttribution;
import com.etendoerp.go.schemaforge.NeoContext;
import com.etendoerp.go.schemaforge.NeoMessageText;
import com.etendoerp.go.schemaforge.NeoResponse;
import com.etendoerp.go.usageevents.PublicApiCaller;

/**
 * The one gate of the {@code custom-fields} flag: the refusal envelope, the always-false read predicate, the
 * attribute list parameters (refused when the flag is off, window-checked when it is on) and the evaluation
 * context (account email plus tenant; on a public API request, the tenant owner's email).
 *
 * @covers com.etendoerp.go.attributes.CustomFieldsFlag
 */
public class CustomFieldsFlagTest {

  private static final String EMAIL = "Owner@Example.com";
  private static final String CLIENT = "48F0981053084BC49CCEEFEC296E2A3D";

  private MockedStatic<GoFeatureFlags> flags;
  private MockedStatic<NeoMessageText> messages;
  private final List<FeatureFlagContext> contexts = new ArrayList<>();
  private final List<String> keys = new ArrayList<>();
  private boolean on;

  @Before
  public void stubTheFlagLayer() {
    flags = mockStatic(GoFeatureFlags.class);
    flags.when(() -> GoFeatureFlags.isEnabled(any(), any())).thenAnswer(invocation -> {
      keys.add(invocation.getArgument(0));
      contexts.add(invocation.getArgument(1));
      return on;
    });
    messages = mockStatic(NeoMessageText.class);
    messages.when(() -> NeoMessageText.text(any(String.class))).thenAnswer(i -> i.getArgument(0));
  }

  @After
  public void closeStatics() {
    flags.close();
    messages.close();
    RequestContext.clear(); // never leak the thread-local to another test
  }

  private static NeoContext context(String spec, String entity, Map<String, String> params) {
    return NeoContext.builder().specName(spec).entityName(entity).httpMethod("GET").queryParams(params).build();
  }

  private static Map<String, String> params(String... kv) {
    Map<String, String> m = new HashMap<>();
    for (int i = 0; i < kv.length; i += 2) {
      m.put(kv[i], kv[i + 1]);
    }
    return m;
  }

  private static String errorCode(NeoResponse response) throws Exception {
    return response.getBody().getJSONObject("error").getString("code");
  }

  private static JSONArray messageKeys(NeoResponse response) throws Exception {
    return response.getBody().getJSONObject("error").getJSONArray("messageKeys");
  }

  // --- the refusal envelope -------------------------------------------------------------------

  @Test
  public void featureDisabledIsA403WithTheFlagCodeAndMessageKey() throws Exception {
    NeoResponse response = CustomFieldsFlag.featureDisabled();

    assertEquals(403, response.getHttpStatus());
    assertEquals("feature_disabled", errorCode(response));
    assertEquals(1, messageKeys(response).length());
    assertEquals("ETGO_CustomFieldsDisabled", messageKeys(response).getString(0));
  }

  @Test
  public void refusalIfDisabledIsNullWhenOn() {
    on = true;

    assertNull(CustomFieldsFlag.refusalIfDisabled());
  }

  @Test
  public void refusalIfDisabledIsTheDisabledRefusalWhenOff() throws Exception {
    on = false;

    NeoResponse response = CustomFieldsFlag.refusalIfDisabled();

    assertNotNull(response);
    assertEquals(403, response.getHttpStatus());
    assertEquals("feature_disabled", errorCode(response));
  }

  @Test
  public void readPredicatesAreEmptyWhenOnAndMatchNoRowWhenOff() {
    on = true;
    assertTrue(CustomFieldsFlag.readPredicatesIfDisabled().isEmpty());

    on = false;
    assertEquals(List.of("1 = 0"), CustomFieldsFlag.readPredicatesIfDisabled());
  }

  // --- list parameters ------------------------------------------------------------------------

  @Test
  public void aRequestWithoutAttributeParametersIsNullAndNeverEvaluatesTheFlag() {
    on = false;

    assertNull(CustomFieldsFlag.refusalForListParameters(null));
    assertNull(CustomFieldsFlag.refusalForListParameters(context("sales-order", "header", null)));
    assertNull(CustomFieldsFlag.refusalForListParameters(context("sales-order", "header", params())));
    assertNull(CustomFieldsFlag.refusalForListParameters(
        context("sales-order", "header", params("_startRow", "0", "_sortBy", "name"))));

    assertTrue("the flag must not be read when no attribute parameter is present", keys.isEmpty());
  }

  @Test
  public void everyListParameterIsRefusedWhenOff() throws Exception {
    on = false;
    for (String parameter : CustomFieldsFlag.LIST_PARAMETERS) {
      NeoResponse response = CustomFieldsFlag.refusalForListParameters(
          context("sales-order", "header", params(parameter, "x")));

      assertNotNull(parameter, response);
      assertEquals(parameter, 403, response.getHttpStatus());
      assertEquals(parameter, "feature_disabled", errorCode(response));
    }
  }

  @Test
  public void aCriteriaAttributeConditionIsAListParameterAndNativeCriteriaIsNot() throws Exception {
    on = false;

    assertNull(CustomFieldsFlag.refusalForListParameters(
        context("sales-order", "header", params("criteria", "{\"fieldName\":\"name\"}"))));
    assertTrue("native criteria never reads the flag", keys.isEmpty());

    NeoResponse refused = CustomFieldsFlag.refusalForListParameters(
        context("sales-order", "header", params("criteria", "{\"attrFilter\":{}}")));

    assertEquals(403, refused.getHttpStatus());
    assertEquals("feature_disabled", errorCode(refused));
  }

  /** The leaf key as a client may also spell it: a JSON unicode escape, unquoted, single quoted (ETP-6828). */
  private static final String[] SPELLINGS = { "{\"attr\\u0046ilter\":{}}", "{attrFilter:{}}", "{'attrFilter':{}}" };

  @Test
  public void everySpellingOfTheLeafKeyIsGatedByTheFlagTheWindowAndTheReadById() throws Exception {
    for (String spelled : SPELLINGS) {
      on = false;
      assertEquals(spelled, "feature_disabled", errorCode(CustomFieldsFlag.refusalForListParameters(
          context("sales-order", "header", params("criteria", spelled)))));
      on = true;
      assertEquals(spelled, "custom_fields_window_not_allowed", errorCode(CustomFieldsFlag.refusalForListParameters(
          context("chart-of-accounts", "header", params("criteria", spelled)))));
      NeoResponse byId = CustomFieldsFlag.refusalForListParameters(
          context("sales-order", "header", params("criteria", spelled, "id", "REC1")));
      assertEquals(spelled, 400, byId.getHttpStatus());
      assertEquals(spelled, "custom_fields_with_record_id", errorCode(byId));
    }
  }

  @Test
  public void aCriteriaConditionIsRefusedOnAReadByIdEvenWhenNoLeafIsDetected() throws Exception {
    on = true;

    NeoResponse refused = CustomFieldsFlag.refusalForCriteriaCondition(
        context("sales-order", "header", params("id", "REC1")));

    assertNotNull(refused);
    assertEquals("custom_fields_with_record_id", errorCode(refused));
    assertNull(CustomFieldsFlag.refusalForCriteriaCondition(context("sales-order", "header", params())));
  }

  @Test
  public void theGridAloneIsStillAcceptedOnAReadById() {
    on = true;

    assertNull(CustomFieldsFlag.refusalForListParameters(
        context("sales-order", "header", params("attrGrid", "true", "id", "REC1"))));
  }

  @Test
  public void theListParametersAreExactlyTheGridAndTheFilterAndSortOnes() {
    assertEquals(9, CustomFieldsFlag.LIST_PARAMETERS.size());
    for (String parameter : new String[] { "attrGrid", "attrFilters", "attrFilterDef", "attrFilterMin",
        "attrFilterMax", "attrFilterPrefix", "attrFilterEq", "attrSortDef", "attrSortDir" }) {
      assertTrue(parameter, CustomFieldsFlag.LIST_PARAMETERS.contains(parameter));
    }
  }

  @Test
  public void everyStandaloneListParameterPassesOnTheHeaderListOfAnAllowedWindowWhenOn() {
    on = true;
    for (String parameter : new String[] { "attrGrid", "attrFilters", "attrFilterDef", "attrSortDef" }) {
      assertNull(parameter, CustomFieldsFlag.refusalForListParameters(
          context("sales-order", "header", params(parameter, "x"))));
    }
  }

  @Test
  public void whenOnADependentListParameterSentAloneIsRefusedAsAnOrphan() throws Exception {
    on = true;
    for (String parameter : new String[] { "attrSortDir", "attrFilterMin", "attrFilterMax", "attrFilterPrefix",
        "attrFilterEq" }) {
      NeoResponse response = CustomFieldsFlag.refusalForListParameters(
          context("sales-order", "header", params(parameter, "x")));

      assertNotNull(parameter, response);
      assertEquals(parameter, 400, response.getHttpStatus());
      assertEquals(parameter, "custom_fields_orphan_parameter", errorCode(response));
    }
  }

  @Test
  public void whenOnAListParameterOnANonAllowedWindowIsRefusedWith400() throws Exception {
    on = true;

    NeoResponse response = CustomFieldsFlag.refusalForListParameters(
        context("bank-statement", "header", params("attrSortDef", "x")));

    assertNotNull(response);
    assertEquals(400, response.getHttpStatus());
    assertEquals("custom_fields_window_not_allowed", errorCode(response));
  }

  @Test
  public void whenOnAListParameterOnAChildEntityIsRefusedWith400() throws Exception {
    on = true;

    NeoResponse response = CustomFieldsFlag.refusalForListParameters(
        context("sales-order", "lines", params("attrGrid", "true")));

    assertNotNull(response);
    assertEquals(400, response.getHttpStatus());
    assertEquals("custom_fields_window_not_allowed", errorCode(response));
  }

  @Test
  public void whenOffTheFlagRefusalWinsOverTheWindowRefusal() throws Exception {
    on = false;

    NeoResponse response = CustomFieldsFlag.refusalForListParameters(
        context("bank-statement", "lines", params("attrGrid", "true")));

    assertEquals(403, response.getHttpStatus());
  }

  @Test
  public void carriesListParameterReadsPresenceNotValue() {
    assertFalse(CustomFieldsFlag.carriesListParameter(null));
    assertFalse(CustomFieldsFlag.carriesListParameter(params()));
    assertTrue(CustomFieldsFlag.carriesListParameter(params("attrSortDir", "")));
  }

  // --- the evaluation context -----------------------------------------------------------------

  @Test
  public void isEnabledEvaluatesTheCustomFieldsKeyWithTheAccountEmailAndTheTenant() {
    on = true;

    assertTrue(CustomFieldsFlag.isEnabled(EMAIL, CLIENT));

    assertEquals(List.of("custom-fields"), keys);
    FeatureFlagContext context = contexts.get(0);
    assertEquals(CLIENT, context.getAttributes().get(FeatureFlagContext.ATTRIBUTE_CLIENT_ID));
    assertEquals(EMAIL, context.getAttributes().get(FeatureFlagContext.ATTRIBUTE_EMAIL));
    assertEquals(EMAIL.toLowerCase(), context.getAttributes().get(FeatureFlagContext.ATTRIBUTE_EMAIL_LOWERCASE));
  }

  @Test
  public void isEnabledIsFalseWhenTheProviderSaysOff() {
    on = false;

    assertFalse(CustomFieldsFlag.isEnabled(EMAIL, CLIENT));
  }

  @Test
  public void aBlankEmailPublishesTheTenantOnly() {
    on = true;

    CustomFieldsFlag.isEnabled(null, CLIENT);
    CustomFieldsFlag.isEnabled("  ", CLIENT);

    for (FeatureFlagContext context : contexts) {
      assertEquals(CLIENT, context.getAttributes().get(FeatureFlagContext.ATTRIBUTE_CLIENT_ID));
      assertFalse(context.getAttributes().containsKey(FeatureFlagContext.ATTRIBUTE_EMAIL));
    }
  }

  @Test
  public void isEnabledForUsesTheCurrentTenantAndTheGivenEmail() {
    on = true;
    OBContext obContext = mock(OBContext.class);
    Client client = mock(Client.class);
    when(client.getId()).thenReturn(CLIENT);
    when(obContext.getCurrentClient()).thenReturn(client);

    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class)) {
      ctx.when(OBContext::getOBContext).thenReturn(obContext);

      assertTrue(CustomFieldsFlag.isEnabledFor(EMAIL));
    }

    FeatureFlagContext context = contexts.get(0);
    assertEquals(CLIENT, context.getAttributes().get(FeatureFlagContext.ATTRIBUTE_CLIENT_ID));
    assertEquals(EMAIL, context.getAttributes().get(FeatureFlagContext.ATTRIBUTE_EMAIL));
  }

  @Test
  public void isEnabledForWithANullEmailDoesNotThrowAndOmitsTheEmail() {
    on = false;

    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class)) {
      ctx.when(OBContext::getOBContext).thenReturn(null);

      assertFalse(CustomFieldsFlag.isEnabledFor(null));
    }

    FeatureFlagContext context = contexts.get(0);
    assertFalse(context.getAttributes().containsKey(FeatureFlagContext.ATTRIBUTE_EMAIL));
    assertFalse("no OBContext, no tenant", context.getAttributes().containsKey(FeatureFlagContext.ATTRIBUTE_CLIENT_ID));
  }

  @Test
  public void isEnabledResolvesTheAccountFromTheRequestUserAndTheTenantFromTheContext() {
    on = true;
    OBContext obContext = mock(OBContext.class);
    Client client = mock(Client.class);
    when(client.getId()).thenReturn(CLIENT);
    when(obContext.getCurrentClient()).thenReturn(client);

    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<GoAccountResolver> resolver = mockStatic(GoAccountResolver.class)) {
      ctx.when(OBContext::getOBContext).thenReturn(obContext);
      resolver.when(GoAccountResolver::currentAccountEmail).thenReturn(EMAIL);

      assertTrue(CustomFieldsFlag.isEnabled());
    }

    FeatureFlagContext context = contexts.get(0);
    assertEquals(EMAIL, context.getAttributes().get(FeatureFlagContext.ATTRIBUTE_EMAIL));
    assertEquals(CLIENT, context.getAttributes().get(FeatureFlagContext.ATTRIBUTE_CLIENT_ID));
  }

  // --- public API: the tenant decides, not the key's user (ETP-6831) ----------------------------

  private static final String OWNER_EMAIL = "owner@tenant.example";
  private static final String KEY_USER_A = "alice@tenant.example";
  private static final String KEY_USER_B = "bob@tenant.example";

  /** A request carrying the public API caller of a key of {@link #CLIENT} acting as {@code userId}. */
  private static RequestContext publicApiRequest(String userId) {
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getAttribute(PublicApiKeyAttribution.REQUEST_ATTRIBUTE))
        .thenReturn(new PublicApiCaller(CLIENT, "ORG", userId, "ROLE", "key-" + userId));
    RequestContext requestContext = mock(RequestContext.class);
    when(requestContext.getRequest()).thenReturn(request);
    return requestContext;
  }

  /** Answers the evaluation with the flag on only for {@link #OWNER_EMAIL}, as an email ring would. */
  private void ringHoldsOnlyTheOwner() {
    flags.when(() -> GoFeatureFlags.isEnabled(any(), any())).thenAnswer(invocation -> {
      FeatureFlagContext context = invocation.getArgument(1);
      contexts.add(context);
      return OWNER_EMAIL.equals(context.getAttributes().get(FeatureFlagContext.ATTRIBUTE_EMAIL));
    });
    // re-stubbing a static runs the previous answer once with matcher placeholders
    contexts.clear();
    keys.clear();
  }

  @Test
  public void twoPublicApiKeysOfOneTenantWithDifferentUsersGetTheSameAnswer() {
    ringHoldsOnlyTheOwner();
    OBContext obContext = mock(OBContext.class);
    Client client = mock(Client.class);
    when(client.getId()).thenReturn(CLIENT);
    when(obContext.getCurrentClient()).thenReturn(client);
    RequestContext requestOfKeyA = publicApiRequest("USER_A");
    RequestContext requestOfKeyB = publicApiRequest("USER_B");

    boolean keyA;
    boolean keyB;
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<RequestContext> requests = mockStatic(RequestContext.class);
        MockedStatic<GoAccountResolver> resolver = mockStatic(GoAccountResolver.class)) {
      ctx.when(OBContext::getOBContext).thenReturn(obContext);
      resolver.when(() -> GoAccountResolver.tenantOwnerAccountEmail(CLIENT)).thenReturn(OWNER_EMAIL);

      resolver.when(GoAccountResolver::currentAccountEmail).thenReturn(KEY_USER_A);
      requests.when(RequestContext::get).thenReturn(requestOfKeyA);
      keyA = CustomFieldsFlag.isEnabled();

      resolver.when(GoAccountResolver::currentAccountEmail).thenReturn(KEY_USER_B);
      requests.when(RequestContext::get).thenReturn(requestOfKeyB);
      keyB = CustomFieldsFlag.isEnabled();
    }

    assertTrue("a key of a tenant whose owner is in the ring sees custom fields", keyA);
    assertEquals("every key of one tenant must get the same contract", keyA, keyB);
    for (FeatureFlagContext context : contexts) {
      assertEquals(OWNER_EMAIL, context.getAttributes().get(FeatureFlagContext.ATTRIBUTE_EMAIL));
      assertEquals(CLIENT, context.getAttributes().get(FeatureFlagContext.ATTRIBUTE_CLIENT_ID));
    }
  }

  @Test
  public void aPublicApiRequestOnATenantWithNoResolvableOwnerIsOff() {
    ringHoldsOnlyTheOwner();
    RequestContext requestOfKey = publicApiRequest("USER_A");

    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<RequestContext> requests = mockStatic(RequestContext.class);
        MockedStatic<GoAccountResolver> resolver = mockStatic(GoAccountResolver.class)) {
      ctx.when(OBContext::getOBContext).thenReturn(null);
      resolver.when(() -> GoAccountResolver.tenantOwnerAccountEmail(CLIENT)).thenReturn(null);
      resolver.when(GoAccountResolver::currentAccountEmail).thenReturn(OWNER_EMAIL);
      requests.when(RequestContext::get).thenReturn(requestOfKey);

      assertFalse("no owner must never fall back to the key's own user", CustomFieldsFlag.isEnabled());
    }

    FeatureFlagContext context = contexts.get(0);
    assertFalse(context.getAttributes().containsKey(FeatureFlagContext.ATTRIBUTE_EMAIL));
    assertEquals("the tenant comes from the key", CLIENT,
        context.getAttributes().get(FeatureFlagContext.ATTRIBUTE_CLIENT_ID));
  }

  @Test
  public void aRequestWithoutAPublicApiCallerStaysPerUser() {
    ringHoldsOnlyTheOwner();
    HttpServletRequest request = mock(HttpServletRequest.class);
    RequestContext requestContext = mock(RequestContext.class);
    when(requestContext.getRequest()).thenReturn(request);

    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<RequestContext> requests = mockStatic(RequestContext.class);
        MockedStatic<GoAccountResolver> resolver = mockStatic(GoAccountResolver.class)) {
      ctx.when(OBContext::getOBContext).thenReturn(null);
      resolver.when(GoAccountResolver::currentAccountEmail).thenReturn(KEY_USER_A);
      requests.when(RequestContext::get).thenReturn(requestContext);

      assertFalse(CustomFieldsFlag.isEnabled());
      resolver.verify(() -> GoAccountResolver.tenantOwnerAccountEmail(any()), Mockito.never());
    }

    assertEquals(KEY_USER_A, contexts.get(0).getAttributes().get(FeatureFlagContext.ATTRIBUTE_EMAIL));
  }

  @Test
  public void aFailingOBContextNeverFailsTheEvaluation() {
    on = true;

    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class)) {
      ctx.when(OBContext::getOBContext).thenThrow(new IllegalStateException("no session"));

      assertTrue(CustomFieldsFlag.isEnabledFor(EMAIL));
    }

    assertFalse(contexts.get(0).getAttributes().containsKey(FeatureFlagContext.ATTRIBUTE_CLIENT_ID));
  }

  private static OBContext contextOfTenant() {
    OBContext obContext = mock(OBContext.class);
    Client client = mock(Client.class);
    when(client.getId()).thenReturn(CLIENT);
    when(obContext.getCurrentClient()).thenReturn(client);
    return obContext;
  }

  @Test
  public void aCallerWithABlankClientIdFallsBackToTheContextTenant() {
    ringHoldsOnlyTheOwner();
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getAttribute(PublicApiKeyAttribution.REQUEST_ATTRIBUTE))
        .thenReturn(new PublicApiCaller("", "ORG", "USER_A", "ROLE", "key-a"));
    RequestContext requestContext = mock(RequestContext.class);
    when(requestContext.getRequest()).thenReturn(request);
    OBContext tenantContext = contextOfTenant();

    boolean enabled;
    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<RequestContext> requests = mockStatic(RequestContext.class);
        MockedStatic<GoAccountResolver> resolver = mockStatic(GoAccountResolver.class)) {
      ctx.when(OBContext::getOBContext).thenReturn(tenantContext);
      resolver.when(() -> GoAccountResolver.tenantOwnerAccountEmail(CLIENT)).thenReturn(OWNER_EMAIL);
      requests.when(RequestContext::get).thenReturn(requestContext);

      enabled = CustomFieldsFlag.isEnabled();

      resolver.verify(() -> GoAccountResolver.tenantOwnerAccountEmail(CLIENT));
      resolver.verify(GoAccountResolver::currentAccountEmail, never());
    }

    assertTrue(enabled);
    assertEquals(CLIENT, contexts.get(0).getAttributes().get(FeatureFlagContext.ATTRIBUTE_CLIENT_ID));
  }

  @Test
  public void noRequestContextFallsBackToThePerUserPath() {
    ringHoldsOnlyTheOwner();
    OBContext tenantContext = contextOfTenant();

    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<RequestContext> requests = mockStatic(RequestContext.class);
        MockedStatic<GoAccountResolver> resolver = mockStatic(GoAccountResolver.class)) {
      ctx.when(OBContext::getOBContext).thenReturn(tenantContext);
      resolver.when(GoAccountResolver::currentAccountEmail).thenReturn(KEY_USER_A);
      requests.when(RequestContext::get).thenReturn(null);

      assertFalse(CustomFieldsFlag.isEnabled());

      resolver.verify(() -> GoAccountResolver.tenantOwnerAccountEmail(any()), never());
    }

    assertEquals(KEY_USER_A, contexts.get(0).getAttributes().get(FeatureFlagContext.ATTRIBUTE_EMAIL));
  }

  @Test
  public void aFailingRequestContextFallsBackToThePerUserPath() {
    ringHoldsOnlyTheOwner();
    OBContext tenantContext = contextOfTenant();

    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<RequestContext> requests = mockStatic(RequestContext.class);
        MockedStatic<GoAccountResolver> resolver = mockStatic(GoAccountResolver.class)) {
      ctx.when(OBContext::getOBContext).thenReturn(tenantContext);
      resolver.when(GoAccountResolver::currentAccountEmail).thenReturn(OWNER_EMAIL);
      requests.when(RequestContext::get).thenThrow(new IllegalStateException("no request"));

      assertTrue("the per-user email is the owner's here, so the flag is on", CustomFieldsFlag.isEnabled());

      resolver.verify(() -> GoAccountResolver.tenantOwnerAccountEmail(any()), never());
    }

    assertEquals(OWNER_EMAIL, contexts.get(0).getAttributes().get(FeatureFlagContext.ATTRIBUTE_EMAIL));
  }

  /** The key's user is not in the ring, the owner is: every gate must follow the owner. */
  @Test
  public void theGatesFollowTheTenantOwnerOnAPublicApiRequest() {
    ringHoldsOnlyTheOwner();
    OBContext tenantContext = contextOfTenant();
    RequestContext requestOfKey = publicApiRequest("USER_A");

    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<RequestContext> requests = mockStatic(RequestContext.class);
        MockedStatic<GoAccountResolver> resolver = mockStatic(GoAccountResolver.class)) {
      ctx.when(OBContext::getOBContext).thenReturn(tenantContext);
      resolver.when(() -> GoAccountResolver.tenantOwnerAccountEmail(CLIENT)).thenReturn(OWNER_EMAIL);
      resolver.when(GoAccountResolver::currentAccountEmail).thenReturn(KEY_USER_A);
      requests.when(RequestContext::get).thenReturn(requestOfKey);

      assertNull(CustomFieldsFlag.refusalIfDisabled());
      assertTrue(CustomFieldsFlag.readPredicatesIfDisabled().isEmpty());
      assertNull(CustomFieldsFlag.refusalForListParameters(
          context("sales-order", "header", params("attrGrid", "true"))));
    }
  }

  @Test
  public void theGatesRefuseOnAPublicApiRequestWhenTheOwnerIsNotInTheRing() throws Exception {
    ringHoldsOnlyTheOwner();
    OBContext tenantContext = contextOfTenant();
    RequestContext requestOfKey = publicApiRequest("USER_A");

    try (MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<RequestContext> requests = mockStatic(RequestContext.class);
        MockedStatic<GoAccountResolver> resolver = mockStatic(GoAccountResolver.class)) {
      ctx.when(OBContext::getOBContext).thenReturn(tenantContext);
      resolver.when(() -> GoAccountResolver.tenantOwnerAccountEmail(CLIENT)).thenReturn("other@tenant.example");
      resolver.when(GoAccountResolver::currentAccountEmail).thenReturn(OWNER_EMAIL);
      requests.when(RequestContext::get).thenReturn(requestOfKey);

      NeoResponse refusal = CustomFieldsFlag.refusalIfDisabled();
      assertNotNull(refusal);
      assertEquals(403, refusal.getHttpStatus());
      assertEquals(List.of("1 = 0"), CustomFieldsFlag.readPredicatesIfDisabled());
      NeoResponse listRefusal = CustomFieldsFlag.refusalForListParameters(
          context("sales-order", "header", params("attrGrid", "true")));
      assertNotNull(listRefusal);
      assertEquals(403, listRefusal.getHttpStatus());
    }
  }
}
