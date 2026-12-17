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

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.schemaforge.TaxReportHandler.TaxRow;
import com.etendoerp.go.schemaforge.util.NeoReportParam;

/**
 * ETP-6618 — the Tax Report as the dynamic report engine shows it: the {@code view} block of
 * {@link TaxReportHandler}'s answer, built only while {@code dynamic-tax-report} is on
 * ({@link TaxReportFlag}).
 *
 * <p><b>One place for every channel.</b> The grouping, the extra filters, the search, the order,
 * the KPIs and the document-type names are computed here, over the rows the handler's one query
 * already returned (one row per invoice x tax, amounts already converted). The SPA renders this
 * block, the export renders this block, the MCP returns this block — none of them recomputes it.
 *
 * <p><b>Same amounts as the old sections.</b> Every group sums the same rows the old
 * {@code detail} / {@code summaryByCategory} / {@code summaryByRate} sections sum, so a grouping
 * changes how the totals are broken down, never the totals. Importe Total keeps today's meaning
 * (the invoice total, repeated on each of its taxes).
 *
 * <p>Shape (see {@code docs/neo-headless.md}, Tax Report):
 * <pre>
 * view: { groupBy, sort, sortDirection, search, taxIds, taxCategoryIds,
 *         sides: [ { side, taxBaseAmt, taxAmt, totalAmt, invoiceCount, contactCount, groups } ],
 *         kpis:  [ { id, type, value } ] }
 * group:   { key, level, id, label, rate, bpTaxId, taxBaseAmt, taxAmt, totalAmt, invoiceCount,
 *            contactCount, groups | invoices }
 * invoice: { invoiceId, docNo, docType, docBaseType, isRectificative, docDate, acctDate,
 *            bPartnerId, bPartner, bpTaxId, bpCountry, bpRegion, taxId, taxName, rate,
 *            taxBaseAmt, taxAmt, totalAmt }
 * </pre>
 */
final class TaxReportView {

  static final String PARAM_GROUP_BY = "groupBy";
  static final String PARAM_TAX_IDS = "taxIds";
  static final String PARAM_TAX_CATEGORY_IDS = "taxCategoryIds";
  static final String PARAM_SEARCH = "search";
  static final String PARAM_SORT = "sort";
  static final String PARAM_SORT_DIRECTION = "sortDirection";

  static final String GROUP_TAX = "tax";
  static final String GROUP_CATEGORY = "category";
  static final String GROUP_RATE_CONTACT = "rateContact";
  static final List<String> GROUPINGS = List.of(GROUP_TAX, GROUP_CATEGORY, GROUP_RATE_CONTACT);

  static final String SORT_DATE = "date";
  static final String SORT_AMOUNT = "amount";
  static final List<String> SORTS = List.of(SORT_DATE, SORT_AMOUNT);
  static final String DIRECTION_ASC = "asc";
  static final String DIRECTION_DESC = "desc";
  static final List<String> DIRECTIONS = List.of(DIRECTION_ASC, DIRECTION_DESC);
  /** {@code dateType} filtering on the accounting date. */
  static final String DATE_TYPE_ACCT = "acct";
  /**
   * {@code dateType} filtering on the invoice date, the value the report contract (and so the SPA,
   * classic and dynamic) sends. ETP-6618: canonical with {@code dynamic-tax-report} on.
   */
  private static final String DATE_TYPE_OPERATION = "operation";
  /** The invoice-date value the MCP declared before ETP-6618; read as {@code operation}. */
  private static final String DATE_TYPE_INVOICED_LEGACY = "invoiced";
  /** The {@code dateType} values declared with the flag on. */
  static final List<String> DATE_TYPES = List.of(DATE_TYPE_ACCT, DATE_TYPE_OPERATION);
  /** The {@code dateType} request key. */
  static final String PARAM_DATE_TYPE = "dateType";

  /** The status of a refused {@code groupBy} / {@code sort} / {@code sortDirection}. */
  private static final int INVALID_OPTION_STATUS = 400;

  static final String SIDE_SALES = "sales";
  static final String SIDE_PURCHASE = "purchase";

