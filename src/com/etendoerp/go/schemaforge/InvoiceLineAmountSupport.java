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
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.IntSupplier;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.service.OBDal;
import org.openbravo.financial.FinancialUtils;
import org.openbravo.model.common.invoice.Invoice;
import org.openbravo.model.common.invoice.InvoiceLine;
import org.openbravo.model.common.plm.Product;
import org.openbravo.model.pricing.pricelist.ProductPrice;

/**
 * Price and amount derivation of a written invoice line, for the customizations that call it
 * explicitly: {@link SalesInvoiceLineHandler} (ETP-5528) and {@link PurchaseInvoiceLineHandler}
 * (ETP-5710).
 *
 * <p><b>Entity knowledge, called explicitly.</b> The keys here are {@code C_InvoiceLine}'s:
 * {@code invoicedQuantity}, {@code unitPrice}, {@code listPrice}, {@code etgoDiscount},
 * {@code lineNetAmount} ({@code LineNetAmt}) and {@code grossAmount} ({@code Line_Gross_Amount}).
 * It is reached only from those customizations (ETP-5415 T12), never from a shared write path, and
 * no entity is selected here by a property-name guard. Value rules shared with the order lines live
 * in {@link LineAmountSupport}; the order-line counterpart of the discount rule is
 * {@link OrderLineDiscountSupport}.
 *
 * <p><b>Why a line needs this at all.</b> Nothing on the server turns quantity, price and discount
 * into the line's amounts: the SPA computes them client side, and {@code etendo_create} /
 * {@code etendo_update} never reach {@code NeoCrudHandler#executePostCreate}, where the REST create
 * gets them. {@code EM_Etgo_Discount} has no callout and no database function reads it. A line an
 * agent wrote therefore persisted {@code LineNetAmt 0} (or the undiscounted amount) and the header
 * totals, the tax rows and the payment plan summed those zeros (ETP-5710).
 *
 * <p><b>The discount rule</b> (the form's own: {@code unitPrice = listPrice × (1 − etgoDiscount /
 * 100)}, {@code computeUnitPriceForPost}). Applied only when the line carries a non-zero discount
 * and no non-zero {@code grossUnitPrice} (an explicit gross price wins, as on order lines). On a
 * <b>create</b>, with {@code L} the list price and {@code U} the unit price in the body:
 * <ul>
 *   <li>{@code U} absent or 0, {@code L} non-zero → {@code U = L × (1 − d/100)};</li>
 *   <li>{@code U == L} (non-zero) → the discount has not been applied to it yet:
 *       {@code U = L × (1 − d/100)}. This is what {@code etendo_create} / {@code etendo_batch}
 *       carry once the shared price injector has written the price list's price;</li>
 *   <li>{@code U != L}, both non-zero → {@code U} is a price the caller chose, and it wins. This
 *       is the SPA's body (it sends the already-discounted {@code U} together with {@code L}), so
 *       the discount is never applied twice;</li>
 *   <li>{@code L} absent or 0, {@code U} non-zero → there is no list price to discount from, so the
 *       price sent is the list price: {@code L = U}, {@code U = U × (1 − d/100)} (10 × 25 at 2 %
 *       → 24.50, net 245.00). An agent that has only a price and a discount to give gets what it
 *       asked for;</li>
 *   <li>both 0 → nothing to discount.</li>
 * </ul>
 * On an <b>update</b> the patch is overlaid on the stored line and the price is re-derived only
 * when the patch itself re-prices the line — it carries {@code etgoDiscount} or {@code listPrice}
 * without a {@code unitPrice} (→ {@code U = L × (1 − d/100)}), or a {@code unitPrice} equal to the
 * non-zero list price. A patch that sends another {@code unitPrice}, or none of these keys, leaves
 * the price alone: the "price is the list price" reading above is create-only, because a stored
 * discounted price with no list price (a legacy line) would otherwise be discounted again by an
 * unrelated edit. The derived price is rounded to 6 decimals, as the SPA does. Accepted edge case:
 * a caller that deliberately sends {@code unitPrice == listPrice} together with a discount gets the
 * discount applied.
 *
 * <p><b>The price is the list price.</b> A line with a price, no discount and no list price gets
 * {@code listPrice = unitPrice} ({@link #alignListPriceWithPrice}): the grid's "Precio" column is
 * {@code listPrice}, and the form stores the price the user typed there. "No list price" is absent
 * or 0 (an explicit {@code listPrice: 0} counts as absent); a non-zero list price the caller sent or
 * the defaults cascade resolved is never overwritten.
 *
 * <p><b>An update without a discount</b> (ETP-5703, "work as the UI does"). The form's "Precio" is
 * {@code listPrice}; {@code unitPrice} is not a form input, and with no discount the SPA always
 * posts {@code unitPrice = listPrice}. So when the line's final discount is 0 (or null) and there is
 * no non-zero {@code grossUnitPrice}, a patch that carries only one of the two prices sets the other
 * to it: {@code unitPrice} alone → {@code listPrice = unitPrice} (MCP {@code {unitPrice: 1.25}} on
 * 3 × 1.50 now stores list 1.25, net 3.75, as editing Precio does); {@code listPrice} alone →
 * {@code unitPrice = listPrice}; {@code etgoDiscount} alone, taken to 0 → {@code unitPrice} = the
 * stored non-zero list price. A patch that sends both prices, or one already equal to the other —
 * every SPA body — is left alone, and so is a {@code unitPrice} equal to the one stored (re-sending
 * the same price is not a re-price, as in the rule above).
 *
 * <p><b>A new net price on a discounted line</b> (ETP-5703). With a final discount {@code d}
 * (0 &lt; d &lt; 100) and a patch carrying {@code unitPrice} but neither {@code listPrice} nor
 * {@code etgoDiscount}, a price that is not (within half a cent) what the stored list price and
 * discount already give keeps the discount and the caller's price, and the list price is worked
 * back: {@code listPrice = unitPrice / (1 − d/100)}, 6 decimals (list 1.50, 10 %,
 * {@code unitPrice 1.25} → list 1.388889, net of 3 units 3.75). The SPA body (exactly the computed
 * price), a 100 % discount, a line with no list price and a price equal to the list price are left
 * as before.
 *
 * <p><b>The amounts.</b> {@link NeoCommercialLinePolicy#injectCommercialAmounts} over the line's
 * final quantity, price, gross price and tax, rounded to the invoice currency's standard precision
 * ({@link NeoCurrencyPrecision}, ETP-5703). {@code lineNetAmount} needs no tax; {@code grossAmount} is written only when the line
 * has one (a REST or batch create reaches its pre-hook before the create cascade resolves it, and
 * {@code executePostCreate} derives the gross afterwards).
 */
