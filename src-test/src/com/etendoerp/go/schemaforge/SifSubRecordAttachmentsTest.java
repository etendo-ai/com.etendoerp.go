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
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Date;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.openbravo.dal.service.OBDal;
import org.openbravo.module.sii.utils.SIIRecordStatus;

/**
 * Unit tests for {@link SifSubRecordAttachments}.
 *
 * <p>Coverage targets:
 * <ul>
 *   <li>blank/null invoiceId is a no-op (no DB access, no keys added)</li>
 *   <li>each of the 3 sub-record ids is injected under its own JSON key when a matching
 *       row is found</li>
 *   <li>a query that finds no row for a table simply omits that table's key</li>
 *   <li>one table's query failing (module not installed) does not prevent the other
 *       two from being injected</li>
 *   <li>SII also gets every {@code aeatsii_facturas} id, oldest first, and the record each row
 *       belongs to ({@code aeatsiiFacturaRecords}) (ETP-6284)</li>
 *   <li>Verifactu and TBAI also get every id, oldest first, and the facts of each send
 *       ({@code invoiceVerifactuRecords}, {@code tbaiSyncInvoiceRecords} with the
 *       {@code tbai_valcode} messages); a failing facts query only loses its own key (ETP-6727)</li>
 *   <li>the per-record SII state ({@code aeatsiiRecords}): latest state per record, accepted
 *       and pending flags; absent when the invoice has no identified record (ETP-6284)</li>
 *   <li>when {@code OBDal} is entirely unavailable (bare unit-test context, no live
 *       database), the exception is swallowed and no key is added</li>
 * </ul>
 *
 * @covers com.etendoerp.go.schemaforge.SifSubRecordAttachments
 */
public class SifSubRecordAttachmentsTest {

  // ── blank/null guard ────────────────────────────────────────────────────

  @Test
  public void testEnrichBlankInvoiceIdIsNoop() throws JSONException {
    JSONObject rec = new JSONObject();
    SifSubRecordAttachments.enrich(rec, "");
    assertFalse(rec.has("aeatsiiFacturaId"));
    assertFalse(rec.has("tbaiSyncInvoiceId"));
    assertFalse(rec.has("invoiceVerifactuId"));
  }

  @Test
  public void testEnrichNullInvoiceIdIsNoop() throws JSONException {
    JSONObject rec = new JSONObject();
    SifSubRecordAttachments.enrich(rec, null);
    assertFalse(rec.has("aeatsiiFacturaId"));
    assertFalse(rec.has("tbaiSyncInvoiceId"));
    assertFalse(rec.has("invoiceVerifactuId"));
  }

  // ── OBDal unavailable (no live DB in this bare unit-test context) ───────

  @Test
  public void testEnrichWithOBDalUnavailableLeavesRecordUnchanged() throws JSONException {
    JSONObject rec = new JSONObject().put("id", "inv-001");
    SifSubRecordAttachments.enrich(rec, "inv-001");
    assertFalse(rec.has("aeatsiiFacturaId"));
    assertFalse(rec.has("tbaiSyncInvoiceId"));
    assertFalse(rec.has("invoiceVerifactuId"));
    assertEquals("inv-001", rec.getString("id"));
  }

  // ── happy path: all 3 tables have a matching row ────────────────────────

  @Test
  public void testEnrichInjectsAllThreeIdsWhenAllTablesHaveRows() throws Exception {
    try (MockedStatic<OBDal> obDalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      obDalMock.when(OBDal::getReadOnlyInstance).thenReturn(dal);
      Connection conn = mock(Connection.class);
      when(dal.getConnection()).thenReturn(conn);

      stubTableQuery(conn, "aeatsii_facturas", "sii-row-001");
      stubTableQuery(conn, "tbai_syncinvoice", "tbai-row-001");
      stubTableQuery(conn, "etvfac_c_invoice_verifactu", "vf-row-001");

      JSONObject rec = new JSONObject().put("id", "inv-001");
      SifSubRecordAttachments.enrich(rec, "inv-001");

      assertEquals("sii-row-001", rec.getString("aeatsiiFacturaId"));
      assertEquals("sii-row-001", rec.getJSONArray("aeatsiiFacturaIds").getString(0));
      assertEquals("tbai-row-001", rec.getString("tbaiSyncInvoiceId"));
      assertEquals("vf-row-001", rec.getString("invoiceVerifactuId"));
    }
  }

