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
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.openbravo.dal.service.OBDal;

import com.etendoerp.go.schemaforge.PurchaseInvoiceMatchingReport.LineRec;
import com.etendoerp.go.schemaforge.PurchaseInvoiceMatchingReport.LinkRec;

/**
 * What the purchase auto-matching left on a completed invoice, per line: the JSON shape, the
 * covered / unlinked arithmetic, the rows each query reads, and that reading it can never fail
 * the answer it is attached to.
 *
 * @covers com.etendoerp.go.schemaforge.PurchaseInvoiceMatchingReport
 */
public class PurchaseInvoiceMatchingReportTest {

  private MockedStatic<OBDal> dalStatic;
  private MockedStatic<PurchaseInvoiceAutoMatchingFlag> flag;
  private OBDal dal;

  @Before
  public void setUp() {
    dal = mock(OBDal.class);
    dalStatic = Mockito.mockStatic(OBDal.class);
    dalStatic.when(OBDal::getInstance).thenReturn(dal);
    // The flag is ON unless a test turns it off.
    flag = Mockito.mockStatic(PurchaseInvoiceAutoMatchingFlag.class);
    flag.when(PurchaseInvoiceAutoMatchingFlag::isEnabled).thenReturn(true);
  }

  @After
  public void tearDown() {
    flag.close();
    dalStatic.close();
  }

  private static BigDecimal q(String value) {
    return new BigDecimal(value);
  }

  private static LineRec line(String id, long lineNo, String product, String qty) {
    return new LineRec(id, lineNo, "PID-" + product, "Product " + product,
        qty == null ? null : q(qty));
  }

  private static LinkRec link(String lineId, String documentNo, long lineNo, String qty) {
    return new LinkRec(lineId, "ID-" + documentNo, documentNo, lineNo, q(qty));
  }

  // ── build ──────────────────────────────────────────────────────────────────────────────────

  @Test
  public void anInvoiceWithNoLineReportsAnEmptyArray() throws Exception {
    JSONArray report = PurchaseInvoiceMatchingReport.build(List.of(), List.of(), List.of());

    assertEquals(0, report.length());
    assertEquals("[]", report.toString());
  }

  @Test
  public void aLineLinkedToAReceiptReportsItsLinkAndNoRemainder() throws Exception {
    JSONArray report = PurchaseInvoiceMatchingReport.build(List.of(line("L1", 10, "A", "60")),
        List.of(link("L1", "ALB-1", 10, "60")), List.of());

    assertEquals(1, report.length());
    JSONObject entry = report.getJSONObject(0);
    assertEquals(10, entry.getInt("lineNo"));
    assertEquals("PID-A", entry.getJSONObject("product").getString("id"));
    assertEquals("Product A", entry.getJSONObject("product").getString("name"));
    assertEquals(60, entry.getInt("invoicedQty"));
    assertEquals(0, entry.getInt("unlinkedQty"));
    JSONArray links = entry.getJSONArray("links");
    assertEquals(1, links.length());
    assertEquals("receipt", links.getJSONObject(0).getString("kind"));
    assertEquals("ALB-1", links.getJSONObject(0).getString("documentNo"));
    assertEquals("ID-ALB-1", links.getJSONObject(0).getString("documentId"));
    assertEquals(10, links.getJSONObject(0).getInt("lineNo"));
    assertEquals(60, links.getJSONObject(0).getInt("qty"));
  }

  @Test
  public void aLineLinkedToAnOrderReportsAnOrderKindLink() throws Exception {
    JSONObject entry = PurchaseInvoiceMatchingReport.build(List.of(line("L1", 10, "A", "50")),
        List.of(), List.of(link("L1", "PED-9", 30, "50"))).getJSONObject(0);

    JSONObject link = entry.getJSONArray("links").getJSONObject(0);
    assertEquals("order", link.getString("kind"));
    assertEquals("PED-9", link.getString("documentNo"));
    assertEquals("ID-PED-9", link.getString("documentId"));
    assertEquals(30, link.getInt("lineNo"));
    assertEquals(0, entry.getInt("unlinkedQty"));
  }

