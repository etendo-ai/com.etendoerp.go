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

import static com.etendoerp.go.schemaforge.NeoPrintableCommons.json;
import static com.etendoerp.go.schemaforge.NeoPrintableCommons.number;
import static com.etendoerp.go.schemaforge.NeoPrintableCommons.text;
import static com.etendoerp.go.schemaforge.NeoPrintableCommons.value;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.hibernate.criterion.Restrictions;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBCriteria;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.common.currency.Currency;
import org.openbravo.model.financialmgmt.tax.TaxRate;
import org.openbravo.service.json.JsonConstants;

/**
 * The fiscal data the sales printables share: the customer's tax ID and one totals row per tax
 * (issue #471, ETP-6991). Server-only keys: the browser builders produce neither.
 *
 * <p>Each builder passes its own tax entity to {@link #read}; nothing here names a document. The
 * keys added to the data are {@code customerTaxId} (string or JSON null) and {@code taxRows}, an
 * array of {@code {name, rate, hasRate, isWithholding, isSurcharge, amount}}. The template writes
 * the translated word for a withholding or a surcharge. An empty array makes it print the single
 * aggregated tax row instead.</p>
 *
 * <p><b>A draft's total discount.</b> The header read already discounts {@code grandTotalAmount}
 * ({@code AbstractInvoiceHeaderHandler#applyTotalDiscountToRecord},
 * {@code OrderDraftTotalDiscount}), while the net amount and the stored tax rows are discounted
 * only on Complete ({@link TotalDiscountService}). {@link #putInto} recognises that state from the
 * amounts alone and discounts them for printing, see {@link #applyPendingDiscount}.</p>
 */
final class NeoPrintableTaxes {

  private static final Logger log = LogManager.getLogger(NeoPrintableTaxes.class);

  /** The header's customer tax ID, requested with {@code _extraProperties}. */
  static final String PARTNER_TAX_ID_PROPERTY = "businessPartner.taxID";
  /** The key NEO answers {@link #PARTNER_TAX_ID_PROPERTY} under. */
  static final String PARTNER_TAX_ID_FIELD = "businessPartner$taxID";
  /** The header read parameters of a builder that needs no other extra property. */
  static final Map<String, String> HEADER_PARAMS =
      Map.of(JsonConstants.ADDITIONAL_PROPERTIES_PARAMETER, PARTNER_TAX_ID_PROPERTY);

  /** Tax category first words that name the tax itself; any other category prints the tax name. */
  private static final Set<String> TAX_FAMILIES = Set.of("IVA", "IGIC", "IPSI");
  private static final int DEFAULT_PRECISION = 2;
  private static final String NET_AMOUNT_KEY = "netAmount";
  private static final String GRAND_TOTAL_KEY = "grandTotal";
  private static final String TAX_AMOUNT_KEY = "taxAmount";
  private static final String TOTAL_DISCOUNT_AMT_KEY = "totalDiscountAmt";
  private static final String IS_WITHHOLDING_KEY = "isWithholding";

  private NeoPrintableTaxes() {
  }

  /** One stored tax row of a document. */
  static final class Entry {
    private final String name;
    private final String categoryName;
    private final BigDecimal rate;
    private final BigDecimal base;
    private final BigDecimal amount;
    private final boolean withholding;
    private final boolean surcharge;

    Entry(String name, String categoryName, BigDecimal rate, BigDecimal base, BigDecimal amount,
        boolean withholding, boolean surcharge) {
      this.name = name;
      this.categoryName = categoryName;
      this.rate = orZero(rate);
      this.base = orZero(base);
      this.amount = orZero(amount);
      this.withholding = withholding;
      this.surcharge = surcharge;
    }

    /** A zero row is printed only for a real 0 % or exempt tax: rate 0 with a taxable base. */
    private boolean isLeftover() {
      return amount.signum() == 0 && (rate.signum() != 0 || base.signum() == 0);
    }

    /** This row with its amount multiplied by {@code factor} and rounded. */
    private Entry discounted(BigDecimal factor, int precision) {
      return new Entry(name, categoryName, rate, base,
          amount.multiply(factor).setScale(precision, RoundingMode.HALF_UP), withholding,
          surcharge);
    }

