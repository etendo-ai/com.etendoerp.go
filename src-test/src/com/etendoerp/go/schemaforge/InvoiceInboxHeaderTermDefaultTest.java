/*
 *************************************************************************
 * The contents of this file are subject to the Etendo License
 * (the "License"), you may not use this file except in compliance
 * with the License.
 * You may obtain a copy of the License at
 * https://github.com/etendosoftware/etendo_core/blob/main/legal/Etendo_license.txt
 * Software distributed under the License is distributed on an
 * "AS IS" basis, WITHOUT WARRANTY OF ANY KIND, either express or
 * implied. See the License for the specific language governing rights
 * and limitations under the License.
 * All portions are Copyright (C) 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 *************************************************************************
 */

package com.etendoerp.go.schemaforge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBCriteria;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.ui.Tab;
import org.openbravo.model.common.enterprise.Organization;

import com.etendoerp.go.schemaforge.data.IncomingDocument;
import com.etendoerp.go.schemaforge.data.SFEntity;
import com.etendoerp.go.schemaforge.data.SFField;
import com.etendoerp.go.schemaforge.data.SFSpec;

/**
 * The payment term the purchase invoice header shows by default, resolved for an inbox document's
 * organization (ETP-6360): it finds the header's payment term field and asks the defaults chain for
 * it, scoped to the document's organization.
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxHeaderTermDefault
 */
class InvoiceInboxHeaderTermDefaultTest {

  private MockedStatic<OBDal> dalStatic;
  private MockedStatic<OBContext> contextStatic;
  private MockedStatic<NeoServletSupport> support;
  private MockedStatic<NeoSingleFieldDefault> resolver;
  private OBDal dal;
  private IncomingDocument row;
  private SFSpec spec;
  private SFEntity entity;
  private SFField field;

  @BeforeEach
  void setUp() {
    dal = mock(OBDal.class);
    dalStatic = mockStatic(OBDal.class);
    dalStatic.when(OBDal::getInstance).thenReturn(dal);
    contextStatic = mockStatic(OBContext.class);
    contextStatic.when(OBContext::getOBContext).thenReturn(mock(OBContext.class));
    spec = mock(SFSpec.class);
    when(spec.getId()).thenReturn("SPEC1");
    entity = mock(SFEntity.class);
    when(entity.getId()).thenReturn("ENT1");
    when(entity.getADTab()).thenReturn(mock(Tab.class));
    field = mock(SFField.class);
    support = mockStatic(NeoServletSupport.class);
    support.when(() -> NeoServletSupport.findSpec("purchase-invoice")).thenReturn(spec);
    resolver = mockStatic(NeoSingleFieldDefault.class);
    Organization organization = mock(Organization.class);
    when(organization.getId()).thenReturn("ORG1");
    row = mock(IncomingDocument.class);
    when(row.getOrganization()).thenReturn(organization);
    criteria(SFEntity.class, List.of(entity));
    criteria(SFField.class, List.of(field));
  }

  @AfterEach
  void tearDown() {
    resolver.close();
    support.close();
    contextStatic.close();
    dalStatic.close();
  }

  @SuppressWarnings("unchecked")
  private <T extends org.openbravo.base.structure.BaseOBObject> void criteria(Class<T> type,
      List<T> result) {
    OBCriteria<T> criteria = mock(OBCriteria.class);
    when(criteria.add(any())).thenReturn(criteria);
    when(criteria.createAlias(any(), any())).thenReturn(criteria);
    when(criteria.list()).thenReturn(result);
    when(dal.createCriteria(type)).thenReturn(criteria);
  }

  @Test
  void answersTheIdTheHeaderDefaultsChainResolvesForTheDocumentsOrganization() throws Exception {
    resolver.when(() -> NeoSingleFieldDefault.resolve(any(), eq(field), any())).thenReturn("TERM1");

    assertEquals("TERM1", InvoiceInboxHeaderTermDefault.termId(row));

    ArgumentCaptor<NeoContext> context = ArgumentCaptor.forClass(NeoContext.class);
    resolver.verify(() -> NeoSingleFieldDefault.resolve(context.capture(), eq(field), any()));
    assertEquals("purchase-invoice", context.getValue().getSpecName());
    assertEquals("ORG1", context.getValue().getRequestBody().getString("organization"));
    assertEquals(entity, context.getValue().getSfEntity());
  }

  @Test
  void answersNothingWhenTheHeaderLeavesTheFieldEmpty() throws Exception {
    resolver.when(() -> NeoSingleFieldDefault.resolve(any(), any(), any())).thenReturn(null);

    assertNull(InvoiceInboxHeaderTermDefault.termId(row));
  }

  @Test
  void answersNothingWhenThePurchaseInvoiceSpecOrItsFieldIsNotConfigured() throws Exception {
    criteria(SFField.class, List.of());

    assertNull(InvoiceInboxHeaderTermDefault.termId(row));

    support.when(() -> NeoServletSupport.findSpec("purchase-invoice")).thenReturn(null);
    assertNull(InvoiceInboxHeaderTermDefault.termId(row));
    resolver.verify(() -> NeoSingleFieldDefault.resolve(any(), any(), any()), never());
  }

  @Test
  void aFailingResolutionAnswersNothingInsteadOfBreakingTheReview() throws Exception {
    resolver.when(() -> NeoSingleFieldDefault.resolve(any(), any(), any()))
        .thenThrow(new IllegalStateException("boom"));

    assertNull(InvoiceInboxHeaderTermDefault.termId(row));
  }

  @Test
  void aDocumentWithoutOrganizationHasNoHeaderDefault() throws Exception {
    when(row.getOrganization()).thenReturn(null);

    assertNull(InvoiceInboxHeaderTermDefault.termId(row));
    resolver.verify(() -> NeoSingleFieldDefault.resolve(any(), any(), any()), never());
  }
}
