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

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.dal.core.DalUtil;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.security.OrganizationStructureProvider;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.common.invoice.Invoice;
import org.openbravo.model.common.invoice.InvoiceLine;
import org.openbravo.model.common.order.OrderLine;
import org.openbravo.model.materialmgmt.transaction.ShipmentInOutLine;

import com.etendoerp.go.schemaforge.PurchaseInvoiceMatchingPlanner.Kind;
import com.etendoerp.go.schemaforge.PurchaseInvoiceMatchingPlanner.Ledger;
import com.etendoerp.go.schemaforge.PurchaseInvoiceMatchingPlanner.Line;
import com.etendoerp.go.schemaforge.PurchaseInvoiceMatchingPlanner.LinePlan;
import com.etendoerp.go.schemaforge.PurchaseInvoiceMatchingPlanner.Segment;
import com.etendoerp.go.schemaforge.PurchaseInvoiceMatchingPlanner.Source;

/**
 * ETP-6520 — links the lines of a purchase invoice to the vendor receipt lines and purchase order
 * lines that still have quantity to invoice, right before the invoice is completed
 * ({@link InvoiceCompletionMatchingHook}). Deterministic, no AI, no review: the rules are the
 * ticket's and live in {@link PurchaseInvoiceMatchingPlanner}; this class reads, locks and writes.
 *
 * <p><b>What it writes.</b> Only {@code C_InvoiceLine.M_InOutLine_ID} and
 * {@code C_InvoiceLine.C_OrderLine_ID} (a receipt's own order line, when it has one), and, when a
 * line consumes several sources, the extra invoice lines of the split. The completion
 * ({@code C_INVOICE_POST}) then creates {@code M_MATCHINV} / {@code M_MATCHPO} and moves the
 * invoiced quantities: this class never inserts a match row. A line that already holds either link
 * is never touched, which is also what makes a second run in the same transaction a no-op.
 *
 * <p><b>Candidates.</b> Completed ({@code CO}) receipts and orders of the invoice's vendor, same
 * product, unit and currency (a receipt is compared through its order line, else its own
 * {@code etgoCurrency}), purchase side, not a return and not logistic; in the client of the invoice
 * and in an organization that is BOTH in the natural tree of the invoice's organization and
 * readable by the role. The filter is in the SQL on purpose: the work runs in admin mode, where
 * the DAL filters nothing.
 *
 * <p><b>Concurrency.</b> The candidate lines are locked ({@code FOR NO KEY UPDATE}, receipts then
 * order lines, ids ascending: {@link DocumentLineImport#lockInOutLines} /
 * {@link DocumentLineImport#lockOrderLines}) under a bounded wait ({@code lock_timeout} of
 * {@link #LOCK_WAIT}, transaction-scoped and restored after the locks) and their pending is read
 * again after the lock. A
 * deadlock or a lock timeout while taking the locks is retried once, inside a savepoint (PostgreSQL
 * aborts the whole transaction on such an error, so the retry is only safe where nothing of ours
 * has been written yet: the lock phase). The pending of a line is the EFFECTIVE pending (see
 * {@link PurchaseInvoiceMatchingPlanner}); drafts of other documents do not reserve quantity.
 *
 * <p><b>Failure.</b> An unexpected failure propagates: the callers roll the transaction back
 * ({@link InvoiceCompletionService}). "Nothing to match" is not a failure.
 *
 * <p>Declared limit: the standard completion does not cap over-matching across invoices; these
 * locks serialize this class's own writes only.
 */
class PurchaseInvoiceMatchingService {

  private static final Logger log = LogManager.getLogger(PurchaseInvoiceMatchingService.class);

