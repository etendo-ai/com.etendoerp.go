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

import static com.etendoerp.go.schemaforge.InvoiceInboxCommittedFixtures.CLIENT_ID;
import static com.etendoerp.go.schemaforge.InvoiceInboxCommittedFixtures.ID;
import static com.etendoerp.go.schemaforge.InvoiceInboxCommittedFixtures.ORG_ID;
import static com.etendoerp.go.schemaforge.InvoiceInboxCommittedFixtures.OTHER_CLIENT_ID;
import static com.etendoerp.go.schemaforge.InvoiceInboxCommittedFixtures.ROLE_ID;
import static com.etendoerp.go.schemaforge.InvoiceInboxCommittedFixtures.USER_ID;
import static com.etendoerp.go.schemaforge.InvoiceInboxCommittedFixtures.cif;
import static com.etendoerp.go.schemaforge.InvoiceInboxCommittedFixtures.insertAddress;
import static com.etendoerp.go.schemaforge.InvoiceInboxCommittedFixtures.insertVendor;
import static com.etendoerp.go.schemaforge.InvoiceInboxCommittedFixtures.plain;
import static com.etendoerp.go.schemaforge.InvoiceInboxCommittedFixtures.text;
import static com.etendoerp.go.schemaforge.InvoiceInboxCommittedFixtures.update;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.openbravo.base.secureApp.VariablesSecureApp;
import org.openbravo.base.weld.test.WeldBaseTest;
import org.openbravo.client.kernel.RequestContext;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.test.base.mock.HttpServletRequestMock;

import com.etendoerp.go.common.GoAccountResolver;
import com.etendoerp.go.featureflags.GoFeatureFlags;
import com.etendoerp.go.schemaforge.data.IncomingDocument;
import com.etendoerp.go.schemaforge.util.NeoAccessHelper;
import com.etendoerp.go.schemaforge.util.NeoDateFormat;
import com.etendoerp.go.schemaforge.util.NeoExtensionIndex;

/**
 * The address of a LINKED vendor against the real database (ETP-6843 CP-01): the review read that
 * answers the live address and writes nothing, the write paths that store it (apply, a re-pick of the
 * vendor, mark-reviewed, the server's own refresh), the {@code linkedVendorAddress} operation on the
 * draft, and the confirmation that creates the location for an existing vendor that has none, or
 * refuses when it has locations that are none an invoice one.
 *
 * <p>Everything runs in the test transaction and is rolled back, nothing is committed (the
 * completion, the original file, the telemetry, the timing freeze and the re-link of the siblings
 * are stubbed as in {@link InvoiceInboxConfirmIntegrationTest}; the structured-address flag and the
 * account are stubbed so each case runs with the flag it names). Fixtures are native inserts on the
 * session's own connection; the counts of vendors, locations, products and invoices before and after
 * are compared.</p>
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxVendorAddressRefresh
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxLiveChecks
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxConfirmChecks
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxConfirmWork
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxApplyResolution
 * @covers com.etendoerp.go.schemaforge.ocr.InboxAddressDraft
 */
public class InvoiceInboxLinkedAddressIntegrationTest extends WeldBaseTest {

  private static final String ERROR = "error";
  private static final String CODE = "code";
  private static final String DOCUMENT = "document";
  private static final String HEADER = "header";
  private static final String VENDOR = "vendor";
  private static final String DRAFT = "addressDraft";
  private static final String STATE = "state";
  private static final String UPDATED = "updated";
  private static final String UNITED_STATES = "United States";
  private static final String REGION_CA = "103";

  private final String marker = "etgo-linkaddr-it-" + UUID.randomUUID().toString().substring(0, 8);
  private final AtomicBoolean structured = new AtomicBoolean(false);
  private int counter;
  private String before;
  private MockedStatic<NeoAccessHelper> access;
  private MockedStatic<InvoiceCompletionService> completion;
  private MockedStatic<InvoiceInboxConfirmAttachment> attachment;
  private MockedStatic<InvoiceInboxTelemetry> telemetry;
  private MockedStatic<InvoiceInboxTiming> timing;
  private MockedStatic<InvoiceInboxSiblingRelink> siblingRelink;
  private MockedStatic<GoFeatureFlags> flags;
  private MockedStatic<GoAccountResolver> accounts;

  @Before
  public void prepare() {
    NeoExtensionIndex.invalidate();
    OBContext.clearAdminModeStack();
    OBContext.setOBContext(USER_ID, ROLE_ID, CLIENT_ID, ORG_ID);
    HttpServletRequestMock.setRequestMockInRequestContext(
        new VariablesSecureApp(USER_ID, CLIENT_ID, ORG_ID, ROLE_ID, "en_US"));
    before = InvoiceInboxCommittedFixtures.snapshot();
    access = Mockito.mockStatic(NeoAccessHelper.class, inv -> {
      if ("hasWindowAccess".equals(inv.getMethod().getName()) && inv.getArguments().length == 2) {
        return true;
      }
      return inv.callRealMethod();
    });
    completion = Mockito.mockStatic(InvoiceCompletionService.class);
    attachment = Mockito.mockStatic(InvoiceInboxConfirmAttachment.class);
    telemetry = Mockito.mockStatic(InvoiceInboxTelemetry.class);
    timing = Mockito.mockStatic(InvoiceInboxTiming.class, inv -> "freezeAtConfirm".equals(
        inv.getMethod().getName()) ? InvoiceInboxTiming.Times.NONE : inv.callRealMethod());
    siblingRelink = Mockito.mockStatic(InvoiceInboxSiblingRelink.class);
    accounts = Mockito.mockStatic(GoAccountResolver.class,
        inv -> "currentAccountEmail".equals(inv.getMethod().getName()) ? "acme@example.com"
            : inv.callRealMethod());
    flags = Mockito.mockStatic(GoFeatureFlags.class, inv -> {
      if ("isEnabled".equals(inv.getMethod().getName()) && inv.getArguments().length >= 1
          && GoFeatureFlags.FLAG_STRUCTURED_ADDRESS_FOR_SEPA.equals(inv.getArguments()[0])) {
        return structured.get();
      }
      return inv.callRealMethod();
    });
  }

  @After
  public void cleanUp() {
    RequestContext.get().setRequest(null);
    NeoExtensionIndex.invalidate();
    flags.close();
    accounts.close();
    siblingRelink.close();
    timing.close();
    telemetry.close();
    attachment.close();
    completion.close();
    access.close();
    OBDal.getInstance().rollbackAndClose();
    OBContext.setOBContext((OBContext) null);
    OBContext.setOBContext(USER_ID, ROLE_ID, CLIENT_ID, ORG_ID);
    try {
      assertEquals("the spec left a trace in the database", before,
          InvoiceInboxCommittedFixtures.snapshot());
    } finally {
      OBDal.getInstance().rollbackAndClose();
      OBContext.setOBContext((OBContext) null);
    }
  }

  // ======================================================================== the review read