  // ── most-recent-row resolution (retry history) ──────────────────────────

  /**
   * Guards the "most recent sub-record wins" resolution against a real, already-observed
   * production scenario (ETP-4888 QA investigation): a single invoice can accumulate
   * MULTIPLE {@code etvfac_c_invoice_verifactu} rows across retries — an earlier attempt
   * that failed pre-send validation (no AEAT response, so no attachment), followed by a
   * later successful attempt that actually reached AEAT and carries the response
   * attachment. A plain Mockito {@link ResultSet} mock cannot exercise real SQL
   * {@code ORDER BY}/{@code LIMIT} semantics, so this test instead captures the literal SQL
   * text sent to {@link PreparedStatement} for every one of the 3 tables and asserts it
   * still carries {@code ORDER BY created DESC} and {@code LIMIT 1} — the only thing
   * standing between "most recent wins" and "whichever row the DB happens to return first"
   * if a future refactor ever drops that clause.
   */
  @Test
  public void testEnrichQueriesOrderByCreatedDescLimitOneForAllThreeTables() throws Exception {
    try (MockedStatic<OBDal> obDalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      obDalMock.when(OBDal::getReadOnlyInstance).thenReturn(dal);
      Connection conn = mock(Connection.class);
      when(dal.getConnection()).thenReturn(conn);

      PreparedStatement ps = mock(PreparedStatement.class);
      when(ps.executeQuery()).thenAnswer(inv -> singleRowResultSet("some-id"));
      ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
      when(conn.prepareStatement(sqlCaptor.capture())).thenReturn(ps);

      JSONObject rec = new JSONObject().put("id", "inv-004");
      SifSubRecordAttachments.enrich(rec, "inv-004");

      // 3 latest-row lookups + per table the all-ids and per-row-facts lookups (ETP-6284,
      // ETP-6727) + the tbai_valcode messages, all oldest first and checked separately.
      java.util.List<String> queries = sqlCaptor.getAllValues().stream()
          .filter(sql -> !sql.contains(" ASC"))
          .collect(java.util.stream.Collectors.toList());
      assertEquals(3, queries.size());
      assertEquals(10, sqlCaptor.getAllValues().size());
      for (String sql : queries) {
        assertTrue("Query must order by created DESC to pick the most recent retry: " + sql,
            sql.contains("ORDER BY created DESC"));
        assertTrue("Query must be limited to 1 row: " + sql, sql.contains("LIMIT 1"));
        assertTrue("Query must filter to active rows only: " + sql, sql.contains("isactive = 'Y'"));
      }
    }
  }

  // ── every SII sub-record (F1 + one F5 per DUA) — ETP-6284 ────────────────

