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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.when;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.mockito.junit.MockitoJUnitRunner;
import org.openbravo.base.model.Entity;
import org.openbravo.base.model.ModelProvider;
import org.openbravo.base.model.Property;
import org.openbravo.base.provider.OBProvider;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.client.kernel.KernelUtils;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.datamodel.Column;
import org.openbravo.model.ad.datamodel.Table;
import org.openbravo.model.ad.domain.Validation;
import org.openbravo.model.ad.ui.AuxiliaryInput;
import org.openbravo.model.ad.ui.Tab;
import org.openbravo.model.ad.ui.Window;
import org.openbravo.service.json.DataResolvingMode;
import org.openbravo.service.json.DataToJsonConverter;

import com.etendoerp.go.schemaforge.data.SFEntity;
import com.etendoerp.go.schemaforge.util.NeoHandlerLookup;

/**
 * Unit tests for {@link NeoReferenceSelectorValidation} (ETP-6176): a reference a write sets is
 * accepted only when the app's selector offers it, judged against the merged record.
 *
 * <p>The written entity is an {@code Order} whose {@code partnerAddress} depends on its
 * {@code businessPartner} (the contact/order address must belong to that partner).
 *
 * @covers com.etendoerp.go.schemaforge.NeoReferenceSelectorValidation
 * @covers com.etendoerp.go.schemaforge.NeoCustomizedSelectorCheck
 */
@RunWith(MockitoJUnitRunner.Silent.class)
public class NeoReferenceSelectorValidationTest {

  private static final String ADDRESS = "partnerAddress";
  private static final String PARTNER = "businessPartner";
  private static final String ADDRESS_ID = "ADDR-1";
  private static final String PARTNER_ID = "BP-1";
  private static final String ADDRESS_COLUMN = "C_BPartner_Location_ID";
  private static final String ORDER_ID = "ORD-1";
  private static final String DESCRIPTION = "description";

  private MockedStatic<ModelProvider> modelProviderStatic;
  private MockedStatic<OBDal> obDalStatic;
  private MockedStatic<OBContext> obContextStatic;
  private MockedStatic<NeoSelectorService> selectorStatic;

  private Entity order;
  private Tab tab;
  private OBDal dal;

  @Before
  public void setUp() {
    modelProviderStatic = mockStatic(ModelProvider.class);
    obDalStatic = mockStatic(OBDal.class);
    obContextStatic = mockStatic(OBContext.class);
    selectorStatic = mockStatic(NeoSelectorService.class);

    order = mock(Entity.class);
    Entity location = mock(Entity.class);
    Entity partner = mock(Entity.class);
    Property address = reference(ADDRESS_COLUMN, location, ADDRESS);
    Property bp = reference("C_BPartner_ID", partner, PARTNER);
    when(order.getProperty(ADDRESS, false)).thenReturn(address);
    when(order.getProperty(PARTNER, false)).thenReturn(bp);
    when(order.getProperties()).thenReturn(Arrays.asList(bp, address));
    when(location.getName()).thenReturn("BusinessPartnerLocation");

    ModelProvider modelProvider = mock(ModelProvider.class);
    modelProviderStatic.when(ModelProvider::getInstance).thenReturn(modelProvider);
    Table table = mock(Table.class);
    when(table.getId()).thenReturn("T-ORDER");
    List<Column> columns = Arrays.asList(column(ADDRESS_COLUMN),
        column("C_BPartner_ID"));
    when(table.getADColumnList()).thenReturn(columns);
    tab = mock(Tab.class);
    when(tab.getTable()).thenReturn(table);
    when(modelProvider.getEntityByTableId("T-ORDER")).thenReturn(order);

    obContextStatic.when(OBContext::getOBContext).thenReturn(mock(OBContext.class));
    dal = mock(OBDal.class);
    obDalStatic.when(OBDal::getInstance).thenReturn(dal);
  }

  @After
  public void tearDown() {
    modelProviderStatic.close();
    obDalStatic.close();
    obContextStatic.close();
    selectorStatic.close();
    Mockito.framework().clearInlineMocks();
  }

  /** An address the selector does not offer for the partner is refused. */
  @Test
  public void testRefusesAReferenceTheSelectorDoesNotOffer() throws Exception {
    offers(Boolean.TRUE);
    selectorStatic.when(() -> NeoSelectorService.offersValue(any(), any(Column.class), eq(ADDRESS),
        anyString(), any())).thenReturn(Optional.of(Boolean.FALSE));

    NeoReferenceSelectorValidation.RefusedReference refused = check(
        new JSONObject().put(PARTNER, PARTNER_ID).put(ADDRESS, ADDRESS_ID));

    assertEquals(ADDRESS, refused.fieldName());
    assertEquals("BusinessPartnerLocation", refused.targetEntityName());
    assertEquals(ADDRESS_ID, refused.value());
    assertTrue(refused.isVerified());
  }

  /** A reference the selector offers is accepted. */
  @Test
  public void testAcceptsAReferenceTheSelectorOffers() throws Exception {
    offers(Boolean.TRUE);

    assertNull(check(new JSONObject().put(ADDRESS, ADDRESS_ID)));
  }

  /** A selector that cannot answer refuses the write: fail closed. */
  @Test
  public void testFailsClosedWhenTheSelectorCannotAnswer() throws Exception {
    offers(null);

    NeoReferenceSelectorValidation.RefusedReference refused = check(
        new JSONObject().put(ADDRESS, ADDRESS_ID));

    assertEquals(ADDRESS, refused.fieldName());
    assertEquals(ADDRESS_ID, refused.value());
    assertFalse(refused.isVerified());
  }

  /** A selector that throws refuses the write too. */
  @Test
  public void testFailsClosedWhenTheSelectorThrows() throws Exception {
    selectorStatic.when(() -> NeoSelectorService.offersValue(any(), any(Column.class), anyString(),
        anyString(), any())).thenThrow(new IllegalStateException("boom"));

    NeoReferenceSelectorValidation.RefusedReference refused = check(
        new JSONObject().put(ADDRESS, ADDRESS_ID));

    assertEquals(ADDRESS, refused.fieldName());
    assertFalse(refused.isVerified());
  }

  /** Changing the controlling field re-validates the stored dependent reference. */
  @Test
  public void testChangingTheControllingFieldRevalidatesTheStoredDependent() throws Exception {
    BaseOBObject stored = storedOrder();
    BaseOBObject oldPartner = mock(BaseOBObject.class);
    when(oldPartner.getId()).thenReturn("BP-OLD");
    when(stored.get(PARTNER)).thenReturn(oldPartner);
    Validation rule = validation(
        "C_BPartner_Location.C_BPartner_ID=@C_BPartner_ID@");
    when(columnOf(ADDRESS_COLUMN).getValidation()).thenReturn(rule);
    offers(Boolean.TRUE);
    selectorStatic.when(() -> NeoSelectorService.offersValue(any(), any(Column.class), eq(ADDRESS),
        anyString(), any())).thenReturn(Optional.of(Boolean.FALSE));

    NeoReferenceSelectorValidation.RefusedReference refused = NeoReferenceSelectorValidation
        .findRefusedReference(null, tab, ORDER_ID, null, new JSONObject().put(PARTNER, PARTNER_ID));

    assertEquals(ADDRESS, refused.fieldName());
    assertEquals(ADDRESS_ID, refused.value());
  }