final class InvoiceLineAmountSupport {

  private static final Logger log = LogManager.getLogger(InvoiceLineAmountSupport.class);

  static final String FIELD_PRODUCT = "product";
  static final String FIELD_PARENT_ID = "parentId";
  static final String FIELD_INVOICE = "invoice";
  static final String FIELD_INVOICED_QTY = InvoiceLine.PROPERTY_INVOICEDQUANTITY;
  static final String FIELD_UNIT_PRICE = InvoiceLine.PROPERTY_UNITPRICE;
  static final String FIELD_LIST_PRICE = InvoiceLine.PROPERTY_LISTPRICE;
  static final String FIELD_DISCOUNT = InvoiceLine.PROPERTY_ETGODISCOUNT;
  static final String FIELD_GROSS_UNIT_PRICE = InvoiceLine.PROPERTY_GROSSUNITPRICE;
  static final String FIELD_TAX = InvoiceLine.PROPERTY_TAX;
  static final String FIELD_LINE_NET_AMOUNT = InvoiceLine.PROPERTY_LINENETAMOUNT;
  static final String FIELD_GROSS_AMOUNT = InvoiceLine.PROPERTY_GROSSAMOUNT;
  /** {@code C_InvoiceLine.TaxBaseAmt}: the tax base, the net after the discount. */
  static final String FIELD_TAXABLE_AMOUNT = InvoiceLine.PROPERTY_TAXABLEAMOUNT;

  /** The scale of a derived unit price: the one the SPA posts ({@code toFixed(6)}). */
  static final int PRICE_SCALE = 6;

  /** {@code error.code} of the 422 returned for a discount outside 0..100. */
  static final String ERROR_INVALID_DISCOUNT = "invalidLineDiscount";
  static final int MIN_DISCOUNT = 0;
  static final int MAX_DISCOUNT = 100;
  private static final int SC_UNPROCESSABLE = 422;

  private static final String METHOD_POST = "POST";
  private static final String METHOD_PATCH = "PATCH";
  private static final String METHOD_PUT = "PUT";
  private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
  /** Absorbs the SPA's {@code toFixed(6)} float rounding of a computed price. */
  private static final BigDecimal HALF_CENT = new BigDecimal("0.005");

  /** The inputs {@link NeoCommercialLinePolicy#injectCommercialAmounts} reads for an invoice line. */
  private static final List<String> AMOUNT_INPUTS = Arrays.asList(FIELD_INVOICED_QTY,
      FIELD_UNIT_PRICE, FIELD_GROSS_UNIT_PRICE, FIELD_TAX);

  /** A patch that carries none of these cannot change an amount of the line. */
  private static final List<String> AMOUNT_TRIGGERS = Arrays.asList(FIELD_INVOICED_QTY,
      FIELD_UNIT_PRICE, FIELD_LIST_PRICE, FIELD_DISCOUNT, FIELD_GROSS_UNIT_PRICE, FIELD_TAX);

  /** The amounts it derives for one, in the order it derives them (net first, gross from it). */
  static final List<String> AMOUNT_OUTPUTS = Arrays.asList(FIELD_LINE_NET_AMOUNT,
      FIELD_GROSS_AMOUNT);

  /** Every amount derived on an update; a 0 of one in the body is the callout re-fire's. */
  private static final List<String> DERIVED_AMOUNTS = Arrays.asList(FIELD_LINE_NET_AMOUNT,
      FIELD_GROSS_AMOUNT, FIELD_TAXABLE_AMOUNT);

    private InvoiceLineAmountSupport() {
  }

  /**
   * The one call an invoice-line customization makes in its pre-hook: derives on a create
   * ({@link #deriveAmountsOnCreate}) or recalculates on an update ({@link #deriveAmountsOnUpdate}),
   * and does nothing for any other request.
   */
  static NeoResponse deriveAmountsOnWrite(NeoContext ctx) {
    NeoResponse refusal = refuseIfDiscountOutOfRange(ctx);
    if (refusal != null) {
      return refusal;
    }
    deriveAmountsOnCreate(ctx);
    deriveAmountsOnUpdate(ctx);
    completeAmountInputsOnUpdate(ctx);
    return null;
  }

  /**
   * A created line sent without a price takes its product's price in the parent invoice's price
   * list at the invoice date (ETP-5881), the call core makes for a line
   * ({@link FinancialUtils#getProductPrice}) — what the SPA gets from the product callout and REST
   * never ran. A price in the body is never replaced ({@link LinePriceListSupport}). Abstains when
   * the product or invoice cannot be read, the invoice has no price list or its list includes tax
   * (deriving the net side is the callout's job), or the product has no price there. Total: never
   * throws.
   *
   * @param ctx the pre-hook context; its request body is mutated in place
   */
  static void setPriceFromPriceListOnCreate(NeoContext ctx) {
    if (ctx == null || !NeoEndpointType.CRUD.equals(ctx.getEndpointType())
        || !METHOD_POST.equals(ctx.getHttpMethod()) || ctx.getRequestBody() == null) {
      return;
    }
    JSONObject body = ctx.getRequestBody();
    try {
      if (!LinePriceListSupport.hasNoPrice(body, FIELD_UNIT_PRICE)
          || LinePriceListSupport.applyClientListPrice(body, FIELD_UNIT_PRICE, FIELD_LIST_PRICE,
              FIELD_DISCOUNT)) {
        return;
      }
      String productId = body.optString(FIELD_PRODUCT, null);
      String invoiceId = body.optString(FIELD_PARENT_ID, null);
      if (StringUtils.isBlank(invoiceId) || "null".equals(invoiceId)) {
        invoiceId = body.optString(FIELD_INVOICE, null);
      }
      if (StringUtils.isBlank(productId) || StringUtils.isBlank(invoiceId)) {
        return;
      }
      ProductPrice catalog = catalogPrice(OBDal.getInstance().get(Product.class, productId),
          OBDal.getInstance().get(Invoice.class, invoiceId));
      LinePriceListSupport.applyCatalogPrice(body, catalog, FIELD_UNIT_PRICE, FIELD_LIST_PRICE);
    } catch (Exception e) {
      log.warn("[INVOICE-LINE-PRICE] Could not price the line on {} {}: {}", ctx.getSpecName(),
          ctx.getEntityName(), e.getMessage());
    }
  }

