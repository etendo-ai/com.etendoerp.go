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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Optional;

import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.common.businesspartner.BusinessPartner;
import org.openbravo.model.common.enterprise.Organization;

import com.etendoerp.go.common.GoAccountResolver;
import com.etendoerp.go.featureflags.GoFeatureFlags;
import com.etendoerp.go.schemaforge.InvoiceInboxVendorAddressRefresh.Sync;
import com.etendoerp.go.schemaforge.ocr.OcrLookups;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.Address;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.AddressState;

/**
 * The address of a linked vendor kept equal to what the vendor has now, in memory (ETP-6843 CP-01):
 * the stamp, the told-apart reasons a vendor has no usable address, the draft the confirmation
 * creates the location from, and the read-time keys of the review answer.
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxVendorAddressRefresh
 */
class InvoiceInboxVendorAddressRefreshTest {

  private MockedStatic<OBContext> context;
  private MockedStatic<GoAccountResolver> accounts;
  private MockedStatic<GoFeatureFlags> flags;
  private OcrLookups lookups;

  @BeforeEach
  void setUp() {
    context = mockStatic(OBContext.class);
    accounts = mockStatic(GoAccountResolver.class);
    accounts.when(GoAccountResolver::currentAccountEmail).thenReturn("acme@example.com");
    flags = mockStatic(GoFeatureFlags.class);
    flagOnIs(false);
    lookups = mock(OcrLookups.class);
    when(lookups.vendorAddress("V1")).thenReturn(new Address(AddressState.PRESENT, "LOC1"));
    when(lookups.vendorHasActiveLocation("V1")).thenReturn(true);
    when(lookups.vendorOrganizationWritable("V1")).thenReturn(true);
  }

  @AfterEach
  void tearDown() {
    flags.close();
    accounts.close();
    context.close();
  }

  private void flagOnIs(boolean on) {
    flags.when(() -> GoFeatureFlags.isEnabled(eq(GoFeatureFlags.FLAG_STRUCTURED_ADDRESS_FOR_SEPA),
        any())).thenReturn(on);
  }

  private Optional<OcrLookups> asked() {
    return Optional.of(lookups);
  }

  private static JSONObject linked(String stamp, Object location) throws Exception {
    return new JSONObject().put("state", "linked").put("id", "V1").put("addressState", stamp)
        .put("locationId", location == null ? JSONObject.NULL : location)
        .put("extracted", new JSONObject().put("name", "Acme").put("address", "Calle Mayor 45")
            .put("postalCode", "28001").put("city", "Madrid"));
  }

  private static JSONObject documentOf(JSONObject vendor) throws Exception {
    return new JSONObject().put("header", new JSONObject().put("vendor", vendor));
  }

  private void noBillTo(boolean hasLocations) {
    when(lookups.vendorAddress("V1")).thenReturn(new Address(AddressState.MISSING, null));
    when(lookups.vendorHasActiveLocation("V1")).thenReturn(hasLocations);
  }

  // ── the vendor block ────────────────────────────────────────────────────────────────────────

  @Test
  @DisplayName("only a linked vendor block is the subject; a new vendor, none, or a missing document is not")
  void onlyALinkedVendorIsTheSubject() throws Exception {
    JSONObject linked = linked("PRESENT", "LOC1");

    assertEquals(linked, InvoiceInboxVendorAddressRefresh.linkedVendor(documentOf(linked)));
    assertNull(InvoiceInboxVendorAddressRefresh.linkedVendor(
        documentOf(new JSONObject().put("state", "new"))));
    assertNull(InvoiceInboxVendorAddressRefresh.linkedVendor(new JSONObject()));
    assertNull(InvoiceInboxVendorAddressRefresh.linkedVendor(null));
  }

  // ── what the vendor has now ─────────────────────────────────────────────────────────────────