  /** An update that changes nothing the dependent reads leaves it alone. */
  @Test
  public void testUnrelatedChangeDoesNotRevalidateTheStoredDependent() throws Exception {
    BaseOBObject stored = storedOrder();
    when(stored.get(DESCRIPTION)).thenReturn("old");
    Validation rule = validation(
        "C_BPartner_Location.C_BPartner_ID=@C_BPartner_ID@");
    when(columnOf(ADDRESS_COLUMN).getValidation()).thenReturn(rule);
    when(order.getProperty(DESCRIPTION, false)).thenReturn(mock(Property.class));
    offers(Boolean.FALSE);

    assertNull(NeoReferenceSelectorValidation.findRefusedReference(null, tab, ORDER_ID, null,
        new JSONObject().put(DESCRIPTION, "new")));
  }

  /** The selector is asked with the other values of the request as its context. */
  @Test
  public void testSelectorGetsTheMergedRecordAsContext() throws Exception {
    offers(Boolean.TRUE);

    check(new JSONObject().put(PARTNER, PARTNER_ID).put(ADDRESS, ADDRESS_ID));

    ArgumentCaptor<Map<String, String>> context = ArgumentCaptor.forClass(Map.class);
    selectorStatic.verify(() -> NeoSelectorService.offersValue(any(), any(Column.class),
        eq(ADDRESS), eq(ADDRESS_ID), context.capture()));
    assertEquals(PARTNER_ID, context.getValue().get("C_BPartner_ID"));
    assertEquals(PARTNER_ID, context.getValue().get(PARTNER));
  }

  /** A "not set" sentinel names no record, so no selector is asked. */
  @Test
  public void testIgnoresValuesThatAreNotReferences() throws Exception {
    assertNull(check(new JSONObject().put(ADDRESS, "0")));

    selectorStatic.verify(() -> NeoSelectorService.offersValue(any(), any(), anyString(),
        anyString(), any()), never());
  }

  /** An update that sets the value the record already has is not re-validated. */
  @Test
  public void testUnchangedReferenceIsNotRevalidated() throws Exception {
    storedOrder();
    offers(Boolean.FALSE);

    assertNull(NeoReferenceSelectorValidation.findRefusedReference(null, tab, ORDER_ID, null,
        new JSONObject().put(ADDRESS, ADDRESS_ID)));
  }

  /**
   * ETP-6365: when the entity's customization answers for a field whose picker is its own (a
   * document header's currency, listed by {@code currencyOptions}), its answer replaces the
   * generic selector's; when it defers ({@code Optional.empty()}), the generic selector decides.
   */
  @Test
  public void testCustomizationAnswerReplacesTheGenericSelector() throws Exception {
    Object[][] cases = {
        // name, customization answer, generic selector answer, expected refused
        { "customization offers what the generic selector refuses", Boolean.TRUE, Boolean.FALSE,
            false },
        { "customization refuses what the generic selector offers", Boolean.FALSE, Boolean.TRUE,
            true },
        { "customization defers, generic selector refuses", null, Boolean.FALSE, true },
        { "customization defers, generic selector offers", null, Boolean.TRUE, false },
    };
    SFEntity sfEntity =
        mock(SFEntity.class);
    for (Object[] c : cases) {
      String name = (String) c[0];
      Optional<Boolean> customizationAnswer =
          Optional.ofNullable((Boolean) c[1]);
      NeoHandler customization = mock(NeoHandler.class);
      when(customization.offersReference(eq(ADDRESS), eq(ADDRESS_ID), any()))
          .thenReturn(customizationAnswer);
      offers((Boolean) c[2]);

      NeoReferenceSelectorValidation.RefusedReference refused;
      try (MockedStatic<NeoHandlerLookup> lookup =
          mockStatic(NeoHandlerLookup.class)) {
        lookup.when(() -> NeoHandlerLookup
            .forEntityQuietly(sfEntity)).thenReturn(customization);
        refused = NeoReferenceSelectorValidation.findRefusedReference(sfEntity, tab, null, null,
            new JSONObject().put(ADDRESS, ADDRESS_ID));
      }

      assertEquals(name, Boolean.TRUE.equals(c[3]), refused != null);
      if (refused != null) {
        assertEquals(name, ADDRESS, refused.fieldName());
        assertTrue(name, refused.isVerified());
      }
    }
  }

  /**
   * A line created with its header in the link-to-parent field and no {@code parentId} is judged
   * with the header's fields: a storage bin reads the receipt's warehouse (ETP-6381).
   */
  @Test
  public void testLineWithoutParentIdTakesTheHeaderFromItsLinkColumn() throws Exception {
    try (LineFixture line = new LineFixture()) {
      offers(Boolean.TRUE);

      assertNull(NeoReferenceSelectorValidation.findRefusedReference(null, line.tab, null, null,
          new JSONObject().put(LineFixture.LINK, LineFixture.HEADER_ID)
              .put(LineFixture.BIN, LineFixture.BIN_ID)));

      Map<String, String> context = contextFor(LineFixture.BIN);
      assertEquals(LineFixture.WAREHOUSE_ID, context.get("M_Warehouse_ID"));
      assertEquals(LineFixture.HEADER_ID, context.get("M_InOut_ID"));
    }
  }

  /**
   * ETP-6470: the link to the parent is the record the user stands on, not a picker choice, so its
   * selector is never asked — an address created under a vendor-only partner from the sales-side
   * Business Partner window was refused by a selector that filters partners by window direction.
   */
  @Test
  public void testTheLinkToTheParentIsNotJudgedByItsSelector() throws Exception {
    try (LineFixture line = new LineFixture()) {
      offers(Boolean.TRUE);
      notOffered(LineFixture.LINK);

      assertNull(NeoReferenceSelectorValidation.findRefusedReference(null, line.tab, null, null,
          new JSONObject().put(LineFixture.LINK, LineFixture.HEADER_ID)
              .put(LineFixture.BIN, LineFixture.BIN_ID)));
      assertNull(NeoReferenceSelectorValidation.findRefusedReference(null, line.tab, null,
          LineFixture.HEADER_ID, new JSONObject().put(LineFixture.LINK, LineFixture.HEADER_ID)));

      selectorStatic.verify(() -> NeoSelectorService.offersValue(any(), any(Column.class),
          eq(LineFixture.LINK), anyString(), any()), never());
      assertEquals(LineFixture.HEADER_ID, contextFor(LineFixture.BIN).get("M_InOut_ID"));
    }
  }