  @Test
  public void aPartiallyCoveredLineReportsTheUnlinkedRemainder() throws Exception {
    JSONObject entry = PurchaseInvoiceMatchingReport.build(List.of(line("L1", 10, "A", "100")),
        List.of(link("L1", "ALB-1", 10, "30"), link("L1", "ALB-2", 10, "20")), List.of())
        .getJSONObject(0);

    assertEquals(2, entry.getJSONArray("links").length());
    assertEquals(50, entry.getInt("unlinkedQty"));
    assertEquals(100, entry.getInt("invoicedQty"));
  }

  @Test
  public void aLineWithNoLinkHasEmptyLinksAndEverythingUnlinked() throws Exception {
    JSONObject entry = PurchaseInvoiceMatchingReport.build(List.of(line("L1", 10, "A", "7")),
        List.of(), List.of()).getJSONObject(0);

    assertEquals(0, entry.getJSONArray("links").length());
    assertEquals(7, entry.getInt("unlinkedQty"));
  }

  @Test
  public void aLineWithBothAReceiptAndItsOrderLinkIsFullyCoveredNotCountedTwice() throws Exception {
    // Receipt line of an order line: a match row on each side, the same 60 units. Unlinked is 0
    // (the larger of the two sums), not -20 and not 40.
    JSONObject entry = PurchaseInvoiceMatchingReport.build(List.of(line("L1", 10, "A", "60")),
        List.of(link("L1", "ALB-1", 10, "60")), List.of(link("L1", "PED-1", 10, "60")))
        .getJSONObject(0);

    assertEquals(2, entry.getJSONArray("links").length());
    assertEquals("receipts first, then orders", "receipt",
        entry.getJSONArray("links").getJSONObject(0).getString("kind"));
    assertEquals("order", entry.getJSONArray("links").getJSONObject(1).getString("kind"));
    assertEquals(0, entry.getInt("unlinkedQty"));
  }

  @Test
  public void theCoveredQuantityIsTheLargerOfTheReceiptSumAndTheOrderSum() throws Exception {
    JSONObject entry = PurchaseInvoiceMatchingReport.build(List.of(line("L1", 10, "A", "100")),
        List.of(link("L1", "ALB-1", 10, "40")),
        List.of(link("L1", "PED-1", 10, "70"))).getJSONObject(0);

    assertEquals(30, entry.getInt("unlinkedQty"));
  }

  @Test
  public void anOverMatchedLineNeverReportsANegativeRemainder() throws Exception {
    JSONObject entry = PurchaseInvoiceMatchingReport.build(List.of(line("L1", 10, "A", "100")),
        List.of(link("L1", "ALB-1", 10, "130")), List.of()).getJSONObject(0);

    assertEquals(0, entry.getInt("unlinkedQty"));
  }

  @Test
  public void aNullQuantityIsReportedAsZero() throws Exception {
    JSONObject entry = PurchaseInvoiceMatchingReport.build(List.of(line("L1", 10, "A", null)),
        List.of(), List.of()).getJSONObject(0);

    assertEquals(0, entry.getInt("invoicedQty"));
    assertEquals(0, entry.getInt("unlinkedQty"));
  }

  @Test
  public void linksAreGroupedByInvoiceLineAndLinesKeepTheOrderGiven() throws Exception {
    JSONArray report = PurchaseInvoiceMatchingReport.build(
        List.of(line("L1", 10, "A", "60"), line("L2", 11, "A", "40")),
        List.of(link("L2", "ALB-2", 10, "40"), link("L1", "ALB-1", 10, "60")), List.of());

    assertEquals(2, report.length());
    assertEquals(10, report.getJSONObject(0).getInt("lineNo"));
    assertEquals("ALB-1",
        report.getJSONObject(0).getJSONArray("links").getJSONObject(0).getString("documentNo"));
    assertEquals(11, report.getJSONObject(1).getInt("lineNo"));
    assertEquals("ALB-2",
        report.getJSONObject(1).getJSONArray("links").getJSONObject(0).getString("documentNo"));
  }