  static final String KPI_TAX_BASE = "taxBase";
  static final String KPI_OUTPUT_TAX = "outputTax";
  static final String KPI_INPUT_TAX = "inputTax";
  static final String KPI_DIFFERENCE = "difference";
  static final String KPI_INVOICE_COUNT = "invoiceCount";
  static final String KPI_CONTACT_COUNT = "contactCount";

  private static final String TYPE_AMOUNT = "amount";
  private static final String TYPE_COUNT = "count";

  private static final String F_TAX_BASE = "taxBaseAmt";
  private static final String F_TAX_AMT = "taxAmt";
  private static final String F_TOTAL_AMT = "totalAmt";
  private static final String F_INVOICE_COUNT = "invoiceCount";
  private static final String F_CONTACT_COUNT = "contactCount";
  private static final String F_GROUPS = "groups";
  private static final String F_RATE = "rate";
  private static final String F_BP_TAX_ID = "bpTaxId";

  private static final String DOC_BASE_AR_CREDIT_MEMO = "ARC";
  private static final String DOC_BASE_AP_CREDIT_MEMO = "APC";

  /** An amount typed the way a user reads it: digits with optional sign, dots and commas. */
  private static final Pattern AMOUNT_QUERY = Pattern.compile("\\d[\\d.,]*");

  /**
   * The Etendo name of a document type — Factura de venta / Factura rectificativa de venta /
   * Factura de compra / Factura rectificativa de compra — in the request language.
   */
  @FunctionalInterface
  interface DocTypeLabels {
    /**
     * The name of an invoice's document type.
     *
     * @param sales         {@code true} on the sales side, {@code false} on the purchase side
     * @param rectificative whether the invoice is a rectificative ({@link #isRectificative})
     * @return the name in the request language
     */
    String label(boolean sales, boolean rectificative);
  }

  /** The four document names of the view, with their {@code neo_hints_<lang>} catalog keys. */
  private enum DocKind {
    SALES("ETGO_TaxReportDocSalesInvoice"),
    SALES_RECT("ETGO_TaxReportDocSalesRectificative"),
    PURCHASE("ETGO_TaxReportDocPurchaseInvoice"),
    PURCHASE_RECT("ETGO_TaxReportDocPurchaseRectificative");

    private final String messageKey;

    DocKind(String messageKey) {
      this.messageKey = messageKey;
    }

    static DocKind of(boolean sales, boolean rectificative) {
      if (sales) {
        return rectificative ? SALES_RECT : SALES;
      }
      return rectificative ? PURCHASE_RECT : PURCHASE;
    }
  }

  /** One level of the group tree: what a row is grouped by, how the group is named and ordered. */
  private enum Level {
    TAX(GROUP_TAX, r -> r.taxId, r -> r.taxName,
        Comparator.comparing((TaxRow r) -> lower(r.taxName)).thenComparing(r -> nz(r.taxId))),
    CATEGORY(GROUP_CATEGORY, r -> r.taxCategoryId, r -> r.taxCategoryName,
        Comparator.comparing((TaxRow r) -> lower(r.taxCategoryName))
            .thenComparing(r -> nz(r.taxCategoryId))),
    RATE("rate", r -> rateKey(r.rate), r -> rateKey(r.rate),
        Comparator.comparing((TaxRow r) -> r.rate == null ? BigDecimal.ZERO : r.rate)),
    CONTACT("contact", r -> r.bPartnerId, r -> r.bPartner,
        Comparator.comparing((TaxRow r) -> lower(r.bPartner)).thenComparing(r -> nz(r.bPartnerId)));

    private final String id;
    private final Function<TaxRow, String> key;
    private final Function<TaxRow, String> label;
    private final Comparator<TaxRow> order;

    Level(String id, Function<TaxRow, String> key, Function<TaxRow, String> label,
        Comparator<TaxRow> order) {
      this.id = id;
      this.key = key;
      this.label = label;
      this.order = order;
    }
  }

  /** The view parameters of one request, parsed with their defaults. */
  static final class Options {
    String groupBy = GROUP_TAX;
    Set<String> taxIds = Set.of();
    Set<String> taxCategoryIds = Set.of();
    String search = "";
    String sort = SORT_DATE;
    String sortDirection = DIRECTION_ASC;
    boolean acctDate = true;
    String transactionType = "B";