  @Test
  public void theReadAnswersTheLiveAddressAndWritesNothing() throws Exception {
    // the vendor got its bill-to address in Contacts after the document was read
    String vendorId = vendor();
    insertAddress(vendorId, marker);
    String id = row("PENDING_REVIEW", false, linked(vendorId, "MISSING", null));
    Snapshot stored = snapshot(id);

    JSONObject answer = InvoiceInboxReview.review(id).getBody();

    JSONObject vendor = vendorOf(answer);
    assertEquals("PRESENT", vendor.getString("addressState"));
    assertFalse(vendor.isNull("locationId"));
    assertFalse(vendor.getBoolean("addressCreatable"));
    assertFalse(vendor.has("addressMissingKind"));
    assertFalse(vendor.has(DRAFT));
    assertFalse(missing(answer).contains("vendorAddress"));
    assertEquals("the read stores nothing", stored, snapshot(id));
  }

  @Test
  public void aVendorWithNoLocationAtAllIsCreatableFromThePrintedAddressAndTheReadWritesNothing()
      throws Exception {
    String vendorId = vendor();
    String id = row("PENDING_REVIEW", false, linked(vendorId, "MISSING", null));
    Snapshot stored = snapshot(id);

    JSONObject answer = InvoiceInboxReview.review(id).getBody();

    JSONObject vendor = vendorOf(answer);
    assertEquals("noLocation", vendor.getString("addressMissingKind"));
    assertTrue(vendor.getBoolean("addressCreatable"));
    JSONObject draft = vendor.getJSONObject(DRAFT);
    assertEquals("Calle Mayor 1", draft.getString("address"));
    assertEquals("50004", draft.getString("postalCode"));
    assertEquals("Zaragoza", draft.getString("city"));
    assertFalse("a complete draft: the confirmation can create the address",
        missing(answer).contains("vendorAddress"));
    assertEquals("the draft is in the answer only", stored, snapshot(id));
    assertFalse(stored(id).getJSONObject(HEADER).getJSONObject(VENDOR).has(DRAFT));
  }

  @Test
  public void aVendorWhoseLocationsAreNoneBillToIsNotCreatableAndStaysMissing() throws Exception {
    String vendorId = vendor();
    insertAddress(vendorId, marker, false, true);
    String id = row("PENDING_REVIEW", false, linked(vendorId, "MISSING", null));
    Snapshot stored = snapshot(id);

    JSONObject answer = InvoiceInboxReview.review(id).getBody();

    JSONObject vendor = vendorOf(answer);
    assertEquals("notBillTo", vendor.getString("addressMissingKind"));
    assertFalse(vendor.getBoolean("addressCreatable"));
    assertFalse(vendor.has(DRAFT));
    assertTrue(missing(answer).contains("vendorAddress"));
    assertEquals(stored, snapshot(id));
  }

  @Test
  public void anInactiveLocationDoesNotCountSoTheVendorIsStillCreatable() throws Exception {
    String vendorId = vendor();
    insertAddress(vendorId, marker, true, false);
    String id = row("PENDING_REVIEW", false, linked(vendorId, "MISSING", null));

    JSONObject vendor = vendorOf(InvoiceInboxReview.review(id).getBody());

    assertEquals("noLocation", vendor.getString("addressMissingKind"));
    assertTrue(vendor.getBoolean("addressCreatable"));
  }

  @Test
  public void aDocumentThatPrintsNoAddressIsNotCreatableAndStaysMissing() throws Exception {
    String vendorId = vendor();
    String id = row("PENDING_REVIEW", false, withoutPrintedAddress(linked(vendorId, "MISSING",
        null)));

    JSONObject answer = InvoiceInboxReview.review(id).getBody();

    JSONObject vendor = vendorOf(answer);
    assertEquals("noLocation", vendor.getString("addressMissingKind"));
    assertFalse(vendor.getBoolean("addressCreatable"));
    assertFalse(vendor.has(DRAFT));
    assertTrue(missing(answer).contains("vendorAddress"));
  }

  @Test
  public void anIncompleteDraftKeepsTheAddressMissingWithTheFieldsToFillWhenTheFlagIsOn()
      throws Exception {
    structured.set(true);
    String vendorId = vendor();
    JSONObject block = linked(vendorId, "MISSING", null);
    block.getJSONObject("extracted").put("city", "");
    String id = row("PENDING_REVIEW", false, block);

    JSONObject answer = InvoiceInboxReview.review(id).getBody();

    assertTrue(missing(answer).contains("vendorAddress"));
    JSONObject detail = answer.getJSONObject(DOCUMENT).getJSONObject("validation")
        .getJSONObject("missingDetail").getJSONObject("vendorAddress");
    assertEquals("city", detail.getJSONArray("fields").getString(0));
  }

  @Test
  public void aVendorThatIsNotLinkedGetsNoAddressKeys() throws Exception {
    String id = row("PENDING_REVIEW", false, InvoiceInboxCommittedFixtures.newVendor(
        marker + " Nuevo", taxId()));

    JSONObject vendor = vendorOf(InvoiceInboxReview.review(id).getBody());

    assertEquals("new", vendor.getString(STATE));
    assertFalse(vendor.has("addressCreatable"));
    assertFalse(vendor.has("addressMissingKind"));
    assertFalse(vendor.has(DRAFT));
  }

  @Test
  public void aLocationOfAnotherClientOnTheVendorIsNeverCounted() throws Exception {
    String vendorId = vendor();
    String location = plain("SELECT get_uuid()");
    update("INSERT INTO c_location (c_location_id, ad_client_id, ad_org_id, createdby, updatedby,"
        + " address1, city, postal, c_country_id) VALUES (:id, :client, '0', :user, :user,"
        + " :address, 'Madrid', '28001', '106')", ID, location, "client", OTHER_CLIENT_ID, "user",
        USER_ID, "address", marker + " foreign loc");
    update("INSERT INTO c_bpartner_location (c_bpartner_location_id, ad_client_id, ad_org_id,"
        + " createdby, updatedby, name, c_bpartner_id, c_location_id) VALUES (get_uuid(), :client,"
        + " '0', :user, :user, 'Foreign', :vendor, :location)", "client", OTHER_CLIENT_ID, "user",
        USER_ID, "vendor", vendorId, "location", location);
    String id = row("PENDING_REVIEW", false, linked(vendorId, "MISSING", null));

    JSONObject vendor = vendorOf(InvoiceInboxReview.review(id).getBody());

    assertEquals("noLocation", vendor.getString("addressMissingKind"));
    assertTrue(vendor.getBoolean("addressCreatable"));
  }

  // ======================================================================== the write paths

  @Test
  public void anEditStoresTheRefreshedStampAndMovesTheToken() throws Exception {
    String vendorId = vendor();
    insertAddress(vendorId, marker);
    String id = row("PENDING_REVIEW", false, linked(vendorId, "MISSING", null));
    String token = tokenOf(id);
    InvoiceInboxCommittedFixtures.awaitClockAdvance(2);

    NeoResponse answer = apply(id, token, new JSONObject().put("op", "setHeader")
        .put("documentNo", "EDIT-2"));

    assertEquals(answer.getBody().toString(), 200, answer.getHttpStatus());
    JSONObject vendor = stored(id).getJSONObject(HEADER).getJSONObject(VENDOR);
    assertEquals("PRESENT", vendor.getString("addressState"));
    assertFalse(vendor.isNull("locationId"));
    assertNotEquals(token, tokenOf(id));
    assertEquals("Y", column("adjusted", id));
  }

