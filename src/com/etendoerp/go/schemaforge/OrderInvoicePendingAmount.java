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
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.openbravo.model.common.currency.Currency;
import org.openbravo.model.common.order.Order;
import org.openbravo.model.common.order.OrderLine;
import org.openbravo.model.financialmgmt.tax.TaxRate;
import org.openbravo.model.materialmgmt.transaction.ShipmentInOut;
import org.openbravo.model.materialmgmt.transaction.ShipmentInOutLine;

/**
 * The gross amount "Generar factura" WOULD invoice now, for the modal's «X € pendientes de
 * facturar»: on a sales order (ETP-5828) and on a sales goods shipment (ETP-6323). The quantities
 * are always the action's own — the order's
 * {@link ImportOrderLinesIntoInvoiceHandler#shipmentScopedPending}, the shipment's draft-aware
 * pending per line ({@code pendingInvoiceLines}) — net of the draft invoices; no second rule. They
 * are priced the way the generated invoice is:
 *
 * <ol>
 *   <li>line net = quantity × the order line's unit price (its line discount already applied), at
 *   the currency's precision, as the native line copy does;</li>
 *   <li>per tax of the order lines, the order's global discount % taken off that tax's net subtotal
 *   at 2 decimals — exactly how {@link TotalDiscountService#recalculate} builds the invoice's
 *   discount lines at completion;</li>
 *   <li>tax per tax on the discounted base, at the currency's precision, and the total =
 *   discounted bases + taxes. A summary tax ({@code IsSummary}, e.g. «21 % − 24 % retención»)
 *   is never applied by its own rate, which is meaningless (ETP-6323): its active child taxes are
 *   applied one by one in line order, each rounded on its own (one {@code C_InvoiceTax} per child),
 *   a cascading child on the base plus the taxes before it, and a tax computed on another tax
 *   ({@code BaseAmount} TAX / LNATAX) on that tax's amount — the rule of the core function
 *   {@code C_GET_TAX_AMT_FROM_NET}, mirrored by {@link #taxAmount}.</li>
 * </ol>
 *
 * <p>Known limits, all ± rounding or configuration the generated invoice resolves itself: a price
 * list with prices including tax (the invoice derives its net from the gross price, here the net
 * unit price is used), a tax on an alternate base ({@code BaseAmount} TBA / TBATAX, taken here on
 * the line net), a shipment line the native copy would take whole where the pending quantity is
 * smaller, and a shipment invoiced with another Tarifa than its order's (its order-linked lines keep
 * the order line's price). Pure arithmetic in {@link #total}; nothing here selects an entity.</p>
 */
final class OrderInvoicePendingAmount {

  private static final BigDecimal HUNDRED = new BigDecimal("100");
  /** The scale {@link TotalDiscountService} rounds each discount line to. */
  private static final int DISCOUNT_SCALE = 2;
  private static final int DEFAULT_PRECISION = 2;
  /** {@code C_Tax.BaseAmount} values whose base is (or includes) another tax's amount. */
  private static final Set<String> BASE_ON_TAX = Set.of("TAX", "LNATAX", "TBATAX");
  /** {@code C_Tax.BaseAmount} value whose base is ONLY another tax's amount (no line net). */
  private static final String BASE_TAX_ONLY = "TAX";
  /** Guards a misconfigured cycle of summary parents or tax bases. */
  private static final int MAX_TAX_DEPTH = 10;

  /** One invoiceable slice: its net amount and the tax of its order line. */
  record Part(String taxId, BigDecimal net, TaxRate tax) { }

  private OrderInvoicePendingAmount() {
  }

  /**
   * The amount for {@code order} and the per-line quantities the action would invoice.
   *
   * @param order      the sales order
   * @param quantities {@code orderLineId -> quantity}, from {@code shipmentScopedPending}
   * @return the gross amount, at the currency's precision; zero when nothing would be invoiced
   */
  static BigDecimal forOrder(Order order, Map<String, BigDecimal> quantities) {
    int precision = precisionOf(order.getCurrency());
    List<Part> parts = new ArrayList<>();
    for (OrderLine ol : order.getOrderLineList()) {
      BigDecimal quantity = quantities.get(ol.getId());
      if (quantity != null && quantity.signum() != 0) {
        parts.add(partOf(ol, quantity, precision));
      }
    }
    return total(parts, order.getEtgoTotalDiscount(), precision);
  }

  /**
   * The amount "Generar factura" would invoice for a sales shipment (ETP-6323): its lines at the
   * quantity the action takes ({@link MultiDocumentInvoiceSupport#resolveInOutLineQty} over the
   * draft-aware pending map, no explicit {@code lines}), priced at their order line, with the
   * shipment's order's global discount and at the precision of the shipment's own currency — the
   * route {@code CreateDraftInvoiceHandler#createFromShipments} takes for a shipment with an order.
   *
   * @param shipment the completed sales shipment
   * @param pending  {@code shipmentLineId -> pending quantity magnitude}, draft-aware
   * @return the gross amount, or {@code null} when the shipment has no order: the action then
   *     prices its lines from the chosen Tarifa, which is not known here
   */
  static BigDecimal forShipment(ShipmentInOut shipment, Map<String, BigDecimal> pending) {
    Order order = shipment.getSalesOrder();
    if (order == null) {
      return null;
    }
    Currency currency = shipment.getEtgoCurrency() != null ? shipment.getEtgoCurrency()
        : order.getCurrency();
    int precision = precisionOf(currency);
    List<Part> parts = new ArrayList<>();
    for (ShipmentInOutLine sl : shipment.getMaterialMgmtShipmentInOutLineList()) {
      BigDecimal quantity = MultiDocumentInvoiceSupport.resolveInOutLineQty(sl, false, Map.of(),
          pending);
      // A line without an order line is not invoiced on this route
      // (CreateDraftInvoiceHandler#buildShipmentScopedOrderSelection skips it).
      if (quantity != null && sl.getSalesOrderLine() != null) {
        parts.add(partOf(sl.getSalesOrderLine(), quantity, precision));
      }
    }
    return total(parts, order.getEtgoTotalDiscount(), precision);
  }

