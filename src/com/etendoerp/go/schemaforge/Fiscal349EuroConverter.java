/*
 *************************************************************************
 * The contents of this file are subject to the Etendo License
 * (the "License"), you may not use this file except in compliance
 * with the License.
 * You may obtain a copy of the License at
 * https://github.com/etendosoftware/etendo_core/blob/main/legal/Etendo_license.txt
 * Software distributed under the License is distributed on an
 * "AS IS" basis, WITHOUT WARRANTY OF ANY KIND, either express or
 * implied. See the License for the specific language governing rights
 * and limitations under the License.
 * All portions are Copyright (C) 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 *************************************************************************
 */
package com.etendoerp.go.schemaforge;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.List;

import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.common.invoice.Invoice;

/**
 * Converts a Modelo 349 invoice amount to euros exactly as the classic operator totals do, so the
 * "Facturas origen" rows of an operator add up to the operator's base (up to per-row rounding).
 *
 * <p>Mirrors {@code org.openbravo.module.aeat349.es.AEAT3492010ReportDao
 * #getTaxBaseAmountPerBusinessPartner}, which splits the invoices three ways:
 * <ul>
 * <li>invoice already in euros: the amount as is;</li>
 * <li>non-euro invoice WITH a document conversion rate to euros ({@code
 * CurrencyConversionRateDoc} for the invoice, {@code toCurrency} = EUR): {@code rate * amount},
 * unrounded;</li>
 * <li>non-euro invoice WITHOUT one: {@code C_CURRENCY_CONVERT(amount, invoiceCurrency, EUR,
 * accountingDate, NULL, currentClient)} — the DAO's private {@code convertCurrency}. The org
 * argument is left to its default ({@code '0'}), so only client/system-wide rates apply, and a
 * missing rate raises the database error, wrapped in an {@link IllegalStateException} like the
 * DAO does.</li>
 * </ul>
 *
 * <p>{@code AEAT303_Utility.getConvertedAmtforInvoice} is deliberately NOT used: its general-rate
 * branch passes the invoice's organization to the rate lookup, which can pick an org-specific rate
 * the 349 DAO never sees.
 *
 * <p>The caller passes the amount AFTER the DAO's per-line purchase rule (half the base of a line
 * with a non-zero tax amount), because the DAO also halves first and converts the halved sum.
 */
class Fiscal349EuroConverter {

  static final String EURO_ID = "102";

  private static final String CONVERT_SQL =
      "SELECT C_CURRENCY_CONVERT(?, ?, ?, ?, NULL, ?) FROM DUAL";

  /**
   * @return {@code amount} in euros; {@code null} only when {@code amount} is null.
   */
  BigDecimal toEuros(BigDecimal amount, Invoice inv) {
    if (amount == null || inv == null || inv.getCurrency() == null
        || EURO_ID.equals(inv.getCurrency().getId())) {
      return amount;
    }
    OBContext.setAdminMode(true);
    try {
      BigDecimal docRate = findDocumentRate(inv);
      if (docRate != null) {
        return docRate.multiply(amount);
      }
      return convertAtAccountingDate(amount, inv);
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  private BigDecimal findDocumentRate(Invoice inv) {
    List<BigDecimal> rates = OBDal.getInstance().getSession()
        .createQuery("select ccrd.rate from CurrencyConversionRateDoc ccrd"
            + " where ccrd.invoice.id = :invoiceId and ccrd.toCurrency.id = :euroId",
            BigDecimal.class)
        .setParameter("invoiceId", inv.getId())
        .setParameter("euroId", EURO_ID)
        .setMaxResults(1)
        .list();
    return rates.isEmpty() ? null : rates.get(0);
  }

  private BigDecimal convertAtAccountingDate(BigDecimal amount, Invoice inv) {
    Connection connection = OBDal.getInstance().getConnection();
    try (PreparedStatement ps = connection.prepareStatement(CONVERT_SQL)) {
      ps.setBigDecimal(1, amount);
      ps.setString(2, inv.getCurrency().getId());
      ps.setString(3, EURO_ID);
      ps.setTimestamp(4, inv.getAccountingDate() != null
          ? new Timestamp(inv.getAccountingDate().getTime()) : null);
      ps.setString(5, OBContext.getOBContext().getCurrentClient().getId());
      try (ResultSet rs = ps.executeQuery()) {
        BigDecimal converted = rs.next() ? rs.getBigDecimal(1) : null;
        // The DAO starts from ZERO too; a null result needs a client or org that does not exist,
        // since C_CURRENCY_RATE otherwise raises when no rate is found.
        return converted != null ? converted : BigDecimal.ZERO;
      }
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }
}