    /**
     * Reads the view parameters off the request body. Unknown enum values fall back to the
     * default, as the other parameters of the report do.
     *
     * @param body            the request body
     * @param dateType        the report's {@code dateType} ({@code acct} sorts by accounting date)
     * @param transactionType the report's {@code transactionType} (B / P / S)
     * @return the parsed options
     */
    static Options parse(JSONObject body, String dateType, String transactionType) {
      Options o = new Options();
      // Trimmed, as validateOptions reads them: " category " passes there, so it groups by
      // category here instead of silently falling back to tax.
      o.groupBy = oneOf(body.optString(PARAM_GROUP_BY, GROUP_TAX).trim(), GROUPINGS, GROUP_TAX);
      o.taxIds = idSet(body.opt(PARAM_TAX_IDS));
      o.taxCategoryIds = idSet(body.opt(PARAM_TAX_CATEGORY_IDS));
      o.search = body.optString(PARAM_SEARCH, "").trim();
      o.sort = oneOf(body.optString(PARAM_SORT, SORT_DATE).trim(), SORTS, SORT_DATE);
      o.sortDirection = oneOf(body.optString(PARAM_SORT_DIRECTION, DIRECTION_ASC).trim(),
          DIRECTIONS, DIRECTION_ASC);
      o.acctDate = DATE_TYPE_ACCT.equals(dateType);
      o.transactionType = transactionType;
      return o;
    }

    private static String oneOf(String value, Collection<String> allowed, String fallback) {
      return allowed.contains(value) ? value : fallback;
    }

    /**
     * The ids of a multi-value parameter: a JSON array, or one string of comma-separated ids (the
     * shape {@code bPartnerId} already takes). Blank entries are dropped.
     */
    private static Set<String> idSet(Object raw) {
      Set<String> ids = new LinkedHashSet<>();
      if (raw instanceof JSONArray) {
        JSONArray array = (JSONArray) raw;
        for (int i = 0; i < array.length(); i++) {
          addId(ids, array.optString(i, ""));
        }
      } else if (raw instanceof String) {
        for (String part : ((String) raw).split(",")) {
          addId(ids, part);
        }
      }
      return ids;
    }

    private static void addId(Set<String> ids, String id) {
      String trimmed = id.trim();
      if (!trimmed.isEmpty() && !"null".equals(trimmed)) {
        ids.add(trimmed);
      }
    }
  }

  private TaxReportView() {
  }

  /**
   * The {@code dateType} declaration. ETP-6618: with {@code dynamic-tax-report} on it declares the
   * report contract's values ({@code acct} / {@code operation}), the ones the SPA sends, so the
   * screen and the MCP share one set; off, the pre-ETP-6618 {@code acct} / {@code invoiced}. Both
   * invoice-date spellings are accepted either way ({@link #normalizeDateType}).
   *
   * @param name    the parameter name ({@code dateType})
   * @param dynamic whether {@code dynamic-tax-report} is on
   * @return the declaration
   */
  static NeoReportParam dateTypeParameter(String name, boolean dynamic) {
    if (dynamic) {
      return NeoReportParam.options(name,
          "Which invoice date the period filters on: 'acct' the accounting date, 'operation' the "
              + "invoice (operation) date (default: acct). The older 'invoiced' is read as "
              + "'operation'.",
          DATE_TYPES);
    }
    return NeoReportParam.options(name,
        "Which invoice date the period filters on: 'acct' the accounting date, 'invoiced' the "
            + "invoice date (default: acct).",
        List.of(DATE_TYPE_ACCT, DATE_TYPE_INVOICED_LEGACY));
  }

  /**
   * The {@code dateType} as the report reads it (trimmed): blank is {@code acct}, the legacy
   * {@code invoiced} is {@code operation}; anything else is kept (and, not being {@code acct},
   * filters on the invoice date, as it always did).
   *
   * @param raw the {@code dateType} as sent
   * @return the value the report reads
   */
  static String normalizeDateType(String raw) {
    String value = raw == null ? "" : raw.trim();
    if (value.isEmpty()) {
      return DATE_TYPE_ACCT;
    }
    return DATE_TYPE_INVOICED_LEGACY.equals(value) ? DATE_TYPE_OPERATION : value;
  }

