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
import java.util.Map;
import java.util.Set;

/**
 * The order of the invoice inbox list (ETP-6361), as one server-side {@code order by} text for
 * {@link NeoHandler#orderedPage}. {@code _sortBy} alone cannot express it: the rows being read
 * ({@code PROCESSING}) always come first, and the rows whose sort value is empty always come last,
 * in both directions.
 *
 * <p>The text is built ONLY from the constants of this class: the request's {@code _sortBy} just
 * selects entries of a closed table (an unknown key is ignored), so no request text ever reaches the
 * query. Pure; no database.</p>
 *
 * <p>Order of the clauses: {@code PROCESSING} first; for each requested key, its empties last and then
 * its value; then the newest first ({@code creationDate} descending); then the id, so paging is
 * stable. Without a usable key the order is the newest first.</p>
 */
final class InvoiceInboxListOrder {

  /** Most sort keys honoured in one request. */
  static final int MAX_KEYS = 3;

  private static final String PROCESSING_FIRST =
      "case when e.status = 'PROCESSING' then 0 else 1 end asc";
  private static final String NEWEST_FIRST = "e.creationDate desc";
  private static final String BY_ID = "e.id asc";

  /** The linked vendor's name, else the one read from the document: what the Proveedor column shows. */
  private static final String VENDOR = "coalesce((select lower(bp.name) from BusinessPartner bp"
      + " where bp.id = e.businessPartner.id), lower(e.extractedName))";

  /** Sortable API key to its HQL value expression, and whether that value is text. */
  private record Column(String expression, boolean text) {
  }

  private static final Map<String, Column> COLUMNS = Map.ofEntries(
      Map.entry("fileName", new Column("lower(e.fileName)", true)),
      Map.entry("source", new Column("e.source", true)),
      Map.entry("sender", new Column("lower(e.sender)", true)),
      Map.entry("created", new Column("e.creationDate", false)),
      Map.entry("businessPartner", new Column(VENDOR, true)),
      Map.entry("extractedName", new Column("lower(e.extractedName)", true)),
      Map.entry("orderReference", new Column("lower(e.orderReference)", true)),
      Map.entry("invoiceDate", new Column("e.invoiceDate", false)),
      Map.entry("grandTotalAmount", new Column("e.grandTotalAmount", false)),
      Map.entry("status", new Column("e.status", true)),
      Map.entry("errorCode", new Column("e.errorCode", true)));

  private InvoiceInboxListOrder() {
  }

  /**
   * The {@code order by} text for a {@code _sortBy} value.
   *
   * @param sortBy the request's {@code _sortBy}: comma-separated API keys, {@code -} prefix for
   *               descending; may be {@code null}
   * @return the HQL order-by expressions on the alias {@code e}; never {@code null}
   */
  static String orderBy(String sortBy) {
    List<String> clauses = new ArrayList<>();
    clauses.add(PROCESSING_FIRST);
    Set<String> seen = new LinkedHashSet<>();
    for (String part : sortBy == null ? new String[0] : sortBy.split(",")) {
      String key = part.trim();
      boolean descending = key.startsWith("-");
      key = descending ? key.substring(1).trim() : key;
      Column column = COLUMNS.get(key);
      if (column == null || !seen.add(key) || seen.size() > MAX_KEYS) {
        continue;
      }
      clauses.add(emptyLast(column));
      clauses.add(column.expression() + (descending ? " desc" : " asc"));
    }
    clauses.add(NEWEST_FIRST);
    clauses.add(BY_ID);
    return String.join(", ", clauses);
  }

  /** {@code case when <empty> then 1 else 0 end}: a null, and for text a blank, sorts after the rest. */
  private static String emptyLast(Column column) {
    String empty = column.text()
        ? column.expression() + " is null or trim(" + column.expression() + ") = ''"
        : column.expression() + " is null";
    return "case when " + empty + " then 1 else 0 end asc";
  }
}