  @Test
  @DisplayName("live: a blank vendor, no lookups or a failing lookup is UNKNOWN, never an exception")
  void liveIsTotal() {
    assertEquals(AddressState.UNKNOWN, InvoiceInboxVendorAddressRefresh.live("", asked()).state());
    assertEquals(AddressState.UNKNOWN, InvoiceInboxVendorAddressRefresh.live(null, asked()).state());
    assertEquals(AddressState.UNKNOWN,
        InvoiceInboxVendorAddressRefresh.live("V1", Optional.empty()).state());
    assertEquals(AddressState.UNKNOWN, InvoiceInboxVendorAddressRefresh.live("V1", null).state());
    doThrow(new IllegalStateException("db down")).when(lookups).vendorAddress("V1");
    assertEquals(AddressState.UNKNOWN, InvoiceInboxVendorAddressRefresh.live("V1", asked()).state());
    doReturn(null).when(lookups).vendorAddress("V1");
    assertEquals(AddressState.UNKNOWN, InvoiceInboxVendorAddressRefresh.live("V1", asked()).state());
    doReturn(new Address(AddressState.PRESENT, "L9")).when(lookups).vendorAddress("V1");
    assertEquals("L9", InvoiceInboxVendorAddressRefresh.live("V1", asked()).locationId());
  }

  @Test
  @DisplayName("hasActiveLocation: the safe answer is true (nothing is created) whenever it cannot be asked")
  void hasActiveLocationIsSafe() {
    assertTrue(InvoiceInboxVendorAddressRefresh.hasActiveLocation("", asked()));
    assertTrue(InvoiceInboxVendorAddressRefresh.hasActiveLocation("V1", Optional.empty()));
    assertTrue(InvoiceInboxVendorAddressRefresh.hasActiveLocation("V1", null));
    doThrow(new IllegalStateException("db down")).when(lookups).vendorHasActiveLocation("V1");
    assertTrue(InvoiceInboxVendorAddressRefresh.hasActiveLocation("V1", asked()));
    doReturn(false).when(lookups).vendorHasActiveLocation("V1");
    assertFalse(InvoiceInboxVendorAddressRefresh.hasActiveLocation("V1", asked()));
  }

  @Test
  @DisplayName("isStale: another state or another location, never an UNKNOWN reading")
  void staleMeansAnotherStateOrLocation() throws Exception {
    Address present = new Address(AddressState.PRESENT, "LOC1");
    assertFalse(InvoiceInboxVendorAddressRefresh.isStale(linked("PRESENT", "LOC1"), present));
    assertTrue(InvoiceInboxVendorAddressRefresh.isStale(linked("MISSING", null), present));
    assertTrue(InvoiceInboxVendorAddressRefresh.isStale(linked("PRESENT", "OLD"), present));
    assertTrue(InvoiceInboxVendorAddressRefresh.isStale(linked("PRESENT", "LOC1"),
        new Address(AddressState.MISSING, null)));
    assertFalse(InvoiceInboxVendorAddressRefresh.isStale(linked("MISSING", null),
        new Address(AddressState.MISSING, null)));
    assertFalse(InvoiceInboxVendorAddressRefresh.isStale(linked("MISSING", null),
        new Address(AddressState.UNKNOWN, null)));
    assertFalse(InvoiceInboxVendorAddressRefresh.isStale(null, present));
  }

  // ── sync ────────────────────────────────────────────────────────────────────────────────────

  @Test
  @DisplayName("sync: a vendor that got its bill-to address since the review follows it and loses the draft")
  void anAddressAddedLaterIsFollowed() throws Exception {
    JSONObject vendor = linked("MISSING", null).put("addressDraft", new JSONObject().put("address", "x"));

    Sync sync = InvoiceInboxVendorAddressRefresh.sync(vendor, asked());

    assertTrue(sync.changed());
    assertTrue(sync.stampChanged());
    assertNull(sync.kind());
    assertEquals("PRESENT", vendor.getString("addressState"));
    assertEquals("LOC1", vendor.getString("locationId"));
    assertFalse(vendor.has("addressDraft"), "an address now exists: nothing is created");
  }