  /**
   * ETP-6618: refuses a {@code groupBy}, {@code sort}, {@code sortDirection} or {@code dateType}
   * outside its declared values (blank = the default, accepted; the legacy {@code dateType}
   * {@code invoiced} is accepted and read as {@code operation}), with a 400 naming the field and the
   * accepted values, so a caller (an agent through {@code generate_tax_report}) can correct it. The
   * MCP flattens the nested {@code error} into its {@code detail} / {@code field} /
   * {@code allowedValues} envelope.
   *
   * @param body the request body
   * @return the refusal, or {@code null} when every option is valid
   */
  static NeoResponse validateOptions(JSONObject body) throws JSONException {
    Map<String, List<String>> closed = new LinkedHashMap<>();
    closed.put(PARAM_GROUP_BY, GROUPINGS);
    closed.put(PARAM_SORT, SORTS);
    closed.put(PARAM_SORT_DIRECTION, DIRECTIONS);
    closed.put(PARAM_DATE_TYPE, DATE_TYPES);
    for (Map.Entry<String, List<String>> e : closed.entrySet()) {
      String value = body.optString(e.getKey(), "").trim();
      // normalizeDateType maps the legacy 'invoiced' onto 'operation'; the other values pass as sent.
      String read = PARAM_DATE_TYPE.equals(e.getKey()) ? normalizeDateType(value) : value;
      if (!value.isEmpty() && !e.getValue().contains(read)) {
        return invalidOption(e.getKey(), value, e.getValue());
      }
    }
    return null;
  }

  private static NeoResponse invalidOption(String field, String value, List<String> allowed)
      throws JSONException {
    JSONObject error = new JSONObject();
    error.put("message", "Invalid value '" + value + "' for " + field + ". Accepted values: "
        + String.join(", ", allowed) + ".");
    error.put("status", INVALID_OPTION_STATUS);
    error.put("field", field);
    error.put("allowedValues", new JSONArray(allowed));
    JSONObject wrapper = new JSONObject();
    wrapper.put("error", error);
    return NeoResponse.error(INVALID_OPTION_STATUS, wrapper);
  }

  // ---------------------------------------------------------------------------------------------
  // Filters
  // ---------------------------------------------------------------------------------------------

  /**
   * The rows the view keeps: the {@code taxIds} / {@code taxCategoryIds} filters (empty = all),
   * then the search. Applied before any grouping, so the groups, the side totals and the KPIs all
   * describe the same rows the table lists.
   *
   * @param rows the query's rows of one side
   * @param o    the view options
   * @return the kept rows, in their original order
   */
  static List<TaxRow> filter(List<TaxRow> rows, Options o) {
    List<TaxRow> kept = new ArrayList<>();
    String query = o.search.toLowerCase(Locale.ROOT);
    String amountQuery = amountQuery(o.search);
    for (TaxRow r : rows) {
      if ((o.taxIds.isEmpty() || o.taxIds.contains(r.taxId))
          && (o.taxCategoryIds.isEmpty() || o.taxCategoryIds.contains(r.taxCategoryId))
          && matchesSearch(r, query, amountQuery)) {
        kept.add(r);
      }
    }
    return kept;
  }

  /**
   * Search by document number, contact (Razón Social), NIF/CIF or amount. Text fields match by
   * case-insensitive substring; an amount query ({@code 1.210,50}, {@code 1210.5}, {@code -50})
   * also matches a row whose base, tax or total, as an absolute two-decimal number, contains it.
   */
  static boolean matchesSearch(TaxRow r, String lowerQuery, String amountQuery) {
    if (lowerQuery.isEmpty()) {
      return true;
    }
    if (contains(r.docNo, lowerQuery) || contains(r.bPartner, lowerQuery)
        || contains(r.bpTaxId, lowerQuery)) {
      return true;
    }
    return amountQuery != null && (amountContains(r.taxBaseAmt, amountQuery)
        || amountContains(r.taxAmt, amountQuery) || amountContains(r.totalAmt, amountQuery));
  }

