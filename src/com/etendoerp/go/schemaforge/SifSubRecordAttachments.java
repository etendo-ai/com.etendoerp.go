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

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.common.invoice.Invoice;
import org.openbravo.module.sii.utils.SIIRecordStatus;

/**
 * ETP-4888 — Resolves the most recent fiscal sub-record id for an invoice, so the frontend
 * SIF tab's "Adjuntos" sections can point the generic attachments endpoint
 * ({@code GET /sws/neo/attachments/{tableName}/{recordId}}) at the record that actually
 * carries the fiscal XML.
 *
 * <p>Confirmed via live DB inspection on a real Verifactu send: SII and TBAI attach their
 * outbound/response XML to a fiscal sub-record — {@code aeatsii_facturas} and
 * {@code tbai_syncinvoice} respectively — not to {@code C_Invoice} itself. Verifactu's AEAT
 * response leg does the same, via {@code etvfac_c_invoice_verifactu}; Verifactu's outbound-send
 * leg already attaches directly to {@code C_Invoice} (via {@code GenerateRF#saveInvoiceXML}) and
 * needs no support here.
 *
 * <p>{@code aeatsii_payment} (keyed on {@code fin_payment_id}) and
 * {@code aeatsii_cash_receipt_data} (keyed on {@code aeatsii_cash_receipt_id}) were investigated
 * and confirmed NOT to carry a {@code c_invoice_id} column — they back different windows
 * (Payment / Cash Receipt SII sends) and are out of scope for the sales-invoice window.
 *
 * <p>ETP-6727: TBAI's {@code tbai_syncinvoice} row carries ONE file, the signed TicketBAI request
 * XML ({@code TBAI_<n>_Factura N° <doc>}); the Diputación's answer is not stored as a file, it lives
 * in the row itself ({@code estado} Recibido/Rechazado/Error, {@code descripcion} 00/01) and in its
 * {@code tbai_valcode} children (one code + message per validation result, warnings included).
 * Nothing TBAI-related is attached to {@code C_Invoice}.
 *
 * <p>Extracted as a standalone helper (mirroring {@link InvoiceExemptTaxes}) so the shared
 * invoice header handlers do not grow past their method budget. Every lookup is independent and
 * fails safely: if a fiscal module is not installed the underlying table does not exist (or an
 * older module lacks a column), the resulting exception is caught and logged, and only the
 * corresponding key is omitted from the record.
 */
final class SifSubRecordAttachments {

  private static final Logger log = LogManager.getLogger(SifSubRecordAttachments.class);

  private static final String FIELD_AEATSII_FACTURA_ID = "aeatsiiFacturaId";
  private static final String FIELD_AEATSII_FACTURA_IDS = "aeatsiiFacturaIds";
  private static final String FIELD_AEATSII_RECORDS = "aeatsiiRecords";
  private static final String FIELD_AEATSII_FACTURA_RECORDS = "aeatsiiFacturaRecords";
  private static final String FIELD_TBAI_SYNC_INVOICE_ID = "tbaiSyncInvoiceId";
  private static final String FIELD_TBAI_SYNC_INVOICE_IDS = "tbaiSyncInvoiceIds";
  private static final String FIELD_TBAI_SYNC_INVOICE_RECORDS = "tbaiSyncInvoiceRecords";
  private static final String FIELD_INVOICE_VERIFACTU_ID = "invoiceVerifactuId";
  private static final String FIELD_INVOICE_VERIFACTU_IDS = "invoiceVerifactuIds";
  private static final String FIELD_INVOICE_VERIFACTU_RECORDS = "invoiceVerifactuRecords";

  private static final String TABLE_TBAI = "tbai_syncinvoice";
  private static final String PK_TBAI = "tbai_syncinvoice_id";
  private static final String TABLE_VERIFACTU = "etvfac_c_invoice_verifactu";
  private static final String PK_VERIFACTU = "etvfac_c_invoice_verifactu_id";

  private static final String KEY_ID = "id";
  private static final String KEY_STATUS = "status";
  private static final String KEY_ERROR_MESSAGE = "errorMessage";
  private static final String KEY_CREATED = "created";

  private static final String MSG_COULD_NOT_RESOLVE = "Could not resolve {} for invoice {}: {}";
  private static final String SQL_SELECT = "SELECT ";
  private static final String SQL_WHERE_ACTIVE_OLDEST_FIRST =
      " WHERE c_invoice_id = ? AND isactive = 'Y' ORDER BY created ASC";