  @Test
  @DisplayName("sync: nothing to change when the stamp already says what the vendor has")
  void anUpToDateStampChangesNothing() throws Exception {
    JSONObject vendor = linked("PRESENT", "LOC1");

    Sync sync = InvoiceInboxVendorAddressRefresh.sync(vendor, asked());

    assertFalse(sync.changed());
    assertFalse(sync.stampChanged());
    assertNull(sync.kind());
    assertEquals(linked("PRESENT", "LOC1").toString(), vendor.toString());
  }

  @Test
  @DisplayName("sync: an UNKNOWN reading (no lookups, a failure) changes nothing and says nothing")
  void anUnknownReadingChangesNothing() throws Exception {
    JSONObject vendor = linked("MISSING", null);
    when(lookups.vendorAddress("V1")).thenReturn(new Address(AddressState.UNKNOWN, null));

    Sync fromUnknown = InvoiceInboxVendorAddressRefresh.sync(vendor, asked());
    Sync noLookups = InvoiceInboxVendorAddressRefresh.sync(vendor, Optional.empty());

    assertFalse(fromUnknown.changed());
    assertNull(fromUnknown.kind());
    assertFalse(noLookups.changed());
    assertEquals(linked("MISSING", null).toString(), vendor.toString());
  }

  @Test
  @DisplayName("sync: a vendor with no location at all is offered the draft of the printed address (flag off: whole line)")
  void aLocationlessVendorIsOfferedADraft() throws Exception {
    noBillTo(false);
    JSONObject vendor = linked("MISSING", null);

    Sync sync = InvoiceInboxVendorAddressRefresh.sync(vendor, asked());

    assertTrue(sync.changed());
    assertFalse(sync.stampChanged(), "the stamp was right already");
    assertEquals("noLocation", sync.kind());
    JSONObject draft = vendor.getJSONObject("addressDraft");
    assertEquals("Calle Mayor 45", draft.getString("address"));
    assertEquals("Madrid", draft.getString("city"));
    assertFalse(draft.has("buildingNumber"));
  }

  @Test
  @DisplayName("sync: with the structured flag on the offered draft carries the split line")
  void theOfferedDraftFollowsTheFlag() throws Exception {
    flagOnIs(true);
    noBillTo(false);
    JSONObject vendor = linked("MISSING", null);

    InvoiceInboxVendorAddressRefresh.sync(vendor, asked());

    JSONObject draft = vendor.getJSONObject("addressDraft");
    assertEquals("Calle Mayor", draft.getString("address"));
    assertEquals("45", draft.getString("buildingNumber"));
  }

  @Test
  @DisplayName("sync: an existing draft (it may hold the person's edits) is never overwritten")
  void anExistingDraftIsNeverOverwritten() throws Exception {
    noBillTo(false);
    JSONObject edited = new JSONObject().put("address", "Mi calle editada 7");
    JSONObject vendor = linked("MISSING", null).put("addressDraft", edited);

    Sync sync = InvoiceInboxVendorAddressRefresh.sync(vendor, asked());

    assertFalse(sync.changed());
    assertEquals("noLocation", sync.kind());
    assertEquals("Mi calle editada 7", vendor.getJSONObject("addressDraft").getString("address"));
  }

  @Test
  @DisplayName("sync: a document that prints no address offers no draft, and the reason is still noLocation")
  void nothingPrintedNoDraft() throws Exception {
    noBillTo(false);
    JSONObject vendor = linked("MISSING", null);
    vendor.put("extracted", new JSONObject().put("name", "Acme").put("email", "a@b.c"));

    Sync sync = InvoiceInboxVendorAddressRefresh.sync(vendor, asked());

    assertFalse(sync.changed());
    assertEquals("noLocation", sync.kind());
    assertFalse(vendor.has("addressDraft"));
  }

