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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;


import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.hibernate.query.NativeQuery;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.openbravo.base.provider.OBProvider;
import org.openbravo.base.weld.test.WeldBaseTest;
import org.openbravo.base.secureApp.VariablesSecureApp;
import org.openbravo.client.kernel.RequestContext;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.common.businesspartner.BusinessPartner;
import org.openbravo.model.common.enterprise.Organization;
import org.openbravo.model.common.invoice.Invoice;
import org.openbravo.model.pricing.pricelist.PriceList;
import org.openbravo.test.base.mock.HttpServletRequestMock;

import com.etendoerp.go.schemaforge.data.IncomingDocument;
import com.etendoerp.go.schemaforge.ocr.InvoiceInboxTotals;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.HistoryProduct;
import com.etendoerp.go.schemaforge.util.NeoAccessHelper;
import com.etendoerp.go.schemaforge.util.NeoDateFormat;
import com.etendoerp.go.schemaforge.util.NeoExtensionIndex;

/**
 * Real-database specs of the {@code confirm} action of the invoice inbox: the whole chain (new
 * vendor and address, new products, header and lines through the NEO create pipeline, totals check,
 * link of the row) against the real Application Dictionary, and the engine-versus-model parity of
 * the invoice total for the tax shapes the engine treats differently.
 *
 * <p>Everything runs in the test transaction and is rolled back, nothing is committed. That is the
 * limit of the class and it is deliberate: the completion ({@code ProcessInvoiceUtil.process})
 * commits by design, so {@link InvoiceCompletionService#completeInvoiceOrThrow} and the copy of the
 * original file ({@link InvoiceInboxConfirmAttachment}, which writes bytes to disk) are replaced by
 * recording stubs. What they stand for is covered by their own mock specs. The taxes the engine
 * needs to see in a given shape are inserted by native SQL on the session's own connection (System
 * client, so the row is also visible to the ownership checks) and undone by the rollback. The
 * snapshot of row counts and of the product-key sequence taken before is compared after the
 * rollback: the specs must leave no trace.</p>
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxConfirm
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxApply
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxConfirmWork
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxConfirmVerify
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxConfirmSeeds
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxConfirmLines
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxConfirmLookups
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxPaymentTerms
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxPaymentTermProposal
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxHeaderTermDefault
 * @covers com.etendoerp.go.schemaforge.NeoSingleFieldDefault
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxConfirmRematch
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxCreationLock
 * @covers com.etendoerp.go.schemaforge.ocr.InboxExistingRecords
 */
public class InvoiceInboxConfirmIntegrationTest extends WeldBaseTest {

  private static final String CLIENT_ID = "802509E12436405C86BA1FD5B1DF508C";
  private static final String ORG_ID = "61849243BE89460EB70866880A545D50";
  private static final String USER_ID = "47EAF009B7BB42BBB663C7BA1792D958";
  private static final String ROLE_ID = "9B8D736190724807AB256DC95F20EC5E";
  private static final String EUR = "102";
  private static final String USD = "100";
  private static final String IVA_21 = "A5AE8250883C47498DA5BD73FB5376CB";
  private static final String UOM_METER = "54E1CF8449474628BEA191E0532EEC3E";
  private static final String CATEGORY = "EBAE46FD129049DEB26B948E160C6AD8";
  private static final String TAX_CATEGORY_IVA_21 = "FF80818123B7FC160123B804AB88000B";
  private static final String ID = "id";

  private final String marker = "etgo-confirm-it-" + UUID.randomUUID().toString().substring(0, 8);
  private int counter;
  private String before;
  private MockedStatic<NeoAccessHelper> access;
  private MockedStatic<InvoiceCompletionService> completion;
  private MockedStatic<InvoiceInboxConfirmAttachment> attachment;
  private MockedStatic<InvoiceInboxTelemetry> telemetry;
  private MockedStatic<InvoiceInboxTiming> timing;
  private MockedStatic<InvoiceInboxSiblingRelink> siblingRelink;

  @Before
  public void prepareContext() {
    // NeoExtensionIndex is JVM-static and is built from the first Weld container that asks for it.
    // goIsolatedDalTest runs every DAL class in one JVM, each with its own container, so an index
    // left by an earlier class holds beans of a dead container: resolving the header handler (which
    // has @Inject fields) from it fails silently and the invoice is created without the header
    // pre-hook (no accounting date, no exchange rate). Rebuild it for this class's container.
    NeoExtensionIndex.invalidate();
    OBContext.clearAdminModeStack();
    OBContext.setOBContext(USER_ID, ROLE_ID, CLIENT_ID, ORG_ID);
    setRequestVariables();
    before = snapshot();
    access = Mockito.mockStatic(NeoAccessHelper.class, inv -> {
      if ("hasWindowAccess".equals(inv.getMethod().getName()) && inv.getArguments().length == 2) {
        return true;
      }
      return inv.callRealMethod();
    });
    completion = Mockito.mockStatic(InvoiceCompletionService.class);
    attachment = Mockito.mockStatic(InvoiceInboxConfirmAttachment.class);
    telemetry = Mockito.mockStatic(InvoiceInboxTelemetry.class);
    // The freeze commits a transaction of its own and the completion is mocked here: not run.
    timing = Mockito.mockStatic(InvoiceInboxTiming.class, invocation -> "freezeAtConfirm".equals(
        invocation.getMethod().getName()) ? InvoiceInboxTiming.Times.NONE
        : invocation.callRealMethod());
    // The re-link of the pending siblings runs after the real commit of the completion, and commits
    // per sibling: both are outside this class's one rolled-back transaction. It has its own class
    // (InvoiceInboxSiblingRelinkIntegrationTest); here only the call is verified.
    siblingRelink = Mockito.mockStatic(InvoiceInboxSiblingRelink.class);
  }

