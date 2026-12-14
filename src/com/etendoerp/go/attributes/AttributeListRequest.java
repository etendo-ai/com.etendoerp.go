/*
 * *************************************************************************
 * The contents of this file are subject to the Etendo License (the "License").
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

package com.etendoerp.go.attributes;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.schemaforge.NeoErrorResponses;
import com.etendoerp.go.schemaforge.NeoMessageText;
import com.etendoerp.go.schemaforge.NeoResponse;

/** Parses and validates attribute filter/sort query parameters without accessing the DAL. */
public final class AttributeListRequest {

  static final String FILTERS = "attrFilters";
  static final String FILTER_DEF = "attrFilterDef";
  static final String FILTER_MIN = "attrFilterMin";
  static final String FILTER_MAX = "attrFilterMax";
  static final String FILTER_PREFIX = "attrFilterPrefix";
  static final String FILTER_EQ = "attrFilterEq";
  static final String SORT_DEF = "attrSortDef";
  static final String SORT_DIR = "attrSortDir";
  private static final int MAX_FILTERS = 20;
  private static final String OPERAND_MIN = "min";
  private static final String OPERAND_MAX = "max";
  private static final String OPERAND_PREFIX = "prefix";
  private static final String OPERAND_EQUALS = "equals";
  private static final String KEY_OPERATOR = "operator";
  private static final String KEY_VALUE = "value";
  private static final String KEY_START = "start";
  private static final String KEY_END = "end";
  private static final int MAX_LIST_VALUES = 100;

  static final String OP_EQUALS = "equals";
  static final String OP_NOT_EQUAL = "notEqual";
  static final String OP_GREATER_THAN = "greaterThan";
  static final String OP_GREATER_OR_EQUAL = "greaterOrEqual";
  static final String OP_LESS_THAN = "lessThan";
  static final String OP_LESS_OR_EQUAL = "lessOrEqual";
  static final String OP_BETWEEN = "between";
  static final String OP_IS_NULL = "isNull";
  static final String OP_IS_NOT_NULL = "isNotNull";
  static final String OP_I_CONTAINS = "iContains";
  static final String OP_I_NOT_CONTAINS = "iNotContains";
  static final String OP_I_STARTS_WITH = "iStartsWith";
  static final String OP_I_EQUALS = "iEquals";
  static final String OP_I_NOT_EQUAL = "iNotEqual";
  /** Internal: the legacy case-sensitive {@code prefix} of a text attribute. */
  static final String OP_STARTS_WITH = "startsWith";

  private static final List<String> TEXT_OPERATORS = List.of(OP_I_CONTAINS, OP_I_NOT_CONTAINS, OP_I_STARTS_WITH,
      OP_I_EQUALS, OP_I_NOT_EQUAL, OP_IS_NULL, OP_IS_NOT_NULL);
  private static final List<String> NUMBER_OPERATORS = List.of(OP_EQUALS, OP_NOT_EQUAL, OP_GREATER_THAN,
      OP_GREATER_OR_EQUAL, OP_LESS_THAN, OP_LESS_OR_EQUAL, OP_BETWEEN, OP_IS_NULL, OP_IS_NOT_NULL);
  private static final List<String> DATE_OPERATORS = List.of(OP_EQUALS, OP_LESS_THAN, OP_GREATER_THAN, OP_BETWEEN,
      OP_IS_NULL, OP_IS_NOT_NULL);
  private static final List<String> LIST_OPERATORS = List.of(OP_EQUALS, OP_NOT_EQUAL, OP_IS_NULL, OP_IS_NOT_NULL);

  /** {@code error.code} of an attribute list parameter sent without the one it depends on. */
  public static final String CODE_ORPHAN_PARAMETER = "custom_fields_orphan_parameter";
  /** Message key of that refusal ({@code neo_hints_*.properties}). */
  public static final String MSG_ORPHAN_PARAMETER = "ETGO_CustomFieldsOrphanParameter";
  /** {@code error.code} of an attribute parameter on a {@code _distinct} / {@code _summary} value fetch. */
  public static final String CODE_WITH_LIST_CRITERIA = "custom_fields_with_list_criteria";
  /** Message key of that refusal ({@code neo_hints_*.properties}). */
  public static final String MSG_WITH_LIST_CRITERIA = "ETGO_CustomFieldsWithListCriteria";

  /** The value-fetch parameters that never read the attribute parameters (accepted debt of the flag). */
  static final List<String> VALUE_FETCH_PARAMETERS = List.of("_distinct", "_summary");
  private static final List<String> FILTER_SATELLITES = List.of(FILTER_MIN, FILTER_MAX, FILTER_PREFIX, FILTER_EQ);

