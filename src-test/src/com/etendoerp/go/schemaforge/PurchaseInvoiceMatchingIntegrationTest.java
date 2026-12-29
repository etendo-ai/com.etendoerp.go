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

package com.etendoerp.go.schemaforge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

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
import org.openbravo.dal.core.DalUtil;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.access.Role;
import org.openbravo.model.common.currency.Currency;
import org.openbravo.model.common.enterprise.DocumentType;
import org.openbravo.model.common.invoice.Invoice;
import org.openbravo.model.common.invoice.InvoiceLine;
import org.openbravo.model.common.order.Order;
import org.openbravo.model.common.order.OrderLine;
import org.openbravo.model.materialmgmt.transaction.ShipmentInOut;
import org.openbravo.model.materialmgmt.transaction.ShipmentInOutLine;
import org.openbravo.test.base.TestConstants;

import com.etendoerp.go.schemaforge.util.NeoExtensionIndex;

/**
 * Real-database proof of the purchase-invoice auto-matching ({@link PurchaseInvoiceMatchingService}
 * through its hook): what it writes on {@code C_InvoiceLine}, that the standard completion
 * ({@code C_INVOICE_POST}) turns those two columns into {@code M_MATCHINV} / {@code M_MATCHPO} and
 * moves {@code QtyInvoiced}, that a split copy made through the DAL ({@code DalUtil.copy}) passes
 * the {@code C_INVOICELINE_TRG} checks and keeps the amounts, that the receipt candidate filters
 * hold in the real SQL, that the lock really serialises two sessions, and that a refusal after the
 * write leaves nothing behind.
 *
 * <p>Fixture: copies of a real single-line purchase order and receipt of the F&amp;B demo client,
 * resized, completed with SQL inside the test transaction (the order and receipts) and a draft
 * invoice whose lines are copies of an existing purchase invoice line. Nothing is committed: the
 * completion is run as the stored procedure on the test's own connection, not through
 * {@code ProcessInvoiceUtil}, which commits by design; the one exception, the refusal test, runs
 * it through {@link InvoiceCompletionService} on purpose and the refusal rolls the fixtures back.
 * Everything is undone by the rollback in {@code tearDown}. The two exceptions that commit on
 * purpose are the concurrency tests (two real sessions must see the fixtures) and the committed
 * refusal tests: every committed row carries the marker and {@code tearDown} deletes it and
 * asserts nothing is left. The invoice and the documents are dated
 * in an open period of the client (the Dec-26 period is open for the F&amp;B group, but the fixtures
 * take whatever the template invoice uses, never a hardcoded date).
 *
 * <p>Runs in its own JVM: it is an {@code *IntegrationTest}, run by {@code goIsolatedDalTest}
 * (see {@code docs/test-jvm-isolation.md}).
 *
 * @covers com.etendoerp.go.schemaforge.PurchaseInvoiceMatchingService
 * @covers com.etendoerp.go.schemaforge.InvoiceCompletionMatchingHook
 * @covers com.etendoerp.go.schemaforge.PurchaseInvoiceMatchingReport
 * @covers com.etendoerp.go.schemaforge.InvoiceCompletionService
 */
public class PurchaseInvoiceMatchingIntegrationTest extends WeldBaseTest {

  private static final BigDecimal PRICE = new BigDecimal("5");
  /** The local arm of the per-account flag: a system property read by the real flag chain. */
  private static final String FLAG_PROPERTY = "etendo.go.flags.purchase-invoice-auto-matching";

  private String clientId;
  private String templateLineId;
  private String templateReceiptLineId;
  /** A stocked item of its own (a copy of the template's): no demo document uses it. */
  private String productId;
  private final String marker = "IT6520-" + System.currentTimeMillis();
  private int sequence;
  private String orgOverride;
  /** Invoices a test COMMITTED on purpose: deleted again in {@link #tearDown}. */
  private final List<String> committedInvoiceIds = new ArrayList<>();
  /** The vendor/customer whose currency a test may null (inside a transaction it rolls back). */
  private String partnerToRestore;
  private String partnerCurrencyToRestore;
  /** Set when a test COMMITTED marked documents (two sessions need to see them). */
  private boolean markerFixturesCommitted;
  private String vendorId;
  /** The vendor row (JSON) before a committed completion: completing an invoice updates it. */
  private String vendorRow;

  @Before
  public void setUpCallerAdmin() {
    // The feature is behind a flag that reads off by default: the scenarios below run with it on.
    System.setProperty(FLAG_PROPERTY, "true");
    NeoExtensionIndex.invalidate();
    OBContext.clearAdminModeStack();
    OBContext.setOBContext(TestConstants.Users.ADMIN, TestConstants.Roles.FB_GRP_ADMIN,
        TestConstants.Clients.FB_GRP, TestConstants.Orgs.ESP);
    RequestContext.get().setVariableSecureApp(new VariablesSecureApp(TestConstants.Users.ADMIN,
        TestConstants.Clients.FB_GRP, TestConstants.Orgs.ESP, TestConstants.Roles.FB_GRP_ADMIN,
        "en_US"));
    clientId = OBContext.getOBContext().getCurrentClient().getId();
    OrderLine templateLine = (OrderLine) OBDal.getInstance().getSession().createQuery(
        "select ol from OrderLine ol where ol.salesOrder.client.id = :client "
            + "and ol.salesOrder.salesTransaction = false and ol.salesOrder.documentStatus = 'CO' "
            + "and ol.salesOrder.documentNo not like 'IT6520-%' "
            + "and size(ol.salesOrder.orderLineList) = 1 "
            + "and size(ol.materialMgmtShipmentInOutLineList) = 1 "
            + "and ol.product.productType = 'I' order by ol.creationDate desc")
        .setParameter("client", clientId).setMaxResults(1).uniqueResult();
    assertNotNull("fixture: the demo client needs a completed single-line purchase order of a "
        + "stocked item with one receipt line (any quantity: the copies are resized)", templateLine);
    // A product of its own: no receipt or order of the demo data is a candidate for it.
    org.openbravo.model.common.plm.Product product =
        (org.openbravo.model.common.plm.Product) DalUtil.copy(templateLine.getProduct(), false);
    product.setSearchKey(marker);
    product.setName(marker);
    product.setProductType("I");
    OBDal.getInstance().save(product);
    OBDal.getInstance().flush();
    productId = product.getId();
    templateLineId = templateLine.getId();
    templateReceiptLineId = templateLine.getMaterialMgmtShipmentInOutLineList().get(0).getId();
    OBDal.getInstance().getSession().clear();
  }

  @After
  public void tearDown() throws Exception {
    System.clearProperty(FLAG_PROPERTY);
    OBDal.getInstance().rollbackAndClose();
    removeCommittedFixtures();
    OBContext.clearAdminModeStack();
  }

  /**
   * Deletes what a test committed (the only fixtures that survive a rollback) and puts back the
   * partner currency it may have nulled, then checks nothing of the marker is left.
   */
  private void removeCommittedFixtures() throws Exception {
    if (markerFixturesCommitted) {
      reopenContext();
      removeMarkerFixtures();
    }
    if (committedInvoiceIds.isEmpty() && partnerToRestore == null) {
      return;
    }
    reopenContext();
    for (String invoiceId : committedInvoiceIds) {
      execute("DELETE FROM c_invoicelinetax WHERE c_invoiceline_id IN "
          + "(SELECT c_invoiceline_id FROM c_invoiceline WHERE c_invoice_id = ?)", invoiceId);
      execute("DELETE FROM c_invoicetax WHERE c_invoice_id = ?", invoiceId);
      execute("DELETE FROM c_invoiceline WHERE c_invoice_id = ?", invoiceId);
      execute("DELETE FROM c_invoice WHERE c_invoice_id = ?", invoiceId);
    }
    if (partnerToRestore != null && partnerCurrencyToRestore != null) {
      execute("UPDATE c_bpartner SET bp_currency_id = ? WHERE c_bpartner_id = ? "
          + "AND bp_currency_id IS NULL", partnerCurrencyToRestore, partnerToRestore);
    }
    OBDal.getInstance().commitAndClose();
    reopenContext();
    assertEquals("the committed fixtures are gone", 0,
        count("SELECT COUNT(*) FROM c_invoice WHERE documentno LIKE ?", marker + "%"));
    OBDal.getInstance().rollbackAndClose();
  }

  private void reopenContext() {
    OBContext.clearAdminModeStack();
    OBContext.setOBContext(TestConstants.Users.ADMIN, TestConstants.Roles.FB_GRP_ADMIN,
        TestConstants.Clients.FB_GRP, TestConstants.Orgs.ESP);
    RequestContext.get().setVariableSecureApp(new VariablesSecureApp(TestConstants.Users.ADMIN,
        TestConstants.Clients.FB_GRP, TestConstants.Orgs.ESP, TestConstants.Roles.FB_GRP_ADMIN,
        "en_US"));
  }

  // ── the evidence scenarios ─────────────────────────────────────────────────────────────────

  /** One invoice line of 100 against one receipt line of 100 (of an order of 100). */
  @Test
  public void aSingleReceiptLineIsLinkedAndTheCompletionMatchesIt() throws Exception {
    Doc doc = newVendorDocs("100");
    String receiptLineId = doc.addReceipt(new BigDecimal("100"), -2);
    String invoiceId = newDraftInvoice(doc, new BigDecimal("100"));

    PurchaseInvoiceMatchingService.Outcome outcome = match(invoiceId);

    assertEquals(1, outcome.linkedLines);
    assertEquals(0, outcome.addedLines);
    List<String[]> lines = lines(invoiceId);
    assertEquals(1, lines.size());
    assertEquals("the receipt line", receiptLineId, lines.get(0)[1]);
    assertEquals("and the receipt's own order line", doc.orderLineId, lines.get(0)[2]);

    postInvoice(invoiceId);
    assertEquals(1, count("SELECT COUNT(*) FROM m_matchinv WHERE c_invoiceline_id = ?",
        lines.get(0)[0]));
    assertEquals("matchinv qty", 0, decimal("SELECT SUM(qty) FROM m_matchinv "
        + "WHERE c_invoiceline_id = ?", lines.get(0)[0]).compareTo(new BigDecimal("100")));
    assertEquals("matchpo qty", 0, decimal("SELECT SUM(qty) FROM m_matchpo "
        + "WHERE c_invoiceline_id = ?", lines.get(0)[0]).compareTo(new BigDecimal("100")));
    assertEquals("receipt qtyinvoiced", 0, decimal("SELECT qtyinvoiced FROM m_inoutline "
        + "WHERE m_inoutline_id = ?", receiptLineId).compareTo(new BigDecimal("100")));
    assertEquals("order qtyinvoiced", 0, decimal("SELECT qtyinvoiced FROM c_orderline "
        + "WHERE c_orderline_id = ?", doc.orderLineId).compareTo(new BigDecimal("100")));
  }

