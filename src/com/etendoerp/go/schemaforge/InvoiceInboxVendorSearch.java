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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.Locale;
import java.util.Optional;
import java.util.Map;
import java.util.function.Function;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.service.OBDal;
import org.openbravo.dal.service.OBQuery;

import com.etendoerp.go.common.BoundedJsonParser;
import com.etendoerp.go.schemaforge.data.IncomingDocument;

/**
 * ETP-6361: free-text search of the inbox list by the LINKED vendor. A filter on
 * {@code businessPartner$_identifier} makes core join the vendor with an INNER join (a join used only
 * to filter), so inside an {@code or} it silently drops every document that has no vendor yet, which
 * are exactly the ones the search must still find by file name, sender or read vendor name. Before the
 * default list builds its query, each such leaf is replaced by a join-free condition on the document
 * id: {@code id inSet [ids of the documents whose linked vendor's name, search key or tax id contain
 * the text]}, so documents without a vendor survive the {@code or}. (Any criterion on the
 * {@code businessPartner} property joins the vendor the same way, so the condition has to be on the
 * document's own id.)
 *
 * <p>Only the text operators the grid sends ({@code iContains}, {@code contains}) are rewritten; any
 * other leaf, and any criteria that cannot be parsed, is left as it came. The documents are looked up
 * with the caller's own readable clients and organizations, at most {@value #MAX_DOCUMENTS} per leaf
 * (the text is a bind parameter, never spliced into the query). No match leaves an always-false
 * leaf, so a search with no match yields no rows from that branch only.</p>
 */
final class InvoiceInboxVendorSearch {

  private static final Logger log = LogManager.getLogger(InvoiceInboxVendorSearch.class);

  /** Most documents one search leaf expands to. */
  static final int MAX_DOCUMENTS = 5000;

  static final String VENDOR_IDENTIFIER = "businessPartner$_identifier";
  private static final String DOCUMENT_ID = "id";
  private static final String CRITERIA_PARAM = "criteria";
  private static final String K_FIELD_NAME = "fieldName";
  private static final String K_OPERATOR = "operator";
  private static final String K_VALUE = "value";
  private static final String K_CRITERIA = "criteria";
  /** An id no document has: a leaf that matches nothing, without an empty {@code inSet}. */
  static final String NO_DOCUMENT = "NONE";
  private static final String HQL = "as d where d.businessPartner.id in (select bp.id from"
      + " BusinessPartner bp where lower(bp.name) like :q escape '\\'"
      + " or lower(bp.searchKey) like :q escape '\\' or lower(bp.taxID) like :q escape '\\')"
      + " and d.status in (:statuses) order by d.creationDate desc";
  /** The statuses a list can show without asking for them: every one but the discarded. */
  private static final List<String> LISTED_STATUSES = List.of("PROCESSING", "PENDING_REVIEW",
      "READY", "ERROR", "CONFIRMED");
  private static final String K_STATUS = "status";

  private InvoiceInboxVendorSearch() {
  }

  /**
   * Rewrites the request's {@code criteria} in place, on the map the default list reads. A no-op
   * without criteria or without a vendor-identifier leaf; never throws.
   */
  static void rewrite(NeoContext context) {
    Map<String, String> params = context == null ? null : context.getQueryParams();
    String raw = params == null ? null : params.get(CRITERIA_PARAM);
    if (raw == null || !raw.contains(VENDOR_IDENTIFIER)) {
      return;
    }
    try {
      Set<String> statuses = statusesOf(raw);
      String rewritten = rewriteCriteria(raw, text -> documentsOfVendors(text, statuses));
      if (!rewritten.equals(raw)) {
        params.put(CRITERIA_PARAM, rewritten);
      }
    } catch (JSONException | RuntimeException e) {
      log.debug("Could not rewrite the vendor search criteria, leaving it unchanged: {}",
          e.getClass().getSimpleName());
    }
  }

  /**
   * The criteria text with every vendor-identifier text leaf replaced; the same top-level shape
   * (array or one AdvancedCriteria object).
   *
   * @param raw the request's {@code criteria} text
   * @param documentIds the ids of the documents whose linked vendor's name, search key or tax id
   *                    contain a text
   */
  static String rewriteCriteria(String raw, Function<String, List<String>> documentIds)
      throws JSONException {
    String trimmed = raw.trim();
    if (trimmed.startsWith("[")) {
      JSONArray array = BoundedJsonParser.parseArray(trimmed);
      rewriteArray(array, documentIds);
      return array.toString();
    }
    JSONObject object = BoundedJsonParser.parseObject(trimmed);
    rewriteNode(object, documentIds);
    return object.toString();
  }

  private static void rewriteArray(JSONArray array, Function<String, List<String>> documentIds)
      throws JSONException {
    for (int i = 0; i < array.length(); i++) {
      JSONObject node = array.optJSONObject(i);
      if (node != null) {
        rewriteNode(node, documentIds);
      }
    }
  }