  /**
   * ETP-6107: an update that points the line at another product takes that product's price in the
   * invoice's price list, as {@link #setPriceFromPriceListOnCreate} does for a new line. The invoice
   * line's product selector carries no prices, so the product callout the update re-fires
   * ({@code NeoUpdateCalloutRefire}) answers 0 and the line was priced at 0. A price the caller sent
   * is kept as the net and the list price still follows the new product, as in the form when the
   * user picks a product and then types the price. Total: never throws.
   *
   * @param ctx the pre-hook context; its request body is mutated in place
   */
  static void setPriceFromPriceListOnProductChange(NeoContext ctx) {
    if (!isCrudUpdate(ctx) || StringUtils.isBlank(ctx.getRecordId())) {
      return;
    }
    JSONObject body = ctx.getRequestBody();
    try {
      String productId = body.optString(FIELD_PRODUCT, null);
      if (StringUtils.isBlank(productId)) {
        return;
      }
      InvoiceLine line = OBDal.getInstance().get(InvoiceLine.class, ctx.getRecordId());
      if (line != null && changesProduct(body, line)) {
        priceForNewProduct(body, productId, line);
      }
    } catch (Exception e) {
      log.warn("[INVOICE-LINE-PRICE] Could not re-price the line on {} {}: {}",
          ctx.getSpecName(), ctx.getEntityName(), e.getMessage());
    }
  }

  /** Whether {@code body} points the stored line at another product. */
  private static boolean changesProduct(JSONObject body, InvoiceLine line) {
    String productId = body.optString(FIELD_PRODUCT, null);
    return StringUtils.isNotBlank(productId)
        && (line.getProduct() == null || !productId.equals(line.getProduct().getId()));
  }

  private static boolean isCrudUpdate(NeoContext ctx) {
    return ctx != null && NeoEndpointType.CRUD.equals(ctx.getEndpointType())
        && (METHOD_PATCH.equals(ctx.getHttpMethod()) || METHOD_PUT.equals(ctx.getHttpMethod()))
        && ctx.getRequestBody() != null;
  }

  /** {@link #setPriceFromPriceListOnProductChange} once the line is known to change product. */
  private static void priceForNewProduct(JSONObject body, String productId, InvoiceLine line)
      throws JSONException {
    // A sent list price, or the catalog one, is undiscounted unless a discount is sent: the
    // stored discount was the previous product's.
    if (LinePriceListSupport.applyClientListPrice(body, FIELD_UNIT_PRICE, FIELD_LIST_PRICE,
        FIELD_DISCOUNT)) {
      undiscountedUnlessSent(body);
      return;
    }
    ProductPrice catalog = catalogPrice(OBDal.getInstance().get(Product.class, productId),
        line.getInvoice());
    if (LinePriceListSupport.applyCatalogPrice(body, catalog, FIELD_UNIT_PRICE,
        FIELD_LIST_PRICE)) {
      undiscountedUnlessSent(body);
      return;
    }
    if (catalog != null && catalog.getListPrice() != null
        && catalog.getListPrice().signum() > 0
        && LineAmountSupport.isZero(body.opt(FIELD_LIST_PRICE))) {
      body.put(FIELD_LIST_PRICE, catalog.getListPrice());
      discountAgainstNewList(body, catalog.getListPrice());
    }
  }

  private static void undiscountedUnlessSent(JSONObject body) throws JSONException {
    if (!body.has(FIELD_DISCOUNT)) {
      body.put(FIELD_DISCOUNT, BigDecimal.ZERO);
    }
  }

  /**
   * The discount of a net price sent with a new product, as on an order: the gap to the new list
   * price, or none when the price is at or above it. A sent discount is kept.
   */
  private static void discountAgainstNewList(JSONObject body, BigDecimal list)
      throws JSONException {
    BigDecimal unit = LineAmountSupport.decimal(body.opt(FIELD_UNIT_PRICE));
    if (body.has(FIELD_DISCOUNT) || unit == null || unit.signum() < 0) {
      return;
    }
    body.put(FIELD_DISCOUNT, unit.compareTo(list) < 0
        ? list.subtract(unit).multiply(HUNDRED).divide(list, 2, RoundingMode.HALF_UP)
        : BigDecimal.ZERO);
  }

  /**
   * The product's entry in the invoice's price list at the invoice date, or {@code null} when the
   * product or invoice is missing, the invoice has no price list or its list includes tax
   * (deriving the net side is the callout's job).
   */
  private static ProductPrice catalogPrice(Product product, Invoice invoice) {
    if (product == null || invoice == null || invoice.getInvoiceDate() == null
        || invoice.getPriceList() == null
        || Boolean.TRUE.equals(invoice.getPriceList().isPriceIncludesTax())) {
      return null;
    }
    return FinancialUtils.getProductPrice(product, invoice.getInvoiceDate(),
        Boolean.TRUE.equals(invoice.isSalesTransaction()), invoice.getPriceList(), false);
  }

