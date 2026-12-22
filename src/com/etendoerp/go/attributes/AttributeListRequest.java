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
import java.util.regex.Pattern;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.schemaforge.NeoContext;
import com.etendoerp.go.schemaforge.NeoErrorResponses;
import com.etendoerp.go.schemaforge.NeoMessageText;
import com.etendoerp.go.schemaforge.NeoRefusalException;
import com.etendoerp.go.schemaforge.NeoResponse;

/**
 * Parses and validates attribute filter/sort query parameters. Parsing does not query entities; only the refusal
 * path reads the DB, to build the translated text through {@link NeoMessageText} (the AD_MESSAGE translation row).
 */
public final class AttributeListRequest {

  static final String FILTERS = "attrFilters";
  static final String FILTER_DEF = "attrFilterDef";
  static final String FILTER_MIN = "attrFilterMin";
  static final String FILTER_MAX = "attrFilterMax";
  static final String FILTER_PREFIX = "attrFilterPrefix";
  static final String FILTER_EQ = "attrFilterEq";
  static final String SORT_DEF = "attrSortDef";
  static final String SORT_DIR = "attrSortDir";
  /** ETP-6828: the key of an attribute condition inside the list's {@code criteria} tree. */
  static final String CRITERIA_FILTER = "attrFilter";
  /** The key as a JSON member name: a string value that merely contains it is written with escaped quotes. */
  private static final Pattern CRITERIA_FILTER_MEMBER = Pattern.compile("\"" + CRITERIA_FILTER + "\"\\s*+:");
  static final int MAX_FILTERS = 20;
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
  // ETP-6584: greaterOrEqual / lessOrEqual back the public API's gte / lte on a date custom field; the HQL already
  // served them for the legacy min / max form (inclusive calendar days).
  private static final List<String> DATE_OPERATORS = List.of(OP_EQUALS, OP_LESS_THAN, OP_LESS_OR_EQUAL,
      OP_GREATER_THAN, OP_GREATER_OR_EQUAL, OP_BETWEEN, OP_IS_NULL, OP_IS_NOT_NULL);
  private static final List<String> LIST_OPERATORS = List.of(OP_EQUALS, OP_NOT_EQUAL, OP_IS_NULL, OP_IS_NOT_NULL);

  /** {@code error.code} of an attribute list parameter sent without the one it depends on. */
  public static final String CODE_ORPHAN_PARAMETER = "custom_fields_orphan_parameter";
  /** Message key of that refusal ({@code neo_hints_*.properties}). */
  public static final String MSG_ORPHAN_PARAMETER = "ETGO_CustomFieldsOrphanParameter";
  /** {@code error.code} of attribute filter/sort parameters on a read by id ({@code ?id=} or the path). */
  public static final String CODE_WITH_RECORD_ID = "custom_fields_with_record_id";
  /** Message key of that refusal ({@code neo_hints_*.properties}). */
  public static final String MSG_WITH_RECORD_ID = "ETGO_CustomFieldsWithRecordId";
  /** {@code error.code} of a malformed attribute list parameter; its message key names what is wrong. */
  public static final String CODE_INVALID_PARAMETER = "custom_fields_invalid_parameter";

