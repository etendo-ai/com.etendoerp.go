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

import java.util.Collection;
import java.util.List;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.common.enterprise.DocumentType;
import org.openbravo.model.common.invoice.Invoice;

import com.etendoerp.go.schemaforge.util.NeoActionContract;
import com.etendoerp.go.schemaforge.util.NeoAdminMode;

/**
 * Refuses a sales-invoice CRUD write that sets the VERI*FACTU invoice type
 * ({@code etvfacInvType}) to a code GO does not offer for that invoice (ETP-6419).
 *
 * <p><b>Why.</b> The SIF tab offers {@code F1}/{@code F2} on an ordinary invoice and
 * {@code R1}-{@code R5} on a rectificative one ({@link InvoiceSifPreset#vfOfferedInvTypes});
 * {@code F3} was removed in ETP-5117. The CRUD write path (REST single, REST batch, MCP
 * {@code etendo_create}/{@code etendo_update}) accepted any value of the AD list, so an agent
 * could store {@code F3} (the completion then failed on {@code ETVFAC_reversed_invoice}, asking for
 * a Rectificaciones tab a normal invoice does not have), an {@code R*} code on an ordinary invoice,
 * or an {@code F*} code on a rectificative one — which {@link SalesRectificativeFiscalDefaults}
 * then cleared after the save, so the request answered 200 and stored nothing (QA CP-7). A write
 * channel must never be more permissive than the UI, nor silently drop what it was asked to store.
 *
 * <p><b>Rule.</b> On a CRUD {@code POST}/{@code PUT}/{@code PATCH} whose body carries a non-blank
 * {@code etvfacInvType} outside the set offered for the invoice's document type, answer 422 — but
 * only when the value is the caller's own and actually changes: on a create whenever the caller
 * sent it, on an update only when it differs
 * from the stored one, or when the body also moves the invoice to another document type. A draft
 * already holding {@code F3} (created in Classic) stays editable on its other fields, and a client
 * that echoes the record back unchanged is not refused. A
 * blank/null value is not this guard's concern (clearing the field is allowed).
 *
 * <p><b>Sent by the caller or defaulted (QA CP-12).</b> MCP {@code etendo_create} fills the
 * column defaults before the pre-hook, so its body carries the AD default {@code F1} even when the
 * caller sent no type; refusing it blocked every rectificative created without one, which REST
 * accepts. On a create, a channel that lists the keys the caller sent
 * ({@link NeoContext#ATTR_CLIENT_PROVIDED_FIELDS}) therefore decides by that list; without it the
 * body is what the caller sent. A defaulted {@code F1} then follows the REST path:
 * {@link SalesRectificativeFiscalDefaults} clears it after the save when VERI*FACTU is active. An
 * update runs no defaults pass, so the list is not consulted there.
 *
 * <p><b>Which document type.</b> The {@code transactionDocument} the body sends when it sends one
 * (a create, or an update that changes it); otherwise, or when the sent id does not resolve, on
 * an update the stored invoice's. Whether it is rectificative is
 * {@link RectificativeSupport#isRectificative} — the criterion the preview, the after-write
 * defaults and the {@code isRectificative} flag the SIF tab reads all use. When the document type
 * cannot be resolved (none sent on a create, an unknown id with no stored one, SIF General's flag
 * column absent, a read failure) the full offered set applies: an unknown kind never blocks a
 * write.
 *
 * <p><b>Placement.</b> Entity customization, not shared NEO code: called from the pre-hook of
 * {@link SalesInvoiceHeaderHandler}, which every channel reaches through
 * {@code @NeoExtension(spec = "sales-invoice", entity = "header")}. Returning the refusal from the
 * pre-hook short-circuits the default CRUD, so nothing is stored — and it runs before the
 * after-write {@link SalesRectificativeFiscalDefaults} could clear the value.
 *
 * <p>When the stored invoice cannot be read the value counts as changed, so the refusal stands
 * against the full offered set at least.
 */
final class VerifactuInvTypeGuard {

  private static final Logger log = LogManager.getLogger(VerifactuInvTypeGuard.class);

  /** Stable identity sent in messageKeys — a plain string, not an AD_MESSAGE (ETP-5692 precedent). */
  static final String MSG_INV_TYPE_NOT_OFFERED = "ETGO_InvoiceVerifactuInvTypeNotOffered";

  static final String FIELD_INV_TYPE = Invoice.PROPERTY_ETVFACINVTYPE;