  @Test
  public void pickingTheLinkedVendorAgainRefreshesItsAddressWithoutAdjustingTheDocument()
      throws Exception {
    String vendorId = vendor();
    insertAddress(vendorId, marker);
    String id = row("PENDING_REVIEW", false, linked(vendorId, "MISSING", null));
    String token = tokenOf(id);
    InvoiceInboxCommittedFixtures.awaitClockAdvance(2);

    NeoResponse answer = apply(id, token, new JSONObject().put("op", "selectVendor")
        .put(ID, vendorId));

    assertEquals(answer.getBody().toString(), 200, answer.getHttpStatus());
    JSONObject vendor = stored(id).getJSONObject(HEADER).getJSONObject(VENDOR);
    assertEquals("PRESENT", vendor.getString("addressState"));
    assertNotEquals("the row moved", token, tokenOf(id));
    assertEquals("the person adjusted nothing", "N", column("adjusted", id));
  }

  @Test
  public void pickingTheLinkedVendorAgainWhenNothingIsStaleChangesNothing() throws Exception {
    String vendorId = vendor();
    insertAddress(vendorId, marker);
    String id = row("PENDING_REVIEW", false, linked(vendorId, "MISSING", null));
    apply(id, tokenOf(id), new JSONObject().put("op", "selectVendor").put(ID, vendorId));
    Snapshot stored = snapshot(id);
    InvoiceInboxCommittedFixtures.awaitClockAdvance(2);

    NeoResponse answer = apply(id, tokenOf(id), new JSONObject().put("op", "selectVendor")
        .put(ID, vendorId));

    assertEquals(answer.getBody().toString(), 200, answer.getHttpStatus());
    assertEquals("a re-pick of an up to date vendor writes nothing", stored, snapshot(id));
  }

  @Test
  public void pickingAnotherVendorDropsTheEditedDraftAndOffersTheDraftOfTheNewOne()
      throws Exception {
    String first = vendor();
    String second = insertVendor(CLIENT_ID, ORG_ID, marker + " Segundo", taxId2());
    JSONObject block = linked(first, "MISSING", null);
    block.put(DRAFT, new JSONObject().put("address", "Calle editada 77"));
    String id = row("PENDING_REVIEW", false, block);

    NeoResponse answer = apply(id, tokenOf(id), new JSONObject().put("op", "selectVendor")
        .put(ID, second));

    assertEquals(answer.getBody().toString(), 200, answer.getHttpStatus());
    JSONObject vendor = stored(id).getJSONObject(HEADER).getJSONObject(VENDOR);
    assertEquals(second, vendor.getString(ID));
    assertEquals("the draft of the previous vendor is gone, the new one gets the printed address",
        "Calle Mayor 1", vendor.getJSONObject(DRAFT).getString("address"));
  }

  @Test
  public void markReviewedStoresTheRefreshedStampAndStaysValid() throws Exception {
    String vendorId = vendor();
    insertAddress(vendorId, marker);
    String id = row("PENDING_REVIEW", false, linked(vendorId, "MISSING", null));
    String token = tokenOf(id);
    InvoiceInboxCommittedFixtures.awaitClockAdvance(2);

    NeoResponse answer = InvoiceInboxMarkReviewed.markReviewed(id,
        new JSONObject().put(UPDATED, token));

    assertEquals(answer.getBody().toString(), 200, answer.getHttpStatus());
    assertEquals("READY", column("status", id));
    assertEquals("Y", column("reviewed", id));
    assertEquals("PRESENT", stored(id).getJSONObject(HEADER).getJSONObject(VENDOR)
        .getString("addressState"));
    assertNotEquals(token, tokenOf(id));
  }

  @Test
  public void aReadyDocumentStaysReadyAndReviewedWhenTheServerRefreshesItsAddress()
      throws Exception {
    String vendorId = vendor();
    insertAddress(vendorId, marker);
    String id = row("READY", true, linked(vendorId, "MISSING", null));

    boolean stored = InvoiceInboxVendorAddressRefresh.refreshLocked(rowOf(id));

    assertTrue(stored);
    assertEquals("READY", column("status", id));
    assertEquals("Y", column("reviewed", id));
    assertEquals("N", column("adjusted", id));
    assertEquals("PRESENT", stored(id).getJSONObject(HEADER).getJSONObject(VENDOR)
        .getString("addressState"));
  }

  @Test
  public void aMissingFieldsErrorGoesBackToReviewOnceTheVendorHasItsAddress() throws Exception {
    String vendorId = vendor();
    insertAddress(vendorId, marker);
    String id = row("ERROR", false, linked(vendorId, "MISSING", null));
    update("UPDATE etgo_incoming_document SET error_code = 'MISSING_FIELDS' WHERE"
        + " etgo_incoming_document_id = :id", ID, id);
    OBDal.getInstance().refresh(rowOf(id));

    boolean stored = InvoiceInboxVendorAddressRefresh.refreshLocked(rowOf(id));

    assertTrue(stored);
    assertEquals("PENDING_REVIEW", column("status", id));
  }

  @Test
  public void aFailedConfirmationKeepsItsReasonAndItsDocument() throws Exception {
    String vendorId = vendor();
    insertAddress(vendorId, marker);
    String id = row("ERROR", false, linked(vendorId, "MISSING", null));
    update("UPDATE etgo_incoming_document SET error_code = 'CONFIRM_FAILED' WHERE"
        + " etgo_incoming_document_id = :id", ID, id);
    OBDal.getInstance().refresh(rowOf(id));
    Snapshot untouched = snapshot(id);

    boolean stored = InvoiceInboxVendorAddressRefresh.refreshLocked(rowOf(id));

    assertFalse(stored);
    assertEquals(untouched, snapshot(id));
  }

  @Test
  public void aRowThatIsAlreadyConfirmedIsNeverRefreshed() throws Exception {
    String vendorId = vendor();
    insertAddress(vendorId, marker);
    String id = row("CONFIRMED", true, linked(vendorId, "MISSING", null));
    Snapshot untouched = snapshot(id);

    assertFalse(InvoiceInboxVendorAddressRefresh.refreshLocked(rowOf(id)));

    assertEquals(untouched, snapshot(id));
  }

  // ======================================================================== linkedVendorAddress

