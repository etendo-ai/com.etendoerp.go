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

import static org.junit.Assert.assertEquals;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import org.junit.Test;
import org.openbravo.base.session.OBPropertiesProvider;
import org.openbravo.test.base.OBBaseTest;

/**
 * Evaluates the report's SQL expressions in PostgreSQL, because the behavior is what the real
 * expression yields, which a mock cannot observe:
 * {@link JournalEntriesReportHandler#FACT_DESCRIPTION_SQL} (regex semantics, shared with
 * {@code GeneralLedgerReportHandler}) and {@link JournalEntriesReportHandler#DC_PRIORITY_SQL}
 * (order of the lines inside an entry).
 *
 * @covers com.etendoerp.go.schemaforge.JournalEntriesReportHandler
 */
public class JournalEntriesReportHandlerDescriptionSqlIntegrationTest extends OBBaseTest {

  private static Connection connect() throws Exception {
    Properties props = OBPropertiesProvider.getInstance().getOpenbravoProperties();
    return DriverManager.getConnection(
        props.getProperty("bbdd.url") + "/" + props.getProperty("bbdd.sid"),
        props.getProperty("bbdd.user"), props.getProperty("bbdd.password"));
  }

  private static String clean(String raw) throws Exception {
    try (Connection c = connect();
        PreparedStatement ps = c.prepareStatement("SELECT " + JournalEntriesReportHandler.FACT_DESCRIPTION_SQL
            + " FROM (VALUES (?::text)) AS fa(description)")) {
      ps.setString(1, raw);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getString(1);
      }
    }
  }

  @Test
  public void bankLineKeepsThePaymentTextInParentheses() throws Exception {
    assertEquals("Invoice No.: 10000012. Order No.: 1000007",
        clean(" # Juan Perez (Invoice No.: 10000012. Order No.: 1000007)"));
  }

  @Test
  public void bankLineKeepsAMultilinePaymentText() throws Exception {
    assertEquals("Invoice No.: 1\nOrder No.: 2", clean(" # Juan Perez (Invoice No.: 1\nOrder No.: 2)"));
  }

  @Test
  public void postingPrefixWithLineNumberIsBlanked() throws Exception {
    assertEquals("", clean("10000012 # Juan Perez # 10"));
  }

  @Test
  public void postingPrefixKeepsTheUsersOwnNote() throws Exception {
    assertEquals("my note", clean("10000012 # Juan Perez # 10 (my note)"));
  }

  @Test
  public void invoiceHeaderWithBracketedPartnerNameIsStillBlanked() throws Exception {
    assertEquals("", clean("10000012 # Acme (Brand)"));
  }

  @Test
  public void plainAndBareParenthesesTextAreHandled() throws Exception {
    assertEquals("my note", clean(" (my note)"));
    assertEquals("Rent December", clean("Rent December"));
  }

  @Test
  public void debitLinesSortBeforeCreditLinesAndNegativesAfterPositives() throws Exception {
    List<String> ordered = new ArrayList<>();
    try (Connection c = connect();
        PreparedStatement ps = c.prepareStatement("SELECT fa.amtacctdr, fa.amtacctcr"
            + " FROM (VALUES (0, -5), (0, 37.50), (-5, 0), (37.50, 0)) AS fa(amtacctdr, amtacctcr)"
            + " ORDER BY " + JournalEntriesReportHandler.DC_PRIORITY_SQL);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        ordered.add(rs.getBigDecimal(1).toPlainString() + "/" + rs.getBigDecimal(2).toPlainString());
      }
    }
    assertEquals(List.of("37.50/0", "-5/0", "0/37.50", "0/-5"), ordered);
  }
}