  /**
   * Refuses a create or update whose body carries an {@code etgoDiscount} outside
   * [{@value #MIN_DISCOUNT}, {@value #MAX_DISCOUNT}]: above 100 the derived price would be negative
   * and below 0 it would act as a markup. The SPA caps the field; REST and MCP did not. 0 and 100
   * are valid (100 gives a price of 0); an absent or null discount is left alone.
   *
   * @return a 422 with {@code error.code = invalidLineDiscount}, or {@code null} to proceed
   */
  static NeoResponse refuseIfDiscountOutOfRange(NeoContext ctx) {
    if (ctx == null || !NeoEndpointType.CRUD.equals(ctx.getEndpointType())) {
      return null;
    }
    String method = ctx.getHttpMethod();
    boolean write = METHOD_POST.equals(method) || METHOD_PATCH.equals(method)
        || METHOD_PUT.equals(method);
    JSONObject body = ctx.getRequestBody();
    if (!write || body == null) {
      return null;
    }
    BigDecimal discount = LineAmountSupport.decimal(body.opt(FIELD_DISCOUNT));
    if (discount == null || (discount.signum() >= 0 && discount.compareTo(HUNDRED) <= 0)) {
      return null;
    }
    return invalidDiscount();
  }

  private static NeoResponse invalidDiscount() {
    String message = "The line discount must be between 0 and 100 (percent).";
    try {
      JSONObject error = new JSONObject();
      error.put("status", SC_UNPROCESSABLE);
      error.put("code", ERROR_INVALID_DISCOUNT);
      error.put("message", message);
      return NeoResponse.error(SC_UNPROCESSABLE, new JSONObject().put("error", error));
    } catch (JSONException e) {
      return NeoResponse.error(SC_UNPROCESSABLE, message);
    }
  }

  /**
   * Applies the discount rule and derives {@code lineNetAmount} and {@code grossAmount} on every
   * create of an invoice line, calling {@link NeoCommercialLinePolicy#injectCommercialAmounts}
   * explicitly (T12) over the line's quantity, price, gross price and tax.
   *
   * <p><b>Why here.</b> {@code etendo_create} is a separate pipeline from the REST create path and
   * never reaches {@code NeoCrudHandler#executePostCreate}, where every other channel gets these
   * amounts. Without this a line an agent created persisted {@code LineNetAmt = 0} and
   * {@code Line_Gross_Amount = 0} (Fernet at 18, qty 10, 21 %: {@code etendo_batch} 180 / 217.8,
   * {@code etendo_create} 0 / 0). The fix lives in these customizations, not in the shared MCP path,
   * so no other entity changes.
   *
   * <p><b>Sees the server-resolved price.</b> On {@code etendo_create} and {@code etendo_batch} the
   * shared price injector has already written {@code unitPrice} / {@code listPrice} from the
   * parent's price list when this pre-hook runs (it runs after {@code injectIfMissing} in both
   * {@code handleCreate} and {@code preprocessBatchOperation}), so a line created with only a
   * product and a quantity is priced here too.
   *
   * <p><b>Never overwrites the caller.</b> Each amount is written only when
   * {@link LineAmountSupport#isStaleAmount} judges the body's value server-derived — absent, zero,
   * or already equal (at 2 decimals) to what the policy derives, or, when a discount changed the
   * price, to what it derives from the price BEFORE the discount (the amount the defaults cascade
   * computed from the undiscounted price) — and only when the derived value is non-zero, so a line
   * without a price or quantity is left for the rest of the pipeline. The derivation reads a view
   * that carries only the inputs, never the body's amounts: a stale non-zero amount would otherwise
   * read as the caller's.
   *
   * <p><b>No double computation.</b> {@code executePostCreate} runs the same function over the same
   * inputs afterwards on the REST and batch channels and writes the same values, so the pre-hook's
   * write changes nothing there.
   *
   * <p><b>Typed values.</b> The amounts are written as {@link BigDecimal}, the DAL type of both
   * columns, rounded to the invoice currency's standard precision ({@link NeoCurrencyPrecision},
   * ETP-5703), exactly what {@code etendo_batch} persists for the same line.
   *
   * <p>Total: never throws.
   *
   * @param ctx the pre-hook context; its request body is mutated in place
   */
  static void deriveAmountsOnCreate(NeoContext ctx) {
    if (ctx == null || !NeoEndpointType.CRUD.equals(ctx.getEndpointType())
        || !METHOD_POST.equals(ctx.getHttpMethod())) {
      return;
    }
    JSONObject body = ctx.getRequestBody();
    if (body == null) {
      return;
    }
    try {
      IntSupplier scale = NeoCurrencyPrecision.forWrite(ctx.getAdTab(), body, null);
      alignListPriceWithPrice(body, body, true, null);
      JSONObject undiscounted = amountsOf(amountInputs(body), scale);
      boolean discounted = applyDiscount(body, body, true, null);
      JSONObject derived = amountsOf(amountInputs(body), scale);
      zeroGrossFollowsZeroNet(derived);
      boolean withGross = hasTax(body);
      for (String out : AMOUNT_OUTPUTS) {
        if (!FIELD_GROSS_AMOUNT.equals(out) || withGross) {
          writeIfStale(body, out, derived.opt(out), discounted ? undiscounted.opt(out) : null,
              discounted, scale);
        }
      }
      writeTaxableAmount(body, netToStore(body, derived), scale);
    } catch (Exception e) {
      log.warn("[INVOICE-LINE-AMOUNTS] Could not derive the line amounts on {} {}: {}",
          ctx.getSpecName(), ctx.getEntityName(), e.getMessage());
    }
  }

