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

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;

/**
 * ETP-6615: the stage of each {@code PROCESSING} row of the inbox list, so the SPA can say whether a
 * document is waiting for a worker or being read. Added to the record of the list like
 * {@link InvoiceInboxVendorState}, with no schema change and no spec field:
 * <ul>
 *   <li>{@value #KEY_STAGE} = {@value #READING}: a worker holds the row (its lease has not expired);</li>
 *   <li>{@value #KEY_STAGE} = {@value #QUEUED}: nobody does yet (never claimed, released for a retry, or
 *   its worker died and the lease ran out).</li>
 * </ul>
 * A row that is not {@code PROCESSING} gets no key. It is read, never written: {@code UPDATED}, the
 * token the edit gate compares, is untouched.
 *
 * <p>It is computed per request from the database clock, on purpose: it depends on {@code now()}, so it
 * cannot be a stored column, and it is a display hint for rows that are about to change, not a value
 * anyone filters or sorts by (the list order already puts {@code PROCESSING} rows first). The lease is
 * the worker's, never served.</p>
 */
final class InvoiceInboxStage {

  /** Response key: {@value #QUEUED} or {@value #READING}, only on a {@code PROCESSING} row. */
  static final String KEY_STAGE = "processingStage";
  static final String QUEUED = "queued";
  static final String READING = "reading";
  /** The keys added to a record, declared to the MCP projection validator. */
  static final Set<String> RESPONSE_KEYS = Set.of(KEY_STAGE);

  private static final Logger log = LogManager.getLogger(InvoiceInboxStage.class);
  private static final String PROCESSING = "PROCESSING";

  private InvoiceInboxStage() {
  }

  /**
   * Adds {@link #KEY_STAGE} to every {@code PROCESSING} record of the page, reading the leases of those
   * rows in one query (none when the page has no such row). Never throws: on a failure the page is left
   * as it came and the SPA shows the generic processing state.
   *
   * @param rows the list page's records, annotated in place
   */
  static void enrich(JSONArray rows) {
    try {
      annotate(rows, InvoiceInboxStage::readingAmong);
    } catch (RuntimeException | JSONException e) {
      log.warn("Invoice inbox list: could not add the processing stage, answering the page without it: {}",
          e.getClass().getSimpleName());
    }
  }

  /**
   * The testable core of {@link #enrich}.
   *
   * @param rows         the list page's records, annotated in place
   * @param readingAmong the ids, among the given ones, that a worker holds
   */
  static void annotate(JSONArray rows, java.util.function.Function<List<String>, Set<String>> readingAmong)
      throws JSONException {
    if (rows == null) {
      return;
    }
    List<String> processing = new ArrayList<>();
    for (int i = 0; i < rows.length(); i++) {
      JSONObject row = rows.optJSONObject(i);
      if (row != null && PROCESSING.equals(row.optString("status")) && !row.optString("id").isEmpty()) {
        processing.add(row.optString("id"));
      }
    }
    if (processing.isEmpty()) {
      return;
    }
    Set<String> reading = readingAmong.apply(processing);
    for (int i = 0; i < rows.length(); i++) {
      JSONObject row = rows.optJSONObject(i);
      if (row != null && processing.contains(row.optString("id"))) {
        row.put(KEY_STAGE, reading.contains(row.optString("id")) ? READING : QUEUED);
      }
    }
  }

  /**
   * The rows, among the given ids, that a worker holds: {@code PROCESSING} with a lease in the future
   * on the database clock. Limited to the caller's readable clients, as the list that named them was.
   */
  private static Set<String> readingAmong(List<String> ids) {
    List<?> found = OBDal.getInstance().getSession().createNativeQuery("SELECT"
        + " etgo_incoming_document_id FROM etgo_incoming_document WHERE status = 'PROCESSING'"
        + " AND processing_lease IS NOT NULL AND processing_lease > now()"
        + " AND etgo_incoming_document_id IN (:ids) AND ad_client_id IN (:clients)")
        .setParameterList("ids", ids)
        .setParameterList("clients", OBContext.getOBContext().getReadableClients()).list();
    Set<String> reading = new HashSet<>();
    for (Object id : found) {
      reading.add((String) id);
    }
    return reading;
  }
}