  /** PostgreSQL SQLSTATE of a deadlock. */
  static final String SQLSTATE_DEADLOCK = "40P01";
  /** PostgreSQL SQLSTATE of a serialization failure. */
  static final String SQLSTATE_SERIALIZATION = "40001";
  /** PostgreSQL SQLSTATE of a lock that could not be acquired (lock timeout / NOWAIT). */
  static final String SQLSTATE_LOCK_NOT_AVAILABLE = "55P03";
  /** How long the lock phase waits for a row lock before giving up (then retried once). */
  static final String LOCK_WAIT = "5s";
  /** How many times the lock phase is tried: the first one plus one retry. */
  static final int LOCK_ATTEMPTS = 2;

  private static final String PRODUCT_TYPE_ITEM = "I";
  private static final String SQL_VARCHAR = "varchar";
  private static final int QUANTITY_SCALE = 6;

  /**
   * A line is NOT splittable (ETP-6520) when: a tax that rounds per line ({@code DocTaxAmount = 'L'})
   * applies to it (its own tax, the member taxes of a summary tax, or any tax row it already holds
   * in {@code C_InvoiceLineTax}: splitting would change the invoice total by cents, because each
   * piece rounds its tax on its own); or it carries rows in {@code C_InvoiceLine_AcctDimension} or
   * {@code C_InvoiceLine_Offer}, which a copy would not follow.
   */
  static final String NOT_SPLITTABLE_SQL = "(EXISTS (SELECT 1 FROM c_tax lt WHERE "
      + "(lt.c_tax_id = il.c_tax_id OR lt.parent_tax_id = il.c_tax_id) AND lt.doctaxamount = 'L') "
      + "OR EXISTS (SELECT 1 FROM c_invoicelinetax ilt JOIN c_tax lt2 ON lt2.c_tax_id = ilt.c_tax_id "
      + "WHERE ilt.c_invoiceline_id = il.c_invoiceline_id AND lt2.doctaxamount = 'L') "
      + "OR EXISTS (SELECT 1 FROM c_invoiceline_acctdimension d "
      + "WHERE d.c_invoiceline_id = il.c_invoiceline_id) "
      + "OR EXISTS (SELECT 1 FROM c_invoiceline_offer o WHERE o.c_invoiceline_id = il.c_invoiceline_id))";

  private static final String LINES_SQL = "SELECT il.c_invoiceline_id, il.line, il.isactive, "
      + "il.m_product_id, p.producttype, il.c_uom_id, il.qtyinvoiced, il.priceactual, "
      + "il.c_charge_id, il.m_inoutline_id, il.c_orderline_id, iol.c_orderline_id AS rcpt_orderline, "
      + NOT_SPLITTABLE_SQL + " AS not_splittable "
      + "FROM c_invoiceline il LEFT JOIN m_product p ON p.m_product_id = il.m_product_id "
      + "LEFT JOIN m_inoutline iol ON iol.m_inoutline_id = il.m_inoutline_id "
      + "WHERE il.c_invoice_id = ? ORDER BY il.line, il.c_invoiceline_id";

  private static final String SORT = " ORDER BY c.sort_date, c.sort_created, c.documentno, c.line, c.id";

