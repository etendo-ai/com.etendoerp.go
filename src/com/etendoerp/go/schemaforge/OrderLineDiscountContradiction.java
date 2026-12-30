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

import static com.etendoerp.go.schemaforge.LineAmountSupport.decimal;
import static com.etendoerp.go.schemaforge.OrderLineDiscountSupport.FIELD_DISCOUNT;
import static com.etendoerp.go.schemaforge.OrderLineDiscountSupport.FIELD_GROSS_UNIT_PRICE;
import static com.etendoerp.go.schemaforge.OrderLineDiscountSupport.FIELD_LIST_PRICE;
import static com.etendoerp.go.schemaforge.OrderLineDiscountSupport.FIELD_PRODUCT;
import static com.etendoerp.go.schemaforge.OrderLineDiscountSupport.FIELD_UNIT_PRICE;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Collection;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.common.order.OrderLine;

/**
 * Refuses an order line write whose {@code discount} contradicts its prices (ETP-6940). The line
 * rules would store both as sent (or, on a product change, the sent unit price and discount next to
 * the tariff's list price), and nothing would say the line does not add up. It is refused, never
 * recalculated: which of the values the caller meant cannot be told.
 *
 * <p><b>Who is judged.</b> Only a caller whose own values are known apart from what the server
 * wrote into the body: {@code etendo_create} and {@code etendo_batch}
 * ({@link NeoContext#ATTR_CLIENT_PROVIDED_FIELDS}) and {@code etendo_update}
 * ({@link NeoContext#ATTR_CLIENT_SENT_VALUES}). REST single and batch, and so the form, carry
 * neither and are never refused. Called by {@link SalesOrderLineHandler} and
 * {@link SalesQuotationLineHandler} only; purchase order lines are not judged.
 *
 * <p><b>When.</b> The caller sent {@code discount} and {@code unitPrice} and either also sent
 * {@code listPrice}, or (update only) changes the product without one, in which case the list price
 * is the tariff's, as {@link OrderLineProductChangePrice} resolves it.
 *
 * <p><b>Coherent</b>, so accepted: {@code unitPrice} within half a cent of
 * {@code listPrice × (1 − discount / 100)}, or {@code discount} within half a hundredth of
 * {@code (listPrice − unitPrice) / listPrice × 100} (the values a line reads back). With a sent
 * {@code listPrice}, {@code unitPrice} equal to it next to a non-zero discount is also accepted:
 * it is the price the discount has not been applied to yet, and is applied as the form does
 * ({@link OrderLineBodyRules#shouldApplyDiscount}). Not on an update that changes the product: its
 * reprice path never applies the discount, so the line would be stored not adding up.
 *
 * <p><b>Remedies the message offers.</b> On an update that changes the product, only
 * {@code unitPrice} or {@code discount}, each without the other and without {@code listPrice}: with
 * a sent {@code listPrice} the reprice abstains, and the line would keep a unit price or discount
 * of the previous product.
 *
 * <p>Abstains on an explicit non-zero {@code grossUnitPrice}, a missing, zero or unreadable list
 * price, a null or non-numeric value, and on a create with {@code unitPrice} 0 (no price there).
 * Total: never throws.
 */
final class OrderLineDiscountContradiction {

  private static final Logger log = LogManager.getLogger(OrderLineDiscountContradiction.class);

  /** {@code error.code} of the 422. */
  static final String ERROR_CODE = "contradictoryLineDiscount";

  private static final int SC_UNPROCESSABLE = 422;
  private static final String METHOD_POST = "POST";
  private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
  /** Half a cent on a price, half a hundredth of a point on a discount. */
  private static final BigDecimal TOLERANCE = new BigDecimal("0.005");
  private static final int SCALE = 6;

  private static final String SAME_PRODUCT_REMEDY =
      "Send listPrice and discount, or the prices without discount.";
  private static final String PRODUCT_CHANGE_REMEDY = "For a product change send unitPrice "
      + "without discount and without listPrice, or discount without unitPrice and without "
      + "listPrice.";

  private OrderLineDiscountContradiction() {
  }

  /**
   * @param ctx the pre-hook context, before any line rule has touched its body
   * @return a 422 with {@code error.code = contradictoryLineDiscount}, or {@code null} to proceed
   */
  static NeoResponse refuse(NeoContext ctx) {
    if (ctx == null || !NeoEndpointType.CRUD.equals(ctx.getEndpointType())
        || ctx.getRequestBody() == null) {
      return null;
    }
    try {
      boolean create = METHOD_POST.equals(ctx.getHttpMethod());
      JSONObject sent = create ? sentOnCreate(ctx) : sentOnUpdate(ctx);
      return sent == null ? null : judge(ctx, sent, create);
    } catch (Exception e) {
      log.warn("[ORDER-LINE-DISCOUNT] Could not check the discount against the prices on {} {}: {}",
          ctx.getSpecName(), ctx.getEntityName(), e.getMessage());
      return null;
    }
  }

  /**
   * The price values of a create whose keys the caller sent, or {@code null} when the request does
   * not say which keys those are.
   */
  private static JSONObject sentOnCreate(NeoContext ctx) throws JSONException {
    Object provided = ctx.getAttribute(NeoContext.ATTR_CLIENT_PROVIDED_FIELDS);
    if (!(provided instanceof Collection)) {
      return null;
    }
    JSONObject sent = new JSONObject();
    for (String key : new String[] { FIELD_DISCOUNT, FIELD_UNIT_PRICE, FIELD_LIST_PRICE,
        FIELD_GROSS_UNIT_PRICE }) {
      if (((Collection<?>) provided).contains(key)) {
        sent.put(key, ctx.getRequestBody().opt(key));
      }
    }
    return sent;
  }

