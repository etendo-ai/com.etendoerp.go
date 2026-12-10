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
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.openbravo.base.exception.OBException;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBCriteria;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.datamodel.Table;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.ad.ui.Tab;

import com.etendoerp.go.schemaforge.NeoContext;
import com.etendoerp.go.schemaforge.NeoMessageText;
import com.etendoerp.go.schemaforge.NeoResponse;
import com.etendoerp.go.schemaforge.data.ETGOAttrDef;
import com.etendoerp.go.schemaforge.data.SFEntity;
import com.etendoerp.go.schemaforge.data.SFSpec;

/**
 * Which windows accept custom fields and how a record is tied to the window of its definition: the allowed list,
 * the header-entity check, the refusal envelopes, the header-tab window filter (fail closed on {@code @token@}) and
 * the record-outside-window refusal. The DAL is mocked; the SQL behaviour of the record lookup is covered by
 * {@code ProductAttributeValueRulesIntegrationTest}.
 *
 * @covers com.etendoerp.go.attributes.CustomFieldTargets
 */
public class CustomFieldTargetsTest {

  private static final String DEFINITION_ID = "DDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDD";
  private static final String RECORD_ID = "RRRRRRRRRRRRRRRRRRRRRRRRRRRRRRRR";
  private static final String CLIENT_ID = "CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC";

  private MockedStatic<NeoMessageText> messages;

  @Before
  public void stubMessages() {
    messages = mockStatic(NeoMessageText.class);
    messages.when(() -> NeoMessageText.text(any(String.class))).thenAnswer(i -> i.getArgument(0));
  }

  @After
  public void closeMessages() {
    messages.close();
  }

  private static OBException thrown(Runnable action) {
    try {
      action.run();
    } catch (OBException e) {
      return e;
    }
    throw new AssertionError("expected an OBException");
  }

  private static NeoContext context(String spec, String entity) {
    return NeoContext.builder().specName(spec).entityName(entity).httpMethod("GET").build();
  }

  private static SFSpec spec(String name) {
    SFSpec spec = mock(SFSpec.class);
    when(spec.getName()).thenReturn(name);
    return spec;
  }

  private static Tab tab(String where) {
    Tab tab = mock(Tab.class);
    when(tab.getHqlwhereclause()).thenReturn(where);
    return tab;
  }

  // --- the allowed list -----------------------------------------------------------------------

  @Test
  public void aSpecIsAllowedOnlyWhenItIsInTheExplicitList() {
    assertTrue(CustomFieldTargets.isAllowed("sales-order"));
    assertTrue(CustomFieldTargets.isAllowed("purchase-order"));
    assertTrue(CustomFieldTargets.isAllowed("product"));
    assertFalse(CustomFieldTargets.isAllowed("bank-statement"));
    assertFalse(CustomFieldTargets.isAllowed("attribute-definition"));
    assertFalse(CustomFieldTargets.isAllowed(""));
    assertFalse(CustomFieldTargets.isAllowed((String) null));
  }

  @Test
  public void aSpecEntityIsAllowedByItsName() {
    assertTrue(CustomFieldTargets.isAllowed(spec("sales-quotation")));
    assertFalse(CustomFieldTargets.isAllowed(spec("bank-statement")));
    assertFalse(CustomFieldTargets.isAllowed((SFSpec) null));
  }

  @Test
  public void everyAllowedSpecIsListedInMenuOrder() {
    List<String> specs = new java.util.ArrayList<>();
    CustomFieldTargets.allowedSpecs().forEach(specs::add);

    assertEquals(CustomFieldTargets.HEADER_ENTITY_BY_SPEC.size(), specs.size());
    assertEquals("contacts", specs.get(0));
    assertTrue(specs.contains("sales-order") && specs.contains("purchase-order"));
  }

  // --- the header request ---------------------------------------------------------------------

  @Test
  public void theHeaderEntityOfAnAllowedWindowIsAHeaderRequest() {
    assertTrue(CustomFieldTargets.isHeaderRequest(context("sales-order", "header")));
    assertTrue(CustomFieldTargets.isHeaderRequest(context("purchase-order", "header")));
    assertTrue(CustomFieldTargets.isHeaderRequest(context("product", "product")));
    assertTrue(CustomFieldTargets.isHeaderRequest(context("sales-quotation", "quotation")));
  }

