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

import java.util.List;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.common.invoice.Invoice;

import com.etendoerp.go.schemaforge.util.NeoActionContract;

/**
 * Refuses a sales-invoice CRUD write that sets the VERI*FACTU invoice type
 * ({@code etvfacInvType}) to a code GO does not offer (ETP-6419).
 *
 * <p><b>Why.</b> The SIF tab offers {@code F1}, {@code F2} and {@code R1}-{@code R5}
 * ({@link InvoiceSifPreset#VF_OFFERED_INV_TYPES}); {@code F3} was removed in ETP-5117. The CRUD
 * write path (REST single, REST batch, MCP {@code etendo_create}/{@code etendo_update}) accepted
 * any value of the AD list, so an agent could store {@code F3}, and the completion then failed on
 * {@code ETVFAC_reversed_invoice}, asking for a Rectificaciones tab a normal invoice does not have
 * — a state the user cannot get out of from GO. A write channel must never be more permissive
 * than the UI.
 *
 * <p><b>Rule.</b> On a CRUD {@code POST}/{@code PUT}/{@code PATCH} whose body carries a non-blank
 * {@code etvfacInvType} outside the offered set, answer 422 — but only when the value actually
 * changes: on a create always, on an update only when it differs from the stored one. A draft
 * already holding {@code F3} (created in Classic) stays editable on its other fields, and a client
 * that echoes the record back unchanged is not refused. A blank/null value is not this guard's
 * concern (clearing the field is allowed, and {@link SalesRectificativeFiscalDefaults} clears it
 * itself on a rectificative).
 *
 * <p><b>Placement.</b> Entity customization, not shared NEO code: called from the pre-hook of
 * {@link SalesInvoiceHeaderHandler}, which every channel reaches through
 * {@code @NeoExtension(spec = "sales-invoice", entity = "header")}. Returning the refusal from the
 * pre-hook short-circuits the default CRUD, so nothing is stored.
 *
 * <p>When the stored invoice cannot be read the value counts as changed, so the refusal stands:
 * the code is not one GO offers either way, and the write it blocks would set it.
 */
final class VerifactuInvTypeGuard {

  private static final Logger log = LogManager.getLogger(VerifactuInvTypeGuard.class);

  /** Stable identity sent in messageKeys — a plain string, not an AD_MESSAGE (ETP-5692 precedent). */
  static final String MSG_INV_TYPE_NOT_OFFERED = "ETGO_InvoiceVerifactuInvTypeNotOffered";

  static final String FIELD_INV_TYPE = Invoice.PROPERTY_ETVFACINVTYPE;

  private VerifactuInvTypeGuard() {
  }

  /**
   * Applies the rule of the class javadoc.
   *
   * @param context the current request
   * @return the 422 refusal, or {@code null} to let the request continue
   */
  static NeoResponse check(NeoContext context) {
    if (context == null || !NeoEndpointType.CRUD.equals(context.getEndpointType())
        || !NeoHandlerUtils.isWriteMethod(context.getHttpMethod())) {
      return null;
    }
    JSONObject body = context.getRequestBody();
    String requested = body != null ? sentValue(body.opt(FIELD_INV_TYPE)) : null;
    if (StringUtils.isBlank(requested)
        || InvoiceSifPreset.VF_OFFERED_INV_TYPES.contains(requested)) {
      return null;
    }
    String recordId = context.getRecordId();
    if (StringUtils.isNotBlank(recordId) && !"POST".equals(context.getHttpMethod())
        && requested.equals(storedValue(recordId))) {
      return null;
    }
    try {
      return reject(requested);
    } catch (JSONException e) {
      log.warn("Could not build the VERI*FACTU invoice type refusal: {}", e.getMessage());
      return null;
    }
  }

  /** The code a body value names: a plain string, or the {@code id} of a reference object. */
  private static String sentValue(Object raw) {
    if (raw == null || JSONObject.NULL.equals(raw)) {
      return null;
    }
    if (raw instanceof JSONObject) {
      return StringUtils.trimToNull(((JSONObject) raw).optString("id", null));
    }
    return StringUtils.trimToNull(String.valueOf(raw));
  }

  /** The stored {@code etvfacInvType} of {@code invoiceId}, or {@code null} when unreadable. */
  private static String storedValue(String invoiceId) {
    OBContext.setAdminMode(true);
    try {
      Invoice stored = OBDal.getInstance().get(Invoice.class, invoiceId);
      return stored != null ? stored.getEtvfacInvType() : null;
    } catch (RuntimeException e) {
      log.warn("Could not read the stored VERI*FACTU invoice type of {}: {}", invoiceId,
          e.getMessage());
      return null;
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /**
   * The 422 in the flat {@code success:false}/{@code message}/{@code messageKeys}/
   * {@code messageParams} shape the other invoice guards answer with
   * ({@link RectificationFiscalCodeGuard}). The English {@code message} is the wire contract for
   * channels without an i18n layer (MCP, scripts).
   */
  private static NeoResponse reject(String requested) throws JSONException {
    List<String> allowed = InvoiceSifPreset.VF_OFFERED_INV_TYPES;
    String message = FIELD_INV_TYPE + " must be one of " + String.join(", ", allowed)
        + " (got " + requested + "): GO does not offer that VERI*FACTU invoice type.";
    JSONObject body = new JSONObject();
    body.put("success", false);
    body.put("message", message);
    body.put("messageKeys", new JSONArray(List.of(MSG_INV_TYPE_NOT_OFFERED)));
    JSONObject params = new JSONObject();
    params.put("field", FIELD_INV_TYPE);
    params.put("value", requested);
    params.put("allowed", new JSONArray(allowed));
    body.put("messageParams", params);
    return NeoResponse.error(NeoActionContract.SC_UNPROCESSABLE, body);
  }
}