  /** ETP-6470: the exemption is the link alone — another reference not offered is refused. */
  @Test
  public void testANonLinkReferenceUnderAnExemptLinkIsStillRefused() throws Exception {
    try (LineFixture line = new LineFixture()) {
      offers(Boolean.FALSE);

      NeoReferenceSelectorValidation.RefusedReference refused = NeoReferenceSelectorValidation
          .findRefusedReference(null, line.tab, null, null,
              new JSONObject().put(LineFixture.LINK, LineFixture.HEADER_ID)
                  .put(LineFixture.BIN, LineFixture.BIN_ID));

      assertEquals(LineFixture.BIN, refused.fieldName());
      assertEquals(LineFixture.BIN_ID, refused.value());
      assertTrue(refused.isVerified());
    }
  }

  /** ETP-6470: the exemption does not weaken the two-parents check, whatever the selectors say. */
  @Test
  public void testParentIdDisagreeingWithAnExemptLinkIsStillRefused() throws Exception {
    try (LineFixture line = new LineFixture()) {
      offers(Boolean.TRUE);
      notOffered(LineFixture.LINK);

      NeoReferenceSelectorValidation.RefusedReference refused = NeoReferenceSelectorValidation
          .findRefusedReference(null, line.tab, null, LineFixture.HEADER_ID,
              new JSONObject().put(LineFixture.LINK, "OTHER-HEADER"));

      assertEquals(LineFixture.LINK, refused.fieldName());
      assertEquals("OTHER-HEADER", refused.value());
    }
  }

  /**
   * ETP-6470: editing a stored child (here the vendor's address) without moving it does not judge
   * its link, even when the link is sent back unchanged and another field changes.
   */
  @Test
  public void testAnUpdateKeepingTheStoredParentDoesNotJudgeTheLink() throws Exception {
    try (LineFixture line = new LineFixture()) {
      line.storeLine();
      // The link's selector reads the bin, so the bin change alone would re-check the link.
      Column link = line.tab.getTable().getADColumnList().get(0);
      org.openbravo.model.ad.domain.Validation rule = validation("@M_Locator_ID@");
      when(link.getValidation()).thenReturn(rule);
      offers(Boolean.TRUE);
      notOffered(LineFixture.LINK);

      assertNull(NeoReferenceSelectorValidation.findRefusedReference(null, line.tab,
          LineFixture.LINE_ID, null, new JSONObject().put(LineFixture.LINK, LineFixture.HEADER_ID)
              .put(LineFixture.BIN, LineFixture.BIN_ID)));

      selectorStatic.verify(() -> NeoSelectorService.offersValue(any(), any(Column.class),
          eq(LineFixture.LINK), anyString(), any()), never());
    }
  }

  /**
   * ETP-6470: an update that moves the child to another parent is a choice, so the changed link is
   * judged by its selector (NEO does not enforce IsUpdateable on the link).
   */
  @Test
  public void testAnUpdateMovingTheRecordToAnotherParentJudgesTheLink() throws Exception {
    try (LineFixture line = new LineFixture()) {
      line.storeLine();
      offers(Boolean.TRUE);
      notOffered(LineFixture.LINK);

      NeoReferenceSelectorValidation.RefusedReference refused = NeoReferenceSelectorValidation
          .findRefusedReference(null, line.tab, LineFixture.LINE_ID, null,
              new JSONObject().put(LineFixture.LINK, "OTHER-HEADER"));

      assertEquals(LineFixture.LINK, refused.fieldName());
      assertEquals("OTHER-HEADER", refused.value());
      assertTrue(refused.isVerified());
    }
  }

  /**
   * ETP-6470: a link column whose target is not the parent tab's entity gets no exemption — it is
   * judged (fail closed).
   */
  @Test
  public void testALinkNotTargetingTheParentEntityIsStillJudged() throws Exception {
    try (LineFixture line = new LineFixture()) {
      Entity other = mock(Entity.class);
      when(other.getName()).thenReturn("SomeOtherEntity");
      ModelProvider modelProvider = ModelProvider.getInstance();
      when(modelProvider.getEntityByTableId("T-HEADER")).thenReturn(other);
      offers(Boolean.TRUE);
      notOffered(LineFixture.LINK);

      NeoReferenceSelectorValidation.RefusedReference refused = NeoReferenceSelectorValidation
          .findRefusedReference(null, line.tab, null, null,
              new JSONObject().put(LineFixture.LINK, LineFixture.HEADER_ID));

      assertEquals(LineFixture.LINK, refused.fieldName());
    }
  }

  /**
   * ETP-6470: a header tab (no parent tab) keeps judging a column its table flags as a link to a
   * parent — there is no record the user stands on, the value is a picker choice.
   */
  @Test
  public void testAHeaderColumnFlaggedAsLinkIsStillJudged() throws Exception {
    Column partnerColumn = columnOf("C_BPartner_ID");
    when(partnerColumn.isLinkToParentColumn()).thenReturn(true);
    Property partner = order.getProperty(PARTNER, false);
    when(order.getPropertyByColumnName("C_BPartner_ID")).thenReturn(partner);
    offers(Boolean.TRUE);
    notOffered(PARTNER);

    NeoReferenceSelectorValidation.RefusedReference refused = check(
        new JSONObject().put(PARTNER, PARTNER_ID));

    assertEquals(PARTNER, refused.fieldName());
    assertTrue(refused.isVerified());
  }

  /** An explicit {@code parentId} and a different link value in the body are refused. */
  @Test
  public void testParentIdDisagreeingWithTheLinkValueIsRefused() throws Exception {
    try (LineFixture line = new LineFixture()) {
      offers(Boolean.TRUE);

      NeoReferenceSelectorValidation.RefusedReference refused = NeoReferenceSelectorValidation
          .findRefusedReference(null, line.tab, null, LineFixture.HEADER_ID,
              new JSONObject().put(LineFixture.LINK, "OTHER-HEADER")
                  .put(LineFixture.BIN, LineFixture.BIN_ID));

      assertEquals(LineFixture.LINK, refused.fieldName());
      assertEquals("OTHER-HEADER", refused.value());
      assertTrue(refused.detail().contains("parentId is '" + LineFixture.HEADER_ID + "'"));
    }
  }

  /** Ids are compared ignoring case: a link value differing from parentId only in case agrees. */
  @Test
  public void testParentIdAndLinkValueDifferingOnlyInCaseAgree() throws Exception {
    try (LineFixture line = new LineFixture()) {
      offers(Boolean.TRUE);

      assertNull(NeoReferenceSelectorValidation.findRefusedReference(null, line.tab, null,
          LineFixture.HEADER_ID, new JSONObject().put(LineFixture.LINK,
              LineFixture.HEADER_ID.toLowerCase(Locale.ROOT))
              .put(LineFixture.BIN, LineFixture.BIN_ID)));
    }
  }

  /** An explicit {@code parentId} equal to the link value is judged under that parent. */
  @Test
  public void testParentIdEqualToTheLinkValueIsValidated() throws Exception {
    try (LineFixture line = new LineFixture()) {
      offers(Boolean.TRUE);

      assertNull(NeoReferenceSelectorValidation.findRefusedReference(null, line.tab, null,
          LineFixture.HEADER_ID, new JSONObject().put(LineFixture.LINK, LineFixture.HEADER_ID)
              .put(LineFixture.BIN, LineFixture.BIN_ID)));

      assertEquals(LineFixture.WAREHOUSE_ID, contextFor(LineFixture.BIN).get("M_Warehouse_ID"));
    }
  }