  /**
   * A search text normalised to a plain decimal ({@code 1.210,50} and {@code 1,210.50} both give
   * {@code 1210.50}), or {@code null} when the text is not an amount. The last separator is the
   * decimal one; a lone separator followed by exactly three digits is a thousands separator.
   */
  static String amountQuery(String search) {
    String s = search.replace(" ", "");
    if (s.startsWith("-")) {
      s = s.substring(1);
    }
    if (!AMOUNT_QUERY.matcher(s).matches()) {
      return null;
    }
    int lastDot = s.lastIndexOf('.');
    int lastComma = s.lastIndexOf(',');
    int decimal = Math.max(lastDot, lastComma);
    if (decimal < 0) {
      return s;
    }
    boolean bothSeparators = lastDot >= 0 && lastComma >= 0;
    boolean thousandsOnly = !bothSeparators && s.indexOf(s.charAt(decimal)) == decimal
        && s.length() - decimal - 1 == 3;
    String integerPart = s.substring(0, decimal).replace(".", "").replace(",", "");
    if (thousandsOnly) {
      return integerPart + s.substring(decimal + 1);
    }
    return integerPart + "." + s.substring(decimal + 1);
  }

  // ---------------------------------------------------------------------------------------------
  // Build
  // ---------------------------------------------------------------------------------------------

  /**
   * The {@code view} block.
   *
   * @param purchaseRows the purchase rows, already {@link #filter filtered}; {@code null} when the
   *                     transaction type leaves purchases out. Null or empty, the side is not listed
   * @param salesRows    the sales rows, already filtered; {@code null} when sales are left out.
   *                     Null or empty, the side is not listed
   * @param o            the view options
   * @param labels       the document-type names in the request language
   * @return the block
   * @throws JSONException never in practice (Jettison's checked exception)
   */
  static JSONObject build(List<TaxRow> purchaseRows, List<TaxRow> salesRows, Options o,
      DocTypeLabels labels) throws JSONException {
    JSONObject view = new JSONObject();
    view.put(PARAM_GROUP_BY, o.groupBy);
    view.put(PARAM_SORT, o.sort);
    view.put(PARAM_SORT_DIRECTION, o.sortDirection);
    view.put(PARAM_SEARCH, o.search);
    view.put(PARAM_TAX_IDS, new JSONArray(new ArrayList<>(o.taxIds)));
    view.put(PARAM_TAX_CATEGORY_IDS, new JSONArray(new ArrayList<>(o.taxCategoryIds)));

    // A side the filters or the search leave without a line is not listed: no empty
    // Compras / Ventas band on screen nor in the export, which both read these sides.
    JSONArray sides = new JSONArray();
    if (purchaseRows != null && !purchaseRows.isEmpty()) {
      sides.put(buildSide(SIDE_PURCHASE, purchaseRows, o, labels));
    }
    if (salesRows != null && !salesRows.isEmpty()) {
      sides.put(buildSide(SIDE_SALES, salesRows, o, labels));
    }
    view.put("sides", sides);
    view.put("kpis", buildKpis(purchaseRows, salesRows, o.transactionType));
    return view;
  }

  private static JSONObject buildSide(String side, List<TaxRow> rows, Options o,
      DocTypeLabels labels) throws JSONException {
    JSONObject node = new JSONObject();
    node.put("side", side);
    putTotals(node, rows);
    node.put(F_GROUPS, buildLevels(side, rows, levelsOf(o.groupBy), 0,
        new LeafContext(SIDE_SALES.equals(side), o, labels)));
    return node;
  }

  private static List<Level> levelsOf(String groupBy) {
    if (GROUP_CATEGORY.equals(groupBy)) {
      return List.of(Level.CATEGORY, Level.TAX);
    }
    if (GROUP_RATE_CONTACT.equals(groupBy)) {
      return List.of(Level.RATE, Level.CONTACT, Level.TAX);
    }
    return List.of(Level.TAX);
  }

  /** What the invoice leaves of one side need: the side, the order, the document-type names. */
  private static final class LeafContext {
    final boolean sales;
    final Options options;
    final DocTypeLabels labels;

    LeafContext(boolean sales, Options options, DocTypeLabels labels) {
      this.sales = sales;
      this.options = options;
      this.labels = labels;
    }
  }