  /** 100 against receipt lines of 60 and 40: two pieces, the DAL copy passes the line trigger. */
  @Test
  public void aSixtyFortySplitIsWrittenThroughTheDalAndCompletesWithBothMatches() throws Exception {
    Doc doc = newVendorDocs("100");
    String older = doc.addReceipt(new BigDecimal("60"), -2);
    String newer = doc.addReceipt(new BigDecimal("40"), -1);
    String invoiceId = newDraftInvoice(doc, new BigDecimal("100"));
    BigDecimal netBefore = decimal("SELECT SUM(linenetamt) FROM c_invoiceline WHERE c_invoice_id = ?",
        invoiceId);

    PurchaseInvoiceMatchingService.Outcome outcome = match(invoiceId);

    assertEquals(1, outcome.linkedLines);
    assertEquals(1, outcome.addedLines);
    List<String[]> lines = lines(invoiceId);
    assertEquals(2, lines.size());
    assertEquals("the original keeps the oldest receipt line", older, lines.get(0)[1]);
    assertEquals(0, new BigDecimal("60").compareTo(new BigDecimal(lines.get(0)[3])));
    assertEquals("the copy goes right after it", "11", lines.get(1)[4]);
    assertEquals(newer, lines.get(1)[1]);
    assertEquals(0, new BigDecimal("40").compareTo(new BigDecimal(lines.get(1)[3])));
    assertEquals("the invoice net total is preserved", 0, netBefore.compareTo(
        decimal("SELECT SUM(linenetamt) FROM c_invoiceline WHERE c_invoice_id = ?", invoiceId)));

    postInvoice(invoiceId);
    assertEquals(0, new BigDecimal("60").compareTo(decimal(
        "SELECT SUM(qty) FROM m_matchinv WHERE m_inoutline_id = ?", older)));
    assertEquals(0, new BigDecimal("40").compareTo(decimal(
        "SELECT SUM(qty) FROM m_matchinv WHERE m_inoutline_id = ?", newer)));
    assertEquals("the order line is matched for the whole 100", 0,
        new BigDecimal("100").compareTo(decimal("SELECT qtyinvoiced FROM c_orderline "
            + "WHERE c_orderline_id = ?", doc.orderLineId)));
  }

  /** The line asks for more than the receipts hold: what exists is linked, the rest stays loose. */
  @Test
  public void aQuantityAboveTheReceiptsLeavesAnUnlinkedRemainderPiece() throws Exception {
    Doc doc = newVendorDocs("100");
    doc.addReceipt(new BigDecimal("30"), -2);
    doc.addReceipt(new BigDecimal("30"), -1);
    String invoiceId = newDraftInvoice(doc, new BigDecimal("100"));
    BigDecimal netBefore = decimal("SELECT SUM(linenetamt) FROM c_invoiceline WHERE c_invoice_id = ?",
        invoiceId);

    PurchaseInvoiceMatchingService.Outcome outcome = match(invoiceId);

    assertEquals(2, outcome.addedLines);
    List<String[]> lines = lines(invoiceId);
    assertEquals(3, lines.size());
    assertNull("the remainder has no receipt", lines.get(2)[1]);
    assertNull("and no order line: orders are not used for the remainder", lines.get(2)[2]);
    assertEquals(0, new BigDecimal("40").compareTo(new BigDecimal(lines.get(2)[3])));
    assertEquals(0, netBefore.compareTo(decimal(
        "SELECT SUM(linenetamt) FROM c_invoiceline WHERE c_invoice_id = ?", invoiceId)));
  }

  /** An order with no receipt: the line is linked to the order line only. */
  @Test
  public void anOrderOnlyInvoiceLinksTheOrderLineAndCompletesWithMatchPoOnly() throws Exception {
    Doc doc = newVendorDocs("50");
    String invoiceId = newDraftInvoice(doc, new BigDecimal("50"));

    PurchaseInvoiceMatchingService.Outcome outcome = match(invoiceId);

    assertEquals(1, outcome.linkedLines);
    List<String[]> lines = lines(invoiceId);
    assertNull("no receipt", lines.get(0)[1]);
    assertEquals(doc.orderLineId, lines.get(0)[2]);

    postInvoice(invoiceId);
    assertEquals("no matchinv for an order-only link", 0,
        count("SELECT COUNT(*) FROM m_matchinv WHERE c_invoiceline_id = ?", lines.get(0)[0]));
    assertEquals(0, new BigDecimal("50").compareTo(decimal(
        "SELECT SUM(qty) FROM m_matchpo WHERE c_invoiceline_id = ?", lines.get(0)[0])));
    assertEquals(0, new BigDecimal("50").compareTo(decimal("SELECT qtyinvoiced FROM c_orderline "
        + "WHERE c_orderline_id = ?", doc.orderLineId)));
  }

  /** A second run on an invoice already matched and split changes nothing. */
  @Test
  public void aSecondRunOnASplitInvoiceIsANoOp() throws Exception {
    Doc doc = newVendorDocs("100");
    doc.addReceipt(new BigDecimal("60"), -2);
    doc.addReceipt(new BigDecimal("40"), -1);
    String invoiceId = newDraftInvoice(doc, new BigDecimal("100"));
    match(invoiceId);
    List<String[]> afterFirst = lines(invoiceId);

    PurchaseInvoiceMatchingService.Outcome second = match(invoiceId);

    assertEquals(0, second.linkedLines);
    assertEquals(0, second.addedLines);
    assertEquals(describe(afterFirst), describe(lines(invoiceId)));
  }

  /**
   * An order-only invoice already completed against the order line, and a receipt completed after
   * it that looks pending (no match row): the effective pending is the smaller of the two, zero,
   * so a new invoice for the same goods is not linked to the receipt (nor to the exhausted order).
   */
  @Test
  public void aReceiptCoveredByAnOrderOnlyInvoiceIsNotInvoicedAgain() throws Exception {
    Doc doc = newVendorDocs("100");
    String first = newDraftInvoice(doc, new BigDecimal("100"));
    match(first);
    postInvoice(first);
    assertEquals("the order line is fully invoiced", 0, new BigDecimal("100").compareTo(decimal(
        "SELECT qtyinvoiced FROM c_orderline WHERE c_orderline_id = ?", doc.orderLineId)));
    String receiptLineId = doc.addReceipt(new BigDecimal("100"), -1);
    assertEquals("the receipt shows no match row: it looks pending", 0,
        count("SELECT COUNT(*) FROM m_matchinv WHERE m_inoutline_id = ?", receiptLineId));
    String second = newDraftInvoice(doc, new BigDecimal("100"));

    PurchaseInvoiceMatchingService.Outcome outcome = match(second);

    assertEquals(0, outcome.linkedLines);
    List<String[]> lines = lines(second);
    assertEquals(1, lines.size());
    assertNull(lines.get(0)[1]);
    assertNull(lines.get(0)[2]);
  }

  /** Two invoice lines against one receipt line never take more than it holds. */
  @Test
  public void twoLinesOfOneInvoiceNeverExceedTheSameReceiptLine() throws Exception {
    Doc doc = newVendorDocs("100");
    String receiptLineId = doc.addReceipt(new BigDecimal("100"), -1);
    String invoiceId = newDraftInvoice(doc, new BigDecimal("60"));
    addInvoiceLine(invoiceId, doc, new BigDecimal("60"), 20L);

    match(invoiceId);

    BigDecimal linked = decimal("SELECT COALESCE(SUM(qtyinvoiced), 0) FROM c_invoiceline "
        + "WHERE c_invoice_id = ? AND m_inoutline_id = ?", invoiceId, receiptLineId);
    assertEquals("never more than the receipt's 100: " + describe(lines(invoiceId)), 0,
        new BigDecimal("100").compareTo(linked));
    assertEquals("the invoice still invoices 120 in all", 0, new BigDecimal("120").compareTo(
        decimal("SELECT SUM(qtyinvoiced) FROM c_invoiceline WHERE c_invoice_id = ?", invoiceId)));
  }

  /** A receipt whose order is in another currency than the invoice is not a candidate. */
  @Test
  public void aReceiptInAnotherCurrencyIsNotLinked() throws Exception {
    Doc doc = newVendorDocs("100");
    Currency invoiceCurrency = doc.order.getCurrency();
    Currency other = (Currency) OBDal.getInstance().getSession().createQuery(
        "from Currency c where c.id <> :id and c.active = true order by c.id")
        .setParameter("id", invoiceCurrency.getId()).setMaxResults(1).uniqueResult();
    assertNotNull(other);
    // The order the invoice is built from must not be a candidate itself: it is fully invoiced.
    execute("UPDATE c_orderline SET qtyinvoiced = qtyordered WHERE c_orderline_id = ?",
        doc.orderLineId);
    Doc foreign = newVendorDocs("100", other, doc.order.getBusinessPartner().getId());
    foreign.addReceipt(new BigDecimal("100"), -1);
    String invoiceId = newDraftInvoice(doc, new BigDecimal("100"));

    PurchaseInvoiceMatchingService.Outcome outcome = match(invoiceId);

    assertEquals(0, outcome.linkedLines);
    assertNull(lines(invoiceId).get(0)[1]);
    assertNull(lines(invoiceId).get(0)[2]);

    // Control: with a receipt in the invoice's own currency the same engine does link.
    Doc same = newVendorDocs("100");
    String sameReceiptLine = same.addReceipt(new BigDecimal("100"), -1);
    String controlInvoice = newDraftInvoice(doc, new BigDecimal("100"));
    assertEquals(1, match(controlInvoice).linkedLines);
    assertEquals(sameReceiptLine, lines(controlInvoice).get(0)[1]);
  }

  /** A receipt of an organization outside the invoice organization's natural tree is no candidate. */
  @Test
  public void aReceiptOfAnotherOrganizationOutsideTheInvoiceTreeIsNotLinked() throws Exception {
    Doc doc = newVendorDocs("100");
    execute("UPDATE c_orderline SET qtyinvoiced = qtyordered WHERE c_orderline_id = ?",
        doc.orderLineId);
    String invoiceOrg = doc.order.getOrganization().getId();
    java.util.Set<String> tree = OBContext.getOBContext()
        .getOrganizationStructureProvider(clientId).getNaturalTree(invoiceOrg);
    String elsewhere = (String) OBDal.getInstance().getSession().createQuery(
        "select o.id from Organization o where o.client.id = :client and o.active = true "
            + "and o.summaryLevel = false and o.id <> '0' and o.id not in (:tree) "
            + "and o.organizationType.transactionsAllowed = true order by o.id")
        .setParameter("client", clientId).setParameterList("tree", tree).setMaxResults(1)
        .uniqueResult();
    assertNotNull("fixture: the demo client needs a second transactional organization outside "
        + "the invoice organization's tree", elsewhere);
    Doc outside = newVendorDocsInOrganization("100", elsewhere);
    outside.addReceipt(new BigDecimal("100"), -1);
    String invoiceId = newDraftInvoice(doc, new BigDecimal("100"));

    PurchaseInvoiceMatchingService.Outcome outcome = match(invoiceId);

    assertEquals(0, outcome.linkedLines);
    assertNull(lines(invoiceId).get(0)[1]);
    assertNull(lines(invoiceId).get(0)[2]);
  }

  /** A service product is not matched even when a receipt line of the order exists. */
  @Test
  public void aLineOfANonItemProductIsNotMatched() throws Exception {
    Doc doc = newVendorDocs("100");
    doc.addReceipt(new BigDecimal("100"), -1);
    String invoiceId = newDraftInvoice(doc, new BigDecimal("100"));
    execute("UPDATE m_product SET producttype = 'S' WHERE m_product_id = "
        + "(SELECT m_product_id FROM c_invoiceline WHERE c_invoice_id = ? LIMIT 1)", invoiceId);
    OBDal.getInstance().getSession().clear();

    PurchaseInvoiceMatchingService.Outcome outcome = match(invoiceId);

    assertEquals(0, outcome.linkedLines);
    assertNull(lines(invoiceId).get(0)[1]);
  }

  // ── lines that cannot be split ─────────────────────────────────────────────────────────────

