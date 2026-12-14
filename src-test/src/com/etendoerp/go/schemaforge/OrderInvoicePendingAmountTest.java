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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import org.junit.Test;
import org.openbravo.model.common.currency.Currency;
import org.openbravo.model.common.order.Order;
import org.openbravo.model.common.order.OrderLine;
import org.openbravo.model.financialmgmt.tax.TaxRate;
import org.openbravo.model.materialmgmt.transaction.ShipmentInOut;
import org.openbravo.model.materialmgmt.transaction.ShipmentInOutLine;

/**
 * The amount "Generar factura" would invoice now (ETP-5828): priced like the generated invoice —
 * line net at the currency precision, the global discount % per tax at 2 decimals
 * ({@link TotalDiscountService}), tax per tax on the discounted base.
 *
 * <p>New class: it is the unit test of the new {@link OrderInvoicePendingAmount}; the quantity
 * rule it is fed with is covered where it lives ({@code ImportOrderLinesIntoInvoiceHandlerTest}
 * {@code #shipmentScopedPending_*}) and the annotation in {@code OrderPendingDocsAnnotationTest}.</p>
 *
 * @covers com.etendoerp.go.schemaforge.OrderInvoicePendingAmount
 * @covers com.etendoerp.go.schemaforge.TaxAmountCalculator
 */
public class OrderInvoicePendingAmountTest {

  private static OrderInvoicePendingAmount.Part part(String tax, String net, String rate) {
    return new OrderInvoicePendingAmount.Part(tax, new BigDecimal(net), simpleTax(tax, rate));
  }

  /** A tax on the line net ({@code BaseAmount} LNA, the column's default — never null in the DB). */
  static TaxRate simpleTax(String id, String rate) {
    TaxRate tax = mock(TaxRate.class);
    when(tax.getId()).thenReturn(id);
    when(tax.getRate()).thenReturn(new BigDecimal(rate));
    when(tax.getBaseAmount()).thenReturn("LNA");
    return tax;
  }

  static TaxRate childTax(String id, String rate, long lineNo, boolean cascade) {
    TaxRate tax = simpleTax(id, rate);
    when(tax.getLineNo()).thenReturn(lineNo);
    when(tax.isCascade()).thenReturn(cascade);
    return tax;
  }

  /** A summary tax whose own rate is deliberately wrong: it must never be applied. */
  static TaxRate summaryTax(String id, List<TaxRate> children) {
    TaxRate tax = simpleTax(id, "21");
    when(tax.isSummaryLevel()).thenReturn(true);
    when(tax.getFinancialMgmtTaxRateParentTaxRateList()).thenReturn(children);
    return tax;
  }

  /** «Servicios prestados nacional 21%-24%R»: summary, children +21 % and −24 %, both line 10. */
  private static TaxRate withholdingSummaryTax() {
    TaxRate plus21 = childTax("plus21", "21", 10L, false);
    TaxRate minus24 = childTax("minus24", "-24", 10L, false);
    return summaryTax("svc-21-24", List.of(plus21, minus24));
  }

