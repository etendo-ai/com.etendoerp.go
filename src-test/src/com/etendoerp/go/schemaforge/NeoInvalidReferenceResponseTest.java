/*
 * *************************************************************************
 * The contents of this file are subject to the Etendo License
 * (the "License"), you may not use this file except in compliance with
 * the License.
 * You may obtain a copy of the License at
 * https://github.com/etendosoftware/etendo_core/blob/main/legal/Etendo_license.txt
 * Software distributed under the License  is  distributed  on  an  "AS IS"
 * basis, WITHOUT WARRANTY OF ANY KIND, either express or implied. See the
 * License for the specific language governing rights and limitations under
 * the License.
 * All portions are Copyright © 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */

package com.etendoerp.go.schemaforge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.codehaus.jettison.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.openbravo.base.exception.OBSecurityException;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.common.businesspartner.BusinessPartner;
import org.openbravo.model.common.enterprise.Organization;

/**
 * Unit tests for {@link NeoInvalidReferenceResponse} (ETP-6510): a verified refusal carries the
 * message keys the app translates, plus the refused record's name when it can be read.
 *
 * @covers com.etendoerp.go.schemaforge.NeoInvalidReferenceResponse
 */
public class NeoInvalidReferenceResponseTest {

  private static final String ENTITY = "BusinessPartner";
  private static final String ID = "BP1";
  private static final String KEYS =
      "[\"ETGO_ReferenceNotOffered\",\"ETGO_ReferenceNotOfferedUnnamed\"]";

  private MockedStatic<OBDal> obDalStatic;
  private OBDal dal;

  @Before
  public void setUp() {
    dal = mock(OBDal.class);
    obDalStatic = mockStatic(OBDal.class);
    obDalStatic.when(OBDal::getInstance).thenReturn(dal);
  }

  @After
  public void tearDown() {
    obDalStatic.close();
  }

  @Test
  public void verifiedRefusalNamesTheRecord() throws Exception {
    recordIdentifiedAs("Acme");

    JSONObject body = build(refusal(true));

    assertEquals(KEYS, String.valueOf(body.opt("messageKeys")));
    assertEquals("{\"name\":\"Acme\"}", String.valueOf(body.opt("messageParams")));
  }

  @Test
  public void missingRecordIsLeftUnnamed() throws Exception {
    assertUnnamed();
  }

  @Test
  public void unreadableRecordIsLeftUnnamed() throws Exception {
    when(dal.get(ENTITY, ID)).thenThrow(new OBSecurityException("not readable"));
    assertUnnamed();
  }

  @Test
  public void blankIdentifierIsLeftUnnamed() throws Exception {
    recordIdentifiedAs(" ");
    assertUnnamed();
  }

  @Test
  public void identifierEqualToTheIdIsLeftUnnamed() throws Exception {
    recordIdentifiedAs(ID);
    assertUnnamed();
  }

  /** NEO runs in admin mode, which skips the organization check: the name must not leak through it. */
  @Test
  public void recordOfAnUnreadableOrganizationIsLeftUnnamed() throws Exception {
    partnerOfOrganization("ORG2");
    try (MockedStatic<OBContext> contexts = readableOrganizations("0", "ORG1")) {
      assertUnnamed();
    }
  }

  @Test
  public void recordOfAReadableOrganizationIsNamed() throws Exception {
    partnerOfOrganization("ORG1");
    try (MockedStatic<OBContext> contexts = readableOrganizations("0", "ORG1")) {
      assertEquals("{\"name\":\"Acme\"}", String.valueOf(build(refusal(true)).opt("messageParams")));
    }
  }

  @Test
  public void unverifiedRefusalHasNoMessageKeysAndDoesNotReadTheRecord() throws Exception {
    for (var refused : new NeoReferenceSelectorValidation.RefusedReference[] {
        refusal(false),
        new NeoReferenceSelectorValidation.RefusedReference("businessPartner", ENTITY, ID, false,
            "own detail") }) {
      JSONObject body = build(refused);

      assertFalse(body.has("messageKeys"));
      assertFalse(body.has("messageParams"));
    }
    verify(dal, never()).get(anyString(), any());
  }

  private void assertUnnamed() throws Exception {
    JSONObject body = build(refusal(true));

    assertEquals(KEYS, String.valueOf(body.opt("messageKeys")));
    assertFalse(body.has("messageParams"));
  }

  private void recordIdentifiedAs(String identifier) {
    BaseOBObject target = mock(BaseOBObject.class);
    when(target.getIdentifier()).thenReturn(identifier);
    when(dal.get(ENTITY, ID)).thenReturn(target);
  }

  private void partnerOfOrganization(String orgId) {
    Organization organization = mock(Organization.class);
    when(organization.getId()).thenReturn(orgId);
    BusinessPartner partner = mock(BusinessPartner.class);
    when(partner.getIdentifier()).thenReturn("Acme");
    when(partner.getOrganization()).thenReturn(organization);
    when(dal.get(ENTITY, ID)).thenReturn(partner);
  }

  private static MockedStatic<OBContext> readableOrganizations(String... ids) {
    OBContext context = mock(OBContext.class);
    when(context.getReadableOrganizations()).thenReturn(ids);
    MockedStatic<OBContext> contexts = mockStatic(OBContext.class);
    contexts.when(OBContext::getOBContext).thenReturn(context);
    return contexts;
  }

  private static NeoReferenceSelectorValidation.RefusedReference refusal(boolean verified) {
    return new NeoReferenceSelectorValidation.RefusedReference("businessPartner", ENTITY, ID,
        verified);
  }

  /** Builds the response and checks what every refusal keeps, whatever its message keys. */
  private static JSONObject build(NeoReferenceSelectorValidation.RefusedReference refused)
      throws Exception {
    NeoResponse response = NeoInvalidReferenceResponse.build(refused);
    JSONObject body = response.getBody();

    assertEquals(422, response.getHttpStatus());
    assertEquals("REFERENCE_NOT_ALLOWED", body.getString("error"));
    assertEquals(refused.detail(), body.getString("detail"));
    assertEquals("businessPartner", body.getString("field"));
    assertEquals(ID, body.getString("value"));
    return body;
  }
}
