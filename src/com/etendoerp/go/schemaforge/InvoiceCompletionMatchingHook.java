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

import javax.enterprise.context.ApplicationScoped;

import org.openbravo.advpaymentmngt.ProcessInvoiceHook;
import org.openbravo.erpCommon.utility.OBError;
import org.openbravo.model.common.enterprise.DocumentType;
import org.openbravo.model.common.invoice.Invoice;

/**
 * ETP-6520 — links the lines of a purchase invoice to the vendor receipt lines and purchase order
 * lines with quantity left to invoice, right before the invoice is completed, for every completion
 * that runs through {@code ProcessInvoiceUtil}: NEO (REST, batch and MCP complete through
 * {@link InvoiceCompletionService}), the Invoice Inbox confirm and the classic backoffice. The
 * rules and what is written are in {@link PurchaseInvoiceMatchingService}.
 *
 * <p>The whole feature is behind the per-account flag
 * {@value com.etendoerp.go.featureflags.GoFeatureFlags#FLAG_PURCHASE_INVOICE_AUTO_MATCHING}
 * ({@link PurchaseInvoiceAutoMatchingFlag}, off by default): off, this hook does nothing.
 *
 * <p>It acts only when the action is complete ({@code CO}), the invoice is a purchase invoice
 * ({@code !isSalesTransaction()}) and its target document type is a standard purchase invoice: base
 * type {@code API}, so neither a return nor a rectificative ({@link RectificativeSupport#isCorrective})
 * nor a credit memo ({@code APC}) is ever matched. It branches on that structure, never
 * on a spec or table name. It runs in {@link #preProcess}, before {@code C_Invoice_Post}, which is
 * the one that turns the links into {@code M_MatchInv} / {@code M_MatchPO}.
 *
 * <p>Hooks run in no guaranteed order and a {@code preProcess} refusal by ANOTHER hook (or the BP
 * currency check that follows them all) returns without rolling back; the writes of this hook are
 * therefore discarded by {@link InvoiceCompletionService} on any non-success. The classic window
 * keeps that residual risk. An unexpected failure here is NOT turned into an {@link OBError}: it
 * propagates, so the completion fails as a whole and is rolled back.
 */
@ApplicationScoped
public class InvoiceCompletionMatchingHook implements ProcessInvoiceHook {

  private static final String ACTION_COMPLETE = "CO";
  private static final String STATUS_DRAFT = "DR";
  /** {@code C_DocType.DocBaseType} of a standard purchase invoice ({@code APC} is a credit memo). */
  private static final String DOC_BASE_TYPE_PURCHASE_INVOICE = "API";

  @Override
  public OBError preProcess(Invoice invoice, String strDocAction) {
    // Structure first (cheap, no lookup); the flag, which resolves the account, last.
    if (applies(invoice, strDocAction) && PurchaseInvoiceAutoMatchingFlag.isEnabled()) {
      PurchaseInvoiceMatchingService.match(invoice);
    }
    return null;
  }

  @Override
  public OBError postProcess(Invoice invoice, String strDocAction) {
    return null;
  }

  /**
   * Whether the completion of this invoice is one the matching applies to: a complete action on a
   * draft purchase invoice whose target document type has base type {@code API}.
   */
  static boolean applies(Invoice invoice, String strDocAction) {
    if (!ACTION_COMPLETE.equals(strDocAction) || invoice == null || invoice.isSalesTransaction()
        || !STATUS_DRAFT.equals(invoice.getDocumentStatus())) {
      return false;
    }
    DocumentType docType = invoice.getTransactionDocument();
    return docType != null && !RectificativeSupport.isCorrective(docType)
        && DOC_BASE_TYPE_PURCHASE_INVOICE.equals(docType.getDocumentCategory());
  }
}