  private static JSONArray buildLevels(String parentKey, List<TaxRow> rows, List<Level> levels,
      int depth, LeafContext leaf) throws JSONException {
    Level level = levels.get(depth);
    List<TaxRow> ordered = new ArrayList<>(rows);
    ordered.sort(level.order);
    Map<String, List<TaxRow>> byKey = new LinkedHashMap<>();
    for (TaxRow r : ordered) {
      byKey.computeIfAbsent(nz(level.key.apply(r)), k -> new ArrayList<>()).add(r);
    }
    JSONArray groups = new JSONArray();
    for (Map.Entry<String, List<TaxRow>> entry : byKey.entrySet()) {
      List<TaxRow> groupRows = entry.getValue();
      TaxRow first = groupRows.get(0);
      String key = parentKey + "|" + level.id + ":" + entry.getKey();
      JSONObject group = new JSONObject();
      group.put("key", key);
      group.put("level", level.id);
      group.put("id", entry.getKey());
      group.put("label", nz(level.label.apply(first)));
      group.put(F_RATE, groupRate(level, groupRows));
      if (level == Level.CONTACT) {
        group.put(F_BP_TAX_ID, nz(first.bpTaxId));
      }
      putTotals(group, groupRows);
      if (depth + 1 < levels.size()) {
        group.put(F_GROUPS, buildLevels(key, groupRows, levels, depth + 1, leaf));
      } else {
        group.put("invoices", buildInvoices(groupRows, leaf));
      }
      groups.put(group);
    }
    return groups;
  }

  /** The rate a group shows: the rate of its rows when they all share one, else none. */
  private static Object groupRate(Level level, List<TaxRow> rows) {
    if (level == Level.CONTACT) {
      return JSONObject.NULL;
    }
    BigDecimal rate = rows.get(0).rate;
    for (TaxRow r : rows) {
      if (rate == null || r.rate == null || rate.compareTo(r.rate) != 0) {
        return JSONObject.NULL;
      }
    }
    return rate;
  }

  private static JSONArray buildInvoices(List<TaxRow> rows, LeafContext leaf)
      throws JSONException {
    List<TaxRow> ordered = new ArrayList<>(rows);
    ordered.sort(invoiceOrder(leaf.options));
    JSONArray invoices = new JSONArray();
    for (TaxRow r : ordered) {
      boolean rectificative = isRectificative(r);
      JSONObject doc = new JSONObject();
      doc.put("invoiceId", r.invoiceId);
      doc.put("docNo", r.docNo);
      doc.put("docType", leaf.labels.label(leaf.sales, rectificative));
      doc.put("docBaseType", nz(r.docBaseType));
      doc.put("isRectificative", rectificative);
      doc.put("docDate", r.docDate);
      doc.put("acctDate", r.acctDate);
      doc.put("bPartnerId", r.bPartnerId);
      doc.put("bPartner", r.bPartner);
      doc.put(F_BP_TAX_ID, nz(r.bpTaxId));
      doc.put("bpCountry", nz(r.bpCountry));
      doc.put("bpRegion", nz(r.bpRegion));
      doc.put("taxId", r.taxId);
      doc.put("taxName", r.taxName);
      doc.put(F_RATE, r.rate);
      doc.put(F_TAX_BASE, r.rounded(r.taxBaseAmt));
      doc.put(F_TAX_AMT, r.rounded(r.taxAmt));
      doc.put(F_TOTAL_AMT, r.rounded(r.totalAmt));
      invoices.put(doc);
    }
    return invoices;
  }

  /**
   * The order of the invoice lines: by the report's date (accounting or invoice date, as
   * {@code dateType} says) or by tax base, ascending or descending; ties by document number.
   */
  static Comparator<TaxRow> invoiceOrder(Options o) {
    Comparator<TaxRow> primary;
    if (SORT_AMOUNT.equals(o.sort)) {
      primary = Comparator.comparing((TaxRow r) -> nzAmount(r.rounded(r.taxBaseAmt)));
    } else if (o.acctDate) {
      primary = Comparator.comparing((TaxRow r) -> nz(r.acctDate));
    } else {
      primary = Comparator.comparing((TaxRow r) -> nz(r.docDate));
    }
    if (DIRECTION_DESC.equals(o.sortDirection)) {
      primary = primary.reversed();
    }
    return primary.thenComparing(r -> nz(r.docNo));
  }

