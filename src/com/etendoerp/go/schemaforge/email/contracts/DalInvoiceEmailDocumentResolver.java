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

package com.etendoerp.go.schemaforge.email.contracts;

import com.etendoerp.go.schemaforge.email.EmailDocumentDetail;
import com.etendoerp.go.schemaforge.email.EmailDocumentRecord;
import com.etendoerp.go.schemaforge.email.EmailDocumentRecordResolver;

import java.util.Arrays;
import java.util.Optional;

import org.apache.commons.lang3.StringUtils;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.common.businesspartner.BusinessPartner;
import org.openbravo.model.common.invoice.Invoice;

import com.etendoerp.go.portal.PortalDocumentKind;

/**
 * Resolves trusted sales invoice records for document email contracts.
 */
final class DalInvoiceEmailDocumentResolver implements EmailDocumentRecordResolver {

  /** Document type variant of a credit note: {@code sales-invoice-send.documentType.creditNote}. */
  static final String CREDIT_NOTE = "creditNote";

  DalInvoiceEmailDocumentResolver() {
  }

  @Override
  public Optional<EmailDocumentRecord> resolve(String recordId) {
    String normalizedId = StringUtils.trimToNull(recordId);
    if (normalizedId == null) {
      return Optional.empty();
    }
    Invoice invoice = OBDal.getInstance().get(Invoice.class, normalizedId);
    if (invoice == null || !Boolean.TRUE.equals(invoice.isActive())
        || !DalEmailContractDataResolver.isReadableClient(invoice.getClient().getId())) {
      return Optional.empty();
    }
    BusinessPartner businessPartner = invoice.getBusinessPartner();
    String recipientEmail = null;
    if (businessPartner != null) {
      recipientEmail = SalesDocumentEmailRecipientResolver.resolveBusinessPartnerEmail(
          businessPartner);
    }
    String recipientName = businessPartner == null ? null : businessPartner.getName();
    String amount = DalEmailContractDataResolver.formatAmount(invoice.getGrandTotalAmount(),
        invoice.getCurrency());
    return Optional.of(EmailDocumentRecord.withGeneratedDownloadLink(recipientName,
        recipientEmail,
        invoice.getId(),
        invoice.getDocumentNo(),
        amount,
        invoice.getClient().getId(),
        Arrays.asList(
            EmailDocumentDetail.date("document.detail.date", invoice.getInvoiceDate()),
            EmailDocumentDetail.date("document.detail.dueDate", invoice.getETGODueDate()),
            EmailDocumentDetail.text("document.detail.total",
                DalEmailContractDataResolver.formatDisplayAmount(invoice.getGrandTotalAmount(),
                    invoice.getCurrency()))))
        .withDocumentStatus(invoice.getDocumentStatus())
        .withBusinessPartnerId(businessPartner == null ? null : businessPartner.getId())
        // A credit note reads "Factura rectificativa" in its email, not the contract's "Factura de
        // Venta" (ETP-6209 QA): the portal's own credit-note rule, by the document type.
        .withDocumentTypeVariant(PortalDocumentKind.isCreditNote(invoice) ? CREDIT_NOTE : null));
  }
}