  @Test
  public void anEditOfTheDraftStoresItAndMarksTheDocumentAdjustedWithoutWritingMasterData()
      throws Exception {
    String vendorId = vendor();
    String id = row("PENDING_REVIEW", false, linked(vendorId, "MISSING", null));
    long locations = count("c_location");
    String token = tokenOf(id);
    InvoiceInboxCommittedFixtures.awaitClockAdvance(2);

    NeoResponse answer = addressOp(id, token, new JSONObject().put("address", "Calle Nueva 5")
        .put("city", "Huesca"));

    assertEquals(answer.getBody().toString(), 200, answer.getHttpStatus());
    JSONObject draft = vendorOf(answer.getBody()).getJSONObject(DRAFT);
    assertEquals("Calle Nueva 5", draft.getString("address"));
    assertEquals("Huesca", draft.getString("city"));
    assertEquals("what the patch left alone is kept", "50004", draft.getString("postalCode"));
    assertEquals("Y", column("adjusted", id));
    assertNotEquals(token, tokenOf(id));
    assertEquals("Calle Nueva 5", stored(id).getJSONObject(HEADER).getJSONObject(VENDOR)
        .getJSONObject(DRAFT).getString("address"));
    assertEquals("an edit never creates the address", locations, count("c_location"));
  }

  @Test
  public void aPatchThatChangesNothingWritesNothing() throws Exception {
    String vendorId = vendor();
    JSONObject block = linked(vendorId, "MISSING", null);
    block.put(DRAFT, new JSONObject().put("address", "Calle Mayor 1").put("postalCode", "50004")
        .put("city", "Zaragoza"));
    String id = row("PENDING_REVIEW", false, block);
    Snapshot stored = snapshot(id);
    InvoiceInboxCommittedFixtures.awaitClockAdvance(2);

    NeoResponse answer = addressOp(id, tokenOf(id), new JSONObject().put("address", "Calle Mayor 1")
        .put("city", "Zaragoza"));

    assertEquals(answer.getBody().toString(), 200, answer.getHttpStatus());
    assertEquals(stored, snapshot(id));
    assertEquals("N", column("adjusted", id));
  }

  @Test
  public void theDraftHonoursTheColumnLengths() throws Exception {
    String vendorId = vendor();
    String id = row("PENDING_REVIEW", false, linked(vendorId, "MISSING", null));

    for (String[] tooLong : new String[][] { { "address", "a".repeat(61) },
        { "address2", "a".repeat(61) }, { "city", "c".repeat(61) },
        { "postalCode", "1".repeat(11) } }) {
      NeoResponse refused = addressOp(id, tokenOf(id), new JSONObject().put(tooLong[0], tooLong[1]));
      assertEquals(tooLong[0] + " " + refused.getBody(), 422, refused.getHttpStatus());
      assertEquals("invalid_value", refused.getBody().getJSONObject(ERROR).getString(CODE));
      assertEquals(tooLong[0], refused.getBody().getJSONObject(ERROR).getString("field"));
    }
    NeoResponse exact = addressOp(id, tokenOf(id), new JSONObject().put("address", "a".repeat(60))
        .put("city", "c".repeat(60)).put("postalCode", "1".repeat(10)));
    assertEquals(exact.getBody().toString(), 200, exact.getHttpStatus());
  }

  @Test
  public void theBuildingNumberAndNameAreHonouredOnlyWithTheStructuredFlag() throws Exception {
    String vendorId = vendor();
    String id = row("PENDING_REVIEW", false, linked(vendorId, "MISSING", null));
    JSONObject fields = new JSONObject().put("buildingNumber", "7B").put("buildingName", "Torre");

    NeoResponse off = addressOp(id, tokenOf(id), fields);

    assertEquals(off.getBody().toString(), 200, off.getHttpStatus());
    assertFalse("flag off: ignored, never stored", vendorOf(off.getBody()).getJSONObject(DRAFT)
        .has("buildingNumber"));
    assertEquals("nothing differed, so nothing adjusted", "N", column("adjusted", id));

    structured.set(true);
    NeoResponse on = addressOp(id, tokenOf(id), fields);

    assertEquals(on.getBody().toString(), 200, on.getHttpStatus());
    JSONObject draft = vendorOf(on.getBody()).getJSONObject(DRAFT);
    assertEquals("7B", draft.getString("buildingNumber"));
    assertEquals("Torre", draft.getString("buildingName"));
    assertEquals("Y", column("adjusted", id));

    NeoResponse tooLong = addressOp(id, tokenOf(id),
        new JSONObject().put("buildingNumber", "9".repeat(40)));
    assertEquals(tooLong.getBody().toString(), 422, tooLong.getHttpStatus());
    assertEquals("invalid_value", tooLong.getBody().getJSONObject(ERROR).getString(CODE));
  }

  @Test
  public void aRegionOfTheCountryOfTheDraftIsStoredWithItsName() throws Exception {
    String vendorId = vendor();
    String id = row("PENDING_REVIEW", false, linked(vendorId, "MISSING", null));

    NeoResponse answer = addressOp(id, tokenOf(id), new JSONObject()
        .put("countryName", UNITED_STATES).put("region", REGION_CA));

    assertEquals(answer.getBody().toString(), 200, answer.getHttpStatus());
    JSONObject draft = vendorOf(answer.getBody()).getJSONObject(DRAFT);
    assertEquals(UNITED_STATES, draft.getString("countryName"));
    assertEquals(REGION_CA, draft.getString("region"));
    assertEquals("CA", draft.getString("regionName"));
  }

  @Test
  public void aRegionThatDoesNotExistOrBelongsToAnotherCountryIsRefused() throws Exception {
    String vendorId = vendor();
    String id = row("PENDING_REVIEW", false, linked(vendorId, "MISSING", null));

    NeoResponse unknown = addressOp(id, tokenOf(id), new JSONObject().put("region", "NOPE"));
    NeoResponse foreign = addressOp(id, tokenOf(id), new JSONObject().put("region", REGION_CA));

    assertEquals(unknown.getBody().toString(), 422, unknown.getHttpStatus());
    assertEquals("unknown_region", unknown.getBody().getJSONObject(ERROR).getString(CODE));
    assertEquals(foreign.getBody().toString(), 422, foreign.getHttpStatus());
    assertEquals("region_country_mismatch", foreign.getBody().getJSONObject(ERROR).getString(CODE));
  }

  @Test
  public void aStaleRegionIsDroppedWhenTheCountryChanges() throws Exception {
    String vendorId = vendor();
    JSONObject block = linked(vendorId, "MISSING", null);
    block.put(DRAFT, new JSONObject().put("address", "Main St 1").put("city", "Fresno")
        .put("countryName", UNITED_STATES).put("region", REGION_CA).put("regionName", "CA"));
    String id = row("PENDING_REVIEW", false, block);

    NeoResponse answer = addressOp(id, tokenOf(id), new JSONObject().put("countryName", "Spain"));

    assertEquals(answer.getBody().toString(), 200, answer.getHttpStatus());
    JSONObject draft = vendorOf(answer.getBody()).getJSONObject(DRAFT);
    assertEquals("Spain", draft.getString("countryName"));
    assertFalse(draft.has("region"));
    assertFalse(draft.has("regionName"));
  }