  /**
   * A rectificative invoice: the localization's {@code EM_Etsg_Isrectificative} on the document
   * type, or a legacy credit-memo base type (ARC / APC). Rectificatives already carry negative
   * amounts, so they subtract in every total without any sign handling here.
   */
  static boolean isRectificative(TaxRow r) {
    return "Y".equals(r.docIsRectificative) || DOC_BASE_AR_CREDIT_MEMO.equals(r.docBaseType)
        || DOC_BASE_AP_CREDIT_MEMO.equals(r.docBaseType);
  }

  // ---------------------------------------------------------------------------------------------
  // KPIs
  // ---------------------------------------------------------------------------------------------

  /**
   * The summary cards of the story, by transaction type: sales (S) base, output tax, invoices,
   * contacts; purchases (P) base, input tax, invoices, contacts; both (B) output tax, input tax,
   * difference (output - input, indicative only) and invoices. The card titles are the client's:
   * the ids stay the same whatever {@code taxType} is.
   */
  static JSONArray buildKpis(List<TaxRow> purchaseRows, List<TaxRow> salesRows,
      String transactionType) throws JSONException {
    List<TaxRow> purchase = purchaseRows != null ? purchaseRows : List.of();
    List<TaxRow> sales = salesRows != null ? salesRows : List.of();
    JSONArray kpis = new JSONArray();
    if ("S".equals(transactionType)) {
      kpis.put(kpi(KPI_TAX_BASE, TYPE_AMOUNT, sum(sales, r -> r.taxBaseAmt)));
      kpis.put(kpi(KPI_OUTPUT_TAX, TYPE_AMOUNT, sum(sales, r -> r.taxAmt)));
      kpis.put(kpi(KPI_INVOICE_COUNT, TYPE_COUNT, distinct(sales, r -> r.invoiceId)));
      kpis.put(kpi(KPI_CONTACT_COUNT, TYPE_COUNT, distinct(sales, r -> r.bPartnerId)));
    } else if ("P".equals(transactionType)) {
      kpis.put(kpi(KPI_TAX_BASE, TYPE_AMOUNT, sum(purchase, r -> r.taxBaseAmt)));
      kpis.put(kpi(KPI_INPUT_TAX, TYPE_AMOUNT, sum(purchase, r -> r.taxAmt)));
      kpis.put(kpi(KPI_INVOICE_COUNT, TYPE_COUNT, distinct(purchase, r -> r.invoiceId)));
      kpis.put(kpi(KPI_CONTACT_COUNT, TYPE_COUNT, distinct(purchase, r -> r.bPartnerId)));
    } else {
      BigDecimal output = sum(sales, r -> r.taxAmt);
      BigDecimal input = sum(purchase, r -> r.taxAmt);
      List<TaxRow> both = new ArrayList<>(purchase);
      both.addAll(sales);
      kpis.put(kpi(KPI_OUTPUT_TAX, TYPE_AMOUNT, output));
      kpis.put(kpi(KPI_INPUT_TAX, TYPE_AMOUNT, input));
      kpis.put(kpi(KPI_DIFFERENCE, TYPE_AMOUNT, output.subtract(input)));
      kpis.put(kpi(KPI_INVOICE_COUNT, TYPE_COUNT, distinct(both, r -> r.invoiceId)));
    }
    return kpis;
  }

  private static JSONObject kpi(String id, String type, Object value) throws JSONException {
    JSONObject kpi = new JSONObject();
    kpi.put("id", id);
    kpi.put("type", type);
    kpi.put("value", value);
    return kpi;
  }

  // ---------------------------------------------------------------------------------------------
  // Helpers
  // ---------------------------------------------------------------------------------------------

  private static void putTotals(JSONObject node, List<TaxRow> rows) throws JSONException {
    node.put(F_TAX_BASE, sum(rows, r -> r.taxBaseAmt));
    node.put(F_TAX_AMT, sum(rows, r -> r.taxAmt));
    node.put(F_TOTAL_AMT, sum(rows, r -> r.totalAmt));
    node.put(F_INVOICE_COUNT, distinct(rows, r -> r.invoiceId));
    node.put(F_CONTACT_COUNT, distinct(rows, r -> r.bPartnerId));
  }

