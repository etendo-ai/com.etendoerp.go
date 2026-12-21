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
import java.util.List;
import java.util.Set;

import org.openbravo.model.financialmgmt.tax.TaxRate;

/**
 * The tax a {@link TaxRate} puts on a net, the way core's DB functions apply it — the one place
 * NEO computes it (ETP-6323). A summary tax ({@code IsSummary}, e.g. «21 % − 15 % retención») is
 * never applied by its own {@code Rate}: that column is meaningless on a summary row and the data
 * holds anything in it (0, the VAT rate alone, the net of both). Its child taxes are applied one by
 * one in line order instead — all of them, active or not, as {@code C_INVOICELINETAX_INSERT} /
 * {@code C_ORDERLINETAX_INSERT} loop them — a cascading child on the base plus the taxes before it,
 * and a tax computed on another tax ({@code BaseAmount} TAX / LNATAX) on that tax's amount (the
 * arithmetic of {@code C_GET_TAX_AMT_FROM_NET}; core has no Java counterpart).
 *
 * <p>Used by the pending-invoice amount ({@link OrderInvoicePendingAmount}) and by the line amount
 * derivation and the callout {@code taxRate} ({@link NeoCommercialLinePolicy},
 * {@link LineCalloutTaxRateHelper}). Pure arithmetic over C_Tax metadata: it selects no entity.</p>
 */
final class TaxAmountCalculator {

  private static final BigDecimal HUNDRED = new BigDecimal("100");
  /** {@code C_Tax.BaseAmount} values whose base is (or includes) another tax's amount. */
  private static final Set<String> BASE_ON_TAX = Set.of("TAX", "LNATAX", "TBATAX");
  /** {@code C_Tax.BaseAmount} values whose base starts from the line net. */
  private static final Set<String> BASE_ON_NET = Set.of("LNA", "LNATAX", "TBA", "TBATAX");
  /** Guards a misconfigured cycle of summary parents or tax bases. */
  private static final int MAX_TAX_DEPTH = 10;
  /** Decimals a summary tax's line rate keeps: far below any currency precision. */
  private static final int RATE_SCALE = 10;

  private TaxAmountCalculator() {
  }

  /**
   * The tax {@code tax} puts on {@code base}: a summary tax is the sum of ALL its children in line
   * order, each rounded on its own — never its own rate.
   *
   * @param tax       the tax; {@code null} means none
   * @param base      the (already discounted) taxable base
   * @param precision the currency's standard precision
   * @return the tax amount, at {@code precision}
   * @throws IllegalStateException when summary parents or tax bases nest deeper than
   *     {@value #MAX_TAX_DEPTH} levels (a configuration cycle)
   */
  static BigDecimal taxAmount(TaxRate tax, BigDecimal base, int precision) {
    return taxAmount(tax, base, precision, BigDecimal.ZERO, 0);
  }

  /**
   * The percentage a line's gross adds to its net under {@code tax}: a plain tax's own
   * {@code Rate}, unchanged; a summary tax's children applied on a base of 100 (21 % − 15 % → 6,
   * 0 % − 15 % → −15). It is what the line «Total» ({@code lineGrossAmount} / {@code grossAmount})
   * is derived with on every channel, and what the callout publishes as {@code taxRate} for the
   * client to derive the same figure.
   *
   * @param tax the line tax; {@code null} means none
   * @return the percentage, or {@code null} when {@code tax} is null or a plain tax without a rate
   * @throws IllegalStateException on a configuration cycle, see {@link #taxAmount}
   */
  static BigDecimal lineRate(TaxRate tax) {
    if (tax == null) {
      return null;
    }
    if (!Boolean.TRUE.equals(tax.isSummaryLevel())) {
      return tax.getRate();
    }
    return taxAmount(tax, HUNDRED, RATE_SCALE).stripTrailingZeros();
  }

  private static BigDecimal taxAmount(TaxRate tax, BigDecimal base, int precision,
      BigDecimal accumulated, int depth) {
    if (tax == null) {
      return BigDecimal.ZERO;
    }
    if (depth > MAX_TAX_DEPTH) {
      // A cycle of summary parents or tax bases: no figure is better than a wrong one. The
      // callers leave the amount out on any exception.
      throw new IllegalStateException("Tax nesting too deep: " + tax.getId());
    }
    if (Boolean.TRUE.equals(tax.isSummaryLevel())) {
      BigDecimal sum = BigDecimal.ZERO;
      for (TaxRate child : childrenInLineOrder(tax)) {
        sum = sum.add(taxAmount(child, base, precision, accumulated.add(sum), depth + 1));
      }
      return sum;
    }
    String baseAmount = tax.getBaseAmount();
    // As the DB functions: LNA / LNATAX (and TBA / TBATAX, taken on the line net) start from the
    // line net; anything else — TAX, or no value at all — from 0.
    BigDecimal taxBase = baseAmount != null && BASE_ON_NET.contains(baseAmount) ? base
        : BigDecimal.ZERO;
    if (baseAmount != null && BASE_ON_TAX.contains(baseAmount)) {
      taxBase = taxBase.add(taxAmount(tax.getTaxBase(), base, precision, accumulated, depth + 1));
    }
    if (Boolean.TRUE.equals(tax.isCascade())) {
      taxBase = taxBase.add(accumulated);
    }
    BigDecimal rate = tax.getRate() == null ? BigDecimal.ZERO : tax.getRate();
    return taxBase.multiply(rate).divide(HUNDRED, precision, RoundingMode.HALF_UP);
  }

  /**
   * Every child of {@code parent}, active or not, in line order: {@code C_INVOICELINETAX_INSERT}
   * (and {@code C_ORDERLINETAX_INSERT}) loop {@code WHERE Parent_Tax_ID = p_tax_id ORDER BY Line}
   * with no {@code IsActive} filter, so the invoice applies a deactivated child too.
   */
  private static List<TaxRate> childrenInLineOrder(TaxRate parent) {
    List<TaxRate> children = new ArrayList<>(parent.getFinancialMgmtTaxRateParentTaxRateList());
    children.sort(Comparator.comparing(TaxRate::getLineNo,
        Comparator.nullsLast(Comparator.naturalOrder())));
    return children;
  }
}
