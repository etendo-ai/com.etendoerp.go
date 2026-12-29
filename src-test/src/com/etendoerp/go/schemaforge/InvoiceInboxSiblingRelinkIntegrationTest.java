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
import static com.etendoerp.go.schemaforge.InvoiceInboxCommittedFixtures.column;
import static com.etendoerp.go.schemaforge.InvoiceInboxCommittedFixtures.stored;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.apache.logging.log4j.core.config.LoggerConfig;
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

import com.etendoerp.go.schemaforge.util.NeoAccessHelper;
import com.etendoerp.go.schemaforge.util.NeoExtensionIndex;

/**
 * Real-database specs of the re-link of the pending documents of a vendor a confirmation just
 * created (ETP-6843). The re-link commits once per document, so the fixtures are COMMITTED (the
 * vendor, the product and the inbox rows) and removed by exact id afterwards; the class compares the
 * counts of the touched tables before and after.
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxSiblingRelink
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxApply
 */
public class InvoiceInboxSiblingRelinkIntegrationTest extends WeldBaseTest {

  private static final String STATUS_PENDING = "PENDING_REVIEW";
  private static final String STATE = "state";

  private final String marker = "etgo-relink-it-" + UUID.randomUUID().toString().substring(0, 8);
  private final String taxId = cif(Math.abs(marker.hashCode()) % 10000000);
  private final List<String> vendors = new ArrayList<>();
  private final List<String> products = new ArrayList<>();
  private int counter;
  private String before;
  private MockedStatic<NeoAccessHelper> access;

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
  }

  @After
  public void cleanUp() {
    access.close();
    RequestContext.get().setRequest(null);
    NeoExtensionIndex.invalidate();
    OBContext.clearAdminModeStack();
    OBContext.setOBContext(USER_ID, ROLE_ID, CLIENT_ID, ORG_ID);
    try {
      InvoiceInboxCommittedFixtures.deleteCommitted(marker, vendors, products);
      assertEquals("the spec left a trace in the database", before,
          InvoiceInboxCommittedFixtures.snapshot());
    } finally {
      OBDal.getInstance().rollbackAndClose();
      OBContext.setOBContext((OBContext) null);
    }
  }

  // ---------------------------------------------------------------- what is re-linked

  @Test
  public void everyPendingSiblingOfTheCreatedVendorIsRelinkedAndNothingElseOfItChanges()
      throws Exception {
    String vendorId = vendor();
    String product = product("Relink product " + marker);
    String confirmed = confirmedRow();
    // one printed line matches the existing product exactly; the vendor block says new
    String pending = sibling(STATUS_PENDING, taxId, false, newVendorBlock(), "Relink product "
        + marker);
    String ready = rowOf(CLIENT_ID, ORG_ID, "READY", "ES-" + taxId.charAt(0) + "-"
        + taxId.substring(1, 4) + "." + taxId.substring(4), true, true, newVendorBlock(),
        new JSONArray().put(InvoiceInboxCommittedFixtures.newLine("Zebra crossing 4821", 0)),
        "Zebra crossing 4821");
    String error = sibling("ERROR", taxId.toLowerCase(java.util.Locale.ROOT), false,
        newVendorBlock(), "Quartz clock 7390");
    List<String> all = List.of(pending, ready, error);
    List<String> tokens = tokens(all);
    commit();
    InvoiceInboxCommittedFixtures.awaitClockAdvance(2);

    InvoiceInboxSiblingRelink.afterConfirm(confirmed, CLIENT_ID, vendorId);

    for (int i = 0; i < all.size(); i++) {
      String id = all.get(i);
      JSONObject vendor = stored(id).getJSONObject("header").getJSONObject("vendor");
      assertEquals(id, "linked", vendor.getString(STATE));
      assertEquals(id, vendorId, vendor.getString(ID));
      assertEquals(id, "taxId", vendor.getString("matchedBy"));
      assertFalse(id, vendor.has("userCreated"));
      assertEquals("the summary column of the vendor", vendorId,
          column("c_bpartner_id", id));
      assertNotEquals("the token of the row moved: " + id, tokens.get(i), column("updated", id));
    }
    assertEquals("the person adjusted nothing: N stays N", "N", column("adjusted", pending));
    assertEquals("and Y stays Y", "Y", column("adjusted", ready));
    // the correction leaves the document valid: what the person reviewed stays reviewed and READY
    assertEquals("READY", column("status", ready));
    assertEquals("Y", column("reviewed", ready));
    assertEquals(STATUS_PENDING, column("status", pending));
    // the summary column of the tax id is the cleaned id, whatever the spelling it was read with
    assertEquals(List.of(taxId, taxId, taxId), columns(all, "extracted_taxid"));
    // the line that prints exactly the product's name is linked to it, the others stay new
    JSONObject line = stored(pending).getJSONArray("lines").getJSONObject(0)
        .getJSONObject("product");
    assertEquals(product, line.optString(ID));
    assertEquals("0", column("new_products", pending));
    assertEquals("new", stored(ready).getJSONArray("lines").getJSONObject(0)
        .getJSONObject("product").getString(STATE));
    assertEquals("1", column("new_products", ready));
    // the confirmed document is not touched by its own re-link
    assertEquals("CONFIRMED", column("status", confirmed));
  }

  // ---------------------------------------------------------------- what is not

  @Test
  public void documentsThatAreNotTheMatchersToCorrectAreLeftExactlyAsTheyWere() throws Exception {
    String vendorId = vendor();
    String confirmed = confirmedRow();
    String control = sibling(STATUS_PENDING, taxId, false, newVendorBlock(), "Control " + marker);
    String userCreated = sibling(STATUS_PENDING, taxId, false,
        newVendorBlock().put("userCreated", true), "User vendor " + marker);
    String alreadyLinked = sibling(STATUS_PENDING, taxId, false, linkedVendorBlock(),
        "Linked vendor " + marker);
    String otherSupplier = sibling(STATUS_PENDING, cif(Math.abs((marker + "o").hashCode())
        % 10000000), false, newVendorBlock(), "Other supplier " + marker);
    String done = sibling("CONFIRMED", taxId, false, newVendorBlock(), "Done " + marker);
    String discarded = sibling("DISCARDED", taxId, false, newVendorBlock(), "Gone " + marker);
    String processing = sibling("PROCESSING", taxId, false, newVendorBlock(), "Busy " + marker);
    String otherClient = row(OTHER_CLIENT_ID, "0", STATUS_PENDING, taxId, false, newVendorBlock(),
        "Foreign " + marker);
    String notWritable = row(CLIENT_ID, "0", STATUS_PENDING, taxId, false, newVendorBlock(),
        "Star org " + marker);
    String theConfirmedOne = confirmed;
    List<String> untouched = List.of(userCreated, alreadyLinked, otherSupplier, done, discarded,
        processing, otherClient, notWritable, theConfirmedOne);
    List<String> documents = columns(untouched, "current_data");
    List<String> tokens = tokens(untouched);
    commit();
    InvoiceInboxCommittedFixtures.awaitClockAdvance(2);

    InvoiceInboxSiblingRelink.afterConfirm(confirmed, CLIENT_ID, vendorId);

    assertEquals("the run did work: the control is linked", "linked", stored(control)
        .getJSONObject("header").getJSONObject("vendor").getString(STATE));
    assertEquals(documents, columns(untouched, "current_data"));
    assertEquals(tokens, tokens(untouched));
  }

  @Test
  public void withoutACreatedVendorNothingIsTouched() throws Exception {
    vendor();
    String confirmed = confirmedRow();
    String sibling = sibling(STATUS_PENDING, taxId, false, newVendorBlock(), "Idle " + marker);
    List<String> ids = List.of(sibling, confirmed);
    List<String> documents = columns(ids, "current_data");
    List<String> tokens = tokens(ids);
    commit();

    InvoiceInboxSiblingRelink.afterConfirm(confirmed, CLIENT_ID, null);
    assertEquals(documents, columns(ids, "current_data"));

    // a vendor without a usable tax id identifies nobody: no sibling is read for it
    String noTaxId = InvoiceInboxCommittedFixtures.insertVendor(CLIENT_ID, ORG_ID,
        marker + " Sin NIF", null);
    vendors.add(noTaxId);
    commit();
    InvoiceInboxSiblingRelink.afterConfirm(confirmed, CLIENT_ID, noTaxId);
    assertEquals(documents, columns(ids, "current_data"));
    assertEquals(tokens, tokens(ids));
  }

  @Test
  public void aRowSomebodyHoldsLockedIsSkippedAndTheOthersAreRelinked() throws Exception {
    String vendorId = vendor();
    String confirmed = confirmedRow();
    String held = sibling(STATUS_PENDING, taxId, false, newVendorBlock(), "Held " + marker);
    String free = sibling(STATUS_PENDING, taxId, false, newVendorBlock(), "Free " + marker);
    String heldDocument = column("current_data", held);
    String heldToken = column("updated", held);
    commit();
    ExecutorService pool = Executors.newSingleThreadExecutor();
    CountDownLatch locked = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    Future<Boolean> holder = pool.submit(() -> holdTheRow(held, locked, release));
    try {
      assertTrue("the holder never took the row", locked.await(30, TimeUnit.SECONDS));

      InvoiceInboxSiblingRelink.afterConfirm(confirmed, CLIENT_ID, vendorId);

      assertEquals("linked", stored(free).getJSONObject("header").getJSONObject("vendor")
          .getString(STATE));
      assertEquals("the locked row is left to its own confirmation", heldDocument,
          column("current_data", held));
      assertEquals(heldToken, column("updated", held));
    } finally {
      release.countDown();
      assertTrue(holder.get(30, TimeUnit.SECONDS));
      pool.shutdown();
    }
  }

  @Test
  public void aSiblingThatFailsDoesNotAffectTheConfirmedDocumentNorTheOtherSiblings()
      throws Exception {
    String vendorId = vendor();
    String confirmed = confirmedRow();
    String confirmedDocument = column("current_data", confirmed);
    String confirmedToken = column("updated", confirmed);
    // the broken one is the oldest, so it is tried first
    String broken = row(CLIENT_ID, ORG_ID, STATUS_PENDING, taxId, false, null,
        "Broken " + marker);
    OBDal.getInstance().getSession().createNativeQuery("UPDATE etgo_incoming_document SET"
        + " current_data = :data WHERE etgo_incoming_document_id = :id")
        .setParameter("data", "{not json").setParameter(ID, broken).executeUpdate();
    commit();
    InvoiceInboxCommittedFixtures.awaitClockAdvance(2);
    String good = sibling(STATUS_PENDING, taxId, false, newVendorBlock(), "Good " + marker);
    String alsoGood = sibling("READY", taxId, false, newVendorBlock(), "Also good " + marker);
    commit();

    InvoiceInboxSiblingRelink.afterConfirm(confirmed, CLIENT_ID, vendorId);

    assertEquals("{not json", column("current_data", broken));
    assertEquals("linked", stored(good).getJSONObject("header").getJSONObject("vendor")
        .getString(STATE));
    assertEquals("linked", stored(alsoGood).getJSONObject("header").getJSONObject("vendor")
        .getString(STATE));
    assertEquals("CONFIRMED", column("status", confirmed));
    assertEquals(confirmedDocument, column("current_data", confirmed));
    assertEquals(confirmedToken, column("updated", confirmed));
    assertEquals(vendorId, text("SELECT c_bpartner_id FROM c_bpartner WHERE c_bpartner_id = :id",
        vendorId));
  }

  @Test
  public void aReadyDocumentThatTheCorrectionMakesInvalidGoesBackToReview() throws Exception {
    // the vendor has addresses but none is an invoice one: once linked, the document lacks a
    // bill-to address (nothing is created for it) and is no longer valid
    String vendorId = vendorWithoutAddress();
    InvoiceInboxCommittedFixtures.insertAddress(vendorId, marker, false, true);
    String confirmed = confirmedRow();
    String ready = rowOf(CLIENT_ID, ORG_ID, "READY", taxId, false, true, newVendorBlock(),
        new JSONArray().put(InvoiceInboxCommittedFixtures.newLine("Orange tree 5512", 0)),
        "Orange tree 5512");
    commit();

    InvoiceInboxSiblingRelink.afterConfirm(confirmed, CLIENT_ID, vendorId);

    assertEquals("linked", stored(ready).getJSONObject("header").getJSONObject("vendor")
        .getString(STATE));
    assertNotEquals("READY", column("status", ready));
    assertTrue(column("status", ready), List.of(STATUS_PENDING, "ERROR")
        .contains(column("status", ready)));
    assertEquals("N", column("reviewed", ready));
  }

  @Test
  public void aSiblingOfAVendorWithNoLocationGetsTheAddressDraftAndAReadyOneStaysReady()
      throws Exception {
    // ETP-6843 CP-01: the vendor has no location at all; the sibling prints one, so the draft the
    // confirmation would create it from is stored, the document still validates and stays READY
    String vendorId = vendorWithoutAddress();
    String confirmed = confirmedRow();
    String ready = rowOf(CLIENT_ID, ORG_ID, "READY", taxId, false, true, newVendorBlock(),
        new JSONArray().put(InvoiceInboxCommittedFixtures.newLine("Orange tree 5512", 0)),
        "Orange tree 5512");
    String pending = rowOf(CLIENT_ID, ORG_ID, STATUS_PENDING, taxId, false, false,
        newVendorBlock(),
        new JSONArray().put(InvoiceInboxCommittedFixtures.newLine("Quartz clock 7390", 0)),
        "Quartz clock 7390");
    commit();

    InvoiceInboxSiblingRelink.afterConfirm(confirmed, CLIENT_ID, vendorId);

    for (String id : List.of(ready, pending)) {
      JSONObject vendor = stored(id).getJSONObject("header").getJSONObject("vendor");
      assertEquals(STATE + " of " + id, "linked", vendor.getString(STATE));
      assertEquals("MISSING", vendor.getString("addressState"));
      assertEquals("Calle Mayor 1", vendor.getJSONObject("addressDraft").getString("address"));
      assertEquals("50004", vendor.getJSONObject("addressDraft").getString("postalCode"));
      assertEquals("Zaragoza", vendor.getJSONObject("addressDraft").getString("city"));
    }
    assertEquals("READY", column("status", ready));
    assertEquals("Y", column("reviewed", ready));
    assertEquals("N", column("adjusted", ready));
    assertEquals(STATUS_PENDING, column("status", pending));
  }

  @Test
  public void onlyExactProductsAreLinkedASimilarOneAndAUserCreatedOneStayNew() throws Exception {
    String vendorId = vendor();
    String product = product("Relink widget " + marker);
    String confirmed = confirmedRow();
    JSONObject userCreated = InvoiceInboxCommittedFixtures.newLine("Relink widget " + marker, 2);
    userCreated.getJSONObject("product").put("userCreated", true);
    JSONArray lines = new JSONArray()
        .put(InvoiceInboxCommittedFixtures.newLine("Relink widget " + marker, 0))
        .put(InvoiceInboxCommittedFixtures.newLine("Relink widget " + marker + " 2", 1))
        .put(userCreated);
    String sibling = rowOf(CLIENT_ID, ORG_ID, STATUS_PENDING, taxId, false, false,
        newVendorBlock(), lines, "Relink widget " + marker, "Relink widget " + marker + " 2",
        "Relink widget " + marker);
    commit();

    InvoiceInboxSiblingRelink.afterConfirm(confirmed, CLIENT_ID, vendorId);

    JSONArray stored = stored(sibling).getJSONArray("lines");
    JSONObject exact = stored.getJSONObject(0).getJSONObject("product");
    assertEquals("linked", exact.getString(STATE));
    assertEquals(product, exact.getString(ID));
    assertEquals("exact", exact.getString("matchedBy"));
    JSONObject similar = stored.getJSONObject(1).getJSONObject("product");
    assertEquals("a similarity is never stored", "new", similar.getString(STATE));
    JSONObject mine = stored.getJSONObject(2).getJSONObject("product");
    assertEquals("new", mine.getString(STATE));
    assertTrue("the person's own creation is theirs", mine.getBoolean("userCreated"));
    assertEquals("2", column("new_products", sibling));
  }

  @Test
  public void anOcrLineLinkedByTheRelinkKeepsItsPriceAndTheMatchersReadingAndAManualLineIsLeftAlone()
      throws Exception {
    String vendorId = vendor();
    String product = product("Relink priced " + marker);
    // the product has a list price: linking it must not move the price of the document's lines
    InvoiceInboxCommittedFixtures.insertProductPrice(
        InvoiceInboxCommittedFixtures.defaultPurchaseListVersion(), product, "42.50");
    String confirmed = confirmedRow();
    String printed = "Relink priced " + marker;
    JSONObject manual = InvoiceInboxCommittedFixtures.newLine(printed, 0).put("manual", true);
    String manualRow = rowOf(CLIENT_ID, ORG_ID, STATUS_PENDING, taxId, false, false,
        newVendorBlock(), new JSONArray().put(manual), printed);
    String ocrRow = row(CLIENT_ID, ORG_ID, STATUS_PENDING, taxId, false, newVendorBlock(), printed);
    commit();

    InvoiceInboxSiblingRelink.afterConfirm(confirmed, CLIENT_ID, vendorId);

    JSONObject ocr = stored(ocrRow).getJSONArray("lines").getJSONObject(0);
    assertEquals("linked", ocr.getJSONObject("product").getString(STATE));
    assertEquals(product, ocr.getJSONObject("product").getString(ID));
    assertEquals("the matcher's own reading is restored, not 'manual'", "exact",
        ocr.getJSONObject("product").getString("matchedBy"));
    assertEquals("an OCR line is never priced from the list", 0, new java.math.BigDecimal("10")
        .compareTo(new java.math.BigDecimal(ocr.get("unitPrice").toString())));
    // a line the person added has no printed text to read: it is not asked, the vendor is still linked
    JSONObject stored = stored(manualRow);
    assertEquals("new", stored.getJSONArray("lines").getJSONObject(0).getJSONObject("product")
        .getString(STATE));
    assertEquals(0, new java.math.BigDecimal("10").compareTo(new java.math.BigDecimal(
        stored.getJSONArray("lines").getJSONObject(0).get("unitPrice").toString())));
    assertEquals("linked", stored.getJSONObject("header").getJSONObject("vendor").getString(STATE));
  }

  @Test
  public void organizationsTheVendorDoesNotReachOrTheRoleCannotWriteAreLeftAlone()
      throws Exception {
    String vendorId = vendor();
    String confirmed = confirmedRow();
    String control = sibling(STATUS_PENDING, taxId, false, newVendorBlock(), "Org control " + marker);
    // a writable organization next to the vendor's: its tree does not contain the vendor's org
    String unreached = InvoiceInboxCommittedFixtures.insertOrganization(marker + " unreached", true);
    // an organization the role has no access to
    String locked = InvoiceInboxCommittedFixtures.insertOrganization(marker + " locked", false);
    String inUnreached = row(CLIENT_ID, unreached, STATUS_PENDING, taxId, false, newVendorBlock(),
        "Org unreached " + marker);
    String inLocked = row(CLIENT_ID, locked, STATUS_PENDING, taxId, false, newVendorBlock(),
        "Org locked " + marker);
    List<String> untouched = List.of(inUnreached, inLocked);
    List<String> documents = columns(untouched, "current_data");
    List<String> tokens = tokens(untouched);
    commit();
    // the organizations are new: the context of the user has to be built again to see them
    OBContext.setOBContext((OBContext) null);
    OBContext.setOBContext(USER_ID, ROLE_ID, CLIENT_ID, ORG_ID);
    assertTrue("the role writes the new organization", InvoiceInboxUploadEndpoint
        .isWritableOrganization(OBContext.getOBContext(), unreached));
    assertFalse("and not the locked one", InvoiceInboxUploadEndpoint
        .isWritableOrganization(OBContext.getOBContext(), locked));

    InvoiceInboxSiblingRelink.afterConfirm(confirmed, CLIENT_ID, vendorId);

    assertEquals("linked", stored(control).getJSONObject("header").getJSONObject("vendor")
        .getString(STATE));
    assertEquals(documents, columns(untouched, "current_data"));
    assertEquals(tokens, tokens(untouched));
  }

  @Test
  public void theCountOfRelinkedDocumentsOnlyCountsTheOnesThatChanged() throws Exception {
    String vendorId = vendor();
    String confirmed = confirmedRow();
    sibling(STATUS_PENDING, taxId, false, newVendorBlock(), "Counted one " + marker);
    sibling(STATUS_PENDING, taxId, false, newVendorBlock(), "Counted two " + marker);
    // eligible by the query (tax id, status) but the person's own vendor: not changed
    sibling(STATUS_PENDING, taxId, false, newVendorBlock().put("userCreated", true),
        "Counted three " + marker);
    commit();
    List<String> messages = new ArrayList<>();
    LoggerContext logs = (LoggerContext) LogManager.getContext(false);
    AbstractAppender appender = new AbstractAppender("relink-count-" + marker, null, null, true,
        Property.EMPTY_ARRAY) {
      @Override
      public void append(LogEvent event) {
        messages.add(event.getMessage().getFormattedMessage());
      }
    };
    appender.start();
    LoggerConfig config = logs.getConfiguration()
        .getLoggerConfig(InvoiceInboxSiblingRelink.class.getName());
    config.addAppender(appender, Level.INFO, null);
    logs.updateLoggers();
    try {
      InvoiceInboxSiblingRelink.afterConfirm(confirmed, CLIENT_ID, vendorId);
    } finally {
      config.removeAppender(appender.getName());
      logs.updateLoggers();
      appender.stop();
    }

    assertTrue(messages.toString(), messages.stream()
        .anyMatch(m -> m.contains("2 of 3 pending documents")));
  }

  // ---------------------------------------------------------------- fixtures

  private static Boolean holdTheRow(String id, CountDownLatch locked, CountDownLatch release)
      throws InterruptedException {
    OBContext.clearAdminModeStack();
    OBContext.setOBContext(USER_ID, ROLE_ID, CLIENT_ID, ORG_ID);
    try {
      OBDal.getInstance().getSession().createNativeQuery("SELECT 1 FROM etgo_incoming_document"
          + " WHERE etgo_incoming_document_id = :id FOR UPDATE").setParameter(ID, id)
          .uniqueResult();
      locked.countDown();
      return release.await(30, TimeUnit.SECONDS);
    } finally {
      OBDal.getInstance().rollbackAndClose();
      OBContext.setOBContext((OBContext) null);
    }
  }

  /** The vendor the confirmation created: with an address, as a confirmation leaves it. */
  private String vendor() {
    String id = vendorWithoutAddress();
    InvoiceInboxCommittedFixtures.insertAddress(id, marker);
    return id;
  }

  private String vendorWithoutAddress() {
    String id = InvoiceInboxCommittedFixtures.insertVendor(CLIENT_ID, ORG_ID,
        marker + " Proveedor, S.L.", taxId);
    vendors.add(id);
    return id;
  }

  private String product(String name) {
    String id = InvoiceInboxCommittedFixtures.insertProduct(name);
    products.add(id);
    return id;
  }

  private JSONObject newVendorBlock() throws Exception {
    return InvoiceInboxCommittedFixtures.newVendor(marker + " Proveedor, S.L.", taxId);
  }

  private JSONObject linkedVendorBlock() throws Exception {
    return new JSONObject().put(STATE, "linked").put(ID, vendors.get(0))
        .put("candidates", new JSONArray()).put("matchedBy", "taxId")
        .put("addressState", "FOUND")
        .put("extracted", new JSONObject().put("name", "x").put("taxId", taxId));
  }

  /** The row the confirmation just confirmed: status CONFIRMED, its vendor block still new. */
  private String confirmedRow() throws Exception {
    return sibling("CONFIRMED", taxId, false, newVendorBlock(), "Confirmed " + marker);
  }

  /** A pending row of the client, in the vendor's organization, with one printed line. */
  private String sibling(String status, String taxIdColumn, boolean adjusted, JSONObject vendor,
      String printed) throws Exception {
    return row(CLIENT_ID, ORG_ID, status, taxIdColumn, adjusted, vendor, printed);
  }

  private String row(String clientId, String orgId, String status, String taxIdColumn,
      boolean adjusted, JSONObject vendor, String printed) throws Exception {
    JSONArray lines = new JSONArray().put(InvoiceInboxCommittedFixtures.newLine(printed, 0));
    return rowOf(clientId, orgId, status, taxIdColumn, adjusted, false, vendor, lines, printed);
  }

  /** A row with the given lines (their printed texts are the lines' descriptions), reviewed or not. */
  private String rowOf(String clientId, String orgId, String status, String taxIdColumn,
      boolean adjusted, boolean reviewed, JSONObject vendor, JSONArray lines, String... printed)
      throws Exception {
    String current = vendor == null ? null : InvoiceInboxCommittedFixtures.document(vendor, lines,
        "N-" + counter).toString();
    String id = InvoiceInboxCommittedFixtures.row(clientId, orgId, status,
        marker + "-" + (++counter) + ".pdf", taxIdColumn, adjusted, reviewed, current,
        InvoiceInboxCommittedFixtures.extraction(printed));
    InvoiceInboxCommittedFixtures.awaitClockAdvance(3);
    return id;
  }

  private static void commit() {
    OBDal.getInstance().commitAndClose();
  }

  private static List<String> columns(List<String> ids, String column) {
    List<String> out = new ArrayList<>();
    for (String id : ids) {
      out.add(column(column, id));
    }
    return out;
  }

  private static List<String> tokens(List<String> ids) {
    return columns(ids, "updated");
  }

  private static String text(String sql, String id) {
    return InvoiceInboxCommittedFixtures.text(sql, id);
  }
}