  @Test
  public void aChildEntityOrAWrongEntityIsNotAHeaderRequest() {
    assertFalse(CustomFieldTargets.isHeaderRequest(context("sales-order", "lines")));
    assertFalse(CustomFieldTargets.isHeaderRequest(context("product", "header")));
    assertFalse(CustomFieldTargets.isHeaderRequest(context("sales-order", null)));
  }

  @Test
  public void aNullContextOrANonAllowedSpecIsNotAHeaderRequest() {
    assertFalse(CustomFieldTargets.isHeaderRequest(null));
    assertFalse(CustomFieldTargets.isHeaderRequest(context("bank-statement", "header")));
    assertFalse(CustomFieldTargets.isHeaderRequest(context(null, "header")));
  }

  @Test
  public void refusalUnlessHeaderRequestIsNullForAHeaderAndA400Otherwise() throws Exception {
    assertNull(CustomFieldTargets.refusalUnlessHeaderRequest(context("sales-order", "header")));

    NeoResponse refusal = CustomFieldTargets.refusalUnlessHeaderRequest(context("sales-order", "lines"));

    assertNotNull(refusal);
    assertEquals(400, refusal.getHttpStatus());
  }

  @Test
  public void windowNotAllowedCarriesTheStatusTheCodeAndTheMessageKey() throws Exception {
    NeoResponse response = CustomFieldTargets.windowNotAllowed(422);

    assertEquals(422, response.getHttpStatus());
    assertEquals("custom_fields_window_not_allowed",
        response.getBody().getJSONObject("error").getString("code"));
    assertEquals("ETGO_CustomFieldsWindowNotAllowed",
        response.getBody().getJSONObject("error").getJSONArray("messageKeys").getString(0));
  }

  // --- the window filter ----------------------------------------------------------------------

  @Test
  public void aWindowWithoutAWhereClauseOwnsEveryRowOfItsTable() {
    assertNull(CustomFieldTargets.windowFilter(tab(null)));
    assertNull(CustomFieldTargets.windowFilter(tab("")));
    assertNull(CustomFieldTargets.windowFilter(tab("   ")));
    assertNull(CustomFieldTargets.windowFilter((Tab) null));
  }

  @Test
  public void aPlainWhereClauseIsTheWindowFilterVerbatim() {
    assertEquals("e.salesTransaction = true", CustomFieldTargets.windowFilter(tab("e.salesTransaction = true")));
  }

  @Test
  public void aClauseWithATokenFailsClosed() {
    OBException e = thrown(
        () -> CustomFieldTargets.windowFilter(tab("e.organization.id = '@AD_Org_ID@'")));

    assertTrue(e.getMessage(), e.getMessage().contains("cannot be applied"));
  }

  // --- the record outside the window ----------------------------------------------------------

  /** Mocks the DAL for a definition whose spec header tab has the given where clause. */
  private static final class Fixture {
    final OBDal dal = mock(OBDal.class);
    final ETGOAttrDef definition = mock(ETGOAttrDef.class);
    final Table table = mock(Table.class);
    final SFEntity header = mock(SFEntity.class);

    @SuppressWarnings("unchecked")
    Fixture(String specName, String where) {
      Client client = mock(Client.class);
      when(client.getId()).thenReturn(CLIENT_ID);
      SFSpec spec = spec(specName);
      when(definition.getClient()).thenReturn(client);
      when(definition.getSpec()).thenReturn(spec);
      when(definition.getTable()).thenReturn(table);
      Tab tab = tab(where);
      Table headerTable = mock(Table.class);
      when(tab.getTable()).thenReturn(headerTable);
      when(header.getADTab()).thenReturn(tab);
      OBCriteria<SFEntity> criteria = mock(OBCriteria.class, RETURNS_SELF);
      when(criteria.uniqueResult()).thenReturn(header);
      when(dal.createCriteria(SFEntity.class)).thenReturn(criteria);
      when(dal.get(ETGOAttrDef.class, DEFINITION_ID)).thenReturn(definition);
    }
  }

  @Test
  public void blankIdsAreLeftToTheDefaultHandling() {
    try (MockedStatic<OBDal> dal = mockStatic(OBDal.class)) {
      assertNull(CustomFieldTargets.refusalIfRecordOutsideWindow(null, RECORD_ID));
      assertNull(CustomFieldTargets.refusalIfRecordOutsideWindow(DEFINITION_ID, ""));
      assertNull(CustomFieldTargets.refusalIfRecordOutsideWindow("  ", null));

      dal.verifyNoInteractions();
    }
  }