  /** An update is judged under the stored parent, not the one the body or parentId names. */
  @Test
  public void testUpdateIsJudgedUnderTheStoredParent() throws Exception {
    try (LineFixture line = new LineFixture()) {
      Entity lineEntity = ModelProvider.getInstance().getEntityByTableId("T-LINE");
      when(lineEntity.getName()).thenReturn("ShipLine");
      BaseOBObject storedHeader = mock(BaseOBObject.class);
      when(storedHeader.getId()).thenReturn(LineFixture.HEADER_ID);
      BaseOBObject stored = mock(BaseOBObject.class);
      when(stored.get(LineFixture.LINK)).thenReturn(storedHeader);
      when(dal.get("ShipLine", "LINE-1")).thenReturn(stored);
      when(OBProvider.getInstance().get(DataToJsonConverter.class)
          .toJsonObject(stored, DataResolvingMode.FULL))
          .thenReturn(new JSONObject().put(LineFixture.LINK, LineFixture.HEADER_ID));
      offers(Boolean.TRUE);

      NeoReferenceSelectorValidation.findRefusedReference(null, line.tab, "LINE-1", "OTHER-HEADER",
          new JSONObject().put(LineFixture.LINK, "OTHER-HEADER-2")
              .put(LineFixture.BIN, LineFixture.BIN_ID));

      Map<String, String> context = contextFor(LineFixture.BIN);
      assertEquals(LineFixture.WAREHOUSE_ID, context.get("M_Warehouse_ID"));
      assertEquals(LineFixture.HEADER_ID, context.get("M_InOut_ID"));
      Mockito.verify(dal, never()).get(LineFixture.HEADER_ENTITY, "OTHER-HEADER");
      Mockito.verify(dal, never()).get(LineFixture.HEADER_ENTITY, "OTHER-HEADER-2");
    }
  }

  /** Both spellings with different ids are refused; with the same id the reference is checked. */
  @Test
  public void testConflictingIdSpellingsAreRefusedAndEqualOnesValidated() throws Exception {
    NeoReferenceSelectorValidation.RefusedReference refused = check(
        new JSONObject().put(PARTNER, PARTNER_ID).put(PARTNER + ".id", "OTHER-BP"));

    assertEquals(PARTNER + ".id", refused.fieldName());
    assertEquals("OTHER-BP", refused.value());
    assertTrue(refused.detail().contains("carry different ids"));

    offers(Boolean.TRUE);
    assertNull(check(new JSONObject().put(PARTNER, PARTNER_ID).put(PARTNER + ".id", PARTNER_ID)));
    assertNull(check(new JSONObject().put(PARTNER, PARTNER_ID)
        .put(PARTNER + ".id", PARTNER_ID.toLowerCase(Locale.ROOT))));
  }

  /** Object-wrapped ids are compared by their id: different ones conflict, the same one does not. */
  @Test
  public void testObjectWrappedIdsAreComparedByTheirId() throws Exception {
    NeoReferenceSelectorValidation.RefusedReference differing = check(new JSONObject()
        .put(PARTNER, new JSONObject().put("id", PARTNER_ID)).put(PARTNER + ".id", "OTHER-BP"));
    assertEquals(PARTNER + ".id", differing.fieldName());
    assertEquals("OTHER-BP", differing.value());

    offers(Boolean.TRUE);
    assertNull(check(new JSONObject().put(PARTNER, new JSONObject().put("id", PARTNER_ID))
        .put(PARTNER + ".id", PARTNER_ID)));
  }

  /** A plain id against an object-wrapped {@code x.id}, or a null plain value against an id, conflicts. */
  @Test
  public void testPlainAgainstWrappedAndNullAgainstIdConflict() throws Exception {
    NeoReferenceSelectorValidation.RefusedReference wrapped = check(new JSONObject()
        .put(PARTNER, PARTNER_ID).put(PARTNER + ".id", new JSONObject().put("id", "OTHER-BP")));
    assertEquals(PARTNER + ".id", wrapped.fieldName());
    assertEquals("OTHER-BP", wrapped.value());

    NeoReferenceSelectorValidation.RefusedReference nullId = check(new JSONObject()
        .put(PARTNER, new JSONObject().put("id", JSONObject.NULL)).put(PARTNER + ".id", PARTNER_ID));
    assertEquals(PARTNER + ".id", nullId.fieldName());

    NeoReferenceSelectorValidation.RefusedReference nullValue = check(new JSONObject()
        .put(PARTNER, JSONObject.NULL).put(PARTNER + ".id", PARTNER_ID));
    assertEquals(PARTNER + ".id", nullValue.fieldName());
    assertEquals(PARTNER_ID, nullValue.value());
  }

  /** With no stored parent, no parentId and no link value there is no parent: no parent fields. */
  @Test
  public void testWithoutAnyParentTheContextHasNoParentFields() throws Exception {
    try (LineFixture line = new LineFixture()) {
      offers(Boolean.TRUE);

      NeoReferenceSelectorValidation.findRefusedReference(null, line.tab, null, null,
          new JSONObject().put(LineFixture.BIN, LineFixture.BIN_ID));

      Map<String, String> context = contextFor(LineFixture.BIN);
      assertNull(context.get("M_Warehouse_ID"));
      assertNull(context.get("M_InOut_ID"));
    }
  }

  /** A body that cannot be copied to fold its {@code .id} spelling is refused, not let through. */
  @Test
  public void testUnfoldableIdSpellingFailsClosed() throws Exception {
    JSONObject fields = new JSONObject() {
      @Override
      public String toString() {
        return "{";
      }
    };
    fields.put(PARTNER + ".id", PARTNER_ID);

    NeoReferenceSelectorValidation.RefusedReference refused = check(fields);

    assertEquals("record", refused.fieldName());
    assertNull(refused.value());
    assertFalse(refused.isVerified());
  }

  /** The {@code <reference>.id} spelling is selector-validated like the plain key. */
  @Test
  public void testIdSpellingOfAReferenceIsValidated() throws Exception {
    offers(Boolean.FALSE);

    NeoReferenceSelectorValidation.RefusedReference refused =
        check(new JSONObject().put(PARTNER + ".id", PARTNER_ID));

    assertEquals(PARTNER, refused.fieldName());
    assertEquals(PARTNER_ID, refused.value());
  }

  /** A stored row of a client the caller cannot read is treated as missing: nothing is revalidated. */
  @Test
  public void testAStoredRowOfAnUnreadableClientIsTreatedAsMissing() throws Exception {
    BaseOBObject stored = storedOrder();
    BaseOBObject oldPartner = mock(BaseOBObject.class);
    when(oldPartner.getId()).thenReturn("BP-OLD");
    when(stored.get(PARTNER)).thenReturn(oldPartner);
    Validation rule = validation(
        "C_BPartner_Location.C_BPartner_ID=@C_BPartner_ID@");
    when(columnOf(ADDRESS_COLUMN).getValidation()).thenReturn(rule);
    offers(Boolean.TRUE);
    selectorStatic.when(() -> NeoSelectorService.offersValue(any(), any(Column.class), eq(ADDRESS),
        anyString(), any())).thenReturn(Optional.of(Boolean.FALSE));

    try (MockedStatic<TenantOwnership> tenancy = mockStatic(TenantOwnership.class)) {
      tenancy.when(() -> TenantOwnership.belongsToReadableClient(any())).thenReturn(false);

      // Were the stored order read, its stored address would be revalidated and refused
      // (see testChangingTheControllingFieldRevalidatesTheStoredDependent).
      assertNull(NeoReferenceSelectorValidation.findRefusedReference(null, tab, ORDER_ID, null,
          new JSONObject().put(PARTNER, PARTNER_ID)));
    }
  }