  /**
   * Recalculates the line on a PATCH / PUT that changes something its amounts depend on — quantity,
   * price, list price, discount, gross price or tax — over the stored line overlaid with the patch
   * (the same shape as {@code OrderLineDiscountSupport.updateFormState}), and writes back the
   * price (see the class javadoc for when it is re-derived) and the amounts the caller did not
   * send. A sparse update reaches no derivation that sees the whole line, so without this a line
   * whose quantity was patched from 10 to 20 kept the amount of 10 and the header total stayed
   * where it was (ETP-5710).
   *
   * <p>An amount the patch carries is the caller's and is kept, unless it is 0: on MCP the callout
   * re-fire runs before this pre-hook, and the product callout's chained {@code SL_Invoice_Amt}
   * publishes a net and tax base of 0 (the selector carries no price), which stored a product
   * change at net 0 (ETP-6477). As on order lines ({@code dropZeroGrossOnUpdate}, ETP-6107), a 0
   * amount on an update is server-derived and is derived again. The tax base is not an amount the
   * caller chooses: it always follows the net stored (ETP-6481), as REST does.
   *
   * <p>A patch with none of the inputs, a line that cannot be read or a request that is not a CRUD
   * update is left untouched. Total: never throws.
   *
   * @param ctx the pre-hook context; its request body is mutated in place
   */
  static void deriveAmountsOnUpdate(NeoContext ctx) {
    if (!isCrudUpdate(ctx) || StringUtils.isBlank(ctx.getRecordId())) {
      return;
    }
    JSONObject body = ctx.getRequestBody();
    if (AMOUNT_TRIGGERS.stream().noneMatch(body::has)) {
      return;
    }
    try {
      InvoiceLine line = OBDal.getInstance().get(InvoiceLine.class, ctx.getRecordId());
      if (line == null) {
        return;
      }
      JSONObject state = storedInputs(line);
      IntSupplier scale = NeoCurrencyPrecision.forWrite(ctx.getAdTab(), body, ctx.getRecordId());
      JSONObject sent = new JSONObject(body.toString());
      for (String amount : DERIVED_AMOUNTS) {
        if (sent.has(amount) && LineAmountSupport.isZero(sent.opt(amount))) {
          sent.remove(amount);
        }
      }
      BigDecimal storedUnit = LineAmountSupport.decimal(state.opt(FIELD_UNIT_PRICE));
      overlay(state, body);
      alignListPriceWithPrice(body, state, false, storedUnit);
      if (applyDiscount(body, state, false, storedUnit)) {
        state.put(FIELD_UNIT_PRICE, body.get(FIELD_UNIT_PRICE));
      }
      JSONObject derived = amountsOf(amountInputs(state), scale);
      zeroGrossFollowsZeroNet(derived);
      for (String out : AMOUNT_OUTPUTS) {
        BigDecimal value = LineAmountSupport.decimal(derived.opt(out));
        if (value != null && !sent.has(out)) {
          body.put(out, value.setScale(scale.getAsInt(), RoundingMode.HALF_UP));
        }
      }
      writeTaxableAmount(body, netToStore(body, derived), scale);
    } catch (Exception | LinkageError e) {
      log.warn("[INVOICE-LINE-AMOUNTS] Could not recalculate the line {} on {} {}: {}",
          ctx.getRecordId(), ctx.getSpecName(), ctx.getEntityName(), e.getMessage());
    }
  }

  /**
   * Carries into an update's body the stored amount inputs it lacks — quantity, price, gross price
   * and tax — so the derivation that runs after the pre-hook sees the line it saves (ETP-6477, the
   * invoice-line counterpart of {@code OrderLineDiscountSupport.completeAmountInputsOnUpdate}).
   * Runs after {@link #deriveAmountsOnUpdate}, whose price is the body's and is kept.
   *
   * <p>On REST {@code filterWriteRequest} drops the amounts {@link #deriveAmountsOnUpdate} wrote,
   * and {@code NeoCommercialLinePolicy#injectCommercialAmounts} derives them again over the body:
   * {@code {invoicedQuantity: 3}} on 2 × 0.83 had no price there and stored net 0 with the old
   * gross; a new price, discount or tax had no quantity and left both amounts as they were.
   * Writing the stored values back changes nothing in the line, and the callout re-fire ignores a
   * value equal to the stored one.
   *
   * <p>On a product change only the quantity is carried: the stored price and tax are the previous
   * product's, and the re-fire brings the new tax (as {@code StoredLine.carryQuantityInto},
   * ETP-6107), even when the patch carries no amount input. A price in the body makes the stored
   * gross price stale, so it is not carried then. Any other patch, a line that cannot be read or a
   * request that is not a CRUD update is left untouched. Total: never throws.
   *
   * @param ctx the pre-hook context; its request body is mutated in place
   */
  static void completeAmountInputsOnUpdate(NeoContext ctx) {
    if (!isCrudUpdate(ctx) || StringUtils.isBlank(ctx.getRecordId())) {
      return;
    }
    JSONObject body = ctx.getRequestBody();
    boolean changesInput = AMOUNT_TRIGGERS.stream().anyMatch(body::has);
    if (!changesInput && !body.has(FIELD_PRODUCT)) {
      return;
    }
    try {
      InvoiceLine line = OBDal.getInstance().get(InvoiceLine.class, ctx.getRecordId());
      if (line == null) {
        return;
      }
      boolean changesProduct = changesProduct(body, line);
      if (!changesProduct && !changesInput) {
        return;
      }
      JSONObject stored = storedInputs(line);
      List<String> inputs = changesProduct ? Collections.singletonList(FIELD_INVOICED_QTY)
          : AMOUNT_INPUTS;
      boolean hasUnitPrice = body.has(FIELD_UNIT_PRICE);
      for (String input : inputs) {
        boolean staleGrossPrice = hasUnitPrice && FIELD_GROSS_UNIT_PRICE.equals(input);
        if (!staleGrossPrice && !body.has(input) && stored.has(input)) {
          body.put(input, stored.get(input));
        }
      }
    } catch (Exception e) {
      log.warn("[INVOICE-LINE-AMOUNTS] Could not complete the amount inputs of {} on {} {}: {}",
          ctx.getRecordId(), ctx.getSpecName(), ctx.getEntityName(), e.getMessage());
    }
  }