  @Test
  @DisplayName("sync: a vendor whose locations are none a bill-to one is notBillTo and holds no draft (a stale one is dropped)")
  void notBillToHoldsNoDraft() throws Exception {
    noBillTo(true);
    JSONObject plain = linked("MISSING", null);
    JSONObject stale = linked("MISSING", null).put("addressDraft", new JSONObject().put("address", "x"));

    Sync none = InvoiceInboxVendorAddressRefresh.sync(plain, asked());
    Sync dropped = InvoiceInboxVendorAddressRefresh.sync(stale, asked());

    assertFalse(none.changed());
    assertEquals("notBillTo", none.kind());
    assertFalse(plain.has("addressDraft"));
    assertTrue(dropped.changed());
    assertEquals("notBillTo", dropped.kind());
    assertFalse(stale.has("addressDraft"));
  }

  private void unwritable() {
    when(lookups.vendorOrganizationWritable("V1")).thenReturn(false);
  }

  @Test
  @DisplayName("sync: a locationless vendor of an organization the user cannot write is offered no draft (the reason stays noLocation)")
  void anUnwritableOrganizationIsOfferedNoDraft() throws Exception {
    noBillTo(false);
    unwritable();
    JSONObject vendor = linked("MISSING", null);

    Sync sync = InvoiceInboxVendorAddressRefresh.sync(vendor, asked());

    assertFalse(sync.changed());
    assertEquals("noLocation", sync.kind());
    assertFalse(vendor.has("addressDraft"));
  }

  @Test
  @DisplayName("sync: a stale draft of such a vendor is removed, and that counts as a change to store")
  void aStaleDraftIsRemovedWhenTheOrganizationIsNotWritable() throws Exception {
    noBillTo(false);
    unwritable();
    JSONObject vendor = linked("MISSING", null).put("addressDraft",
        new JSONObject().put("address", "Calle Mayor 45").put("city", "Madrid"));

    Sync sync = InvoiceInboxVendorAddressRefresh.sync(vendor, asked());

    assertTrue(sync.changed());
    assertFalse(sync.stampChanged());
    assertEquals("noLocation", sync.kind());
    assertFalse(vendor.has("addressDraft"));
  }

  @Test
  @DisplayName("sync: the draft returns once the organization can be written")
  void theDraftIsOfferedAgainWhenTheOrganizationIsWritable() throws Exception {
    noBillTo(false);
    JSONObject vendor = linked("MISSING", null);
    unwritable();
    InvoiceInboxVendorAddressRefresh.sync(vendor, asked());
    assertFalse(vendor.has("addressDraft"));
    when(lookups.vendorOrganizationWritable("V1")).thenReturn(true);

    Sync sync = InvoiceInboxVendorAddressRefresh.sync(vendor, asked());

    assertTrue(sync.changed());
    assertTrue(vendor.has("addressDraft"));
  }

  @Test
  @DisplayName("creatable: the lookups' answer, false when nothing can be asked or the question fails")
  void creatableIsTotal() {
    assertTrue(InvoiceInboxVendorAddressRefresh.creatable("V1", asked()));
    unwritable();
    assertFalse(InvoiceInboxVendorAddressRefresh.creatable("V1", asked()));
    assertFalse(InvoiceInboxVendorAddressRefresh.creatable("", asked()));
    assertFalse(InvoiceInboxVendorAddressRefresh.creatable(null, asked()));
    assertFalse(InvoiceInboxVendorAddressRefresh.creatable("V1", Optional.empty()));
    assertFalse(InvoiceInboxVendorAddressRefresh.creatable("V1", null));
    when(lookups.vendorOrganizationWritable("V1")).thenThrow(new IllegalStateException("down"));
    assertFalse(InvoiceInboxVendorAddressRefresh.creatable("V1", asked()));
  }