  /** The stored parent of another client is not read either: its fields never reach the selector. */
  @Test
  public void testAParentOfAnUnreadableClientContributesNoFields() throws Exception {
    try (LineFixture line = new LineFixture();
        MockedStatic<TenantOwnership> tenancy = mockStatic(TenantOwnership.class)) {
      BaseOBObject header = dal.get(LineFixture.HEADER_ENTITY, LineFixture.HEADER_ID);
      tenancy.when(() -> TenantOwnership.belongsToReadableClient(any())).thenReturn(true);
      tenancy.when(() -> TenantOwnership.belongsToReadableClient(header)).thenReturn(false);
      offers(Boolean.TRUE);

      NeoReferenceSelectorValidation.findRefusedReference(null, line.tab, null,
          LineFixture.HEADER_ID, new JSONObject().put(LineFixture.BIN, LineFixture.BIN_ID));

      assertNull(contextFor(LineFixture.BIN).get("M_Warehouse_ID"));
    }
  }

  /**
   * The tab's literal auxiliary inputs reach the selector: Sales Quotation's {@code isQuotation=Y}
   * is what lets the quotation document type through rule 133 (ETP-6381).
   */
  @Test
  public void testSelectorGetsTheTabLiteralAuxiliaryInputs() throws Exception {
    givenAuxiliaryInput("isQuotation", "Y");
    offers(Boolean.TRUE);

    check(new JSONObject().put(ADDRESS, ADDRESS_ID));

    Map<String, String> context = contextFor(ADDRESS);
    assertEquals("Y", context.get("isQuotation"));
    assertEquals("Y", context.get("ISQUOTATION"));
  }

  /** A value the record carries wins over an auxiliary input of the same name, in any casing. */
  @Test
  public void testRecordValueWinsOverAnAuxiliaryInput() throws Exception {
    givenAuxiliaryInput("ISSOTRX", "N");
    Property salesFlag = mock(Property.class);
    when(salesFlag.getName()).thenReturn("salesTransaction");
    when(salesFlag.getColumnName()).thenReturn("IsSOTrx");
    when(salesFlag.isBoolean()).thenReturn(true);
    when(salesFlag.isPrimitive()).thenReturn(true);
    when(order.getProperty("salesTransaction", false)).thenReturn(salesFlag);
    offers(Boolean.TRUE);

    check(new JSONObject().put("salesTransaction", true).put(ADDRESS, ADDRESS_ID));

    Map<String, String> context = contextFor(ADDRESS);
    assertEquals("Y", context.get("IsSOTrx"));
    assertNull(context.get("ISSOTRX"));
  }

  /**
   * An auxiliary input wins over the window's sales flag, as in the Classic form: Product's
   * Purchasing tab says {@code IsSOTrx=N} inside a window flagged as sales.
   */
  @Test
  public void testAuxiliaryInputWinsOverTheWindowDirection() throws Exception {
    Window window = mock(Window.class);
    when(window.isSalesTransaction()).thenReturn(Boolean.TRUE);
    when(tab.getWindow()).thenReturn(window);
    givenAuxiliaryInput("IsSOTrx", "N");
    offers(Boolean.TRUE);

    check(new JSONObject().put(ADDRESS, ADDRESS_ID));

    assertEquals("N", contextFor(ADDRESS).get("IsSOTrx"));
  }

  /**
   * ETP-6452 repro: a create that echoes what {@code /defaults} proposes for the field passes even
   * when the selector does not list it (a sales representative defaulted from the session user,
   * who has no business partner). The defaults are computed in the record's context: the other
   * fields the request sets, never the judged one.
   */
  @Test
  public void testACreateEchoingTheServerDefaultIsAccepted() throws Exception {
    offers(Boolean.TRUE);
    selectorStatic.when(() -> NeoSelectorService.offersValue(any(), any(Column.class), eq(ADDRESS),
        anyString(), any())).thenReturn(Optional.of(Boolean.FALSE));
    SFEntity sfEntity = sfEntity();
    try (MockedStatic<NeoDefaultsService> defaults = serverDefaults(ADDRESS_ID)) {
      assertNull(NeoReferenceSelectorValidation.findRefusedReference(sfEntity, tab, null, null,
          new JSONObject().put(PARTNER, PARTNER_ID).put(ADDRESS, ADDRESS_ID)));

      ArgumentCaptor<NeoContext> ctx = ArgumentCaptor.forClass(NeoContext.class);
      defaults.verify(() -> NeoDefaultsService.resolveDefaults(ctx.capture(), any()));
      assertEquals(PARTNER_ID, ctx.getValue().getQueryParams().get(PARTNER));
      assertFalse(ctx.getValue().getQueryParams().containsKey(ADDRESS));
      assertEquals(sfEntity, ctx.getValue().getSfEntity());
    }
  }

  /** A non-offered value that is not the server default is still refused, verified. */
  @Test
  public void testANonOfferedValueOtherThanTheDefaultIsRefused() throws Exception {
    offers(Boolean.FALSE);
    try (MockedStatic<NeoDefaultsService> defaults = serverDefaults("OTHER-ADDR")) {
      NeoReferenceSelectorValidation.RefusedReference refused = NeoReferenceSelectorValidation
          .findRefusedReference(sfEntity(), tab, null, null,
              new JSONObject().put(ADDRESS, ADDRESS_ID));

      assertEquals(ADDRESS, refused.fieldName());
      assertEquals(ADDRESS_ID, refused.value());
      assertTrue(refused.isVerified());
    }
  }

  /** Defaults that cannot be computed accept nothing: the refusal stands. */
  @Test
  public void testDefaultsThatFailKeepTheRefusal() throws Exception {
    offers(Boolean.FALSE);
    try (MockedStatic<NeoDefaultsService> defaults = mockStatic(NeoDefaultsService.class)) {
      defaults.when(() -> NeoDefaultsService.resolveDefaults(any(), any()))
          .thenReturn(NeoResponse.error(500, "boom"));

      assertEquals(ADDRESS, NeoReferenceSelectorValidation.findRefusedReference(sfEntity(), tab,
          null, null, new JSONObject().put(ADDRESS, ADDRESS_ID)).fieldName());
    }
  }