  @Test
  public void testEnrichInjectsEveryAeatsiiFacturaIdOldestFirst() throws Exception {
    try (MockedStatic<OBDal> obDalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      obDalMock.when(OBDal::getReadOnlyInstance).thenReturn(dal);
      Connection conn = mock(Connection.class);
      when(dal.getConnection()).thenReturn(conn);
      when(conn.prepareStatement(anyString())).thenAnswer(inv -> emptyStatement());

      PreparedStatement allPs = mock(PreparedStatement.class);
      ResultSet allRs = mock(ResultSet.class);
      when(allRs.next()).thenReturn(true, true, true, false);
      when(allRs.getString(1)).thenReturn("sii-f1", "sii-f5-a", "sii-f5-b");
      when(allPs.executeQuery()).thenReturn(allRs);
      when(conn.prepareStatement(
          Mockito.argThat(sql -> sql.contains("aeatsii_facturas") && sql.contains("ORDER BY created ASC")
              && !sql.contains("record_type"))))
          .thenReturn(allPs);

      JSONObject rec = new JSONObject().put("id", "inv-005");
      SifSubRecordAttachments.enrich(rec, "inv-005");

      JSONArray ids = rec.getJSONArray("aeatsiiFacturaIds");
      assertEquals(3, ids.length());
      assertEquals("sii-f1", ids.getString(0));
      assertEquals("sii-f5-a", ids.getString(1));
      assertEquals("sii-f5-b", ids.getString(2));
      assertFalse("TBAI without rows has no list key", rec.has("tbaiSyncInvoiceIds"));
      assertFalse("Verifactu without rows has no list key", rec.has("invoiceVerifactuIds"));
    }
  }

  // ── the record each SII row (and so each attachment) belongs to — ETP-6284 ──

  @Test
  public void testEnrichInjectsTheRecordOfEveryAeatsiiFacturaRowOldestFirst() throws Exception {
    try (MockedStatic<OBDal> obDalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      obDalMock.when(OBDal::getReadOnlyInstance).thenReturn(dal);
      Connection conn = mock(Connection.class);
      when(dal.getConnection()).thenReturn(conn);
      when(conn.prepareStatement(anyString())).thenAnswer(inv -> emptyStatement());

      PreparedStatement rowsPs = mock(PreparedStatement.class);
      ResultSet rowsRs = mock(ResultSet.class);
      when(rowsRs.next()).thenReturn(true, true, false);
      when(rowsRs.getString(1)).thenReturn("sii-f1", "sii-f5");
      when(rowsRs.getString(2)).thenReturn("F1", "F5");
      when(rowsRs.getString(3)).thenReturn("FWD-77", "26ES0001");
      when(rowsRs.getString(4)).thenReturn("CO", "IN");
      when(rowsRs.getString(5)).thenReturn(null, "1117 NIF no identificado");
      when(rowsPs.executeQuery()).thenReturn(rowsRs);
      when(conn.prepareStatement(Mockito.argThat(sql -> sql.contains("record_type")
          && sql.contains("aeatsii_facturas") && sql.contains("isactive = 'Y'")
          && sql.contains("ORDER BY created ASC")))).thenReturn(rowsPs);

      JSONObject rec = new JSONObject().put("id", "inv-007");
      SifSubRecordAttachments.enrich(rec, "inv-007");

      JSONArray rows = rec.getJSONArray("aeatsiiFacturaRecords");
      assertEquals(2, rows.length());
      JSONObject f1 = rows.getJSONObject(0);
      assertEquals("sii-f1", f1.getString("id"));
      assertEquals("F1", f1.getString("recordType"));
      assertEquals("FWD-77", f1.getString("recordNumber"));
      assertEquals("CO", f1.getString("status"));
      assertEquals("", f1.getString("errorMessage"));
      JSONObject f5 = rows.getJSONObject(1);
      assertEquals("sii-f5", f5.getString("id"));
      assertEquals("F5", f5.getString("recordType"));
      assertEquals("IN", f5.getString("status"));
      assertEquals("1117 NIF no identificado", f5.getString("errorMessage"));
    }
  }

  @Test
  public void testEnrichKeepsAeatsiiFacturaIdsWhenTheRecordColumnsAreMissing() throws Exception {
    try (MockedStatic<OBDal> obDalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      obDalMock.when(OBDal::getReadOnlyInstance).thenReturn(dal);
      Connection conn = mock(Connection.class);
      when(dal.getConnection()).thenReturn(conn);
      stubTableQuery(conn, "aeatsii_facturas", "sii-row-001");
      // An SII module that predates record identification has no record_type column.
      when(conn.prepareStatement(contains("record_type")))
          .thenThrow(new SQLException("column \"record_type\" does not exist"));

      JSONObject rec = new JSONObject().put("id", "inv-008");
      SifSubRecordAttachments.enrich(rec, "inv-008");

      assertEquals("sii-row-001", rec.getJSONArray("aeatsiiFacturaIds").getString(0));
      assertFalse(rec.has("aeatsiiFacturaRecords"));
    }
  }