  static final String FIELD_DOC_TYPE = Invoice.PROPERTY_TRANSACTIONDOCUMENT;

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
    if (StringUtils.isBlank(requested)) {
      return null;
    }
    String recordId = context.getRecordId();
    boolean update = StringUtils.isNotBlank(recordId) && !"POST".equals(context.getHttpMethod());
    if (!update && !isSentByCaller(context)) {
      return null;
    }
    String sentDocTypeId = sentValue(body.opt(FIELD_DOC_TYPE));
    NeoAdminMode.enter();
    try {
      Invoice stored = update ? storedInvoice(recordId) : null;
      if (stored != null && requested.equals(stored.getEtvfacInvType())
          && !changesDocType(sentDocTypeId, stored)) {
        return null;
      }
      List<String> allowed =
          InvoiceSifPreset.vfOfferedInvTypes(invoiceKind(sentDocTypeId, stored));
      return allowed.contains(requested) ? null : reject(requested, allowed);
    } catch (JSONException e) {
      log.warn("Could not build the VERI*FACTU invoice type refusal: {}", e.getMessage());
      return null;
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /**
   * Whether the {@code etvfacInvType} a create body carries is the caller's own: the channel's
   * list of sent keys decides when it provides one, otherwise presence in the body does.
   */
  private static boolean isSentByCaller(NeoContext context) {
    Object provided = context.getAttribute(NeoContext.ATTR_CLIENT_PROVIDED_FIELDS);
    return !(provided instanceof Collection)
        || ((Collection<?>) provided).contains(FIELD_INV_TYPE);
  }

  /**
   * Whether the body moves the invoice to another document type than the stored one. An echoed
   * value is only "unchanged" while the document type stays: echoing an {@code R*} code while
   * switching a rectificative to an ordinary type would otherwise leave it there, and nothing
   * clears an {@code R*} code on an ordinary invoice.
   */
  private static boolean changesDocType(String sentDocTypeId, Invoice stored) {
    if (sentDocTypeId == null) {
      return false;
    }
    DocumentType storedDocType = stored.getTransactionDocument();
    return storedDocType == null || !sentDocTypeId.equals(storedDocType.getId());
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

  /** The stored invoice {@code invoiceId}, or {@code null} when missing or unreadable. */
  private static Invoice storedInvoice(String invoiceId) {
    try {
      return OBDal.getInstance().get(Invoice.class, invoiceId);
    } catch (RuntimeException e) {
      log.warn("Could not read the stored sales invoice {}: {}", invoiceId, e.getMessage());
      return null;
    }
  }

  /**
   * The kind of the invoice's document type: the one the body sends, else (when none is sent, or
   * the sent id does not resolve) the stored invoice's.
   * {@link InvoiceSifPreset.VfInvoiceKind#UNKNOWN} when it cannot be told (see the class javadoc).
   */
  private static InvoiceSifPreset.VfInvoiceKind invoiceKind(String sentDocTypeId, Invoice stored) {
    try {
      DocumentType docType = sentDocTypeId != null
          ? OBDal.getInstance().get(DocumentType.class, sentDocTypeId)
          : null;
      if (docType == null && stored != null) {
        docType = stored.getTransactionDocument();
      }
      if (docType == null || !RectificativeSupport.isColumnPresent()) {
        return InvoiceSifPreset.VfInvoiceKind.UNKNOWN;
      }
      return RectificativeSupport.isRectificative(docType)
          ? InvoiceSifPreset.VfInvoiceKind.RECTIFICATIVE
          : InvoiceSifPreset.VfInvoiceKind.ORDINARY;
    } catch (RuntimeException e) {
      log.warn("Could not resolve the document type of a sales invoice write: {}",
          e.getMessage());
      return InvoiceSifPreset.VfInvoiceKind.UNKNOWN;
    }
  }

  /**
   * The 422 in the flat {@code success:false}/{@code message}/{@code messageKeys}/
   * {@code messageParams} shape the other invoice guards answer with
   * ({@link RectificationFiscalCodeGuard}). The English {@code message} is the wire contract for
   * channels without an i18n layer (MCP, scripts).
   */
  private static NeoResponse reject(String requested, List<String> allowed)
      throws JSONException {
    String message = FIELD_INV_TYPE + " must be one of " + String.join(", ", allowed)
        + " (got " + requested + "): GO does not offer that VERI*FACTU invoice type for this "
        + "invoice's document type.";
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