    /** The label parts of the row, without its amount. */
    private JSONObject describe() throws JSONException {
      String family = StringUtils.substringBefore(StringUtils.trimToEmpty(categoryName), " ");
      String label = null;
      BigDecimal printedRate = rate;
      if (withholding) {
        printedRate = rate.abs();
      } else if (!surcharge) {
        if (TAX_FAMILIES.contains(family)) {
          label = family;
        } else {
          label = name;
          printedRate = null;
        }
      }
      JSONObject row = new JSONObject();
      row.put("name", label == null ? JSONObject.NULL : label);
      row.put("rate", printedRate == null ? JSONObject.NULL : json(printedRate.doubleValue()));
      row.put("hasRate", printedRate != null);
      row.put(IS_WITHHOLDING_KEY, withholding);
      row.put("isSurcharge", !withholding && surcharge);
      return row;
    }

    private static BigDecimal orZero(BigDecimal value) {
      return value == null ? BigDecimal.ZERO : value;
    }
  }

  /** A document's stored tax rows, in line order, and its currency precision. */
  static final class Breakdown {
    static final Breakdown NONE = new Breakdown(List.of(), DEFAULT_PRECISION);

    private final List<Entry> entries;
    private final int precision;

    Breakdown(List<Entry> entries, int precision) {
      this.entries = entries;
      this.precision = precision;
    }
  }