  @Test
  public void anUnknownDefinitionIsLeftToTheDefaultHandling() {
    OBDal dal = mock(OBDal.class);
    when(dal.get(ETGOAttrDef.class, DEFINITION_ID)).thenReturn(null);

    try (MockedStatic<OBDal> dalStatic = mockStatic(OBDal.class);
        MockedStatic<AttributeTargetResolver> resolver = mockStatic(AttributeTargetResolver.class)) {
      dalStatic.when(OBDal::getInstance).thenReturn(dal);

      assertNull(CustomFieldTargets.refusalIfRecordOutsideWindow(DEFINITION_ID, RECORD_ID));

      resolver.verifyNoInteractions();
    }
  }

  @Test
  public void aRecordInTheWindowOfTheDefinitionIsAccepted() {
    Fixture f = new Fixture("sales-order", "e.salesTransaction = true");

    try (MockedStatic<OBDal> dalStatic = mockStatic(OBDal.class);
        MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<AttributeTargetResolver> resolver = mockStatic(AttributeTargetResolver.class)) {
      dalStatic.when(OBDal::getInstance).thenReturn(f.dal);
      resolver.when(AttributeTargetResolver::readableOrganizations).thenReturn(List.of("O"));
      resolver.when(() -> AttributeTargetResolver.findTargetRecord(any(), any(), any(), any(), any()))
          .thenReturn(mock(BaseOBObject.class));

      assertNull(CustomFieldTargets.refusalIfRecordOutsideWindow(DEFINITION_ID, RECORD_ID));

      resolver.verify(() -> AttributeTargetResolver.findTargetRecord(eq(f.table), eq(RECORD_ID), eq(CLIENT_ID),
          eq(List.of("O")), eq("e.salesTransaction = true")));
    }
  }

  /**
   * Repro (ETP-6588): the session runs with {@code FlushMode.COMMIT}, so a record created earlier in the same
   * transaction (a NEO batch that creates the record, then its values) was invisible to the HQL lookup and its value
   * was refused as outside the window. Pending writes must be flushed before the lookup.
   */
  @Test
  public void pendingWritesAreFlushedBeforeTheRecordIsLookedUp() {
    Fixture f = new Fixture("sales-order", "e.salesTransaction = true");

    try (MockedStatic<OBDal> dalStatic = mockStatic(OBDal.class);
        MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<AttributeTargetResolver> resolver = mockStatic(AttributeTargetResolver.class)) {
      dalStatic.when(OBDal::getInstance).thenReturn(f.dal);
      resolver.when(AttributeTargetResolver::readableOrganizations).thenReturn(List.of("O"));
      resolver.when(() -> AttributeTargetResolver.findTargetRecord(any(), any(), any(), any(), any()))
          .thenAnswer(invocation -> {
            verify(f.dal).flush();
            return mock(BaseOBObject.class);
          });

      assertNull(CustomFieldTargets.refusalIfRecordOutsideWindow(DEFINITION_ID, RECORD_ID));
    }
  }

  @Test
  public void aRecordOutsideTheWindowOfTheDefinitionIsRefusedWith422() throws Exception {
    Fixture f = new Fixture("sales-order", "e.salesTransaction = true");

    try (MockedStatic<OBDal> dalStatic = mockStatic(OBDal.class);
        MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<AttributeTargetResolver> resolver = mockStatic(AttributeTargetResolver.class)) {
      dalStatic.when(OBDal::getInstance).thenReturn(f.dal);
      resolver.when(AttributeTargetResolver::readableOrganizations).thenReturn(List.of("O"));
      resolver.when(() -> AttributeTargetResolver.findTargetRecord(any(), any(), any(), any(), any())).thenReturn(null);

      NeoResponse refusal = CustomFieldTargets.refusalIfRecordOutsideWindow(DEFINITION_ID, RECORD_ID);

      assertNotNull(refusal);
      assertEquals(422, refusal.getHttpStatus());
      assertEquals("custom_field_record_outside_window",
          refusal.getBody().getJSONObject("error").getString("code"));
      assertEquals("ETGO_CustomFieldsRecordOutsideWindow",
          refusal.getBody().getJSONObject("error").getJSONArray("messageKeys").getString(0));
    }
  }

