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

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.common.order.Order;
import org.openbravo.model.common.order.OrderLine;

import com.etendoerp.go.schemaforge.util.NeoAdminMode;

/**
 * The accounting dimensions of a processed sales order are locked on the CRUD update path
 * (ETP-6413), as the Sales Order window locks them: {@code project} and {@code costcenter}, on the
 * header and on the lines, carry the {@code readOnlyLogic} {@code @Posted@='Y' | @Processed@='Y'}.
 *
 * <p><b>Why.</b> The core triggers do not cover it: {@code C_ORDER_CHK_RESTRINCTIONS_TRG} guards
 * {@code C_Project_ID} only while the order is posted and never {@code C_Costcenter_ID}, and
 * {@code C_ORDLINE_CHK_RESTRICTIONS_TRG} guards neither. Without this fence a REST or MCP update
 * could change the dimensions of a booked order the UI shows as locked.</p>
 *
 * <p><b>Rule.</b> On {@code PUT}/{@code PATCH} only, when the order is processed, a dimension key
 * whose value differs from the stored one is refused with a 422 naming it; the same value sent
 * back is not a change and passes. Every other field is left to the triggers, as before. To change
 * a dimension, reactivate the order first.</p>
 *
 * <p><b>Placement.</b> Sales-order customization, called only from {@link SalesOrderHeaderHandler}
 * and {@link SalesOrderLineHandler}. Fails open when the record cannot be read, like
 * {@link CompletedInvoiceWriteFence}, whose comparison and 422 shape it reuses.</p>
 */
final class ProcessedOrderDimensionFence {

  private static final Logger log = LogManager.getLogger(ProcessedOrderDimensionFence.class);

  /** The order's accounting dimensions the window locks once processed. */
  static final Set<String> DIMENSION_FIELDS = Set.of("project", "costcenter");

  static final String CODE_DIMENSIONS_LOCKED = "processed_order_dimensions_locked";
  /** Stable identity sent in {@code messageKeys}; plain string, as in the invoice fence. */
  static final String MSG_DIMENSIONS_LOCKED = "ETGO_ProcessedOrderDimensionsLocked";

  static final String HINT_REACTIVATE_FIRST = "Reactivate the order first (etendo_action "
      + "documentAction with docAction RE, only while it has no linked documents), change the "
      + "dimension, then complete it again.";

  private ProcessedOrderDimensionFence() {
  }

  /**
   * Fences a sales-order header update.
   *
   * @param context the request
   * @return a 422 naming the refused dimensions, or {@code null} to let the update run
   */
  static NeoResponse checkHeader(NeoContext context) {
    if (!CompletedInvoiceWriteFence.isUpdate(context)) {
      return null;
    }
    try {
      Order order = read(Order.class, context.getRecordId());
      return order == null ? null : check(order, order, context.getRequestBody());
    } catch (RuntimeException | JSONException e) {
      log.warn("Could not evaluate the processed-order dimension fence for order {}: {}",
          context.getRecordId(), e.getMessage());
      return null;
    }
  }

  /**
   * Fences a sales-order line update, judged by the state of its order.
   *
   * @param context the request
   * @return a 422 naming the refused dimensions, or {@code null} to let the update run
   */
  static NeoResponse checkLine(NeoContext context) {
    if (!CompletedInvoiceWriteFence.isUpdate(context)) {
      return null;
    }
    try {
      OrderLine line = read(OrderLine.class, context.getRecordId());
      if (line == null || line.getSalesOrder() == null) {
        return null;
      }
      return check(line, line.getSalesOrder(), context.getRequestBody());
    } catch (RuntimeException | JSONException e) {
      log.warn("Could not evaluate the processed-order dimension fence for line {}: {}",
          context.getRecordId(), e.getMessage());
      return null;
    }
  }

  /** Reads in admin mode through {@link NeoAdminMode#enter}, which stays balanced if it fails. */
  private static <T extends BaseOBObject> T read(Class<T> type, String id) {
    NeoAdminMode.enter();
    try {
      return OBDal.getInstance().get(type, id);
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /**
   * The rule of the class javadoc, against {@code persisted} (the stored header or line) and the
   * state of {@code order}.
   */
  static NeoResponse check(BaseOBObject persisted, Order order, JSONObject body)
      throws JSONException {
    if (!Boolean.TRUE.equals(order.isProcessed())) {
      return null;
    }
    List<String> locked = new ArrayList<>();
    for (String key : CompletedInvoiceWriteFence.changedFields(persisted, body)) {
      if (DIMENSION_FIELDS.contains(key)) {
        locked.add(key);
      }
    }
    if (locked.isEmpty()) {
      return null;
    }
    return CompletedInvoiceWriteFence.reject(CODE_DIMENSIONS_LOCKED, MSG_DIMENSIONS_LOCKED, locked,
        null, null, "This order is processed, so @fields@ can no longer be changed.",
        HINT_REACTIVATE_FIRST);
  }
}