  private static Part partOf(OrderLine ol, BigDecimal quantity, int precision) {
    BigDecimal price = ol.getUnitPrice() == null ? BigDecimal.ZERO : ol.getUnitPrice();
    TaxRate tax = ol.getTax();
    return new Part(tax == null ? null : tax.getId(),
        quantity.multiply(price).setScale(precision, RoundingMode.HALF_UP), tax);
  }

  /**
   * The arithmetic of the class javadoc over already-priced parts.
   *
   * @param parts       the line nets with their tax
   * @param discountPct the global discount %; {@code null} or not positive means none
   * @param precision   the currency's standard precision
   * @return discounted bases + taxes, at {@code precision}
   */
  static BigDecimal total(List<Part> parts, BigDecimal discountPct, int precision) {
    Map<String, BigDecimal> netByTax = new LinkedHashMap<>();
    Map<String, TaxRate> taxByKey = new LinkedHashMap<>();
    for (Part part : parts) {
      String key = String.valueOf(part.taxId());
      netByTax.merge(key, part.net(), BigDecimal::add);
      if (part.tax() != null) {
        taxByKey.putIfAbsent(key, part.tax());
      }
    }
    boolean discounted = discountPct != null && discountPct.signum() > 0;
    BigDecimal total = BigDecimal.ZERO;
    for (Map.Entry<String, BigDecimal> entry : netByTax.entrySet()) {
      BigDecimal base = entry.getValue();
      if (discounted) {
        base = base.subtract(base.multiply(discountPct)
            .divide(HUNDRED, DISCOUNT_SCALE, RoundingMode.HALF_UP));
      }
      total = total.add(base).add(taxAmount(taxByKey.get(entry.getKey()), base, precision));
    }
    return total.setScale(precision, RoundingMode.HALF_UP);
  }

  /**
   * The tax {@code tax} puts on {@code base}, as the core function {@code C_GET_TAX_AMT_FROM_NET}
   * computes it (core has no Java counterpart; that function is the canonical rule): a summary tax
   * is the sum of its active children in line order, never its own rate.
   *
   * @param tax       the tax; {@code null} means none
   * @param base      the (already discounted) taxable base
   * @param precision the currency's standard precision
   * @return the tax amount, at {@code precision}
   */
  static BigDecimal taxAmount(TaxRate tax, BigDecimal base, int precision) {
    return taxAmount(tax, base, precision, BigDecimal.ZERO, 0);
  }

  private static BigDecimal taxAmount(TaxRate tax, BigDecimal base, int precision,
      BigDecimal accumulated, int depth) {
    if (tax == null || depth > MAX_TAX_DEPTH) {
      return BigDecimal.ZERO;
    }
    if (Boolean.TRUE.equals(tax.isSummaryLevel())) {
      BigDecimal sum = BigDecimal.ZERO;
      for (TaxRate child : activeChildrenInLineOrder(tax)) {
        sum = sum.add(taxAmount(child, base, precision, accumulated.add(sum), depth + 1));
      }
      return sum;
    }
    String baseAmount = tax.getBaseAmount();
    BigDecimal taxBase = BASE_TAX_ONLY.equals(baseAmount) ? BigDecimal.ZERO : base;
    if (baseAmount != null && BASE_ON_TAX.contains(baseAmount)) {
      taxBase = taxBase.add(taxAmount(tax.getTaxBase(), base, precision, accumulated, depth + 1));
    }
    if (Boolean.TRUE.equals(tax.isCascade())) {
      taxBase = taxBase.add(accumulated);
    }
    BigDecimal rate = tax.getRate() == null ? BigDecimal.ZERO : tax.getRate();
    return taxBase.multiply(rate).divide(HUNDRED, precision, RoundingMode.HALF_UP);
  }

  private static List<TaxRate> activeChildrenInLineOrder(TaxRate parent) {
    List<TaxRate> children = new ArrayList<>();
    for (TaxRate child : parent.getFinancialMgmtTaxRateParentTaxRateList()) {
      if (Boolean.TRUE.equals(child.isActive())) {
        children.add(child);
      }
    }
    children.sort(Comparator.comparing(TaxRate::getLineNo,
        Comparator.nullsLast(Comparator.naturalOrder())));
    return children;
  }

  private static int precisionOf(Currency currency) {
    return currency == null || currency.getStandardPrecision() == null ? DEFAULT_PRECISION
        : currency.getStandardPrecision().intValue();
  }
}