  /**
   * ETP-6323 repro (Bug 1): the tax of a base under a summary tax is its children's, never the
   * parent's own rate (0, 12 or 21 in the data). 135.00 under 21 % − 24 %: 28.35 − 32.40 = −4.05,
   * where the parent rate gave 0 (the 2.566,37 € the modal showed). A cascading child applies on
   * the base plus the taxes before it, in line order whatever order the list comes in:
   * 10 % → 10.00, then 5 % cascade on 110.00 → 5.50. A simple tax is unchanged: 21 % of 2009.40
   * = 421.974 → 421.97. A tax computed on another tax ({@code BaseAmount}): TAX 10 % takes the
   * referenced 21 % of 100.00 (21.00) as its whole base → 2.10; LNATAX 10 % takes the net plus it,
   * 121.00 → 12.10. Two taxes based on each other are a configuration cycle: no figure, it throws.
   */
  @Test
  public void taxAmount_summaryChildrenInLineOrderAndTaxOnTaxBases() {
    TaxRate cascade5 = childTax("c5", "5", 20L, true);
    TaxRate first10 = childTax("f10", "10", 10L, false);
    TaxRate vat21 = simpleTax("vat21", "21");
    TaxRate onTax10 = taxOnTax("onTax10", "TAX", vat21);
    TaxRate onNetAndTax10 = taxOnTax("onNetAndTax10", "LNATAX", vat21);
    Object[][] cases = {
        // name, tax, base, expected
        { "withholding summary (21 % - 24 %)", withholdingSummaryTax(), "135.00", "-4.05" },
        { "cascading child, listed first", summaryTax("casc", List.of(cascade5, first10)),
            "100.00", "15.50" },
        { "simple tax, as before", simpleTax("s21", "21"), "2009.40", "421.97" },
        { "no tax", null, "10.00", "0" },
        { "BaseAmount TAX: on the referenced tax only", onTax10, "100.00", "2.10" },
        { "BaseAmount LNATAX: on net plus the referenced tax", onNetAndTax10, "100.00", "12.10" },
    };
    for (Object[] c : cases) {
      assertEquals((String) c[0], new BigDecimal((String) c[3]),
          TaxAmountCalculator.taxAmount((TaxRate) c[1], new BigDecimal((String) c[2]), 2));
    }

    TaxRate cycleA = taxOnTax("cycleA", "TAX", null);
    TaxRate cycleB = taxOnTax("cycleB", "TAX", cycleA);
    when(cycleA.getTaxBase()).thenReturn(cycleB);
    try {
      TaxAmountCalculator.taxAmount(cycleA, new BigDecimal("100.00"), 2);
      fail("a nesting cycle gives no figure");
    } catch (IllegalStateException expected) {
      assertTrue(expected.getMessage(), expected.getMessage().startsWith("Tax nesting too deep"));
    }
  }

  /**
   * ETP-6323: {@code lineRate} is the plain tax's own rate, the children's combined rate under a
   * summary tax (21 and -15 give 6, the parent's own 21 ignored), and null when there is none.
   */
  @Test
  public void lineRate_plainSummaryAndMissing() {
    TaxRate noRate = simpleTax("noRate", "0");
    when(noRate.getRate()).thenReturn(null);
    TaxRate summary = summaryTax("w21-15",
        List.of(childTax("vat21", "21", 10L, false), childTax("ret15", "-15", 20L, false)));
    Object[][] cases = {
        // name, tax, expected (null = no rate)
        { "no tax", null, null },
        { "plain tax without a rate", noRate, null },
        { "plain tax keeps its own rate", simpleTax("s21", "21"), "21" },
        { "summary tax: children, not the parent's 21", summary, "6" },
    };
    for (Object[] c : cases) {
      BigDecimal actual = TaxAmountCalculator.lineRate((TaxRate) c[1]);
      if (c[2] == null) {
        assertNull((String) c[0], actual);
      } else {
        assertEquals((String) c[0], 0, new BigDecimal((String) c[2]).compareTo(actual));
      }
    }
  }

  /** ETP-6323: a summary tax whose child nests back on itself is a cycle: {@code lineRate} throws. */
  @Test
  public void lineRate_nestingCycleThrows() {
    TaxRate cycleA = taxOnTax("cycleA", "TAX", null);
    TaxRate cycleB = taxOnTax("cycleB", "TAX", cycleA);
    when(cycleA.getTaxBase()).thenReturn(cycleB);
    TaxRate summary = summaryTax("cyc", List.of(cycleA));
    try {
      TaxAmountCalculator.lineRate(summary);
      fail("a nesting cycle gives no figure");
    } catch (IllegalStateException expected) {
      assertTrue(expected.getMessage(), expected.getMessage().startsWith("Tax nesting too deep"));
    }
  }