  // ── per-record SII state (F1 + F5) — ETP-6284 ────────────────────────────

  @Test
  public void testToJsonListsTheLatestStateOfEachRecordWithItsFlags() throws Exception {
    SIIRecordStatus.History history = SIIRecordStatus.of(Arrays.asList(
        new SIIRecordStatus.Row("F5", "26ES0001", "CO", "", "A0", new Date(1000L)),
        new SIIRecordStatus.Row("F1", "FWD-77", "IN", "1117 NIF", "A0", new Date(2000L))));

    JSONArray records = SifSubRecordAttachments.toJson(history);

    assertEquals(2, records.length());
    JSONObject f5 = records.getJSONObject(0);
    assertEquals("F5", f5.getString("type"));
    assertEquals("26ES0001", f5.getString("number"));
    assertEquals("CO", f5.getString("estado"));
    assertTrue(f5.getBoolean("accepted"));
    assertFalse(f5.getBoolean("pending"));
    assertEquals("1970-01-01T00:00:01Z", f5.getString("created"));
    JSONObject f1 = records.getJSONObject(1);
    assertEquals("F1", f1.getString("type"));
    assertEquals("1117 NIF", f1.getString("motivo"));
    assertFalse(f1.getBoolean("accepted"));
    assertTrue(f1.getBoolean("pending"));
  }

  @Test
  public void testToJsonOfAnInvoiceWithoutIdentifiedRecordsIsEmpty() throws Exception {
    assertEquals(0, SifSubRecordAttachments.toJson(null).length());
  }

  @Test
  public void testEnrichWithoutDalLeavesRecordsOut() throws Exception {
    try (MockedStatic<OBDal> obDalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      obDalMock.when(OBDal::getReadOnlyInstance).thenReturn(dal);
      when(dal.getConnection()).thenReturn(mock(Connection.class));

      JSONObject rec = new JSONObject().put("id", "inv-006");
      SifSubRecordAttachments.enrich(rec, "inv-006");

      assertFalse(rec.has("aeatsiiRecords"));
    }
  }

  // ── no matching row for any table ───────────────────────────────────────

  @Test
  public void testEnrichSkipsAllTablesWhenNoRowsFound() throws Exception {
    try (MockedStatic<OBDal> obDalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      obDalMock.when(OBDal::getReadOnlyInstance).thenReturn(dal);
      Connection conn = mock(Connection.class);
      when(dal.getConnection()).thenReturn(conn);

      PreparedStatement ps = mock(PreparedStatement.class);
      ResultSet rs = mock(ResultSet.class);
      when(rs.next()).thenReturn(false);
      when(ps.executeQuery()).thenReturn(rs);
      when(conn.prepareStatement(anyString())).thenReturn(ps);

      JSONObject rec = new JSONObject().put("id", "inv-002");
      SifSubRecordAttachments.enrich(rec, "inv-002");

      assertFalse(rec.has("aeatsiiFacturaId"));
      assertFalse(rec.has("aeatsiiFacturaIds"));
      assertFalse(rec.has("aeatsiiFacturaRecords"));
      assertFalse(rec.has("tbaiSyncInvoiceId"));
      assertFalse(rec.has("tbaiSyncInvoiceIds"));
      assertFalse(rec.has("tbaiSyncInvoiceRecords"));
      assertFalse(rec.has("invoiceVerifactuId"));
      assertFalse(rec.has("invoiceVerifactuIds"));
      assertFalse(rec.has("invoiceVerifactuRecords"));
    }
  }

  // ── one table's module not installed does not block the others ────────