  /**
   * A line whose tax rounds per line ({@code DocTaxAmount = 'L'}) is not split: receipts of 60 and
   * 40 would need it, so it is left as it is. The tax is switched to {@code L} inside the test
   * transaction; the rollback restores it.
   */
  @Test
  public void aLineWithALineLevelTaxThatNeedsASplitIsLeftWholeAndUnlinked() throws Exception {
    Doc doc = newVendorDocs("100");
    doc.addReceipt(new BigDecimal("60"), -2);
    doc.addReceipt(new BigDecimal("40"), -1);
    String invoiceId = newDraftInvoice(doc, new BigDecimal("100"));
    makeTheTaxOfTheLinesLineLevel(invoiceId);

    PurchaseInvoiceMatchingService.Outcome outcome = match(invoiceId);

    assertEquals(0, outcome.linkedLines);
    assertEquals(0, outcome.addedLines);
    List<String[]> lines = lines(invoiceId);
    assertEquals("still one line: " + describe(lines), 1, lines.size());
    assertNull(lines.get(0)[1]);
    assertNull(lines.get(0)[2]);
    assertEquals(0, new BigDecimal("100").compareTo(new BigDecimal(lines.get(0)[3])));
  }

  /** The same line is linked, whole, when ONE receipt line can take all of it. */
  @Test
  public void aLineWithALineLevelTaxIsLinkedWholeWhenOneReceiptCoversIt() throws Exception {
    Doc doc = newVendorDocs("100");
    String receiptLineId = doc.addReceipt(new BigDecimal("100"), -1);
    String invoiceId = newDraftInvoice(doc, new BigDecimal("40"));
    makeTheTaxOfTheLinesLineLevel(invoiceId);

    PurchaseInvoiceMatchingService.Outcome outcome = match(invoiceId);

    assertEquals(1, outcome.linkedLines);
    assertEquals("no split", 0, outcome.addedLines);
    List<String[]> lines = lines(invoiceId);
    assertEquals(1, lines.size());
    assertEquals(receiptLineId, lines.get(0)[1]);
    assertEquals(doc.orderLineId, lines.get(0)[2]);
    assertEquals(0, new BigDecimal("40").compareTo(new BigDecimal(lines.get(0)[3])));
  }

  /** A line with accounting-dimension rows is not split: a copy would not follow them. */
  @Test
  public void aLineWithAccountingDimensionRowsThatNeedsASplitIsLeftWhole() throws Exception {
    Doc doc = newVendorDocs("100");
    doc.addReceipt(new BigDecimal("60"), -2);
    doc.addReceipt(new BigDecimal("40"), -1);
    String invoiceId = newDraftInvoice(doc, new BigDecimal("100"));
    execute("INSERT INTO c_invoiceline_acctdimension (c_invoiceline_acctdimension_id, "
        + "ad_client_id, ad_org_id, isactive, created, createdby, updated, updatedby, "
        + "c_invoiceline_id, amt) SELECT get_uuid(), il.ad_client_id, il.ad_org_id, 'Y', now(), "
        + "il.createdby, now(), il.createdby, il.c_invoiceline_id, il.linenetamt "
        + "FROM c_invoiceline il WHERE il.c_invoice_id = ?", invoiceId);
    assertEquals("fixture: the dimension row exists", 1, count("SELECT COUNT(*) FROM "
        + "c_invoiceline_acctdimension d JOIN c_invoiceline il ON il.c_invoiceline_id = "
        + "d.c_invoiceline_id WHERE il.c_invoice_id = ?", invoiceId));
    OBDal.getInstance().getSession().clear();

    PurchaseInvoiceMatchingService.Outcome outcome = match(invoiceId);

    assertEquals(0, outcome.linkedLines);
    assertEquals(0, outcome.addedLines);
    List<String[]> lines = lines(invoiceId);
    assertEquals("still one line: " + describe(lines), 1, lines.size());
    assertNull(lines.get(0)[1]);
  }

  /** A line with accounting-dimension rows IS linked when one receipt line covers it whole. */
  @Test
  public void aLineWithAccountingDimensionRowsIsLinkedWholeWhenOneReceiptCoversIt()
      throws Exception {
    Doc doc = newVendorDocs("100");
    String receiptLineId = doc.addReceipt(new BigDecimal("100"), -1);
    String invoiceId = newDraftInvoice(doc, new BigDecimal("40"));
    execute("INSERT INTO c_invoiceline_acctdimension (c_invoiceline_acctdimension_id, "
        + "ad_client_id, ad_org_id, isactive, created, createdby, updated, updatedby, "
        + "c_invoiceline_id, amt) SELECT get_uuid(), il.ad_client_id, il.ad_org_id, 'Y', now(), "
        + "il.createdby, now(), il.createdby, il.c_invoiceline_id, il.linenetamt "
        + "FROM c_invoiceline il WHERE il.c_invoice_id = ?", invoiceId);
    OBDal.getInstance().getSession().clear();

    PurchaseInvoiceMatchingService.Outcome outcome = match(invoiceId);

    assertEquals(1, outcome.linkedLines);
    assertEquals(0, outcome.addedLines);
    assertEquals(receiptLineId, lines(invoiceId).get(0)[1]);
  }

  /** Switches every tax of the invoice's lines to the per-line rounding mode, in this transaction. */
  private void makeTheTaxOfTheLinesLineLevel(String invoiceId) throws Exception {
    execute("UPDATE c_tax SET doctaxamount = 'L' WHERE c_tax_id IN "
        + "(SELECT c_tax_id FROM c_invoiceline WHERE c_invoice_id = ?)", invoiceId);
    OBDal.getInstance().getSession().clear();
  }

  // ── the report, on the real rows ───────────────────────────────────────────────────────────

  /** After a split and the completion the report lists both pieces with their receipts. */
  @Test
  public void theReportListsTheSplitPiecesWithTheirReceiptsAndHonoursTheFlag() throws Exception {
    Doc doc = newVendorDocs("100");
    doc.addReceipt(new BigDecimal("60"), -2);
    doc.addReceipt(new BigDecimal("40"), -1);
    String invoiceId = newDraftInvoice(doc, new BigDecimal("100"));
    match(invoiceId);
    postInvoice(invoiceId);

    JSONArray report = PurchaseInvoiceMatchingReport.forInvoiceOrEmpty(invoiceId);

    assertEquals(String.valueOf(report), 2, report.length());
    JSONObject first = report.getJSONObject(0);
    assertEquals(10, first.getInt("lineNo"));
    assertEquals(60, first.getInt("invoicedQty"));
    assertEquals(0, first.getInt("unlinkedQty"));
    assertEquals("receipt", first.getJSONArray("links").getJSONObject(0).getString("kind"));
    assertFalse(first.getJSONArray("links").getJSONObject(0).optString("documentId").isEmpty());
    assertEquals(11, report.getJSONObject(1).getInt("lineNo"));
    assertEquals(40, report.getJSONObject(1).getInt("invoicedQty"));

    System.setProperty(FLAG_PROPERTY, "false");
    assertEquals("flag off: nothing is reported", "[]",
        PurchaseInvoiceMatchingReport.forInvoiceOrEmpty(invoiceId).toString());
  }

  /** A service line is not part of the report, even when the user linked it. */
  @Test
  public void theReportLeavesAServiceLineOut() throws Exception {
    Doc doc = newVendorDocs("100");
    doc.addReceipt(new BigDecimal("100"), -1);
    String invoiceId = newDraftInvoice(doc, new BigDecimal("100"));
    execute("UPDATE m_product SET producttype = 'S' WHERE m_product_id = "
        + "(SELECT m_product_id FROM c_invoiceline WHERE c_invoice_id = ? LIMIT 1)", invoiceId);
    OBDal.getInstance().getSession().clear();

    assertEquals("[]", PurchaseInvoiceMatchingReport.forInvoiceOrEmpty(invoiceId).toString());
  }

  /** A line the user linked by hand, before the completion, is reported as it is. */
  @Test
  public void aLineTheUserLinkedByHandStaysInTheReport() throws Exception {
    Doc doc = newVendorDocs("100");
    String receiptLineId = doc.addReceipt(new BigDecimal("100"), -1);
    String invoiceId = newDraftInvoice(doc, new BigDecimal("100"));
    execute("UPDATE c_invoiceline SET m_inoutline_id = ?, c_orderline_id = ? "
        + "WHERE c_invoice_id = ?", receiptLineId, doc.orderLineId, invoiceId);
    OBDal.getInstance().getSession().clear();
    assertEquals("the engine leaves a linked line alone", 0, match(invoiceId).linkedLines);
    postInvoice(invoiceId);

    JSONArray report = PurchaseInvoiceMatchingReport.forInvoiceOrEmpty(invoiceId);

    assertEquals(String.valueOf(report), 1, report.length());
    assertEquals(0, report.getJSONObject(0).getInt("unlinkedQty"));
    assertTrue(report.getJSONObject(0).getJSONArray("links").length() >= 1);
  }

  // ── two sessions on one receipt line ───────────────────────────────────────────────────────

  /**
   * The lock the engine takes on the candidate lines is a real row lock: while this session holds
   * it, a second session cannot take it (it fails at once with a lock-not-available error instead
   * of waiting), and once this session ends its transaction the second one can. Uses a committed
   * receipt line of the demo data; nothing is written.
   */
  @Test
  public void theLockOnAReceiptLineKeepsASecondSessionOut() throws Exception {
    String receiptLineId = templateReceiptLineId;

    DocumentLineImport.lockInOutLines(List.of(receiptLineId));
    assertEquals("the second session is refused while the first holds the lock",
        PurchaseInvoiceMatchingService.SQLSTATE_LOCK_NOT_AVAILABLE,
        otherSessionTriesTheLock(receiptLineId));

    OBDal.getInstance().rollbackAndClose();
    assertNull("and gets it once the first session is done", otherSessionTriesTheLock(receiptLineId));
  }