  /** A 10 % tax whose {@code BaseAmount} references {@code baseTax}'s amount. */
  private static TaxRate taxOnTax(String id, String baseAmount, TaxRate baseTax) {
    TaxRate tax = simpleTax(id, "10");
    when(tax.getBaseAmount()).thenReturn(baseAmount);
    when(tax.getTaxBase()).thenReturn(baseTax);
    return tax;
  }

  /**
   * ETP-6323 repro (Bug 1), PV1000118: 6 × 300.00 and 6 × 34.90 at 21 %, 3 × 45.00 (50.00 − 10 %)
   * under «21%-24%R». 2009.40 + 421.97 + 135.00 − 4.05 = 2562.32, the order total — not 2566.37.
   */
  @Test
  public void forOrder_summaryWithholdingTaxMatchesTheOrderTotal() {
    TaxRate vat21 = simpleTax("vat21", "21");
    OrderLine monitor = line("l1", "300.00", vat21);
    OrderLine cable = line("l2", "34.90", vat21);
    OrderLine service = line("l3", "45.00", withholdingSummaryTax());
    Order order = order(null, monitor, cable, service);

    assertEquals(new BigDecimal("2562.32"), OrderInvoicePendingAmount.forOrder(order,
        Map.of("l1", new BigDecimal("6"), "l2", new BigDecimal("6"), "l3", new BigDecimal("3"))));
  }

  /**
   * ETP-6323 repro (Bug 2), shipment 1000100 of PV1000118 without the service line: its own two
   * lines, 1800.00 + 209.40 at 21 % = 2431.37 (FV1000292), not the order's 2562.32. Partly
   * invoiced, only the pending quantity counts (2 monitors: 600.00 + 126.00 = 726.00); a line with
   * nothing pending or without an order line adds nothing; no order, no amount.
   */
  @Test
  public void forShipment_pricesTheShipmentsPendingLinesNotTheOrder() {
    TaxRate vat21 = simpleTax("vat21", "21");
    OrderLine monitor = line("l1", "300.00", vat21);
    OrderLine cable = line("l2", "34.90", vat21);
    OrderLine service = line("l3", "45.00", withholdingSummaryTax());
    Order order = order(null, monitor, cable, service);
    ShipmentInOutLine s1 = shipmentLine("s1", "6", monitor);
    ShipmentInOutLine s2 = shipmentLine("s2", "6", cable);
    ShipmentInOutLine noOrderLine = shipmentLine("s3", "4", null);
    ShipmentInOut shipment = mock(ShipmentInOut.class);
    when(shipment.getSalesOrder()).thenReturn(order);
    when(shipment.getMaterialMgmtShipmentInOutLineList())
        .thenReturn(List.of(s1, s2, noOrderLine));

    Object[][] cases = {
        // name, pending per shipment line, expected
        { "nothing invoiced yet", Map.of("s1", new BigDecimal("6"), "s2", new BigDecimal("6"),
            "s3", new BigDecimal("4")), "2431.37" },
        { "partly invoiced", Map.of("s1", new BigDecimal("2")), "726.00" },
        { "fully invoiced", Map.of(), "0.00" },
    };
    for (Object[] c : cases) {
      @SuppressWarnings("unchecked")
      Map<String, BigDecimal> pending = (Map<String, BigDecimal>) c[1];
      assertEquals((String) c[0], new BigDecimal((String) c[2]),
          OrderInvoicePendingAmount.forShipment(shipment, pending));
    }

    ShipmentInOut withoutOrder = mock(ShipmentInOut.class);
    assertNull(OrderInvoicePendingAmount.forShipment(withoutOrder, Map.of()));
  }