  @Test
  public void theOperationIsRefusedWhenThereIsNoAddressToComplete() throws Exception {
    String linkedWithAddress = vendor();
    insertAddress(linkedWithAddress, marker);
    String notBillTo = insertVendor(CLIENT_ID, ORG_ID, marker + " NoBill", taxId2());
    insertAddress(notBillTo, marker + " nb", false, true);
    String withoutPrinted = insertVendor(CLIENT_ID, ORG_ID, marker + " NoPrint", taxId3());
    String[] ids = {
        row("PENDING_REVIEW", false, InvoiceInboxCommittedFixtures.newVendor(marker + " N", taxId())),
        row("PENDING_REVIEW", false, linked(linkedWithAddress, "PRESENT", locationOf(
            linkedWithAddress))),
        row("PENDING_REVIEW", false, linked(notBillTo, "MISSING", null)),
        row("PENDING_REVIEW", false, withoutPrintedAddress(linked(withoutPrinted, "MISSING",
            null))) };
    String[] why = { "not linked", "the vendor has an address", "locations but none bill-to",
        "nothing printed to complete" };

    for (int i = 0; i < ids.length; i++) {
      NeoResponse refused = addressOp(ids[i], tokenOf(ids[i]),
          new JSONObject().put("address", "Calle 9"));

      assertEquals(why[i] + " " + refused.getBody(), 422, refused.getHttpStatus());
      assertEquals(why[i], "address_not_editable",
          refused.getBody().getJSONObject(ERROR).getString(CODE));
    }
  }

  @Test
  public void theShapeOfTheOperationIsValidated() throws Exception {
    String vendorId = vendor();
    String id = row("PENDING_REVIEW", false, linked(vendorId, "MISSING", null));
    JSONObject[] bad = {
        new JSONObject().put("op", "linkedVendorAddress"),
        new JSONObject().put("op", "linkedVendorAddress").put("fields", "Calle 1"),
        new JSONObject().put("op", "linkedVendorAddress").put("fields",
            new JSONObject().put("name", "Not an address key")),
        new JSONObject().put("op", "linkedVendorAddress").put("fields",
            new JSONObject().put("email", "a@b.c")),
        new JSONObject().put("op", "linkedVendorAddress").put("id", vendorId).put("fields",
            new JSONObject().put("address", "x")) };

    for (JSONObject op : bad) {
      NeoResponse refused = apply(id, tokenOf(id), op);

      assertEquals(op + " " + refused.getBody(), 400, refused.getHttpStatus());
      assertEquals("invalid_request", refused.getBody().getJSONObject(ERROR).getString(CODE));
    }
  }

  // ======================================================================== the confirmation

  @Test
  public void aVendorWithNoLocationGetsTheAddressOfTheDocumentInTheSameUnitAsTheInvoice()
      throws Exception {
    String vendorId = vendor();
    String id = row("PENDING_REVIEW", false, linked(vendorId, "MISSING", null));
    long vendors = count("c_bpartner");

    NeoResponse answer = InvoiceInboxConfirm.confirm(id, null);

    assertEquals(answer.getBody().toString(), 200, answer.getHttpStatus());
    assertTrue(answer.getBody().getBoolean("createdVendorAddress"));
    assertFalse(answer.getBody().getBoolean("createdVendor"));
    assertEquals(vendors, count("c_bpartner"));
    assertEquals("one location for the vendor", "1", text(
        "SELECT count(*) FROM c_bpartner_location WHERE c_bpartner_id = :id", vendorId));
    String bpLocation = text("SELECT c_bpartner_location_id FROM c_bpartner_location WHERE"
        + " c_bpartner_id = :id", vendorId);
    assertEquals("Zaragoza, Calle Mayor 1", text(
        "SELECT name FROM c_bpartner_location WHERE c_bpartner_location_id = :id", bpLocation));
    assertEquals("Y", text("SELECT isbillto FROM c_bpartner_location WHERE"
        + " c_bpartner_location_id = :id", bpLocation));
    String locationId = text("SELECT c_location_id FROM c_bpartner_location WHERE"
        + " c_bpartner_location_id = :id", bpLocation);
    assertEquals("Calle Mayor 1", text("SELECT address1 FROM c_location WHERE c_location_id = :id",
        locationId));
    assertEquals("Zaragoza", text("SELECT city FROM c_location WHERE c_location_id = :id",
        locationId));
    assertEquals("50004", text("SELECT postal FROM c_location WHERE c_location_id = :id",
        locationId));
    assertEquals("a blank country is Spain", "106", text(
        "SELECT c_country_id FROM c_location WHERE c_location_id = :id", locationId));
    assertEquals("the new location is the bill-to of the invoice", bpLocation, text(
        "SELECT c_bpartner_location_id FROM c_invoice WHERE c_invoice_id = :id",
        answer.getBody().getJSONObject("invoice").getString(ID)));
    assertEquals("CONFIRMED", column("status", id));
  }

  @Test
  public void theNameOfTheCreatedLocationNeverStartsWithADotAndFollowsTheCityAndTheLine()
      throws Exception {
    String vendorId = vendor();
    JSONObject block = linked(vendorId, "MISSING", null);
    block.getJSONObject("extracted").put("city", "Malia\u00f1o")
        .put("address", "Pol\u00edgono La Cerrada, parcela, 9").put("postalCode", "39600");
    String id = row("PENDING_REVIEW", false, block);

    confirmed(id);

    String name = text("SELECT name FROM c_bpartner_location WHERE c_bpartner_id = :id", vendorId);
    assertEquals("Malia\u00f1o, Pol\u00edgono La Cerrada, parcela, 9", name);
    assertFalse(name.startsWith("."));
  }

  @Test
  public void withTheStructuredFlagOnTheLocationCarriesTheStructuredFields() throws Exception {
    structured.set(true);
    String vendorId = vendor();
    JSONObject block = linked(vendorId, "MISSING", null);
    block.getJSONObject("extracted").put("address", "Calle Mayor 45");
    String id = row("PENDING_REVIEW", false, block);

    confirmed(id);

    String locationId = text("SELECT c_location_id FROM c_bpartner_location WHERE"
        + " c_bpartner_id = :id", vendorId);
    assertEquals("Calle Mayor", text("SELECT em_obsepa_strtnm FROM c_location WHERE"
        + " c_location_id = :id", locationId));
    assertEquals("45", text("SELECT em_obsepa_bldgnb FROM c_location WHERE c_location_id = :id",
        locationId));
    assertEquals("the name follows the line as it is saved", "Zaragoza, Calle Mayor, 45",
        text("SELECT name FROM c_bpartner_location WHERE c_bpartner_id = :id", vendorId));
  }

