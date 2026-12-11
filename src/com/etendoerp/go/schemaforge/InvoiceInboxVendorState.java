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

import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_CANDIDATES;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_HEADER;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_STATE;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_VENDOR;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.S_AMBIGUOUS;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.S_LINKED;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.S_NEW;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.S_NONE;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.VENDOR_CANDIDATE_LIMIT;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.service.OBDal;
import org.openbravo.dal.service.OBQuery;

import com.etendoerp.go.schemaforge.data.IncomingDocument;

/**
 * ETP-6361: the vendor state of each row of the inbox list, so the Proveedor cell can say, under the
 * name, what the reader made of the vendor (the design's three second lines: the tax id of a linked
 * vendor, "Proveedor nuevo", "N Coincidencias"). The state lives only in {@code CURRENT_DATA}
 * ({@code header.vendor.state} / {@code candidates}), which the list never serves (it is a large JSON
 * text), and the summary columns keep only the linked partner, so the list handler adds two keys to
 * every record of a page, with no schema change and no spec field:
 * <ul>
 *   <li>{@value #KEY_STATE}: {@code linked}, {@code new}, {@code ambiguous} or {@code none};</li>
 *   <li>{@value #KEY_CANDIDATES}: the number of candidate vendors, only with {@code ambiguous};</li>
 *   <li>{@value #KEY_CAPPED}: only with {@code ambiguous}, {@code true} when that number reached the matcher's cap
 *   ({@code InboxDocument.VENDOR_CANDIDATE_LIMIT}): there may be more, so the SPA shows "10+".</li>
 * </ul>
 *
 * <p>Rules: a row with a linked partner is {@code linked} (no document read). A {@code PROCESSING} row
 * has no state yet (no keys). A {@code CONFIRMED} row WITHOUT a partner has no key either: the vendor
 * may have been created at confirm and the stored state ({@code new}) would be a lie; the SPA then shows
 * what it has (the tax id). A row with no extracted NAME is {@code none} (the cell shows "Sin datos" without a name, so a tax id alone is not worth reading the document). For the rest,
 * the document of the page's rows is read once and its vendor section parsed; a missing or unreadable
 * document, or an {@code ambiguous} vendor with no candidates, is {@code none}. The candidate count is
 * the stored one (the matcher keeps a bounded number, hence the capped flag).</p>
 */
final class InvoiceInboxVendorState {

  private static final Logger log = LogManager.getLogger(InvoiceInboxVendorState.class);

  /** Response key: the vendor state of the row. */
  static final String KEY_STATE = "vendorState";
  /** Response key: how many vendors match, only for an {@code ambiguous} vendor. */
  static final String KEY_CANDIDATES = "vendorCandidates";
  /** Response key: {@code true} when the candidate count reached the matcher's cap (the real number may be higher). */
  static final String KEY_CAPPED = "vendorCandidatesCapped";
  /** The keys added to a record, declared to the MCP projection validator. */
  static final Set<String> RESPONSE_KEYS = Set.of(KEY_STATE, KEY_CANDIDATES, KEY_CAPPED);

  private static final String ROW_STATUS = "status";
  private static final String ROW_PARTNER = "businessPartner";
  private static final String ROW_NAME = "extractedName";
  private static final String PROCESSING = "PROCESSING";
  private static final String CONFIRMED = "CONFIRMED";
  private static final String HQL = "as d where d.id in (:ids)";

  private InvoiceInboxVendorState() {
  }

  /** A vendor state with its candidate count (0 unless {@code ambiguous}). */
  record State(String state, int candidates) {
  }

  /**
   * Adds {@link #KEY_STATE} (and {@link #KEY_CANDIDATES}) to every record of the list page, reading the
   * documents of the rows that need it in one query. Never throws: on a failure the page is left as it
   * came and the SPA shows what it has.
   *
   * @param rows the list page's records
   */
  static void enrich(JSONArray rows) {
    try {
      annotate(rows, InvoiceInboxVendorState::currentDataOf);
    } catch (RuntimeException | JSONException e) {
      log.warn("Invoice inbox list: could not add the vendor state, answering the page without it", e);
    }
  }

