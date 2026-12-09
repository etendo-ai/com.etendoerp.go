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
 * All portions are Copyright © 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */

package com.etendoerp.go.mcp;

import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.IntPredicate;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import org.apache.commons.lang3.StringUtils;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.service.json.JsonConstants;

/**
 * The caller's {@code filters} and {@code orderBy} on a list served by an entity's customization
 * (ETP-6248).
 *
 * <p>Such a list never reaches the generic query, where {@link McpQuerySupport#buildWhereFromFilters}
 * applies and validates filters, so on {@code product/stock}, {@code product/price}, the invoices'
 * {@code accounting} and five other entities {@code filters} and {@code orderBy} were dropped in
 * silence: {@code filters:{nope:1}} answered 200 with every row, which an agent cannot tell from a
 * filter that matched everything — the very failure ETP-5184 closed on the generic path.
 *
 * <p>Each filter key is settled in this order:
 * <ol>
 *   <li>the customization read it ({@link McpReadProviderInputs}) — it is the customization's own
 *       input ({@code businessPartnerId} of {@code contacts/bp-stats}) and is left to it;</li>
 *   <li>the rows carry it — it is applied to them, before paging, with the generic path's
 *       operators: exact match, {@code gt/gte/lt/lte}, {@code between}, {@code in},
 *       {@code contains}, and its type refusals;</li>
 *   <li>otherwise it is refused with {@code unknown_filter_field}, naming what the rows carry and
 *       what the customization reads.</li>
 * </ol>
 * An {@code orderBy} the customization did not read sorts the rows, again before paging. When the
 * rows are empty there is nothing to read their fields from, so the entity's declared fields stand
 * in for them; an entity that declares none (a tab-less one) has nothing to judge against, and an
 * empty list stays an empty list.
 *
 * <p>Free of DAL access: the declared fields come in through a supplier, read only when needed.
 */
final class McpProvidedListQuery {

