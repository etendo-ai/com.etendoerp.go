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
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.openbravo.base.model.Property;
import org.openbravo.dal.core.OBContext;
import org.openbravo.model.common.invoice.InvoiceLine;
import org.openbravo.dal.service.OBDal;

import com.etendoerp.go.schemaforge.ocr.InboxHistoryProximity;
import com.etendoerp.go.schemaforge.ocr.InboxHistoryProximity.HistoryText;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.HistoryProduct;

/**
 * Matches the stored original OCR text of completed or closed purchase invoice lines by vendor.
 * The memory column is optional and shared with the invoice inbox confirmation path.
 *
 * <p>Lines count when their invoice is a purchase ({@code IsSOTrx = 'N'}) of the vendor, completed
 * or closed, of the session client and a readable organization, and their product is active.
 * The original OCR text and the term
 * are compared after {@link #normalize}: lower-case, whitespace runs collapsed and trimmed, accents
 * folded with the very lists of the similarity search ({@code SimSearch.ACCENTED/UNACCENTED}),
 * n-tilde kept. Products come most frequent first, then the most recently invoiced, at most
 * {@link #MAX_PRODUCTS}.</p>
 */
final class PurchaseInvoiceProductHistory {

  /** Most products returned per description. */
  static final int MAX_PRODUCTS = 3;
  /** Accented letters folded, paired by position with {@link #UNACCENTED}; same as SimSearch. */
  static final String ACCENTED = "áéíóúàèìòùäëïöüâêîôûçÁÉÍÓÚÀÈÌÒÙÄËÏÖÜÂÊÎÔÛÇ";
  /** What each {@link #ACCENTED} letter folds to. */
  static final String UNACCENTED = "aeiouaeiouaeiouaeioucAEIOUAEIOUAEIOUAEIOUC";

  private static final String NORMALIZED_DESCRIPTION = "lower(translate(btrim(regexp_replace("
      + "il.%s, '\\s+', ' ', 'g')), :accented, :unaccented))";

  /**
   * The population both queries read, in one place so the identical-text history and the proximity
   * corpus cannot drift apart: the vendor's completed or closed purchase invoice lines with an active
   * product, of the session's client and readable organizations.
   */
  private static final String SOURCE_FILTER = " FROM c_invoiceline il"
      + " JOIN c_invoice i ON i.c_invoice_id = il.c_invoice_id"
      + " JOIN m_product p ON p.m_product_id = il.m_product_id"
      + " WHERE i.issotrx = 'N' AND i.c_bpartner_id = :vendorId"
      + " AND i.docstatus IN ('CO', 'CL') AND i.ad_client_id = :clientId AND p.isactive = 'Y'"
      + " AND il.isactive = 'Y' AND i.isactive = 'Y' AND il.ad_client_id = i.ad_client_id"
      + " AND (p.ad_client_id = i.ad_client_id OR p.ad_client_id = '0')"
      + " AND i.ad_org_id IN (:orgs) AND il.ad_org_id IN (:orgs) AND p.ad_org_id IN (:orgs)";

  private static final String SQL = "SELECT %1$s AS term,"
      + " p.m_product_id, p.name, count(*) AS line_count, max(i.dateinvoiced) AS last_date"
      + SOURCE_FILTER
      + " AND %1$s IN (:terms)"
      + " GROUP BY 1, p.m_product_id, p.name"
      + " ORDER BY 1, line_count DESC, last_date DESC, p.m_product_id";

  /**
   * Most distinct normalized texts of a vendor read for the proximity match (ETP-6364), the most
   * recently invoiced first. It bounds the work of one document to one vendor-scoped query and
   * {@code lines x MAX_PROXIMITY_TEXTS} trigram comparisons; texts older than the newest ones are
   * not considered.
   */
  static final int MAX_PROXIMITY_TEXTS = 2000;

  /**
   * The vendor's distinct normalized texts with their product, line count and last invoice date, for
   * the {@link #MAX_PROXIMITY_TEXTS} most recent texts. Same population and filters as {@link #SQL}.
   */
  private static final String PROXIMITY_SQL = "WITH h AS (SELECT %1$s AS term,"
      + " p.m_product_id AS pid, p.name AS pname, count(*) AS line_count,"
      + " to_char(max(i.dateinvoiced), 'YYYYMMDD') AS last_date"
      + SOURCE_FILTER
      + " AND il.%2$s IS NOT NULL AND btrim(il.%2$s) <> ''"
      + " GROUP BY 1, p.m_product_id, p.name),"
      + " t AS (SELECT term FROM h GROUP BY term ORDER BY max(last_date) DESC, term LIMIT :cap)"
      + " SELECT h.term, h.pid, h.pname, h.line_count, h.last_date"
      + " FROM h JOIN t ON t.term = h.term";

  private PurchaseInvoiceProductHistory() {
  }

  /**
   * The term a description is compared by, as the query normalizes the stored descriptions.
   *
   * @param description the text, may be {@code null}
   * @return the normalized text, empty when blank
   */
  static String normalize(String description) {
    if (description == null) {
      return "";
    }
    return StringUtils.replaceChars(StringUtils.normalizeSpace(description), ACCENTED, UNACCENTED)
        .toLowerCase(Locale.ROOT);
  }

  /**
   * The history of each description for the vendor, in one query. The vendor's ownership is the
   * caller's to check; the client is the session's.
   *
   * @param vendorId     the vendor, {@code null} or blank for none (no query)
   * @param descriptions one per line; a blank one never matches (no query when all are)
   * @return one list per description, same order, most frequent first, empty when nothing
   */
  static Optional<List<List<HistoryProduct>>> find(String vendorId, List<String> descriptions) {
    return memoryColumn().map(column -> find(vendorId, descriptions, column));
  }