  @Test
  public void testEnrichOneTableThrowingDoesNotBlockOthers() throws Exception {
    try (MockedStatic<OBDal> obDalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      obDalMock.when(OBDal::getReadOnlyInstance).thenReturn(dal);
      Connection conn = mock(Connection.class);
      when(dal.getConnection()).thenReturn(conn);

      // Simulate the TBAI module not being installed: its table lookup throws.
      when(conn.prepareStatement(contains("tbai_syncinvoice")))
          .thenThrow(new SQLException("relation \"tbai_syncinvoice\" does not exist"));

      stubTableQuery(conn, "aeatsii_facturas", "sii-row-001");
      stubTableQuery(conn, "etvfac_c_invoice_verifactu", "vf-row-001");

      JSONObject rec = new JSONObject().put("id", "inv-003");
      SifSubRecordAttachments.enrich(rec, "inv-003");

      assertEquals("sii-row-001", rec.getString("aeatsiiFacturaId"));
      assertFalse(rec.has("tbaiSyncInvoiceId"));
      assertEquals("vf-row-001", rec.getString("invoiceVerifactuId"));
    }
  }

  // ── every Verifactu / TBAI send — ETP-6727 ───────────────────────────────

  @Test
  public void testEnrichInjectsEveryVerifactuSendOldestFirstWithItsFacts() throws Exception {
    try (MockedStatic<OBDal> obDalMock = Mockito.mockStatic(OBDal.class)) {
      Connection conn = mockConnection(obDalMock);

      PreparedStatement idsPs = mock(PreparedStatement.class);
      ResultSet idsRs = mock(ResultSet.class);
      when(idsRs.next()).thenReturn(true, true, true, false);
      when(idsRs.getString(1)).thenReturn("vf-invalid", "vf-alta", "vf-baja");
      when(idsPs.executeQuery()).thenReturn(idsRs);
      when(conn.prepareStatement(Mockito.argThat(sql -> sql != null && sql.contains("etvfac_c_invoice_verifactu")
          && sql.contains("ORDER BY created ASC") && !sql.contains("type_operation"))))
          .thenReturn(idsPs);

      PreparedStatement rowsPs = mock(PreparedStatement.class);
      ResultSet rowsRs = mock(ResultSet.class);
      when(rowsRs.next()).thenReturn(true, true, true, false);
      when(rowsRs.getString(1)).thenReturn("vf-invalid", "vf-alta", "vf-baja");
      when(rowsRs.getString(2)).thenReturn("AL", "AL", "BA");
      when(rowsRs.getString(3)).thenReturn("IN", "AC", "AC");
      when(rowsRs.getString(4)).thenReturn(null, null, null);
      when(rowsRs.getString(5)).thenReturn("Seleccione una causa de exención", null, null);
      when(rowsRs.getString(6)).thenReturn("N", "Y", "N");
      when(rowsRs.getTimestamp(7)).thenReturn(new java.sql.Timestamp(1000L), null,
          new java.sql.Timestamp(3000L));
      when(rowsPs.executeQuery()).thenReturn(rowsRs);
      when(conn.prepareStatement(Mockito.argThat(sql -> sql != null && sql.contains("type_operation")
          && sql.contains("isactive = 'Y'") && sql.contains("ORDER BY created ASC"))))
          .thenReturn(rowsPs);

      JSONObject rec = new JSONObject().put("id", "inv-010");
      SifSubRecordAttachments.enrich(rec, "inv-010");

      JSONArray ids = rec.getJSONArray("invoiceVerifactuIds");
      assertEquals(3, ids.length());
      assertEquals("vf-invalid", ids.getString(0));
      assertEquals("vf-baja", ids.getString(2));
      JSONArray rows = rec.getJSONArray("invoiceVerifactuRecords");
      assertEquals(3, rows.length());
      JSONObject invalid = rows.getJSONObject(0);
      assertEquals("vf-invalid", invalid.getString("id"));
      assertEquals("AL", invalid.getString("operationType"));
      assertEquals("IN", invalid.getString("status"));
      assertEquals("", invalid.getString("errorCode"));
      assertEquals("Seleccione una causa de exención", invalid.getString("errorMessage"));
      assertFalse(invalid.getBoolean("subsanation"));
      assertEquals("1970-01-01T00:00:01Z", invalid.getString("created"));
      JSONObject alta = rows.getJSONObject(1);
      assertTrue(alta.getBoolean("subsanation"));
      assertEquals("", alta.getString("errorMessage"));
      assertFalse("a null created is omitted", alta.has("created"));
      JSONObject baja = rows.getJSONObject(2);
      assertEquals("BA", baja.getString("operationType"));
      assertEquals("AC", baja.getString("status"));
    }
  }