  @Test
  public void aNewVendorWithAKilometreAddressIsStoredWholeWithSnAndNamedWithoutIt() throws Exception {
    // ETP-6843 CP-19 (product owner): a line ending in "km N" splits nothing; the empty number is s/n
    // in Address1, and the location name (as the SPA editor builds it) carries no s/n.
    structured.set(true);
    JSONObject block = InvoiceInboxCommittedFixtures.newVendor(marker + " Bodega, S.A.", taxId());
    block.getJSONObject("extracted").put("address", "Ruta Provincial 15 km 29,5")
        .put("city", "Agrelo, Luj\u00e1n de Cuyo (Mendoza)").put("postalCode", "5507");
    String id = row("PENDING_REVIEW", false, block);

    JSONObject answer = confirmed(id);

    assertTrue(answer.getBoolean("createdVendor"));
    String vendorId = text("SELECT c_bpartner_id FROM c_invoice WHERE c_invoice_id = :id",
        answer.getJSONObject("invoice").getString(ID));
    String locationId = text("SELECT c_location_id FROM c_bpartner_location WHERE"
        + " c_bpartner_id = :id", vendorId);
    assertEquals("Ruta Provincial 15 km 29,5, s/n", text(
        "SELECT address1 FROM c_location WHERE c_location_id = :id", locationId));
    assertEquals("Agrelo, Luj\u00e1n de Cuyo (Mendoza), Ruta Provincial 15 km 29,5", text(
        "SELECT name FROM c_bpartner_location WHERE c_bpartner_id = :id", vendorId));
    assertFalse(text("SELECT name FROM c_bpartner_location WHERE c_bpartner_id = :id", vendorId)
        .startsWith("."));
  }

  @Test
  public void theDraftTheUserEditedIsCreatedAsShownWithItsRegion() throws Exception {
    String vendorId = vendor();
    String id = row("PENDING_REVIEW", false, linked(vendorId, "MISSING", null));
    NeoResponse edited = addressOp(id, tokenOf(id), new JSONObject().put("address", "Main Street 9")
        .put("city", "Fresno").put("postalCode", "93650").put("countryName", UNITED_STATES)
        .put("region", REGION_CA));
    assertEquals(edited.getBody().toString(), 200, edited.getHttpStatus());

    NeoResponse answer = InvoiceInboxConfirm.confirm(id, new JSONObject().put(UPDATED,
        tokenOf(id)));

    assertEquals(answer.getBody().toString(), 200, answer.getHttpStatus());
    assertTrue(answer.getBody().getBoolean("createdVendorAddress"));
    String locationId = text("SELECT c_location_id FROM c_bpartner_location WHERE"
        + " c_bpartner_id = :id", vendorId);
    assertEquals("Main Street 9", text("SELECT address1 FROM c_location WHERE c_location_id = :id",
        locationId));
    assertEquals("Fresno", text("SELECT city FROM c_location WHERE c_location_id = :id",
        locationId));
    assertEquals("100", text("SELECT c_country_id FROM c_location WHERE c_location_id = :id",
        locationId));
    assertEquals(REGION_CA, text("SELECT c_region_id FROM c_location WHERE c_location_id = :id",
        locationId));
    assertEquals("Fresno, Main Street 9", text("SELECT name FROM c_bpartner_location WHERE"
        + " c_bpartner_id = :id", vendorId));
  }

  @Test
  public void aVendorWhoseLocationsAreNoneBillToIsRefusedAndNothingIsCreated() throws Exception {
    String vendorId = vendor();
    insertAddress(vendorId, marker, false, true);
    String id = row("PENDING_REVIEW", false, linked(vendorId, "MISSING", null));
    long locations = count("c_location");
    long bpLocations = count("c_bpartner_location");
    long invoices = count("c_invoice");

    NeoResponse refused = InvoiceInboxConfirm.confirm(id, null);

    assertEquals(refused.getBody().toString(), 422, refused.getHttpStatus());
    assertEquals("vendor_address_not_bill_to",
        refused.getBody().getJSONObject(ERROR).getString(CODE));
    assertEquals(locations, count("c_location"));
    assertEquals(bpLocations, count("c_bpartner_location"));
    assertEquals(invoices, count("c_invoice"));
    assertEquals("PENDING_REVIEW", column("status", id));
  }

  @Test
  public void aDocumentThatPrintsNoAddressIsRefusedAndNothingIsCreated() throws Exception {
    String vendorId = vendor();
    String id = row("PENDING_REVIEW", false, withoutPrintedAddress(linked(vendorId, "MISSING",
        null)));
    long locations = count("c_location");
    long invoices = count("c_invoice");

    NeoResponse refused = InvoiceInboxConfirm.confirm(id, null);

    assertEquals(refused.getBody().toString(), 422, refused.getHttpStatus());
    assertEquals("vendor_address_missing", refused.getBody().getJSONObject(ERROR).getString(CODE));
    assertEquals(locations, count("c_location"));
    assertEquals(invoices, count("c_invoice"));
  }

  @Test
  public void anIncompleteDraftIsRefusedWithTheFieldsWhenTheFlagIsOn() throws Exception {
    structured.set(true);
    String vendorId = vendor();
    JSONObject block = linked(vendorId, "MISSING", null);
    block.getJSONObject("extracted").put("city", "");
    String id = row("PENDING_REVIEW", false, block);
    long locations = count("c_location");

    NeoResponse refused = InvoiceInboxConfirm.confirm(id, null);

    assertEquals(refused.getBody().toString(), 422, refused.getHttpStatus());
    JSONObject error = refused.getBody().getJSONObject(ERROR);
    assertEquals("vendor_address_incomplete", error.getString(CODE));
    assertEquals("city", error.getJSONArray("fields").getString(0));
    assertEquals("all", error.getString("require"));
    assertEquals(locations, count("c_location"));
  }

  @Test
  public void anIncompleteDraftIsTheBareMissingAddressWhenTheFlagIsOff() throws Exception {
    String vendorId = vendor();
    JSONObject block = linked(vendorId, "MISSING", null);
    block.getJSONObject("extracted").put("country", "Narnia");
    String id = row("PENDING_REVIEW", false, block);

    NeoResponse refused = InvoiceInboxConfirm.confirm(id, null);

    assertEquals(refused.getBody().toString(), 422, refused.getHttpStatus());
    assertEquals("vendor_address_missing", refused.getBody().getJSONObject(ERROR).getString(CODE));
  }

  @Test
  public void aStaleStampIsRefreshedAndStoredByTheConfirmation() throws Exception {
    String vendorId = vendor();
    insertAddress(vendorId, marker);
    String id = row("PENDING_REVIEW", false, linked(vendorId, "MISSING", null));

    JSONObject answer = confirmed(id);

    assertFalse("the vendor had its address: nothing was created", answer.has("createdVendorAddress"));
    JSONObject vendor = stored(id).getJSONObject(HEADER).getJSONObject(VENDOR);
    assertEquals("PRESENT", vendor.getString("addressState"));
    assertEquals(text("SELECT c_bpartner_location_id FROM c_bpartner_location WHERE"
        + " c_bpartner_id = :id", vendorId), text(
            "SELECT c_bpartner_location_id FROM c_invoice WHERE c_invoice_id = :id",
            answer.getJSONObject("invoice").getString(ID)));
  }