  /**
   * Reads a document's active tax rows. The caller has already authorized the document.
   *
   * @param type           the document's tax entity, with {@code tax}, {@code taxableAmount},
   *                       {@code taxAmount} and {@code lineNo}
   * @param parentProperty the property of {@code type} that points to the document
   * @param recordId       the document's id
   * @param header         the document header, for its currency
   * @return the rows and the currency precision
   */
  static <T extends BaseOBObject> Breakdown read(Class<T> type, String parentProperty,
      String recordId, JSONObject header) {
    OBContext.setAdminMode(true);
    try {
      OBCriteria<T> criteria = OBDal.getInstance().createCriteria(type);
      criteria.add(Restrictions.eq(parentProperty + ".id", recordId));
      criteria.addOrderBy("lineNo", true);
      List<Entry> entries = new ArrayList<>();
      for (T row : criteria.list()) {
        TaxRate tax = (TaxRate) row.get("tax");
        entries.add(new Entry(tax.getName(), tax.getTaxCategory().getName(), tax.getRate(),
            (BigDecimal) row.get("taxableAmount"), (BigDecimal) row.get(TAX_AMOUNT_KEY),
            Boolean.TRUE.equals(tax.isWithholdingTax()),
            Boolean.TRUE.equals(tax.isOBSPTIEquivalentCharge())));
      }
      return new Breakdown(entries, precisionOf(text(value(header, "currency"))));
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  private static int precisionOf(String currencyId) {
    Currency currency = StringUtils.isBlank(currencyId) ? null
        : OBDal.getInstance().get(Currency.class, currencyId);
    return currency == null ? DEFAULT_PRECISION : currency.getStandardPrecision().intValue();
  }

  /**
   * Adds {@code customerTaxId} and {@code taxRows} to a printable's data. On a draft with a total
   * discount it also rewrites {@code netAmount}, {@code taxAmount} and {@code totalDiscountAmt}.
   *
   * @param data   the data, already carrying {@code grandTotal}, {@code netAmount} and the
   *               {@code etgoTotalDiscount} percentage
   * @param header the document header, read with {@link #PARTNER_TAX_ID_PROPERTY}
   * @param taxes  the document's tax rows
   * @throws JSONException when the data cannot be written
   */
  static void putInto(JSONObject data, JSONObject header, Breakdown taxes) throws JSONException {
    String taxId = StringUtils.trimToNull(text(value(header, PARTNER_TAX_ID_FIELD)));
    data.put("customerTaxId", taxId == null ? JSONObject.NULL : taxId);
    Breakdown printed = applyPendingDiscount(data, taxes);
    data.put("taxRows", rows(printed,
        number(value(data, GRAND_TOTAL_KEY)) - number(value(data, NET_AMOUNT_KEY))));
  }

  /**
   * Discounts the amounts of a draft whose total discount is not materialized yet. That state is
   * exactly: a discount percentage, net plus tax rows that are not the grand total, and a grand
   * total equal to that sum discounted the way the header read does it
   * ({@link NeoHandlerUtils#roundHalfUp} on the total). A completed document's net plus tax rows is
   * its grand total, so it is never discounted again.
   *
   * <p>Each tax row is discounted and rounded to the currency precision. The grand total stays the
   * one the screen shows, and the net amount is the grand total minus the rows, so a rounding cent
   * lands in the subtotal and every printed column adds up.</p>
   *
   * @return the rows to print; {@code taxes} itself when nothing is pending
   */
  private static Breakdown applyPendingDiscount(JSONObject data, Breakdown taxes)
      throws JSONException {
    double pct = number(value(data, "etgoTotalDiscount"));
    double net = number(value(data, NET_AMOUNT_KEY));
    double grand = number(value(data, GRAND_TOTAL_KEY));
    if (Double.isNaN(pct) || pct <= 0 || !Double.isFinite(net) || !Double.isFinite(grand)) {
      return taxes;
    }
    BigDecimal undiscounted = BigDecimal.valueOf(net).add(sumOf(taxes.entries));
    BigDecimal factor = BigDecimal.ONE.subtract(BigDecimal.valueOf(pct).movePointLeft(2));
    double asRead = NeoHandlerUtils.roundHalfUp(
        undiscounted.doubleValue() * (1.0 - pct / 100.0));
    if (reconciles(undiscounted, grand, taxes.precision) || Double.compare(asRead, grand) != 0) {
      return taxes;
    }
    List<Entry> entries = new ArrayList<>();
    for (Entry entry : taxes.entries) {
      entries.add(entry.discounted(factor, taxes.precision));
    }
    BigDecimal printedNet = BigDecimal.valueOf(grand).subtract(sumOf(entries));
    data.put(NET_AMOUNT_KEY, json(printedNet.doubleValue()));
    data.put(TAX_AMOUNT_KEY, json(sumOf(entries).doubleValue()));
    if (value(data, TOTAL_DISCOUNT_AMT_KEY) != null) {
      data.put(TOTAL_DISCOUNT_AMT_KEY,
          json(printedNet.subtract(BigDecimal.valueOf(net)).doubleValue()));
    }
    return new Breakdown(entries, taxes.precision);
  }

  private static BigDecimal sumOf(List<Entry> entries) {
    BigDecimal sum = BigDecimal.ZERO;
    for (Entry entry : entries) {
      sum = sum.add(entry.amount);
    }
    return sum;
  }

  /**
   * The printed tax rows: leftover zero rows skipped, equal label and rate merged, stored order
   * with withholdings last.
   *
   * @param taxes     the stored rows
   * @param taxAmount the document's grand total minus its net amount
   * @return the rows, empty when there are none or they do not add up to {@code taxAmount}
   * @throws JSONException when a row cannot be written
   */
  static JSONArray rows(Breakdown taxes, double taxAmount) throws JSONException {
    Map<String, JSONObject> merged = new LinkedHashMap<>();
    Map<String, BigDecimal> amounts = new LinkedHashMap<>();
    for (Entry entry : taxes.entries) {
      if (entry.isLeftover()) {
        continue;
      }
      JSONObject row = entry.describe();
      String key = row.toString();
      merged.putIfAbsent(key, row);
      amounts.merge(key, entry.amount, BigDecimal::add);
    }
    if (merged.isEmpty()) {
      return new JSONArray();
    }
    if (!reconciles(sumOf(taxes.entries), taxAmount, taxes.precision)) {
      log.warn("Printable tax rows do not add up to the document taxes; printing one tax row");
      return new JSONArray();
    }
    List<JSONObject> taxRows = new ArrayList<>();
    List<JSONObject> withholdings = new ArrayList<>();
    for (Map.Entry<String, JSONObject> row : merged.entrySet()) {
      JSONObject printed = row.getValue().put("amount", json(amounts.get(row.getKey()).doubleValue()));
      (printed.getBoolean(IS_WITHHOLDING_KEY) ? withholdings : taxRows).add(printed);
    }
    taxRows.addAll(withholdings);
    return new JSONArray(taxRows);
  }

  private static boolean reconciles(BigDecimal sum, double taxAmount, int precision) {
    return Double.isFinite(taxAmount) && sum.setScale(precision, RoundingMode.HALF_UP)
        .compareTo(BigDecimal.valueOf(taxAmount).setScale(precision, RoundingMode.HALF_UP)) == 0;
  }
}