  @Test
  public void aSplitInvoiceReportsEachPieceWithItsOwnReceiptLine() throws Exception {
    // 60 + 40 from two receipt lines of the same receipt.
    JSONArray report = PurchaseInvoiceMatchingReport.build(
        List.of(line("L1", 10, "A", "60"), line("L2", 11, "A", "40")),
        List.of(link("L1", "ALB-1", 10, "60"), link("L2", "ALB-1", 20, "40")), List.of());

    assertEquals(20,
        report.getJSONObject(1).getJSONArray("links").getJSONObject(0).getInt("lineNo"));
    assertEquals(0, report.getJSONObject(0).getInt("unlinkedQty"));
    assertEquals(0, report.getJSONObject(1).getInt("unlinkedQty"));
  }

  // ── numbers are JSON numbers ───────────────────────────────────────────────────────────────

  @Test
  public void quantitiesAreSerialisedAsJsonNumbersWithoutTrailingZeros() throws Exception {
    JSONArray report = PurchaseInvoiceMatchingReport.build(
        List.of(line("L1", 10, "A", "100.000000")),
        List.of(link("L1", "ALB-1", 10, "60.500000")), List.of());

    String json = report.toString();
    assertTrue(json, json.contains("\"invoicedQty\":100,"));
    assertTrue(json, json.contains("\"qty\":60.5"));
    assertTrue(json, json.contains("\"unlinkedQty\":39.5"));
    assertTrue(json, json.contains("\"lineNo\":10"));
    assertTrue("no quoted number: " + json, !json.contains("\"invoicedQty\":\""));
  }

  @Test
  public void numberDropsTrailingZerosAndNeverUsesAnExponent() {
    assertEquals("60", PurchaseInvoiceMatchingReport.number(q("60.000000")).toPlainString());
    assertEquals("2.5", PurchaseInvoiceMatchingReport.number(q("2.50")).toPlainString());
    assertEquals("100", PurchaseInvoiceMatchingReport.number(q("1E+2")).toPlainString());
    assertEquals(0, PurchaseInvoiceMatchingReport.number(q("0.000")).signum());
    assertEquals(0, PurchaseInvoiceMatchingReport.number(q("0.000")).scale());
    assertEquals("1000", PurchaseInvoiceMatchingReport.number(q("1000")).toString());
  }

  // ── reading the database ───────────────────────────────────────────────────────────────────

  /** A canned result set: one row per element, columns read by name. */
  private static ResultSet rows(String[][] data, String... columns) throws SQLException {
    ResultSet rs = mock(ResultSet.class);
    int[] cursor = {-1};
    when(rs.next()).thenAnswer(i -> ++cursor[0] < data.length);
    for (int c = 0; c < columns.length; c++) {
      final int column = c;
      when(rs.getString(columns[c])).thenAnswer(i -> data[cursor[0]][column]);
      when(rs.getLong(columns[c])).thenAnswer(i -> Long.parseLong(data[cursor[0]][column]));
      when(rs.getBigDecimal(columns[c])).thenAnswer(i -> data[cursor[0]][column] == null ? null
          : new BigDecimal(data[cursor[0]][column]));
    }
    return rs;
  }