  /** Maps the current row of a result set to its JSON object. */
  @FunctionalInterface
  interface RowMapper {
    /**
     * Maps the row the result set is positioned on.
     *
     * @param rs the result set, already positioned on a row
     * @return the JSON object for that row
     * @throws SQLException  if a column cannot be read
     * @throws JSONException if the object cannot be built
     */
    JSONObject map(ResultSet rs) throws SQLException, JSONException;
  }

  private SifSubRecordAttachments() {
  }

  /**
   * Injects {@code aeatsiiFacturaId}, {@code tbaiSyncInvoiceId}, and {@code invoiceVerifactuId}
   * into the record — the id of the most recent ({@code created DESC}) active row in
   * {@code aeatsii_facturas}, {@code tbai_syncinvoice}, and {@code etvfac_c_invoice_verifactu}
   * respectively, for the given invoice. Only meaningful in detail view (single record); do not
   * call for list responses.
   *
   * <p>ETP-6284: SII additionally gets {@code aeatsiiFacturaIds} — every active
   * {@code aeatsii_facturas} id of the invoice, oldest first. A purchase invoice with DUA import
   * lines is sent as one F1 plus one F5 per DUA, each its own row with its own request/response
   * XML, so the single most-recent id hid all but the last record's files. Plain ids are returned
   * (rows written before record identification carry no type/number). It also gets
   * {@code aeatsiiRecords}, the latest state of each identified record
   * ({@link #injectSiiRecords}), and {@code aeatsiiFacturaRecords}, the record each
   * {@code aeatsii_facturas} row belongs to ({@link #injectSiiRowRecords}), so the SIF tab can show
   * on every attachment the type and state of the send it came from. {@code aeatsiiFacturaId} is
   * kept for compatibility.
   *
   * <p>ETP-6727: Verifactu and TBAI get the same treatment. Every send writes its own row (an
   * alta, a later anulación, a subsanación; a TBAI retry after a rejection), each carrying its own
   * files, so the single most-recent id showed only the last send's files.
   * {@code invoiceVerifactuIds} / {@code tbaiSyncInvoiceIds} hold every active id, oldest first,
   * and {@code invoiceVerifactuRecords} ({@link #injectVerifactuRowRecords}) /
   * {@code tbaiSyncInvoiceRecords} ({@link #injectTbaiRowRecords}) the facts of each send. The
   * single-id keys are kept for compatibility.
   *
   * @param rec       the invoice record JSON object; modified in-place
   * @param invoiceId the C_Invoice id
   */
  static void enrich(JSONObject rec, String invoiceId) {
    if (StringUtils.isBlank(invoiceId)) {
      return;
    }
    injectLatestId(rec, FIELD_AEATSII_FACTURA_ID, "aeatsii_facturas", "aeatsii_facturas_id", invoiceId);
    injectAllIds(rec, FIELD_AEATSII_FACTURA_IDS, "aeatsii_facturas", "aeatsii_facturas_id", invoiceId);
    injectSiiRowRecords(rec, invoiceId);
    injectSiiRecords(rec, invoiceId);
    injectLatestId(rec, FIELD_TBAI_SYNC_INVOICE_ID, TABLE_TBAI, PK_TBAI, invoiceId);
    injectAllIds(rec, FIELD_TBAI_SYNC_INVOICE_IDS, TABLE_TBAI, PK_TBAI, invoiceId);
    injectTbaiRowRecords(rec, invoiceId);
    injectLatestId(rec, FIELD_INVOICE_VERIFACTU_ID, TABLE_VERIFACTU, PK_VERIFACTU, invoiceId);
    injectAllIds(rec, FIELD_INVOICE_VERIFACTU_IDS, TABLE_VERIFACTU, PK_VERIFACTU, invoiceId);
    injectVerifactuRowRecords(rec, invoiceId);
  }