  /** A definition the caller has already checked (exists, active, targets the current table, readable client). */
  public static final class Definition {
    private final String id;
    private final boolean number;
    private final boolean date;
    private final boolean enumeration;

    /**
     * A text or number definition (neither date nor list).
     *
     * @param id     the definition id
     * @param number whether its values are numbers; otherwise they are text
     */
    public Definition(String id, boolean number) {
      this(id, number, false, false);
    }

    /**
     * A definition of any supported type.
     *
     * @param id          the definition id
     * @param number      whether its values are numbers
     * @param date        whether its values are dates
     * @param enumeration whether its values are keys of a list of options
     */
    public Definition(String id, boolean number, boolean date, boolean enumeration) {
      this.id = id;
      this.number = number;
      this.date = date;
      this.enumeration = enumeration;
    }

    public String getId() { return id; }
    public boolean isNumber() { return number; }
    public boolean isDate() { return date; }
    public boolean isEnumeration() { return enumeration; }
  }

  /**
   * A single AND-ed filter condition: an operator over the definition's value and its typed operands
   * ({@code String}, {@code BigDecimal}, {@code LocalDate}, or a {@code List<String>} of option keys).
   * Besides the public operators, the legacy operands map to two internal ones on text: {@code startsWith}
   * (case-sensitive prefix) and {@code equals} (case-sensitive exact value).
   */
  public static final class Filter {
    private final Definition definition;
    private final String operator;
    private final List<Object> values;

    private Filter(Definition definition, String operator, List<Object> values) {
      this.definition = definition;
      this.operator = operator;
      this.values = values;
    }

    public Definition getDefinition() { return definition; }
    public String getOperator() { return operator; }
    public List<Object> getValues() { return values; }
  }

  private final List<Filter> parsedFilters = new ArrayList<>();
  private Definition sortDefinition;
  private boolean descending;

  private AttributeListRequest() { }

  /**
   * Whether the request names any attribute filter or sort, so the attribute-aware list must serve it.
   *
   * @param params the request query parameters; may be {@code null}
   * @return true when the request names any attribute filter or sort
   */
  public static boolean applies(Map<String, String> params) {
    return params != null && (params.containsKey(FILTERS) || params.containsKey(FILTER_DEF)
        || params.containsKey(SORT_DEF));
  }

  /**
   * The refusal of attribute list parameters that would otherwise be silently ignored or give a wrong page.
   * <ul>
   *   <li>400 {@code custom_fields_orphan_parameter}: {@code attrSortDir} without {@code attrSortDef}; an
   *       {@code attrFilterMin/Max/Prefix/Eq} without {@code attrFilterDef}; the single-filter parameters together
   *       with {@code attrFilters} (only one form is read).</li>
   *   <li>400 {@code custom_fields_with_list_criteria}: a {@code _distinct} / {@code _summary} fetch, which never
   *       reads the attribute parameters (the values and totals would ignore them). The REST {@code _distinct}
   *       fetch is answered before this check runs, so there it only guards other callers.</li>
   * </ul>
   * The list's own {@code criteria} and {@code _sortBy} combine with the attribute filter and sort (ETP-6591): the
   * attribute page starts from core's query for the same parameters ({@link AttributeListQuery}).
   *
   * @param params the request query parameters; may be {@code null}
   * @return the 400 response, or {@code null} when the parameters are consistent
   */
  public static NeoResponse refusal(Map<String, String> params) {
    if (params == null || params.isEmpty()) {
      return null;
    }
    boolean satellites = FILTER_SATELLITES.stream().anyMatch(params::containsKey);
    boolean orphan = (params.containsKey(SORT_DIR) && !params.containsKey(SORT_DEF))
        || (satellites && !params.containsKey(FILTER_DEF))
        || (params.containsKey(FILTERS) && (params.containsKey(FILTER_DEF) || satellites));
    if (orphan) {
      return error(CODE_ORPHAN_PARAMETER, MSG_ORPHAN_PARAMETER);
    }
    if (VALUE_FETCH_PARAMETERS.stream().anyMatch(params::containsKey)) {
      return error(CODE_WITH_LIST_CRITERIA, MSG_WITH_LIST_CRITERIA);
    }
    return null;
  }

  private static NeoResponse error(String code, String key) {
    return NeoErrorResponses.toResponse(400, code, NeoMessageText.text(key), List.of(key));
  }