  @Test
  public void testEnrichKeepsVerifactuIdsWhenTheFactsQueryFails() throws Exception {
    try (MockedStatic<OBDal> obDalMock = Mockito.mockStatic(OBDal.class)) {
      Connection conn = mockConnection(obDalMock);
      stubTableQuery(conn, "etvfac_c_invoice_verifactu", "vf-row-001");
      // An older Verifactu module without code_error: only the facts query fails.
      when(conn.prepareStatement(contains("code_error")))
          .thenThrow(new SQLException("column \"code_error\" does not exist"));

      JSONObject rec = new JSONObject().put("id", "inv-011");
      SifSubRecordAttachments.enrich(rec, "inv-011");

      assertEquals("vf-row-001", rec.getString("invoiceVerifactuId"));
      assertEquals("vf-row-001", rec.getJSONArray("invoiceVerifactuIds").getString(0));
      assertFalse(rec.has("invoiceVerifactuRecords"));
    }
  }

  @Test
  public void testEnrichInjectsEveryTbaiSendWithItsValidationMessages() throws Exception {
    try (MockedStatic<OBDal> obDalMock = Mockito.mockStatic(OBDal.class)) {
      Connection conn = mockConnection(obDalMock);
      stubTbaiRows(conn);

      PreparedStatement valPs = mock(PreparedStatement.class);
      ResultSet valRs = mock(ResultSet.class);
      when(valRs.next()).thenReturn(true, true, true, false);
      when(valRs.getString(1)).thenReturn("tbai-rejected", "tbai-rejected", "tbai-received");
      when(valRs.getString(2)).thenReturn("1", "4", "9");
      when(valRs.getString(3)).thenReturn("Certificado incorrecto", "NIF no censado",
          "AVISO: Posible error de encadenamiento");
      when(valPs.executeQuery()).thenReturn(valRs);
      when(conn.prepareStatement(contains("tbai_valcode"))).thenReturn(valPs);

      JSONObject rec = new JSONObject().put("id", "inv-012");
      SifSubRecordAttachments.enrich(rec, "inv-012");

      JSONArray ids = rec.getJSONArray("tbaiSyncInvoiceIds");
      assertEquals(2, ids.length());
      assertEquals("tbai-rejected", ids.getString(0));
      assertEquals("tbai-received", ids.getString(1));
      JSONArray rows = rec.getJSONArray("tbaiSyncInvoiceRecords");
      JSONObject rejected = rows.getJSONObject(0);
      assertEquals("tbai-rejected", rejected.getString("id"));
      assertEquals("Rechazado", rejected.getString("status"));
      assertEquals("01", rejected.getString("statusCode"));
      assertEquals("1 - Certificado incorrecto\n4 - NIF no censado",
          rejected.getString("errorMessage"));
      JSONObject received = rows.getJSONObject(1);
      assertEquals("Recibido", received.getString("status"));
      assertEquals("9 - AVISO: Posible error de encadenamiento", received.getString("errorMessage"));
      assertEquals("1970-01-01T00:00:02Z", received.getString("created"));
    }
  }