  @Test
  public void aVendorOfAnotherClientIsNeverCompletedNorConfirmedAgainst() throws Exception {
    String foreign = insertVendor(OTHER_CLIENT_ID, "0", marker + " Foreign", taxId());
    String id = row("PENDING_REVIEW", false, linked(foreign, "MISSING", null));
    long locations = count("c_location");
    long invoices = count("c_invoice");

    NeoResponse refused = InvoiceInboxConfirm.confirm(id, null);

    assertEquals(refused.getBody().toString(), 422, refused.getHttpStatus());
    assertEquals("vendor_address_missing", refused.getBody().getJSONObject(ERROR).getString(CODE));
    assertEquals(locations, count("c_location"));
    assertEquals("0", text("SELECT count(*) FROM c_bpartner_location WHERE c_bpartner_id = :id",
        foreign));
    assertEquals(invoices, count("c_invoice"));
  }

  @Test
  public void aVendorExistsRefusalOfAVendorWithoutLocationsStoresTheDraftToo() throws Exception {
    // the two features meet: the silent link of the re-check hands the vendor over with its draft
    String vendorId = vendor();
    JSONObject block = InvoiceInboxCommittedFixtures.newVendor(marker + " Proveedor, S.L.",
        taxId());
    block.put("userCreated", true);
    String id = row("PENDING_REVIEW", false, block);

    NeoResponse refused = InvoiceInboxConfirm.confirm(id, null);

    assertEquals(refused.getBody().toString(), 409, refused.getHttpStatus());
    JSONObject error = refused.getBody().getJSONObject(ERROR);
    assertEquals("vendor_exists", error.getString(CODE));
    assertEquals(vendorId, error.getJSONObject(VENDOR).getString(ID));
    assertEquals("MISSING", error.getJSONObject(VENDOR).getString("addressState"));
    assertNotNull(stored(id).getJSONObject(HEADER).getJSONObject(VENDOR).optJSONObject(DRAFT));
  }

  // ------------------------------------------------------------------------ the organization of the vendor

  /** A new writable organization under the document's own one, the context built again to see it. */
  private String childOrganization(String suffix) {
    String org = InvoiceInboxCommittedFixtures.insertOrganization(marker + " " + suffix, true);
    // a ready organization cannot be moved in the tree: open it, move it, close it
    update("UPDATE ad_org SET isready = 'N' WHERE ad_org_id = :org", "org", org);
    update("UPDATE ad_treenode SET parent_id = :parent WHERE node_id = :org AND ad_tree_id ="
        + " (SELECT ad_tree_id FROM ad_tree WHERE ad_client_id = :client AND treetype = 'OO')",
        "parent", ORG_ID, "org", org, "client", CLIENT_ID);
    update("UPDATE ad_org SET isready = 'Y' WHERE ad_org_id = :org", "org", org);
    OBDal.getInstance().flush();
    OBContext.setOBContext((OBContext) null);
    OBContext.setOBContext(USER_ID, ROLE_ID, CLIENT_ID, ORG_ID);
    return org;
  }

  @Test
  public void aVendorOfTheStarOrganizationTheRoleCannotWriteGetsNoAddressCreated()
      throws Exception {
    String vendorId = insertVendor(CLIENT_ID, "0", marker + " Proveedor, S.L.", taxId());
    String id = row("PENDING_REVIEW", false, linked(vendorId, "MISSING", null));
    long locations = count("c_location");
    long bpLocations = count("c_bpartner_location");
    long invoices = count("c_invoice");
    assertFalse("the role does not write the * organization", InvoiceInboxUploadEndpoint
        .isWritableOrganization(OBContext.getOBContext(), "0"));

    NeoResponse refused = InvoiceInboxConfirm.confirm(id, null);

    assertEquals(refused.getBody().toString(), 422, refused.getHttpStatus());
    assertEquals("vendor_address_missing", refused.getBody().getJSONObject(ERROR).getString(CODE));
    assertEquals(locations, count("c_location"));
    assertEquals(bpLocations, count("c_bpartner_location"));
    assertEquals(invoices, count("c_invoice"));
  }

  /** A complete draft, as an earlier review of the document may have stored it. */
  private static JSONObject staleDraft() throws Exception {
    return new JSONObject().put("address", "Calle Mayor 1").put("postalCode", "50004")
        .put("city", "Zaragoza");
  }

  @Test
  public void aVendorOfTheStarOrganizationIsNotCreatableInTheReadEvenWithAStoredDraft()
      throws Exception {
    String vendorId = insertVendor(CLIENT_ID, "0", marker + " Proveedor, S.L.", taxId());
    String id = row("PENDING_REVIEW", false,
        linked(vendorId, "MISSING", null).put(DRAFT, staleDraft()));
    Snapshot stored = snapshot(id);

    JSONObject answer = InvoiceInboxReview.review(id).getBody();

    JSONObject vendor = vendorOf(answer);
    assertEquals("the vendor has no location at all", "noLocation",
        vendor.getString("addressMissingKind"));
    assertFalse("no form is offered for what the confirmation would refuse",
        vendor.getBoolean("addressCreatable"));
    assertFalse("the stale draft is not answered", vendor.has(DRAFT));
    assertTrue("the bare blocker", missing(answer).contains("vendorAddress"));
    assertFalse(answer.getJSONObject(DOCUMENT).getJSONObject("validation")
        .has("missingDetail"));
    assertEquals("the read stores nothing", stored, snapshot(id));
  }

  @Test
  public void aVendorOfAWritableOrganizationStaysCreatableNextToOneOfTheStarOrganization()
      throws Exception {
    String childOrg = childOrganization("creatable org");
    String writable = insertVendor(CLIENT_ID, childOrg, marker + " Proveedor, S.L.", taxId());
    String star = insertVendor(CLIENT_ID, "0", marker + " Star", taxId2());
    String writableRow = row("PENDING_REVIEW", false, linked(writable, "MISSING", null));
    String starRow = row("PENDING_REVIEW", false, linked(star, "MISSING", null));

    JSONObject ofWritable = vendorOf(InvoiceInboxReview.review(writableRow).getBody());
    JSONObject ofStar = vendorOf(InvoiceInboxReview.review(starRow).getBody());

    assertTrue(ofWritable.getBoolean("addressCreatable"));
    assertTrue(ofWritable.has(DRAFT));
    assertFalse(ofStar.getBoolean("addressCreatable"));
    assertFalse(ofStar.has(DRAFT));
  }

  @Test
  public void theAddressOfAVendorOfTheStarOrganizationCannotBeEditedAndNothingIsCreated()
      throws Exception {
    String vendorId = insertVendor(CLIENT_ID, "0", marker + " Proveedor, S.L.", taxId());
    String id = row("PENDING_REVIEW", false,
        linked(vendorId, "MISSING", null).put(DRAFT, staleDraft()));
    long locations = count("c_location");

    NeoResponse refused = addressOp(id, tokenOf(id), new JSONObject().put("address", "Calle 9"));

    assertEquals(refused.getBody().toString(), 422, refused.getHttpStatus());
    assertEquals("address_not_editable", refused.getBody().getJSONObject(ERROR).getString(CODE));
    assertEquals(locations, count("c_location"));
  }