  @Test
  @DisplayName("overlay: such a vendor is noLocation, not creatable, with no draft in the answer")
  void theOverlayOffersNothingForAnUnwritableOrganization() throws Exception {
    noBillTo(false);
    unwritable();
    JSONObject vendor = linked("PRESENT", "OLD").put("addressDraft",
        new JSONObject().put("address", "Calle Mayor 45"));

    InvoiceInboxVendorAddressRefresh.overlay(documentOf(vendor), asked());

    assertEquals("noLocation", vendor.getString("addressMissingKind"));
    assertFalse(vendor.getBoolean("addressCreatable"));
    assertFalse(vendor.has("addressDraft"));
  }

  @Test
  @DisplayName("vendorWritable: the vendor's organization must be one the user may write; * never, an unknown vendor never")
  void vendorWritableFollowsTheOrganizationOfTheVendor() {
    OBDal dal = mock(OBDal.class);
    BusinessPartner partner = mock(BusinessPartner.class);
    Organization org = mock(Organization.class);
    when(partner.getOrganization()).thenReturn(org);
    when(dal.get(BusinessPartner.class, "V1")).thenReturn(partner);
    OBContext current = mock(OBContext.class);
    context.when(OBContext::getOBContext).thenReturn(current);
    try (MockedStatic<OBDal> dalStatic = mockStatic(OBDal.class);
        MockedStatic<InvoiceInboxUploadEndpoint> endpoint =
            mockStatic(InvoiceInboxUploadEndpoint.class)) {
      dalStatic.when(OBDal::getInstance).thenReturn(dal);
      endpoint.when(() -> InvoiceInboxUploadEndpoint.isWritableOrganization(any(), eq("ORG-OK")))
          .thenReturn(true);
      endpoint.when(() -> InvoiceInboxUploadEndpoint.isWritableOrganization(any(), eq("0")))
          .thenReturn(false);

      when(org.getId()).thenReturn("ORG-OK");
      assertTrue(InvoiceInboxVendorAddressRefresh.vendorWritable("V1"));
      when(org.getId()).thenReturn("0");
      assertFalse(InvoiceInboxVendorAddressRefresh.vendorWritable("V1"));
      assertFalse(InvoiceInboxVendorAddressRefresh.vendorWritable("UNKNOWN"));
      assertFalse(InvoiceInboxVendorAddressRefresh.vendorWritable(""));
      assertFalse(InvoiceInboxVendorAddressRefresh.vendorWritable(null));
    }
  }

  // ── the review read ─────────────────────────────────────────────────────────────────────────

  @Test
  @DisplayName("overlay: the live stamp and the read-time keys, in memory; creatable only with no location and a draft")
  void theOverlayAnswersTheLiveAddress() throws Exception {
    noBillTo(false);
    JSONObject creatable = linked("PRESENT", "OLD");
    JSONObject document = documentOf(creatable);

    InvoiceInboxVendorAddressRefresh.overlay(document, asked());

    assertEquals("MISSING", creatable.getString("addressState"));
    assertTrue(creatable.isNull("locationId"));
    assertEquals("noLocation", creatable.getString("addressMissingKind"));
    assertTrue(creatable.getBoolean("addressCreatable"));
    assertTrue(creatable.has("addressDraft"));
  }

  @Test
  @DisplayName("overlay: not creatable for notBillTo, for a vendor with an address, or with no address printed")
  void theOverlayDoesNotOfferWhatCannotBeCreated() throws Exception {
    noBillTo(true);
    JSONObject notBillTo = linked("MISSING", null);
    InvoiceInboxVendorAddressRefresh.overlay(documentOf(notBillTo), asked());
    assertEquals("notBillTo", notBillTo.getString("addressMissingKind"));
    assertFalse(notBillTo.getBoolean("addressCreatable"));

    when(lookups.vendorAddress("V1")).thenReturn(new Address(AddressState.PRESENT, "LOC1"));
    JSONObject present = linked("MISSING", null).put("addressMissingKind", "noLocation");
    InvoiceInboxVendorAddressRefresh.overlay(documentOf(present), asked());
    assertFalse(present.has("addressMissingKind"), "a stale reason is removed");
    assertFalse(present.getBoolean("addressCreatable"));
    assertEquals("PRESENT", present.getString("addressState"));

    noBillTo(false);
    JSONObject blank = linked("MISSING", null).put("extracted", new JSONObject().put("name", "A"));
    InvoiceInboxVendorAddressRefresh.overlay(documentOf(blank), asked());
    assertEquals("noLocation", blank.getString("addressMissingKind"));
    assertFalse(blank.getBoolean("addressCreatable"), "nothing printed to create it from");
  }