  /**
   * Receipt lines that can take quantity: pending is the movement quantity minus what completed
   * invoices matched ({@link InOutInvoiceLinks#matchedQtyByMovementDirectionExpr}); the order
   * line's own pending rides along for the effective pending.
   */
  @SuppressWarnings("java:S2077")
  private static final String RECEIPTS_SQL = "SELECT * FROM (SELECT iol.m_inoutline_id AS id, "
      + "io.documentno AS documentno, iol.line AS line, iol.m_product_id AS product_id, "
      + "iol.c_uom_id AS uom_id, iol.c_orderline_id AS orderline_id, "
      + "ABS(iol.movementqty) - COALESCE("
      + InOutInvoiceLinks.matchedQtyByMovementDirectionExpr("iol.m_inoutline_id", "io.issotrx")
      + ", 0) AS pending, ol.qtyordered - ol.qtyinvoiced AS order_pending, "
      + "ol.priceactual AS price, io.movementdate AS sort_date, io.created AS sort_created "
      + "FROM m_inoutline iol JOIN m_inout io ON io.m_inout_id = iol.m_inout_id "
      + "JOIN c_doctype dt ON dt.c_doctype_id = io.c_doctype_id "
      + "LEFT JOIN c_orderline ol ON ol.c_orderline_id = iol.c_orderline_id "
      + "LEFT JOIN c_order o ON o.c_order_id = ol.c_order_id "
      + "WHERE io.ad_client_id = ? AND io.ad_org_id = ANY(?) AND io.issotrx = 'N' "
      + "AND io.docstatus = 'CO' AND io.isactive = 'Y' AND iol.isactive = 'Y' "
      + "AND COALESCE(io.islogistic, 'N') = 'N' AND COALESCE(dt.isreturn, 'N') = 'N' "
      + "AND io.c_bpartner_id = ? AND iol.m_product_id = ANY(?) AND iol.movementqty > 0 "
      + "AND (CASE WHEN iol.c_orderline_id IS NULL THEN io.em_etgo_currency_id "
      + "ELSE o.c_currency_id END) = ? %s) c "
      + "WHERE c.pending > 0 AND (c.order_pending IS NULL OR c.order_pending > 0)" + SORT;

  /** Order lines that can take quantity: ordered minus invoiced. */
  private static final String ORDERS_SQL = "SELECT * FROM (SELECT ol.c_orderline_id AS id, "
      + "o.documentno AS documentno, ol.line AS line, ol.m_product_id AS product_id, "
      + "ol.c_uom_id AS uom_id, ol.qtyordered - ol.qtyinvoiced AS pending, "
      + "ol.priceactual AS price, o.dateordered AS sort_date, o.created AS sort_created "
      + "FROM c_orderline ol JOIN c_order o ON o.c_order_id = ol.c_order_id "
      + "JOIN c_doctype dt ON dt.c_doctype_id = o.c_doctypetarget_id "
      + "WHERE o.ad_client_id = ? AND o.ad_org_id = ANY(?) AND o.issotrx = 'N' "
      + "AND o.docstatus = 'CO' AND o.isactive = 'Y' AND ol.isactive = 'Y' "
      + "AND COALESCE(dt.isreturn, 'N') = 'N' AND o.c_bpartner_id = ? AND o.c_currency_id = ? "
      + "AND ol.m_product_id = ANY(?) AND ol.c_charge_id IS NULL AND ol.qtyordered > 0 %s) c "
      + "WHERE c.pending > 0" + SORT;

  private static final String ONLY_RECEIPT_IDS = "AND iol.m_inoutline_id = ANY(?)";
  private static final String ONLY_ORDER_IDS = "AND ol.c_orderline_id = ANY(?)";

  /** The facts of the invoice the matching needs (read once from the entity). */
  static final class Header {
    final String invoiceId;
    final String clientId;
    final String orgId;
    final String partnerId;
    final String currencyId;
    final int amountScale;

    Header(String invoiceId, String clientId, String orgId, String partnerId, String currencyId,
        int amountScale) {
      this.invoiceId = invoiceId;
      this.clientId = clientId;
      this.orgId = orgId;
      this.partnerId = partnerId;
      this.currencyId = currencyId;
      this.amountScale = amountScale;
    }
  }

  /** One invoice line as the matching reads it (all lines, active or not, count for numbering). */
  static final class LineRow {
    final String id;
    final long lineNo;
    final boolean active;
    final String productId;
    final String productType;
    final String uomId;
    final BigDecimal quantity;
    final BigDecimal price;
    final String chargeId;
    final String receiptLineId;
    final String orderLineId;
    /** The order line of the linked receipt line, when the line is linked to a receipt. */
    final String receiptOrderLineId;
    /** Whether the line may be split (see {@link #NOT_SPLITTABLE_SQL}). */
    final boolean splittable;