  private static final String KEY_DATA = "data";
  private static final String IDENTIFIER_SUFFIX = "$_identifier";
  private static final String KEY_ID = "id";
  private static final String DESC_SUFFIX = " desc";
  private static final String ASC_SUFFIX = " asc";
  private static final Pattern NUMBER = Pattern.compile("-?\\d+(\\.\\d+)?");
  private static final Pattern ISO_DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}([T ]\\d{2}:\\d{2}.*)?");
  /** Params the MCP read builds itself; never a customization input worth advertising. */
  private static final Set<String> BUILT_PARAMS = Set.of(JsonConstants.STARTROW_PARAMETER,
      JsonConstants.ENDROW_PARAMETER, JsonConstants.SORTBY_PARAMETER,
      McpConstants.PARAM_PARENT_ID);

  /** The type a row field is compared as, read from the values the rows hold. */
  enum Kind {
    NUMBER, BOOLEAN, DATE, TEXT, REFERENCE, NONE
  }

  private final JSONObject filters;
  private final String orderBy;
  private final McpReadProviderInputs inputs;
  private final String entityName;
  private final Supplier<List<String>> declaredFields;
  private final String scopeField;
  private List<String> declared;

  /**
   * @param filters        the caller's {@code filters}, or {@code null}
   * @param orderBy        the caller's {@code orderBy}, or {@code null}
   * @param inputs         the params the customization was handed, after it ran
   * @param entityName     the entity, for the refusals
   * @param declaredFields the entity's declared filterable fields, read only for an empty list
   * @param scopeField     the entity's link to its parent ({@code McpParentScope}), or
   *                       {@code null}
   */
  McpProvidedListQuery(JSONObject filters, String orderBy, McpReadProviderInputs inputs,
      String entityName, Supplier<List<String>> declaredFields, String scopeField) {
    this.filters = filters;
    this.orderBy = StringUtils.trimToNull(orderBy);
    this.inputs = inputs;
    this.entityName = entityName;
    this.declaredFields = declaredFields;
    this.scopeField = scopeField;
  }

  /**
   * @return whether the customization read the params as a whole: it saw every filter, so nothing
   *         is applied after it and its list is paged as before ETP-6248
   */
  boolean readWhole() {
    return inputs.wasReadWhole();
  }

  /** @return whether the customization paged itself — it read {@code _startRow}/{@code _endRow} */
  boolean pagedByProvider() {
    return consumed(JsonConstants.STARTROW_PARAMETER) || consumed(JsonConstants.ENDROW_PARAMETER);
  }

  /**
   * Filters and sorts the rows of a provided list in place.
   *
   * @param response the {@code response} object holding {@code data}
   * @return whether a filter was applied to the rows, so the count before paging is the filtered
   *         count
   * @throws McpRoutingException 422 for a filter or sort field the list does not offer, an unknown
   *     operator, or a value of the wrong type
   */
  boolean applyTo(JSONObject response) throws JSONException {
    List<JSONObject> rows = rowsOf(response.getJSONArray(KEY_DATA));
    Map<String, Predicate<JSONObject>> conditions = rowConditions(rows);
    List<SortKey> sort = rowSort(rows);
    if (pagedByProvider() && (!conditions.isEmpty() || !sort.isEmpty())) {
      // A page cannot be filtered or sorted into the right page of the whole list.
      refuseOnPage(conditions.keySet(), sort);
    }
    if (conditions.isEmpty() && sort.isEmpty()) {
      return false;
    }
    List<JSONObject> kept = new ArrayList<>(rows.size());
    for (JSONObject row : rows) {
      if (conditions.values().stream().allMatch(c -> c.test(row))) {
        kept.add(row);
      }
    }
    if (!sort.isEmpty()) {
      kept.sort(comparator(sort, kept));
    }
    response.put(KEY_DATA, new JSONArray(kept));
    return !conditions.isEmpty();
  }

  /**
   * For a body that is not a row list (a summary object): every filter and the sort must be the
   * customization's own input, as there are no rows to apply them to.
   *
   * @throws McpRoutingException 422 for the first one the customization did not read
   */
  void requireConsumed() {
    for (String key : filterKeys()) {
      if (!consumed(key) && !isParentScope(key)) {
        throw McpRoutingException.unknownFilterField(key, entityName, providerInputs());
      }
    }
    if (orderBy != null && !consumed(JsonConstants.SORTBY_PARAMETER)) {
      // Nothing to sort: the body is not a list of rows.
      List<SortKey> parts = sortParts();
      throw McpRequestRefusals.sortFieldNotAvailable(
          parts.isEmpty() ? orderBy : parts.get(0).field, entityName, List.of());
    }
  }

  // ── filters ─────────────────────────────────────────────────────────────

  private Map<String, Predicate<JSONObject>> rowConditions(List<JSONObject> rows)
      throws JSONException {
    Map<String, Predicate<JSONObject>> conditions = new LinkedHashMap<>();
    for (String key : filterKeys()) {
      if (consumed(key) || isParentScope(key)) {
        continue;
      }
      Object value = filters.get(key);
      if (isCompanionKey(key) || !offered(rows, key)) {
        throw notOffered(rows, key, value);
      }
      Kind kind = kindOf(rows, key);
      Predicate<Object> condition = condition(key, value, kind);
      conditions.put(key, row -> {
        Object cell = row.opt(key);
        return cell != null && cell != JSONObject.NULL && condition.test(cell);
      });
    }
    return conditions;
  }

  /**
   * A {@code $} companion a row carries next to a field ({@code warehouse$_identifier}) is display
   * data, not a field: the generic path resolves no property for it and refuses it with
   * {@code unknown_filter_field}, so it is refused here too rather than filtered on.
   */
  private static boolean isCompanionKey(String key) {
    return key.indexOf('$') >= 0;
  }

  private McpRoutingException notOffered(List<JSONObject> rows, String key, Object value) {
    if (inputs.wasRead(key) && (value instanceof JSONObject || value instanceof JSONArray)) {
      // The customization reads this key as an input, but only a plain value reaches it.
      return McpRoutingException.unprocessable("Filter '" + key + "' is an input of this list"
          + " and takes a plain value, not an operator", key, List.of(),
          "Send '" + key + "' as a plain value.");
    }
    return McpRoutingException.unknownFilterField(key, entityName, available(rows));
  }

  /**
   * The condition one filter value sets on a cell: exact match for a plain value, every operator
   * of an operator object. Validated here, so a bad operator or value is refused even when no row
   * would have been compared.
   */
  static Predicate<Object> condition(String key, Object value, Kind kind) throws JSONException {
    if (!(value instanceof JSONObject)) {
      Comparable<?> expected = typed(key, value, kind);
      return cell -> holds(kind, cell, expected, c -> c == 0);
    }
    JSONObject operators = (JSONObject) value;
    Predicate<Object> all = cell -> true;
    for (Iterator<?> ops = operators.keys(); ops.hasNext();) {
      String op = String.valueOf(ops.next());
      all = all.and(operator(key, op, operators.get(op), kind));
    }
    return all;
  }

  private static Predicate<Object> operator(String key, String op, Object operand, Kind kind)
      throws JSONException {
    if (McpBusinessFilters.OP_BETWEEN.equals(op)) {
      return between(key, operand, kind);
    }
    if (McpBusinessFilters.OP_IN.equals(op)) {
      return in(key, operand, kind);
    }
    if (McpBusinessFilters.OP_CONTAINS.equals(op)) {
      return contains(key, operand, kind);
    }
    if (McpBusinessFilters.operatorToSql(op) == null) {
      throw McpRoutingException.unknownFilterOperator(key, op, McpBusinessFilters.operatorKeys());
    }
    Comparable<?> bound = typed(key, operand, kind);
    switch (op) {
      case "gt":
        return cell -> holds(kind, cell, bound, c -> c > 0);
      case "gte":
        return cell -> holds(kind, cell, bound, c -> c >= 0);
      case "lt":
        return cell -> holds(kind, cell, bound, c -> c < 0);
      default:
        return cell -> holds(kind, cell, bound, c -> c <= 0);
    }
  }

  private static Predicate<Object> between(String key, Object operand, Kind kind)
      throws JSONException {
    if (!(operand instanceof JSONArray) || ((JSONArray) operand).length() != 2) {
      throw McpRequestRefusals.malformedFilterOperator(key, McpBusinessFilters.OP_BETWEEN,
          "the 'between' operator takes a two-element [from, to] array");
    }
    Comparable<?> from = typed(key, ((JSONArray) operand).get(0), kind);
    Comparable<?> to = typed(key, ((JSONArray) operand).get(1), kind);
    return cell -> holds(kind, cell, from, c -> c >= 0) && holds(kind, cell, to, c -> c <= 0);
  }

  private static Predicate<Object> in(String key, Object operand, Kind kind)
      throws JSONException {
    if (!(operand instanceof JSONArray) || ((JSONArray) operand).length() == 0) {
      throw McpRequestRefusals.malformedFilterOperator(key, McpBusinessFilters.OP_IN,
          "the 'in' operator takes a non-empty array of values");
    }
    JSONArray values = (JSONArray) operand;
    List<Comparable<?>> expected = new ArrayList<>(values.length());
    for (int i = 0; i < values.length(); i++) {
      expected.add(typed(key, values.get(i), kind));
    }
    return cell -> expected.stream().anyMatch(e -> holds(kind, cell, e, c -> c == 0));
  }

  private static Predicate<Object> contains(String key, Object operand, Kind kind) {
    if (kind == Kind.REFERENCE) {
      throw McpRequestRefusals.containsOnReference(key, operand);
    }
    if (kind != Kind.TEXT && kind != Kind.NONE) {
      throw McpRequestRefusals.malformedFilterOperator(key, McpBusinessFilters.OP_CONTAINS,
          "'contains' works only on text fields; use exact match, 'in' or a range here");
    }
    if (!(operand instanceof String) || ((String) operand).isEmpty()) {
      throw McpRequestRefusals.malformedFilterOperator(key, McpBusinessFilters.OP_CONTAINS,
          "the 'contains' operator takes a non-empty text value");
    }
    String needle = ((String) operand).toUpperCase(Locale.ROOT);
    return cell -> String.valueOf(cell).toUpperCase(Locale.ROOT).contains(needle);
  }

  // ── typed values ────────────────────────────────────────────────────────

  /**
   * A filter value as the kind of its field, refused as the generic path refuses it when it is not
   * one (ETP-5914): a word on a number, a non-date on a date, a non-boolean on a boolean.
   */
  private static Comparable<?> typed(String key, Object value, Kind kind) {
    String raw = value == null ? "" : String.valueOf(value).trim();
    switch (kind) {
      case NUMBER:
        BigDecimal parsed = value instanceof Number || NUMBER.matcher(raw).matches()
            ? number(raw) : null;
        if (parsed != null) {
          return parsed;
        }
        throw McpRequestRefusals.invalidFilterValue(key, McpBusinessFilters.TYPE_NUMBER, value);
      case BOOLEAN:
        if ("true".equalsIgnoreCase(raw) || "false".equalsIgnoreCase(raw)) {
          return Boolean.valueOf(raw);
        }
        throw McpRequestRefusals.invalidFilterValue(key, McpBusinessFilters.TYPE_BOOLEAN, value);
      case DATE:
        LocalDate date = isoDate(raw);
        if (date == null) {
          throw McpRequestRefusals.invalidFilterValue(key, McpBusinessFilters.TYPE_DATE, value);
        }
        return date;
      default:
        return raw;
    }
  }

  /** A cell as the kind of its field; {@code null} when it cannot be read as one. */
  private static Comparable<?> cellValue(Kind kind, Object cell) {
    String raw = String.valueOf(cell).trim();
    switch (kind) {
      case NUMBER:
        if (cell instanceof BigDecimal) {
          return (BigDecimal) cell;
        }
        return cell instanceof Number || NUMBER.matcher(raw).matches() ? number(raw) : null;
      case BOOLEAN:
        if (cell instanceof Boolean) {
          return (Boolean) cell;
        }
        return "true".equalsIgnoreCase(raw) || "Y".equals(raw) ? Boolean.TRUE : Boolean.FALSE;
      case DATE:
        return isoDate(raw);
      default:
        return raw;
    }
  }

  /**
   * Whether a cell compares with an expected value of the same kind as {@code test} asks. A cell
   * that cannot be read as its kind is unequal and outside every range, as a null is in the
   * generic query.
   */
  @SuppressWarnings({ "unchecked", "rawtypes" })
  private static boolean holds(Kind kind, Object cell, Comparable expected, IntPredicate test) {
    Comparable actual = cellValue(kind, cell);
    return actual != null && actual.getClass().equals(expected.getClass())
        && test.test(Integer.signum(actual.compareTo(expected)));
  }

  private static BigDecimal number(String raw) {
    try {
      return new BigDecimal(raw);
    } catch (NumberFormatException e) {
      return null;
    }
  }

  /** The {@code YYYY-MM-DD} part of an ISO date or date-time; {@code null} when it is not one. */
  private static LocalDate isoDate(String raw) {
    if (!ISO_DATE.matcher(raw).matches()) {
      return null;
    }
    try {
      return LocalDate.parse(raw.substring(0, 10));
    } catch (DateTimeException e) {
      return null;
    }
  }

  /**
   * The kind of a row field, from the first row holding a value for it. A field with a
   * {@code $_identifier} companion is a reference, compared by id.
   */
  static Kind kindOf(List<JSONObject> rows, String key) {
    boolean reference = false;
    Object sample = null;
    for (JSONObject row : rows) {
      reference = reference || row.has(key + IDENTIFIER_SUFFIX);
      Object cell = row.opt(key);
      if (sample == null && cell != null && cell != JSONObject.NULL) {
        sample = cell;
      }
    }
    if (sample instanceof Number) {
      return Kind.NUMBER;
    }
    if (sample instanceof Boolean) {
      return Kind.BOOLEAN;
    }
    if (reference) {
      return Kind.REFERENCE;
    }
    if (sample == null) {
      return Kind.NONE;
    }
    return ISO_DATE.matcher(String.valueOf(sample)).matches() ? Kind.DATE : Kind.TEXT;
  }

  // ── sort ────────────────────────────────────────────────────────────────

  /** One {@code orderBy} part. */
  private static final class SortKey {
    final String field;
    final boolean descending;

    SortKey(String field, boolean descending) {
      this.field = field;
      this.descending = descending;
    }
  }

  private List<SortKey> rowSort(List<JSONObject> rows) {
    if (orderBy == null || consumed(JsonConstants.SORTBY_PARAMETER)) {
      return List.of();
    }
    List<SortKey> parts = sortParts();
    for (SortKey part : parts) {
      if (!offered(rows, part.field)) {
        throw McpRequestRefusals.sortFieldNotAvailable(part.field, entityName, available(rows));
      }
    }
    return parts;
  }

  private List<SortKey> sortParts() {
    List<SortKey> parts = new ArrayList<>();
    for (String part : orderBy.split(",")) {
      String name = part.trim();
      boolean descending = name.startsWith("-");
      name = StringUtils.removeStart(name, "-").trim();
      String lower = name.toLowerCase(Locale.ROOT);
      if (lower.endsWith(DESC_SUFFIX)) {
        descending = true;
        name = name.substring(0, name.length() - DESC_SUFFIX.length()).trim();
      } else if (lower.endsWith(ASC_SUFFIX)) {
        name = name.substring(0, name.length() - ASC_SUFFIX.length()).trim();
      }
      if (!name.isEmpty()) {
        parts.add(new SortKey(name, descending));
      }
    }
    return parts;
  }

  /**
   * The rows' order for the sort keys, as the generic list sorts: a reference by its identifier,
   * nulls last ascending and first descending (PostgreSQL's default), then {@code id} so paging
   * over tied values is stable (ETP-5852, M-188).
   */
  private static Comparator<JSONObject> comparator(List<SortKey> sort, List<JSONObject> rows) {
    Comparator<JSONObject> order = (a, b) -> 0;
    boolean byId = false;
    for (SortKey key : sort) {
      byId = byId || KEY_ID.equals(key.field);
      order = order.thenComparing(fieldOrder(key, rows));
    }
    if (!byId && rows.stream().anyMatch(r -> r.has(KEY_ID))) {
      order = order.thenComparing(fieldOrder(new SortKey(KEY_ID, false), rows));
    }
    return order;
  }

  private static Comparator<JSONObject> fieldOrder(SortKey key, List<JSONObject> rows) {
    Kind kind = kindOf(rows, key.field);
    String field = kind == Kind.REFERENCE ? key.field + IDENTIFIER_SUFFIX : key.field;
    Kind compared = kind == Kind.REFERENCE ? Kind.TEXT : kind;
    return (a, b) -> {
      Comparable<?> x = sortValue(compared, a.opt(field));
      Comparable<?> y = sortValue(compared, b.opt(field));
      int order;
      if (x == null || y == null) {
        // PostgreSQL's default: nulls last ascending, so first descending once reversed below.
        order = Boolean.compare(x == null, y == null);
      } else {
        order = compareValues(x, y);
      }
      return key.descending ? -order : order;
    };
  }

  private static Comparable<?> sortValue(Kind kind, Object cell) {
    return cell == null || cell == JSONObject.NULL ? null : cellValue(kind, cell);
  }

  @SuppressWarnings({ "unchecked", "rawtypes" })
  private static int compareValues(Comparable x, Comparable y) {
    if (!x.getClass().equals(y.getClass()) || x instanceof String) {
      return textOrder(String.valueOf(x), String.valueOf(y));
    }
    return x.compareTo(y);
  }

  private static int textOrder(String a, String b) {
    int folded = String.CASE_INSENSITIVE_ORDER.compare(a, b);
    return folded != 0 ? folded : a.compareTo(b);
  }

  // ── shared ──────────────────────────────────────────────────────────────

  private List<String> filterKeys() {
    List<String> keys = new ArrayList<>();
    if (filters != null) {
      for (Iterator<?> it = filters.keys(); it.hasNext();) {
        keys.add(String.valueOf(it.next()));
      }
    }
    return keys;
  }

  /** A param the customization was handed and read: its own input. */
  private boolean consumed(String key) {
    return inputs.carries(key) && inputs.wasRead(key);
  }

  /**
   * A filter on the link to the parent, naming the very parent the customization was handed as
   * {@code parentId} and read: the scope the customization already applied, not a row condition.
   * An agent may send both, and a customization's rows need not carry the link
   * ({@code product/stock} rows do not name their product).
   */
  private boolean isParentScope(String key) {
    return key.equals(scopeField) && consumed(McpConstants.PARAM_PARENT_ID)
        && !(filters.opt(key) instanceof JSONObject)
        && String.valueOf(filters.opt(key)).equals(inputs.peek(McpConstants.PARAM_PARENT_ID));
  }

  /**
   * Whether the list offers {@code key} as a field: a row carries it, or — on an empty list — the
   * entity declares it (or declares nothing to judge against).
   */
  private boolean offered(List<JSONObject> rows, String key) {
    if (!rows.isEmpty()) {
      return rows.stream().anyMatch(r -> r.has(key));
    }
    List<String> names = declared();
    return names.isEmpty() || names.contains(key);
  }

  /** What a refusal advertises: the fields of the rows (or the declared ones), and the inputs. */
  private List<String> available(List<JSONObject> rows) {
    Set<String> names = new TreeSet<>();
    if (rows.isEmpty()) {
      names.addAll(declared());
    }
    for (JSONObject row : rows) {
      for (Iterator<?> keys = row.keys(); keys.hasNext();) {
        String name = McpDefaultsView.baseProperty(String.valueOf(keys.next()));
        if (!name.isEmpty() && name.charAt(0) != '_') {
          names.add(name);
        }
      }
    }
    names.addAll(providerInputs());
    return new ArrayList<>(names);
  }

  private List<String> providerInputs() {
    Set<String> names = new TreeSet<>(inputs.keysLookedUp());
    names.removeAll(BUILT_PARAMS);
    return new ArrayList<>(names);
  }

  private List<String> declared() {
    if (declared == null) {
      declared = declaredFields == null ? List.of() : declaredFields.get();
    }
    return declared;
  }

  private void refuseOnPage(Set<String> filterKeysOnRows, List<SortKey> sort) {
    if (!filterKeysOnRows.isEmpty()) {
      throw McpRoutingException.unknownFilterField(filterKeysOnRows.iterator().next(),
          entityName, providerInputs());
    }
    throw McpRequestRefusals.sortFieldNotAvailable(sort.get(0).field, entityName, List.of());
  }

  private static List<JSONObject> rowsOf(JSONArray data) {
    List<JSONObject> rows = new ArrayList<>(data.length());
    for (int i = 0; i < data.length(); i++) {
      JSONObject row = data.optJSONObject(i);
      if (row != null) {
        rows.add(row);
      }
    }
    return rows;
  }
}