  /** Defaults that throw accept nothing either: the refusal stands, verified. */
  @Test
  public void testDefaultsThatThrowKeepTheRefusal() throws Exception {
    offers(Boolean.FALSE);
    try (MockedStatic<NeoDefaultsService> defaults = mockStatic(NeoDefaultsService.class)) {
      defaults.when(() -> NeoDefaultsService.resolveDefaults(any(), any()))
          .thenThrow(new IllegalStateException("boom"));

      NeoReferenceSelectorValidation.RefusedReference refused = NeoReferenceSelectorValidation
          .findRefusedReference(sfEntity(), tab, null, null,
              new JSONObject().put(ADDRESS, ADDRESS_ID));

      assertEquals(ADDRESS, refused.fieldName());
      assertTrue(refused.isVerified());
    }
  }

  /**
   * A record value wins over its parent's under another casing of the same column name: the
   * parent's {@code M_Warehouse_ID} is dropped when the line publishes {@code M_WAREHOUSE_ID}, so
   * the case-insensitive selector lookup can only find the record's (ETP-6452).
   */
  @Test
  public void testTheRecordValueReplacesAParentValueUnderAnotherCasing() throws Exception {
    try (LineFixture line = new LineFixture()) {
      Entity lineEntity = ModelProvider.getInstance().getEntityByTableId("T-LINE");
      Property lineWarehouse = mock(Property.class);
      when(lineWarehouse.getName()).thenReturn("lineWarehouse");
      when(lineWarehouse.getColumnName()).thenReturn("M_WAREHOUSE_ID");
      when(lineEntity.getProperty("lineWarehouse", false)).thenReturn(lineWarehouse);
      offers(Boolean.TRUE);

      NeoReferenceSelectorValidation.findRefusedReference(null, line.tab, null,
          LineFixture.HEADER_ID, new JSONObject().put("lineWarehouse", "WH-2")
              .put(LineFixture.BIN, LineFixture.BIN_ID));

      Map<String, String> context = contextFor(LineFixture.BIN);
      assertEquals("WH-2", context.get("M_WAREHOUSE_ID"));
      assertNull(context.get("M_Warehouse_ID"));
      assertEquals("WH-2",
          ComboReferenceSelectorExecutor.contextFields(context).getField("M_Warehouse_ID"));
    }
  }

  /** The DAL and column names differing only in case are both kept. */
  @Test
  public void testDalAndColumnNamesDifferingOnlyInCaseAreBothKept() throws Exception {
    Property description = mock(Property.class);
    when(description.getName()).thenReturn(DESCRIPTION);
    when(description.getColumnName()).thenReturn("Description");
    when(description.isPrimitive()).thenReturn(true);
    when(order.getProperty(DESCRIPTION, false)).thenReturn(description);
    offers(Boolean.TRUE);

    check(new JSONObject().put(DESCRIPTION, "Note").put(ADDRESS, ADDRESS_ID));

    Map<String, String> context = contextFor(ADDRESS);
    assertEquals("Note", context.get(DESCRIPTION));
    assertEquals("Note", context.get("Description"));
  }

  /** An update is unchanged: the default is never consulted, the refusal stands. */
  @Test
  public void testAnUpdateDoesNotConsultTheDefaults() throws Exception {
    storedOrder();
    offers(Boolean.FALSE);
    try (MockedStatic<NeoDefaultsService> defaults = serverDefaults("ADDR-NEW")) {
      NeoReferenceSelectorValidation.RefusedReference refused = NeoReferenceSelectorValidation
          .findRefusedReference(sfEntity(), tab, ORDER_ID, null,
              new JSONObject().put(ADDRESS, "ADDR-NEW"));

      assertEquals(ADDRESS, refused.fieldName());
      defaults.verify(() -> NeoDefaultsService.resolveDefaults(any(), any()), never());
    }
  }

  /** The happy path pays nothing: an offered value never computes the defaults. */
  @Test
  public void testAnOfferedValueDoesNotComputeTheDefaults() throws Exception {
    offers(Boolean.TRUE);
    try (MockedStatic<NeoDefaultsService> defaults = serverDefaults(ADDRESS_ID)) {
      assertNull(NeoReferenceSelectorValidation.findRefusedReference(sfEntity(), tab, null, null,
          new JSONObject().put(ADDRESS, ADDRESS_ID)));

      defaults.verify(() -> NeoDefaultsService.resolveDefaults(any(), any()), never());
    }
  }

  /**
   * ETP-6452: the window direction does not shadow a direction flag the record carries under
   * another casing. A payment publishes {@code Isreceipt}; adding {@code IsReceipt} from the window
   * would be what a rule reading {@code @IsReceipt@} gets, not the record's value.
   */
  @Test
  public void testTheRecordDirectionIsNotShadowedByTheWindowInAnotherCasing() throws Exception {
    Window window = mock(Window.class);
    when(window.isSalesTransaction()).thenReturn(Boolean.TRUE);
    when(tab.getWindow()).thenReturn(window);
    Property receipt = mock(Property.class);
    when(receipt.getName()).thenReturn("receipt");
    when(receipt.getColumnName()).thenReturn("Isreceipt");
    when(receipt.isBoolean()).thenReturn(true);
    when(receipt.isPrimitive()).thenReturn(true);
    when(order.getProperty("receipt", false)).thenReturn(receipt);
    offers(Boolean.TRUE);

    check(new JSONObject().put("receipt", false).put(ADDRESS, ADDRESS_ID));

    Map<String, String> context = contextFor(ADDRESS);
    assertEquals("N", context.get("Isreceipt"));
    assertNull(context.get("IsReceipt"));
  }

  /**
   * ETP-6510 repro: a journal has no {@code IsSOTrx}, so its window's flag is not a direction and
   * must not narrow the partners to vendors (its own picker lists them all). The flag itself stays:
   * document type and payment method rules read it.
   */
  @Test
  public void testWindowDirectionAddsNoPartnerRoleWithoutADirectionColumn() throws Exception {
    givenWindowDirection(false);
    offers(Boolean.TRUE);

    check(new JSONObject().put(ADDRESS, ADDRESS_ID));

    Map<String, String> context = contextFor(ADDRESS);
    assertEquals("N", context.get("IsSOTrx"));
    assertNull(context.get("isVendor"));
    assertNull(context.get("isCustomer"));
  }

  /** ETP-6510: an order, invoice or shipment keeps the partner role of its window. */
  @Test
  public void testWindowDirectionAddsThePartnerRoleOfADocumentTable() throws Exception {
    givenWindowDirection(true);
    List<Column> columns = Arrays.asList(column(ADDRESS_COLUMN), column("C_BPartner_ID"),
        column("IsSOTrx"));
    when(tab.getTable().getADColumnList()).thenReturn(columns);
    offers(Boolean.TRUE);

    check(new JSONObject().put(ADDRESS, ADDRESS_ID));

    Map<String, String> context = contextFor(ADDRESS);
    assertEquals("Y", context.get("isCustomer"));
    assertNull(context.get("isVendor"));
  }

  private void givenWindowDirection(boolean sales) {
    Window window = mock(Window.class);
    when(window.isSalesTransaction()).thenReturn(sales);
    when(tab.getWindow()).thenReturn(window);
  }

  private static SFEntity sfEntity() {
    return mock(SFEntity.class);
  }