  /**
   * The discount rule of the class javadoc: rewrites {@code unitPrice} in {@code patch} (and, on a
   * create that had no list price, {@code listPrice}) when the line's discount is not reflected in
   * its price yet. On an update of a line without a discount it aligns the two prices instead
   * ({@link #alignUndiscountedPrice}).
   *
   * @param patch  the request body; mutated in place
   * @param state  the line as it will be stored — {@code patch} itself on a create, the stored line
   *               overlaid with the patch on an update
   * @param create whether this is a create
   * @param storedUnit the price the line had before the patch ({@code null} on a create or when it
   *               had none)
   * @return {@code true} when {@code unitPrice} was rewritten
   */
  static boolean applyDiscount(JSONObject patch, JSONObject state, boolean create,
      BigDecimal storedUnit) throws JSONException {
    if (!LineAmountSupport.isZero(state.opt(FIELD_GROSS_UNIT_PRICE))) {
      return false;
    }
    BigDecimal discount = LineAmountSupport.decimal(state.opt(FIELD_DISCOUNT));
    if (discount == null || discount.signum() == 0) {
      return !create && alignUndiscountedPrice(patch, state, storedUnit);
    }
    BigDecimal list = nonZero(state.opt(FIELD_LIST_PRICE));
    BigDecimal unit = nonZero(state.opt(FIELD_UNIT_PRICE));
    if (!create && backDeriveListPrice(patch, state, discount, list, unit)) {
      return false;
    }
    BigDecimal base = create ? createBase(patch, list, unit) : updateBase(patch, list, unit);
    if (base == null) {
      return false;
    }
    BigDecimal factor = HUNDRED.subtract(discount);
    patch.put(FIELD_UNIT_PRICE, base.multiply(factor).divide(HUNDRED, PRICE_SCALE,
        RoundingMode.HALF_UP));
    return true;
  }

  /**
   * The update rule of a line without a discount (ETP-5703): the form's "Precio" is
   * {@code listPrice}, and with no discount the SPA always posts {@code unitPrice = listPrice}
   * ({@code computeUnitPriceForPost}), so the two are the same price. A patch that sends only one
   * of them sets the other to it:
   * <ul>
   *   <li>{@code unitPrice} without {@code listPrice} → {@code listPrice = unitPrice} (0 included,
   *       as the form saves a Precio of 0);</li>
   *   <li>{@code listPrice} without {@code unitPrice} → {@code unitPrice = listPrice};</li>
   *   <li>{@code etgoDiscount} alone (taken to 0) → {@code unitPrice} = the stored non-zero list
   *       price; a legacy line with no list price keeps its price.</li>
   * </ul>
   * A patch that sends both, or one already equal to the other (every SPA body), is left alone; so
   * is a {@code unitPrice} equal to {@code storedUnit} — re-sending the same price is not a
   * re-price, the rule of {@link #alignListPriceWithPrice} (a legacy line with list 100 / price 90
   * keeps its list price on {@code {unitPrice: 90}}).
   *
   * @param storedUnit the price the line had before the patch, or {@code null}
   * @return {@code true} when {@code unitPrice} was rewritten
   */
  private static boolean alignUndiscountedPrice(JSONObject patch, JSONObject state,
      BigDecimal storedUnit) throws JSONException {
    boolean sentUnit = patch.has(FIELD_UNIT_PRICE) && !patch.isNull(FIELD_UNIT_PRICE);
    boolean sentList = patch.has(FIELD_LIST_PRICE) && !patch.isNull(FIELD_LIST_PRICE);
    BigDecimal unit = LineAmountSupport.decimal(state.opt(FIELD_UNIT_PRICE));
    if (sentUnit && !sentList) {
      if (unit != null && !sameValue(unit, storedUnit)
          && !sameValue(unit, state.opt(FIELD_LIST_PRICE))) {
        patch.put(FIELD_LIST_PRICE, unit);
        state.put(FIELD_LIST_PRICE, unit);
      }
      return false;
    }
    if (sentUnit || !(sentList || patch.has(FIELD_DISCOUNT))) {
      return false;
    }
    BigDecimal list = sentList ? LineAmountSupport.decimal(state.opt(FIELD_LIST_PRICE))
        : nonZero(state.opt(FIELD_LIST_PRICE));
    if (list == null || sameValue(list, state.opt(FIELD_UNIT_PRICE))) {
      return false;
    }
    patch.put(FIELD_UNIT_PRICE, list);
    return true;
  }

  /**
   * The update rule of a line WITH a discount whose patch sends a new net price (ETP-5703): a
   * {@code unitPrice} with no {@code listPrice} and no {@code etgoDiscount} key keeps the discount
   * and the caller's price, and the list price is worked back from them:
   * {@code listPrice = unitPrice / (1 − d/100)}, rounded to {@value #PRICE_SCALE} decimals
   * (list 1.50, 10 %, {@code unitPrice 1.25} → list 1.388889, net of 3 units 3.75).
   *
   * <p>Left alone (as before): a price within half a cent of what the stored list price and
   * discount already give — the SPA's body, which sends exactly that computed price (the tolerance
   * of {@code OrderLineBodyRules.shouldDeriveDiscountFromPrice}); a price equal to the list
   * price (the discount rule applies it); a 100 % discount (nothing to work back from); a line with
   * no list price, or a price of 0.
   *
   * @return {@code true} when {@code listPrice} was back-derived
   */
  private static boolean backDeriveListPrice(JSONObject patch, JSONObject state,
      BigDecimal discount, BigDecimal list, BigDecimal unit) throws JSONException {
    boolean sentUnit = patch.has(FIELD_UNIT_PRICE) && !patch.isNull(FIELD_UNIT_PRICE);
    if (!sentUnit || patch.has(FIELD_LIST_PRICE) || patch.has(FIELD_DISCOUNT) || list == null
        || unit == null || unit.compareTo(list) == 0 || discount.compareTo(HUNDRED) >= 0) {
      return false;
    }
    BigDecimal factor = HUNDRED.subtract(discount);
    BigDecimal current = list.multiply(factor).divide(HUNDRED, PRICE_SCALE, RoundingMode.HALF_UP);
    if (unit.subtract(current).abs().compareTo(HALF_CENT) < 0) {
      return false;
    }
    BigDecimal derived = unit.multiply(HUNDRED).divide(factor, PRICE_SCALE, RoundingMode.HALF_UP);
    patch.put(FIELD_LIST_PRICE, derived);
    state.put(FIELD_LIST_PRICE, derived);
    return true;
  }