  /**
   * Parses the attribute filter (the {@code attrFilters} JSON array, or the single-filter parameters) and the
   * attribute sort of a request.
   *
   * @param params      the request query parameters
   * @param definitions resolves a definition id to its checked definition; throws when it is not usable
   * @return the parsed request
   * @throws IllegalArgumentException when a parameter is malformed or does not fit the definition's type
   */
  public static AttributeListRequest parse(Map<String, String> params,
      Function<String, Definition> definitions) {
    AttributeListRequest request = new AttributeListRequest();
    if (params.containsKey(FILTERS)) {
      request.parseArray(params.get(FILTERS), definitions);
    } else if (params.containsKey(FILTER_DEF)) {
      Definition definition = definitions.apply(checkedId(params.get(FILTER_DEF), FILTER_DEF));
      request.parsedFilters.add(parseFilter(definition,
          FilterOperands.read(params::containsKey, params::get, FILTER_MIN, FILTER_MAX, FILTER_PREFIX, FILTER_EQ)));
    }
    if (params.containsKey(SORT_DEF)) {
      request.sortDefinition = definitions.apply(checkedId(params.get(SORT_DEF), SORT_DEF));
      String direction = params.getOrDefault(SORT_DIR, "asc").toLowerCase();
      if (!"asc".equals(direction) && !"desc".equals(direction)) {
        throw new IllegalArgumentException(SORT_DIR + " must be asc or desc");
      }
      request.descending = "desc".equals(direction);
    }
    return request;
  }

  private void parseArray(String raw, Function<String, Definition> definitions) {
    final JSONArray array;
    try {
      array = new JSONArray(raw);
    } catch (JSONException e) {
      throw new IllegalArgumentException(FILTERS + " must be a JSON array of filter objects");
    }
    if (array.length() > MAX_FILTERS) {
      throw new IllegalArgumentException(FILTERS + " supports at most " + MAX_FILTERS + " filters");
    }
    for (int index = 0; index < array.length(); index++) {
      Object item = array.opt(index);
      if (!(item instanceof JSONObject)) {
        throw new IllegalArgumentException(FILTERS + " entries must be objects");
      }
      JSONObject json = (JSONObject) item;
      String id = checkedId(json.optString("definitionId", null), FILTERS + "[" + index + "].definitionId");
      Definition definition = definitions.apply(id);
      FilterOperands legacy = FilterOperands.read(json::has, key -> optional(json, key),
          OPERAND_MIN, OPERAND_MAX, OPERAND_PREFIX, OPERAND_EQUALS);
      if (!json.has(KEY_OPERATOR)) {
        parsedFilters.add(parseFilter(definition, legacy));
      } else if (legacy.hasMin || legacy.hasMax || legacy.hasPrefix || legacy.hasEquals) {
        throw new IllegalArgumentException(FILTERS + "[" + index + "] uses operator together with min, max, prefix"
            + " or equals; send one form only");
      } else {
        parsedFilters.add(parseOperatorFilter(definition, json));
      }
    }
  }

  private static String optional(JSONObject json, String key) {
    Object value = json.opt(key);
    return value == null || value == JSONObject.NULL ? null : String.valueOf(value);
  }

  /** The raw operands of one filter, each with whether the request sent it (a sent operand may be {@code null}). */
  private static final class FilterOperands {
    private String minValue;
    private String maxValue;
    private String prefixValue;
    private String equalsValue;
    private boolean hasMin;
    private boolean hasMax;
    private boolean hasPrefix;
    private boolean hasEquals;

    /**
     * Reads the four operands of one filter from a request source.
     *
     * @param sent      whether the source carries a key
     * @param valueOf   the value of a key in the source, or {@code null}
     * @param minKey    the key of the lower bound
     * @param maxKey    the key of the upper bound
     * @param prefixKey the key of the text prefix
     * @param equalsKey the key of the exact value
     * @return the operands as sent
     */
    static FilterOperands read(Predicate<String> sent, UnaryOperator<String> valueOf, String minKey, String maxKey,
        String prefixKey, String equalsKey) {
      FilterOperands operands = new FilterOperands();
      operands.minValue = valueOf.apply(minKey);
      operands.maxValue = valueOf.apply(maxKey);
      operands.prefixValue = valueOf.apply(prefixKey);
      operands.equalsValue = valueOf.apply(equalsKey);
      operands.hasMin = sent.test(minKey);
      operands.hasMax = sent.test(maxKey);
      operands.hasPrefix = sent.test(prefixKey);
      operands.hasEquals = sent.test(equalsKey);
      return operands;
    }
  }

