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
import java.util.List;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.schemaforge.ocr.OcrLookups.Candidate;

/** Retrieves and decodes the product catalog candidates used by invoice OCR. */
final class PurchaseInvoiceOcrProductSearch {
  private static final Logger log = LogManager.getLogger(PurchaseInvoiceOcrLookups.class);
  /** The candidates the search is usually asked for. */
  static final int DEFAULT_CANDIDATES = 3;
  /** The search score a candidate must beat for the standalone review and the MCP catalog policy. */
  private static final String PRODUCT_MIN_SIMILARITY = "50";
  /**
   * The search score the typo rule of the product decision is fed from (ETP-6364). The search's gate
   * is strict ({@code score > floor}) and a transposition such as "Agau" for "Agua" scores exactly 40,
   * so 39 lets it through. Only the inbox / supplier-memory path asks for it
   * ({@link #searchForRanking}); the ranking keeps its own 50 % whole-string floor, so no candidate
   * under 50 % is ever listed, and the one-argument search keeps {@link #PRODUCT_MIN_SIMILARITY}.
   */
  static final String TYPO_FEED_MIN_SIMILARITY = "39";
  private static final String KEY_ID = "id";
  private static final String KEY_NAME = "name";

  private PurchaseInvoiceOcrProductSearch() {
  }

  /** The usual search: {@link #DEFAULT_CANDIDATES} candidates scoring over {@link #PRODUCT_MIN_SIMILARITY}. */
  static List<Candidate> search(String description) {
    return search(description, DEFAULT_CANDIDATES, PRODUCT_MIN_SIMILARITY);
  }

  /**
   * The candidates of one description for a caller that re-ranks by whole-string similarity (the
   * invoice inbox, ETP-6361, and the MCP review with supplier memory, ETP-6364): up to {@code limit} of
   * them, scoring over {@link #TYPO_FEED_MIN_SIMILARITY}. The search ranks and truncates by its own
   * score, which counts a name that contains the text as 100, hence more than the usual three; the
   * caller applies its own floor and the typo rule.
   *
   * @param description the line description
   * @param limit       the most candidates to ask for
   * @return the candidates in the order the search gave
   */
  static List<Candidate> searchForRanking(String description, int limit) {
    return search(description, limit, TYPO_FEED_MIN_SIMILARITY);
  }

  private static List<Candidate> search(String description, int limit, String minSimilarity) {
    List<Candidate> candidates = new ArrayList<>();
    try {
      JSONObject found = NeoSimSearchEndpoint.searchTerm("Product", description, limit,
          minSimilarity, true);
      JSONArray rows = OcrLookupRows.rowsOf(found);
      for (int i = 0; rows != null && i < rows.length(); i++) {
        JSONObject row = rows.getJSONObject(i);
        if (StringUtils.isBlank(row.optString(KEY_ID, ""))) {
          continue;
        }
        candidates.add(new Candidate(row.optString(KEY_ID), row.optString(KEY_NAME,
            row.optString("_identifier", row.optString(KEY_ID))), percentOf(row, "similarity_percent"),
            percentOf(row, "text_similarity_percent"), matchTypeOf(row)));
      }
    } catch (JSONException | ClassNotFoundException | RuntimeException e) {
      log.warn("OCR product similarity search failed: {}", e.getClass().getSimpleName());
    }
    return candidates;
  }

  /** The percentage field without its trailing "%", {@code null} when the row lacks it. */
  private static String percentOf(JSONObject row, String key) {
    return row.has(key) ? row.optString(key).replaceAll("%\\s*$", "") : null;
  }

  /** match_type, or "exact" from exact_match for a search that predates it, else {@code null}. */
  private static String matchTypeOf(JSONObject row) {
    if (row.has("match_type")) {
      return row.optString("match_type");
    }
    return row.optBoolean("exact_match", false) ? "exact" : null;
  }
}