  @Test
  public void aStoredDraftDoesNotLetAVendorOfTheStarOrganizationThroughTheConfirmation()
      throws Exception {
    String vendorId = insertVendor(CLIENT_ID, "0", marker + " Proveedor, S.L.", taxId());
    String id = row("PENDING_REVIEW", false,
        linked(vendorId, "MISSING", null).put(DRAFT, staleDraft()));
    long locations = count("c_location");
    long invoices = count("c_invoice");

    NeoResponse refused = InvoiceInboxConfirm.confirm(id, null);

    assertEquals(refused.getBody().toString(), 422, refused.getHttpStatus());
    assertEquals("vendor_address_missing", refused.getBody().getJSONObject(ERROR).getString(CODE));
    assertEquals(locations, count("c_location"));
    assertEquals(invoices, count("c_invoice"));
  }

  @Test
  public void theCreatedLocationCarriesTheOrganizationOfTheVendorNotTheInvoices() throws Exception {
    String childOrg = childOrganization("vendor org");
    String vendorId = insertVendor(CLIENT_ID, childOrg, marker + " Proveedor, S.L.", taxId());
    String id = row("PENDING_REVIEW", false, linked(vendorId, "MISSING", null));
    assertTrue("the role writes the child organization", InvoiceInboxUploadEndpoint
        .isWritableOrganization(OBContext.getOBContext(), childOrg));

    JSONObject answer = confirmed(id);

    assertTrue(answer.getBoolean("createdVendorAddress"));
    String bpLocation = locationOf(vendorId);
    assertEquals(childOrg, text("SELECT ad_org_id FROM c_bpartner_location WHERE"
        + " c_bpartner_location_id = :id", bpLocation));
    assertEquals(childOrg, text("SELECT l.ad_org_id FROM c_location l JOIN c_bpartner_location bl"
        + " ON bl.c_location_id = l.c_location_id WHERE bl.c_bpartner_location_id = :id",
        bpLocation));
    assertEquals("the invoice stays in the document's organization", ORG_ID, text(
        "SELECT ad_org_id FROM c_invoice WHERE c_invoice_id = :id",
        answer.getJSONObject("invoice").getString(ID)));
  }

  // ======================================================================== fixtures

  /** A vendor of the tenant with no location at all. */
  private String vendor() {
    return insertVendor(CLIENT_ID, ORG_ID, marker + " Proveedor, S.L.", taxId());
  }

  private String taxId() {
    return cif(Math.abs(marker.hashCode()) % 10000000);
  }

  private String taxId2() {
    return cif(Math.abs((marker + "2").hashCode()) % 10000000);
  }

  private String taxId3() {
    return cif(Math.abs((marker + "3").hashCode()) % 10000000);
  }

  private static String locationOf(String vendorId) {
    return text("SELECT c_bpartner_location_id FROM c_bpartner_location WHERE c_bpartner_id = :id"
        + " ORDER BY created LIMIT 1", vendorId);
  }

  /** A linked vendor block, as the panel stores it: the stamp and location given. */
  private JSONObject linked(String vendorId, String stamp, String locationId) throws Exception {
    JSONObject block = InvoiceInboxCommittedFixtures.newVendor(marker + " Proveedor, S.L.",
        taxId());
    return block.put(STATE, "linked").put(ID, vendorId).put("matchedBy", "taxId")
        .put("addressState", stamp)
        .put("locationId", locationId == null ? JSONObject.NULL : locationId);
  }

  private static JSONObject withoutPrintedAddress(JSONObject vendor) throws Exception {
    JSONObject extracted = vendor.getJSONObject("extracted");
    for (String key : new String[] { "address", "postalCode", "city", "country" }) {
      extracted.remove(key);
    }
    return vendor;
  }

  private String row(String status, boolean reviewed, JSONObject vendor) throws Exception {
    JSONObject document = InvoiceInboxCommittedFixtures.document(vendor, new JSONArray()
        .put(InvoiceInboxCommittedFixtures.newLine("Linked address item " + marker + " "
            + (++counter), 0)), "LA-" + counter);
    return InvoiceInboxCommittedFixtures.row(CLIENT_ID, ORG_ID, status,
        marker + "-" + counter + ".pdf", taxId(), false, reviewed, document.toString(), null);
  }

  private static IncomingDocument rowOf(String id) {
    return OBDal.getInstance().get(IncomingDocument.class, id);
  }

  private JSONObject confirmed(String id) throws Exception {
    NeoResponse answer = InvoiceInboxConfirm.confirm(id, null);
    assertEquals(answer.getBody().toString(), 200, answer.getHttpStatus());
    return answer.getBody();
  }

  private static NeoResponse apply(String id, String token, JSONObject... operations)
      throws Exception {
    JSONArray ops = new JSONArray();
    for (JSONObject op : operations) {
      ops.put(op);
    }
    return InvoiceInboxApply.apply(id, new JSONObject().put(UPDATED, token).put("operations", ops));
  }

  private static NeoResponse addressOp(String id, String token, JSONObject fields)
      throws Exception {
    return apply(id, token, new JSONObject().put("op", "linkedVendorAddress")
        .put("fields", fields));
  }

  private static JSONObject vendorOf(JSONObject answer) throws Exception {
    return answer.getJSONObject(DOCUMENT).getJSONObject(HEADER).getJSONObject(VENDOR);
  }

  private static java.util.List<String> missing(JSONObject answer) throws Exception {
    JSONArray array = answer.getJSONObject(DOCUMENT).getJSONObject("validation")
        .getJSONArray("missing");
    java.util.List<String> out = new java.util.ArrayList<>();
    for (int i = 0; i < array.length(); i++) {
      out.add(array.getString(i));
    }
    return out;
  }

  private static JSONObject stored(String id) throws Exception {
    OBDal.getInstance().flush();
    return InvoiceInboxCommittedFixtures.stored(id);
  }

  private static String column(String column, String id) {
    OBDal.getInstance().flush();
    return InvoiceInboxCommittedFixtures.column(column, id);
  }

  private static String tokenOf(String id) {
    IncomingDocument row = rowOf(id);
    OBDal.getInstance().refresh(row);
    return NeoDateFormat.toAuditToken(row.getUpdated());
  }

  private static long count(String table) {
    return Long.parseLong(plain("SELECT count(*) FROM " + table));
  }

  /** What a row holds that a read or a no-op must leave exactly as it was. */
  private static Snapshot snapshot(String id) {
    OBDal.getInstance().flush();
    return new Snapshot(InvoiceInboxCommittedFixtures.column("current_data", id),
        InvoiceInboxCommittedFixtures.column("updated", id),
        InvoiceInboxCommittedFixtures.column("status", id),
        InvoiceInboxCommittedFixtures.column("reviewed", id),
        InvoiceInboxCommittedFixtures.column("adjusted", id));
  }

  private record Snapshot(String currentData, String updated, String status, String reviewed,
      String adjusted) {
  }
}