  /**
   * ETP-6284 — injects {@code aeatsiiRecords}: the latest state of each SII record of the invoice
   * (an import invoice with DUA is the forwarder F1 plus one F5 per DUA), as the SII module's
   * {@link SIIRecordStatus} computes it, so the SIF tab can apply the same send and
   * registral rules the backend applies. Omitted when the invoice has no identified record (sent
   * before records were identified, or not sent): the SPA then falls back to the header status.
   * Fails safe like the other lookups.
   */
  private static void injectSiiRecords(JSONObject rec, String invoiceId) {
    try {
      Invoice invoice = OBDal.getInstance().get(Invoice.class, invoiceId);
      if (invoice == null) {
        return;
      }
      JSONArray records = toJson(SIIRecordStatus.historyOf(invoice));
      if (records.length() > 0) {
        rec.put(FIELD_AEATSII_RECORDS, records);
      }
    } catch (Exception | LinkageError e) {
      log.debug(MSG_COULD_NOT_RESOLVE, FIELD_AEATSII_RECORDS, invoiceId,
          e.getMessage());
    }
  }

  /**
   * One object per record, in the order the records first appeared: {@code type},
   * {@code number}, {@code estado}, {@code motivo}, {@code comunicacion}, {@code created} (ISO-8601
   * instant), {@code accepted} (latest state CO/AE) and {@code pending} (never reached the AEAT:
   * "Enviar a SII" sends it again as A0).
   *
   * @param history the invoice record history; {@code null} yields an empty array
   */
  static JSONArray toJson(SIIRecordStatus.History history) throws org.codehaus.jettison.json.JSONException {
    JSONArray records = new JSONArray();
    if (history == null) {
      return records;
    }
    Set<SIIRecordStatus.RecordKey> pending = history.getPendingKeys();
    for (SIIRecordStatus.Row row : history.getLatestRows()) {
      SIIRecordStatus.RecordKey key = row.getKey();
      JSONObject json = new JSONObject();
      json.put("type", key.getType());
      json.put("number", key.getNumber());
      json.put("estado", StringUtils.defaultString(row.getStatus()));
      json.put("motivo", StringUtils.defaultString(row.getReason()));
      json.put("comunicacion", StringUtils.defaultString(row.getCommunication()));
      if (row.getCreated() != null) {
        json.put(KEY_CREATED, DateTimeFormatter.ISO_INSTANT.format(row.getCreated().toInstant()));
      }
      json.put("accepted", SIIRecordStatus.isAccepted(row.getStatus()));
      json.put("pending", pending.contains(key));
      records.put(json);
    }
    return records;
  }

  /**
   * ETP-6284 — injects {@code aeatsiiFacturaRecords}: one object per active {@code aeatsii_facturas}
   * row of the invoice, oldest first, with {@code id} (the row id, which is the
   * {@code c_file.ad_record_id} of the request/response XML attached to it), {@code recordType},
   * {@code recordNumber}, {@code status} (estado code) and {@code errorMessage} (the AEAT motivo).
   * Each row is one send attempt of one record, so an attachment shows the state of the attempt
   * that produced it. Queried apart from {@link #injectAllIds} on purpose: on an SII module that
   * predates record identification the {@code record_type} column does not exist, this query
   * fails, and only this key is lost (the attachment list keeps working).
   */
  private static void injectSiiRowRecords(JSONObject rec, String invoiceId) {
    String sql = "SELECT aeatsii_facturas_id, record_type, record_number, estado, motivo"
        + " FROM aeatsii_facturas WHERE c_invoice_id = ? AND isactive = 'Y' ORDER BY created ASC";
    JSONArray rows = queryRows(sql, invoiceId, FIELD_AEATSII_FACTURA_RECORDS, rs -> {
      JSONObject row = new JSONObject();
      row.put(KEY_ID, rs.getString(1));
      row.put("recordType", StringUtils.defaultString(rs.getString(2)));
      row.put("recordNumber", StringUtils.defaultString(rs.getString(3)));
      row.put(KEY_STATUS, StringUtils.defaultString(rs.getString(4)));
      row.put(KEY_ERROR_MESSAGE, StringUtils.defaultString(rs.getString(5)));
      return row;
    });
    putIfAny(rec, FIELD_AEATSII_FACTURA_RECORDS, rows);
  }