    // One value per column of the line query: a holder type would only repeat these fields.
    @SuppressWarnings("java:S107")
    LineRow(String id, long lineNo, boolean active, String productId, String productType,
        String uomId, BigDecimal quantity, BigDecimal price, String chargeId,
        String receiptLineId, String orderLineId, String receiptOrderLineId) {
      this(id, lineNo, active, productId, productType, uomId, quantity, price, chargeId,
          receiptLineId, orderLineId, receiptOrderLineId, true);
    }

    // One value per column of the line query: a holder type would only repeat these fields.
    @SuppressWarnings("java:S107")
    LineRow(String id, long lineNo, boolean active, String productId, String productType,
        String uomId, BigDecimal quantity, BigDecimal price, String chargeId,
        String receiptLineId, String orderLineId, String receiptOrderLineId,
        boolean splittable) {
      this.id = id;
      this.lineNo = lineNo;
      this.active = active;
      this.productId = productId;
      this.productType = productType;
      this.uomId = uomId;
      this.quantity = quantity;
      this.price = price;
      this.chargeId = chargeId;
      this.receiptLineId = receiptLineId;
      this.orderLineId = orderLineId;
      this.receiptOrderLineId = receiptOrderLineId;
      this.splittable = splittable;
    }

    boolean hasLink() {
      return receiptLineId != null || orderLineId != null;
    }

    /**
     * Whether the line takes part: active, a stocked item with its unit, a positive quantity, not
     * a charge, not the total-discount line, and with no link yet.
     */
    boolean isEligible() {
      return active && productId != null && uomId != null && quantity != null
          && quantity.signum() > 0 && chargeId == null && !hasLink()
          && PRODUCT_TYPE_ITEM.equals(productType)
          && !TotalDiscountService.DISCOUNT_PRODUCT_ID.equals(productId);
    }
  }

  /** The result of one run: what was linked and how many lines the split added. */
  static final class Outcome {
    static final Outcome NONE = new Outcome(0, 0);
    final int linkedLines;
    final int addedLines;

    Outcome(int linkedLines, int addedLines) {
      this.linkedLines = linkedLines;
      this.addedLines = addedLines;
    }
  }

  /** One statement that may fail with a {@link SQLException}. */
  @FunctionalInterface
  interface SqlAction {
    /**
     * Runs the statement.
     *
     * @throws SQLException when the statement fails; the caller decides whether it is retriable
     */
    void run() throws SQLException;
  }

  /**
   * Matches the lines of the invoice. Runs in admin mode (the organization filter is in the
   * queries) and leaves the DAL flushed.
   *
   * @param invoice the draft purchase invoice about to be completed
   * @return what it linked; {@link Outcome#NONE} when there was nothing to match
   */
  static Outcome match(Invoice invoice) {
    return new PurchaseInvoiceMatchingService().run(headerOf(invoice));
  }

  static Header headerOf(Invoice invoice) {
    long precision = invoice.getCurrency() == null || invoice.getCurrency().getStandardPrecision() == null
        ? 2L : invoice.getCurrency().getStandardPrecision();
    return new Header(invoice.getId(), invoice.getClient().getId(),
        invoice.getOrganization().getId(),
        invoice.getBusinessPartner() == null ? null : invoice.getBusinessPartner().getId(),
        invoice.getCurrency() == null ? null : invoice.getCurrency().getId(), (int) precision);
  }