  @Test
  public void testEnrichKeepsTbaiSendsWhenTheValidationMessagesFail() throws Exception {
    try (MockedStatic<OBDal> obDalMock = Mockito.mockStatic(OBDal.class)) {
      Connection conn = mockConnection(obDalMock);
      stubTbaiRows(conn);
      when(conn.prepareStatement(contains("tbai_valcode")))
          .thenThrow(new SQLException("relation \"tbai_valcode\" does not exist"));

      JSONObject rec = new JSONObject().put("id", "inv-013");
      SifSubRecordAttachments.enrich(rec, "inv-013");

      JSONArray rows = rec.getJSONArray("tbaiSyncInvoiceRecords");
      assertEquals(2, rows.length());
      assertEquals("", rows.getJSONObject(0).getString("errorMessage"));
      assertEquals("Recibido", rows.getJSONObject(1).getString("status"));
    }
  }

  private static Connection mockConnection(MockedStatic<OBDal> obDalMock) throws SQLException {
    OBDal dal = mock(OBDal.class);
    obDalMock.when(OBDal::getReadOnlyInstance).thenReturn(dal);
    Connection conn = mock(Connection.class);
    when(dal.getConnection()).thenReturn(conn);
    when(conn.prepareStatement(anyString())).thenAnswer(inv -> emptyStatement());
    return conn;
  }

  /** Two tbai_syncinvoice sends: a rejected one, then an accepted retry. */
  private static void stubTbaiRows(Connection conn) throws SQLException {
    PreparedStatement idsPs = mock(PreparedStatement.class);
    when(idsPs.executeQuery()).thenAnswer(inv -> {
      ResultSet rs = mock(ResultSet.class);
      when(rs.next()).thenReturn(true, true, false);
      when(rs.getString(1)).thenReturn("tbai-rejected", "tbai-received");
      return rs;
    });
    when(conn.prepareStatement(Mockito.argThat(sql -> sql != null && sql.startsWith("SELECT tbai_syncinvoice_id FROM")
        && sql.contains("ORDER BY created ASC")))).thenReturn(idsPs);

    PreparedStatement rowsPs = mock(PreparedStatement.class);
    ResultSet rowsRs = mock(ResultSet.class);
    when(rowsRs.next()).thenReturn(true, true, false);
    when(rowsRs.getString(1)).thenReturn("tbai-rejected", "tbai-received");
    when(rowsRs.getString(2)).thenReturn("Rechazado", "Recibido");
    when(rowsRs.getString(3)).thenReturn("01", "00");
    when(rowsRs.getTimestamp(4)).thenReturn(new java.sql.Timestamp(1000L),
        new java.sql.Timestamp(2000L));
    when(rowsPs.executeQuery()).thenReturn(rowsRs);
    when(conn.prepareStatement(Mockito.argThat(sql -> sql != null && sql.contains("estado, descripcion")
        && sql.contains("FROM tbai_syncinvoice")))).thenReturn(rowsPs);
  }

  // ── helpers ──────────────────────────────────────────────────────────────

  private static void stubTableQuery(Connection conn, String tableName, String returnedId)
      throws SQLException {
    PreparedStatement ps = mock(PreparedStatement.class);
    when(ps.executeQuery()).thenAnswer(inv -> singleRowResultSet(returnedId));
    when(conn.prepareStatement(contains(tableName))).thenReturn(ps);
  }

  /** A fresh one-row result set per query, so a reader that loops on next() terminates. */
  private static ResultSet singleRowResultSet(String returnedId) throws SQLException {
    ResultSet rs = mock(ResultSet.class);
    when(rs.next()).thenReturn(true, false);
    when(rs.getString(1)).thenReturn(returnedId);
    return rs;
  }

  private static PreparedStatement emptyStatement() throws SQLException {
    PreparedStatement ps = mock(PreparedStatement.class);
    ResultSet rs = mock(ResultSet.class);
    when(rs.next()).thenReturn(false);
    when(ps.executeQuery()).thenReturn(rs);
    return ps;
  }
}