  /**
   * ETP-6727 — injects {@code invoiceVerifactuRecords}: one object per active
   * {@code etvfac_c_invoice_verifactu} row of the invoice (one per send), oldest first, with
   * {@code id} (the {@code c_file.ad_record_id} of the AEAT response XML attached to it),
   * {@code operationType} ({@code type_operation}: AL alta, BA baja/anulación),
   * {@code status} ({@code registration_status}: AC, AE, ER, IN, PE), {@code errorCode},
   * {@code errorMessage} ({@code error_reason}), {@code subsanation} ({@code issubsanation} = Y)
   * and {@code created} (ISO-8601 instant, omitted when null). Missing strings are empty. Queried
   * apart from the id list, so a module lacking one of these columns loses only this key.
   */
  private static void injectVerifactuRowRecords(JSONObject rec, String invoiceId) {
    String sql = SQL_SELECT + PK_VERIFACTU + ", type_operation, registration_status, code_error,"
        + " error_reason, issubsanation, created FROM " + TABLE_VERIFACTU
        + SQL_WHERE_ACTIVE_OLDEST_FIRST;
    JSONArray rows = queryRows(sql, invoiceId, FIELD_INVOICE_VERIFACTU_RECORDS, rs -> {
      JSONObject row = new JSONObject();
      row.put(KEY_ID, rs.getString(1));
      row.put("operationType", StringUtils.defaultString(rs.getString(2)));
      row.put(KEY_STATUS, StringUtils.defaultString(rs.getString(3)));
      row.put("errorCode", StringUtils.defaultString(rs.getString(4)));
      row.put(KEY_ERROR_MESSAGE, StringUtils.defaultString(rs.getString(5)));
      row.put("subsanation", "Y".equals(rs.getString(6)));
      putCreated(row, rs.getTimestamp(7));
      return row;
    });
    putIfAny(rec, FIELD_INVOICE_VERIFACTU_RECORDS, rows);
  }

  /**
   * ETP-6727 — injects {@code tbaiSyncInvoiceRecords}: one object per active
   * {@code tbai_syncinvoice} row of the invoice (one per send), oldest first, with {@code id}
   * (the {@code c_file.ad_record_id} of the TicketBAI XML attached to it), {@code status}
   * ({@code estado}: Recibido, Rechazado, Error), {@code statusCode} ({@code descripcion}: 00/01),
   * {@code errorMessage} (the row's {@code tbai_valcode} results as {@code "<codigo> - <descripcion>"},
   * one per line, warnings included; empty when none) and {@code created}. The validation
   * messages come from a second query ({@link #tbaiValidationMessages}): if it fails the rows are
   * still returned, with empty messages.
   */
  private static void injectTbaiRowRecords(JSONObject rec, String invoiceId) {
    String sql = SQL_SELECT + PK_TBAI + ", estado, descripcion, created FROM " + TABLE_TBAI
        + SQL_WHERE_ACTIVE_OLDEST_FIRST;
    JSONArray rows = queryRows(sql, invoiceId, FIELD_TBAI_SYNC_INVOICE_RECORDS, rs -> {
      JSONObject row = new JSONObject();
      row.put(KEY_ID, rs.getString(1));
      row.put(KEY_STATUS, StringUtils.defaultString(rs.getString(2)));
      row.put("statusCode", StringUtils.defaultString(rs.getString(3)));
      row.put(KEY_ERROR_MESSAGE, "");
      putCreated(row, rs.getTimestamp(4));
      return row;
    });
    if (rows.length() == 0) {
      return;
    }
    Map<String, String> messages = tbaiValidationMessages(invoiceId);
    try {
      for (int i = 0; i < rows.length(); i++) {
        JSONObject row = rows.getJSONObject(i);
        String message = messages.get(row.getString(KEY_ID));
        if (message != null) {
          row.put(KEY_ERROR_MESSAGE, message);
        }
      }
      rec.put(FIELD_TBAI_SYNC_INVOICE_RECORDS, rows);
    } catch (JSONException e) {
      log.debug(MSG_COULD_NOT_RESOLVE, FIELD_TBAI_SYNC_INVOICE_RECORDS,
          invoiceId, e.getMessage());
    }
  }