  /** The values the caller sent on an update, or {@code null} when there is no snapshot of them. */
  private static JSONObject sentOnUpdate(NeoContext ctx) {
    Object snapshot = ctx.getAttribute(NeoContext.ATTR_CLIENT_SENT_VALUES);
    return OrderLineBodyRules.isUpdate(ctx.getHttpMethod()) && snapshot instanceof JSONObject
        ? (JSONObject) snapshot : null;
  }

  private static NeoResponse judge(NeoContext ctx, JSONObject sent, boolean create)
      throws JSONException {
    BigDecimal discount = decimal(sent.opt(FIELD_DISCOUNT));
    BigDecimal unit = decimal(sent.opt(FIELD_UNIT_PRICE));
    if (discount == null || unit == null || OrderLineBodyRules.sentExplicitGrossPrice(sent)
        || (create && unit.signum() == 0)) {
      return null;
    }
    if (sent.has(FIELD_LIST_PRICE)) {
      return judgeSentListPrice(ctx, decimal(sent.opt(FIELD_LIST_PRICE)), unit, discount);
    }
    if (create) {
      return null;
    }
    BigDecimal tariff = tariffListPriceOfNewProduct(ctx);
    return coherent(tariff, unit, discount) ? null
        : refusal(newProductMessage(tariff, unit, discount));
  }

  /**
   * The three values the caller sent. The stored line is read only for values that do not add up:
   * to apply the equal-prices exception, and to word the refusal.
   */
  private static NeoResponse judgeSentListPrice(NeoContext ctx, BigDecimal list, BigDecimal unit,
      BigDecimal discount) throws JSONException {
    if (coherent(list, unit, discount)) {
      return null;
    }
    boolean changesProduct = changesProduct(ctx);
    // A price the discount has not reached yet: applied by the line rules, unless the product
    // changes.
    if (!changesProduct && unit.compareTo(list) == 0 && discount.signum() != 0) {
      return null;
    }
    return refusal(sentPricesMessage(list, unit, discount,
        changesProduct ? PRODUCT_CHANGE_REMEDY : SAME_PRODUCT_REMEDY));
  }

  /** Never true on a create, which has no stored line. */
  private static boolean changesProduct(NeoContext ctx) {
    return new OrderLineDiscountSupport.StoredLine(ctx).changesProduct();
  }

  /**
   * The list price the reprice of a product change writes, or {@code null} when the update changes
   * no product or the tariff cannot be read.
   */
  private static BigDecimal tariffListPriceOfNewProduct(NeoContext ctx) {
    if (!changesProduct(ctx)) {
      return null;
    }
    OrderLine line = OBDal.getInstance().get(OrderLine.class, ctx.getRecordId());
    OrderLineProductChangePrice.Tariff tariff = line == null ? null
        : OrderLineProductChangePrice.tariff(line.getSalesOrder(),
            ctx.getRequestBody().optString(FIELD_PRODUCT, null));
    return tariff == null ? null : tariff.list();
  }

  /** @return {@code true} when the three values add up, or there is no list price to judge by */
  private static boolean coherent(BigDecimal list, BigDecimal unit, BigDecimal discount) {
    if (list == null || list.signum() == 0) {
      return true;
    }
    if (unit.subtract(discounted(list, discount)).abs().compareTo(TOLERANCE) <= 0) {
      return true;
    }
    BigDecimal implied = list.subtract(unit).multiply(HUNDRED)
        .divide(list, SCALE, RoundingMode.HALF_UP);
    return discount.subtract(implied).abs().compareTo(TOLERANCE) <= 0;
  }

  private static BigDecimal discounted(BigDecimal list, BigDecimal discount) {
    return list.multiply(HUNDRED.subtract(discount)).divide(HUNDRED, SCALE, RoundingMode.HALF_UP);
  }

  private static String sentPricesMessage(BigDecimal list, BigDecimal unit, BigDecimal discount,
      String remedy) {
    return "The line discount contradicts its prices: listPrice " + plain(list) + " with discount "
        + plain(discount) + " gives unitPrice " + plain(discounted(list, discount))
        + ", but unitPrice " + plain(unit) + " was sent. The line was not saved. " + remedy;
  }

  private static String newProductMessage(BigDecimal tariff, BigDecimal unit, BigDecimal discount) {
    return "The line discount contradicts its prices: the tariff list price of the new product is "
        + plain(tariff) + ", so discount " + plain(discount) + " gives unitPrice "
        + plain(discounted(tariff, discount)) + ", but unitPrice " + plain(unit)
        + " was sent. The line was not saved. " + PRODUCT_CHANGE_REMEDY;
  }

  private static String plain(BigDecimal value) {
    return value.stripTrailingZeros().toPlainString();
  }

  private static NeoResponse refusal(String message) throws JSONException {
    JSONObject error = new JSONObject();
    error.put("status", SC_UNPROCESSABLE);
    error.put("code", ERROR_CODE);
    error.put("message", message);
    return NeoResponse.error(SC_UNPROCESSABLE, new JSONObject().put("error", error));
  }
}
