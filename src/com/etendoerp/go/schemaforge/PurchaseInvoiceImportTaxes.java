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
import java.util.Locale;

import org.apache.commons.lang3.StringUtils;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.common.currency.Currency;
import org.openbravo.model.common.invoice.Invoice;
import org.openbravo.model.common.invoice.InvoiceTax;
import org.openbravo.model.financialmgmt.tax.TaxRate;

/**
 * What an import tax is and what its row amount is, for the import-tax rows ({@code C_InvoiceTax})
 * of a purchase invoice: Classic's import-tax name heuristic and the {@code SL_InvoiceTax_Amt}
 * amount (base x rate). Used by the {@code purchase-invoice/tax} customization
 * ({@link PurchaseInvoiceTaxExtension}, the single binding) and by its tax selector
 * ({@link PurchaseInvoiceImportTaxSelector}). Not a customization itself: no entity is bound here.
 */
final class PurchaseInvoiceImportTaxes {

  private static final String FIELD_TAX = PurchaseInvoiceTaxExtension.FIELD_TAX;
  private static final String FIELD_TAX_AMOUNT = PurchaseInvoiceTaxExtension.FIELD_TAX_AMOUNT;
  private static final String FIELD_TAXABLE_AMOUNT =
      PurchaseInvoiceTaxExtension.FIELD_TAXABLE_AMOUNT;
  private static final BigDecimal HUNDRED = new BigDecimal("100");
  private static final int DIVISION_SCALE = 12;
  private static final int DEFAULT_PRECISION = 2;

  private PurchaseInvoiceImportTaxes() {
  }

  /**
   * Sets {@code taxAmount} to base x rate (Classic's {@code SL_InvoiceTax_Amt}) when the write
   * sets the tax, the base or the amount of a row whose tax is not a compensatory "=0%" one. The
   * tax and the base are the body's when it names them, else the stored row's. Leaves the body
   * alone when either is unknown (the default CRUD path validates a missing base or tax).
   */
  static void applyComputedTaxAmount(Invoice invoice, InvoiceTax existing, JSONObject body)
      throws JSONException {
    if (body == null || !(body.has(FIELD_TAX) || body.has(FIELD_TAXABLE_AMOUNT)
        || body.has(FIELD_TAX_AMOUNT))) {
      return;
    }
    TaxRate tax = taxOf(body, existing);
    BigDecimal base = baseOf(body, existing);
    if (tax == null || base == null || isCompensatoryTaxName(tax.getName())) {
      return;
    }
    body.put(FIELD_TAX_AMOUNT, taxAmountOf(base, tax.getRate(), pricePrecisionOf(invoice)));
  }

  /** base x rate / 100 at {@code scale}, HALF_UP — {@code SL_InvoiceTax_Amt}'s own arithmetic. */
  static BigDecimal taxAmountOf(BigDecimal base, BigDecimal rate, int scale) {
    BigDecimal effectiveRate = rate == null ? BigDecimal.ONE : rate;
    return base.multiply(effectiveRate).divide(HUNDRED, DIVISION_SCALE, RoundingMode.HALF_EVEN)
        .setScale(scale, RoundingMode.HALF_UP);
  }

  /** The invoice currency's price precision, as {@code SL_InvoiceTax_Amt} reads it. */
  private static int pricePrecisionOf(Invoice invoice) {
    Currency currency = invoice.getCurrency();
    Long precision = currency == null ? null : currency.getPricePrecision();
    return precision == null ? DEFAULT_PRECISION : precision.intValue();
  }

  private static TaxRate taxOf(JSONObject body, InvoiceTax existing) {
    if (!body.has(FIELD_TAX)) {
      return existing == null ? null : existing.getTax();
    }
    JSONObject asObject = body.optJSONObject(FIELD_TAX);
    String id = StringUtils.trimToNull(asObject != null ? asObject.optString("id", null)
        : body.optString(FIELD_TAX, null));
    return id == null ? null : OBDal.getInstance().get(TaxRate.class, id);
  }

  private static BigDecimal baseOf(JSONObject body, InvoiceTax existing) {
    if (!body.has(FIELD_TAXABLE_AMOUNT)) {
      return existing == null ? null : existing.getTaxableAmount();
    }
    Object raw = body.opt(FIELD_TAXABLE_AMOUNT);
    if (!isPresent(raw)) {
      return null;
    }
    try {
      return new BigDecimal(String.valueOf(raw).trim());
    } catch (NumberFormatException e) {
      return null; // not a number: the default CRUD path refuses it
    }
  }

  /**
   * Classic's import-tax heuristic (the SPA's {@code isImportTaxName} family): "import" in the
   * name, case- and accent-insensitive. There is no import flag on {@code C_Tax}.
   */
  static boolean isImportTaxName(String name) {
    return normalizeTaxName(name).contains("import");
  }

  /** A compensatory import tax of deferred VAT: an import tax with a "=0%" suffix. */
  static boolean isCompensatoryTaxName(String name) {
    String normalized = normalizeTaxName(name);
    return normalized.contains("import") && StringUtils.deleteWhitespace(normalized).contains("=0%");
  }

  private static String normalizeTaxName(String name) {
    return name == null ? "" : StringUtils.stripAccents(name).toLowerCase(Locale.ROOT);
  }

  private static boolean isPresent(Object value) {
    return value != null && !JSONObject.NULL.equals(value)
        && StringUtils.isNotBlank(String.valueOf(value));
  }
}