  private Connection connectionAnswering(ResultSet lines, ResultSet receipts, ResultSet orders,
      PreparedStatement[] captured) throws SQLException {
    Connection conn = mock(Connection.class);
    when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
      String sql = inv.getArgument(0);
      PreparedStatement ps = mock(PreparedStatement.class);
      if (sql.contains("FROM c_invoiceline il")) {
        when(ps.executeQuery()).thenReturn(lines);
        captured[0] = ps;
      } else if (sql.contains("FROM m_matchinv")) {
        when(ps.executeQuery()).thenReturn(receipts);
      } else {
        when(ps.executeQuery()).thenReturn(orders);
      }
      return ps;
    });
    return conn;
  }

  @Test
  public void forInvoiceReadsTheLinesAndBothKindsOfLinkAndLeavesTheDiscountLineOut()
      throws Exception {
    ResultSet lines = rows(new String[][] {{"L1", "10", "PID-A", "Agua", "100"}},
        "c_invoiceline_id", "line", "m_product_id", "product_name", "qtyinvoiced");
    ResultSet receipts = rows(new String[][] {{"L1", "ALB-7", "10", "60"}},
        "c_invoiceline_id", "documentno", "line", "qty");
    ResultSet orders = rows(new String[][] {{"L1", "PED-3", "20", "100"}},
        "c_invoiceline_id", "documentno", "line", "qty");
    PreparedStatement[] linesStatement = new PreparedStatement[1];
    Connection conn = connectionAnswering(lines, receipts, orders, linesStatement);
    when(dal.getConnection(false)).thenReturn(conn);

    JSONArray report = PurchaseInvoiceMatchingReport.forInvoice("INV-1");

    assertEquals(1, report.length());
    JSONObject entry = report.getJSONObject(0);
    assertEquals("Agua", entry.getJSONObject("product").getString("name"));
    assertEquals(100, entry.getInt("invoicedQty"));
    JSONArray links = entry.getJSONArray("links");
    assertEquals("ALB-7", links.getJSONObject(0).getString("documentNo"));
    assertEquals("PED-3", links.getJSONObject(1).getString("documentNo"));
    assertEquals("the larger of 60 and 100 is covered", 0, entry.getInt("unlinkedQty"));
    verify(linesStatement[0]).setString(1, "INV-1");
    verify(linesStatement[0]).setString(2, TotalDiscountService.DISCOUNT_PRODUCT_ID);
  }

  @Test
  public void forInvoiceFailsWithAnIllegalStateWhenTheRowsCannotBeRead() throws Exception {
    Connection conn = mock(Connection.class);
    when(conn.prepareStatement(anyString())).thenThrow(new SQLException("connection reset"));
    when(dal.getConnection(false)).thenReturn(conn);

    try {
      PurchaseInvoiceMatchingReport.forInvoice("INV-1");
      org.junit.Assert.fail("the strict reader reports a read failure");
    } catch (IllegalStateException expected) {
      assertTrue(expected.getMessage(), expected.getMessage().contains("INV-1"));
    }
  }

  @Test
  public void forInvoiceOrEmptyAnswersAnEmptyReportInsteadOfFailing() throws Exception {
    Connection conn = mock(Connection.class);
    when(conn.prepareStatement(anyString())).thenThrow(new SQLException("connection reset"));
    when(dal.getConnection(false)).thenReturn(conn);

    JSONArray report = PurchaseInvoiceMatchingReport.forInvoiceOrEmpty("INV-1");

    assertEquals("[]", report.toString());
  }

  @Test
  public void forInvoiceOrEmptyAlsoSurvivesAnUnexpectedRuntimeFailure() {
    dalStatic.when(OBDal::getInstance).thenThrow(new IllegalStateException("no session"));

    assertEquals(0, PurchaseInvoiceMatchingReport.forInvoiceOrEmpty("INV-1").length());
  }

  @Test
  public void forInvoiceOrEmptyReturnsTheRealReportWhenTheRowsAreReadable() throws Exception {
    ResultSet lines = rows(new String[][] {{"L1", "10", "PID-A", "Agua", "5"}},
        "c_invoiceline_id", "line", "m_product_id", "product_name", "qtyinvoiced");
    ResultSet none = rows(new String[][] {}, "c_invoiceline_id", "documentno", "line", "qty");
    Connection conn = connectionAnswering(lines, none, none, new PreparedStatement[1]);
    when(dal.getConnection(false)).thenReturn(conn);

    JSONArray report = PurchaseInvoiceMatchingReport.forInvoiceOrEmpty("INV-1");

    assertEquals(1, report.length());
    assertEquals(5, report.getJSONObject(0).getInt("unlinkedQty"));
  }

  // ── scope of the lines and the per-account flag ───────────────────────────────────────────

  @Test
  public void theLinesQueryOnlyListsStockedItemsThatAreNotChargesNorTheDiscountLine()
      throws Exception {
    ResultSet none = rows(new String[][] {}, "c_invoiceline_id", "line", "m_product_id",
        "product_name", "qtyinvoiced");
    ResultSet noLinks = rows(new String[][] {}, "c_invoiceline_id", "documentno", "line", "qty");
    Connection conn = mock(Connection.class);
    List<String> statements = new java.util.ArrayList<>();
    when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
      String sql = inv.getArgument(0);
      statements.add(sql);
      PreparedStatement ps = mock(PreparedStatement.class);
      when(ps.executeQuery()).thenReturn(sql.contains("FROM c_invoiceline il") ? none : noLinks);
      return ps;
    });
    when(dal.getConnection(false)).thenReturn(conn);

    PurchaseInvoiceMatchingReport.forInvoice("INV-1");

    String linesSql = statements.stream().filter(sql -> sql.contains("FROM c_invoiceline il"))
        .findFirst().orElseThrow(() -> new AssertionError("the lines query did not run"));
    assertTrue(linesSql, linesSql.contains("p.producttype = 'I'"));
    assertTrue(linesSql, linesSql.contains("il.c_charge_id IS NULL"));
    assertTrue(linesSql, linesSql.contains("il.m_product_id <> ?"));
    assertTrue("the product is joined, not outer-joined: a line without product is not listed",
        linesSql.contains("JOIN m_product p ON p.m_product_id = il.m_product_id")
            && !linesSql.contains("LEFT JOIN"));
    assertTrue("a line the user already linked stays listed: no filter on its links",
        !linesSql.contains("m_inoutline_id") && !linesSql.contains("c_orderline_id"));
  }

  @Test
  public void withTheFlagOffTheReportIsEmptyAndNothingIsRead() {
    flag.when(PurchaseInvoiceAutoMatchingFlag::isEnabled).thenReturn(false);

    JSONArray report = PurchaseInvoiceMatchingReport.forInvoiceOrEmpty("INV-1");

    assertEquals("[]", report.toString());
    Mockito.verifyNoInteractions(dal);
  }

  @Test
  public void withTheFlagOffEvenLinesTheUserLinkedByHandAreNotReported() throws Exception {
    flag.when(PurchaseInvoiceAutoMatchingFlag::isEnabled).thenReturn(false);
    ResultSet lines = rows(new String[][] {{"L1", "10", "PID-A", "Agua", "100"}},
        "c_invoiceline_id", "line", "m_product_id", "product_name", "qtyinvoiced");
    ResultSet receipts = rows(new String[][] {{"L1", "ALB-7", "10", "100"}},
        "c_invoiceline_id", "documentno", "line", "qty");
    ResultSet none = rows(new String[][] {}, "c_invoiceline_id", "documentno", "line", "qty");
    Connection conn = connectionAnswering(lines, receipts, none, new PreparedStatement[1]);
    when(dal.getConnection(false)).thenReturn(conn);

    assertEquals(0, PurchaseInvoiceMatchingReport.forInvoiceOrEmpty("INV-1").length());
  }

  @Test
  public void withTheFlagOnTheLinesAreReadAndTheFlagIsEvaluatedOnce() throws Exception {
    ResultSet lines = rows(new String[][] {{"L1", "10", "PID-A", "Agua", "5"}},
        "c_invoiceline_id", "line", "m_product_id", "product_name", "qtyinvoiced");
    ResultSet none = rows(new String[][] {}, "c_invoiceline_id", "documentno", "line", "qty");
    Connection conn = connectionAnswering(lines, none, none, new PreparedStatement[1]);
    when(dal.getConnection(false)).thenReturn(conn);

    assertEquals(1, PurchaseInvoiceMatchingReport.forInvoiceOrEmpty("INV-1").length());

    flag.verify(PurchaseInvoiceAutoMatchingFlag::isEnabled, Mockito.times(1));
  }

  @Test
  public void aFlagEvaluationThatFailsAnswersAnEmptyReportInsteadOfFailing() {
    flag.when(PurchaseInvoiceAutoMatchingFlag::isEnabled)
        .thenThrow(new IllegalStateException("control plane down"));

    assertEquals("[]", PurchaseInvoiceMatchingReport.forInvoiceOrEmpty("INV-1").toString());
  }

  @Test
  public void theStrictReaderDoesNotConsultTheFlag() throws Exception {
    flag.when(PurchaseInvoiceAutoMatchingFlag::isEnabled).thenReturn(false);
    ResultSet lines = rows(new String[][] {{"L1", "10", "PID-A", "Agua", "5"}},
        "c_invoiceline_id", "line", "m_product_id", "product_name", "qtyinvoiced");
    ResultSet none = rows(new String[][] {}, "c_invoiceline_id", "documentno", "line", "qty");
    Connection conn = connectionAnswering(lines, none, none, new PreparedStatement[1]);
    when(dal.getConnection(false)).thenReturn(conn);

    assertEquals(1, PurchaseInvoiceMatchingReport.forInvoice("INV-1").length());

    flag.verifyNoInteractions();
  }
}
