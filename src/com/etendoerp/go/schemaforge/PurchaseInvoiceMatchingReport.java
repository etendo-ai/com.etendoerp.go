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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.service.OBDal;

/**
 * ETP-6520 — what the purchase auto-matching left on a completed invoice, per invoice line, read
 * from the PERSISTED rows ({@code C_InvoiceLine}, {@code M_MatchInv}, {@code M_MatchPO}) and not
 * from the engine's own plan: the same answer on every channel and on a replay
 * ({@code alreadyConfirmed}), whoever linked the lines.
 *
 * <p>Shape, one entry per invoice line, ordered by line number:
 * <pre>
 * { "lineNo": 10, "product": {"id": "...", "name": "..."}, "invoicedQty": 60,
 *   "links": [ {"kind": "receipt"|"order", "documentId": "...", "documentNo": "...", "lineNo": 10, "qty": 60} ],
 *   "unlinkedQty": 0 }
 * </pre>
 * Numbers are JSON numbers. A line with no links has {@code links: []} and {@code unlinkedQty}
 * equal to its {@code invoicedQty}; a line linked to a receipt AND to its order line has two
 * entries in {@code links}, and what is covered is the larger of the two sums. An invoice with no
 * line reports {@code []}. Only lines the engine can match are listed: a stocked item
 * ({@code ProductType = I}) that is not a charge and not the total-discount line, whether the engine
 * or the user linked it. Services, charges, account lines and the discount line are left out.
 */
final class PurchaseInvoiceMatchingReport {

  private static final Logger log = LogManager.getLogger(PurchaseInvoiceMatchingReport.class);

  static final String KIND_RECEIPT = "receipt";
  static final String KIND_ORDER = "order";

  private static final String LINES_SQL = "SELECT il.c_invoiceline_id, il.line, il.m_product_id, "
      + "p.name AS product_name, il.qtyinvoiced FROM c_invoiceline il "
      + "JOIN m_product p ON p.m_product_id = il.m_product_id "
      + "WHERE il.c_invoice_id = ? AND il.isactive = 'Y' AND il.m_product_id <> ? "
      + "AND p.producttype = 'I' AND il.c_charge_id IS NULL "
      + "ORDER BY il.line, il.c_invoiceline_id";

  private static final String RECEIPT_LINKS_SQL = "SELECT mi.c_invoiceline_id, io.m_inout_id AS document_id, io.documentno, "
      + "iol.line, SUM(mi.qty) AS qty FROM m_matchinv mi "
      + "JOIN m_inoutline iol ON iol.m_inoutline_id = mi.m_inoutline_id "
      + "JOIN m_inout io ON io.m_inout_id = iol.m_inout_id "
      + "WHERE mi.isactive = 'Y' AND mi.c_invoiceline_id IN "
      + "(SELECT c_invoiceline_id FROM c_invoiceline WHERE c_invoice_id = ?) "
      + "GROUP BY mi.c_invoiceline_id, iol.m_inoutline_id, io.m_inout_id, io.documentno, iol.line, io.movementdate "
      + "ORDER BY mi.c_invoiceline_id, io.movementdate, io.documentno, iol.line, iol.m_inoutline_id";

  private static final String ORDER_LINKS_SQL = "SELECT mp.c_invoiceline_id, o.c_order_id AS document_id, o.documentno, "
      + "ol.line, SUM(mp.qty) AS qty FROM m_matchpo mp "
      + "JOIN c_orderline ol ON ol.c_orderline_id = mp.c_orderline_id "
      + "JOIN c_order o ON o.c_order_id = ol.c_order_id "
      + "WHERE mp.isactive = 'Y' AND mp.c_invoiceline_id IN "
      + "(SELECT c_invoiceline_id FROM c_invoiceline WHERE c_invoice_id = ?) "
      + "GROUP BY mp.c_invoiceline_id, ol.c_orderline_id, o.c_order_id, o.documentno, ol.line, o.dateordered "
      + "ORDER BY mp.c_invoiceline_id, o.dateordered, o.documentno, ol.line, ol.c_orderline_id";

  private PurchaseInvoiceMatchingReport() {
  }

  /** An invoice line as the report reads it. */
  static final class LineRec {
    final String id;
    final long lineNo;
    final String productId;
    final String productName;
    final BigDecimal quantity;

    LineRec(String id, long lineNo, String productId, String productName, BigDecimal quantity) {
      this.id = id;
      this.lineNo = lineNo;
      this.productId = productId;
      this.productName = productName;
      this.quantity = quantity;
    }
  }

  /** One matched source line of an invoice line. */
  static final class LinkRec {
    final String invoiceLineId;
    final String documentId;
    final String documentNo;
    final long lineNo;
    final BigDecimal quantity;

    LinkRec(String invoiceLineId, String documentId, String documentNo, long lineNo,
        BigDecimal quantity) {
      this.invoiceLineId = invoiceLineId;
      this.documentId = documentId;
      this.documentNo = documentNo;
      this.lineNo = lineNo;
      this.quantity = quantity;
    }
  }