  private static boolean sameValue(BigDecimal value, Object other) {
    BigDecimal decimal = LineAmountSupport.decimal(other);
    return decimal != null && decimal.compareTo(value) == 0;
  }

  /**
   * The price is the list price when the line has no list price and no discount (ETP-5710
   * follow-up): sets {@code listPrice = unitPrice} in {@code patch}.
   *
   * <p>The grid's "Precio" column is {@code listPrice}, and the form edits it and derives
   * {@code unitPrice} from it, so a form-created line at 50 stores {@code listPrice 50}. An agent
   * that sent only {@code unitPrice 50} left {@code listPrice 0} — {@code McpLinePriceInjector}
   * abstains when the price is not the product's standard one — so the amounts were right (100 /
   * 121.00) and the grid showed 0,00. A list price the caller sent, or one the defaults cascade
   * resolved (non-zero), is never overwritten, and a line with a discount follows the discount rule
   * ({@link #applyDiscount}) instead. An explicit gross price leaves the line alone, as the
   * discount rule does. "No list price" means <b>absent or 0</b>: an explicit {@code listPrice: 0}
   * is read as absent (a list price of 0 is never a price the form would store for a priced line)
   * and is replaced by the price.
   *
   * <p>On an <b>update</b> it only applies when the patch itself carries a non-null
   * {@code unitPrice} that DIFFERS from the stored one and no non-zero {@code listPrice}: re-sending
   * the same price changes nothing (a legacy or copied line with list 100 / price 90 keeps its list
   * price on {@code {unitPrice:90}}, as the form only touches it when "Precio" is edited). The form
   * has no "edit the unit price" —
   * the user edits "Precio" ({@code listPrice}) and the unit price is derived from it — so repricing
   * a line with no discount moves the list price with it, whatever list price it had stored (a line
   * created at 50 / list 50 and repriced to 60 ends at 60 / list 60). A patch that does not
   * re-price the line never invents a list price, and a line with a discount (stored or sent) keeps
   * the discount rule above. Lines already stored with {@code listPrice 0} are not repaired by
   * this; they change only when their price is edited.
   *
   * @param patch  the request body; mutated in place
   * @param state  the line as it will be stored ({@code patch} itself on a create); also receives
   *               the list price when it is written
   * @param create whether this is a create
   * @param storedUnit the price the line had before the patch ({@code null} on a create or when it
   *               had none): on an update the price must DIFFER from it to count as a re-price
   * @return {@code true} when {@code listPrice} was written
   */
  static boolean alignListPriceWithPrice(JSONObject patch, JSONObject state, boolean create,
      BigDecimal storedUnit) throws JSONException {
    // Same rule as InvoiceFromOrderSupport#derivedListPrice, there over a typed copied line.
    BigDecimal unit = nonZero(state.opt(FIELD_UNIT_PRICE));
    BigDecimal discount = LineAmountSupport.decimal(state.opt(FIELD_DISCOUNT));
    BigDecimal sent = LineAmountSupport.decimal(patch.opt(FIELD_UNIT_PRICE));
    boolean rePriced = create
        || (sent != null && (storedUnit == null || sent.compareTo(storedUnit) != 0));
    if (unit == null || !rePriced || nonZero(patch.opt(FIELD_LIST_PRICE)) != null
        || (discount != null && discount.signum() != 0)
        || !LineAmountSupport.isZero(state.opt(FIELD_GROSS_UNIT_PRICE))) {
      return false;
    }
    patch.put(FIELD_LIST_PRICE, unit);
    state.put(FIELD_LIST_PRICE, unit);
    return true;
  }

  /** The price to discount on a create, or {@code null} when the price is the caller's. */
  private static BigDecimal createBase(JSONObject body, BigDecimal list, BigDecimal unit)
      throws JSONException {
    if (unit == null) {
      return list;
    }
    if (list == null) {
      body.put(FIELD_LIST_PRICE, unit);
      return unit;
    }
    return unit.compareTo(list) == 0 ? list : null;
  }

  /** The price to discount on an update, or {@code null} when the patch does not re-price. */
  private static BigDecimal updateBase(JSONObject patch, BigDecimal list, BigDecimal unit) {
    if (list == null) {
      return null;
    }
    if (patch.has(FIELD_UNIT_PRICE) && !patch.isNull(FIELD_UNIT_PRICE)) {
      return unit != null && unit.compareTo(list) == 0 ? list : null;
    }
    return patch.has(FIELD_DISCOUNT) || patch.has(FIELD_LIST_PRICE) ? list : null;
  }

  /**
   * The net amount the line will be stored with: the body's {@code lineNetAmount} when it carries
   * one (the caller's, or one the amount writes above just set), otherwise the derived net.
   *
   * @param body    the request body, after the amount writes
   * @param derived the amounts the policy derived
   * @return the net to persist, or {@code null} when there is none
   */
  private static Object netToStore(JSONObject body, JSONObject derived) {
    if (LineAmountSupport.decimal(body.opt(FIELD_LINE_NET_AMOUNT)) != null) {
      return body.opt(FIELD_LINE_NET_AMOUNT);
    }
    return derived.opt(FIELD_LINE_NET_AMOUNT);
  }

  /**
   * Sets {@code taxableAmount} ({@code TaxBaseAmt}) to the line's final net amount, the core
   * semantics ({@code UpdateTax.updateTaxableAmount}: the net after the line discount). Unlike
   * {@link #writeIfStale} it overwrites whatever the body carries and writes a net of exactly 0
   * (100 % discount, free line): only the SPA's callout filled it, before the discount, so a line
   * written through REST or MCP kept 0 or the undiscounted quantity x price. A sign is kept as is
   * (returns). Nothing is written when there is no net to copy.
   *
   * @param body  the request body; mutated in place
   * @param net   the final net amount of the line, any JSON number or string
   * @param scale the invoice currency's standard precision
   */
  private static void writeTaxableAmount(JSONObject body, Object net, IntSupplier scale)
      throws JSONException {
    BigDecimal value = LineAmountSupport.decimal(net);
    if (value != null) {
      body.put(FIELD_TAXABLE_AMOUNT, value.setScale(scale.getAsInt(), RoundingMode.HALF_UP));
    }
  }