  /** A filter in the legacy min/max/prefix/equals form, as the operator it means. */
  private static Filter parseFilter(Definition definition, FilterOperands operands) {
    checkOperandsFitType(definition, operands);
    Object min = null;
    Object max = null;
    if (definition.isNumber()) {
      BigDecimal minNumber = operands.hasMin ? decimal(operands.minValue, OPERAND_MIN) : null;
      BigDecimal maxNumber = operands.hasMax ? decimal(operands.maxValue, OPERAND_MAX) : null;
      checkNumberEqualsAndRange(operands, minNumber, maxNumber);
      min = minNumber;
      max = maxNumber;
    } else if (definition.isDate()) {
      LocalDate minDate = operands.hasMin ? date(operands.minValue, OPERAND_MIN) : null;
      LocalDate maxDate = operands.hasMax ? date(operands.maxValue, OPERAND_MAX) : null;
      checkDateEqualsAndRange(operands, minDate, maxDate);
      min = minDate;
      max = maxDate;
    }
    checkOperandsNotEmpty(operands);
    if (operands.hasEquals) {
      return new Filter(definition, OP_EQUALS, List.of(typedScalar(definition, operands.equalsValue, OPERAND_EQUALS)));
    }
    if (operands.hasPrefix) {
      return new Filter(definition, OP_STARTS_WITH, List.of(operands.prefixValue));
    }
    if (min != null && max != null) {
      return new Filter(definition, OP_BETWEEN, List.of(min, max));
    }
    return min != null ? new Filter(definition, OP_GREATER_OR_EQUAL, List.of(min))
        : new Filter(definition, OP_LESS_OR_EQUAL, List.of(max));
  }

