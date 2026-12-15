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

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.Date;

import org.apache.commons.lang3.StringUtils;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.common.currency.Currency;
import org.openbravo.model.common.enterprise.Organization;

import com.etendoerp.go.schemaforge.DefaultTaxResolver.Determination;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.DocCurrency;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.Tax;

/**
 * Small pure mappings of {@link PurchaseInvoiceOcrLookups}: a tax determination to the OCR tax, a
 * currency to its description, the invoice date to the day the tax rule reads, and the organization a
 * document is looked up in.
 */
final class PurchaseInvoiceOcrHelpers {

  private PurchaseInvoiceOcrHelpers() {
  }

  static Tax tax(Determination determination) {
    return new Tax(determination.taxId(), determination.taxName(), determination.rate());
  }

  /** Start of day in the server timezone, as {@code defaultTax} reads {@code invoiceDate}; today when blank. */
  static Date dateOf(String isoDate) {
    if (StringUtils.isBlank(isoDate)) {
      return new Date();
    }
    try {
      return Date.from(LocalDate.parse(isoDate.trim()).atStartOfDay(ZoneId.systemDefault())
          .toInstant());
    } catch (DateTimeParseException e) {
      return new Date();
    }
  }

  /** The document's organization when given and visible to the tenant, else the session's. */
  static Organization documentOrganization(String organizationId, OBContext context) {
    if (!StringUtils.isBlank(organizationId)) {
      Organization organization = OBDal.getInstance().get(Organization.class, organizationId);
      if (organization != null && TenantOwnership.isVisibleToCurrentTenant(organization)) {
        return organization;
      }
    }
    return context.getCurrentOrganization();
  }

  static DocCurrency describe(Currency currency) {
    return new DocCurrency(currency.getId(), currency.getISOCode(), currency.getSymbol(),
        NeoCurrencyPrecision.forCurrencyId(currency.getId()).getAsInt());
  }
}