  /** The whole run on a header; see the class description. */
  Outcome run(Header header) {
    if (header.partnerId == null || header.currencyId == null) {
      return Outcome.NONE;
    }
    OBContext.setAdminMode(false);
    try {
      return runInAdminMode(header);
    } catch (SQLException e) {
      throw new IllegalStateException("Purchase invoice matching failed: " + e.getMessage(), e);
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  private Outcome runInAdminMode(Header header) throws SQLException {
    flush();
    List<LineRow> rows = readLines(header.invoiceId);
    Ledger ledger = new Ledger();
    List<LineRow> eligible = eligibleLinesSeedingLedger(rows, ledger);
    if (eligible.isEmpty()) {
      return Outcome.NONE;
    }
    List<String> orgs = candidateOrganizations(header);
    List<String> products = distinctProducts(eligible);
    if (orgs.isEmpty()) {
      return Outcome.NONE;
    }
    // Unlocked read: only to know WHAT to lock. What is planned is read again, after the lock.
    List<Source> firstReceipts = readReceipts(header, orgs, products, null);
    List<Source> firstOrders = readOrders(header, orgs, products, null);
    if (firstReceipts.isEmpty() && firstOrders.isEmpty()) {
      return Outcome.NONE;
    }
    Set<String> receiptIds = idsOf(firstReceipts);
    Set<String> orderIds = idsOf(firstOrders);
    addOrderLinesOfReceipts(orderIds, firstReceipts);
    lock(receiptIds, orderIds);
    List<Source> receipts = readReceipts(header, orgs, products, receiptIds);
    List<Source> orders = readOrders(header, orgs, products, orderIds);
    List<LinePlan> plans = PurchaseInvoiceMatchingPlanner.plan(toLines(eligible), receipts, orders,
        ledger);
    if (plans.isEmpty()) {
      return Outcome.NONE;
    }
    int added = apply(header, rows, plans);
    log.info("[PURCHASE-MATCHING] invoice {}: {} line(s) linked, {} line(s) added by the split",
        header.invoiceId, plans.size(), added);
    return new Outcome(plans.size(), added);
  }

  /**
   * The lines to match, in order. The quantity of every other active line that is already linked is
   * seeded into the ledger, so what it consumed is not offered again.
   */
  private static List<LineRow> eligibleLinesSeedingLedger(List<LineRow> rows, Ledger ledger) {
    List<LineRow> eligible = new ArrayList<>();
    for (LineRow row : rows) {
      if (row.isEligible()) {
        eligible.add(row);
      } else if (row.active && row.hasLink() && row.quantity != null && row.quantity.signum() > 0) {
        ledger.seed(row.receiptLineId,
            row.orderLineId != null ? row.orderLineId : row.receiptOrderLineId, row.quantity);
      }
    }
    return eligible;
  }

  /** Adds the order line each candidate receipt draws on: it is locked together with the rest. */
  private static void addOrderLinesOfReceipts(Set<String> orderIds, List<Source> receipts) {
    for (Source receipt : receipts) {
      if (receipt.orderLineId != null) {
        orderIds.add(receipt.orderLineId);
      }
    }
  }

  // ── Selection ───────────────────────────────────────────────────────────────────────────────

  /**
   * The organizations a candidate may belong to: the natural tree of the invoice's organization
   * intersected with the ones the role can read, in a stable order.
   */
  List<String> candidateOrganizations(Header header) {
    OBContext context = OBContext.getOBContext();
    OrganizationStructureProvider osp = context.getOrganizationStructureProvider(header.clientId);
    Set<String> tree = osp.getNaturalTree(header.orgId);
    Set<String> readable = new HashSet<>(Arrays.asList(context.getReadableOrganizations()));
    List<String> orgs = new ArrayList<>();
    for (String org : new java.util.TreeSet<>(tree)) {
      if (readable.contains(org)) {
        orgs.add(org);
      }
    }
    return orgs;
  }

  private static List<String> distinctProducts(List<LineRow> lines) {
    Set<String> products = new LinkedHashSet<>();
    for (LineRow line : lines) {
      products.add(line.productId);
    }
    return new ArrayList<>(products);
  }

  private static Set<String> idsOf(List<Source> sources) {
    Set<String> ids = new LinkedHashSet<>();
    for (Source source : sources) {
      ids.add(source.id);
    }
    return ids;
  }

  private static List<Line> toLines(List<LineRow> rows) {
    List<Line> lines = new ArrayList<>();
    for (LineRow row : rows) {
      lines.add(new Line(row.id, row.lineNo, row.productId, row.uomId, row.quantity, row.price,
          row.splittable));
    }
    return lines;
  }

  // ── Reads (SQL, seams for the tests) ────────────────────────────────────────────────────────

  void flush() {
    OBDal.getInstance().flush();
  }

  Connection connection() {
    return OBDal.getInstance().getConnection();
  }

  List<LineRow> readLines(String invoiceId) throws SQLException {
    List<LineRow> rows = new ArrayList<>();
    try (PreparedStatement ps = connection().prepareStatement(LINES_SQL)) {
      ps.setString(1, invoiceId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(new LineRow(rs.getString("c_invoiceline_id"), rs.getLong("line"),
              "Y".equals(rs.getString("isactive")), rs.getString("m_product_id"),
              rs.getString("producttype"), rs.getString("c_uom_id"),
              rs.getBigDecimal("qtyinvoiced"), rs.getBigDecimal("priceactual"),
              rs.getString("c_charge_id"), rs.getString("m_inoutline_id"),
              rs.getString("c_orderline_id"), rs.getString("rcpt_orderline"),
              !rs.getBoolean("not_splittable")));
        }
      }
    }
    return rows;
  }

  /** The receipt candidates, oldest first; {@code onlyIds} restricts them (the read after the lock). */
  @SuppressWarnings("java:S2077")
  List<Source> readReceipts(Header header, Collection<String> orgs, Collection<String> products,
      Collection<String> onlyIds) throws SQLException {
    Connection conn = connection();
    String sql = String.format(RECEIPTS_SQL, onlyIds == null ? "" : ONLY_RECEIPT_IDS);
    List<Source> sources = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int i = 1;
      ps.setString(i++, header.clientId);
      ps.setArray(i++, array(conn, orgs));
      ps.setString(i++, header.partnerId);
      ps.setArray(i++, array(conn, products));
      ps.setString(i++, header.currencyId);
      if (onlyIds != null) {
        ps.setArray(i, array(conn, onlyIds));
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          sources.add(new Source(Kind.RECEIPT, rs.getString("id"), rs.getString("documentno"),
              rs.getLong("line"), rs.getString("product_id"), rs.getString("uom_id"),
              rs.getBigDecimal("pending"), rs.getString("orderline_id"),
              rs.getBigDecimal("order_pending"), rs.getBigDecimal("price")));
        }
      }
    }
    return sources;
  }

  /** The order-line candidates, oldest first; {@code onlyIds} restricts them. */
  @SuppressWarnings("java:S2077")
  List<Source> readOrders(Header header, Collection<String> orgs, Collection<String> products,
      Collection<String> onlyIds) throws SQLException {
    Connection conn = connection();
    String sql = String.format(ORDERS_SQL, onlyIds == null ? "" : ONLY_ORDER_IDS);
    List<Source> sources = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int i = 1;
      ps.setString(i++, header.clientId);
      ps.setArray(i++, array(conn, orgs));
      ps.setString(i++, header.partnerId);
      ps.setString(i++, header.currencyId);
      ps.setArray(i++, array(conn, products));
      if (onlyIds != null) {
        ps.setArray(i, array(conn, onlyIds));
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          sources.add(new Source(Kind.ORDER, rs.getString("id"), rs.getString("documentno"),
              rs.getLong("line"), rs.getString("product_id"), rs.getString("uom_id"),
              rs.getBigDecimal("pending"), null, null, rs.getBigDecimal("price")));
        }
      }
    }
    return sources;
  }

  private static java.sql.Array array(Connection conn, Collection<String> values)
      throws SQLException {
    return conn.createArrayOf(SQL_VARCHAR, values.toArray(new String[0]));
  }

  // ── Locks ───────────────────────────────────────────────────────────────────────────────────

  /**
   * Locks the candidate receipt lines and then the order lines, ascending ids
   * ({@code FOR NO KEY UPDATE}), retrying once on a deadlock or a lock timeout.
   */
  void lock(Collection<String> receiptIds, Collection<String> orderIds) throws SQLException {
    Connection conn = connection();
    String previousTimeout = currentLockTimeout(conn);
    runWithRetry(conn, () -> {
      // Set inside the savepoint: a rollback to it reverts the setting along with the locks.
      setLockTimeout(conn, LOCK_WAIT);
      DocumentLineImport.lockInOutLines(receiptIds);
      DocumentLineImport.lockOrderLines(orderIds);
    });
    // Only reached when the locks were taken. On a failure the transaction is rolled back by the
    // caller (SET LOCAL ends with it), so nothing leaks to the rest of the transaction either way.
    setLockTimeout(conn, previousTimeout);
  }

  private static String currentLockTimeout(Connection conn) throws SQLException {
    try (java.sql.Statement st = conn.createStatement();
        java.sql.ResultSet rs = st.executeQuery("SELECT current_setting('lock_timeout')")) {
      return rs.next() ? rs.getString(1) : "0";
    }
  }

  /** {@code SET LOCAL lock_timeout}: transaction-scoped, so it can never outlive the completion. */
  private static void setLockTimeout(Connection conn, String value) throws SQLException {
    try (java.sql.PreparedStatement ps =
        conn.prepareStatement("SELECT set_config('lock_timeout', ?, true)")) {
      ps.setString(1, value);
      try (java.sql.ResultSet rs = ps.executeQuery()) {
        rs.next();
      }
    }
  }

  /**
   * Runs the action inside a savepoint; on a deadlock, serialization failure or lock timeout it
   * rolls back to the savepoint (releasing what the attempt locked, and keeping the transaction
   * usable, which PostgreSQL otherwise aborts) and tries again, up to {@link #LOCK_ATTEMPTS}
   * attempts in all. Any other failure, and the last retriable one, propagates.
   */
  static void runWithRetry(Connection conn, SqlAction action) throws SQLException {
    for (int attempt = 1;; attempt++) {
      Savepoint savepoint = conn.setSavepoint();
      try {
        action.run();
        conn.releaseSavepoint(savepoint);
        return;
      } catch (SQLException e) {
        if (!isRetriable(e) || attempt >= LOCK_ATTEMPTS) {
          throw e;
        }
        log.warn("[PURCHASE-MATCHING] lock attempt {} failed ({}), retrying once", attempt,
            e.getSQLState());
        conn.rollback(savepoint);
      }
    }
  }

  /** Whether the failure (or one of its causes) is a deadlock, serialization or lock-timeout error. */
  static boolean isRetriable(Throwable failure) {
    for (Throwable t = failure; t != null; t = t.getCause()) {
      if (t instanceof SQLException) {
        String state = ((SQLException) t).getSQLState();
        if (SQLSTATE_DEADLOCK.equals(state) || SQLSTATE_SERIALIZATION.equals(state)
            || SQLSTATE_LOCK_NOT_AVAILABLE.equals(state)) {
          return true;
        }
      }
      if (t.getCause() == t) {
        break;
      }
    }
    return false;
  }

  // ── Write (DAL) ─────────────────────────────────────────────────────────────────────────────

  /**
   * Writes the plan: segment 1 stays on the original line, every other piece is a DAL copy of it
   * with the next free line number; amounts are shared by quantity, the last piece taking the exact
   * remainder. Flushes before returning.
   *
   * @return how many lines the split added
   */
  int apply(Header header, List<LineRow> rows, List<LinePlan> plans) {
    Map<String, Integer> extra = new HashMap<>();
    for (LinePlan plan : plans) {
      int pieces = plan.pieces().size();
      if (pieces > 1) {
        extra.put(plan.line.id, pieces - 1);
      }
    }
    List<InvoiceLineSplitSupport.Numbered> numbered = new ArrayList<>();
    for (LineRow row : rows) {
      numbered.add(new InvoiceLineSplitSupport.Numbered(row.id, row.lineNo));
    }
    InvoiceLineSplitSupport.Numbering numbering = InvoiceLineSplitSupport.number(numbered, extra);
    OBDal dal = OBDal.getInstance();
    Invoice invoice = dal.get(Invoice.class, header.invoiceId);
    for (Map.Entry<String, Long> moved : numbering.renumbered.entrySet()) {
      InvoiceLine line = dal.get(InvoiceLine.class, moved.getKey());
      line.setLineNo(moved.getValue());
      dal.save(line);
    }
    int added = 0;
    for (LinePlan plan : plans) {
      added += applyLine(dal, invoice, header, plan, numbering.extras.get(plan.line.id));
    }
    dal.flush();
    return added;
  }

  private int applyLine(OBDal dal, Invoice invoice, Header header, LinePlan plan,
      List<Long> extraNumbers) {
    InvoiceLine original = dal.get(InvoiceLine.class, plan.line.id);
    List<Segment> pieces = plan.pieces();
    List<BigDecimal> quantities = new ArrayList<>();
    for (Segment piece : pieces) {
      quantities.add(piece.quantity);
    }
    BigDecimal total = original.getInvoicedQuantity();
    Map<String, List<BigDecimal>> amounts = new LinkedHashMap<>();
    amounts.put("net", share(original.getLineNetAmount(), quantities, total, header.amountScale));
    amounts.put("taxable", share(original.getTaxableAmount(), quantities, total,
        header.amountScale));
    amounts.put("gross", share(original.getGrossAmount(), quantities, total, header.amountScale));
    amounts.put("order", share(original.getOrderQuantity(), quantities, total, QUANTITY_SCALE));
    amounts.put("operative", share(original.getOperativeQuantity(), quantities, total,
        QUANTITY_SCALE));
    // Copies first, while the original still holds the whole line.
    List<InvoiceLine> targets = new ArrayList<>();
    targets.add(original);
    for (int i = 1; i < pieces.size(); i++) {
      InvoiceLine copy = (InvoiceLine) DalUtil.copy((BaseOBObject) original, false);
      copy.setLineNo(extraNumbers.get(i - 1));
      // The Inbox OCR memory ranks products by how many lines carry a text: a copy must not add
      // N-1 extra votes for the same document line. The original keeps it.
      copy.setOCRSourceText(null);
      targets.add(copy);
    }
    for (int i = 0; i < pieces.size(); i++) {
      InvoiceLine target = targets.get(i);
      Segment piece = pieces.get(i);
      target.setInvoicedQuantity(piece.quantity);
      setIfPresent(amounts.get("net"), i, target::setLineNetAmount);
      setIfPresent(amounts.get("taxable"), i, target::setTaxableAmount);
      setIfPresent(amounts.get("gross"), i, target::setGrossAmount);
      setIfPresent(amounts.get("order"), i, target::setOrderQuantity);
      setIfPresent(amounts.get("operative"), i, target::setOperativeQuantity);
      target.setGoodsShipmentLine(piece.receiptLineId() == null ? null
          : dal.get(ShipmentInOutLine.class, piece.receiptLineId()));
      target.setSalesOrderLine(piece.orderLineId() == null ? null
          : dal.get(OrderLine.class, piece.orderLineId()));
      dal.save(target);
      if (i > 0) {
        invoice.getInvoiceLineList().add(target);
      }
    }
    return pieces.size() - 1;
  }

  private static List<BigDecimal> share(BigDecimal value, List<BigDecimal> quantities,
      BigDecimal total, int scale) {
    return value == null ? null
        : InvoiceLineSplitSupport.shareAmount(value, quantities, total, scale);
  }

  private static void setIfPresent(List<BigDecimal> values, int index,
      java.util.function.Consumer<BigDecimal> setter) {
    if (values != null) {
      setter.accept(values.get(index));
    }
  }
}
