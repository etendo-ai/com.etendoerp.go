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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.dal.service.OBQuery;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.ad.ui.Tab;
import org.openbravo.model.common.businesspartner.Category;

import com.etendoerp.go.schemaforge.handlers.BusinessPartnerCategoryHandler;

/**
 * A contact category search key that already exists is refused before the write.
 *
 * @covers com.etendoerp.go.schemaforge.ContactCategorySearchKeyRule
 */
class ContactCategorySearchKeyRuleTest {

  @Test
  @SuppressWarnings("unchecked")
  void createWithAnExistingSearchKeyIsRefused() throws Exception {
    Client client = mock(Client.class);
    when(client.getId()).thenReturn("CLIENT");
    OBContext context = mock(OBContext.class);
    when(context.getCurrentClient()).thenReturn(client);
    Category existing = mock(Category.class);
    when(existing.getId()).thenReturn("CAT");
    when(existing.isActive()).thenReturn(true);
    OBQuery<Category> query = mock(OBQuery.class);
    when(query.uniqueResult()).thenReturn(existing);
    OBDal dal = mock(OBDal.class);
    when(dal.createQuery(eq(Category.class), anyString())).thenReturn(query);

    try (MockedStatic<OBContext> obContext = mockStatic(OBContext.class);
        MockedStatic<OBDal> obDal = mockStatic(OBDal.class);
        MockedStatic<NeoMandatoryDefaultsService> defaults =
            mockStatic(NeoMandatoryDefaultsService.class)) {
      obContext.when(OBContext::getOBContext).thenReturn(context);
      obDal.when(OBDal::getInstance).thenReturn(dal);
      defaults.when(() -> NeoMandatoryDefaultsService.injectMandatoryDefaults(any(), any(), any(),
          any(), eq(false))).thenAnswer(invocation -> {
            invocation.getArgument(0, JSONObject.class).put("organization", "ORG");
            return null;
          });

      NeoResponse response = new BusinessPartnerCategoryHandler().handle(NeoContext.builder()
          .specName("business-partner-category").entityName("businessPartnerCategory")
          .httpMethod("POST").endpointType(NeoEndpointType.CRUD).adTab(mock(Tab.class))
          .requestBody(new JSONObject().put("searchKey", "CLI").put("name", "Clientes")).build());

      assertNotNull(response);
      assertEquals(409, response.getHttpStatus());
      JSONObject error = response.getBody().getJSONObject("error");
      assertEquals(NeoErrorClassifier.CODE_DUPLICATE_KEY, error.getString("code"));
      assertEquals("searchKey", error.getJSONArray("fields").getString(0));
    }
  }
}