  private static void rewriteNode(JSONObject node, Function<String, List<String>> documentIds)
      throws JSONException {
    JSONArray nested = node.optJSONArray(K_CRITERIA);
    if (nested != null) {
      rewriteArray(nested, documentIds);
      return;
    }
    String operator = node.optString(K_OPERATOR, "");
    String text = node.optString(K_VALUE, "").trim();
    if (!VENDOR_IDENTIFIER.equals(node.optString(K_FIELD_NAME, "")) || text.isEmpty()
        || !("iContains".equals(operator) || "contains".equals(operator))) {
      return;
    }
    List<String> ids = documentIds.apply(text);
    node.put(K_FIELD_NAME, DOCUMENT_ID);
    if (ids.isEmpty()) {
      node.put(K_OPERATOR, "equals").put(K_VALUE, NO_DOCUMENT);
    } else {
      node.put(K_OPERATOR, "inSet").put(K_VALUE, new JSONArray(ids));
    }
  }

  /**
   * The statuses the request restricts the whole list to, so the lookup only counts the documents the
   * list can show (a heavy vendor's documents in other tabs would otherwise fill the cap and push an
   * older pending one out). Read from a {@code status} {@code equals} / {@code inSet} leaf that applies to
   * the whole request: a leaf of the top-level array or of an {@code and} group, never one inside an
   * {@code or}. Several such leaves are intersected. Empty when the request restricts nothing.
   */
  static Set<String> statusesOf(String raw) {
    try {
      String trimmed = raw.trim();
      Set<String> found = null;
      if (trimmed.startsWith("[")) {
        found = collectStatuses(BoundedJsonParser.parseArray(trimmed), null);
      } else {
        JSONObject object = BoundedJsonParser.parseObject(trimmed);
        found = collectStatuses(new JSONArray().put(object), null);
      }
      if (found != null && found.isEmpty()) {
        return Set.of("NONE");
      }
      return found == null ? Set.of() : found;
    } catch (JSONException | RuntimeException e) {
      return Set.of();
    }
  }

  private static Set<String> collectStatuses(JSONArray nodes, Set<String> sofar)
      throws JSONException {
    Set<String> found = sofar;
    for (int i = 0; i < nodes.length(); i++) {
      JSONObject node = nodes.optJSONObject(i);
      if (node != null) {
        found = collectFromNode(node, found);
      }
    }
    return found;
  }

  /** The statuses so far narrowed by one node: a group is walked when it is an {@code and}. */
  private static Set<String> collectFromNode(JSONObject node, Set<String> found)
      throws JSONException {
    JSONArray nested = node.optJSONArray(K_CRITERIA);
    if (nested != null) {
      return "and".equalsIgnoreCase(node.optString(K_OPERATOR, "and"))
          ? collectStatuses(nested, found) : found;
    }
    if (!K_STATUS.equals(node.optString(K_FIELD_NAME, ""))) {
      return found;
    }
    Optional<Set<String>> values = statusLeafValues(node);
    if (values.isEmpty()) {
      return found;
    }
    if (found == null) {
      return values.get();
    }
    found.retainAll(values.get());
    return found;
  }

  /** The statuses a {@code status} leaf names ({@code equals} / {@code inSet}); empty for any other leaf. */
  private static Optional<Set<String>> statusLeafValues(JSONObject leaf) throws JSONException {
    String operator = leaf.optString(K_OPERATOR, "");
    Object value = leaf.opt(K_VALUE);
    Set<String> values = new LinkedHashSet<>();
    if ("equals".equals(operator) && value != null) {
      values.add(String.valueOf(value));
    } else if ("inSet".equals(operator) && value instanceof JSONArray) {
      JSONArray array = (JSONArray) value;
      for (int k = 0; k < array.length(); k++) {
        values.add(array.getString(k));
      }
    } else {
      return Optional.empty();
    }
    return Optional.of(values);
  }

  /** The documents (readable by the caller) whose linked vendor's name, search key or tax id contain the text. */
  private static List<String> documentsOfVendors(String text, Set<String> statuses) {
    String pattern = "%" + escapeLike(text.toLowerCase(Locale.ROOT)) + "%";
    OBQuery<IncomingDocument> query = OBDal.getInstance().createQuery(IncomingDocument.class, HQL);
    query.setNamedParameter("q", pattern);
    query.setNamedParameter("statuses", statuses.isEmpty() ? LISTED_STATUSES : statuses);
    query.setMaxResult(MAX_DOCUMENTS);
    List<String> ids = new ArrayList<>();
    for (IncomingDocument document : query.list()) {
      ids.add(document.getId());
    }
    return ids;
  }

  /** The text with the LIKE wildcards and the escape character taken literally. */
  static String escapeLike(String text) {
    return StringUtils.replaceEach(text, new String[] { "\\", "%", "_" },
        new String[] { "\\\\", "\\%", "\\_" });
  }
}