  /** {@code /defaults} proposes {@code addressId} for the address. */
  private static MockedStatic<NeoDefaultsService> serverDefaults(String addressId)
      throws Exception {
    MockedStatic<NeoDefaultsService> defaults = mockStatic(NeoDefaultsService.class);
    JSONObject body = new JSONObject().put("defaults", new JSONObject().put(ADDRESS, addressId)
        .put(ADDRESS + "$_identifier", "Main street"));
    defaults.when(() -> NeoDefaultsService.resolveDefaults(any(), any()))
        .thenReturn(NeoResponse.ok(body));
    return defaults;
  }

  private Map<String, String> contextFor(String field) {
    @SuppressWarnings("unchecked")
    ArgumentCaptor<Map<String, String>> context = ArgumentCaptor.forClass(Map.class);
    selectorStatic.verify(() -> NeoSelectorService.offersValue(any(), any(Column.class),
        eq(field), anyString(), context.capture()));
    return context.getValue();
  }

  /** The written tab carries one active auxiliary input. */
  private void givenAuxiliaryInput(String name, String code) {
    AuxiliaryInput aux = mock(
        AuxiliaryInput.class);
    when(aux.getName()).thenReturn(name);
    when(aux.getValidationCode()).thenReturn(code);
    when(aux.isActive()).thenReturn(true);
    List<AuxiliaryInput> auxInputs = Collections
        .singletonList(aux);
    when(tab.getADAuxiliaryInputList()).thenReturn(auxInputs);
  }

  /**
   * A goods-receipt line tab: {@code shipmentReceipt} (M_InOut_ID) links it to its header, whose
   * {@code warehouse} the {@code storageBin} (M_Locator_ID) selector reads. Header HDR-1 is in
   * warehouse WH-1.
   */
  private final class LineFixture implements AutoCloseable {
    static final String LINK = "shipmentReceipt";
    static final String BIN = "storageBin";
    static final String HEADER_ID = "HDR-1";
    static final String BIN_ID = "BIN-1";
    static final String WAREHOUSE_ID = "WH-1";
    static final String HEADER_ENTITY = "MaterialMgmtShipmentInOut";
    static final String LINE_ID = "LINE-1";

    private final MockedStatic<KernelUtils> kernelStatic = mockStatic(KernelUtils.class);
    private final MockedStatic<OBProvider> providerStatic = mockStatic(OBProvider.class);
    final Tab tab = mock(Tab.class);

    LineFixture() throws Exception {
      Entity line = mock(Entity.class);
      Entity header = mock(Entity.class);
      Entity locator = mock(Entity.class);
      when(locator.getName()).thenReturn("Locator");
      Property link = reference("M_InOut_ID", header, LINK);
      Property bin = reference("M_Locator_ID", locator, BIN);
      when(line.getProperty(LINK, false)).thenReturn(link);
      when(line.getProperty(BIN, false)).thenReturn(bin);
      when(line.getPropertyByColumnName("M_InOut_ID")).thenReturn(link);
      when(line.getProperties()).thenReturn(Arrays.asList(link, bin));

      Property warehouse = mock(Property.class);
      when(warehouse.getName()).thenReturn("warehouse");
      when(warehouse.getColumnName()).thenReturn("M_Warehouse_ID");
      when(header.getProperty("warehouse", false)).thenReturn(warehouse);
      when(header.getName()).thenReturn(HEADER_ENTITY);

      Table lineTable = mock(Table.class);
      when(lineTable.getId()).thenReturn("T-LINE");
      Column linkColumn = column("M_InOut_ID");
      when(linkColumn.isLinkToParentColumn()).thenReturn(true);
      List<Column> lineColumns = Arrays.asList(linkColumn, column("M_Locator_ID"));
      when(lineTable.getADColumnList()).thenReturn(lineColumns);
      when(tab.getTable()).thenReturn(lineTable);
      when(tab.getTabLevel()).thenReturn(1L);

      Table headerTable = mock(Table.class);
      when(headerTable.getId()).thenReturn("T-HEADER");
      Tab headerTab = mock(Tab.class);
      when(headerTab.getTable()).thenReturn(headerTable);
      KernelUtils kernel = mock(KernelUtils.class);
      kernelStatic.when(KernelUtils::getInstance).thenReturn(kernel);
      when(kernel.getParentTab(tab)).thenReturn(headerTab);

      ModelProvider modelProvider = ModelProvider.getInstance();
      when(modelProvider.getEntityByTableId("T-LINE")).thenReturn(line);
      when(modelProvider.getEntityByTableId("T-HEADER")).thenReturn(header);

      BaseOBObject headerRecord = mock(BaseOBObject.class);
      when(headerRecord.getEntity()).thenReturn(header);
      when(dal.get(HEADER_ENTITY, HEADER_ID)).thenReturn(headerRecord);
      OBProvider provider = mock(OBProvider.class);
      providerStatic.when(OBProvider::getInstance).thenReturn(provider);
      DataToJsonConverter converter = mock(DataToJsonConverter.class);
      when(provider.get(DataToJsonConverter.class)).thenReturn(converter);
      when(converter.toJsonObject(headerRecord, DataResolvingMode.FULL))
          .thenReturn(new JSONObject().put("warehouse", WAREHOUSE_ID));
    }

    /** Stores line {@link #LINE_ID} under header {@link #HEADER_ID}. */
    BaseOBObject storeLine() throws Exception {
      Entity lineEntity = ModelProvider.getInstance().getEntityByTableId("T-LINE");
      when(lineEntity.getName()).thenReturn("ShipLine");
      BaseOBObject storedHeader = mock(BaseOBObject.class);
      when(storedHeader.getId()).thenReturn(HEADER_ID);
      BaseOBObject stored = mock(BaseOBObject.class);
      when(stored.get(LINK)).thenReturn(storedHeader);
      when(dal.get("ShipLine", LINE_ID)).thenReturn(stored);
      when(OBProvider.getInstance().get(DataToJsonConverter.class)
          .toJsonObject(stored, DataResolvingMode.FULL))
          .thenReturn(new JSONObject().put(LINK, HEADER_ID));
      return stored;
    }

    @Override
    public void close() {
      kernelStatic.close();
      providerStatic.close();
    }
  }

  /** The stored order ORD-1, holding {@code ADDRESS_ID} and {@code PARTNER_ID}. */
  private BaseOBObject storedOrder() {
    BaseOBObject stored = mock(BaseOBObject.class);
    BaseOBObject address = mock(BaseOBObject.class);
    when(address.getId()).thenReturn(ADDRESS_ID);
    BaseOBObject partner = mock(BaseOBObject.class);
    when(partner.getId()).thenReturn(PARTNER_ID);
    when(stored.get(ADDRESS)).thenReturn(address);
    when(stored.get(PARTNER)).thenReturn(partner);
    when(dal.get("Order", ORDER_ID)).thenReturn(stored);
    when(order.getName()).thenReturn("Order");
    return stored;
  }

  private Column columnOf(String dbName) {
    for (Column column : tab.getTable().getADColumnList()) {
      if (dbName.equals(column.getDBColumnName())) {
        return column;
      }
    }
    throw new IllegalArgumentException(dbName);
  }