  /**
   * A filter in the operator form: {@code operator} plus {@code value}, or {@code start} and {@code end} for
   * {@code between}, or nothing for {@code isNull} / {@code isNotNull}.
   */
  private static Filter parseOperatorFilter(Definition definition, JSONObject json) {
    String operator = optional(json, KEY_OPERATOR);
    if (operator == null || !operatorsOf(definition).contains(operator)) {
      throw new IllegalArgumentException("operator " + operator + " does not apply to " + typeName(definition)
          + " attributes");
    }
    boolean nullCheck = OP_IS_NULL.equals(operator) || OP_IS_NOT_NULL.equals(operator);
    boolean between = OP_BETWEEN.equals(operator);
    boolean hasValue = json.has(KEY_VALUE);
    boolean hasRange = json.has(KEY_START) || json.has(KEY_END);
    if (nullCheck) {
      if (hasValue || hasRange) {
        throw new IllegalArgumentException(operator + " takes no value");
      }
      return new Filter(definition, operator, List.of());
    }
    if (between) {
      if (hasValue || !json.has(KEY_START) || !json.has(KEY_END)) {
        throw new IllegalArgumentException("between needs start and end, and no value");
      }
      return new Filter(definition, operator, betweenValues(definition, optional(json, KEY_START),
          optional(json, KEY_END)));
    }
    if (hasRange || !hasValue) {
      throw new IllegalArgumentException(operator + " needs a value, and no start or end");
    }
    Object raw = json.opt(KEY_VALUE);
    if (raw instanceof JSONArray) {
      if (!definition.isEnumeration()) {
        throw new IllegalArgumentException("a list of values applies to list attributes only");
      }
      return new Filter(definition, operator, List.of(optionKeys((JSONArray) raw)));
    }
    String value = optional(json, KEY_VALUE);
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException("value must not be empty");
    }
    return new Filter(definition, operator, List.of(typedScalar(definition, value, KEY_VALUE)));
  }

  private static List<Object> betweenValues(Definition definition, String start, String end) {
    if (definition.isNumber()) {
      BigDecimal from = decimal(start, KEY_START);
      BigDecimal to = decimal(end, KEY_END);
      if (from.compareTo(to) > 0) {
        throw new IllegalArgumentException("start must not be greater than end");
      }
      return List.of(from, to);
    }
    LocalDate from = date(start, KEY_START);
    LocalDate to = date(end, KEY_END);
    if (from.isAfter(to)) {
      throw new IllegalArgumentException("start date must not be after end date");
    }
    return List.of(from, to);
  }

  /** The option keys of a list filter: 1 to {@value #MAX_LIST_VALUES} non-blank strings. */
  private static List<String> optionKeys(JSONArray array) {
    if (array.length() == 0 || array.length() > MAX_LIST_VALUES) {
      throw new IllegalArgumentException("a list of values needs 1 to " + MAX_LIST_VALUES + " entries");
    }
    List<String> keys = new ArrayList<>();
    for (int i = 0; i < array.length(); i++) {
      Object item = array.opt(i);
      if (!(item instanceof String) || ((String) item).isBlank()) {
        throw new IllegalArgumentException("a list of values holds non-empty strings only");
      }
      keys.add((String) item);
    }
    return keys;
  }

  /** A single operand typed for the definition: a number, a calendar day or the text itself. */
  private static Object typedScalar(Definition definition, String value, String parameter) {
    if (definition.isNumber()) {
      return decimal(value, parameter);
    }
    return definition.isDate() ? date(value, parameter) : value;
  }

  private static List<String> operatorsOf(Definition definition) {
    if (definition.isNumber()) {
      return NUMBER_OPERATORS;
    }
    if (definition.isDate()) {
      return DATE_OPERATORS;
    }
    return definition.isEnumeration() ? LIST_OPERATORS : TEXT_OPERATORS;
  }

  private static String typeName(Definition definition) {
    if (definition.isNumber()) {
      return "numeric";
    }
    if (definition.isDate()) {
      return "date";
    }
    return definition.isEnumeration() ? "list" : "text";
  }

  /** Refuses an operand the definition's type does not support, and {@code equals} combined with another one. */
  private static void checkOperandsFitType(Definition definition, FilterOperands operands) {
    if (operands.hasPrefix && (definition.isNumber() || definition.isDate() || definition.isEnumeration())) {
      throw new IllegalArgumentException("prefix applies to text attributes only");
    }
    if ((operands.hasMin || operands.hasMax) && !definition.isNumber() && !definition.isDate()) {
      throw new IllegalArgumentException("min/max applies to numeric or date attributes only");
    }
    if (operands.hasEquals && (operands.hasMin || operands.hasMax || operands.hasPrefix)) {
      throw new IllegalArgumentException("equals cannot be combined with a range or prefix in one filter");
    }
  }

  /** Validates a sent {@code equals} as a number and refuses a lower bound above the upper one. */
  private static void checkNumberEqualsAndRange(FilterOperands operands, BigDecimal minNumber, BigDecimal maxNumber) {
    if (operands.hasEquals) {
      decimal(operands.equalsValue, OPERAND_EQUALS);
    }
    if (minNumber != null && maxNumber != null && minNumber.compareTo(maxNumber) > 0) {
      throw new IllegalArgumentException("min must not be greater than max");
    }
  }

  /** Validates a sent {@code equals} as a date and refuses a lower bound after the upper one. */
  private static void checkDateEqualsAndRange(FilterOperands operands, LocalDate minDate, LocalDate maxDate) {
    if (operands.hasEquals) {
      date(operands.equalsValue, OPERAND_EQUALS);
    }
    if (minDate != null && maxDate != null && minDate.isAfter(maxDate)) {
      throw new IllegalArgumentException("min date must not be after max date");
    }
  }

  /** Refuses a blank {@code prefix} or {@code equals}, and a filter that sends no operand at all. */
  private static void checkOperandsNotEmpty(FilterOperands operands) {
    if (operands.hasPrefix && (operands.prefixValue == null || operands.prefixValue.isBlank())) {
      throw new IllegalArgumentException("prefix must not be empty");
    }
    if (operands.hasEquals && (operands.equalsValue == null || operands.equalsValue.isBlank())) {
      throw new IllegalArgumentException("equals must not be empty");
    }
    if (!operands.hasMin && !operands.hasMax && !operands.hasPrefix && !operands.hasEquals) {
      throw new IllegalArgumentException("each attribute filter needs min, max, prefix or equals");
    }
  }

  private static String checkedId(String id, String parameter) {
    if (id == null || !id.matches("[0-9A-Fa-f]{32}")) {
      throw new IllegalArgumentException(parameter + " is not a valid attribute definition id");
    }
    return id;
  }

  private static BigDecimal decimal(String value, String parameter) {
    try { return new BigDecimal(value.trim()); }
    catch (NumberFormatException | NullPointerException e) {
      throw new IllegalArgumentException(parameter + " is not a number");
    }
  }

  private static LocalDate date(String value, String parameter) {
    try { return LocalDate.parse(value); }
    catch (DateTimeParseException | NullPointerException e) {
      throw new IllegalArgumentException(parameter + " must be a date in yyyy-MM-dd format");
    }
  }

  public List<Filter> getFilters() { return parsedFilters; }
  public Definition getSortDefinition() { return sortDefinition; }
  public boolean isDescending() { return descending; }
}