  /** The state of the failure of a second session trying the same lock NOWAIT, or null. */
  private String otherSessionTriesTheLock(String receiptLineId) throws Exception {
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      Future<String> other = pool.submit(() -> {
        OBContext.setOBContext(TestConstants.Users.ADMIN, TestConstants.Roles.FB_GRP_ADMIN,
            TestConstants.Clients.FB_GRP, TestConstants.Orgs.ESP);
        try {
          Connection conn = OBDal.getInstance().getConnection();
          try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM m_inoutline "
              + "WHERE m_inoutline_id = ? FOR NO KEY UPDATE NOWAIT")) {
            ps.setString(1, receiptLineId);
            ps.executeQuery().close();
            return null;
          } catch (SQLException e) {
            return e.getSQLState();
          }
        } finally {
          OBDal.getInstance().rollbackAndClose();
        }
      });
      return other.get(60, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }
  }

  // ── a refusal after the write leaves nothing ───────────────────────────────────────────────

  /**
   * Completing through {@link InvoiceCompletionService} with a vendor that has no currency: the
   * matching hook has already written (the split lines and links) when the process refuses with the
   * business-partner currency error, which returns WITHOUT a rollback. The completion must answer
   * the 400 AND discard the transaction, fixtures and split lines included.
   */
  @Test
  public void aRefusalAfterTheMatchingWroteRollsEverythingBack() throws Exception {
    Doc doc = newVendorDocs("100");
    doc.addReceipt(new BigDecimal("60"), -2);
    doc.addReceipt(new BigDecimal("40"), -1);
    String invoiceId = newDraftInvoice(doc, new BigDecimal("100"));
    String partnerId = doc.order.getBusinessPartner().getId();
    execute("UPDATE c_bpartner SET bp_currency_id = NULL WHERE c_bpartner_id = ?", partnerId);
    OBDal.getInstance().getSession().clear();

    NeoResponse response;
    try (MockedStatic<PurchaseInvoiceMatchingService> probe =
        Mockito.mockStatic(PurchaseInvoiceMatchingService.class, Mockito.CALLS_REAL_METHODS)) {
      response = InvoiceCompletionService.completeInvoice(invoiceId, OBContext.getOBContext());

      probe.verify(() -> PurchaseInvoiceMatchingService.match(Mockito.any()), Mockito.times(1));
    }

    assertEquals(String.valueOf(response.getBody()), 400, response.getHttpStatus());
    OBContext.setOBContext(TestConstants.Users.ADMIN, TestConstants.Roles.FB_GRP_ADMIN,
        TestConstants.Clients.FB_GRP, TestConstants.Orgs.ESP);
    assertEquals("the session was rolled back: the draft and its split lines are gone", 0,
        count("SELECT COUNT(*) FROM c_invoiceline WHERE c_invoice_id = ?", invoiceId));
    assertNull(OBDal.getInstance().get(Invoice.class, invoiceId));
  }

  /**
   * With the flag off the hook does not run the engine: the same refusal answers 400 and the
   * matching is never invoked (so nothing is linked or split before the process refuses).
   */
  @Test
  public void aRefusalWithTheFlagOffNeverRunsTheMatching() throws Exception {
    System.setProperty(FLAG_PROPERTY, "false");
    Doc doc = newVendorDocs("100");
    doc.addReceipt(new BigDecimal("60"), -2);
    doc.addReceipt(new BigDecimal("40"), -1);
    String invoiceId = newDraftInvoice(doc, new BigDecimal("100"));
    String partnerId = doc.order.getBusinessPartner().getId();
    execute("UPDATE c_bpartner SET bp_currency_id = NULL WHERE c_bpartner_id = ?", partnerId);
    OBDal.getInstance().getSession().clear();

    NeoResponse response;
    try (MockedStatic<PurchaseInvoiceMatchingService> probe =
        Mockito.mockStatic(PurchaseInvoiceMatchingService.class, Mockito.CALLS_REAL_METHODS)) {
      response = InvoiceCompletionService.completeInvoice(invoiceId, OBContext.getOBContext());

      probe.verify(() -> PurchaseInvoiceMatchingService.match(Mockito.any()), Mockito.never());
    }

    assertEquals(String.valueOf(response.getBody()), 400, response.getHttpStatus());
  }

  // ── a refused completion, flag off: the invoice stays as it was before the request ─────────

  /**
   * With the feature flag OFF the matching hook does nothing, but the core still writes before it
   * refuses ({@code DocumentAction = 'CO'} is flushed by {@code ProcessInvoiceUtil} ahead of the
   * hooks, and the BP currency check returns without a rollback), and a REST caller edits the
   * header before asking to complete. The completion must answer 400 and discard ALL of it.
   *
   * <p>This is the one test that COMMITS fixtures (a draft invoice with one line, marked and deleted
   * again in {@link #tearDown}): a rolled-back-everything fixture could not tell "the pre-request
   * writes were discarded" from "the invoice never existed".
   */
  @Test
  public void aRefusedPurchaseCompletionWithTheFlagOffLeavesTheInvoiceAsItWasBeforeTheRequest()
      throws Exception {
    refusedCompletionLeavesTheCommittedInvoiceAsItWas(false);
  }

  /** The same for a sales invoice: the discard does not depend on the matching or on the side. */
  @Test
  public void aRefusedSalesCompletionWithTheFlagOffLeavesTheInvoiceAsItWasBeforeTheRequest()
      throws Exception {
    refusedCompletionLeavesTheCommittedInvoiceAsItWas(true);
  }

  private void refusedCompletionLeavesTheCommittedInvoiceAsItWas(boolean sales) throws Exception {
    System.setProperty(FLAG_PROPERTY, "false");
    // Drop what setUp wrote (the product copy): only the baseline invoice is committed.
    OBDal.getInstance().rollbackAndClose();
    reopenContext();
    String invoiceId = commitBaselineDraft(sales);
    String partnerId = string("SELECT c_bpartner_id FROM c_invoice WHERE c_invoice_id = ?",
        invoiceId);
    partnerToRestore = partnerId;
    partnerCurrencyToRestore = string("SELECT bp_currency_id FROM c_bpartner "
        + "WHERE c_bpartner_id = ?", partnerId);
    assertNotNull("fixture: the partner of the invoice has a currency to take away",
        partnerCurrencyToRestore);
    String baseline = snapshot(invoiceId);
    assertTrue(baseline, baseline.startsWith("PR|DR|N|baseline|"));

    // What happens before the completion in a request, none of it committed.
    Invoice invoice = OBDal.getInstance().get(Invoice.class, invoiceId);
    invoice.setDescription("edited-before-completing");
    invoice.setDocumentAction("CO");
    OBDal.getInstance().save(invoice);
    OBDal.getInstance().flush();
    execute("UPDATE c_bpartner SET bp_currency_id = NULL WHERE c_bpartner_id = ?", partnerId);
    OBDal.getInstance().getSession().clear();
    String beforeTheCall = snapshot(invoiceId);
    assertTrue("the pre-request writes are in effect: " + beforeTheCall,
        beforeTheCall.startsWith("CO|DR|N|edited-before-completing|NULL"));

    NeoResponse response;
    try (MockedStatic<PurchaseInvoiceMatchingService> probe =
        Mockito.mockStatic(PurchaseInvoiceMatchingService.class, Mockito.CALLS_REAL_METHODS)) {
      response = InvoiceCompletionService.completeInvoice(invoiceId, OBContext.getOBContext());

      probe.verify(() -> PurchaseInvoiceMatchingService.match(Mockito.any()), Mockito.never());
    }

    assertEquals(String.valueOf(response.getBody()), 400, response.getHttpStatus());
    reopenContext();
    assertEquals("the invoice is exactly as committed before the request: the core's "
        + "DocumentAction, the header edit and the nulled partner currency were all discarded",
        baseline, snapshot(invoiceId));
    assertEquals("and so are its lines", 1,
        count("SELECT COUNT(*) FROM c_invoiceline WHERE c_invoice_id = ?", invoiceId));
  }

  /** {@code docaction|docstatus|processed|description|partner currency} of an invoice. */
  private static String snapshot(String invoiceId) throws Exception {
    return string("SELECT i.docaction::text || '|' || i.docstatus::text || '|' || "
        + "i.processed::text || '|' || COALESCE(i.description, '-') || '|' || COALESCE("
        + "(SELECT bp.bp_currency_id FROM c_bpartner bp WHERE bp.c_bpartner_id = i.c_bpartner_id), "
        + "'NULL') FROM c_invoice i WHERE i.c_invoice_id = ?", invoiceId);
  }

  /**
   * A draft invoice (header from a demo completed order of the requested side, one line copied from
   * a demo completed invoice line of that side), marked, with {@code DocumentAction = 'PR'} so the
   * core's later {@code 'CO'} is distinguishable; COMMITTED, and registered for deletion.
   */
  private String commitBaselineDraft(boolean sales) throws Exception {
    Order order = (Order) OBDal.getInstance().getSession().createQuery(
        "select o from Order o where o.client.id = :client and o.salesTransaction = :sales "
            + "and o.documentStatus = 'CO' and o.businessPartner.currency is not null "
            + "order by o.creationDate desc").setParameter("client", clientId)
        .setParameter("sales", sales).setMaxResults(1).uniqueResult();
    assertNotNull("fixture: the demo client needs a completed " + (sales ? "sales" : "purchase")
        + " order", order);
    DocumentType type = (DocumentType) OBDal.getInstance().getSession().createQuery(
        "from DocumentType t where t.client.id = :client and t.documentCategory = :category "
            + "and t.salesTransaction = :sales and t.active = true and t.return = false "
            + "order by t.default desc").setParameter("client", clientId)
        .setParameter("category", sales ? "ARI" : "API").setParameter("sales", sales)
        .setMaxResults(1).uniqueResult();
    assertNotNull("fixture: an invoice document type", type);
    InvoiceLine template = (InvoiceLine) OBDal.getInstance().getSession().createQuery(
        "select il from InvoiceLine il where il.invoice.client.id = :client "
            + "and il.invoice.salesTransaction = :sales and il.invoice.documentStatus = 'CO' "
            + "and il.product is not null and il.tax is not null and il.charge is null "
            + "order by il.creationDate desc").setParameter("client", clientId)
        .setParameter("sales", sales).setMaxResults(1).uniqueResult();
    assertNotNull("fixture: a completed invoice line of that side", template);
    Invoice invoice = NeoCommercialDocumentFactory.createInvoiceFromOrderHeader(order, type, sales);
    invoice.setCurrency(order.getCurrency());
    invoice.setDocumentNo(marker + (sales ? "-SINV-" : "-PINV-") + (++sequence));
    invoice.setDocumentAction("PR");
    invoice.setDescription("baseline");
    OBDal.getInstance().save(invoice);
    OBDal.getInstance().flush();
    String invoiceId = invoice.getId();
    committedInvoiceIds.add(invoiceId);
    InvoiceLine line = (InvoiceLine) DalUtil.copy(template, false);
    line.setInvoice(invoice);
    line.setOrganization(invoice.getOrganization());
    line.setLineNo(10L);
    line.setGoodsShipmentLine(null);
    line.setSalesOrderLine(null);
    line.setInvoicedQuantity(new BigDecimal("1"));
    line.setUnitPrice(PRICE);
    line.setListPrice(PRICE);
    line.setLineNetAmount(PRICE);
    line.setTaxableAmount(PRICE);
    line.setGrossAmount(PRICE);
    OBDal.getInstance().save(line);
    invoice.getInvoiceLineList().add(line);
    OBDal.getInstance().commitAndClose();
    reopenContext();
    return invoiceId;
  }

  // ── lines the engine must not touch, and invoices it must not run on ───────────────────────

  /**
   * A stock line next to a service line and a charge line: only the stock line is linked. The
   * service product (type {@code S}) and the charge line are inserted through the DAL inside the
   * test transaction; the report lists the stock line only.
   */
  @Test
  public void aStockLineIsLinkedWhileAServiceLineAndAChargeLineAreLeftUntouched()
      throws Exception {
    Doc doc = newVendorDocs("100");
    String receiptLineId = doc.addReceipt(new BigDecimal("100"), -1);
    String invoiceId = newDraftInvoice(doc, new BigDecimal("100"));
    String serviceLineId = addNonStockLine(invoiceId, false, 20L);
    String chargeLineId = addNonStockLine(invoiceId, true, 30L);

    PurchaseInvoiceMatchingService.Outcome outcome = match(invoiceId);

    assertEquals(1, outcome.linkedLines);
    assertEquals("no split anywhere", 0, outcome.addedLines);
    List<String[]> lines = lines(invoiceId);
    assertEquals("three lines, as before: " + describe(lines), 3, lines.size());
    assertEquals("the stock line is linked to the receipt", receiptLineId, lines.get(0)[1]);
    assertEquals(doc.orderLineId, lines.get(0)[2]);
    assertEquals(serviceLineId, lines.get(1)[0]);
    assertNull("the service line has no receipt", lines.get(1)[1]);
    assertNull("and no order line", lines.get(1)[2]);
    assertEquals(0, new BigDecimal("5").compareTo(new BigDecimal(lines.get(1)[3])));
    assertEquals(chargeLineId, lines.get(2)[0]);
    assertNull("the charge line has no receipt", lines.get(2)[1]);
    assertNull("and no order line", lines.get(2)[2]);
    assertEquals(0, new BigDecimal("5").compareTo(new BigDecimal(lines.get(2)[3])));

    JSONArray report = PurchaseInvoiceMatchingReport.forInvoice(invoiceId);

    assertEquals("only the stock line is reported: " + report, 1, report.length());
    assertEquals(10, report.getJSONObject(0).getInt("lineNo"));
    assertEquals(100, report.getJSONObject(0).getInt("invoicedQty"));
  }

  /**
   * A rectificative purchase invoice (its document type is flagged rectificative, or a return type
   * when the SIF General column is absent) with the invoice it rectifies linked: the matching does
   * not apply to it, even with the flag on and a receipt and an order with quantity to invoice.
   */
  @Test
  public void aRectificativePurchaseInvoiceIsNotMatchedAndItsLinesStayWithoutLinks()
      throws Exception {
    Doc doc = newVendorDocs("100");
    doc.addReceipt(new BigDecimal("100"), -1);
    String invoiceId = newRectificativeDraft(doc, new BigDecimal("100"));
    Invoice invoice = OBDal.getInstance().get(Invoice.class, invoiceId);
    assertTrue("fixture: the document type counts as corrective",
        RectificativeSupport.isCorrective(invoice.getTransactionDocument()));
    assertEquals("fixture: the rectified invoice is linked", 1,
        count("SELECT COUNT(*) FROM c_invoice_reverse WHERE c_invoice_id = ?", invoiceId));

    assertEquals("the hook does not apply to it", false,
        InvoiceCompletionMatchingHook.applies(invoice, "CO"));
    assertNull(new InvoiceCompletionMatchingHook().preProcess(invoice, "CO"));
    OBDal.getInstance().flush();
    OBDal.getInstance().getSession().clear();

    List<String[]> lines = lines(invoiceId);
    assertEquals(1, lines.size());
    assertNull("no receipt line: " + describe(lines), lines.get(0)[1]);
    assertNull("no order line", lines.get(0)[2]);
    postInvoice(invoiceId);
    assertEquals("nothing for the engine to have matched: no M_MATCHINV", 0,
        count("SELECT COUNT(*) FROM m_matchinv WHERE c_invoiceline_id = ?", lines.get(0)[0]));
    assertEquals("and no M_MATCHPO", 0,
        count("SELECT COUNT(*) FROM m_matchpo WHERE c_invoiceline_id = ?", lines.get(0)[0]));
  }

  /** The same invoice completed through the real process: the hook runs and never matches. */
  @Test
  public void completingARectificativePurchaseInvoiceNeverRunsTheMatching() throws Exception {
    Doc doc = newVendorDocs("100");
    doc.addReceipt(new BigDecimal("100"), -1);
    String invoiceId = newRectificativeDraft(doc, new BigDecimal("100"));
    // The completion is refused after the hooks, so the transaction is rolled back and the
    // fixtures never commit (the same device as aRefusalAfterTheMatchingWroteRollsEverythingBack).
    execute("UPDATE c_bpartner SET bp_currency_id = NULL WHERE c_bpartner_id = ?",
        doc.order.getBusinessPartner().getId());
    OBDal.getInstance().getSession().clear();

    NeoResponse response;
    try (MockedStatic<PurchaseInvoiceMatchingService> probe =
        Mockito.mockStatic(PurchaseInvoiceMatchingService.class, Mockito.CALLS_REAL_METHODS)) {
      response = InvoiceCompletionService.completeInvoice(invoiceId, OBContext.getOBContext());

      probe.verify(() -> PurchaseInvoiceMatchingService.match(Mockito.any()), Mockito.never());
    }

    assertEquals("refused after the hooks ran: " + response.getBody(), 400,
        response.getHttpStatus());
  }

  /**
   * The matching is for purchase INVOICES: a document type whose base type is anything but
   * {@code API} (here the purchase credit memo {@code APC}) is never matched, even with candidates
   * available and the flag on. Same invoice shape, same receipt: with {@code API} the engine links
   * it (control); once the document type's base type is switched to {@code APC} (inside the
   * rolled-back transaction) the hook does not apply and nothing is linked.
   */
  @Test
  public void aPurchaseCreditMemoBaseTypeIsNeverMatchedWhileAnApiOneIs() throws Exception {
    Doc doc = newVendorDocs("100");
    doc.addReceipt(new BigDecimal("100"), -1);
    String control = newDraftInvoice(doc, new BigDecimal("100"));
    String creditMemo = newDraftInvoice(doc, new BigDecimal("100"));
    Invoice controlInvoice = OBDal.getInstance().get(Invoice.class, control);
    assertEquals("fixture: the document type is a purchase invoice", "API",
        controlInvoice.getTransactionDocument().getDocumentCategory());
    assertTrue(InvoiceCompletionMatchingHook.applies(controlInvoice, "CO"));

    assertNull(new InvoiceCompletionMatchingHook().preProcess(controlInvoice, "CO"));
    OBDal.getInstance().flush();
    OBDal.getInstance().getSession().clear();

    assertNotNull("control: with API the engine linked the line", lines(control).get(0)[1]);

    execute("UPDATE c_doctype SET docbasetype = 'APC' WHERE c_doctype_id IN "
        + "(SELECT c_doctypetarget_id FROM c_invoice WHERE c_invoice_id = ?)", creditMemo);
    OBDal.getInstance().getSession().clear();
    Invoice memo = OBDal.getInstance().get(Invoice.class, creditMemo);
    assertEquals("fixture: the base type is now a credit memo", "APC",
        memo.getTransactionDocument().getDocumentCategory());

    assertFalse("the hook does not apply to a credit memo base type",
        InvoiceCompletionMatchingHook.applies(memo, "CO"));
    assertNull(new InvoiceCompletionMatchingHook().preProcess(memo, "CO"));
    OBDal.getInstance().flush();
    OBDal.getInstance().getSession().clear();

    List<String[]> lines = lines(creditMemo);
    assertNull("no receipt line: " + describe(lines), lines.get(0)[1]);
    assertNull("no order line", lines.get(0)[2]);
    assertEquals("the line was not split either", 1, lines.size());
  }

  /**
   * A draft purchase invoice of the order's vendor whose document type is rectificative and which
   * rectifies an existing completed purchase invoice. Everything is inside the test transaction.
   */
  private String newRectificativeDraft(Doc doc, BigDecimal qty) throws Exception {
    String invoiceId = newDraftInvoice(doc, qty);
    String typeSql = RectificativeSupport.isColumnPresent()
        ? "UPDATE c_doctype SET em_etsg_isrectificative = 'Y' WHERE c_doctype_id IN "
            + "(SELECT c_doctypetarget_id FROM c_invoice WHERE c_invoice_id = ? "
            + "UNION SELECT c_doctype_id FROM c_invoice WHERE c_invoice_id = ?)"
        : "UPDATE c_doctype SET isreturn = 'Y' WHERE c_doctype_id IN "
            + "(SELECT c_doctypetarget_id FROM c_invoice WHERE c_invoice_id = ? "
            + "UNION SELECT c_doctype_id FROM c_invoice WHERE c_invoice_id = ?)";
    execute(typeSql, invoiceId, invoiceId);
    // The rectified invoice must be of the same partner (C_INVOICE_REVERSE_TRG): a completed copy
    // of this very header, made inside the transaction.
    Invoice original = (Invoice) DalUtil.copy(OBDal.getInstance().get(Invoice.class, invoiceId),
        false);
    original.setDocumentNo(marker + "-ORIG-" + (++sequence));
    OBDal.getInstance().save(original);
    OBDal.getInstance().flush();
    String rectified = original.getId();
    markCompleted("C_Invoice", "C_Invoice_ID", rectified);
    execute("INSERT INTO c_invoice_reverse (c_invoice_reverse_id, ad_client_id, ad_org_id, "
        + "isactive, created, createdby, updated, updatedby, c_invoice_id, reversed_c_invoice_id) "
        + "SELECT get_uuid(), i.ad_client_id, i.ad_org_id, 'Y', now(), i.createdby, now(), "
        + "i.createdby, i.c_invoice_id, ? FROM c_invoice i WHERE i.c_invoice_id = ?", rectified,
        invoiceId);
    OBDal.getInstance().getSession().clear();
    return invoiceId;
  }

  /**
   * A line for the invoice that the engine must skip: a service product (type S, created through
   * the DAL here) or, when {@code charge}, a charge line (no product). Quantity 5, unlinked.
   */
  private String addNonStockLine(String invoiceId, boolean charge, long lineNo)
      throws Exception {
    InvoiceLine template = (InvoiceLine) OBDal.getInstance().getSession().createQuery(
        "select il from InvoiceLine il where il.invoice.client.id = :client "
            + "and il.invoice.salesTransaction = false and il.invoice.documentStatus = 'CO' "
            + "and il.product is not null and il.tax is not null order by il.creationDate desc")
        .setParameter("client", clientId).setMaxResults(1).uniqueResult();
    assertNotNull("fixture: a completed purchase invoice line", template);
    Invoice invoice = OBDal.getInstance().get(Invoice.class, invoiceId);
    InvoiceLine line = (InvoiceLine) DalUtil.copy(template, false);
    line.setInvoice(invoice);
    line.setOrganization(invoice.getOrganization());
    line.setLineNo(lineNo);
    line.setGoodsShipmentLine(null);
    line.setSalesOrderLine(null);
    if (charge) {
      OBContext.setAdminMode(true); // the demo role has no access to the Charge entity
      try {
      String chargeId = string("SELECT c_charge_id FROM c_charge WHERE isactive = 'Y' "
          + "AND ad_client_id IN (?, '0') ORDER BY c_charge_id LIMIT 1", clientId);
      if (chargeId == null) {
        // The demo client has none. Inside this transaction only: a charge written below the DAL,
        // with the triggers off (C_CHARGE_TRG inserts its accounting rows without the key this
        // database's C_CHARGE_ACCT now requires).
        chargeId = string("SELECT get_uuid()");
        string("SELECT ad_disable_triggers()::text");
        try {
          execute("INSERT INTO c_charge (c_charge_id, ad_client_id, ad_org_id, isactive, created, "
              + "createdby, updated, updatedby, name, chargeamt, issametax, issamecurrency, "
              + "istaxincluded) VALUES (?, ?, '0', 'Y', now(), '100', now(), '100', ?, 0, 'Y', 'Y', "
              + "'N')", chargeId, clientId, marker + "-CHG");
        } finally {
          string("SELECT ad_enable_triggers()::text");
        }
      }
      org.openbravo.model.financialmgmt.gl.GLCharge glCharge = OBDal.getInstance().get(
          org.openbravo.model.financialmgmt.gl.GLCharge.class, chargeId);
      assertNotNull(glCharge);
      line.setProduct(null);
      line.setCharge(glCharge);
      } finally {
        OBContext.restorePreviousMode();
      }
    } else {
      org.openbravo.model.common.plm.Product service = (org.openbravo.model.common.plm.Product)
          DalUtil.copy(OBDal.getInstance().get(org.openbravo.model.common.plm.Product.class,
              productId), false);
      service.setSearchKey(marker + "-SVC");
      service.setName(marker + "-SVC");
      service.setProductType("S");
      service.setStocked(false);
      OBDal.getInstance().save(service);
      line.setProduct(service);
      line.setCharge(null);
    }
    BigDecimal qty = new BigDecimal("5");
    // A line with neither product nor account has no net amount, so a charge line carries its
    // amount in the charge amount column instead.
    BigDecimal price = charge ? BigDecimal.ZERO : PRICE;
    BigDecimal net = charge ? BigDecimal.ZERO : PRICE.multiply(qty);
    line.setInvoicedQuantity(qty);
    line.setUnitPrice(price);
    line.setListPrice(price);
    line.setLineNetAmount(net);
    line.setTaxableAmount(net);
    line.setGrossAmount(net);
    if (charge) {
      line.setChargeAmount(new BigDecimal("25"));
    }
    OBDal.getInstance().save(line);
    invoice.getInvoiceLineList().add(line);
    OBDal.getInstance().flush();
    String id = line.getId();
    OBDal.getInstance().getSession().clear();
    return id;
  }

  // ── two completions at the same time ───────────────────────────────────────────────────────

  /**
   * Two purchase invoices of 100 against ONE receipt line of 100, completed from two sessions at
   * the same time. The first session matches and completes (so its {@code M_MATCHINV} row exists)
   * and holds the transaction open; the second one blocks on the row lock the engine takes on the
   * receipt line, and once the first commits it reads the pending again AFTER the lock and finds
   * nothing left: the committed state never invoices more than the receipt line carries.
   *
   * <p>This needs two real connections, so the fixtures are COMMITTED (marked with
   * {@link #marker}) and deleted again in {@link #tearDown}.
   */
  @Test
  public void twoConcurrentCompletionsNeverInvoiceMoreThanTheReceiptLineCarries() throws Exception {
    String[] ids = commitTwoDraftInvoicesOnOneReceiptLine();
    String firstInvoice = ids[0];
    String secondInvoice = ids[1];
    String receiptLineId = ids[2];
    CountDownLatch firstMatched = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<Long> first = pool.submit(
          () -> matchAndCompleteInASession(firstInvoice, firstMatched, release));
      assertTrue("the first session matched and holds the locks",
          firstMatched.await(60, TimeUnit.SECONDS));
      Future<Long> second = pool.submit(
          () -> matchAndCompleteInASession(secondInvoice, null, null));

      assertTrue("the second session is blocked on a lock held by the first",
          waitUntilASessionWaitsOnALock(second));
      assertFalse("the second session waits on the row lock while the first holds it",
          second.isDone());

      release.countDown();
      assertEquals("the first session linked its line", 1L, first.get(60, TimeUnit.SECONDS).longValue());
      assertEquals("the second one found nothing left to link", 0L,
          second.get(60, TimeUnit.SECONDS).longValue());
    } finally {
      release.countDown();
      pool.shutdownNow();
      pool.awaitTermination(30, TimeUnit.SECONDS);
    }

    assertEquals("one match row for the receipt line", 1L,
        count("SELECT COUNT(*) FROM m_matchinv WHERE m_inoutline_id = ?", receiptLineId));
    assertEquals("what is invoiced against the receipt line is its 100, not 200",
        0, new BigDecimal("100").compareTo(decimal("SELECT COALESCE(SUM(qtyinvoiced), 0) "
            + "FROM c_invoiceline WHERE m_inoutline_id = ?", receiptLineId)));
    assertEquals("both invoices completed", 2L, count("SELECT COUNT(*) FROM c_invoice "
        + "WHERE c_invoice_id IN (?, ?) AND docstatus = 'CO'", firstInvoice, secondInvoice));
    assertNull("the second invoice carries no link",
        lines(secondInvoice).get(0)[1]);
  }

  /**
   * The second session cannot get the lock for longer than the lock timeout ({@code 5s}, tried
   * twice): it fails with the lock-not-available state, its invoice is rolled back untouched, and
   * the first session's work is intact once it commits.
   */
  @Test
  public void aSessionThatCannotGetTheLockInTimeFailsAndRollsItsInvoiceBack() throws Exception {
    String[] ids = commitTwoDraftInvoicesOnOneReceiptLine();
    String firstInvoice = ids[0];
    String secondInvoice = ids[1];
    String receiptLineId = ids[2];
    CountDownLatch firstMatched = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    ExecutionException failure;
    long waitedMillis;
    try {
      Future<Long> first = pool.submit(
          () -> matchAndCompleteInASession(firstInvoice, firstMatched, release));
      assertTrue(firstMatched.await(60, TimeUnit.SECONDS));
      long started = System.nanoTime();
      Future<Long> second = pool.submit(
          () -> matchAndCompleteInASession(secondInvoice, null, null));
      try {
        second.get(90, TimeUnit.SECONDS);
        failure = null;
        fail("the second session must fail on the lock timeout");
      } catch (ExecutionException e) {
        failure = e;
      }
      waitedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
      release.countDown();
      assertEquals(1L, first.get(60, TimeUnit.SECONDS).longValue());
    } finally {
      release.countDown();
      pool.shutdownNow();
      pool.awaitTermination(30, TimeUnit.SECONDS);
    }

    assertTrue("the engine failed instead of writing without the lock: " + failure.getCause(),
        failure.getCause() instanceof IllegalStateException);
    assertEquals("the cause is the lock timeout",
        PurchaseInvoiceMatchingService.SQLSTATE_LOCK_NOT_AVAILABLE,
        sqlStateOf(failure.getCause()));
    assertTrue("it tried twice (two lock timeouts of 5s) before giving up: " + waitedMillis,
        waitedMillis >= 9_000);

    assertEquals("the first invoice completed with its match", 1L,
        count("SELECT COUNT(*) FROM m_matchinv WHERE m_inoutline_id = ?", receiptLineId));
    assertEquals("the second invoice was rolled back: still a draft", "DR",
        string("SELECT docstatus FROM c_invoice WHERE c_invoice_id = ?", secondInvoice));
    assertNull("and untouched", lines(secondInvoice).get(0)[1]);
  }

  private static String sqlStateOf(Throwable failure) {
    for (Throwable t = failure; t != null; t = t.getCause()) {
      if (t instanceof SQLException) {
        return ((SQLException) t).getSQLState();
      }
    }
    return null;
  }

  /**
   * One session of the completion: as {@code ProcessInvoiceUtil} does, the matching first and the
   * standard completion after, in ONE transaction of its own. {@code release} keeps the
   * transaction open after {@code matched} was signalled. Returns the lines the matching linked.
   */
  private static Long matchAndCompleteInASession(String invoiceId, CountDownLatch matched,
      CountDownLatch release) throws Exception {
    OBContext.setOBContext(TestConstants.Users.ADMIN, TestConstants.Roles.FB_GRP_ADMIN,
        TestConstants.Clients.FB_GRP, TestConstants.Orgs.ESP);
    try {
      Invoice invoice = OBDal.getInstance().get(Invoice.class, invoiceId);
      long linked = PurchaseInvoiceMatchingService.match(invoice).linkedLines;
      OBDal.getInstance().flush();
      execute("UPDATE c_invoice SET docaction = 'CO' WHERE c_invoice_id = ?", invoiceId);
      try (PreparedStatement ps =
          OBDal.getInstance().getConnection().prepareStatement("SELECT c_invoice_post(NULL, ?)")) {
        ps.setString(1, invoiceId);
        ps.execute();
      }
      if (matched != null) {
        matched.countDown();
        release.await(120, TimeUnit.SECONDS);
      }
      OBDal.getInstance().commitAndClose();
      return linked;
    } catch (Throwable t) {
      OBDal.getInstance().rollbackAndClose();
      throw t;
    }
  }

  /**
   * One receipt line of 100 (of an order of 100) and two draft invoices of 100 for it, COMMITTED
   * so that other sessions see them. Returns the two invoice ids and the receipt line id.
   */
  private String[] commitTwoDraftInvoicesOnOneReceiptLine() throws Exception {
    Doc doc = newVendorDocs("100");
    String receiptLineId = doc.addReceipt(new BigDecimal("100"), -1);
    String first = newDraftInvoice(doc, new BigDecimal("100"));
    String second = newDraftInvoice(doc, new BigDecimal("100"));
    vendorId = doc.order.getBusinessPartner().getId();
    vendorRow = string("SELECT to_jsonb(t)::text FROM c_bpartner t WHERE c_bpartner_id = ?",
        vendorId);
    markerFixturesCommitted = true;
    OBDal.getInstance().commitAndClose();
    reopenContext();
    return new String[] {first, second, receiptLineId};
  }

  /**
   * Deletes everything the concurrency tests committed: this run's marker and, as a safety net,
   * the leftovers of earlier runs of this test that died before their cleanup (their marker is
   * older than ten minutes). Then checks nothing of this run is left and the vendor row is
   * unchanged. Any failure rolls the session back first, so it cannot poison the next test.
   */
  private void removeMarkerFixtures() throws Exception {
    try {
      string("SELECT ad_disable_triggers()::text");
      try {
        for (String stale : staleMarkers()) {
          removeMarkerRows(stale);
        }
        removeMarkerRows(marker);
        restoreVendorRow();
      } finally {
        string("SELECT ad_enable_triggers()::text");
      }
      OBDal.getInstance().commitAndClose();
    } catch (Exception | Error e) {
      OBDal.getInstance().rollbackAndClose();
      throw e;
    }
    reopenContext();
    String docs = marker + "-%";
    assertEquals("no committed document of the marker is left", 0,
        count("SELECT (SELECT COUNT(*) FROM c_invoice WHERE documentno LIKE ?) + "
            + "(SELECT COUNT(*) FROM c_order WHERE documentno LIKE ?) + "
            + "(SELECT COUNT(*) FROM m_inout WHERE documentno LIKE ?) + "
            + "(SELECT COUNT(*) FROM m_product WHERE value = ?)", docs, docs, docs, marker));
    assertEquals("the vendor row is as it was", 0, count("SELECT COUNT(*) FROM c_bpartner t "
        + "WHERE c_bpartner_id = ? AND to_jsonb(t) <> ?::jsonb", vendorId, vendorRow));
    OBDal.getInstance().rollbackAndClose();
  }

  /**
   * Completing an invoice updates its business partner: {@code updated} and {@code so_creditused}
   * (the outstanding amount, added by the payment-schedule generation). Deleting the invoice does
   * not undo either, so every column that changed goes back to what the row held before the test
   * committed anything.
   */
  private void restoreVendorRow() throws Exception {
    if (vendorRow == null) {
      return;
    }
    String credit = "SELECT so_creditused::text || ' (' || name || ' ' || c_bpartner_id || ')' "
        + "FROM c_bpartner WHERE c_bpartner_id = ?";
    String before = string(credit, vendorId);
    List<String> changed = new ArrayList<>();
    try (PreparedStatement ps = OBDal.getInstance().getConnection().prepareStatement(
        "SELECT k FROM c_bpartner t, jsonb_object_keys(to_jsonb(t)) k WHERE t.c_bpartner_id = ? "
            + "AND (to_jsonb(t) -> k) IS DISTINCT FROM (?::jsonb -> k)")) {
      ps.setString(1, vendorId);
      ps.setString(2, vendorRow);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          changed.add(rs.getString(1));
        }
      }
    }
    for (String column : changed) {
      if (!column.matches("[a-z0-9_]+")) {
        throw new IllegalStateException("cleanup: unexpected column name " + column);
      }
      execute("UPDATE c_bpartner b SET " + column + " = r." + column
          + " FROM jsonb_populate_record(NULL::c_bpartner, ?::jsonb) r WHERE b.c_bpartner_id = ?",
          vendorRow, vendorId);
    }
    System.out.println("[IT6520] vendor before the restore: " + before + "; after: "
        + string(credit, vendorId) + "; columns put back: " + changed);
  }

  /** Markers of earlier runs ({@code IT6520-<millis>}) older than ten minutes, other than ours. */
  private List<String> staleMarkers() throws Exception {
    long limit = System.currentTimeMillis() - 600_000L;
    List<String> stale = new ArrayList<>();
    try (PreparedStatement ps = OBDal.getInstance().getConnection().prepareStatement(
        "SELECT DISTINCT substring(documentno from '^(IT6520-[0-9]+)-') FROM c_order "
            + "WHERE documentno ~ '^IT6520-[0-9]+-'");
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        String other = rs.getString(1);
        long millis = Long.parseLong(other.substring("IT6520-".length()));
        if (!other.equals(marker) && millis < limit) {
          stale.add(other);
        }
      }
    }
    return stale;
  }

  /** Every row of one run's marker: its documents, its product, and what hangs from them. */
  private void removeMarkerRows(String runMarker) throws Exception {
    String docs = runMarker + "-%";
    cascadeDelete("c_invoice", "c_invoice_id",
        "SELECT c_invoice_id FROM c_invoice WHERE documentno LIKE ?", docs, new ArrayList<>());
    cascadeDelete("m_inout", "m_inout_id",
        "SELECT m_inout_id FROM m_inout WHERE documentno LIKE ?", docs, new ArrayList<>());
    cascadeDelete("c_order", "c_order_id",
        "SELECT c_order_id FROM c_order WHERE documentno LIKE ?", docs, new ArrayList<>());
    cascadeDelete("m_product", "m_product_id",
        "SELECT m_product_id FROM m_product WHERE value = ?", runMarker, new ArrayList<>());
  }

  /**
   * Deletes the rows {@code idsSql} selects from {@code table} after the rows of every table that
   * has a single-column foreign key to it (recursively). Only ever reached from rows this test
   * created, so it removes nothing else.
   */
  private void cascadeDelete(String table, String pk, String idsSql, String arg,
      List<String> path) throws Exception {
    if (path.size() > 12) {
      throw new IllegalStateException("cleanup: foreign keys nest too deep below " + table);
    }
    List<String> below = new ArrayList<>(path);
    below.add(table);
    Connection conn = OBDal.getInstance().getConnection();
    List<String[]> children = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement("SELECT c.conrelid::regclass::text, "
        + "a.attname FROM pg_constraint c JOIN pg_attribute a ON a.attrelid = c.conrelid "
        + "AND a.attnum = c.conkey[1] WHERE c.contype = 'f' AND c.confrelid = ?::regclass "
        + "AND array_length(c.conkey, 1) = 1 AND c.conrelid <> c.confrelid")) {
      ps.setString(1, table);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          children.add(new String[] {rs.getString(1), rs.getString(2)});
        }
      }
    }
    for (String[] child : children) {
      String matching = " FROM " + child[0] + " WHERE " + child[1] + " IN (" + idsSql + ")";
      // Only the tables that really hold rows of ours are followed (and a table already on the
      // path is not entered again: a foreign-key ring never loops).
      if (below.contains(child[0]) || count("SELECT COUNT(*)" + matching, arg) == 0) {
        continue;
      }
      String childPk = singleColumnPrimaryKey(child[0]);
      if (childPk == null) {
        execute("DELETE" + matching, arg);
      } else {
        cascadeDelete(child[0], childPk, "SELECT " + childPk + matching, arg, below);
      }
    }
    execute("DELETE FROM " + table + " WHERE " + pk + " IN (" + idsSql + ")", arg);
  }

  private static String singleColumnPrimaryKey(String table) throws Exception {
    Connection conn = OBDal.getInstance().getConnection();
    try (PreparedStatement ps = conn.prepareStatement("SELECT a.attname FROM pg_index i "
        + "JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = ANY(i.indkey) "
        + "WHERE i.indrelid = ?::regclass AND i.indisprimary")) {
      ps.setString(1, table);
      try (ResultSet rs = ps.executeQuery()) {
        String key = rs.next() ? rs.getString(1) : null;
        return rs.next() ? null : key;
      }
    }
  }

  // ── organizations ──────────────────────────────────────────────────────────────────────────

  /**
   * A role that can read one part of the organization tree must not see, and so never link, the
   * receipts of another part of it, even when that other part is inside the invoice
   * organization's natural tree; an unrestricted caller links the older one. The role is created
   * through the DAL in this (rolled back) transaction, with an access to one organization only.
   */
  @Test
  public void aRoleThatReadsOnePartOfTheTreeNeverLinksTheReceiptsOfAnotherPart() throws Exception {
    Doc header = newVendorDocsInOrganization("100", TestConstants.Orgs.ESP);
    invoicedAlready(header);
    Doc north = newVendorDocsInOrganization("100", TestConstants.Orgs.ESP_NORTE);
    String northReceipt = north.addReceipt(new BigDecimal("100"), -1);
    Doc south = newVendorDocsInOrganization("100", TestConstants.Orgs.ESP_SUR);
    String southReceipt = south.addReceipt(new BigDecimal("100"), -9);
    String byRole = newDraftInvoice(header, new BigDecimal("100"));
    String byAdmin = newDraftInvoice(header, new BigDecimal("100"));
    OBContext restricted = contextOfARoleReadingOnly(TestConstants.Orgs.ESP_NORTE);

    assertTrue("the role reads its organization",
        java.util.Arrays.asList(restricted.getReadableOrganizations())
            .contains(TestConstants.Orgs.ESP_NORTE));
    assertFalse("and not its sibling",
        java.util.Arrays.asList(restricted.getReadableOrganizations())
            .contains(TestConstants.Orgs.ESP_SUR));
    PurchaseInvoiceMatchingService.Outcome outcome = matchAs(restricted, byRole);

    assertEquals(1, outcome.linkedLines);
    assertEquals("the receipt of the organization it reads, not the older one it cannot",
        northReceipt, lines(byRole).get(0)[1]);

    PurchaseInvoiceMatchingService.Outcome unrestricted = match(byAdmin);

    assertEquals(1, unrestricted.linkedLines);
    assertEquals("the same data for an unrestricted caller: the older receipt wins",
        southReceipt, lines(byAdmin).get(0)[1]);
  }

  /** The same filter for the orders: an order of an organization the role cannot read is no candidate. */
  @Test
  public void aRoleNeverLinksAnOrderOfAnOrganizationItCannotRead() throws Exception {
    Doc header = newVendorDocsInOrganization("100", TestConstants.Orgs.ESP);
    invoicedAlready(header);
    Doc south = newVendorDocsInOrganization("100", TestConstants.Orgs.ESP_SUR);
    String byRole = newDraftInvoice(header, new BigDecimal("100"));
    String byAdmin = newDraftInvoice(header, new BigDecimal("100"));
    OBContext restricted = contextOfARoleReadingOnly(TestConstants.Orgs.ESP_NORTE);

    PurchaseInvoiceMatchingService.Outcome outcome = matchAs(restricted, byRole);

    assertEquals(0, outcome.linkedLines);
    assertNull(lines(byRole).get(0)[2]);

    PurchaseInvoiceMatchingService.Outcome unrestricted = match(byAdmin);

    assertEquals(1, unrestricted.linkedLines);
    assertEquals(south.orderLineId, lines(byAdmin).get(0)[2]);
  }

  /**
   * An invoice of one organization never links a receipt of an organization outside its natural
   * tree (a sibling, or another branch of the group), whatever the caller can read; the receipt
   * of an ancestor organization, which IS in the tree, is linked.
   */
  @Test
  public void anInvoiceNeverLinksAReceiptOfASiblingOrOfAnUnrelatedOrganization() throws Exception {
    Doc header = newVendorDocsInOrganization("100", TestConstants.Orgs.ESP_NORTE);
    invoicedAlready(header);
    Doc sibling = newVendorDocsInOrganization("100", TestConstants.Orgs.ESP_SUR);
    sibling.addReceipt(new BigDecimal("100"), -9);
    Doc unrelated = newVendorDocsInOrganization("100", TestConstants.Orgs.US_EST);
    unrelated.addReceipt(new BigDecimal("100"), -8);
    String withoutCandidate = newDraftInvoice(header, new BigDecimal("100"));

    PurchaseInvoiceMatchingService.Outcome none = match(withoutCandidate);

    assertEquals(0, none.linkedLines);
    assertNull(lines(withoutCandidate).get(0)[1]);
    assertNull(lines(withoutCandidate).get(0)[2]);

    Doc ancestor = newVendorDocsInOrganization("100", TestConstants.Orgs.ESP);
    String ancestorReceipt = ancestor.addReceipt(new BigDecimal("100"), -1);
    String withCandidate = newDraftInvoice(header, new BigDecimal("100"));

    PurchaseInvoiceMatchingService.Outcome linked = match(withCandidate);

    assertEquals(1, linked.linkedLines);
    assertEquals(ancestorReceipt, lines(withCandidate).get(0)[1]);
  }

  /** Marks the order of the document as fully invoiced, so only receipts of other documents match. */
  private static void invoicedAlready(Doc doc) throws Exception {
    execute("UPDATE c_orderline SET qtyinvoiced = qtyordered WHERE c_orderline_id = ?",
        doc.orderLineId);
  }

  /** Runs the engine with {@code restricted} as the caller, then puts the admin context back. */
  private PurchaseInvoiceMatchingService.Outcome matchAs(OBContext restricted, String invoiceId) {
    Invoice invoice = OBDal.getInstance().get(Invoice.class, invoiceId);
    OBContext admin = OBContext.getOBContext();
    OBContext.setOBContext(restricted);
    PurchaseInvoiceMatchingService.Outcome outcome;
    try {
      outcome = PurchaseInvoiceMatchingService.match(invoice);
    } finally {
      OBContext.setOBContext(admin);
    }
    OBDal.getInstance().flush();
    OBDal.getInstance().getSession().clear();
    return outcome;
  }

  /**
   * The context of a role whose only organization access is {@code orgId}: its readable
   * organizations are that one's natural tree. The caller context is left as it was.
   */
  private OBContext contextOfARoleReadingOnly(String orgId) throws Exception {
    OBContext admin = OBContext.getOBContext();
    OBContext.setAdminMode(true);
    String roleId;
    try {
      Role role = (Role) DalUtil.copy(
          OBDal.getInstance().get(Role.class, TestConstants.Roles.ESP_ADMIN), false);
      role.setName(marker + "-ROLE");
      OBDal.getInstance().save(role);
      OBDal.getInstance().flush();
      roleId = role.getId();
      // Whatever organization accesses the new role got (the platform may add one for its own
      // organization) are replaced by the one this test is about.
      execute("DELETE FROM ad_role_orgaccess WHERE ad_role_id = ?", roleId);
      execute("INSERT INTO ad_role_orgaccess (ad_role_orgaccess_id, ad_role_id, ad_org_id, "
          + "ad_client_id, isactive, created, createdby, updated, updatedby, is_org_admin) "
          + "VALUES (get_uuid(), ?, ?, ?, 'Y', now(), '100', now(), '100', 'N')", roleId, orgId,
          TestConstants.Clients.FB_GRP);
      OBDal.getInstance().getSession().clear();
    } finally {
      OBContext.restorePreviousMode();
    }
    OBContext.setOBContext(TestConstants.Users.ADMIN, roleId, TestConstants.Clients.FB_GRP, orgId);
    OBContext restricted = OBContext.getOBContext();
    OBContext.setOBContext(admin);
    return restricted;
  }

  // ── fixtures ───────────────────────────────────────────────────────────────────────────────

  /** A vendor order (copy of the template) with its receipts and the draft invoices built from it. */
  private final class Doc {
    final Order order;
    final String orderLineId;
    private final OrderLine orderLine;

    Doc(Order order, OrderLine orderLine) {
      this.order = order;
      this.orderLine = orderLine;
      this.orderLineId = orderLine.getId();
    }

    /** A receipt line of {@code qty} on this order line, completed, dated {@code days} from now. */
    String addReceipt(BigDecimal qty, int days) throws Exception {
      ShipmentInOutLine templateReceiptLine = OBDal.getInstance().get(ShipmentInOutLine.class,
          templateReceiptLineId);
      ShipmentInOut receipt = (ShipmentInOut) DalUtil.copy(
          templateReceiptLine.getShipmentReceipt(), false);
      receipt.setDocumentNo(marker + "-GR-" + (++sequence));
      receipt.setDocumentStatus("DR");
      receipt.setProcessed(false);
      receipt.setPosted("N");
      receipt.setBusinessPartner(order.getBusinessPartner());
      receipt.setOrganization(OBDal.getInstance().get(Order.class, order.getId()).getOrganization());
      receipt.setSalesOrder(OBDal.getInstance().get(Order.class, order.getId()));
      Date moved = new Date(System.currentTimeMillis() + days * 86_400_000L);
      receipt.setMovementDate(moved);
      receipt.setAccountingDate(moved);
      OBDal.getInstance().save(receipt);
      ShipmentInOutLine line = (ShipmentInOutLine) DalUtil.copy(templateReceiptLine, false);
      line.setShipmentReceipt(receipt);
      line.setOrganization(receipt.getOrganization());
      line.setSalesOrderLine(OBDal.getInstance().get(OrderLine.class, orderLineId));
      line.setProduct(orderLine.getProduct());
      line.setUOM(orderLine.getUOM());
      line.setMovementQuantity(qty);
      OBDal.getInstance().save(line);
      OBDal.getInstance().flush();
      markCompleted("M_InOut", "M_InOut_ID", receipt.getId());
      String id = line.getId();
      OBDal.getInstance().getSession().clear();
      return id;
    }
  }

  private Doc newVendorDocs(String orderedQty) throws Exception {
    return newVendorDocs(orderedQty, null, null);
  }

  /** Same, in another organization of the client (the order, its line, and so its receipts). */
  private Doc newVendorDocsInOrganization(String orderedQty, String orgId) throws Exception {
    orgOverride = orgId;
    try {
      return newVendorDocs(orderedQty, null, null);
    } finally {
      orgOverride = null;
    }
  }

  /**
   * A completed purchase order of {@code orderedQty}. {@code currency} overrides the order's
   * currency and {@code partnerId} its vendor (for another order of the same vendor).
   */
  private Doc newVendorDocs(String orderedQty, Currency currency, String partnerId)
      throws Exception {
    OrderLine templateLine = OBDal.getInstance().get(OrderLine.class, templateLineId);
    Order order = (Order) DalUtil.copy(templateLine.getSalesOrder(), false);
    order.setDocumentNo(marker + "-PO-" + (++sequence));
    order.setDocumentStatus("DR");
    order.setProcessed(false);
    order.setPosted("N");
    if (currency != null) {
      order.setCurrency(currency);
    }
    if (orgOverride != null) {
      order.setOrganization(OBDal.getInstance().get(
          org.openbravo.model.common.enterprise.Organization.class, orgOverride));
    }
    if (partnerId != null) {
      order.setBusinessPartner(
          OBDal.getInstance().get(org.openbravo.model.common.businesspartner.BusinessPartner.class,
              partnerId));
    }
    OBDal.getInstance().save(order);
    OrderLine line = (OrderLine) DalUtil.copy(templateLine, false);
    org.openbravo.model.common.plm.Product product =
        OBDal.getInstance().get(org.openbravo.model.common.plm.Product.class, productId);
    line.setSalesOrder(order);
    line.setOrganization(order.getOrganization());
    line.setProduct(product);
    line.setUOM(product.getUOM());
    line.setOrderedQuantity(new BigDecimal(orderedQty));
    line.setDeliveredQuantity(BigDecimal.ZERO);
    line.setInvoicedQuantity(BigDecimal.ZERO);
    line.setUnitPrice(PRICE);
    line.setLineNetAmount(PRICE.multiply(new BigDecimal(orderedQty)));
    OBDal.getInstance().save(line);
    OBDal.getInstance().flush();
    markCompleted("C_Order", "C_Order_ID", order.getId());
    String orderId = order.getId();
    String lineId = line.getId();
    OBDal.getInstance().getSession().clear();
    return new Doc(OBDal.getInstance().get(Order.class, orderId),
        OBDal.getInstance().get(OrderLine.class, lineId));
  }

  /**
   * A draft purchase invoice for the vendor and currency of the order, with one line of
   * {@code qty} of the order's product and NO link: the state the engine receives.
   */
  private String newDraftInvoice(Doc doc, BigDecimal qty) {
    OBContext.setAdminMode(true);
    try {
      Order order = OBDal.getInstance().get(Order.class, doc.order.getId());
      DocumentType type = (DocumentType) OBDal.getInstance().getSession().createQuery(
          "from DocumentType t where t.client.id = :client and t.documentCategory = 'API' "
              + "and t.salesTransaction = false and t.active = true and t.return = false "
              + "order by t.default desc").setParameter("client", clientId).setMaxResults(1)
          .uniqueResult();
      Invoice invoice = NeoCommercialDocumentFactory.createInvoiceFromOrderHeader(order, type,
          false);
      invoice.setCurrency(order.getCurrency());
      invoice.setDocumentNo(marker + "-INV-" + (++sequence));
      OBDal.getInstance().save(invoice);
      OBDal.getInstance().flush();
      String invoiceId = invoice.getId();
      addInvoiceLine(invoiceId, doc, qty, 10L);
      return invoiceId;
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /** A line copied from an existing purchase invoice line, for the order's product, unlinked. */
  private void addInvoiceLine(String invoiceId, Doc doc, BigDecimal qty, long lineNo) {
    InvoiceLine template = (InvoiceLine) OBDal.getInstance().getSession().createQuery(
        "select il from InvoiceLine il where il.invoice.client.id = :client "
            + "and il.invoice.salesTransaction = false and il.invoice.documentStatus = 'CO' "
            + "and il.product is not null and il.tax is not null order by il.creationDate desc")
        .setParameter("client", clientId).setMaxResults(1).uniqueResult();
    assertNotNull("fixture: the demo client needs a completed purchase invoice with a line",
        template);
    Invoice invoice = OBDal.getInstance().get(Invoice.class, invoiceId);
    OrderLine orderLine = OBDal.getInstance().get(OrderLine.class, doc.orderLineId);
    InvoiceLine line = (InvoiceLine) DalUtil.copy(template, false);
    line.setInvoice(invoice);
    line.setOrganization(invoice.getOrganization());
    line.setLineNo(lineNo);
    line.setProduct(orderLine.getProduct());
    line.setUOM(orderLine.getUOM());
    line.setGoodsShipmentLine(null);
    line.setSalesOrderLine(null);
    line.setInvoicedQuantity(qty);
    line.setUnitPrice(PRICE);
    line.setListPrice(PRICE);
    line.setLineNetAmount(PRICE.multiply(qty));
    line.setTaxableAmount(PRICE.multiply(qty));
    line.setGrossAmount(PRICE.multiply(qty));
    line.setCharge(null);
    OBDal.getInstance().save(line);
    invoice.getInvoiceLineList().add(line);
    OBDal.getInstance().flush();
    OBDal.getInstance().getSession().clear();
  }

  /** Runs the matching on the draft invoice, as the hook does, and flushes the session clean. */
  private PurchaseInvoiceMatchingService.Outcome match(String invoiceId) {
    Invoice invoice = OBDal.getInstance().get(Invoice.class, invoiceId);
    PurchaseInvoiceMatchingService.Outcome outcome = PurchaseInvoiceMatchingService.match(invoice);
    OBDal.getInstance().flush();
    OBDal.getInstance().getSession().clear();
    return outcome;
  }

  /** The standard completion, as the stored procedure on this transaction's own connection. */
  private void postInvoice(String invoiceId) throws Exception {
    execute("UPDATE c_invoice SET docaction = 'CO' WHERE c_invoice_id = ?", invoiceId);
    Connection conn = OBDal.getInstance().getConnection();
    try (PreparedStatement ps = conn.prepareStatement("SELECT c_invoice_post(NULL, ?)")) {
      ps.setString(1, invoiceId);
      ps.execute();
    }
    OBDal.getInstance().getSession().clear();
    assertEquals("the invoice completed", "CO",
        string("SELECT docstatus FROM c_invoice WHERE c_invoice_id = ?", invoiceId));
  }

  /** The lines of the invoice: id, receipt line, order line, quantity, line number. */
  private List<String[]> lines(String invoiceId) throws Exception {
    List<String[]> rows = new ArrayList<>();
    Connection conn = OBDal.getInstance().getConnection();
    try (PreparedStatement ps = conn.prepareStatement("SELECT c_invoiceline_id, m_inoutline_id, "
        + "c_orderline_id, qtyinvoiced, line FROM c_invoiceline WHERE c_invoice_id = ? "
        + "ORDER BY line")) {
      ps.setString(1, invoiceId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(new String[] {rs.getString(1), rs.getString(2), rs.getString(3),
              rs.getBigDecimal(4).toPlainString(), String.valueOf(rs.getLong(5))});
        }
      }
    }
    return rows;
  }

  private static String describe(List<String[]> rows) {
    StringBuilder text = new StringBuilder();
    for (String[] row : rows) {
      text.append(java.util.Arrays.toString(row)).append(';');
    }
    return text.toString();
  }

  /** Marks a copied document completed inside the transaction (it was saved as a draft). */
  private static void markCompleted(String table, String idColumn, String id) throws Exception {
    OBDal.getInstance().flush();
    Connection conn = OBDal.getInstance().getConnection();
    try (PreparedStatement ps = conn.prepareStatement("UPDATE " + table
        + " SET DocStatus = 'CO', DocAction = 'CL', Processed = 'Y' WHERE " + idColumn + " = ?")) {
      ps.setString(1, id);
      assertEquals(1, ps.executeUpdate());
    }
  }

  private static void execute(String sql, String... args) throws Exception {
    Connection conn = OBDal.getInstance().getConnection();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setString(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private static BigDecimal decimal(String sql, String... args) throws Exception {
    Connection conn = OBDal.getInstance().getConnection();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setString(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        assertTrue(rs.next());
        BigDecimal value = rs.getBigDecimal(1);
        return value == null ? BigDecimal.ZERO : value;
      }
    }
  }

  /**
   * Polls, with a deadline, until some other backend waits on a lock it was not granted. Fails fast
   * when the given session finishes meanwhile, because then it never waited. Replaces a fixed sleep:
   * the wait ends as soon as the database reports the blocked session.
   */
  private static boolean waitUntilASessionWaitsOnALock(Future<Long> session) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
    while (System.nanoTime() < deadline) {
      assertFalse("the session finished without ever waiting on a lock", session.isDone());
      if (count("SELECT COUNT(*) FROM pg_locks WHERE NOT granted AND pid <> pg_backend_pid()") > 0) {
        return true;
      }
      try {
        session.get(200, TimeUnit.MILLISECONDS);
      } catch (TimeoutException stillRunning) {
        // expected: the session is still running, poll the lock table again
      }
    }
    return false;
  }

  private static long count(String sql, String... args) throws Exception {
    return decimal(sql, args).longValue();
  }

  private static String string(String sql, String... args) throws Exception {
    Connection conn = OBDal.getInstance().getConnection();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setString(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }
}