  private static Validation validation(String code) {
    Validation validation = mock(
        Validation.class);
    when(validation.getValidationCode()).thenReturn(code);
    return validation;
  }

  /**
   * ETP-6377: a customization that serves the field's selector is the selector the UI shows. It
   * offers the value, so the write passes even though the generic selector (here: a payment method
   * with no financial account) would not list it.
   */
  @Test
  public void testTheEntityCustomizationOffersWhatTheGenericSelectorWouldNot() throws Exception {
    offers(Boolean.FALSE);
    try (MockedStatic<NeoCustomizedSelectorCheck> custom = customization(
        NeoCustomizedSelectorCheck.Answer.OFFERED)) {
      assertNull(check(new JSONObject().put(ADDRESS, ADDRESS_ID)));
      selectorStatic.verify(() -> NeoSelectorService.offersValue(any(), any(Column.class),
          anyString(), anyString(), any()), never());
    }
  }

  /** A customization that serves the whole list without the value refuses it, verified. */
  @Test
  public void testTheEntityCustomizationRefusesWhatItDoesNotList() throws Exception {
    offers(Boolean.TRUE);
    try (MockedStatic<NeoCustomizedSelectorCheck> custom = customization(
        NeoCustomizedSelectorCheck.Answer.NOT_OFFERED)) {
      NeoReferenceSelectorValidation.RefusedReference refused = check(
          new JSONObject().put(ADDRESS, ADDRESS_ID));
      assertEquals(ADDRESS, refused.fieldName());
      assertTrue(refused.isVerified());
    }
  }

  /**
   * ETP-6284: a verified refusal of a field the entity serves itself names the first values its
   * selector offers ({@code {id, label}}), so the caller does not retry from the wider generic list.
   */
  @Test
  public void testARefusalOfACustomizedSelectorListsItsOptions() throws Exception {
    offers(Boolean.TRUE);
    JSONArray items = new JSONArray()
        .put(new JSONObject().put("id", "tax-imp").put("label", "Importaciones 21%"))
        .put(new JSONObject().put("label", "no id, skipped"));
    try (MockedStatic<NeoCustomizedSelectorCheck> custom = customization(
        NeoCustomizedSelectorCheck.Answer.NOT_OFFERED)) {
      custom.when(() -> NeoCustomizedSelectorCheck.query(any(), eq(ADDRESS), any(),
          eq(NeoReferenceSelectorValidation.REFUSAL_OPTIONS_LIMIT), any()))
          .thenReturn(NeoResponse.ok(new JSONObject().put("items", items)));

      NeoReferenceSelectorValidation.RefusedReference refused = check(
          new JSONObject().put(ADDRESS, ADDRESS_ID));
      NeoResponse response = NeoInvalidReferenceResponse.build(refused);

      assertEquals(1, refused.options().length());
      assertEquals("tax-imp", refused.options().getJSONObject(0).getString("id"));
      assertEquals("Importaciones 21%", refused.options().getJSONObject(0).getString("label"));
      assertEquals("tax-imp", response.getBody()
          .getJSONArray(NeoInvalidReferenceResponse.KEY_OPTIONS).getJSONObject(0).getString("id"));
      assertTrue(response.getBody().getString("hint").contains("'options'"));
    }
  }

  /** A field no customization serves keeps the refusal as it was: no options. */
  @Test
  public void testARefusalOfAGenericSelectorCarriesNoOptions() throws Exception {
    notOffered(ADDRESS);

    NeoReferenceSelectorValidation.RefusedReference refused = check(
        new JSONObject().put(ADDRESS, ADDRESS_ID));

    assertTrue(refused.isVerified());
    assertNull(refused.options());
    assertFalse(NeoInvalidReferenceResponse.build(refused).getBody()
        .has(NeoInvalidReferenceResponse.KEY_OPTIONS));
  }

  /** A customization that cannot answer refuses the write unverified: still fail closed. */
  @Test
  public void testAnUnverifiableCustomizationFailsClosed() throws Exception {
    offers(Boolean.TRUE);
    try (MockedStatic<NeoCustomizedSelectorCheck> custom = customization(
        NeoCustomizedSelectorCheck.Answer.UNVERIFIABLE)) {
      NeoReferenceSelectorValidation.RefusedReference refused = check(
          new JSONObject().put(ADDRESS, ADDRESS_ID));
      assertEquals(ADDRESS, refused.fieldName());
      assertFalse(refused.isVerified());
    }
  }

  private static MockedStatic<NeoCustomizedSelectorCheck> customization(
      NeoCustomizedSelectorCheck.Answer answer) {
    MockedStatic<NeoCustomizedSelectorCheck> custom = mockStatic(NeoCustomizedSelectorCheck.class);
    custom.when(() -> NeoCustomizedSelectorCheck.offers(any(), anyString(), anyString(), any()))
        .thenReturn(answer);
    return custom;
  }

  private NeoReferenceSelectorValidation.RefusedReference check(JSONObject fields) {
    return NeoReferenceSelectorValidation.findRefusedReference(null, tab, null, null, fields);
  }

  private void offers(Boolean answer) {
    selectorStatic.when(() -> NeoSelectorService.offersValue(any(), any(Column.class), anyString(),
        anyString(), any())).thenReturn(Optional.ofNullable(answer));
  }

  private void notOffered(String field) {
    selectorStatic.when(() -> NeoSelectorService.offersValue(any(), any(Column.class), eq(field),
        anyString(), any())).thenReturn(java.util.Optional.of(Boolean.FALSE));
  }

  private static Property reference(String columnName, Entity target, String name) {
    Property property = mock(Property.class);
    when(property.getColumnName()).thenReturn(columnName);
    when(property.getName()).thenReturn(name);
    when(property.getTargetEntity()).thenReturn(target);
    when(property.isPrimitive()).thenReturn(false);
    return property;
  }

  private static Column column(String dbName) {
    Column column = mock(Column.class);
    when(column.isActive()).thenReturn(true);
    when(column.getDBColumnName()).thenReturn(dbName);
    when(column.isLinkToParentColumn()).thenReturn(false);
    return column;
  }

  @Test
  public void invalidReferenceResponseCarries422WithFieldAndValue() throws Exception {
    NeoResponse response = NeoInvalidReferenceResponse.build(
        new NeoReferenceSelectorValidation.RefusedReference(ADDRESS, "Location", ADDRESS_ID, true));

    assertEquals(422, response.getHttpStatus());
    assertEquals(NeoInvalidReferenceResponse.ERROR_CODE, response.getBody().getString("error"));
    assertEquals(ADDRESS, response.getBody().getString("field"));
    assertEquals(ADDRESS_ID, response.getBody().getString("value"));
  }

  @Test
  public void unverifiedRefusalSaysTheCheckFailed() {
    NeoReferenceSelectorValidation.RefusedReference refused =
        new NeoReferenceSelectorValidation.RefusedReference(ADDRESS, "unknown", null, false);

    assertTrue(refused.detail().contains("could not be verified"));
  }
}