  // Message keys of the malformed-parameter refusals (neo_hints_*.properties, ETP-6591).
  static final String MSG_INVALID_DEFINITION_ID = "ETGO_CustomFieldsInvalidDefinitionId";
  static final String MSG_SORT_DIRECTION = "ETGO_CustomFieldsSortDirection";
  static final String MSG_FILTERS_NOT_ARRAY = "ETGO_CustomFieldsFiltersNotArray";
  static final String MSG_TOO_MANY_FILTERS = "ETGO_CustomFieldsTooManyFilters";
  static final String MSG_FILTER_NOT_OBJECT = "ETGO_CustomFieldsFilterNotObject";
  static final String MSG_MIXED_FILTER_FORMS = "ETGO_CustomFieldsMixedFilterForms";
  static final String MSG_OPERATOR_NOT_FOR_TYPE = "ETGO_CustomFieldsOperatorNotForType";
  static final String MSG_OPERATOR_TAKES_NO_VALUE = "ETGO_CustomFieldsOperatorTakesNoValue";
  static final String MSG_BETWEEN_NEEDS_RANGE = "ETGO_CustomFieldsBetweenNeedsRange";
  static final String MSG_OPERATOR_NEEDS_VALUE = "ETGO_CustomFieldsOperatorNeedsValue";
  static final String MSG_VALUE_LIST_NOT_FOR_TYPE = "ETGO_CustomFieldsValueListNotForType";
  static final String MSG_VALUE_LIST_SIZE = "ETGO_CustomFieldsValueListSize";
  static final String MSG_VALUE_LIST_ENTRIES = "ETGO_CustomFieldsValueListEntries";
  static final String MSG_EMPTY_OPERAND = "ETGO_CustomFieldsEmptyOperand";
  static final String MSG_RANGE_REVERSED = "ETGO_CustomFieldsRangeReversed";
  static final String MSG_PREFIX_TEXT_ONLY = "ETGO_CustomFieldsPrefixTextOnly";
  static final String MSG_RANGE_NUMBER_OR_DATE_ONLY = "ETGO_CustomFieldsRangeNumberOrDateOnly";
  static final String MSG_EQUALS_COMBINED = "ETGO_CustomFieldsEqualsCombined";
  static final String MSG_FILTER_WITHOUT_OPERAND = "ETGO_CustomFieldsFilterWithoutOperand";
  static final String MSG_NOT_A_NUMBER = "ETGO_CustomFieldsNotANumber";
  static final String MSG_NOT_A_DATE = "ETGO_CustomFieldsNotADate";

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
        || params.containsKey(SORT_DEF) || carriesCriteriaFilter(params));
  }

  /**
   * Whether the list's {@code criteria} holds an attribute condition ({@value #CRITERIA_FILTER}, ETP-6828).
   *
   * @param params the request query parameters
   * @return true when one of its members is named {@value #CRITERIA_FILTER}
   */
  static boolean carriesCriteriaFilter(Map<String, String> params) {
    String criteria = params.get("criteria");
    return criteria != null && CRITERIA_FILTER_MEMBER.matcher(criteria).find();
  }

  /**
   * The refusal of attribute list parameters that would otherwise be silently ignored or give a wrong page.
   * <ul>
   *   <li>400 {@code custom_fields_orphan_parameter}: {@code attrSortDir} without {@code attrSortDef}; an
   *       {@code attrFilterMin/Max/Prefix/Eq} without {@code attrFilterDef}; the single-filter parameters together
   *       with {@code attrFilters} (only one form is read).</li>
   * </ul>
   * A {@code _distinct} value fetch (ETP-6832) and a {@code _summary} fetch (ETP-6833) apply the attribute filter
   * ({@link AttributeListQuery#narrowing}) and are not refused.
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
    return null;
  }

  /**
   * The refusal of attribute filter/sort parameters on a read by id ({@code ?id=} or {@code /<entity>/<id>}): 400
   * {@code custom_fields_with_record_id}. A read by id is not a list, so they would otherwise be ignored in silence
   * (the path id) or run without the list read predicate (the query-string id).
   *
   * @param context the NEO request; {@code null} is untouched
   * @return the 400 response, or {@code null} when the request names no attribute filter or sort or is not a read by id
   */
  public static NeoResponse refusalWithRecordId(NeoContext context) {
    boolean withId = context != null && applies(context.getQueryParams()) && context.isReadById();
    return withId ? error(CODE_WITH_RECORD_ID, MSG_WITH_RECORD_ID) : null;
  }

  private static NeoResponse error(String code, String key, Object... args) {
    return NeoErrorResponses.toResponse(400, code, NeoMessageText.text(key, args), List.of(key));
  }

  /**
   * A malformed attribute list parameter: a 400 {@code custom_fields_invalid_parameter} worded in the request language
   * and keyed by {@code key}, thrown so the list GET answers it as is.
   *
   * @param key  the message key ({@code neo_hints_*.properties})
   * @param args the placeholder values, in order
   * @return the refusal to throw
   */
  static NeoRefusalException invalid(String key, Object... args) {
    return new NeoRefusalException(error(CODE_INVALID_PARAMETER, key, args), key);
  }

  /**
   * Parses the attribute filter (the {@code attrFilters} JSON array, or the single-filter parameters) and the
   * attribute sort of a request.
   *
   * @param params      the request query parameters
   * @param definitions resolves a definition id to its checked definition; throws when it is not usable
   * @return the parsed request
   * @throws NeoRefusalException (400 {@value #CODE_INVALID_PARAMETER}) when a parameter is malformed or does not fit
   *     the definition's type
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
        throw invalid(MSG_SORT_DIRECTION, SORT_DIR);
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
      throw invalid(MSG_FILTERS_NOT_ARRAY, FILTERS);
    }
    if (array.length() > MAX_FILTERS) {
      throw invalid(MSG_TOO_MANY_FILTERS, FILTERS, MAX_FILTERS);
    }
    for (int index = 0; index < array.length(); index++) {
      Object item = array.opt(index);
      if (!(item instanceof JSONObject)) {
        throw invalid(MSG_FILTER_NOT_OBJECT, FILTERS);
      }
      parsedFilters.add(parseFilterObject((JSONObject) item, FILTERS + "[" + index + "]", definitions));
    }
  }

  /**
   * Parses one filter object: an {@code attrFilters} entry, or the value of an {@value #CRITERIA_FILTER} condition of
   * the list's {@code criteria} (ETP-6828).
   *
   * @param json        the filter object
   * @param label       how a refusal names it
   * @param definitions resolves a definition id to its checked definition; throws when it is not usable
   * @return the filter
   * @throws NeoRefusalException (400 {@value #CODE_INVALID_PARAMETER}) when it is malformed or does not fit the type
   */
  static Filter parseFilterObject(JSONObject json, String label, Function<String, Definition> definitions) {
    Definition definition = definitions.apply(
        checkedId(json.optString("definitionId", null), label + ".definitionId"));
    FilterOperands legacy = FilterOperands.read(json::has, key -> optional(json, key),
        OPERAND_MIN, OPERAND_MAX, OPERAND_PREFIX, OPERAND_EQUALS);
    if (!json.has(KEY_OPERATOR)) {
      return parseFilter(definition, legacy);
    }
    if (legacy.hasMin || legacy.hasMax || legacy.hasPrefix || legacy.hasEquals) {
      throw invalid(MSG_MIXED_FILTER_FORMS, label);
    }
    return parseOperatorFilter(definition, json);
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
      throw invalid(MSG_OPERATOR_NOT_FOR_TYPE, operator);
    }
    if (OP_IS_NULL.equals(operator) || OP_IS_NOT_NULL.equals(operator)) {
      return nullCheckFilter(definition, operator, json);
    }
    if (OP_BETWEEN.equals(operator)) {
      return betweenFilter(definition, json);
    }
    return valueFilter(definition, operator, json);
  }

  /** {@code isNull} / {@code isNotNull}: no value and no range. */
  private static Filter nullCheckFilter(Definition definition, String operator, JSONObject json) {
    if (json.has(KEY_VALUE) || hasRange(json)) {
      throw invalid(MSG_OPERATOR_TAKES_NO_VALUE, operator);
    }
    return new Filter(definition, operator, List.of());
  }

  /** {@code between}: {@code start} and {@code end}, and no value. */
  private static Filter betweenFilter(Definition definition, JSONObject json) {
    if (json.has(KEY_VALUE) || !json.has(KEY_START) || !json.has(KEY_END)) {
      throw invalid(MSG_BETWEEN_NEEDS_RANGE);
    }
    return new Filter(definition, OP_BETWEEN, betweenValues(definition, optional(json, KEY_START),
        optional(json, KEY_END)));
  }

  /** Any other operator: one value (or, on a list definition, an array of option keys), and no range. */
  private static Filter valueFilter(Definition definition, String operator, JSONObject json) {
    if (hasRange(json) || !json.has(KEY_VALUE)) {
      throw invalid(MSG_OPERATOR_NEEDS_VALUE, operator);
    }
    Object raw = json.opt(KEY_VALUE);
    if (raw instanceof JSONArray) {
      if (!definition.isEnumeration()) {
        throw invalid(MSG_VALUE_LIST_NOT_FOR_TYPE);
      }
      return new Filter(definition, operator, List.of(optionKeys((JSONArray) raw)));
    }
    String value = optional(json, KEY_VALUE);
    if (value == null || value.isBlank()) {
      throw invalid(MSG_EMPTY_OPERAND, KEY_VALUE);
    }
    return new Filter(definition, operator, List.of(typedScalar(definition, value, KEY_VALUE)));
  }

  private static boolean hasRange(JSONObject json) {
    return json.has(KEY_START) || json.has(KEY_END);
  }

  private static List<Object> betweenValues(Definition definition, String start, String end) {
    if (definition.isNumber()) {
      BigDecimal from = decimal(start, KEY_START);
      BigDecimal to = decimal(end, KEY_END);
      if (from.compareTo(to) > 0) {
        throw invalid(MSG_RANGE_REVERSED, KEY_START, KEY_END);
      }
      return List.of(from, to);
    }
    LocalDate from = date(start, KEY_START);
    LocalDate to = date(end, KEY_END);
    if (from.isAfter(to)) {
      throw invalid(MSG_RANGE_REVERSED, KEY_START, KEY_END);
    }
    return List.of(from, to);
  }

  /** The option keys of a list filter: 1 to {@value #MAX_LIST_VALUES} non-blank strings. */
  private static List<String> optionKeys(JSONArray array) {
    if (array.length() == 0 || array.length() > MAX_LIST_VALUES) {
      throw invalid(MSG_VALUE_LIST_SIZE, MAX_LIST_VALUES);
    }
    List<String> keys = new ArrayList<>();
    for (int i = 0; i < array.length(); i++) {
      Object item = array.opt(i);
      if (!(item instanceof String) || ((String) item).isBlank()) {
        throw invalid(MSG_VALUE_LIST_ENTRIES);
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

  /** Refuses an operand the definition's type does not support, and {@code equals} combined with another one. */
  private static void checkOperandsFitType(Definition definition, FilterOperands operands) {
    if (operands.hasPrefix && (definition.isNumber() || definition.isDate() || definition.isEnumeration())) {
      throw invalid(MSG_PREFIX_TEXT_ONLY);
    }
    if ((operands.hasMin || operands.hasMax) && !definition.isNumber() && !definition.isDate()) {
      throw invalid(MSG_RANGE_NUMBER_OR_DATE_ONLY);
    }
    if (operands.hasEquals && (operands.hasMin || operands.hasMax || operands.hasPrefix)) {
      throw invalid(MSG_EQUALS_COMBINED);
    }
  }

  /** Validates a sent {@code equals} as a number and refuses a lower bound above the upper one. */
  private static void checkNumberEqualsAndRange(FilterOperands operands, BigDecimal minNumber, BigDecimal maxNumber) {
    if (operands.hasEquals) {
      decimal(operands.equalsValue, OPERAND_EQUALS);
    }
    if (minNumber != null && maxNumber != null && minNumber.compareTo(maxNumber) > 0) {
      throw invalid(MSG_RANGE_REVERSED, OPERAND_MIN, OPERAND_MAX);
    }
  }

  /** Validates a sent {@code equals} as a date and refuses a lower bound after the upper one. */
  private static void checkDateEqualsAndRange(FilterOperands operands, LocalDate minDate, LocalDate maxDate) {
    if (operands.hasEquals) {
      date(operands.equalsValue, OPERAND_EQUALS);
    }
    if (minDate != null && maxDate != null && minDate.isAfter(maxDate)) {
      throw invalid(MSG_RANGE_REVERSED, OPERAND_MIN, OPERAND_MAX);
    }
  }

  /** Refuses a blank {@code prefix} or {@code equals}, and a filter that sends no operand at all. */
  private static void checkOperandsNotEmpty(FilterOperands operands) {
    if (operands.hasPrefix && (operands.prefixValue == null || operands.prefixValue.isBlank())) {
      throw invalid(MSG_EMPTY_OPERAND, OPERAND_PREFIX);
    }
    if (operands.hasEquals && (operands.equalsValue == null || operands.equalsValue.isBlank())) {
      throw invalid(MSG_EMPTY_OPERAND, OPERAND_EQUALS);
    }
    if (!operands.hasMin && !operands.hasMax && !operands.hasPrefix && !operands.hasEquals) {
      throw invalid(MSG_FILTER_WITHOUT_OPERAND);
    }
  }

  private static String checkedId(String id, String parameter) {
    if (id == null || !id.matches("[0-9A-Fa-f]{32}")) {
      throw invalid(MSG_INVALID_DEFINITION_ID, parameter);
    }
    return id;
  }

  private static BigDecimal decimal(String value, String parameter) {
    try { return new BigDecimal(value.trim()); }
    catch (NumberFormatException | NullPointerException e) {
      throw invalid(MSG_NOT_A_NUMBER, parameter);
    }
  }

  private static LocalDate date(String value, String parameter) {
    try { return LocalDate.parse(value); }
    catch (DateTimeParseException | NullPointerException e) {
      throw invalid(MSG_NOT_A_DATE, parameter);
    }
  }

  public List<Filter> getFilters() { return parsedFilters; }
  public Definition getSortDefinition() { return sortDefinition; }
  public boolean isDescending() { return descending; }
}