  /**
   * The history by proximity of each description for the vendor (ETP-6364), in one query: the
   * products booked for texts that differ from the description only by period noise
   * ({@link InboxHistoryProximity}). Only meaningful for lines whose identical-text {@link #find}
   * came back empty; a blank description never matches.
   *
   * @param vendorId     the vendor, {@code null} or blank for none (no query)
   * @param descriptions one per line
   * @return one list per description, same order, most frequent first, empty when nothing is near;
   *         empty optional when the entity keeps no memory
   */
  static Optional<List<List<HistoryProduct>>> findSimilar(String vendorId,
      List<String> descriptions) {
    return memoryColumn().map(column -> findSimilar(vendorId, descriptions, column));
  }

  private static List<List<HistoryProduct>> findSimilar(String vendorId, List<String> descriptions,
      Property column) {
    List<String> terms = new ArrayList<>(descriptions.size());
    boolean any = false;
    for (String description : descriptions) {
      String term = normalize(description);
      terms.add(term);
      any = any || !term.isEmpty();
    }
    String[] orgs = OBContext.getOBContext().getReadableOrganizations();
    List<HistoryText> corpus = !any || StringUtils.isBlank(vendorId) || orgs.length == 0
        ? List.of() : proximityTexts(vendorId, column, orgs);
    List<List<HistoryProduct>> out = new ArrayList<>(terms.size());
    // Prepared lazily on the first non-empty term, then reused by every line of the document.
    InboxHistoryProximity.Corpus prepared = null;
    for (String term : terms) {
      if (corpus.isEmpty() || term.isEmpty()) {
        out.add(List.of());
        continue;
      }
      if (prepared == null) {
        prepared = InboxHistoryProximity.prepare(corpus);
      }
      out.add(prepared.similar(term));
    }
    return out;
  }

  @SuppressWarnings("unchecked")
  private static List<HistoryText> proximityTexts(String vendorId, Property column,
      String[] orgs) {
    // The identifier comes from the validated AD column and DAL property, never from OCR input.
    String normalized = String.format(Locale.ROOT, NORMALIZED_DESCRIPTION, column.getColumnName());
    String sql = String.format(Locale.ROOT, PROXIMITY_SQL, normalized, column.getColumnName());
    List<Object[]> rows = OBDal.getInstance().getSession().createNativeQuery(sql)
        .setParameter("accented", ACCENTED)
        .setParameter("unaccented", UNACCENTED)
        .setParameter("vendorId", vendorId)
        .setParameter("clientId", OBContext.getOBContext().getCurrentClient().getId())
        .setParameterList("orgs", Arrays.asList(orgs))
        .setParameter("cap", MAX_PROXIMITY_TEXTS)
        .list();
    List<HistoryText> corpus = new ArrayList<>(rows.size());
    for (Object[] row : rows) {
      corpus.add(new HistoryText((String) row[0], (String) row[1], (String) row[2],
          ((Number) row[3]).intValue(), (String) row[4]));
    }
    return corpus;
  }

  static Optional<Property> memoryColumn() {
    return OcrMemoryColumn.resolve("purchase-invoice", "lines", InvoiceLine.ENTITY_NAME);
  }

  private static List<List<HistoryProduct>> find(String vendorId, List<String> descriptions,
      Property column) {
    List<String> terms = new ArrayList<>(descriptions.size());
    Set<String> distinct = new LinkedHashSet<>();
    for (String description : descriptions) {
      String term = normalize(description);
      terms.add(term);
      if (!term.isEmpty()) {
        distinct.add(term);
      }
    }
    OBContext context = OBContext.getOBContext();
    String[] orgs = context.getReadableOrganizations();
    Map<String, List<HistoryProduct>> byTerm = StringUtils.isBlank(vendorId) || distinct.isEmpty()
        || orgs.length == 0 ? Collections.emptyMap() : query(vendorId, distinct, column, orgs);
    List<List<HistoryProduct>> out = new ArrayList<>(terms.size());
    for (String term : terms) {
      out.add(byTerm.getOrDefault(term, List.of()));
    }
    return out;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, List<HistoryProduct>> query(String vendorId, Set<String> terms,
      Property column, String[] orgs) {
    // The identifier comes from the validated AD column and DAL property, never from OCR input.
    String normalized = String.format(Locale.ROOT, NORMALIZED_DESCRIPTION, column.getColumnName());
    String sql = String.format(Locale.ROOT, SQL, normalized);
    List<Object[]> rows = OBDal.getInstance().getSession().createNativeQuery(sql)
        .setParameter("accented", ACCENTED)
        .setParameter("unaccented", UNACCENTED)
        .setParameter("vendorId", vendorId)
        .setParameter("clientId", OBContext.getOBContext().getCurrentClient().getId())
        .setParameterList("orgs", Arrays.asList(orgs))
        .setParameterList("terms", terms)
        .list();
    Map<String, List<HistoryProduct>> byTerm = new HashMap<>();
    for (Object[] row : rows) {
      List<HistoryProduct> products = byTerm.computeIfAbsent((String) row[0],
          k -> new ArrayList<>());
      if (products.size() < MAX_PRODUCTS) {
        products.add(new HistoryProduct((String) row[1], (String) row[2],
            ((Number) row[3]).intValue()));
      }
    }
    return byTerm;
  }
}