  @After
  public void cleanUp() {
    RequestContext.get().setRequest(null);
    NeoExtensionIndex.invalidate();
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
      assertEquals("the spec left a trace in the database", before, snapshot());
    } finally {
      OBDal.getInstance().rollbackAndClose();
      OBContext.setOBContext((OBContext) null);
    }
  }

  // ---------------------------------------------------------------- the whole chain

  @Test
  public void aNewVendorWithNewProductsADiscountAndTwoTaxModesBecomesAnInvoiceWithTheLinesTotal()
      throws Exception {
    String lTax = tax("L-10", "L", "10");
    JSONArray lines = new JSONArray()
        .put(newLine("Widget " + marker, "2", "10.00", "12.5", IVA_21, "21", "D"))
        .put(newLine("Gadget " + marker, "3", "7.333333", null, IVA_21, "21", "D"))
        .put(newLine("Service " + marker, "1", "100.10", null, lTax, "10", "L"));
    String id = row("PENDING_REVIEW", document(newVendor(), lines, "EUR-1"), false);
    long vendorsBefore = count("c_bpartner");
    long productsBefore = count("m_product");

    NeoResponse response = InvoiceInboxConfirm.confirm(id, null);

    assertEquals(response.getBody().toString(), 200, response.getHttpStatus());
    JSONObject body = response.getBody();
    assertEquals("CONFIRMED", body.getString("status"));
    assertTrue(body.getBoolean("createdVendor"));
    assertEquals(3, body.getInt("createdProducts"));
    assertEquals(false, body.getBoolean("alreadyConfirmed"));
    String invoiceId = body.getJSONObject("invoice").getString(ID);

    // the row is linked and clean
    assertEquals("CONFIRMED", text("SELECT status FROM etgo_incoming_document WHERE "
        + "etgo_incoming_document_id = :id", id));
    assertEquals(invoiceId, text("SELECT c_invoice_id FROM etgo_incoming_document WHERE "
        + "etgo_incoming_document_id = :id", id));
    assertEquals(null, text("SELECT error_code FROM etgo_incoming_document WHERE "
        + "etgo_incoming_document_id = :id", id));
    assertEquals(null, text("SELECT error_detail FROM etgo_incoming_document WHERE "
        + "etgo_incoming_document_id = :id", id));

    // the vendor, its address and the products are the tenant's, in the row's organization
    assertEquals(vendorsBefore + 1, count("c_bpartner"));
    assertEquals(productsBefore + 3, count("m_product"));
    String vendorId = text("SELECT c_bpartner_id FROM c_invoice WHERE c_invoice_id = :id",
        invoiceId);
    assertEquals(ORG_ID, text("SELECT ad_org_id FROM c_invoice WHERE c_invoice_id = :id",
        invoiceId));
    assertEquals(CLIENT_ID, text("SELECT ad_client_id FROM c_bpartner WHERE c_bpartner_id = :id",
        vendorId));
    assertEquals(marker + " Proveedor, S.L.", text(
        "SELECT name FROM c_bpartner WHERE c_bpartner_id = :id", vendorId));
    assertEquals("01099ABCE98A40BBA20022ABDD10FD2F", text(
        "SELECT c_bp_group_id FROM c_bpartner WHERE c_bpartner_id = :id", vendorId));
    assertEquals(vendorId, text("SELECT c_bpartner_id FROM c_bpartner_location WHERE "
        + "c_bpartner_location_id = (SELECT c_bpartner_location_id FROM c_invoice WHERE "
        + "c_invoice_id = :id)", invoiceId));
    // the three lines reference three NEW products with three distinct, sequential search keys
    assertEquals("3", text("SELECT count(DISTINCT p.value) FROM c_invoiceline l JOIN m_product p "
        + "ON p.m_product_id = l.m_product_id WHERE l.c_invoice_id = :id AND p.name LIKE '%"
        + marker + "'", invoiceId));

    // the invoice total is the lines' total, the number the review panel computes
    JSONObject stored = new JSONObject(text("SELECT current_data FROM etgo_incoming_document "
        + "WHERE etgo_incoming_document_id = :id", id));
    BigDecimal model = InvoiceInboxTotals.totals(stored.getJSONArray("lines"), 2).total();
    BigDecimal engine = new BigDecimal(text("SELECT grandtotal FROM c_invoice WHERE "
        + "c_invoice_id = :id", invoiceId));
    assertTrue("model " + model + " vs engine " + engine,
        model.subtract(engine).abs().compareTo(new BigDecimal("0.02")) <= 0);
    // the list total of the confirmed row is the created invoice's grand total, not the printed one
    assertEquals(0, new BigDecimal(text("SELECT grandtotal FROM etgo_incoming_document WHERE "
        + "etgo_incoming_document_id = :id", id)).compareTo(engine));
    assertEquals(0, new BigDecimal(text("SELECT totallines FROM c_invoice WHERE c_invoice_id = :id",
        invoiceId)).compareTo(new BigDecimal("20.00").multiply(new BigDecimal("0.875"))
            .add(new BigDecimal("22.00")).add(new BigDecimal("100.10"))));

    // the unit of work asked for the completion once, on this invoice, and for the file copy once
    completion.verify(() -> InvoiceCompletionService.completeInvoiceOrThrow(invoiceId,
        OBContext.getOBContext()), Mockito.times(1));
    attachment.verify(() -> InvoiceInboxConfirmAttachment.attach(id, invoiceId),
        Mockito.times(1));
    telemetry.verify(() -> InvoiceInboxTelemetry.documentConfirmed(eq(false), eq(CLIENT_ID), any()),
        Mockito.times(1));
  }

  @Test
  public void confirmationStoresPrivateOriginalTextAndHistoryFindsOnlyThatText() throws Exception {
    OBDal.getInstance().getSession().createNativeQuery("UPDATE etgo_sf_entity e"
        + " SET ocr_memory_column_id = (SELECT c.ad_column_id FROM ad_column c"
        + " JOIN ad_table t ON t.ad_table_id = c.ad_table_id"
        + " WHERE lower(t.tablename) = 'c_invoiceline' AND lower(c.columnname) = 'em_etgo_ocrmemory')"
        + " FROM etgo_sf_spec s WHERE s.etgo_sf_spec_id = e.etgo_sf_spec_id"
        + " AND s.name = 'purchase-invoice' AND lower(e.name) = 'lines'").executeUpdate();
    String original = "ÁBONO   " + marker;
    String reviewed = "Edited description " + marker;
    String manual = "Manual " + marker;
    JSONArray lines = new JSONArray()
        .put(newLine(reviewed, "1", "10.00", null, IVA_21, "21", "D").put("index", 1))
        .put(newLine(manual, "1", "10.00", null, IVA_21, "21", "D").put("index", 0)
            .put("manual", true));
    String id = row("READY", document(newVendor(), lines, "MEMORY"), true);
    String extraction = new JSONObject().put("line_items", new JSONArray()
        .put(new JSONObject().put("description", "Removed line"))
        .put(new JSONObject().put("description", original))).toString();
    OBDal.getInstance().get( IncomingDocument.class, id).setExtractedData(extraction);
    OBDal.getInstance().flush();

    NeoResponse response = InvoiceInboxConfirm.confirm(id, null);
    assertEquals(response.getBody().toString(), 200, response.getHttpStatus());
    String invoiceId = text("SELECT c_invoice_id FROM etgo_incoming_document WHERE"
        + " etgo_incoming_document_id = :id", id);

    assertEquals(reviewed, text("SELECT description FROM c_invoiceline WHERE c_invoice_id = :id"
        + " AND em_etgo_ocrmemory IS NOT NULL", invoiceId));
    assertEquals(original, text("SELECT em_etgo_ocrmemory FROM c_invoiceline WHERE"
        + " c_invoice_id = :id AND em_etgo_ocrmemory IS NOT NULL", invoiceId));
    assertEquals(manual, text("SELECT description FROM c_invoiceline WHERE c_invoice_id = :id"
        + " AND em_etgo_ocrmemory IS NULL", invoiceId));
    String productId = text("SELECT m_product_id FROM c_invoiceline WHERE c_invoice_id = :id"
        + " AND em_etgo_ocrmemory IS NOT NULL", invoiceId);
    String vendorId = text("SELECT c_bpartner_id FROM c_invoice WHERE c_invoice_id = :id", invoiceId);
    // Completion is stubbed by the integration fixture. Mark it eligible for this history query.
    OBDal.getInstance().getSession()
        .createNativeQuery("UPDATE c_invoice SET docstatus = 'CO' WHERE c_invoice_id = :id")
        .setParameter(ID, invoiceId).executeUpdate();

    List<List<HistoryProduct>> history = PurchaseInvoiceProductHistory.find(vendorId,
        List.of("abono " + marker, reviewed)).orElseThrow();
    assertEquals(1, history.get(0).size());
    assertEquals(productId, history.get(0).get(0).id());
    assertTrue(history.get(1).isEmpty());
    assertTrue(PurchaseInvoiceProductHistory.find("0", List.of(original)).orElseThrow()
        .get(0).isEmpty());
  }

  @Test
  public void adjustedIsTheSameBeforeAndAfterAConfirmForBothValues() throws Exception {
    for (boolean adjusted : new boolean[] { false, true }) {
      JSONArray lines = new JSONArray()
          .put(newLine("K1 " + marker + adjusted, "1", "10.00", null, IVA_21, "21", "D"));
      String id = row("READY", document(newVendor(), lines, "K1-" + adjusted), adjusted);

      NeoResponse response = InvoiceInboxConfirm.confirm(id, null);

      assertEquals(response.getBody().toString(), 200, response.getHttpStatus());
      assertEquals(adjusted, response.getBody().getBoolean("adjusted"));
      assertEquals(adjusted ? "Y" : "N", text("SELECT adjusted FROM etgo_incoming_document WHERE "
          + "etgo_incoming_document_id = :id", id));
    }
  }

  /**
   * Two documents of the same NEW supplier uploaded together (ETP-6843): both are stored with the
   * supplier and the product as {@code new} (the match runs once, at extraction, when neither
   * exists). The second one must link to what the first one created instead of creating them again.
   */
  @Test
  public void aSecondDocumentOfTheSameNewSupplierLinksToTheSupplierAndProductTheFirstCreated()
      throws Exception {
    JSONObject vendor = newVendor();
    String taxId = vendor.getJSONObject("extracted").getString("taxId");
    String vendorName = vendor.getJSONObject("extracted").getString("name");
    String description = "Shared item " + marker;
    String idA = row("PENDING_REVIEW", document(newVendor(), new JSONArray().put(
        newLine(description, "1", "10.00", null, IVA_21, "21", "D")), "TWIN-A"), false);
    String idB = row("PENDING_REVIEW", document(newVendor(), new JSONArray().put(
        newLine(description, "1", "10.00", null, IVA_21, "21", "D")), "TWIN-B"), false);

    NeoResponse first = InvoiceInboxConfirm.confirm(idA, null);
    assertEquals(first.getBody().toString(), 200, first.getHttpStatus());
    // the completion is stubbed here: mark the invoice posted as the real one leaves it, so the
    // vendor's product history (which only reads completed invoices) sees it
    String invoiceA = first.getBody().getJSONObject("invoice").getString(ID);
    OBDal.getInstance().getSession()
        .createNativeQuery("UPDATE c_invoice SET docstatus = 'CO' WHERE c_invoice_id = :id")
        .setParameter(ID, invoiceA).executeUpdate();

    // what B holds after A was confirmed: the decision stored at extraction, untouched
    JSONObject storedB = new JSONObject(text("SELECT current_data FROM etgo_incoming_document"
        + " WHERE etgo_incoming_document_id = :id", idB));
    String storedVendorState = storedB.getJSONObject("header").getJSONObject("vendor")
        .getString("state");
    String storedProductState = storedB.getJSONArray("lines").getJSONObject(0)
        .getJSONObject("product").getString("state");
    // what a fresh match of the same extraction answers now that A exists
    String freshVendorState;
    String freshProductState;
    try {
      JSONObject extraction = new JSONObject().put("vendor_name", vendorName)
          .put("issuer", new JSONObject().put("tax_id_raw", taxId)).put("document_no", "TWIN-B")
          .put("line_items", new JSONArray().put(new JSONObject().put("description", description)
              .put("quantity", 1).put("unit_price", 10).put("tax_rate", 21)));
      JSONObject fresh = new com.etendoerp.go.schemaforge.ocr.InboxMatcher(
          new PurchaseInvoiceOcrLookups(), ORG_ID).build(extraction);
      freshVendorState = fresh.getJSONObject("header").getJSONObject("vendor").getString("state");
      freshProductState = fresh.getJSONArray("lines").getJSONObject(0).getJSONObject("product")
          .getString("state");
    } catch (Exception e) {
      freshVendorState = freshProductState = "matcher failed: " + e;
    }

    NeoResponse second = InvoiceInboxConfirm.confirm(idB, null);
    assertEquals(second.getBody().toString(), 200, second.getHttpStatus());

    long vendors = Long.parseLong(text("SELECT count(*) FROM c_bpartner WHERE taxid = :id", taxId));
    long products = Long.parseLong(text("SELECT count(*) FROM m_product WHERE name = :id",
        description));
    String report = "B stored vendor.state=" + storedVendorState + ", product.state="
        + storedProductState + "; a fresh match of B after A answers vendor=" + freshVendorState
        + ", product=" + freshProductState + "; B createdVendor="
        + second.getBody().getBoolean("createdVendor") + ", createdProducts="
        + second.getBody().getInt("createdProducts") + "; c_bpartner with taxid " + taxId + "="
        + vendors + ", m_product named '" + description + "'=" + products;
    System.out.println("CP-10 evidence: " + report);
    assertEquals("one supplier expected. " + report, 1L, vendors);
    assertEquals("one product expected. " + report, 1L, products);
  }

  // ------------------------------------------------ ETP-6843: the confirmation asks again

  private static final String GROUP_VENDORS = "01099ABCE98A40BBA20022ABDD10FD2F";
  private static final String OTHER_CLIENT_ID = "23C59575B9CF467C9620760EB255B389";
  private static final String CODE = "code";
  private static final String ERROR = "error";
  private static final String LINKED_AT_CONFIRM = "linkedAtConfirm";
  private static final String USER_CREATED = "userCreated";

  @Test
  public void aStaleSecondDocumentLinksSilentlyAndTheAnswerSaysWhatWasLinked() throws Exception {
    String product = "Stale item " + marker;
    JSONObject first = firstOfTheSupplier(newVendor(), product, "STALE-A");
    assertFalse("a plain confirmation links nothing", first.has(LINKED_AT_CONFIRM));
    String vendorId = vendorOf(first);
    String idB = twin("STALE-B", newVendor(), product);

    JSONObject second = confirmed(idB);

    JSONObject linked = second.getJSONObject(LINKED_AT_CONFIRM);
    assertTrue(linked.getBoolean("vendor"));
    assertEquals(1, linked.getInt("products"));
    assertFalse(second.getBoolean("createdVendor"));
    assertEquals(0, second.getInt("createdProducts"));
    assertEquals(vendorId, vendorOf(second));
    JSONObject vendor = stored(idB).getJSONObject("header").getJSONObject("vendor");
    assertEquals("linked", vendor.getString("state"));
    assertEquals(vendorId, vendor.getString(ID));
    assertEquals("taxId", vendor.getString("matchedBy"));
    assertFalse(vendor.has(USER_CREATED));
    assertEquals("linked", stored(idB).getJSONArray("lines").getJSONObject(0)
        .getJSONObject("product").getString("state"));
    assertEquals("N", text("SELECT adjusted FROM etgo_incoming_document WHERE"
        + " etgo_incoming_document_id = :id", idB));
    // the sibling re-link is asked once per confirmation, with the vendor only when it was created
    siblingRelink.verify(() -> InvoiceInboxSiblingRelink.afterConfirm(eq(first.getString(ID)),
        eq(CLIENT_ID), eq(vendorId)));
    siblingRelink.verify(() -> InvoiceInboxSiblingRelink.afterConfirm(eq(idB), eq(CLIENT_ID),
        isNull()));
  }

  @Test
  public void aVendorTheUserEditedIsLinkedAndStoredButTheConfirmationStopsAndTheNextOneSucceeds()
      throws Exception {
    String product = "Edited vendor item " + marker;
    String vendorId = vendorOf(firstOfTheSupplier(newVendor(), product, "EDV-A"));
    String idB = twin("EDV-B", newVendor().put(USER_CREATED, true), product);
    String tokenBefore = tokenOf(idB);
    InvoiceInboxCommittedFixtures.awaitClockAdvance(2);

    NeoResponse refused = InvoiceInboxConfirm.confirm(idB, null);

    assertEquals(refused.getBody().toString(), 409, refused.getHttpStatus());
    JSONObject error = refused.getBody().getJSONObject(ERROR);
    assertEquals("vendor_exists", error.getString(CODE));
    assertNotEquals("the token moved with the stored link", tokenBefore, error.getString("updated"));
    assertEquals(tokenOf(idB), error.getString("updated"));
    assertTrue(error.getJSONObject("vendor").getBoolean("linked"));
    assertEquals("the vendor the first document created has its address", "PRESENT",
        error.getJSONObject("vendor").getString("addressState"));
    assertEquals(vendorId, error.getJSONObject("vendor").getString(ID));
    assertTrue(error.getJSONArray("products").getJSONObject(0).getBoolean("linked"));
    // the link is the one a person's choice leaves in the document, and nothing else changed
    JSONObject vendor = stored(idB).getJSONObject("header").getJSONObject("vendor");
    assertEquals("linked", vendor.getString("state"));
    assertEquals(vendorId, vendor.getString(ID));
    assertNull(text("SELECT c_invoice_id FROM etgo_incoming_document WHERE"
        + " etgo_incoming_document_id = :id", idB));
    assertEquals("N", text("SELECT adjusted FROM etgo_incoming_document WHERE"
        + " etgo_incoming_document_id = :id", idB));
    assertEquals(1L, vendorsWithTaxId(newVendor()));

    NeoResponse again = InvoiceInboxConfirm.confirm(idB,
        new JSONObject().put("updated", error.getString("updated")));

    assertEquals(again.getBody().toString(), 200, again.getHttpStatus());
    assertFalse(again.getBody().getBoolean("createdVendor"));
    assertEquals(0, again.getBody().getInt("createdProducts"));
    assertFalse("the links were stored by the refusal", again.getBody().has(LINKED_AT_CONFIRM));
    assertEquals(vendorId, vendorOf(again.getBody()));
    assertEquals(1L, vendorsWithTaxId(newVendor()));
    assertEquals(1L, productsNamed(product));
  }

  @Test
  public void aVendorExistsRefusalSaysWhetherTheVendorHasAnAddress() throws Exception {
    String taxId = newVendor().getJSONObject("extracted").getString("taxId");
    String vendorId = insertVendor(CLIENT_ID, ORG_ID, marker + " Sin direccion", taxId);
    String idB = twin("EDVNA-B", newVendor().put(USER_CREATED, true), "Edited vendor na " + marker);

    NeoResponse refused = InvoiceInboxConfirm.confirm(idB, null);

    assertEquals(refused.getBody().toString(), 409, refused.getHttpStatus());
    JSONObject error = refused.getBody().getJSONObject(ERROR);
    assertEquals("vendor_exists", error.getString(CODE));
    assertEquals(vendorId, error.getJSONObject("vendor").getString(ID));
    assertEquals("MISSING", error.getJSONObject("vendor").getString("addressState"));
    assertEquals("the stored link carries the draft of the address",
        "Calle Mayor 1", stored(idB).getJSONObject("header").getJSONObject("vendor")
            .getJSONObject("addressDraft").getString("address"));
  }

  @Test
  public void aProductTheUserCreatedOnPurposeIsCreatedAsAskedEvenIfOneWithThatNameExists()
      throws Exception {
    String product = "Edited product item " + marker;
    firstOfTheSupplier(newVendor(), product, "EDP-A");
    JSONObject line = newLine(product, "1", "10.00", null, IVA_21, "21", "D");
    line.getJSONObject("product").put(USER_CREATED, true);
    String idB = row("PENDING_REVIEW", document(newVendor(), new JSONArray().put(line), "EDP-B"),
        false);

    NeoResponse answer = InvoiceInboxConfirm.confirm(idB, null);

    assertEquals(answer.getBody().toString(), 200, answer.getHttpStatus());
    assertEquals(1, answer.getBody().getInt("createdProducts"));
    JSONObject linked = answer.getBody().getJSONObject("linkedAtConfirm");
    assertTrue(linked.getBoolean("vendor"));
    assertEquals(0, linked.getInt("products"));
    assertEquals("the user's explicit choice is honoured: two products with that name", 2L,
        productsNamed(product));
    assertEquals(1L, vendorsWithTaxId(newVendor()));
  }

  @Test
  public void aProductTheUserCreatedOnPurposeIsCreatedEvenIfSeveralWithThatNameExist()
      throws Exception {
    String product = "Several edited item " + marker;
    insertProduct(product);
    insertProduct(product);
    JSONObject line = newLine(product, "1", "10.00", null, IVA_21, "21", "D");
    line.getJSONObject("product").put(USER_CREATED, true);
    String id = row("PENDING_REVIEW", document(newVendor(), new JSONArray().put(line), "SEVED-B"),
        false);

    NeoResponse answer = InvoiceInboxConfirm.confirm(id, null);

    assertEquals(answer.getBody().toString(), 200, answer.getHttpStatus());
    assertEquals(1, answer.getBody().getInt("createdProducts"));
    assertEquals(3L, productsNamed(product));
  }

  @Test
  public void severalVendorsWithTheTaxIdStopTheConfirmationNamingThemAndStoreNothing()
      throws Exception {
    String taxId = newVendor().getJSONObject("extracted").getString("taxId");
    String one = insertVendor(CLIENT_ID, ORG_ID, marker + " Uno", taxId);
    String two = insertVendor(CLIENT_ID, ORG_ID, marker + " Dos", taxId);
    String idB = twin("SEV-B", newVendor(), "Several vendors item " + marker);
    String documentBefore = text("SELECT current_data FROM etgo_incoming_document WHERE"
        + " etgo_incoming_document_id = :id", idB);
    String tokenBefore = tokenOf(idB);
    long vendorsBefore = count("c_bpartner");
    long invoicesBefore = count("c_invoice");

    NeoResponse refused = InvoiceInboxConfirm.confirm(idB, null);

    assertEquals(refused.getBody().toString(), 409, refused.getHttpStatus());
    JSONObject error = refused.getBody().getJSONObject(ERROR);
    assertEquals("vendor_exists", error.getString(CODE));
    JSONObject vendor = error.getJSONObject("vendor");
    assertFalse(vendor.getBoolean("linked"));
    JSONArray candidates = vendor.getJSONArray("candidates");
    assertEquals(2, candidates.length());
    assertEquals(java.util.Set.of(one, two), java.util.Set.of(
        candidates.getJSONObject(0).getString(ID), candidates.getJSONObject(1).getString(ID)));
    // nothing guessed, nothing stored, nothing created
    assertEquals(documentBefore, text("SELECT current_data FROM etgo_incoming_document WHERE"
        + " etgo_incoming_document_id = :id", idB));
    assertEquals(tokenBefore, tokenOf(idB));
    assertEquals(vendorsBefore, count("c_bpartner"));
    assertEquals(invoicesBefore, count("c_invoice"));
    assertEquals("PENDING_REVIEW", text("SELECT status FROM etgo_incoming_document WHERE"
        + " etgo_incoming_document_id = :id", idB));
  }

  @Test
  public void severalProductsOfTheSameNameStopTheConfirmationAndNothingIsStored() throws Exception {
    String name = "Twin product " + marker;
    String one = insertProduct(name);
    String two = insertProduct(name);
    String idB = twin("SEVP-B", newVendor(), name);
    String documentBefore = text("SELECT current_data FROM etgo_incoming_document WHERE"
        + " etgo_incoming_document_id = :id", idB);
    long vendorsBefore = count("c_bpartner");
    long productsBefore = count("m_product");

    NeoResponse refused = InvoiceInboxConfirm.confirm(idB, null);

    assertEquals(refused.getBody().toString(), 409, refused.getHttpStatus());
    JSONObject error = refused.getBody().getJSONObject(ERROR);
    assertEquals("product_exists", error.getString(CODE));
    JSONObject found = error.getJSONArray("products").getJSONObject(0);
    assertFalse(found.getBoolean("linked"));
    assertEquals(java.util.Set.of(one, two), java.util.Set.of(
        found.getJSONArray("candidates").getJSONObject(0).getString(ID),
        found.getJSONArray("candidates").getJSONObject(1).getString(ID)));
    assertEquals(documentBefore, text("SELECT current_data FROM etgo_incoming_document WHERE"
        + " etgo_incoming_document_id = :id", idB));
    assertEquals(vendorsBefore, count("c_bpartner"));
    assertEquals(productsBefore, count("m_product"));
  }

  @Test
  public void withoutATaxIdAUniqueExactNameLinksToTheExistingVendor() throws Exception {
    String name = marker + " Sin NIF, S.L.";
    String existing = existingVendor(name, null);
    String idB = twin("NAME-B", vendorBlock(name.toUpperCase(), ""), "Name item " + marker);
    long vendorsBefore = count("c_bpartner");

    JSONObject body = confirmed(idB);

    assertFalse(body.getBoolean("createdVendor"));
    assertTrue(body.getJSONObject(LINKED_AT_CONFIRM).getBoolean("vendor"));
    assertEquals(existing, vendorOf(body));
    assertEquals(vendorsBefore, count("c_bpartner"));
    assertEquals("name", stored(idB).getJSONObject("header").getJSONObject("vendor")
        .getString("matchedBy"));
  }

  @Test
  public void withoutATaxIdTwoVendorsOfTheSameNameLeaveTheDocumentAloneToCreateItsOwn()
      throws Exception {
    String name = marker + " Gemelos, S.L.";
    existingVendor(name, null);
    insertVendor(CLIENT_ID, ORG_ID, name, null);
    String idB = twin("NAME2-B", vendorBlock(name, ""), "Twins item " + marker);

    // Nothing says which of the two is meant: no link, no stop, the document is left as it was.
    // (Such a document is not confirmable by itself, a new vendor needs a tax id: the person
    // completes it. What matters here is that the confirmation did not pick a twin.)
    assertNothingLinked(idB);
    assertEquals(2L, scalar("SELECT count(*) FROM c_bpartner WHERE ad_client_id = '" + CLIENT_ID
        + "' AND name = '" + name + "'"));
  }

  @Test
  public void aConflictingTaxIdPreventsTheLinkByName() throws Exception {
    String name = marker + " Conflicto, S.L.";
    existingVendor(name, cif(Math.abs((marker + "x").hashCode()) % 10000000));
    String idB = twin("NAME3-B", vendorBlock(name, "12"), "Conflict item " + marker);

    assertNothingLinked(idB);
    NeoResponse refused = InvoiceInboxConfirm.confirm(idB, null);
    // the invalid new tax id is what stops it: had it been linked by name, it would be a 200
    assertEquals(refused.getBody().toString(), 422, refused.getHttpStatus());
    assertEquals("confirm_failed", refused.getBody().getJSONObject(ERROR).getString(CODE));
  }

  /** What the confirmation asks again for the row, answers nothing and leaves the row as it is. */
  private static void assertNothingLinked(String id) throws Exception {
    IncomingDocument row = OBDal.getInstance().get(IncomingDocument.class, id);
    String documentBefore = row.getCurrentData();
    String tokenBefore = tokenOf(id);

    InvoiceInboxConfirmRematch.Outcome outcome = InvoiceInboxConfirmRematch.run(row,
        new JSONObject(documentBefore), InvoiceInboxReview.lookupsFor(row.getTargetType()));

    assertNull(outcome.refusal());
    assertFalse(outcome.linkedAnything());
    assertEquals(documentBefore, text("SELECT current_data FROM etgo_incoming_document WHERE"
        + " etgo_incoming_document_id = :id", id));
    assertEquals(tokenBefore, tokenOf(id));
  }

  @Test
  public void aLinkedVendorWithoutAnAddressGetsOneFromTheDocumentAtConfirm() throws Exception {
    // ETP-6843 CP-01: the matcher's silent link finds a vendor with no location at all; the document
    // prints an address, so the confirmation creates it for the existing vendor
    String taxId = newVendor().getJSONObject("extracted").getString("taxId");
    String vendorId = insertVendor(CLIENT_ID, ORG_ID, marker + " Sin direccion", taxId);
    String idB = twin("NOADDR-B", newVendor(), "No address item " + marker);

    JSONObject body = confirmed(idB);

    assertTrue(body.getBoolean("createdVendorAddress"));
    assertFalse(body.getBoolean("createdVendor"));
    assertEquals(vendorId, vendorOf(body));
    assertEquals(1L, vendorsWithTaxId(newVendor()));
    assertEquals("one address for the vendor", "1", text(
        "SELECT count(*) FROM c_bpartner_location WHERE c_bpartner_id = :id", vendorId));
  }

  @Test
  public void aLinkedVendorWithoutAnAddressAndADocumentThatPrintsNoneRefusesWithVendorAddressMissing()
      throws Exception {
    String taxId = newVendor().getJSONObject("extracted").getString("taxId");
    insertVendor(CLIENT_ID, ORG_ID, marker + " Sin direccion", taxId);
    String idB = twin("NOADDR-B", withoutPrintedAddress(newVendor()), "No address item " + marker);
    long invoicesBefore = count("c_invoice");

    NeoResponse refused = InvoiceInboxConfirm.confirm(idB, null);

    assertEquals(refused.getBody().toString(), 422, refused.getHttpStatus());
    assertEquals("vendor_address_missing", refused.getBody().getJSONObject(ERROR).getString(CODE));
    assertEquals(invoicesBefore, count("c_invoice"));
    assertEquals(1L, vendorsWithTaxId(newVendor()));
    assertEquals(0L, productsNamed("No address item " + marker));
  }

  @Test
  public void aDocumentNumberAlreadyBookedAgainstTheLinkedVendorIsADuplicate() throws Exception {
    String number = "DUP-1";
    JSONObject first = firstOfTheSupplier(newVendor(), "Duplicate item " + marker, number);
    String idB = twin(number, newVendor(), "Another item " + marker);
    long invoicesBefore = count("c_invoice");

    NeoResponse refused = InvoiceInboxConfirm.confirm(idB, null);

    assertEquals(refused.getBody().toString(), 422, refused.getHttpStatus());
    JSONObject error = refused.getBody().getJSONObject(ERROR);
    assertEquals("duplicate_invoice", error.getString(CODE));
    assertEquals("it names the invoice of the first document",
        first.getJSONObject("invoice").getString(ID), error.getJSONObject("invoice").getString(ID));
    assertEquals(invoicesBefore, count("c_invoice"));
    assertEquals(1L, vendorsWithTaxId(newVendor()));
  }

  @Test
  public void aVendorOfAnotherClientWithTheSameTaxIdIsNeverLinked() throws Exception {
    String taxId = newVendor().getJSONObject("extracted").getString("taxId");
    String foreign = insertVendor(OTHER_CLIENT_ID, "0", marker + " Foreign", taxId);
    String idB = twin("CLIENT-B", newVendor(), "Client item " + marker);

    JSONObject body = confirmed(idB);

    assertTrue(body.getBoolean("createdVendor"));
    assertFalse(body.has(LINKED_AT_CONFIRM));
    String vendorId = vendorOf(body);
    assertNotEquals(foreign, vendorId);
    assertEquals(CLIENT_ID, text("SELECT ad_client_id FROM c_bpartner WHERE c_bpartner_id = :id",
        vendorId));
    assertEquals(1L, vendorsWithTaxId(newVendor()));
    assertEquals(1L, scalar("SELECT count(*) FROM c_bpartner WHERE ad_client_id = '"
        + OTHER_CLIENT_ID + "' AND taxid = '" + taxId + "'"));
  }

  @Test
  public void everySpellingOfTheTaxIdFindsTheSameVendor() throws Exception {
    String taxId = newVendor().getJSONObject("extracted").getString("taxId");
    String vendorId = vendorOf(firstOfTheSupplier(newVendor(), "Spelling item 0 " + marker,
        "SPELL-0"));
    String[] spellings = { "ES" + taxId,
        "es-" + taxId.charAt(0) + "-" + taxId.substring(1, 4) + "." + taxId.substring(4),
        taxId.substring(0, 3) + " " + taxId.substring(3, 6) + " " + taxId.substring(6),
        taxId.toLowerCase(java.util.Locale.ROOT) };
    for (int i = 0; i < spellings.length; i++) {
      JSONObject vendor = newVendor();
      vendor.getJSONObject("extracted").put("taxId", spellings[i]);
      JSONObject body = confirmed(twin("SPELL-" + (i + 1), vendor,
          "Spelling item " + (i + 1) + " " + marker));

      assertFalse(spellings[i], body.getBoolean("createdVendor"));
      assertEquals(spellings[i], vendorId, vendorOf(body));
    }
    assertEquals(1L, vendorsWithTaxId(newVendor()));
  }

  @Test
  public void aProductIsLinkedByTheVendorsHistoryOfThePrintedTextEvenWhenRenamed()
      throws Exception {
    OBDal.getInstance().getSession().createNativeQuery("UPDATE etgo_sf_entity e"
        + " SET ocr_memory_column_id = (SELECT c.ad_column_id FROM ad_column c"
        + " JOIN ad_table t ON t.ad_table_id = c.ad_table_id"
        + " WHERE lower(t.tablename) = 'c_invoiceline' AND lower(c.columnname) = 'em_etgo_ocrmemory')"
        + " FROM etgo_sf_spec s WHERE s.etgo_sf_spec_id = e.etgo_sf_spec_id"
        + " AND s.name = 'purchase-invoice' AND lower(e.name) = 'lines'").executeUpdate();
    String printed = "REF-9 tornillo " + marker;
    String nameA = "Reviewed A " + marker;
    String nameB = "Reviewed B " + marker;
    String idA = row("PENDING_REVIEW", document(newVendor(), new JSONArray()
        .put(newLine(nameA, "1", "10.00", null, IVA_21, "21", "D").put("index", 0)), "HIST-A"),
        false);
    setExtraction(idA, printed);
    JSONObject first = confirmed(idA);
    complete(first.getJSONObject("invoice").getString(ID));
    String productId = text("SELECT m_product_id FROM c_invoiceline WHERE c_invoice_id = :id",
        first.getJSONObject("invoice").getString(ID));
    String idB = row("PENDING_REVIEW", document(newVendor(), new JSONArray()
        .put(newLine(nameB, "1", "10.00", null, IVA_21, "21", "D").put("index", 0)), "HIST-B"),
        false);
    setExtraction(idB, printed);

    JSONObject second = confirmed(idB);

    assertEquals(0, second.getInt("createdProducts"));
    assertEquals(1, second.getJSONObject(LINKED_AT_CONFIRM).getInt("products"));
    assertEquals(productId, text("SELECT m_product_id FROM c_invoiceline WHERE c_invoice_id = :id",
        second.getJSONObject("invoice").getString(ID)));
    assertEquals(0L, productsNamed(nameB));
    assertEquals("history", stored(idB).getJSONArray("lines").getJSONObject(0)
        .getJSONObject("product").getString("matchedBy"));
  }

  @Test
  public void aRenamedOrOnlySimilarProductIsCreatedWhileTheVendorStillLinks() throws Exception {
    String product = "Original item " + marker;
    String vendorId = vendorOf(firstOfTheSupplier(newVendor(), product, "REN-A"));
    String renamed = "Completely different " + marker;
    String similar = product + " 2";

    JSONObject body = confirmed(row("PENDING_REVIEW", document(newVendor(), new JSONArray()
        .put(newLine(renamed, "1", "10.00", null, IVA_21, "21", "D"))
        .put(newLine(similar, "1", "10.00", null, IVA_21, "21", "D")), "REN-B"), false));

    assertEquals(2, body.getInt("createdProducts"));
    JSONObject linked = body.getJSONObject(LINKED_AT_CONFIRM);
    assertTrue(linked.getBoolean("vendor"));
    assertEquals(0, linked.getInt("products"));
    assertEquals(vendorId, vendorOf(body));
    assertEquals(1L, productsNamed(product));
    assertEquals(1L, productsNamed(renamed));
    assertEquals(1L, productsNamed(similar));
    assertEquals(1L, vendorsWithTaxId(newVendor()));
  }

  @Test
  public void aReadyReviewedDocumentStaysReadyAndReviewedWhenTheServerCorrectsItsLinks()
      throws Exception {
    String product = "Ready kept item " + marker;
    firstOfTheSupplier(newVendor(), product, "RDY-A");
    String idB = twin("RDY-B", newVendor().put(USER_CREATED, true), product);
    markReady(idB);

    NeoResponse refused = InvoiceInboxConfirm.confirm(idB, null);

    assertEquals(refused.getBody().toString(), 409, refused.getHttpStatus());
    assertEquals("READY", text("SELECT status FROM etgo_incoming_document WHERE"
        + " etgo_incoming_document_id = :id", idB));
    assertEquals("Y", text("SELECT reviewed FROM etgo_incoming_document WHERE"
        + " etgo_incoming_document_id = :id", idB));
    assertEquals("a server correction never marks the document adjusted", "N", text(
        "SELECT adjusted FROM etgo_incoming_document WHERE etgo_incoming_document_id = :id", idB));
  }

  @Test
  public void aLinkThatMakesAReadyDocumentInvalidSendsItBackToReviewAndTheRefusalCarriesTheToken()
      throws Exception {
    String taxId = newVendor().getJSONObject("extracted").getString("taxId");
    insertVendor(CLIENT_ID, ORG_ID, marker + " Sin direccion", taxId);
    String idB = twin("RDYNA-B", withoutPrintedAddress(newVendor()),
        "Ready no address item " + marker);
    markReady(idB);
    InvoiceInboxCommittedFixtures.awaitClockAdvance(2);

    NeoResponse refused = InvoiceInboxConfirm.confirm(idB, null);

    assertEquals(refused.getBody().toString(), 422, refused.getHttpStatus());
    JSONObject error = refused.getBody().getJSONObject(ERROR);
    assertEquals("vendor_address_missing", error.getString(CODE));
    String status = text("SELECT status FROM etgo_incoming_document WHERE"
        + " etgo_incoming_document_id = :id", idB);
    assertNotEquals("READY", status);
    assertEquals("N", text("SELECT reviewed FROM etgo_incoming_document WHERE"
        + " etgo_incoming_document_id = :id", idB));
    assertEquals(tokenOf(idB), error.getString("updated"));
    assertEquals(status, error.getString("documentStatus"));
  }

  @Test
  public void aDuplicateAfterASilentLinkCarriesTheStoredTokenAndStatus() throws Exception {
    String number = "DUPTOK-1";
    JSONObject first = firstOfTheSupplier(newVendor(), "Duplicate token item " + marker, number);
    String idB = twin(number, newVendor(), "Other token item " + marker);
    InvoiceInboxCommittedFixtures.awaitClockAdvance(2);

    NeoResponse refused = InvoiceInboxConfirm.confirm(idB, null);

    assertEquals(refused.getBody().toString(), 422, refused.getHttpStatus());
    JSONObject error = refused.getBody().getJSONObject(ERROR);
    assertEquals("duplicate_invoice", error.getString(CODE));
    assertEquals(first.getJSONObject("invoice").getString(ID),
        error.getJSONObject("invoice").getString(ID));
    assertEquals(tokenOf(idB), error.getString("updated"));
    assertEquals(text("SELECT status FROM etgo_incoming_document WHERE"
        + " etgo_incoming_document_id = :id", idB), error.getString("documentStatus"));
  }

  @Test
  public void aDuplicateOfADocumentThatWasAlreadyLinkedCarriesNoToken() throws Exception {
    String number = "DUPNOLINK-1";
    JSONObject first = firstOfTheSupplier(newVendor(), "Duplicate nolink item " + marker, number);
    String vendorId = vendorOf(first);
    // as the panel leaves a vendor the person picked: linked, with its address
    JSONObject linkedVendor = newVendor().put("state", "linked").put(ID, vendorId)
        .put("addressState", "PRESENT").put("locationId", text("SELECT c_bpartner_location_id FROM c_bpartner_location WHERE"
            + " c_bpartner_id = :id", vendorId));
    String idB = twin(number, linkedVendor, "Unrelated nolink item " + marker);

    NeoResponse refused = InvoiceInboxConfirm.confirm(idB, null);

    assertEquals(refused.getBody().toString(), 422, refused.getHttpStatus());
    JSONObject error = refused.getBody().getJSONObject(ERROR);
    assertEquals("duplicate_invoice", error.getString(CODE));
    assertFalse("nothing was stored, so there is no token to adopt", error.has("updated"));
  }

  @Test
  public void aCorrectionThatChangesNothingStoresNothingAndReportsNoChange() throws Exception {
    String id = twin("NOCHG-1", newVendor(), "No change item " + marker);
    IncomingDocument row = OBDal.getInstance().get(IncomingDocument.class, id);
    String documentBefore = row.getCurrentData();
    String tokenBefore = tokenOf(id);
    InvoiceInboxCommittedFixtures.awaitClockAdvance(2);

    InvoiceInboxApply.Corrected none = InvoiceInboxApply.applyCorrection(row, edit -> {
    });

    assertNull(none.refusal());
    assertFalse(none.changed());
    assertEquals(documentBefore, text("SELECT current_data FROM etgo_incoming_document WHERE"
        + " etgo_incoming_document_id = :id", id));
    assertEquals(tokenBefore, tokenOf(id));
  }

  @Test
  public void aCorrectionThatStoresSomethingReportsTheChange() throws Exception {
    String product = "Change item " + marker;
    firstOfTheSupplier(newVendor(), product, "CHG-A");
    String idB = twin("CHG-B", newVendor(), product);
    IncomingDocument row = OBDal.getInstance().get(IncomingDocument.class, idB);

    InvoiceInboxConfirmRematch.Outcome outcome = InvoiceInboxConfirmRematch.run(row,
        new JSONObject(row.getCurrentData()), InvoiceInboxReview.lookupsFor(row.getTargetType()));

    assertNull(outcome.refusal());
    assertTrue("the stale vendor was linked and stored", outcome.linkedAnything());
    assertEquals("linked", stored(idB).getJSONObject("header").getJSONObject("vendor")
        .getString("state"));
  }

  /** The vendor block of a document that prints nothing of the supplier's address. */
  private static JSONObject withoutPrintedAddress(JSONObject vendor) throws Exception {
    JSONObject extracted = vendor.getJSONObject("extracted");
    for (String key : new String[] { "address", "postalCode", "city", "country" }) {
      extracted.remove(key);
    }
    return vendor;
  }

  /** Marks the row as a person left it after the review: READY and reviewed. */
  private static void markReady(String id) {
    IncomingDocument row = OBDal.getInstance().get(IncomingDocument.class, id);
    row.setStatus("READY");
    row.setReviewed(true);
    OBDal.getInstance().save(row);
    OBDal.getInstance().flush();
  }

  // ---- fixtures of the block

  /** A confirmed and posted first document of the supplier: its vendor and products exist for good. */
  private JSONObject firstOfTheSupplier(JSONObject vendor, String productName, String number)
      throws Exception {
    JSONObject body = confirmed(twin(number, vendor, productName));
    complete(body.getJSONObject("invoice").getString(ID));
    return body;
  }

  /** Marks the invoice posted as the real completion leaves it (the history only reads those). */
  private static void complete(String invoiceId) {
    update("UPDATE c_invoice SET docstatus = 'CO' WHERE c_invoice_id = :id", ID, invoiceId);
  }

  /** A pending document with one new product, for the vendor as given. */
  private String twin(String number, JSONObject vendor, String productName) throws Exception {
    return row("PENDING_REVIEW", document(vendor, new JSONArray()
        .put(newLine(productName, "1", "10.00", null, IVA_21, "21", "D")), number), false);
  }

  private JSONObject confirmed(String id) throws Exception {
    NeoResponse response = InvoiceInboxConfirm.confirm(id, null);
    assertEquals(response.getBody().toString(), 200, response.getHttpStatus());
    return response.getBody();
  }

  private static String vendorOf(JSONObject confirmAnswer) throws Exception {
    return text("SELECT c_bpartner_id FROM c_invoice WHERE c_invoice_id = :id",
        confirmAnswer.getJSONObject("invoice").getString(ID));
  }

  /** The new vendor of the block, named and with the tax id given (the shared one by default). */
  private JSONObject vendorBlock(String name, String taxId) throws Exception {
    JSONObject vendor = newVendor();
    vendor.getJSONObject("extracted").put("name", name).put("taxId", taxId);
    return vendor;
  }

  private static JSONObject stored(String id) throws Exception {
    return new JSONObject(text("SELECT current_data FROM etgo_incoming_document WHERE"
        + " etgo_incoming_document_id = :id", id));
  }

  private static String tokenOf(String id) {
    IncomingDocument row = OBDal.getInstance().get(IncomingDocument.class, id);
    OBDal.getInstance().refresh(row);
    return NeoDateFormat.toAuditToken(row.getUpdated());
  }

  private static long vendorsWithTaxId(JSONObject vendor) throws Exception {
    return scalar("SELECT count(*) FROM c_bpartner WHERE ad_client_id = '" + CLIENT_ID
        + "' AND taxid = '" + vendor.getJSONObject("extracted").getString("taxId") + "'");
  }

  private static long productsNamed(String name) {
    return Long.parseLong(text("SELECT count(*) FROM m_product WHERE name = :id", name));
  }

  /** The printed text of the only line of the document, as the extraction stored it. */
  private static void setExtraction(String id, String printed) throws Exception {
    OBDal.getInstance().get(IncomingDocument.class, id).setExtractedData(new JSONObject()
        .put("line_items", new JSONArray().put(new JSONObject().put("description", printed)))
        .toString());
    OBDal.getInstance().flush();
  }

  /**
   * A vendor of the tenant that exists already and has a real address: created by confirming a
   * throwaway document (the production path), then given the tax id asked for ({@code null} for none).
   */
  private String existingVendor(String name, String taxId) throws Exception {
    String temporary = cif(Math.abs((marker + counter).hashCode()) % 10000000);
    JSONObject body = confirmed(twin("EXIST-" + (++counter), vendorBlock(name, temporary),
        "Existing item " + marker + counter));
    String vendorId = vendorOf(body);
    if (taxId == null) {
      update("UPDATE c_bpartner SET taxid = NULL WHERE c_bpartner_id = :id", ID, vendorId);
    } else {
      update("UPDATE c_bpartner SET taxid = :tax WHERE c_bpartner_id = :id", "tax", taxId, ID,
          vendorId);
    }
    return vendorId;
  }

  /** A vendor without address, inserted in the test transaction (rolled back with it). */
  private String insertVendor(String clientId, String orgId, String name, String taxId) {
    String id = plain("SELECT get_uuid()");
    String insert = "INSERT INTO c_bpartner (c_bpartner_id, ad_client_id, ad_org_id, createdby,"
        + " updatedby, value, name, c_bp_group_id, isvendor, taxid) VALUES (:id, :client, :org,"
        + " :user, :user, :value, :name, :group, 'Y', " + (taxId == null ? "NULL" : ":tax") + ")";
    if (taxId == null) {
      update(insert, ID, id, "client", clientId, "org", orgId, "user", USER_ID, "value", id,
          "name", name, "group", GROUP_VENDORS);
    } else {
      update(insert, ID, id, "client", clientId, "org", orgId, "user", USER_ID, "value", id,
          "name", name, "group", GROUP_VENDORS, "tax", taxId);
    }
    return id;
  }

  /** A purchasable product of the tenant, inserted in the test transaction. */
  private String insertProduct(String name) {
    String id = plain("SELECT get_uuid()");
    update("INSERT INTO m_product (m_product_id, ad_client_id, ad_org_id, createdby, updatedby,"
        + " value, name, c_uom_id, m_product_category_id, c_taxcategory_id) VALUES (:id, :client,"
        + " :org, :user, :user, :value, :name, :uom, :category, :taxCategory)", ID, id, "client",
        CLIENT_ID, "org", ORG_ID, "user", USER_ID, "value", id, "name", name, "uom", UOM_METER,
        "category", CATEGORY, "taxCategory", TAX_CATEGORY_IVA_21);
    return id;
  }

  @Test
  public void aNewSupplierWithNoPaymentChoiceCannotBeConfirmed() throws Exception {
    JSONArray lines = new JSONArray()
        .put(newLine("Missing term " + marker, "1", "10.00", null, IVA_21, "21", "D"));
    JSONObject review = document(newVendor(), lines, "NO-TERM");
    JSONObject header = review.getJSONObject("header");
    header.remove("proposedPaymentTerms");
    header.remove("dueDate");
    String id = row("PENDING_REVIEW", review, false);
    long invoicesBefore = count("c_invoice");
    long vendorsBefore = count("c_bpartner");

    NeoResponse response = InvoiceInboxConfirm.confirm(id, null);

    assertEquals(response.getBody().toString(), 422, response.getHttpStatus());
    assertNull(text("SELECT c_invoice_id FROM etgo_incoming_document WHERE"
        + " etgo_incoming_document_id = :id", id));
    assertEquals(invoicesBefore, count("c_invoice"));
    assertEquals(vendorsBefore, count("c_bpartner"));
  }

  @Test
  public void returningToThePrintedDueDateKeepsBothEditsAndTheAdjustedMarker() throws Exception {
    JSONArray lines = new JSONArray()
        .put(newLine("Edited deadline " + marker, "1", "10.00", null, IVA_21, "21", "D"));
    JSONObject review = document(newVendor(), lines, "ADJUST-DUE");
    JSONObject header = review.getJSONObject("header");
    header.put("printedDueDate", header.getString("dueDate"));
    header.put("originalPayment", new JSONObject().put("dueDate", header.getString("dueDate")));
    review.put("paymentHistory", new JSONArray().put(new JSONObject().put("legacy", true)));
    String id = row("PENDING_REVIEW", review, false);

    assertEquals(200, changeDueDate(id, "2026-11-19").getHttpStatus());
    NeoResponse reverted = changeDueDate(id, "2026-11-03");
    assertEquals(reverted.getBody().toString(), 200, reverted.getHttpStatus());

    JSONObject stored = new JSONObject(text("SELECT current_data FROM etgo_incoming_document"
        + " WHERE etgo_incoming_document_id = :id", id));
    assertEquals("2026-11-03", stored.getJSONObject("header").getString("dueDate"));
    assertEquals("2026-11-03", stored.getJSONObject("header").getString("printedDueDate"));
    assertEquals("Y", text("SELECT adjusted FROM etgo_incoming_document WHERE"
        + " etgo_incoming_document_id = :id", id));
    // No append-only log: the original AI proposal stays as stored and the legacy log is dropped.
    assertFalse(stored.has("paymentHistory"));
    assertEquals("2026-11-03", stored.getJSONObject("header").getJSONObject("originalPayment")
        .getString("dueDate"));
  }

  private static NeoResponse changeDueDate(String id, String dueDate) throws Exception {
    IncomingDocument row = OBDal.getInstance().get(IncomingDocument.class, id);
    JSONObject operation = new JSONObject().put("op", "setHeader").put("dueDate", dueDate);
    JSONObject request = new JSONObject().put("updated", NeoDateFormat.toAuditToken(row.getUpdated()))
        .put("operations", new JSONArray().put(operation));
    return InvoiceInboxApply.apply(id, request);
  }

  @Test
  public void confirmationAppliesTheProposedTermToTheInvoiceAndNewSupplier() throws Exception {
    JSONArray lines = new JSONArray()
        .put(newLine("Payment " + marker, "1", "10.00", null, IVA_21, "21", "D"));
    JSONObject review = document(newVendor(), lines, "PAY-1");
    int days = unusedPaymentDays();
    JSONObject header = review.getJSONObject("header");
    putPaymentProposal(header, days);
    header.put("mixedPaymentSchedule", true).put("printedDueDate", "2026-11-04");
    String id = row("PENDING_REVIEW", review, false);
    long termsBefore = count("c_paymentterm");

    NeoResponse response = InvoiceInboxConfirm.confirm(id, null);

    assertEquals(response.getBody().toString(), 200, response.getHttpStatus());
    String invoiceId = response.getBody().getJSONObject("invoice").getString(ID);
    assertEquals(termsBefore + 1, count("c_paymentterm"));
    assertEquals(String.valueOf(days), text("SELECT pt.netdays FROM c_invoice i JOIN c_paymentterm pt"
        + " ON pt.c_paymentterm_id = i.c_paymentterm_id WHERE i.c_invoice_id = :id", invoiceId));
    // created through the payment-term customization: its naming, search key and organization
    assertEquals(days + " Días", text("SELECT pt.name FROM c_invoice i JOIN c_paymentterm pt"
        + " ON pt.c_paymentterm_id = i.c_paymentterm_id WHERE i.c_invoice_id = :id", invoiceId));
    assertEquals(days + "D", text("SELECT pt.value FROM c_invoice i JOIN c_paymentterm pt"
        + " ON pt.c_paymentterm_id = i.c_paymentterm_id WHERE i.c_invoice_id = :id", invoiceId));
    assertEquals(ORG_ID, text("SELECT pt.ad_org_id FROM c_invoice i JOIN c_paymentterm pt"
        + " ON pt.c_paymentterm_id = i.c_paymentterm_id WHERE i.c_invoice_id = :id", invoiceId));
    assertEquals(text("SELECT c_paymentterm_id FROM c_invoice WHERE c_invoice_id = :id", invoiceId),
        text("SELECT bp.po_paymentterm_id FROM c_invoice i JOIN c_bpartner bp"
            + " ON bp.c_bpartner_id = i.c_bpartner_id WHERE i.c_invoice_id = :id", invoiceId));
    String description = text("SELECT description FROM c_invoice WHERE c_invoice_id = :id",
        invoiceId);
    assertNotNull(description);
    // the note prints the dates in the instance's display format, not ISO (D26)
    assertTrue(description, description.contains(NeoDateFormat.formatUiDate(
        LocalDate.parse(header.getString("printedDueDate")))));
    assertTrue(description, description.contains(NeoDateFormat.formatUiDate(
        LocalDate.parse(header.getString("dueDate")))));
    assertEquals(header.getString("dueDate"), nativeDueOfInvoice(invoiceId));
  }

  /**
   * The due date the native calculation gives the invoice from the term it holds. Completion is
   * mocked in this class (the real one commits), so the payment schedule is not generated here: the
   * schedule is built from this very calculation (C_INVOICE_POST).
   */
  private static String nativeDueOfInvoice(String invoiceId) {
    return text("SELECT to_char(c_paymentduedate(i.c_bpartner_id, i.issotrx, pt.fixmonthday,"
        + " pt.fixmonthday2, pt.fixmonthday3, pt.netdays, pt.fixmonthoffset, pt.netday,"
        + " pt.isnextbusinessday, i.dateinvoiced), 'YYYY-MM-DD') FROM c_invoice i"
        + " JOIN c_paymentterm pt ON pt.c_paymentterm_id = i.c_paymentterm_id"
        + " WHERE i.c_invoice_id = :id", invoiceId);
  }

  @Test
  public void aPrintedSaturdayDueDateConfirmsWithTheExistingTermAtTheNativeMonday()
      throws Exception {
    String twentyDays = plain("SELECT c_paymentterm_id FROM c_paymentterm WHERE ad_client_id = '"
        + CLIENT_ID + "' AND netdays = 20 AND isduefixed = 'N' AND isactive = 'Y' LIMIT 1");
    JSONArray lines = new JSONArray()
        .put(newLine("Saturday " + marker, "1", "10.00", null, IVA_21, "21", "D"));
    JSONObject review = document(newVendor(), lines, "PAY-SAT");
    JSONObject header = review.getJSONObject("header");
    // 2026-11-02 + 20 days is Saturday 2026-11-22; native moves it to Monday
    header.put("paymentTerms", new JSONObject().put("id", twentyDays).put("name", "20 Días")
        .put("days", 20)).put("proposedPaymentTerms", JSONObject.NULL)
        .put("printedDueDate", "2026-11-22").put("dueDate", "2026-11-23");
    String id = row("PENDING_REVIEW", review, false);
    long termsBefore = count("c_paymentterm");

    NeoResponse response = InvoiceInboxConfirm.confirm(id, null);

    assertEquals(response.getBody().toString(), 200, response.getHttpStatus());
    String invoiceId = response.getBody().getJSONObject("invoice").getString(ID);
    assertEquals("no duplicate term", termsBefore, count("c_paymentterm"));
    assertEquals(twentyDays, text("SELECT c_paymentterm_id FROM c_invoice WHERE c_invoice_id = :id",
        invoiceId));
    assertEquals("2026-11-23", nativeDueOfInvoice(invoiceId));
  }

  @Test
  public void aProposalReactivatesTheInactiveSimpleTermInsteadOfCreatingAnother() throws Exception {
    int days = unusedPaymentDays();
    String inactive = insertTerm(days + " Días", days, false, false);
    JSONArray lines = new JSONArray()
        .put(newLine("Reactivate " + marker, "1", "10.00", null, IVA_21, "21", "D"));
    JSONObject review = document(newVendor(), lines, "PAY-REACT");
    putPaymentProposal(review.getJSONObject("header"), days);
    String id = row("PENDING_REVIEW", review, false);
    long termsBefore = count("c_paymentterm");

    NeoResponse response = InvoiceInboxConfirm.confirm(id, null);

    assertEquals(response.getBody().toString(), 200, response.getHttpStatus());
    String invoiceId = response.getBody().getJSONObject("invoice").getString(ID);
    assertEquals(termsBefore, count("c_paymentterm"));
    assertEquals(inactive, text("SELECT c_paymentterm_id FROM c_invoice WHERE c_invoice_id = :id",
        invoiceId));
    assertEquals("Y", plain("SELECT isactive FROM c_paymentterm WHERE c_paymentterm_id = '"
        + inactive + "'"));
  }

  @Test
  public void aRefusedTermCreationRollsBackTheWholeConfirmation() throws Exception {
    int days = unusedPaymentDays();
    long termsBefore = count("c_paymentterm");
    // not simple (a fixed day), so it does not match the days, yet it takes the name the create derives
    insertTerm(days + " Días", days + 1, true, true);
    JSONArray lines = new JSONArray()
        .put(newLine("Refused term " + marker, "1", "10.00", null, IVA_21, "21", "D"));
    JSONObject review = document(newVendor(), lines, "PAY-DUP");
    putPaymentProposal(review.getJSONObject("header"), days);
    String id = row("PENDING_REVIEW", review, false);
    long invoicesBefore = count("c_invoice");
    long vendorsBefore = count("c_bpartner");

    NeoResponse response = InvoiceInboxConfirm.confirm(id, null);

    assertEquals(response.getBody().toString(), 422, response.getHttpStatus());
    assertTrue(response.getBody().toString(), response.getBody().toString().contains("paymentTerm"));
    assertEquals(invoicesBefore, count("c_invoice"));
    assertEquals(vendorsBefore, count("c_bpartner"));
    assertEquals(termsBefore, count("c_paymentterm"));
  }

  @Test
  public void aStaleDueDateThatTheTermNoLongerProducesIsRefusedWithTheMismatchCode()
      throws Exception {
    JSONArray lines = new JSONArray()
        .put(newLine("Stale " + marker, "1", "10.00", null, IVA_21, "21", "D"));
    JSONObject review = document(newVendor(), lines, "PAY-STALE");
    JSONObject header = review.getJSONObject("header");
    header.put("dueDate", "2026-11-04");
    String id = row("PENDING_REVIEW", review, false);
    long invoicesBefore = count("c_invoice");

    NeoResponse response = InvoiceInboxConfirm.confirm(id, null);

    assertEquals(response.getBody().toString(), 422, response.getHttpStatus());
    assertTrue(response.getBody().toString(), response.getBody().toString()
        .contains("payment_term_mismatch"));
    assertEquals(invoicesBefore, count("c_invoice"));
  }

  // ---------------------------------------------------------------- the unit rolls back as a whole

  @Test
  public void aRefusedCompletionLeavesNeitherVendorNorProductsNorInvoiceNorSequenceBump()
      throws Exception {
    completion.when(() -> InvoiceCompletionService.completeInvoiceOrThrow(anyString(), any()))
        .thenThrow(new org.openbravo.base.exception.OBException("The period is closed"));
    String sequenceBefore = sequence("DocumentNo_M_Product");
    String bpSequenceBefore = sequence("BusinessPartner-EM_Etgo_Identifier");
    JSONArray lines = new JSONArray()
        .put(newLine("RB-1 " + marker, "1", "10.00", null, IVA_21, "21", "D"))
        .put(newLine("RB-2 " + marker, "1", "20.00", null, IVA_21, "21", "D"));
    JSONObject review = document(newVendor(), lines, "RB-1");
    putPaymentProposal(review.getJSONObject("header"), unusedPaymentDays());
    String id = row("PENDING_REVIEW", review, false);
    OBDal.getInstance().commitAndClose();
    long termsBefore = count("c_paymentterm");
    long invoicesBefore = count("c_invoice");
    long productsBefore = count("m_product");
    long vendorsBefore = count("c_bpartner");
    long locationsBefore = count("c_bpartner_location");
    try {
      NeoResponse response = InvoiceInboxConfirm.confirm(id, null);

      assertEquals(422, response.getHttpStatus());
      JSONObject error = response.getBody().getJSONObject("error");
      assertEquals("confirm_failed", error.getString("code"));
      assertEquals("The period is closed", error.getString("detail"));
      assertEquals("refused", error.getString("detailCode"));
      assertEquals("The period is closed", error.getJSONObject("detailParams").getString("message"));
      // nothing the unit created survived: the whole rollback, the sequence included
      assertEquals(0L, scalar("SELECT count(*) FROM c_bpartner WHERE name LIKE '" + marker
          + "%'"));
      assertEquals(0L, scalar("SELECT count(*) FROM m_product WHERE name LIKE '%" + marker
          + "'"));
      assertEquals(termsBefore, count("c_paymentterm"));
      assertEquals(invoicesBefore, count("c_invoice"));
      assertEquals(productsBefore, count("m_product"));
      assertEquals(vendorsBefore, count("c_bpartner"));
      assertEquals(locationsBefore, count("c_bpartner_location"));
      assertEquals(sequenceBefore, sequence("DocumentNo_M_Product"));
      assertEquals(bpSequenceBefore, sequence("BusinessPartner-EM_Etgo_Identifier"));
      // the failure is recorded on the row, in its own transaction
      assertEquals("ERROR", text("SELECT status FROM etgo_incoming_document WHERE "
          + "etgo_incoming_document_id = :id", id));
      assertEquals("CONFIRM_FAILED", text("SELECT error_code FROM etgo_incoming_document WHERE "
          + "etgo_incoming_document_id = :id", id));
      // an identifier, not text: the JSON the SPA translates by code
      assertNotNull(InvoiceInboxFailureDetail.parse(text("SELECT error_detail FROM "
          + "etgo_incoming_document WHERE etgo_incoming_document_id = :id", id)).orElse(null));
      // the retry the user asks for works on the same row, and consumes the SAME product keys
      completion.reset();
      NeoResponse retry = InvoiceInboxConfirm.confirm(id, null);

      assertEquals(retry.getBody().toString(), 200, retry.getHttpStatus());
      assertTrue(retry.getBody().getBoolean("createdVendor"));
      assertEquals(sequenceBefore, plain("SELECT min(value) FROM m_product WHERE name LIKE '%"
          + marker + "'").replaceAll("^\\D*", ""));
      assertEquals(null, text("SELECT error_code FROM etgo_incoming_document WHERE "
          + "etgo_incoming_document_id = :id", id));
    } finally {
      deleteCommitted(id);
    }
  }

  // ------------------------------------------------- engine against the model, with real taxes

  @Test
  public void twoTaxesOfTheSameRateInDocumentMode() throws Exception {
    String sameRate = tax("D-21", "D", "21");
    JSONArray lines = new JSONArray()
        .put(newLine("TW-1 " + marker, "1", "0.50", null, IVA_21, "21", "D"))
        .put(newLine("TW-2 " + marker, "1", "0.50", null, sameRate, "21", "D"));

    BigDecimal engine = confirmedTotal(lines, newVendor(), EUR);

    // the model groups by rate (0.21); the engine by tax record (0.11 + 0.11): one unit apart
    assertEquals(0, engine.compareTo(new BigDecimal("1.22")));
  }

  @Test
  public void aLineBasedTaxIsRoundedPerLineAsTheModelDoes() throws Exception {
    String lineTax = tax("L-10", "L", "10");
    JSONArray lines = new JSONArray()
        .put(newLine("LB-1 " + marker, "1", "0.05", null, lineTax, "10", "L"))
        .put(newLine("LB-2 " + marker, "1", "0.05", null, lineTax, "10", "L"))
        .put(newLine("LB-3 " + marker, "1", "0.05", null, lineTax, "10", "L"));

    BigDecimal engine = confirmedTotal(lines, newVendor(), EUR);

    assertEquals(0, engine.compareTo(new BigDecimal("0.18")));
    assertEquals(0, engine.compareTo(InvoiceInboxTotals.totals(lines, 2).total()));
  }

  @Test
  public void aSixDecimalDiscountGivesTheModelsTotal() throws Exception {
    JSONArray lines = new JSONArray()
        .put(newLine("SD-1 " + marker, "7", "9.999999", "12.345678", IVA_21, "21", "D"));

    BigDecimal engine = confirmedTotal(lines, newVendor(), EUR);

    assertEquals(0, engine.compareTo(InvoiceInboxTotals.totals(lines, 2).total()));
  }

  @Test
  public void aSummaryTaxWithChildRatesStaysWithinTheTolerance() throws Exception {
    String summary = "EE2A833CD42247C5BD6ABC41BE0ECD49";
    JSONArray lines = new JSONArray()
        .put(newLine("SM-1 " + marker, "1", "0.50", null, summary, "15", "D"))
        .put(newLine("SM-2 " + marker, "3", "33.33", null, summary, "15", "D"));

    BigDecimal engine = confirmedTotal(lines, newVendor(), EUR);

    BigDecimal model = InvoiceInboxTotals.totals(lines, 2).total();
    assertTrue(engine + " vs " + model,
        engine.subtract(model).abs().compareTo(new BigDecimal("0.01")) <= 0);
  }

  @Test
  public void aNegativeCreditGivesTheNegativeTotalOfTheModel() throws Exception {
    JSONArray lines = new JSONArray()
        .put(newLine("NC-1 " + marker, "-1", "100.00", null, IVA_21, "21", "D"));

    BigDecimal engine = confirmedTotal(lines, newVendor(), EUR);

    assertEquals(0, engine.compareTo(new BigDecimal("-121.00")));
  }

  /**
   * A document in a currency other than the tenant default, with a purchase list in that currency,
   * is verified at the decimals of its own currency. USD is used because the selector allowlist
   * (CurrencyIsoAllowlistSelectorPolicy) only offers EUR, USD and GBP, and the API refuses any
   * other currency in the invoice header; all three have two decimals. The whole-unit case (JPY,
   * scale 0) therefore cannot go through the full confirm: it stays covered by
   * InvoiceInboxConfirmVerifyTest#theScaleFollowsTheInvoiceCurrency and the scale-0 cases of
   * InvoiceInboxTotalsTest.
   */
  @Test
  public void aNonDefaultCurrencyIsVerifiedAtItsOwnTwoDecimalScale() throws Exception {
    rate(EUR, USD, "1.1");
    rate(USD, EUR, "0.909091");
    JSONArray lines = new JSONArray()
        .put(newLine("US-1 " + marker, "3", "1234.5", null, IVA_21, "21", "D"))
        .put(newLine("US-2 " + marker, "1", "99.5", "7.5", IVA_21, "21", "D"));

    BigDecimal engine = confirmedTotal(lines,
        persistedVendor(purchaseList("USD", USD, false)), USD);

    assertEquals(0, engine.compareTo(engine.setScale(2, java.math.RoundingMode.HALF_UP)));
    assertEquals(0, engine.compareTo(InvoiceInboxTotals.totals(lines, 2).total()));
  }

  // ------------------------------------------------- price lists of a linked vendor

  @Test
  public void aVendorWithATaxIncludedPurchaseListIsRefusedAndNothingIsCreated() throws Exception {
    JSONArray lines = new JSONArray()
        .put(newLine("TI-1 " + marker, "1", "10.00", null, IVA_21, "21", "D"));
    JSONObject vendor = persistedVendor(purchaseList("TI", EUR, true));
    String id = row("PENDING_REVIEW", document(vendor, lines, "TI-1"), false);
    long invoicesBefore = count("c_invoice");
    long productsBefore = count("m_product");

    NeoResponse response = InvoiceInboxConfirm.confirm(id, null);

    assertEquals(response.getBody().toString(), 422, response.getHttpStatus());
    assertEquals("price_list_tax_included",
        response.getBody().getJSONObject("error").getString("code"));
    assertEquals(invoicesBefore, count("c_invoice"));
    assertEquals(productsBefore, count("m_product"));
    assertEquals("PENDING_REVIEW", text("SELECT status FROM etgo_incoming_document WHERE "
        + "etgo_incoming_document_id = :id", id));
  }

  @Test
  public void aVendorWithoutAPurchaseListUsesTheDefaultPurchaseList() throws Exception {
    JSONArray lines = new JSONArray()
        .put(newLine("DL-1 " + marker, "1", "10.00", null, IVA_21, "21", "D"));
    assertTrue("the tenant needs a default purchase price list "
        + "(referencedata/sampledata/GOClient/M_PRICELIST.xml, 'Tarifa de compra principal')",
        scalar("SELECT count(*) FROM m_pricelist WHERE ad_client_id = '" + CLIENT_ID
            + "' AND issopricelist = 'N' AND isdefault = 'Y' AND isactive = 'Y'") >= 1);
    JSONObject vendor = persistedVendor(null);
    String id = row("PENDING_REVIEW", document(vendor, lines, "DL-1"), false);

    NeoResponse response = InvoiceInboxConfirm.confirm(id, null);

    assertEquals(response.getBody().toString(), 200, response.getHttpStatus());
    assertEquals(false, response.getBody().getBoolean("createdVendor"));
    String invoicePriceList = text("SELECT m_pricelist_id FROM c_invoice WHERE c_invoice_id = :id",
        response.getBody().getJSONObject("invoice").getString(ID));
    assertEquals("the invoice takes a default purchase price list of the tenant", 1L,
        scalar("SELECT count(*) FROM m_pricelist WHERE m_pricelist_id = '" + invoicePriceList
            + "' AND ad_client_id = '" + CLIENT_ID + "' AND issopricelist = 'N'"
            + " AND isdefault = 'Y'"));
  }


  // ------------------------------------------------- concurrent actions on one committed row

  @Test
  public void twoConfirmsOfTheSameRowAreSerialisedAndTheSecondOneIsAlreadyConfirmed()
      throws Exception {
    String id = committedRow("PENDING_REVIEW");
    try {
      Race race = new Race(id);
      race.holdTheLock();

      Future<NeoResponse> second = race.pool.submit(() -> inOwnSession(() -> {
        InvoiceInboxConfirmClaim.Opened opened = InvoiceInboxConfirmClaim.open(id, "");
        return opened.response() == null && opened.alreadyConfirmed()
            ? NeoResponse.ok(new JSONObject().put("alreadyConfirmed", true))
            : NeoResponse.error(500, "not the idempotent answer");
      }));
      race.assertBlocked(second);
      race.finish(true);

      assertTrue(second.get(20, TimeUnit.SECONDS).getBody().getBoolean("alreadyConfirmed"));
      assertEquals("CONFIRMED", committedText("status", id));
      assertEquals(race.invoiceId, committedText("c_invoice_id", id));
    } finally {
      deleteCommitted(id);
    }
  }

  @Test
  public void aDiscardRacingAConfirmLosesAndTheRowStaysConfirmed() throws Exception {
    String id = committedRow("PENDING_REVIEW");
    try {
      Race race = new Race(id);
      race.holdTheLock();

      Future<NeoResponse> discard = race.pool.submit(() -> inOwnSession(
          () -> discardAndCommit(id)));
      race.assertBlocked(discard);
      race.finish(true);

      NeoResponse response = discard.get(20, TimeUnit.SECONDS);
      assertEquals(response.getBody().toString(), 409, response.getHttpStatus());
      assertEquals("not_discardable", response.getBody().getJSONObject("error").getString("code"));
      assertEquals("CONFIRMED", committedText("status", id));
      assertNull(committedText("discarded_at", id));
    } finally {
      deleteCommitted(id);
    }
  }

  @Test
  public void aDiscardRacingAConfirmThatFailsWinsTheRow() throws Exception {
    String id = committedRow("PENDING_REVIEW");
    try {
      Race race = new Race(id);
      race.holdTheLock();

      Future<NeoResponse> discard = race.pool.submit(() -> inOwnSession(
          () -> discardAndCommit(id)));
      race.assertBlocked(discard);
      race.finish(false);

      assertEquals(200, discard.get(20, TimeUnit.SECONDS).getHttpStatus());
      assertEquals("DISCARDED", committedText("status", id));
    } finally {
      deleteCommitted(id);
    }
  }

  @Test
  public void anApplyRacingAConfirmIsRefusedAndTheDocumentIsNotTouched() throws Exception {
    String id = committedRow("PENDING_REVIEW");
    try {
      String token = committedToken(id);
      String documentBefore = committedText("current_data", id);
      Race race = new Race(id);
      race.holdTheLock();

      Future<NeoResponse> apply = race.pool.submit(() -> inOwnSession(() -> {
        JSONObject body = new JSONObject().put("updated", token).put("operations",
            new JSONArray().put(new JSONObject("{op:'setHeader',documentNo:'RACE-2'}")));
        return InvoiceInboxApply.apply(id, body);
      }));
      race.assertBlocked(apply);
      race.finish(true);

      NeoResponse response = apply.get(20, TimeUnit.SECONDS);
      assertEquals(response.getBody().toString(), 409, response.getHttpStatus());
      assertEquals("not_editable", response.getBody().getJSONObject("error").getString("code"));
      assertEquals(documentBefore, committedText("current_data", id));
    } finally {
      deleteCommitted(id);
    }
  }

  @Test
  public void aConfirmRacingADiscardIsRefusedAsNotConfirmable() throws Exception {
    String id = committedRow("PENDING_REVIEW");
    try {
      assertEquals(200, onAnotherThread(() -> discardAndCommit(id)).getHttpStatus());

      InvoiceInboxConfirmClaim.Opened opened = onAnotherThread(
          () -> InvoiceInboxConfirmClaim.open(id, ""));

      assertEquals(409, opened.response().getHttpStatus());
      assertEquals("not_confirmable",
          opened.response().getBody().getJSONObject("error").getString("code"));
      assertEquals("DISCARDED", opened.response().getBody().getJSONObject("error")
          .getString("documentStatus"));
    } finally {
      deleteCommitted(id);
    }
  }

  /**
   * One thread that claims the row (taking its lock) and then confirms it or lets it go, on its own
   * session and connection: the test thread and the others contend with it for real.
   */
  private final class Race {
    final ExecutorService pool = Executors.newFixedThreadPool(3);
    final String rowId;
    final String invoiceId = plain("SELECT c_invoice_id FROM c_invoice WHERE ad_client_id = '"
        + CLIENT_ID + "' AND issotrx = 'N' ORDER BY created LIMIT 1");
    private final CountDownLatch locked = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private volatile boolean confirm;
    private Future<Boolean> holder;

    Race(String rowId) {
      this.rowId = rowId;
    }

    void holdTheLock() throws Exception {
      holder = pool.submit(() -> inOwnSession(() -> {
        InvoiceInboxConfirmClaim.Opened opened = InvoiceInboxConfirmClaim.open(rowId, "");
        assertNull(opened.response());
        locked.countDown();
        assertTrue(release.await(30, TimeUnit.SECONDS));
        if (confirm) {
          OBContext.setAdminMode(false);
          try {
            IncomingDocument row = opened.row();
            row.setStatus("CONFIRMED");
            row.setInvoice(OBDal.getInstance().get(Invoice.class, invoiceId));
            OBDal.getInstance().save(row);
            OBDal.getInstance().flush();
          } finally {
            OBContext.restorePreviousMode();
          }
          OBDal.getInstance().commitAndClose();
        } else {
          OBDal.getInstance().rollbackAndClose();
        }
        return true;
      }));
      assertTrue("the first confirm never took the lock", locked.await(30, TimeUnit.SECONDS));
    }

    /** The contender must still be waiting for the lock while the holder has not let go. */
    void assertBlocked(Future<?> contender) throws Exception {
      try {
        contender.get(1500, TimeUnit.MILLISECONDS);
        throw new AssertionError("the contender was not blocked by the lock of the first one");
      } catch (TimeoutException expected) {
        assertFalse(contender.isDone());
      }
    }

    void finish(boolean confirmed) throws Exception {
      confirm = confirmed;
      release.countDown();
      try {
        assertTrue(holder.get(30, TimeUnit.SECONDS));
      } catch (ExecutionException e) {
        throw new AssertionError("the first confirm failed", e.getCause());
      } finally {
        pool.shutdown();
      }
    }
  }

  /** What the request end does for a discard: it commits the answer that wrote. */
  private static NeoResponse discardAndCommit(String id) {
    NeoResponse response = InvoiceInboxDiscard.discard(id);
    if (response.getHttpStatus() == 200) {
      OBDal.getInstance().commitAndClose();
    }
    return response;
  }

  private <T> T onAnotherThread(Callable<T> task) throws Exception {
    ExecutorService single = Executors.newSingleThreadExecutor();
    try {
      return single.submit(() -> inOwnSession(task)).get(30, TimeUnit.SECONDS);
    } finally {
      single.shutdown();
    }
  }

  /** Runs the task on the calling thread with its own session, window access and rolled-back end. */
  private <T> T inOwnSession(Callable<T> task) throws Exception {
    OBContext.clearAdminModeStack();
    OBContext.setOBContext(USER_ID, ROLE_ID, CLIENT_ID, ORG_ID);
    setRequestVariables();
    try (MockedStatic<NeoAccessHelper> grant = Mockito.mockStatic(NeoAccessHelper.class, inv -> {
      if ("hasWindowAccess".equals(inv.getMethod().getName()) && inv.getArguments().length == 2) {
        return true;
      }
      return inv.callRealMethod();
    })) {
      return task.call();
    } finally {
      RequestContext.get().setRequest(null);
      OBDal.getInstance().rollbackAndClose();
      OBContext.setOBContext((OBContext) null);
    }
  }

  private static void setRequestVariables() {
    // Selector checks restore the variables only when the caller also has a request.
    HttpServletRequestMock.setRequestMockInRequestContext(
        new VariablesSecureApp(USER_ID, CLIENT_ID, ORG_ID, ROLE_ID, "en_US"));
  }

  /** The row, committed: the one spec fixture that outlives the test transaction. */
  private String committedRow(String status) throws Exception {
    JSONArray lines = new JSONArray()
        .put(newLine("RC-1 " + marker, "1", "10.00", null, IVA_21, "21", "D"));
    String id = row(status, document(newVendor(), lines, "RACE-1"), false);
    OBDal.getInstance().commitAndClose();
    return id;
  }

  private static String committedText(String column, String id) {
    OBDal.getInstance().rollbackAndClose();
    return text("SELECT " + column + " FROM etgo_incoming_document WHERE "
        + "etgo_incoming_document_id = :id", id);
  }

  private static String committedToken(String id) {
    OBDal.getInstance().rollbackAndClose();
    return NeoDateFormat.toAuditToken(
        OBDal.getInstance().get(IncomingDocument.class, id).getUpdated());
  }

  // ------------------------------------- payment-term resolution against the real SQL (ETP-6360)
  //
  // InvoiceInboxApplyTest answers the term queries from an in-memory table, so it cannot tell a
  // wrong predicate, a wrong organization scope or a wrong ordering. These specs run the same
  // production statements on the real database (fixtures are inserted in the test transaction and
  // rolled back with it).

  private static final LocalDate INVOICE_DATE = LocalDate.of(2026, 11, 2);

  /** A review header as the inbox stores it, for a vendor (or none). */
  private static JSONObject termsHeader(String vendorId, LocalDate invoiceDate) throws Exception {
    JSONObject header = new JSONObject().put("invoiceDate", invoiceDate.toString());
    return vendorId == null ? header
        : header.put("vendor", new JSONObject().put(ID, vendorId));
  }

  /** An inbox row of the test client and organization, the scope every term lookup resolves from. */
  private IncomingDocument inboxRow() throws Exception {
    JSONArray lines = new JSONArray()
        .put(newLine("Terms " + marker, "1", "10.00", null, IVA_21, "21", "D"));
    String id = row("PENDING_REVIEW", document(newVendor(), lines, "TERMS-" + (++counter)), false);
    return OBDal.getInstance().get(IncomingDocument.class, id);
  }

  private static void update(String sql, Object... nameValue) {
    NativeQuery<?> query = OBDal.getInstance().getSession().createNativeQuery(sql);
    for (int i = 0; i < nameValue.length; i += 2) {
      query.setParameter((String) nameValue[i], nameValue[i + 1]);
    }
    query.executeUpdate();
  }

  /** A term inserted in the test transaction, in any client and organization. */
  private static String insertTermIn(String client, String org, String name, int days,
      boolean active, boolean fixedDay, int monthOffset) {
    String id = plain("SELECT get_uuid()");
    update("INSERT INTO c_paymentterm (c_paymentterm_id, ad_client_id, ad_org_id, isactive,"
        + " createdby, updatedby, name, isduefixed, fixmonthday, netdays, fixmonthoffset, value,"
        + " isvalid, isnextbusinessday) VALUES (:id, :client, :org, :active, :user, :user, :name,"
        + " :fixed, " + (fixedDay ? "5" : "NULL") + ", :days, :offset, :name, 'Y', 'Y')",
        ID, id, "client", client, "org", org, "active", active ? "Y" : "N", "user", USER_ID,
        "name", name, "fixed", fixedDay ? "Y" : "N", "days", days, "offset", monthOffset);
    return id;
  }

  /** A term with one installment line: not usable by the inbox, whatever its days. */
  private static String insertInstallmentTerm(String name, int days) {
    String id = insertTermIn(CLIENT_ID, ORG_ID, name, days, true, false, 0);
    update("INSERT INTO c_paymenttermline (c_paymenttermline_id, ad_client_id, ad_org_id,"
        + " createdby, updatedby, c_paymentterm_id, line, percentage, netdays) VALUES (get_uuid(),"
        + " :client, :org, :user, :user, :id, 10, 100, 0)",
        "client", CLIENT_ID, "org", ORG_ID, "user", USER_ID, ID, id);
    return id;
  }

  /** An organization of the same client that is not in the tree of the test organization. */
  private String siblingOrganization() {
    String id = plain("SELECT get_uuid()");
    update("INSERT INTO ad_org (ad_org_id, ad_client_id, isactive, createdby, updatedby, value,"
        + " name, ad_orgtype_id, issummary) SELECT :id, ad_client_id, 'Y', :user, :user, :value,"
        + " :name, ad_orgtype_id, 'N' FROM ad_org WHERE ad_org_id = :org",
        ID, id, "user", USER_ID, "value", marker, "name", marker + " sibling", "org", ORG_ID);
    return id;
  }

  /** Makes {@code termId} the only default term of the client ({@code null}: leaves it with none). */
  private static void onlyDefaultTerm(String termId) {
    update("UPDATE c_paymentterm SET isdefault = 'N' WHERE ad_client_id = :client"
        + " AND isdefault = 'Y'", "client", CLIENT_ID);
    if (termId != null) {
      update("UPDATE c_paymentterm SET isdefault = 'Y' WHERE c_paymentterm_id = :id", ID, termId);
    }
  }

  private JSONObject vendorWithTerm(String termId) throws Exception {
    JSONObject vendor = persistedVendor(null);
    if (termId == null) {
      update("UPDATE c_bpartner SET po_paymentterm_id = NULL WHERE c_bpartner_id = :id", ID,
          vendor.getString(ID));
    } else {
      update("UPDATE c_bpartner SET po_paymentterm_id = :term WHERE c_bpartner_id = :id",
          "term", termId, ID, vendor.getString(ID));
    }
    return vendor;
  }

  private static JSONObject proposalDocument(int days, LocalDate invoiceDate) throws Exception {
    JSONObject header = termsHeader(null, invoiceDate).put("paymentTerms", JSONObject.NULL)
        .put("proposedPaymentTerms", new JSONObject().put("name", days + " D\u00edas")
            .put("days", days).put("scopeKey", CLIENT_ID + ":" + ORG_ID))
        .put("dueDate", invoiceDate.plusDays(days).toString());
    return new JSONObject().put("header", header);
  }

  /** The due date native Etendo gives {@code termId} for the date, with no vendor. */
  private static String nativeDueOfTerm(String termId, LocalDate date) {
    return String.valueOf(OBDal.getInstance().getSession().createNativeQuery(
        "SELECT to_char(c_paymentduedate(NULL, 'N', pt.fixmonthday, pt.fixmonthday2,"
            + " pt.fixmonthday3, pt.netdays, pt.fixmonthoffset, pt.netday, pt.isnextbusinessday,"
            + " CAST(:date AS timestamp)), 'YYYY-MM-DD') FROM c_paymentterm pt"
            + " WHERE pt.c_paymentterm_id = :id")
        .setParameter("date", date.toString()).setParameter(ID, termId).uniqueResult());
  }

  // ---- D3: the identity of a term is its days

  @Test
  public void aFixedDayAMonthOffsetOrAnInstallmentTermNeverMatchesADueDate() throws Exception {
    int days = unusedPaymentDays();
    insertTermIn(CLIENT_ID, ORG_ID, marker + " fixed", days, true, true, 0);
    insertTermIn(CLIENT_ID, ORG_ID, marker + " offset", days, true, false, 1);
    insertInstallmentTerm(marker + " split", days);
    IncomingDocument row = inboxRow();
    JSONObject header = termsHeader(null, INVOICE_DATE);

    InvoiceInboxPaymentTerms.Choice proposal = InvoiceInboxPaymentTerms.choiceForDue(header, row,
        INVOICE_DATE, INVOICE_DATE.plusDays(days), true);

    assertNull("none of the three is a simple term, so a new one is proposed", proposal.id());
    assertEquals(Long.valueOf(days), proposal.days());
    assertEquals(days + " D\u00edas", proposal.name());
    assertNull(InvoiceInboxPaymentTerms.lookup(header, row, INVOICE_DATE,
        InvoiceInboxPaymentTerms.SIMPLE_BY_DAYS, (long) days));
    String simple = insertTermIn(CLIENT_ID, ORG_ID, marker + " simple", days, true, false, 0);
    assertEquals("the simple term of those days is the one reused", simple,
        InvoiceInboxPaymentTerms.choiceForDue(header, row, INVOICE_DATE,
            INVOICE_DATE.plusDays(days), true).id());
  }

  // ---- D8: a vendor term with installments falls back to the default

  @Test
  public void aVendorTermWithInstallmentsFallsBackToTheClientsDefaultAndSaysSo() throws Exception {
    int days = unusedPaymentDays();
    String split = insertInstallmentTerm(marker + " split", days);
    String fallback = insertTermIn(CLIENT_ID, ORG_ID, marker + " default", days + 1, true, false, 0);
    onlyDefaultTerm(fallback);
    JSONObject vendor = vendorWithTerm(split);
    JSONObject document = new JSONObject().put("header", termsHeader(vendor.getString(ID),
        INVOICE_DATE));

    InvoiceInboxPaymentTerms.initialize(document, inboxRow());

    JSONObject header = document.getJSONObject("header");
    assertEquals(fallback, header.getJSONObject("paymentTerms").getString(ID));
    assertEquals("supplierTermInstallments", header.getString("paymentNotice"));
    assertEquals(nativeDueOfTerm(fallback, INVOICE_DATE), header.getString("dueDate"));
  }

  @Test
  public void aUsableVendorTermComesBeforeTheClientsDefaultWithoutANotice() throws Exception {
    int days = unusedPaymentDays();
    String own = insertTermIn(CLIENT_ID, ORG_ID, marker + " own", days, true, false, 0);
    onlyDefaultTerm(insertTermIn(CLIENT_ID, ORG_ID, marker + " default", days + 1, true, false, 0));
    JSONObject vendor = vendorWithTerm(own);
    JSONObject document = new JSONObject().put("header", termsHeader(vendor.getString(ID),
        INVOICE_DATE));

    InvoiceInboxPaymentTerms.initialize(document, inboxRow());

    JSONObject header = document.getJSONObject("header");
    assertEquals(own, header.getJSONObject("paymentTerms").getString(ID));
    assertTrue(header.isNull("paymentNotice"));
  }

  // ---- D13 / D20: a term of the client outside the organization tree

  @Test
  public void aSimpleTermInASiblingOrganizationRefusesAnEditNamingTheTermAndItsOrganization()
      throws Exception {
    String sibling = siblingOrganization();
    int active = unusedPaymentDays();
    insertTermIn(CLIENT_ID, sibling, marker + " sib", active, true, false, 0);
    int inactive = unusedPaymentDays();
    insertTermIn(CLIENT_ID, sibling, marker + " sib off", inactive, false, false, 0);
    JSONArray lines = new JSONArray()
        .put(newLine("Sibling " + marker, "1", "10.00", null, IVA_21, "21", "D"));
    String id = row("PENDING_REVIEW", document(newVendor(), lines, "SIB-1"), false);
    String dataBefore = text("SELECT current_data FROM etgo_incoming_document WHERE"
        + " etgo_incoming_document_id = :id", id);

    NeoResponse refused = changeDueDate(id, INVOICE_DATE.plusDays(active).toString());

    assertEquals(refused.getBody().toString(), 422, refused.getHttpStatus());
    JSONObject error = refused.getBody().getJSONObject("error");
    assertEquals("payment_term_out_of_org", error.getString("code"));
    assertEquals("dueDate", error.getString("field"));
    assertEquals(marker + " sib", error.getString("termName"));
    assertEquals(marker + " sibling", error.getString("orgName"));
    assertEquals("an inactive term of the sibling counts too: it cannot be created again",
        "payment_term_out_of_org", changeDueDate(id, INVOICE_DATE.plusDays(inactive).toString())
            .getBody().getJSONObject("error").getString("code"));
    assertEquals(dataBefore, text("SELECT current_data FROM etgo_incoming_document WHERE"
        + " etgo_incoming_document_id = :id", id));
  }

  @Test
  public void aStoredProposalWhoseTermNowExistsInASiblingOrganizationIsDroppedWithTheRefusal()
      throws Exception {
    int days = unusedPaymentDays();
    insertTermIn(CLIENT_ID, siblingOrganization(), marker + " sib", days, true, false, 0);
    JSONObject document = proposalDocument(days, INVOICE_DATE);

    InvoiceInboxPaymentTerms.refreshProposal(document, inboxRow());

    JSONObject header = document.getJSONObject("header");
    assertTrue("the review stops saying the term will be created",
        header.isNull("proposedPaymentTerms"));
    assertTrue(header.isNull("paymentTerms"));
    JSONObject error = header.getJSONObject("paymentError");
    assertEquals("payment_term_out_of_org", error.getString("code"));
    assertEquals(marker + " sib", error.getString("termName"));
    assertEquals(marker + " sibling", error.getString("orgName"));
    assertEquals("the due date is left as it was", INVOICE_DATE.plusDays(days).toString(),
        header.getString("dueDate"));
  }

  @Test
  public void aTermInTheDocumentsTreeWinsOverASiblingsWhenAProposalIsRead() throws Exception {
    int days = unusedPaymentDays();
    insertTermIn(CLIENT_ID, siblingOrganization(), marker + " sib", days, true, false, 0);
    String own = insertTermIn(CLIENT_ID, ORG_ID, marker + " own", days, true, false, 0);
    JSONObject document = proposalDocument(days, INVOICE_DATE);

    InvoiceInboxPaymentTerms.refreshProposal(document, inboxRow());

    JSONObject header = document.getJSONObject("header");
    assertEquals(own, header.getJSONObject("paymentTerms").getString(ID));
    assertFalse(header.has("paymentError"));
  }

  // ---- D15: a term created by another document is picked up on read

  @Test
  public void aProposalSwitchesToTheTermAnotherDocumentCreatedMeanwhile() throws Exception {
    int days = unusedPaymentDays();
    IncomingDocument row = inboxRow();
    JSONObject open = proposalDocument(days, INVOICE_DATE);
    InvoiceInboxPaymentTerms.refreshProposal(open, row);
    assertEquals("nobody created it yet: still a proposal", days,
        open.getJSONObject("header").getJSONObject("proposedPaymentTerms").getInt("days"));

    String created = insertTermIn(CLIENT_ID, ORG_ID, marker + " created", days, true, false, 0);
    JSONObject document = proposalDocument(days, INVOICE_DATE);
    InvoiceInboxPaymentTerms.refreshProposal(document, row);

    JSONObject header = document.getJSONObject("header");
    assertEquals(created, header.getJSONObject("paymentTerms").getString(ID));
    assertTrue(header.isNull("proposedPaymentTerms"));
    assertEquals(nativeDueOfTerm(created, INVOICE_DATE), header.getString("dueDate"));
  }

  @Test
  public void aProposalStaysWhenOnlyAnInactiveTermOfThoseDaysExists() throws Exception {
    int days = unusedPaymentDays();
    insertTermIn(CLIENT_ID, ORG_ID, marker + " off", days, false, false, 0);
    JSONObject document = proposalDocument(days, INVOICE_DATE);

    InvoiceInboxPaymentTerms.refreshProposal(document, inboxRow());

    JSONObject header = document.getJSONObject("header");
    assertTrue(header.isNull("paymentTerms"));
    assertEquals(days, header.getJSONObject("proposedPaymentTerms").getInt("days"));
    assertFalse(header.has("paymentError"));
  }

  // ---- D16: a supplier without a term shows what the purchase invoice header would show

  @Test
  public void aSupplierWithoutATermGetsTheClientsDefaultTermBeforeTheHeadersFirstComboOption()
      throws Exception {
    // named so that it sorts after every other term: the first combo option cannot be it
    String latest = insertTermIn(CLIENT_ID, ORG_ID, "zzzz " + marker + " default",
        unusedPaymentDays(), true, false, 0);
    onlyDefaultTerm(latest);
    JSONObject vendor = vendorWithTerm(null);
    JSONObject document = new JSONObject().put("header", termsHeader(vendor.getString(ID),
        INVOICE_DATE));

    InvoiceInboxPaymentTerms.initialize(document, inboxRow());

    assertEquals(latest, document.getJSONObject("header").getJSONObject("paymentTerms")
        .getString(ID));
  }

  @Test
  public void withoutADefaultTermTheHeaderDefaultsGiveATermOfTheClientInTheOrganizationTree()
      throws Exception {
    onlyDefaultTerm(null);

    String id = InvoiceInboxHeaderTermDefault.termId(inboxRow());

    assertNotNull("the header shows a first option for a client with terms", id);
    assertEquals(1L, scalar("SELECT count(*) FROM c_paymentterm pt WHERE pt.c_paymentterm_id = '"
        + id + "' AND pt.ad_client_id = '" + CLIENT_ID + "' AND ad_isorgincluded('" + ORG_ID
        + "', pt.ad_org_id, pt.ad_client_id) <> -1"));
  }

  @Test
  public void aHeaderDefaultOfAnotherClientOrOutsideTheTreeLeavesTheFieldEmptyAndAUsableOneIsTaken()
      throws Exception {
    onlyDefaultTerm(null);
    JSONObject vendor = vendorWithTerm(null);
    int days = unusedPaymentDays();
    String ofAnotherClient = insertTermIn("0", "0", marker + " system", days, true, false, 0);
    String ofASibling = insertTermIn(CLIENT_ID, siblingOrganization(), marker + " sib", days + 1,
        true, false, 0);
    String usable = insertTermIn(CLIENT_ID, ORG_ID, marker + " usable", days + 2, true, false, 0);
    IncomingDocument row = inboxRow();

    for (String headerDefault : new String[] { ofAnotherClient, ofASibling, usable }) {
      JSONObject document = new JSONObject().put("header", termsHeader(vendor.getString(ID),
          INVOICE_DATE));
      try (MockedStatic<InvoiceInboxHeaderTermDefault> defaults =
          Mockito.mockStatic(InvoiceInboxHeaderTermDefault.class)) {
        defaults.when(() -> InvoiceInboxHeaderTermDefault.termId(any())).thenReturn(headerDefault);

        InvoiceInboxPaymentTerms.initialize(document, row);
      }

      JSONObject header = document.getJSONObject("header");
      if (headerDefault.equals(usable)) {
        assertEquals(usable, header.getJSONObject("paymentTerms").getString(ID));
      } else {
        assertTrue(headerDefault, header.isNull("paymentTerms"));
        assertTrue(headerDefault, header.isNull("proposedPaymentTerms"));
        assertTrue(headerDefault, header.isNull("dueDate"));
      }
    }
  }

  // ---- D7: a vendor with fixed purchase pay days

  @Test
  public void aVendorWithFixedPayDaysRefusesADueDateItsTermCannotProduceAndAcceptsOneItCan()
      throws Exception {
    JSONObject vendor = persistedVendor(null);
    update("UPDATE c_bpartner SET po_fixmonthday = 15 WHERE c_bpartner_id = :id", ID,
        vendor.getString(ID));
    JSONArray lines = new JSONArray()
        .put(newLine("Fixed days " + marker, "1", "10.00", null, IVA_21, "21", "D"));
    String id = row("PENDING_REVIEW", document(vendor, lines, "FIX-1"), false);
    String dataBefore = text("SELECT current_data FROM etgo_incoming_document WHERE"
        + " etgo_incoming_document_id = :id", id);

    // 2026-11-02 + 8 days is the 10th: the vendor pays on the 15th, which is a Sunday, so Monday 16
    NeoResponse refused = changeDueDate(id, "2026-11-10");

    assertEquals(refused.getBody().toString(), 422, refused.getHttpStatus());
    assertEquals("due_date_unreachable",
        refused.getBody().getJSONObject("error").getString("code"));
    assertEquals("dueDate", refused.getBody().getJSONObject("error").getString("field"));
    assertTrue(refused.getBody().toString(), refused.getBody().toString().contains("2026-11-10")
        && refused.getBody().toString().contains("2026-11-16"));
    assertEquals(dataBefore, text("SELECT current_data FROM etgo_incoming_document WHERE"
        + " etgo_incoming_document_id = :id", id));

    // 2026-11-02 + 43 days is 2026-12-15, a Tuesday: exactly the vendor's pay day
    NeoResponse accepted = changeDueDate(id, "2026-12-15");

    assertEquals(accepted.getBody().toString(), 200, accepted.getHttpStatus());
    JSONObject stored = new JSONObject(text("SELECT current_data FROM etgo_incoming_document"
        + " WHERE etgo_incoming_document_id = :id", id));
    assertEquals("2026-12-15", stored.getJSONObject("header").getString("dueDate"));
  }

  // ---- D17: a due date typed on a weekend

  @Test
  public void aTypedSaturdayOrSundayDueDateShowsTheNativeMondayAndFlagsTheShift() throws Exception {
    int days = unusedPaymentDays();
    LocalDate saturday = LocalDate.of(2026, 11, 7);
    LocalDate sunday = LocalDate.of(2026, 11, 8);
    LocalDate monday = LocalDate.of(2026, 11, 9);
    for (LocalDate typed : new LocalDate[] { saturday, sunday }) {
      JSONArray lines = new JSONArray()
          .put(newLine("Weekend " + marker + typed, "1", "10.00", null, IVA_21, "21", "D"));
      JSONObject document = document(newVendor(), lines, "WK-" + typed);
      document.getJSONObject("header").put("invoiceDate", typed.minusDays(days).toString());
      String id = row("PENDING_REVIEW", document, false);

      NeoResponse response = changeDueDate(id, typed.toString());

      assertEquals(response.getBody().toString(), 200, response.getHttpStatus());
      JSONObject header = new JSONObject(text("SELECT current_data FROM etgo_incoming_document"
          + " WHERE etgo_incoming_document_id = :id", id)).getJSONObject("header");
      assertEquals(typed.toString(), header.getString("requestedDueDate"));
      assertEquals(monday.toString(), header.getString("dueDate"));
      assertTrue(typed.toString(), header.getBoolean("dueDateShifted"));
      assertEquals(days, header.getJSONObject("proposedPaymentTerms").getInt("days"));
    }
  }

  @Test
  public void aTypedBusinessDayDueDateIsNotFlaggedAsShifted() throws Exception {
    int days = unusedPaymentDays();
    LocalDate friday = LocalDate.of(2026, 11, 6);
    JSONArray lines = new JSONArray()
        .put(newLine("Friday " + marker, "1", "10.00", null, IVA_21, "21", "D"));
    JSONObject document = document(newVendor(), lines, "WK-FRI");
    document.getJSONObject("header").put("invoiceDate", friday.minusDays(days).toString());
    String id = row("PENDING_REVIEW", document, false);

    assertEquals(200, changeDueDate(id, friday.toString()).getHttpStatus());

    JSONObject header = new JSONObject(text("SELECT current_data FROM etgo_incoming_document"
        + " WHERE etgo_incoming_document_id = :id", id)).getJSONObject("header");
    assertEquals(friday.toString(), header.getString("dueDate"));
    assertFalse(header.getBoolean("dueDateShifted"));
  }

  // ---------------------------------------------------------------- helpers

  /** Confirms a document built from the lines and returns the grand total the engine gave it. */
  private BigDecimal confirmedTotal(JSONArray lines, JSONObject vendor, String currencyId)
      throws Exception {
    JSONObject document = document(vendor, lines, "PAR-" + (++counter));
    document.getJSONObject("header").put("currencyId", currencyId);
    String id = row("PENDING_REVIEW", document, false);

    NeoResponse response = InvoiceInboxConfirm.confirm(id, null);

    assertEquals(response.getBody().toString(), 200, response.getHttpStatus());
    String invoiceId = response.getBody().getJSONObject("invoice").getString(ID);
    return new BigDecimal(text("SELECT grandtotal FROM c_invoice WHERE c_invoice_id = :id",
        invoiceId));
  }

  private JSONObject linkedVendor(String bpartnerId) throws Exception {
    return new JSONObject().put("state", "linked").put("id", bpartnerId)
        .put("candidates", new JSONArray()).put("matchedBy", "taxId")
        .put("addressState", "PRESENT").put("locationId", text(
            "SELECT c_bpartner_location_id FROM c_bpartner_location WHERE c_bpartner_id = :id"
                + " ORDER BY created LIMIT 1", bpartnerId))
        .put("extracted", new JSONObject().put("name", "linked").put("taxId", ""));
  }

  /**
   * A vendor of the tenant that is already in the database, as a linked vendor of a document. It is
   * created by confirming a throwaway document with a new vendor (the production path, so the address
   * is real), then given the purchase price list, or none. No sampledata vendor is assumed.
   */
  private JSONObject persistedVendor(String purchaseListId) throws Exception {
    JSONArray seed = new JSONArray()
        .put(newLine("FX-V " + marker + counter, "1", "1.00", null, IVA_21, "21", "D"));
    String seedId = row("PENDING_REVIEW", document(newVendor(), seed, "FX-" + (++counter)), false);
    NeoResponse created = InvoiceInboxConfirm.confirm(seedId, null);
    assertEquals(created.getBody().toString(), 200, created.getHttpStatus());
    String vendorId = text("SELECT c_bpartner_id FROM c_invoice WHERE c_invoice_id = :id",
        created.getBody().getJSONObject("invoice").getString(ID));
    OBContext.setAdminMode(false);
    try {
      BusinessPartner partner = OBDal.getInstance().get(BusinessPartner.class, vendorId);
      partner.setPurchasePricelist(purchaseListId == null ? null
          : OBDal.getInstance().get(PriceList.class, purchaseListId));
      OBDal.getInstance().save(partner);
      OBDal.getInstance().flush();
    } finally {
      OBContext.restorePreviousMode();
    }
    return linkedVendor(vendorId);
  }

  /** A purchase price list of the tenant, in the given currency, inserted in the test transaction. */
  private String purchaseList(String label, String currencyId, boolean includesTax) {
    OBContext.setAdminMode(false);
    try {
      String id = (String) OBDal.getInstance().getSession()
          .createNativeQuery("SELECT get_uuid()").uniqueResult();
      OBDal.getInstance().getSession().createNativeQuery(
          "INSERT INTO m_pricelist (m_pricelist_id, ad_client_id, ad_org_id, isactive, createdby,"
              + " updatedby, name, istaxincluded, issopricelist, isdefault, c_currency_id)"
              + " VALUES (:id, :client, :org, 'Y', :user, :user, :name, :tax, 'N', 'N', :currency)")
          .setParameter(ID, id).setParameter("client", CLIENT_ID).setParameter("org", ORG_ID)
          .setParameter("user", USER_ID).setParameter("name", marker + " " + label)
          .setParameter("tax", includesTax ? "Y" : "N").setParameter("currency", currencyId)
          .executeUpdate();
      return id;
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /** A conversion rate valid for the whole of 2026, inserted in the test transaction. */
  private void rate(String from, String to, String multiply) {
    OBContext.setAdminMode(false);
    try {
      OBDal.getInstance().getSession().createNativeQuery(
          "INSERT INTO c_conversion_rate (c_conversion_rate_id, ad_client_id, ad_org_id, isactive,"
              + " createdby, updatedby, c_currency_id, c_currency_id_to, validfrom, validto,"
              + " conversionratetype, multiplyrate, dividerate) VALUES (get_uuid(), :client, '0',"
              + " 'Y', :user, :user, :from, :to, CAST('2026-01-01' AS date),"
              + " CAST('2026-12-31' AS date), 'S', CAST(:mul AS numeric),"
              + " 1 / CAST(:mul AS numeric))")
          .setParameter("client", CLIENT_ID).setParameter("user", USER_ID)
          .setParameter("from", from).setParameter("to", to).setParameter("mul", multiply)
          .executeUpdate();
    } finally {
      OBContext.restorePreviousMode();
    }
  }


  // ---------------------------------------------------------------- foreign vendors and the tax id key

  /**
   * Foreign tax ids unique to this run (derived from the marker): a fixed one would be linked, not created, as soon as
   * any vendor of the database holds it (a live verification, an earlier run that left rows).
   */
  private final String cuit = "30-" + String.format("%08d", Math.abs(marker.hashCode()) % 100000000)
      + "-3";
  private final String frVat = "FR" + String.format("%011d",
      Math.abs((marker + "fr").hashCode()) % 100000000L);

  /** A vendor to create whose country and tax id are given; the key only when {@code taxIdKey} is not null. */
  private JSONObject foreignVendor(String country, String taxId, String taxIdKey) throws Exception {
    JSONObject vendor = newVendor();
    JSONObject extracted = vendor.getJSONObject("extracted").put("taxId", taxId)
        .put("country", country).put("name", marker + " " + country + " Proveedor");
    if (taxIdKey != null) {
      extracted.put("taxIdKey", taxIdKey);
    }
    return vendor;
  }

  /** Confirms a document of that vendor and answers the key stored on the created business partner. */
  private String confirmedKeyOf(JSONObject vendor, String number) throws Exception {
    JSONArray lines = new JSONArray()
        .put(newLine("Foreign item " + marker + number, "1", "10.00", null, IVA_21, "21", "D"));
    String id = row("PENDING_REVIEW", document(vendor, lines, number), false);

    NeoResponse response = InvoiceInboxConfirm.confirm(id, null);

    assertEquals(response.getBody().toString(), 200, response.getHttpStatus());
    assertTrue(response.getBody().getBoolean("createdVendor"));
    String vendorId = text("SELECT c_bpartner_id FROM c_invoice WHERE c_invoice_id = :id",
        response.getBody().getJSONObject("invoice").getString(ID));
    assertEquals(vendor.getJSONObject("extracted").getString("taxId"),
        text("SELECT taxid FROM c_bpartner WHERE c_bpartner_id = :id", vendorId));
    return text("SELECT em_obtik_tax_id_key FROM c_bpartner WHERE c_bpartner_id = :id", vendorId);
  }

  private void assertRefusedForItsTaxId(JSONObject vendor, String number) throws Exception {
    JSONArray lines = new JSONArray()
        .put(newLine("Refused item " + marker + number, "1", "10.00", null, IVA_21, "21", "D"));
    String id = row("PENDING_REVIEW", document(vendor, lines, number), false);
    long vendorsBefore = count("c_bpartner");
    long invoicesBefore = count("c_invoice");

    NeoResponse refused = InvoiceInboxConfirm.confirm(id, null);

    assertEquals(refused.getBody().toString(), 422, refused.getHttpStatus());
    assertEquals("confirm_failed", refused.getBody().getJSONObject(ERROR).getString(CODE));
    assertEquals(vendorsBefore, count("c_bpartner"));
    assertEquals(invoicesBefore, count("c_invoice"));
  }

  @Test
  public void anArgentineVendorWithTheForeignKeyIsCreatedWithItsCuitAndStoresTheKey() throws Exception {
    assertEquals("4", confirmedKeyOf(foreignVendor("Argentina", cuit, "4"), "FOR-AR"));
  }

  @Test
  public void aFrenchVendorWithTheCommunityKeyIsCreatedWithItsVatIdAndStoresTheKey() throws Exception {
    assertEquals("2", confirmedKeyOf(foreignVendor("France", frVat, "2"), "FOR-FR"));
  }

  @Test
  public void theSameForeignIdsWithTheSpanishKeyAreStillRefusedAsASpanishNif() throws Exception {
    assertRefusedForItsTaxId(foreignVendor("Argentina", cuit, "1"), "FOR-AR-1");
    assertRefusedForItsTaxId(foreignVendor("France", frVat, "1"), "FOR-FR-1");
  }

  @Test
  public void aDocumentStoredWithoutTheKeyGetsTheSuggestionOfItsCountryAtConfirm() throws Exception {
    assertEquals("4", confirmedKeyOf(foreignVendor("Argentina", cuit, null), "LEG-AR"));
    assertEquals("2", confirmedKeyOf(foreignVendor("France", frVat, null), "LEG-FR"));
  }

  @Test
  public void aSpanishVendorIsStillCreatedWithTheNifKey() throws Exception {
    assertEquals("1", confirmedKeyOf(newVendor(), "ES-LEG"));
  }

  /** A vendor that is new, with an address printed in Spain. */
  private JSONObject newVendor() throws Exception {
    return new JSONObject().put("state", "new").put("candidates", new JSONArray())
        .put("locationId", JSONObject.NULL).put("addressState", "UNKNOWN")
        .put("extracted", new JSONObject().put("name", marker + " Proveedor, S.L.")
            .put("taxId", cif(Math.abs(marker.hashCode()) % 10000000))
            .put("address", "Calle Mayor 1").put("postalCode", "50004").put("city", "Zaragoza")
            .put("country", "").put("email", "").put("phone", ""));
  }

  /** A Spanish company tax id of type B with a valid control digit, from a seven-digit number. */
  private static String cif(int sevenDigits) {
    String digits = String.format("%07d", sevenDigits);
    int sum = 0;
    for (int i = 0; i < 7; i++) {
      int digit = digits.charAt(i) - '0';
      if (i % 2 == 0) {
        digit *= 2;
        sum += digit / 10 + digit % 10;
      } else {
        sum += digit;
      }
    }
    return "B" + digits + (10 - sum % 10) % 10;
  }

  private JSONObject newLine(String name, String qty, String price, String discount, String taxId,
      String rate, String mode) throws Exception {
    JSONObject line = new JSONObject().put("index", counter++)
        .put("description", name).put("quantity", new BigDecimal(qty))
        .put("unitPrice", new BigDecimal(price)).put("taxRate", new BigDecimal(rate))
        .put("taxLabel", "")
        .put("tax", new JSONObject().put(ID, taxId).put("rate", new BigDecimal(rate))
            .put("state", "resolved").put("matchedBy", "manual").put("docTaxAmount", mode))
        .put("product", new JSONObject().put("id", JSONObject.NULL).put("state", "new")
            .put("candidates", new JSONArray())
            .put("new", new JSONObject().put("name", name).put("uomId", UOM_METER)
                .put("categoryId", CATEGORY)));
    if (discount != null) {
      line.put("discount", new BigDecimal(discount));
    }
    return line;
  }

  private JSONObject document(JSONObject vendor, JSONArray lines, String number)
      throws Exception {
    BigDecimal total = InvoiceInboxTotals.totals(lines, 2).total();
    JSONObject document = new JSONObject().put("version", 1).put("lines", lines)
        .put("notices", new JSONArray()).put("header", new JSONObject().put("vendor", vendor)
            .put("receiver", new JSONObject().put("check", "match"))
            .put("duplicate", new JSONObject().put("state", "none")
                .put("inbox", new JSONArray()).put("invoices", new JSONArray()))
            .put("currencyId", EUR).put("documentNo", number).put("invoiceDate", "2026-11-02")
            .put("totalAmount", total).put("totalSource", "printed"))
        .put("validation", new JSONObject().put("valid", true).put("missing", new JSONArray()));
    putPaymentProposal(document.getJSONObject("header"), 1);
    return document;
  }

  private static void putPaymentProposal(JSONObject header, int days) throws Exception {
    header.put("paymentTerms", JSONObject.NULL)
        .put("proposedPaymentTerms", new JSONObject().put("name", days + " Días").put("days", days))
        .put("dueDate", nativeDue(header.getString("invoiceDate"), days));
  }

  /** The due date native Etendo gives a new simple days term (next business day on). */
  private static String nativeDue(String invoiceDate, int days) {
    return plain("SELECT to_char(c_paymentduedate(NULL, 'N', NULL, NULL, NULL, " + days
        + ", 0, '%', 'Y', CAST('" + invoiceDate + "' AS timestamp)), 'YYYY-MM-DD')");
  }

  /** A term inserted in the test transaction (rolled back with it). */
  private static String insertTerm(String name, int days, boolean active, boolean fixedDay) {
    String id = plain("SELECT get_uuid()");
    OBDal.getInstance().getSession().createNativeQuery(
        "INSERT INTO c_paymentterm (c_paymentterm_id, ad_client_id, ad_org_id, isactive, createdby,"
            + " updatedby, name, isduefixed, fixmonthday, netdays, fixmonthoffset, value, isvalid,"
            + " isnextbusinessday) VALUES ('" + id + "', '" + CLIENT_ID + "', '" + ORG_ID + "', '"
            + (active ? "Y" : "N") + "', '" + USER_ID + "', '" + USER_ID + "', '" + name + "', '"
            + (fixedDay ? "Y" : "N") + "', " + (fixedDay ? "5" : "NULL") + ", " + days + ", 0, '"
            + name + "', 'Y', 'Y')").executeUpdate();
    return id;
  }

  private static int unusedPaymentDays() {
    return (int) scalar("SELECT min(day) FROM generate_series(151, 365) AS candidates(day) "
        + "WHERE NOT EXISTS (SELECT 1 FROM c_paymentterm WHERE netdays = day)");
  }

  /** A System tax of purchases, in the given document-amount mode, inserted in the test transaction. */
  private String tax(String label, String mode, String rate) {
    OBContext.setAdminMode(false);
    try {
      String id = (String) OBDal.getInstance().getSession()
          .createNativeQuery("SELECT get_uuid()").uniqueResult();
      NativeQuery<?> insert = OBDal.getInstance().getSession().createNativeQuery(
          "INSERT INTO c_tax (c_tax_id, ad_client_id, ad_org_id, isactive, createdby, updatedby, "
              + "name, validfrom, rate, c_taxcategory_id, sopotype, doctaxamount) "
              + "VALUES (:id, '0', '0', 'Y', :user, :user, :name, CAST('2026-01-01' AS date), "
              + "CAST(:rate AS numeric), :category, 'P', :mode)");
      insert.setParameter(ID, id);
      insert.setParameter("user", USER_ID);
      insert.setParameter("name", marker + " " + label);
      insert.setParameter("rate", rate);
      insert.setParameter("category", TAX_CATEGORY_IVA_21);
      insert.setParameter("mode", mode);
      insert.executeUpdate();
      return id;
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  private String row(String status, JSONObject document, boolean adjusted) throws Exception {
    OBContext.setAdminMode(false);
    try {
      IncomingDocument row = OBProvider.getInstance().get(IncomingDocument.class);
      row.setClient(OBDal.getInstance().get(Client.class, CLIENT_ID));
      row.setOrganization(OBDal.getInstance().get(Organization.class, ORG_ID));
      row.setActive(true);
      row.setFileName(marker + "-" + (++counter) + ".pdf");
      row.setSource("UPLOAD");
      row.setTargetType("PURCHASE_INVOICE");
      row.setStatus(status);
      row.setAdjusted(adjusted);
      row.setReviewed(false);
      row.setProcessingAttempts(0L);
      row.setCurrentData(document.toString());
      row.setExtractedData(document.toString());
      OBDal.getInstance().save(row);
      OBDal.getInstance().flush();
      return row.getId();
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  private static String text(String sql, String id) {
    NativeQuery<?> query = OBDal.getInstance().getSession().createNativeQuery(sql);
    query.setParameter(ID, id);
    Object value = query.uniqueResult();
    return value == null ? null : String.valueOf(value);
  }

  private static String plain(String sql) {
    return String.valueOf(OBDal.getInstance().getSession().createNativeQuery(sql).uniqueResult());
  }

  private static long scalar(String sql) {
    return ((Number) OBDal.getInstance().getSession().createNativeQuery(sql).uniqueResult())
        .longValue();
  }

  private static long count(String table) {
    return scalar("SELECT count(*) FROM " + table);
  }

  private static String sequence(String name) {
    return String.valueOf(OBDal.getInstance().getSession().createNativeQuery(
        "SELECT currentnext FROM ad_sequence WHERE name = '" + name + "' AND ad_client_id = '"
            + CLIENT_ID + "'").uniqueResult());
  }

  /** The rows and sequences a confirmation could leave behind, as one comparable string. */
  private static String snapshot() {
    return String.valueOf(OBDal.getInstance().getSession().createNativeQuery(
        "SELECT (SELECT count(*) FROM c_invoice) || '/' || (SELECT count(*) FROM c_bpartner)"
            + " || '/' || (SELECT count(*) FROM c_bpartner_location)"
            + " || '/' || (SELECT count(*) FROM m_product) || '/' || (SELECT count(*) FROM c_file)"
            + " || '/' || (SELECT count(*) FROM c_paymentterm)"
            + " || '/' || (SELECT string_agg(name || '=' || currentnext, ',' ORDER BY name)"
            + " FROM ad_sequence WHERE name IN ('DocumentNo_M_Product', 'BusinessPartner-EM_Etgo_Identifier', 'AP Invoice')"
            + " AND ad_client_id = '" + CLIENT_ID + "')"
            + " || '/' || (SELECT string_agg(status || '=' || n, ',' ORDER BY status) FROM"
            + " (SELECT status, count(*) n FROM etgo_incoming_document GROUP BY status) s)")
        .uniqueResult());
  }

  /** Removes a row the spec committed, by its exact id, in its own transaction. */
  private static void deleteCommitted(String id) {
    OBDal.getInstance().rollbackAndClose();
    OBContext.setAdminMode(false);
    try {
      OBDal.getInstance().getSession().createNativeQuery(
          "DELETE FROM etgo_incoming_document WHERE etgo_incoming_document_id = :id")
          .setParameter(ID, id).executeUpdate();
      OBDal.getInstance().commitAndClose();
    } finally {
      OBContext.restorePreviousMode();
    }
  }
}