  /**
   * Sets {@code taxableAmount} to the {@code lineNetAmount} of the body about to be saved, from
   * {@link NeoHandler#completeFilteredWrite} (ETP-6481). The value {@link #deriveAmountsOnWrite}
   * wrote does not survive the REST field filter: an update drops every read-only field, and a
   * create on {@code sales-invoice} drops {@code taxableAmount}, which that spec does not include.
   * The line then kept its previous tax base, or the one the callouts left (0 with an explicit tax).
   * The tax base follows the net that is saved, never a {@code taxableAmount} the caller sent: on
   * update that net is server-derived, on create it may be the caller's, as the class rule allows.
   * A body without a net (a patch that changes no amount) is left alone. Never throws.
   *
   * @param body the body about to be saved; mutated in place
   */
  static void taxableAmountFollowsNet(JSONObject body) {
    BigDecimal net = body == null ? null : LineAmountSupport.decimal(body.opt(FIELD_LINE_NET_AMOUNT));
    if (net == null) {
      return;
    }
    try {
      body.put(FIELD_TAXABLE_AMOUNT, net);
    } catch (JSONException e) {
      log.warn("[INVOICE-LINE-AMOUNTS] Could not align the tax base with the net: {}",
          e.getMessage());
    }
  }

  /**
   * The policy leaves {@code grossAmount} indeterminate when the net is 0 (it cannot tell a missing
   * price from a free line), so a line whose net derived to exactly 0 — a 100 % discount, a free
   * line, a quantity edited to 0 — would keep its previous gross. A net of 0 with no explicit gross
   * price means a gross of 0.
   */
  private static void zeroGrossFollowsZeroNet(JSONObject derived) throws JSONException {
    BigDecimal net = LineAmountSupport.decimal(derived.opt(FIELD_LINE_NET_AMOUNT));
    if (net != null && net.signum() == 0 && !derived.has(FIELD_GROSS_AMOUNT)
        && LineAmountSupport.isZero(derived.opt(FIELD_GROSS_UNIT_PRICE))) {
      derived.put(FIELD_GROSS_AMOUNT, 0);
    }
  }

  /**
   * The amounts the policy derives over {@code inputs}, never the stored ones, rounded to
   * {@code scale} decimals.
   */
  private static JSONObject amountsOf(JSONObject inputs, IntSupplier scale) {
    NeoCommercialLinePolicy.injectCommercialAmounts(inputs, scale);
    return inputs;
  }

  /**
   * Writes {@code derived} into {@code key} when it is a non-zero number and the body's current
   * value is stale ({@link LineAmountSupport#isStaleAmount}) or equal to {@code beforeDiscount}.
   * A derived 0 is written only when {@code zeroIsDeliberate} — the discount itself took the price
   * to 0 (100 %), so the amount is 0 on purpose and an amount of the undiscounted price must not
   * survive. Without a discount a derived 0 means "no price or quantity yet" and is left for the
   * rest of the pipeline. The value written is rounded to {@code scale} decimals, the invoice
   * currency's precision (ETP-5703).
   */
  static void writeIfStale(JSONObject body, String key, Object derived, Object beforeDiscount,
      boolean zeroIsDeliberate, IntSupplier scale) throws JSONException {
    BigDecimal value = LineAmountSupport.decimal(derived);
    if (value == null || (value.signum() == 0 && !zeroIsDeliberate)) {
      return;
    }
    Object current = body.opt(key);
    if (LineAmountSupport.isStaleAmount(current, value)
        || LineAmountSupport.sameAmountAtScale(current, beforeDiscount)) {
      body.put(key, value.setScale(scale.getAsInt(), RoundingMode.HALF_UP));
    }
  }

  private static boolean hasTax(JSONObject body) {
    return !body.isNull(FIELD_TAX) && StringUtils.isNotBlank(body.optString(FIELD_TAX, null));
  }

  private static BigDecimal nonZero(Object value) {
    BigDecimal decimal = LineAmountSupport.decimal(value);
    return decimal == null || decimal.signum() == 0 ? null : decimal;
  }

  /** The amount inputs of the line, never the amounts themselves. */
  private static JSONObject amountInputs(JSONObject source) throws JSONException {
    JSONObject view = new JSONObject();
    for (String key : AMOUNT_INPUTS) {
      Object value = source.opt(key);
      if (value != null && !JSONObject.NULL.equals(value)) {
        view.put(key, value);
      }
    }
    return view;
  }

  /** {@code patch} over {@code state}, key by key. */
  private static void overlay(JSONObject state, JSONObject patch) throws JSONException {
    java.util.Iterator<String> keys = patch.keys();
    while (keys.hasNext()) {
      String key = keys.next();
      state.put(key, patch.get(key));
    }
  }

  /**
   * The stored line's inputs, in the shape of a body (DAL property names, a foreign key as its id).
   * A new object on each call: the recalculation overlays the patch on it.
   */
  private static JSONObject storedInputs(InvoiceLine line) throws JSONException {
    JSONObject state = new JSONObject();
    putIfPresent(state, FIELD_INVOICED_QTY, line.getInvoicedQuantity());
    putIfPresent(state, FIELD_UNIT_PRICE, line.getUnitPrice());
    putIfPresent(state, FIELD_LIST_PRICE, line.getListPrice());
    putIfPresent(state, FIELD_DISCOUNT, line.getEtgoDiscount());
    putIfPresent(state, FIELD_GROSS_UNIT_PRICE, line.getGrossUnitPrice());
    if (line.getTax() != null) {
      state.put(FIELD_TAX, line.getTax().getId());
    }
    return state;
  }

  private static void putIfPresent(JSONObject target, String key, BigDecimal value)
      throws JSONException {
    if (value != null) {
      target.put(key, value);
    }
  }
}