  /**
   * Two taxes: 21 % on 10.00 + 20.00 and 10 % on 15.55. No discount: 30.00 + 6.30 + 15.55 + 1.56
   * = 53.41. At 10 %: 30.00 − 3.00 = 27.00 + 5.67, and 15.55 − 1.56 (1.555 rounded, as the
   * discount line) = 13.99 + 1.40 → 48.06. Nothing pending: 0.00.
   */
  @Test
  public void total_discountsPerTaxAtTwoDecimalsThenTaxesTheDiscountedBase() {
    List<OrderInvoicePendingAmount.Part> parts = List.of(part("A", "10.00", "21"),
        part("A", "20.00", "21"), part("B", "15.55", "10"));
    Object[][] cases = {
        // name, parts, discount %, expected
        { "no global discount", parts, null, "53.41" },
        { "a zero discount is none", parts, BigDecimal.ZERO, "53.41" },
        { "10 % global discount", parts, new BigDecimal("10"), "48.06" },
        { "nothing pending", List.of(), new BigDecimal("10"), "0.00" },
    };
    for (Object[] c : cases) {
      @SuppressWarnings("unchecked")
      List<OrderInvoicePendingAmount.Part> given = (List<OrderInvoicePendingAmount.Part>) c[1];
      assertEquals((String) c[0], new BigDecimal((String) c[3]),
          OrderInvoicePendingAmount.total(given, (BigDecimal) c[2], 2));
    }
  }

  /**
   * forOrder prices only the lines the action would invoice (a line absent from the quantities,
   * or at 0, is not counted), at the order line's net unit price and tax, with the order's %:
   * 2 × 9.995 = 19.99, − 2.00 = 17.99, + 3.78 = 21.77. A partial draft or a shipped-only line
   * arrives here as a smaller quantity.
   */
  @Test
  public void forOrder_pricesTheActionsQuantitiesWithTheOrderDiscount() {
    TaxRate tax = mock(TaxRate.class);
    when(tax.getId()).thenReturn("tax-21");
    when(tax.getRate()).thenReturn(new BigDecimal("21"));
    when(tax.getBaseAmount()).thenReturn("LNA");
    OrderLine invoiced = line("l1", "9.995", tax);
    OrderLine notPending = line("l2", "50", tax);
    OrderLine zero = line("l3", "50", tax);
    Currency currency = mock(Currency.class);
    when(currency.getStandardPrecision()).thenReturn(2L);
    Order order = mock(Order.class);
    when(order.getCurrency()).thenReturn(currency);
    when(order.getEtgoTotalDiscount()).thenReturn(new BigDecimal("10"));
    when(order.getOrderLineList()).thenReturn(List.of(invoiced, notPending, zero));

    assertEquals(new BigDecimal("21.77"), OrderInvoicePendingAmount.forOrder(order,
        Map.of("l1", new BigDecimal("2"), "l3", BigDecimal.ZERO)));
    assertEquals("nothing pending", new BigDecimal("0.00"),
        OrderInvoicePendingAmount.forOrder(order, Map.of()));
  }

  private static Order order(BigDecimal discount, OrderLine... lines) {
    Currency currency = mock(Currency.class);
    when(currency.getStandardPrecision()).thenReturn(2L);
    Order order = mock(Order.class);
    when(order.getCurrency()).thenReturn(currency);
    when(order.getEtgoTotalDiscount()).thenReturn(discount);
    when(order.getOrderLineList()).thenReturn(List.of(lines));
    return order;
  }

  private static ShipmentInOutLine shipmentLine(String id, String movementQty, OrderLine ol) {
    ShipmentInOutLine line = mock(ShipmentInOutLine.class);
    when(line.getId()).thenReturn(id);
    when(line.isActive()).thenReturn(true);
    when(line.getMovementQuantity()).thenReturn(new BigDecimal(movementQty));
    when(line.getSalesOrderLine()).thenReturn(ol);
    return line;
  }

  private static OrderLine line(String id, String unitPrice, TaxRate tax) {
    OrderLine line = mock(OrderLine.class);
    when(line.getId()).thenReturn(id);
    when(line.getUnitPrice()).thenReturn(new BigDecimal(unitPrice));
    when(line.getTax()).thenReturn(tax);
    return line;
  }
}