  /**
   * The report of an invoice, read from the database.
   *
   * @param invoiceId the invoice
   * @return one entry per matchable line, by line number; never {@code null}
   * @throws IllegalStateException when the rows cannot be read
   */
  static JSONArray forInvoice(String invoiceId) {
    try {
      Connection conn = OBDal.getInstance().getConnection(false);
      return build(readLines(conn, invoiceId), readLinks(conn, RECEIPT_LINKS_SQL, invoiceId),
          readLinks(conn, ORDER_LINKS_SQL, invoiceId));
    } catch (SQLException | JSONException e) {
      throw new IllegalStateException("Could not read the matching of invoice " + invoiceId, e);
    }
  }

  /**
   * {@link #forInvoice}, never failing and gated by the account's flag
   * ({@link PurchaseInvoiceAutoMatchingFlag}; off answers {@code []}): the report is information
   * about a committed completion, so a failure to read it is logged and answered as an empty report
   * rather than failing the answer.
   */
  static JSONArray forInvoiceOrEmpty(String invoiceId) {
    try {
      // The feature is inert while its flag is off for the account: no result, even for lines a
      // user linked by hand (the Inbox then has nothing to show).
      if (!PurchaseInvoiceAutoMatchingFlag.isEnabled()) {
        return new JSONArray();
      }
      return forInvoice(invoiceId);
    } catch (RuntimeException e) {
      log.warn("[PURCHASE-MATCHING] the report of invoice {} could not be read: {}", invoiceId,
          e.getMessage());
      return new JSONArray();
    }
  }

  /** Assembles the report from the rows; pure. */
  static JSONArray build(List<LineRec> lines, List<LinkRec> receiptLinks,
      List<LinkRec> orderLinks) throws JSONException {
    Map<String, List<LinkRec>> receipts = byLine(receiptLinks);
    Map<String, List<LinkRec>> orders = byLine(orderLinks);
    JSONArray report = new JSONArray();
    for (LineRec line : lines) {
      List<LinkRec> forReceipts = receipts.getOrDefault(line.id, List.of());
      List<LinkRec> forOrders = orders.getOrDefault(line.id, List.of());
      JSONArray links = new JSONArray();
      for (LinkRec link : forReceipts) {
        links.put(link(KIND_RECEIPT, link));
      }
      for (LinkRec link : forOrders) {
        links.put(link(KIND_ORDER, link));
      }
      BigDecimal invoiced = line.quantity == null ? BigDecimal.ZERO : line.quantity;
      BigDecimal covered = sum(forReceipts).max(sum(forOrders));
      BigDecimal unlinked = invoiced.subtract(covered);
      if (unlinked.signum() < 0) {
        unlinked = BigDecimal.ZERO;
      }
      report.put(new JSONObject().put("lineNo", line.lineNo)
          .put("product", new JSONObject().put("id", line.productId).put("name", line.productName))
          .put("invoicedQty", number(invoiced)).put("links", links)
          .put("unlinkedQty", number(unlinked)));
    }
    return report;
  }

  private static JSONObject link(String kind, LinkRec link) throws JSONException {
    return new JSONObject().put("kind", kind).put("documentId", link.documentId)
        .put("documentNo", link.documentNo)
        .put("lineNo", link.lineNo).put("qty", number(link.quantity));
  }

  private static BigDecimal sum(List<LinkRec> links) {
    BigDecimal total = BigDecimal.ZERO;
    for (LinkRec link : links) {
      total = total.add(link.quantity);
    }
    return total;
  }

  private static Map<String, List<LinkRec>> byLine(List<LinkRec> links) {
    Map<String, List<LinkRec>> byLine = new HashMap<>();
    for (LinkRec link : links) {
      byLine.computeIfAbsent(link.invoiceLineId, k -> new ArrayList<>()).add(link);
    }
    return byLine;
  }

  /** A quantity as a JSON number without trailing zeros ({@code 60}, {@code 2.5}). */
  static BigDecimal number(BigDecimal value) {
    BigDecimal stripped = value.stripTrailingZeros();
    return stripped.scale() < 0 ? stripped.setScale(0) : stripped;
  }

  private static List<LineRec> readLines(Connection conn, String invoiceId) throws SQLException {
    List<LineRec> lines = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(LINES_SQL)) {
      ps.setString(1, invoiceId);
      ps.setString(2, TotalDiscountService.DISCOUNT_PRODUCT_ID);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          lines.add(new LineRec(rs.getString("c_invoiceline_id"), rs.getLong("line"),
              rs.getString("m_product_id"), rs.getString("product_name"),
              rs.getBigDecimal("qtyinvoiced")));
        }
      }
    }
    return lines;
  }

  private static List<LinkRec> readLinks(Connection conn, String sql, String invoiceId)
      throws SQLException {
    List<LinkRec> links = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, invoiceId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          links.add(new LinkRec(rs.getString("c_invoiceline_id"), rs.getString("document_id"),
              rs.getString("documentno"), rs.getLong("line"), rs.getBigDecimal("qty")));
        }
      }
    }
    return links;
  }
}