  @Test
  @DisplayName("overlay: a vendor that is not linked is left alone; a failing lookup changes nothing")
  void theOverlayIsTotal() throws Exception {
    JSONObject newVendor = new JSONObject().put("state", "new").put("extracted", new JSONObject());
    InvoiceInboxVendorAddressRefresh.overlay(documentOf(newVendor), asked());
    // only the suggested tax id key is added (for a vendor to create); no address key is
    assertEquals(new JSONObject().put("state", "new")
        .put("extracted", new JSONObject().put("taxIdKey", "1")).toString(), newVendor.toString());

    doThrow(new IllegalStateException("db down")).when(lookups).vendorAddress("V1");
    JSONObject vendor = linked("MISSING", null);
    InvoiceInboxVendorAddressRefresh.overlay(documentOf(vendor), asked());
    assertFalse(vendor.has("addressMissingKind"));
    assertEquals("MISSING", vendor.getString("addressState"));

    InvoiceInboxVendorAddressRefresh.overlay(null, asked());
    InvoiceInboxVendorAddressRefresh.overlay(new JSONObject(), asked());
    verify(lookups, never()).vendorHasActiveLocation("ZZ");
  }

  @Test
  @DisplayName("overlay: a new vendor stored without the tax id key is answered with the suggestion; a stored key is never touched")
  void theOverlaySeedsTheTaxIdKeyOfALegacyNewVendor() throws Exception {
    when(lookups.countryFactsByPrinted("Argentina")).thenReturn(
        Optional.of(new OcrLookups.CountryFacts("AR", false)));
    JSONObject legacy = new JSONObject().put("state", "new").put("extracted",
        new JSONObject().put("name", "Acme").put("taxId", "30715648233").put("country", "Argentina"));
    JSONObject keyed = new JSONObject().put("state", "new").put("extracted",
        new JSONObject().put("name", "Acme").put("country", "Argentina").put("taxIdKey", "3"));
    JSONObject unresolved = new JSONObject().put("state", "new").put("extracted",
        new JSONObject().put("name", "Acme").put("country", "Narnia"));

    InvoiceInboxVendorAddressRefresh.overlay(documentOf(legacy), asked());
    InvoiceInboxVendorAddressRefresh.overlay(documentOf(keyed), asked());
    InvoiceInboxVendorAddressRefresh.overlay(documentOf(unresolved), asked());
    JSONObject noLookups = new JSONObject().put("state", "new").put("extracted",
        new JSONObject().put("name", "Acme").put("taxId", "DE811128135"));
    InvoiceInboxVendorAddressRefresh.overlay(documentOf(noLookups), Optional.empty());

    assertEquals("4", legacy.getJSONObject("extracted").getString("taxIdKey"));
    assertEquals("3", keyed.getJSONObject("extracted").getString("taxIdKey"));
    assertEquals("1", unresolved.getJSONObject("extracted").getString("taxIdKey"));
    assertEquals("2", noLookups.getJSONObject("extracted").getString("taxIdKey"),
        "without lookups the tax id prefix alone still suggests");
  }

  @Test
  @DisplayName("overlay: a linked vendor gets no tax id key, only a vendor to create has one")
  void theOverlayDoesNotSeedAKeyOnALinkedVendor() throws Exception {
    JSONObject vendor = linked("PRESENT", "LOC1");

    InvoiceInboxVendorAddressRefresh.overlay(documentOf(vendor), asked());

    assertFalse(vendor.getJSONObject("extracted").has("taxIdKey"));
  }
}