  /**
   * The testable core of {@link #enrich}. Two phases: every state is decided first, the page is written only
   * after, so a failure while deciding (the document read) leaves the page as it came.
   *
   * @param rows          the list page's records, annotated in place
   * @param currentDataOf the stored document by row id, for the given ids
   */
  static void annotate(JSONArray rows, Function<List<String>, Map<String, String>> currentDataOf)
      throws JSONException {
    if (rows == null) {
      return;
    }
    Map<Integer, State> decided = new LinkedHashMap<>();
    Map<Integer, String> toRead = new LinkedHashMap<>();
    for (int i = 0; i < rows.length(); i++) {
      JSONObject row = rows.optJSONObject(i);
      if (row == null) {
        continue;
      }
      State known = withoutDocument(row);
      if (known != null) {
        decided.put(i, known);
      } else if (needsDocument(row)) {
        toRead.put(i, row.optString("id"));
      }
    }
    if (!toRead.isEmpty()) {
      Map<String, String> documents = currentDataOf.apply(new ArrayList<>(toRead.values()));
      toRead.forEach((index, id) -> decided.put(index, parseVendor(documents.get(id))));
    }
    for (Map.Entry<Integer, State> entry : decided.entrySet()) {
      put(rows.getJSONObject(entry.getKey()), entry.getValue());
    }
  }

  /** The state a row has without reading its document; {@code null} when it needs the document or has none. */
  private static State withoutDocument(JSONObject row) {
    String status = row.optString(ROW_STATUS);
    if (PROCESSING.equals(status)) {
      return null;
    }
    if (hasPartner(row)) {
      return new State(S_LINKED, 0);
    }
    if (CONFIRMED.equals(status)) {
      return null;
    }
    return StringUtils.isBlank(textOf(row, ROW_NAME)) ? new State(S_NONE, 0) : null;
  }

  /** A row whose state is only in its stored document: not processing, no partner, not confirmed, with an extracted name. */
  private static boolean needsDocument(JSONObject row) {
    String status = row.optString(ROW_STATUS);
    return !PROCESSING.equals(status) && !CONFIRMED.equals(status) && !hasPartner(row)
        && StringUtils.isNotBlank(textOf(row, ROW_NAME));
  }

  private static boolean hasPartner(JSONObject row) {
    return !row.isNull(ROW_PARTNER) && StringUtils.isNotBlank(row.optString(ROW_PARTNER));
  }

  private static String textOf(JSONObject row, String key) {
    return row.isNull(key) ? "" : row.optString(key, "");
  }

  private static void put(JSONObject row, State state) throws JSONException {
    row.put(KEY_STATE, state.state());
    if (S_AMBIGUOUS.equals(state.state())) {
      row.put(KEY_CANDIDATES, state.candidates());
      row.put(KEY_CAPPED, state.candidates() >= VENDOR_CANDIDATE_LIMIT);
    }
  }

  /**
   * The vendor state of a stored document. {@code none} for a missing or unreadable document, an unknown
   * state and an {@code ambiguous} vendor with no candidate.
   *
   * @param currentData the {@code CURRENT_DATA} text
   */
  static State parseVendor(String currentData) {
    if (StringUtils.isBlank(currentData)) {
      return new State(S_NONE, 0);
    }
    try {
      JSONObject header = new JSONObject(currentData).optJSONObject(K_HEADER);
      JSONObject vendor = header == null ? null : header.optJSONObject(K_VENDOR);
      String state = vendor == null ? "" : vendor.optString(K_STATE, "");
      if (S_AMBIGUOUS.equals(state)) {
        JSONArray candidates = vendor.optJSONArray(K_CANDIDATES);
        int count = candidates == null ? 0 : candidates.length();
        return count > 0 ? new State(S_AMBIGUOUS, count) : new State(S_NONE, 0);
      }
      return S_NEW.equals(state) || S_LINKED.equals(state) ? new State(state, 0) : new State(S_NONE, 0);
    } catch (JSONException e) {
      return new State(S_NONE, 0);
    }
  }

  /** The stored documents of the given rows, by id, one query (the caller's readable clients and organizations). */
  private static Map<String, String> currentDataOf(List<String> ids) {
    OBQuery<IncomingDocument> query = OBDal.getInstance().createQuery(IncomingDocument.class, HQL);
    query.setNamedParameter("ids", ids);
    Map<String, String> byId = new HashMap<>();
    for (IncomingDocument document : query.list()) {
      byId.put(document.getId(), document.getCurrentData());
    }
    return byId;
  }
}