  @Test
  public void aWindowWithATokenFilterFailsClosedInsteadOfAcceptingTheRecord() {
    Fixture f = new Fixture("sales-order", "e.organization.id = '@AD_Org_ID@'");

    try (MockedStatic<OBDal> dalStatic = mockStatic(OBDal.class);
        MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<AttributeTargetResolver> resolver = mockStatic(AttributeTargetResolver.class)) {
      dalStatic.when(OBDal::getInstance).thenReturn(f.dal);
      resolver.when(AttributeTargetResolver::readableOrganizations).thenReturn(List.of("O"));

      thrown(
          () -> CustomFieldTargets.refusalIfRecordOutsideWindow(DEFINITION_ID, RECORD_ID));

      resolver.verify(() -> AttributeTargetResolver.findTargetRecord(any(), any(), any(), any(), any()), never());
    }
  }

  @Test
  public void aDefinitionOfANonAllowedSpecHasNoHeaderSoTheWindowFilterFails() {
    Fixture f = new Fixture("bank-statement", null);

    try (MockedStatic<OBDal> dalStatic = mockStatic(OBDal.class);
        MockedStatic<OBContext> ctx = mockStatic(OBContext.class);
        MockedStatic<AttributeTargetResolver> resolver = mockStatic(AttributeTargetResolver.class)) {
      dalStatic.when(OBDal::getInstance).thenReturn(f.dal);
      resolver.when(AttributeTargetResolver::readableOrganizations).thenReturn(List.of("O"));

      thrown(
          () -> CustomFieldTargets.refusalIfRecordOutsideWindow(DEFINITION_ID, RECORD_ID));
    }
  }

  // --- the lock rule of each window ----------------------------------------------------------------

  private static java.util.Set<String> windowsLockedBy(CustomFieldLock lock) {
    java.util.Set<String> result = new java.util.TreeSet<>();
    for (String spec : CustomFieldTargets.allowedSpecs()) {
      if (CustomFieldTargets.lock(spec) == lock) {
        result.add(spec);
      }
    }
    return result;
  }

  @Test
  public void everyAllowedWindowDeclaresItsLockRule() throws Exception {
    java.lang.reflect.Field declared = CustomFieldTargets.class.getDeclaredField("LOCK_BY_SPEC");
    declared.setAccessible(true);

    assertEquals("a window cannot be allowed without a declared rule",
        new java.util.TreeSet<>(CustomFieldTargets.HEADER_ENTITY_BY_SPEC.keySet()),
        new java.util.TreeSet<>(((java.util.Map<?, ?>) declared.get(null)).keySet()));
  }

  @Test
  public void documentsLockOnDocStatus() {
    assertEquals(new java.util.TreeSet<>(java.util.List.of("goods-receipt", "goods-shipment", "purchase-invoice",
        "purchase-order", "return-from-customer", "return-material-receipt", "return-to-vendor",
        "return-to-vendor-shipment", "sales-invoice", "sales-order", "sales-quotation")),
        windowsLockedBy(CustomFieldLock.DOCUMENT));
  }

  @Test
  public void documentsWithoutADocStatusLockOnProcessedOnly() {
    assertEquals(new java.util.TreeSet<>(java.util.List.of("goods-movements", "internal-consumption",
        "payment-in", "payment-out", "physical-inventory")), windowsLockedBy(CustomFieldLock.PROCESSED));
  }

  @Test
  public void mastersAssetsAndProjectsAreNeverLocked() {
    assertEquals(new java.util.TreeSet<>(java.util.List.of("asset-group", "assets", "business-partner-category",
        "contacts", "cost-center", "financial-account", "payment-term", "price-list", "product",
        "product-category", "service-project", "warehouse")), windowsLockedBy(CustomFieldLock.NONE));
  }

  @Test
  public void everyAllowedWindowIsInExactlyOneGroup() {
    int grouped = windowsLockedBy(CustomFieldLock.DOCUMENT).size() + windowsLockedBy(CustomFieldLock.PROCESSED).size()
        + windowsLockedBy(CustomFieldLock.NONE).size();

    assertEquals(CustomFieldTargets.HEADER_ENTITY_BY_SPEC.size(), grouped);
  }

  @Test
  public void aWindowOutsideTheAllowlistOrNoWindowGetsTheStrictestRule() {
    assertEquals(CustomFieldLock.DOCUMENT, CustomFieldTargets.lock("bank-statement"));
    assertEquals(CustomFieldLock.DOCUMENT, CustomFieldTargets.lock(""));
    assertEquals(CustomFieldLock.DOCUMENT, CustomFieldTargets.lock(null));
  }
}
