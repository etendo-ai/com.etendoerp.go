/*
 *************************************************************************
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
 *************************************************************************
 */
package com.etendoerp.go.schemaforge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.dal.service.OBQuery;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.ad.ui.Tab;
import org.openbravo.model.common.businesspartner.Category;
import org.openbravo.model.common.enterprise.Organization;

import com.etendoerp.go.schemaforge.handlers.BusinessPartnerCategoryHandler;

/**
 * A contact category search key that already exists is refused before the write.
 *
 * @covers com.etendoerp.go.schemaforge.ContactCategorySearchKeyRule
 */
class ContactCategorySearchKeyRuleTest {

  private static final String RECORD_ID = "REC";

  private MockedStatic<OBContext> obContext;
  private MockedStatic<OBDal> obDal;
  private MockedStatic<NeoMandatoryDefaultsService> defaults;
  private OBDal dal;
  private OBQuery<Category> query;

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setUp() {
    Client client = mock(Client.class);
    when(client.getId()).thenReturn("CLIENT");
    OBContext context = mock(OBContext.class);
    when(context.getCurrentClient()).thenReturn(client);
    query = mock(OBQuery.class);
    dal = mock(OBDal.class);
    when(dal.createQuery(eq(Category.class), anyString())).thenReturn(query);

    obContext = mockStatic(OBContext.class);
    obDal = mockStatic(OBDal.class);
    defaults = mockStatic(NeoMandatoryDefaultsService.class);
    obContext.when(OBContext::getOBContext).thenReturn(context);
    obDal.when(OBDal::getInstance).thenReturn(dal);
    defaults.when(() -> NeoMandatoryDefaultsService.injectMandatoryDefaults(any(), any(), any(),
        any(), eq(false))).thenAnswer(invocation -> {
          invocation.getArgument(0, JSONObject.class).put("organization", "ORG");
          return null;
        });
  }

  @AfterEach
  void tearDown() {
    defaults.close();
    obDal.close();
    obContext.close();
  }

  @ParameterizedTest
  @CsvSource({
      "true,  ETGO_BPGroupSearchKeyDuplicate",
      "false, ETGO_BPGroupSearchKeyDuplicateInactive" })
  void createWithAnExistingSearchKeyIsRefused(boolean active, String messageKey) throws Exception {
    givenTheKeyBelongsToACategory(active);

    NeoResponse response = new BusinessPartnerCategoryHandler().handle(
        write("POST", new JSONObject().put("searchKey", "CLI").put("name", "Clientes")));

    JSONObject error = assertDuplicate(response);
    assertEquals(messageKey, error.getJSONArray("messageKeys").getString(0));
    assertEquals(active, error.getJSONObject("messageParams").getBoolean("categoryActive"));
    // The unique constraint ignores the active flag and readability, so the lookup must too.
    verify(query).setFilterOnActive(false);
    verify(query).setFilterOnReadableOrganization(false);
  }

  @ParameterizedTest
  @ValueSource(strings = { "PATCH", "PUT" })
  void changingToAnotherCategorysKeyIsRefused(String method) throws Exception {
    givenAStoredCategoryWithKey("OLD");
    givenTheKeyBelongsToACategory(true);

    NeoResponse response = ContactCategorySearchKeyRule.validate(
        write(method, new JSONObject().put("searchKey", "CLI")));

    assertDuplicate(response);
    verify(dal).createQuery(eq(Category.class), contains("c.id <> :excludeId"));
    verify(query).setNamedParameter("clientId", "STORED_CLIENT");
    verify(query).setNamedParameter("orgId", "STORED_ORG");
    verify(query).setNamedParameter("excludeId", RECORD_ID);
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', value = {
      "PATCH | {\"name\":\"Renamed\"}",
      "PATCH | {\"searchKey\":\"OLD\"}" })
  void anUpdateThatKeepsTheKeyContinuesWithoutALookup(String method, String body)
      throws Exception {
    givenAStoredCategoryWithKey("OLD");

    assertNull(ContactCategorySearchKeyRule.validate(write(method, new JSONObject(body))));

    verify(dal, never()).createQuery(eq(Category.class), anyString());
  }

  @Test
  void createWithAFreeKeyLooksUpTheExactKeyInTheDefaultedOrganization() throws Exception {
    JSONObject body = new JSONObject().put("searchKey", "  Cli ");

    assertNull(ContactCategorySearchKeyRule.validate(write("POST", body)));

    verify(query).setNamedParameter("clientId", "CLIENT");
    verify(query).setNamedParameter("orgId", "ORG");
    verify(query).setNamedParameter("searchKey", "  Cli ");
    assertFalse(body.has("organization"), "defaults are resolved on a copy of the body");
  }

  @Test
  void aDataEnvelopeIsJudgedByItsInnerObject() throws Exception {
    givenTheKeyBelongsToACategory(true);
    JSONObject body = new JSONObject().put("searchKey", "OUTER")
        .put("data", new JSONObject().put("searchKey", "CLI"));

    assertDuplicate(ContactCategorySearchKeyRule.validate(write("POST", body)));

    verify(query).setNamedParameter("searchKey", "CLI");
  }

  private void givenTheKeyBelongsToACategory(boolean active) {
    Category existing = mock(Category.class);
    when(existing.getId()).thenReturn("CAT");
    when(existing.isActive()).thenReturn(active);
    when(query.uniqueResult()).thenReturn(existing);
  }

  private void givenAStoredCategoryWithKey(String searchKey) {
    Client client = mock(Client.class);
    when(client.getId()).thenReturn("STORED_CLIENT");
    Organization organization = mock(Organization.class);
    when(organization.getId()).thenReturn("STORED_ORG");
    Category stored = mock(Category.class);
    when(stored.getSearchKey()).thenReturn(searchKey);
    when(stored.getClient()).thenReturn(client);
    when(stored.getOrganization()).thenReturn(organization);
    when(dal.get(Category.class, RECORD_ID)).thenReturn(stored);
  }

  private static NeoContext write(String method, JSONObject body) {
    return NeoContext.builder()
        .specName("business-partner-category").entityName("businessPartnerCategory")
        .httpMethod(method).endpointType(NeoEndpointType.CRUD).adTab(mock(Tab.class))
        .recordId("POST".equals(method) ? null : RECORD_ID)
        .requestBody(body).build();
  }

  private static JSONObject assertDuplicate(NeoResponse response) throws JSONException {
    assertNotNull(response);
    assertEquals(409, response.getHttpStatus());
    JSONObject error = response.getBody().getJSONObject("error");
    assertEquals(NeoErrorClassifier.CODE_DUPLICATE_KEY, error.getString("code"));
    assertEquals("searchKey", error.getJSONArray("fields").getString(0));
    return error;
  }
}