  /**
   * The {@code tbai_valcode} results of every send of the invoice, by {@code tbai_syncinvoice}
   * id: {@code "<codigo> - <descripcion>"} lines in creation order. Empty on any error.
   */
  private static Map<String, String> tbaiValidationMessages(String invoiceId) {
    String sql = "SELECT v.tbai_syncinvoice_id, v.codigo, v.descripcion FROM tbai_valcode v"
        + " JOIN tbai_syncinvoice s ON s.tbai_syncinvoice_id = v.tbai_syncinvoice_id"
        + " WHERE s.c_invoice_id = ? AND v.isactive = 'Y' ORDER BY v.created ASC";
    Map<String, String> messages = new LinkedHashMap<>();
    JSONArray found = queryRows(sql, invoiceId, "tbai_valcode", rs -> {
      String code = StringUtils.trimToEmpty(rs.getString(2));
      String text = StringUtils.trimToEmpty(rs.getString(3));
      String line = code.isEmpty() || text.isEmpty() ? code + text : code + " - " + text;
      return new JSONObject().put(KEY_ID, rs.getString(1)).put("line", line);
    });
    try {
      for (int i = 0; i < found.length(); i++) {
        JSONObject entry = found.getJSONObject(i);
        String line = entry.getString("line");
        if (!line.isEmpty()) {
          messages.merge(entry.getString(KEY_ID), line, (a, b) -> a + "\n" + b);
        }
      }
    } catch (JSONException e) {
      log.debug("Could not read tbai_valcode for invoice {}: {}", invoiceId, e.getMessage());
    }
    return messages;
  }

  private static void putCreated(JSONObject row, Timestamp created) throws JSONException {
    if (created != null) {
      row.put(KEY_CREATED, DateTimeFormatter.ISO_INSTANT.format(created.toInstant()));
    }
  }

  private static void putIfAny(JSONObject rec, String jsonKey, JSONArray rows) {
    if (rows.length() == 0) {
      return;
    }
    try {
      rec.put(jsonKey, rows);
    } catch (JSONException e) {
      log.debug("Could not write {}: {}", jsonKey, e.getMessage());
    }
  }

  /**
   * Runs {@code sql} with {@code invoiceId} as its only parameter and maps every row. Fails safe:
   * a missing table or column, or any other error, is logged at debug level and yields the rows
   * read so far being discarded (an empty array), so only the caller's key is lost. The SQL is
   * built from fixed internal constants (never user input).
   */
  @SuppressWarnings("java:S2077")
  private static JSONArray queryRows(String sql, String invoiceId, String what, RowMapper mapper) {
    JSONArray rows = new JSONArray();
    try {
      Connection conn = OBDal.getReadOnlyInstance().getConnection();
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setString(1, invoiceId);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            rows.put(mapper.map(rs));
          }
        }
      }
    } catch (Exception e) {
      log.debug(MSG_COULD_NOT_RESOLVE, what, invoiceId, e.getMessage());
      return new JSONArray();
    }
    return rows;
  }

  /**
   * Looks up the most recent active row of {@code tableName} for {@code invoiceId} and, if
   * found, writes its primary key under {@code jsonKey} in {@code rec}. Table/column names are
   * fixed internal constants (never user input), so plain string concatenation into the SQL is
   * safe here.
   */
  @SuppressWarnings("java:S2077")
  private static void injectLatestId(JSONObject rec, String jsonKey, String tableName,
      String pkColumn, String invoiceId) {
    String sql = SQL_SELECT + pkColumn + " FROM " + tableName
        + " WHERE c_invoice_id = ? AND isactive = 'Y' ORDER BY created DESC LIMIT 1";
    try {
      Connection conn = OBDal.getReadOnlyInstance().getConnection();
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setString(1, invoiceId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            rec.put(jsonKey, rs.getString(1));
          }
        }
      }
    } catch (Exception e) {
      log.debug("Could not resolve {} for invoice {} (table may not be installed): {}",
          jsonKey, invoiceId, e.getMessage());
    }
  }

  /**
   * Looks up every active row of {@code tableName} for {@code invoiceId}, oldest first, and, if
   * any is found, writes their primary keys as an array under {@code jsonKey} in {@code rec}.
   * Fails safe like {@link #injectLatestId}: a missing table or any error leaves the key absent.
   */
  @SuppressWarnings("java:S2077")
  private static void injectAllIds(JSONObject rec, String jsonKey, String tableName,
      String pkColumn, String invoiceId) {
    String sql = SQL_SELECT + pkColumn + " FROM " + tableName
        + SQL_WHERE_ACTIVE_OLDEST_FIRST;
    try {
      Connection conn = OBDal.getReadOnlyInstance().getConnection();
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setString(1, invoiceId);
        try (ResultSet rs = ps.executeQuery()) {
          JSONArray ids = new JSONArray();
          while (rs.next()) {
            ids.put(rs.getString(1));
          }
          if (ids.length() > 0) {
            rec.put(jsonKey, ids);
          }
        }
      }
    } catch (Exception e) {
      log.debug("Could not resolve {} for invoice {} (table may not be installed): {}",
          jsonKey, invoiceId, e.getMessage());
    }
  }
}