  private static BigDecimal sum(List<TaxRow> rows, Function<TaxRow, BigDecimal> amount) {
    BigDecimal total = BigDecimal.ZERO;
    for (TaxRow r : rows) {
      BigDecimal v = amount.apply(r);
      if (v != null) {
        total = total.add(v);
      }
    }
    // ETP-6618: rows hold exact converted amounts; every total is rounded ONCE, here.
    // Every row of one report shares the same scale, so it is read from the first row.
    return rows.isEmpty() ? total : TaxRow.roundOnce(total, rows.get(0).scale);
  }

  private static int distinct(List<TaxRow> rows, Function<TaxRow, String> key) {
    Set<String> keys = new LinkedHashSet<>();
    for (TaxRow r : rows) {
      keys.add(nz(key.apply(r)));
    }
    return keys.size();
  }

  private static boolean contains(String value, String lowerQuery) {
    return value != null && value.toLowerCase(Locale.ROOT).contains(lowerQuery);
  }

  private static boolean amountContains(BigDecimal value, String amountQuery) {
    return value != null
        && value.abs().setScale(2, RoundingMode.HALF_UP).toPlainString().contains(amountQuery);
  }

  private static String rateKey(BigDecimal rate) {
    return rate == null ? "" : rate.stripTrailingZeros().toPlainString();
  }

  private static String lower(String s) {
    return s == null ? "" : s.toLowerCase(Locale.ROOT);
  }

  private static String nz(String s) {
    return s == null ? "" : s;
  }

  private static BigDecimal nzAmount(BigDecimal v) {
    return v == null ? BigDecimal.ZERO : v;
  }

  // ---------------------------------------------------------------------------------------------
  // What the handler declares and names
  // ---------------------------------------------------------------------------------------------

  /**
   * The view parameters, as {@code TaxReportHandler#reportParameters} declares them to the MCP
   * ({@code generate_tax_report}) while {@code dynamic-tax-report} is on.
   *
   * @return the parameter declarations, in the order the tool shows them
   */
  static List<NeoReportParam> parameters() {
    return List.of(
        NeoReportParam.options(PARAM_GROUP_BY,
            "How data.view groups each side: 'tax' side > tax > invoice, 'category' side > tax "
                + "category > tax > invoice, 'rateContact' side > rate > contact (with tax id) > "
                + "tax > invoice (default: tax). Totals are the same whatever the grouping.",
            GROUPINGS),
        NeoReportParam.optional(PARAM_TAX_IDS, NeoReportParam.TYPE_STRING,
            "Restrict to these taxes: C_Tax ids separated by commas. Default: every tax."),
        NeoReportParam.optional(PARAM_TAX_CATEGORY_IDS, NeoReportParam.TYPE_STRING,
            "Restrict to these tax categories: C_TaxCategory ids separated by commas. Default: "
                + "every category."),
        NeoReportParam.optional(PARAM_SEARCH, NeoReportParam.TYPE_STRING,
            "Keep only the invoice lines whose document number, contact name or tax id contains "
                + "this text, or whose base, tax or total contains this amount (1.210,50 or "
                + "1210.50). Groups, totals and KPIs follow."),
        NeoReportParam.options(PARAM_SORT,
            "Order of the invoice lines in each group: 'date' (the dateType date) or 'amount' "
                + "(tax base) (default: date).",
            SORTS),
        NeoReportParam.options(PARAM_SORT_DIRECTION,
            "Direction of sort (default: asc).", DIRECTIONS));
  }

  /**
   * The Etendo document-type names in the request language, each resolved once per request
   * ({@link NeoMessageText#text} reads the {@code neo_hints_<lang>.properties} catalog).
   *
   * @return the names
   */
  static DocTypeLabels catalogLabels() {
    Map<DocKind, String> cache = new EnumMap<>(DocKind.class);
    return (sales, rectificative) -> cache.computeIfAbsent(DocKind.of(sales, rectificative),
        kind -> NeoMessageText.text(kind.messageKey));
  }
}
