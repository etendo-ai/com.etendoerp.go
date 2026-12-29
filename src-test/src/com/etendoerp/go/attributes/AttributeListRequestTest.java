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
 * All portions are Copyright (C) 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */

package com.etendoerp.go.attributes;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mockStatic;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.Temporal;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.ResourceBundle;

import org.codehaus.jettison.json.JSONObject;
import org.junit.Test;
import org.mockito.MockedStatic;

import com.etendoerp.go.schemaforge.NeoContext;
import com.etendoerp.go.schemaforge.NeoMessageText;
import com.etendoerp.go.schemaforge.NeoRefusalException;
import com.etendoerp.go.schemaforge.NeoResponse;

/**
 * Parsing and shape checks of the attribute part of a Product list request, and the HQL built from it (ETP-5977, H9;
 * the operator form of ETP-6591).
 * Pure: definitions come from a stub, nothing touches the database or the session.
 *
 * @covers com.etendoerp.go.attributes.AttributeListRequest
 * @covers com.etendoerp.go.attributes.AttributeListHql
 * @covers com.etendoerp.go.attributes.AttributeListQuery
 */
public class AttributeListRequestTest {

  private static final String NUM = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
  private static final String TXT = "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB";
  private static final String DAT = "DDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDD";
  private static final String LST = "EEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEE";

  private static AttributeListRequest.Definition stub(String id) {
    if (NUM.equals(id)) {
      return new AttributeListRequest.Definition(NUM, true);
    }
    if (TXT.equals(id)) {
      return new AttributeListRequest.Definition(TXT, false);
    }
    if (DAT.equals(id)) {
      return new AttributeListRequest.Definition(DAT, false, true, false);
    }
    if (LST.equals(id)) {
      return new AttributeListRequest.Definition(LST, false, false, true);
    }
    throw AttributeListRequest.invalid(AttributeListQuery.MSG_DEFINITION_NOT_USABLE);
  }

  private static Map<String, String> params(String... kv) {
    Map<String, String> m = new HashMap<>();
    for (int i = 0; i < kv.length; i += 2) {
      m.put(kv[i], kv[i + 1]);
    }
    return m;
  }

  private static AttributeListRequest parse(String... kv) {
    return AttributeListRequest.parse(params(kv), AttributeListRequestTest::stub);
  }

  /**
   * The parameters are refused with a 400 {@code custom_fields_invalid_parameter} keyed {@code expectedKey}, worded
   * through {@link NeoMessageText} (stubbed: {@code key|arg0|arg1...}) so it reaches the user translated.
   *
   * @return the refusal, for further checks
   */
  private static NeoRefusalException assertInvalid(String expectedKey, String... kv) {
    try (MockedStatic<NeoMessageText> messages = mockStatic(NeoMessageText.class,
        i -> "text".equals(i.getMethod().getName()) ? renderKey(i.getRawArguments()) : null)) {
      try {
        parse(kv);
      } catch (NeoRefusalException e) {
        assertEquals(e.getMessage(), expectedKey, e.getMessageKey());
        JSONObject error = e.getResponse().getBody().optJSONObject("error");
        assertEquals(400, e.getResponse().getHttpStatus());
        assertEquals(AttributeListRequest.CODE_INVALID_PARAMETER, error.optString("code"));
        assertEquals(expectedKey, error.optJSONArray("messageKeys").optString(0));
        return e;
      }
      fail("expected: " + expectedKey);
      return null;
    }
  }

  private static String renderKey(Object[] raw) {
    StringBuilder text = new StringBuilder(String.valueOf(raw[0]));
    Object[] args = raw.length > 1 && raw[1] instanceof Object[] ? (Object[]) raw[1] : new Object[0];
    for (Object arg : args) {
      text.append('|').append(arg);
    }
    return text.toString();
  }

  @Test
  public void aRequestWithoutAttributeParametersIsNotTouched() {
    assertFalse(AttributeListRequest.applies(null));
    assertFalse(AttributeListRequest.applies(params("_startRow", "0", "_sortBy", "name")));
    assertTrue(AttributeListRequest.applies(params("attrSortDef", NUM)));
    assertTrue(AttributeListRequest.applies(params("attrFilterDef", NUM)));
  }

  @Test
  public void aNumericRangeIsParsedToDecimals() {
    AttributeListRequest r = parse("attrFilterDef", NUM, "attrFilterMin", "100", "attrFilterMax", "110.5");
    assertEquals(1, r.getFilters().size());
    AttributeListRequest.Filter filter = r.getFilters().get(0);
    assertEquals(NUM, filter.getDefinition().getId());
    assertEquals("between", filter.getOperator());
    assertEquals(List.of(new BigDecimal("100"), new BigDecimal("110.5")), filter.getValues());
  }

  @Test
  public void sortDefaultsToAscendingAndAcceptsDesc() {
    assertFalse(parse("attrSortDef", NUM).isDescending());
    assertTrue(parse("attrSortDef", NUM, "attrSortDir", "DESC").isDescending());
  }

  @Test
  public void malformedAndUnknownDefinitionsAreRefused() {
    assertInvalid(AttributeListRequest.MSG_INVALID_DEFINITION_ID, "attrFilterDef", "' or 1=1 --", "attrFilterMin", "1");
    assertInvalid(AttributeListRequest.MSG_INVALID_DEFINITION_ID, "attrSortDef", "");
    assertInvalid(AttributeListQuery.MSG_DEFINITION_NOT_USABLE, "attrSortDef", "CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC");
  }

  @Test
  public void badValuesAreRefused() {
    assertInvalid(AttributeListRequest.MSG_NOT_A_NUMBER, "attrFilterDef", NUM, "attrFilterMin", "1;drop");
    assertInvalid(AttributeListRequest.MSG_NOT_A_NUMBER, "attrFilterDef", NUM, "attrFilterEq", "x");
    assertInvalid(AttributeListRequest.MSG_SORT_DIRECTION, "attrSortDef", NUM, "attrSortDir", "asc;drop");
  }

  @Test
  public void aFilterParameterOfTheWrongTypeIsRefused() {
    assertInvalid(AttributeListRequest.MSG_PREFIX_TEXT_ONLY, "attrFilterDef", NUM, "attrFilterPrefix", "x");
    assertInvalid(AttributeListRequest.MSG_RANGE_NUMBER_OR_DATE_ONLY, "attrFilterDef", TXT, "attrFilterMin", "1");
  }

  @Test
  public void aFilterDefinitionWithoutAConditionIsRefused() {
    assertInvalid(AttributeListRequest.MSG_FILTER_WITHOUT_OPERAND, "attrFilterDef", NUM);
  }

  @Test
  public void everyRequestValueIsABindParameterNotHql() {
    AttributeListRequest r = parse("attrFilterDef", TXT, "attrFilterPrefix", "x' or '1'='1", "attrSortDef", NUM,
        "attrSortDir", "desc");
    AttributeListHql hql = AttributeListHql.build(r, List.of("O"));
    assertFalse(hql.getPredicate(), hql.getPredicate().contains("x' or"));
    assertTrue(hql.getPredicate(), hql.getPredicate().contains("attrf0.textValue like :attrV0 escape '!'"));
    assertTrue(hql.getJoin(), hql.getJoin().contains("attrv.attributeDefinition.id = :attrSortDef"));
    assertEquals("attrv.numberValue desc nulls last", hql.getLeadingOrder());
    assertEquals("x' or '1'='1%", hql.getIdsBinds().get("attrV0"));
    assertEquals(NUM, hql.getIdsBinds().get("attrSortDef"));
  }

  @Test
  public void theCountBindsCarryTheFilterButNotTheSort() {
    AttributeListRequest r = parse("attrFilterDef", NUM, "attrFilterMin", "1", "attrSortDef", NUM);
    AttributeListHql hql = AttributeListHql.build(r, List.of("O"));
    assertTrue(hql.getPredicate(), hql.getPredicate().contains("attrf0.numberValue >= :attrV0"));
    assertFalse(hql.getCountBinds().containsKey("attrSortDef"));
    assertTrue(hql.getCountBinds().containsKey("attrV0"));
  }

  /** ETP-6835: the grid shows the option label, so that is what a list sorts by; the key when no option matches. */
  @Test
  public void aListSortOrdersByTheOptionLabelElseTheKeyWithNullsLast() {
    for (String direction : new String[] { "asc", "desc" }) {
      AttributeListHql hql = AttributeListHql.build(parse("attrSortDef", LST, "attrSortDir", direction), List.of("O"));
      assertEquals("coalesce(attro.name, attrv.textValue) " + direction + " nulls last", hql.getLeadingOrder());
      assertTrue(hql.getJoin(), hql.getJoin().contains(
          " left join ETGO_Attr_Def_Option attro with attro.attributeDefinition.id = :attrSortDef"
              + " and attro.value = attrv.textValue and attro.client.id = e.client.id"
              + " and attro.organization.id in (:attrOrgs) and attro.active = true"));
      assertNull(hql.getPredicate());
      assertTrue("the count has no join, so no binds", hql.getCountBinds().isEmpty());
    }
  }

  @Test
  public void textNumberAndDateSortsOrderByTheValueWithoutJoiningTheOption() {
    String[][] cases = { { TXT, "attrv.textValue" }, { NUM, "attrv.numberValue" }, { DAT, "attrv.dateValue" } };
    for (String[] c : cases) {
      AttributeListHql hql = AttributeListHql.build(parse("attrSortDef", c[0], "attrSortDir", "desc"), List.of("O"));
      assertEquals(c[1] + " desc nulls last", hql.getLeadingOrder());
      assertFalse(hql.getJoin(), hql.getJoin().contains("ETGO_Attr_Def_Option"));
    }
  }

  @Test
  public void aFilterOnASortedListFieldStillComparesTheKey() {
    AttributeListHql hql = AttributeListHql.build(
        parse("attrFilters", "[" + op(LST, "equals", ",\"value\":\"K\"") + "]", "attrSortDef", LST), List.of("O"));
    assertTrue(hql.getPredicate(), hql.getPredicate().endsWith(" and attrf0.textValue = :attrV0)"));
    assertFalse(hql.getPredicate(), hql.getPredicate().contains("ETGO_Attr_Def_Option"));
    assertEquals("K", hql.getCountBinds().get("attrV0"));
  }

  /**
   * The value column is a {@code java.util.Date}: a {@code LocalDate} bind failed with a ClassCastException (500).
   * Every date bound is the local midnight the writer stores, and equals/max cover the whole day.
   */
  @Test
  public void dateFiltersBindLocalMidnightsAndCoverTheWholeDay() {
    AttributeListHql eq = AttributeListHql.build(parse("attrFilterDef", DAT, "attrFilterEq", "2026-03-01"),
        List.of("O"));
    assertTrue(eq.getPredicate(), eq.getPredicate().contains("attrf0.dateValue >= :attrV0From")
        && eq.getPredicate().contains("attrf0.dateValue < :attrV0To"));
    assertEquals(midnight("2026-03-01"), eq.getIdsBinds().get("attrV0From"));
    assertEquals(midnight("2026-03-02"), eq.getIdsBinds().get("attrV0To"));

    AttributeListHql range = AttributeListHql.build(
        parse("attrFilterDef", DAT, "attrFilterMin", "2026-01-01", "attrFilterMax", "2026-01-31"), List.of("O"));
    assertEquals(midnight("2026-01-01"), range.getIdsBinds().get("attrV0From"));
    assertEquals(midnight("2026-02-01"), range.getIdsBinds().get("attrV0To"));
    for (Object bind : range.getCountBinds().values()) {
      assertFalse(String.valueOf(bind), bind instanceof Temporal);
    }
  }

  private static Date midnight(String day) {
    return Date.from(LocalDate.parse(day).atStartOfDay(ZoneId.systemDefault())
        .toInstant());
  }

  @Test
  public void likeWildcardsInAPrefixAreEscaped() {
    assertEquals("a!%b!_c!!", AttributeListHql.escapeLike("a%b_c!"));
  }

  // ---- refusal of inconsistent list parameters ----

  private static String refusalCode(String... kv) throws Exception {
    NeoResponse response = AttributeListRequest.refusal(params(kv));
    return response == null ? null : response.getBody().getJSONObject("error").getString("code");
  }

  @Test
  public void everyOrphanParameterIsRefused() throws Exception {
    try (MockedStatic<NeoMessageText> messages = mockStatic(NeoMessageText.class)) {
      messages.when(() -> NeoMessageText.text(any(String.class))).thenAnswer(i -> i.getArgument(0));
      for (String[] kv : new String[][] { { "attrSortDir", "desc" }, { "attrFilterEq", "x" },
          { "attrFilterMin", "1" }, { "attrFilterMax", "1" }, { "attrFilterPrefix", "x" },
          { "attrFilters", "[]", "attrFilterDef", NUM }, { "attrFilters", "[]", "attrFilterMin", "1" } }) {
        assertEquals(String.join(",", kv), "custom_fields_orphan_parameter", refusalCode(kv));
      }
    }
  }

  @Test
  public void aWellFormedRequestIsNotRefused() throws Exception {
    try (MockedStatic<NeoMessageText> messages = mockStatic(NeoMessageText.class)) {
      messages.when(() -> NeoMessageText.text(any(String.class))).thenAnswer(i -> i.getArgument(0));

      assertNull(AttributeListRequest.refusal(null));
      assertNull(AttributeListRequest.refusal(params()));
      assertNull(refusalCode("attrSortDef", NUM, "attrSortDir", "desc"));
      assertNull(refusalCode("attrFilterDef", NUM, "attrFilterMin", "1"));
      assertNull(refusalCode("attrFilters", "[]"));
    }
  }

  @Test
  public void listCriteriaCombinedWithAnAttributeFilterOrSortIsNotRefused() throws Exception {
    try (MockedStatic<NeoMessageText> messages = mockStatic(NeoMessageText.class)) {
      messages.when(() -> NeoMessageText.text(any(String.class))).thenAnswer(i -> i.getArgument(0));
      for (String list : new String[] { "criteria", "_sortBy" }) {
        for (String[] attr : new String[][] { { "attrFilters", "[]" }, { "attrFilterDef", NUM, "attrFilterMin", "1" },
            { "attrSortDef", NUM } }) {
          String[] kv = new String[attr.length + 2];
          System.arraycopy(attr, 0, kv, 0, attr.length);
          kv[attr.length] = list;
          kv[attr.length + 1] = "x";
          assertNull(list + " + " + attr[0], refusalCode(kv));
        }
      }
    }
  }

  @Test
  public void aSummaryFetchWithAttributeParametersIsNoLongerRefused() throws Exception {
    try (MockedStatic<NeoMessageText> messages = mockStatic(NeoMessageText.class)) {
      messages.when(() -> NeoMessageText.text(any(String.class))).thenAnswer(i -> i.getArgument(0));

      // ETP-6833: the summary applies the attribute filter (NeoListAggregateQuery#summaryResponse), so it is served.
      assertNull(refusalCode("_summary", "{\"grandTotalAmount\":\"sum\"}", "attrFilters", "[]"));
      assertNull(refusalCode("_summary", "x", "attrFilterDef", NUM, "attrFilterMin", "1"));
      assertNull(refusalCode("_summary", "x", "attrSortDef", NUM));
    }
  }

  @Test
  public void aDistinctFetchWithAttributeParametersIsNoLongerRefused() throws Exception {
    try (MockedStatic<NeoMessageText> messages = mockStatic(NeoMessageText.class)) {
      messages.when(() -> NeoMessageText.text(any(String.class))).thenAnswer(i -> i.getArgument(0));

      assertNull(refusalCode("_distinct", "name", "attrFilters", "[]"));
      assertNull(refusalCode("_distinct", "name", "attrFilterDef", NUM, "attrFilterMin", "1"));
      assertNull(refusalCode("_distinct", "name", "attrSortDef", NUM));
    }
  }

  @Test
  public void theGridPayloadWithListCriteriaPasses() throws Exception {
    try (MockedStatic<NeoMessageText> messages = mockStatic(NeoMessageText.class)) {
      messages.when(() -> NeoMessageText.text(any(String.class))).thenAnswer(i -> i.getArgument(0));

      assertNull(refusalCode("attrGrid", "true", "criteria", "x", "_sortBy", "name"));
    }
  }

  // ---- operator form (ETP-6591): HQL and binds per operator ----

  private static AttributeListRequest filters(String json) {
    return parse("attrFilters", json);
  }

  private static String op(String definition, String operator, String operands) {
    return "{\"definitionId\":\"" + definition + "\",\"operator\":\"" + operator + "\"" + operands + "}";
  }

  private static AttributeListHql hqlOf(String... filterObjects) {
    return AttributeListHql.build(filters("[" + String.join(",", filterObjects) + "]"), List.of("O"));
  }

  private static NeoRefusalException assertInvalidFilters(String expected, String json) {
    return assertInvalid(expected, "attrFilters", json);
  }

  @Test
  public void iContainsAndIStartsWithEscapeLikeWildcardsAndCompareUpperCased() {
    AttributeListHql contains = hqlOf(op(TXT, "iContains", ",\"value\":\"a%b_c!\""));
    assertTrue(contains.getPredicate(),
        contains.getPredicate().contains("upper(attrf0.textValue) like upper(:attrV0) escape '!'"));
    assertEquals("%a!%b!_c!!%", contains.getIdsBinds().get("attrV0"));

    AttributeListHql startsWith = hqlOf(op(TXT, "iStartsWith", ",\"value\":\"a_\""));
    assertTrue(startsWith.getPredicate(),
        startsWith.getPredicate().contains("upper(attrf0.textValue) like upper(:attrV0) escape '!'"));
    assertEquals("a!_%", startsWith.getIdsBinds().get("attrV0"));

    AttributeListHql equalsIgnoringCase = hqlOf(op(TXT, "iEquals", ",\"value\":\"Red\""));
    assertTrue(equalsIgnoringCase.getPredicate(),
        equalsIgnoringCase.getPredicate().contains("upper(attrf0.textValue) = upper(:attrV0)"));
    assertEquals("Red", equalsIgnoringCase.getIdsBinds().get("attrV0"));
  }

  /** A negation is applied inside the exists: a record with no value row is dropped, as core drops a null column. */
  @Test
  public void negationsAreAppliedInsideTheExists() {
    String[][] cases = {
        { op(TXT, "iNotContains", ",\"value\":\"x\""), "not (upper(attrf0.textValue) like upper(:attrV0) escape '!')" },
        { op(TXT, "iNotEqual", ",\"value\":\"x\""), "upper(attrf0.textValue) <> upper(:attrV0)" },
        { op(NUM, "notEqual", ",\"value\":5"), "attrf0.numberValue <> :attrV0" },
        { op(LST, "notEqual", ",\"value\":\"K\""), "attrf0.textValue <> :attrV0" } };
    for (String[] c : cases) {
      String predicate = hqlOf(c[0]).getPredicate();
      assertTrue(predicate, predicate.startsWith("exists (select 1 from ETGO_Attr_Record_Value attrf0 where "));
      assertTrue(predicate, predicate.endsWith(" and " + c[1] + ")"));
      assertFalse(predicate, predicate.contains("not exists"));
    }
    assertEquals("%x%", hqlOf(cases[0][0]).getIdsBinds().get("attrV0"));
    assertEquals(new BigDecimal("5"), hqlOf(cases[2][0]).getIdsBinds().get("attrV0"));
  }

  @Test
  public void aListOfOptionKeysBindsACollectionInAnInOrNotIn() {
    AttributeListHql in = hqlOf(op(LST, "equals", ",\"value\":[\"A\",\"B\"]"));
    assertTrue(in.getPredicate(), in.getPredicate().contains("attrf0.textValue in (:attrV0)"));
    assertEquals(List.of("A", "B"), in.getIdsBinds().get("attrV0"));
    assertTrue(in.getIdsBinds().get("attrV0") instanceof java.util.Collection);

    AttributeListHql notIn = hqlOf(op(LST, "notEqual", ",\"value\":[\"A\"]"));
    assertTrue(notIn.getPredicate(), notIn.getPredicate().contains("attrf0.textValue not in (:attrV0)"));
    assertFalse(notIn.getPredicate(), notIn.getPredicate().contains("not exists"));
    assertEquals(List.of("A"), notIn.getIdsBinds().get("attrV0"));

    AttributeListHql single = hqlOf(op(LST, "equals", ",\"value\":\"A\""));
    assertTrue(single.getPredicate(), single.getPredicate().contains("attrf0.textValue = :attrV0"));
  }

  @Test
  public void dateOperatorsCompareAtDayBoundsHalfOpenOnTheNextDay() {
    AttributeListHql equals = hqlOf(op(DAT, "equals", ",\"value\":\"2026-03-01\""));
    assertEquals(midnight("2026-03-01"), equals.getIdsBinds().get("attrV0From"));
    assertEquals(midnight("2026-03-02"), equals.getIdsBinds().get("attrV0To"));

    AttributeListHql before = hqlOf(op(DAT, "lessThan", ",\"value\":\"2026-03-01\""));
    assertTrue(before.getPredicate(), before.getPredicate().endsWith(" and attrf0.dateValue < :attrV0To)"));
    assertFalse(before.getIdsBinds().containsKey("attrV0From"));
    assertEquals("strictly before the day", midnight("2026-03-01"), before.getIdsBinds().get("attrV0To"));

    AttributeListHql after = hqlOf(op(DAT, "greaterThan", ",\"value\":\"2026-03-01\""));
    assertTrue(after.getPredicate(), after.getPredicate().endsWith(" and attrf0.dateValue >= :attrV0From)"));
    assertFalse(after.getIdsBinds().containsKey("attrV0To"));
    assertEquals("strictly after the day", midnight("2026-03-02"), after.getIdsBinds().get("attrV0From"));

    AttributeListHql between = hqlOf(op(DAT, "between", ",\"start\":\"2026-01-01\",\"end\":\"2026-01-31\""));
    assertEquals(midnight("2026-01-01"), between.getIdsBinds().get("attrV0From"));
    assertEquals(midnight("2026-02-01"), between.getIdsBinds().get("attrV0To"));
  }

  /** ETP-6584: the public API's gte / lte on a date are the whole calendar day, inclusive. */
  @Test
  public void dateGreaterOrEqualAndLessOrEqualIncludeTheWholeDay() {
    AttributeListHql from = hqlOf(op(DAT, "greaterOrEqual", ",\"value\":\"2026-03-01\""));
    assertTrue(from.getPredicate(), from.getPredicate().endsWith(" and attrf0.dateValue >= :attrV0From)"));
    assertEquals("from the start of the day", midnight("2026-03-01"), from.getIdsBinds().get("attrV0From"));
    assertFalse(from.getIdsBinds().containsKey("attrV0To"));

    AttributeListHql until = hqlOf(op(DAT, "lessOrEqual", ",\"value\":\"2026-03-01\""));
    assertTrue(until.getPredicate(), until.getPredicate().endsWith(" and attrf0.dateValue < :attrV0To)"));
    assertEquals("up to the end of the day", midnight("2026-03-02"), until.getIdsBinds().get("attrV0To"));
    assertFalse(until.getIdsBinds().containsKey("attrV0From"));
  }

  @Test
  public void aNumberBetweenIsInclusiveOnBothEnds() {
    AttributeListHql between = hqlOf(op(NUM, "between", ",\"start\":\"1.5\",\"end\":3"));
    assertTrue(between.getPredicate(),
        between.getPredicate().contains("attrf0.numberValue >= :attrV0 and attrf0.numberValue <= :attrV0End"));
    assertEquals(new BigDecimal("1.5"), between.getIdsBinds().get("attrV0"));
    assertEquals(new BigDecimal("3"), between.getIdsBinds().get("attrV0End"));
  }

  @Test
  public void everyNumberComparisonUsesItsOperator() {
    String[][] cases = { { "equals", "= :attrV0" }, { "greaterThan", "> :attrV0" }, { "greaterOrEqual", ">= :attrV0" },
        { "lessThan", "< :attrV0" }, { "lessOrEqual", "<= :attrV0" } };
    for (String[] c : cases) {
      String predicate = hqlOf(op(NUM, c[0], ",\"value\":7")).getPredicate();
      assertTrue(c[0] + ": " + predicate, predicate.endsWith(" and attrf0.numberValue " + c[1] + ")"));
    }
  }

  @Test
  public void isNullIsANotExistsAndIsNotNullAnExistsOverActiveRows() {
    AttributeListHql isNull = hqlOf(op(NUM, "isNull", ""));
    assertTrue(isNull.getPredicate(), isNull.getPredicate().startsWith("not exists (select 1 from "));
    assertTrue(isNull.getPredicate(), isNull.getPredicate().contains("attrf0.active = true"));
    assertFalse(isNull.getIdsBinds().containsKey("attrV0"));
    assertEquals(NUM, isNull.getIdsBinds().get("attrDef0"));

    AttributeListHql isNotNull = hqlOf(op(TXT, "isNotNull", ""));
    assertTrue(isNotNull.getPredicate(), isNotNull.getPredicate().startsWith("exists (select 1 from "));
    assertTrue(isNotNull.getPredicate(), isNotNull.getPredicate().contains("attrf0.active = true"));
    assertTrue(isNotNull.getPredicate(), isNotNull.getPredicate().endsWith(":attrDef0)"));
  }

  @Test
  public void theReadableOrgsAreBoundOnlyWithAFilterOrASort() {
    AttributeListHql none = AttributeListHql.build(filters("[]"), List.of("O"));
    assertNull(none.getPredicate());
    assertNull(none.getJoin());
    assertNull(none.getLeadingOrder());
    assertTrue(none.getIdsBinds().isEmpty());
    assertTrue(none.getCountBinds().isEmpty());

    AttributeListHql filterOnly = hqlOf(op(NUM, "isNotNull", ""));
    assertEquals(List.of("O"), filterOnly.getIdsBinds().get("attrOrgs"));
    assertEquals(List.of("O"), filterOnly.getCountBinds().get("attrOrgs"));

    AttributeListHql sortOnly = AttributeListHql.build(parse("attrSortDef", DAT), List.of("O"));
    assertEquals(List.of("O"), sortOnly.getIdsBinds().get("attrOrgs"));
    assertTrue("the count has no join, so no orgs", sortOnly.getCountBinds().isEmpty());
    assertEquals("attrv.dateValue asc nulls last", sortOnly.getLeadingOrder());
  }

  /** Core binds alias_N and OBQuery binds _dal_*: an attribute bind with either name would overwrite a core value. */
  @Test
  public void bindNamesNeverCollideWithCoreOrObQueryParameters() {
    AttributeListRequest request = AttributeListRequest.parse(params("attrFilters", "["
        + op(TXT, "iContains", ",\"value\":\"a\"") + "," + op(NUM, "between", ",\"start\":1,\"end\":2") + ","
        + op(DAT, "between", ",\"start\":\"2026-01-01\",\"end\":\"2026-01-02\"") + ","
        + op(LST, "equals", ",\"value\":[\"K\"]") + "," + op(NUM, "isNull", "") + "]", "attrSortDef", LST),
        AttributeListRequestTest::stub);
    AttributeListHql hql = AttributeListHql.build(request, List.of("O"));

    assertTrue(hql.getPredicate(), hql.getPredicate().contains("attrf4"));
    assertTrue("a list sort joins the option", hql.getJoin().contains("ETGO_Attr_Def_Option"));
    for (String name : hql.getIdsBinds().keySet()) {
      assertTrue(name, name.startsWith("attr"));
      assertFalse(name, name.startsWith("alias_") || name.contains("_dal_"));
    }
    String all = hql.getPredicate() + " " + hql.getJoin() + " " + hql.getLeadingOrder();
    java.util.regex.Matcher binds = java.util.regex.Pattern.compile(":(\\w+)").matcher(all);
    while (binds.find()) {
      assertTrue("every bind of the fragments is supplied: " + binds.group(1),
          hql.getIdsBinds().containsKey(binds.group(1)));
    }
  }

  // ---- operator form: refusals ----

  @Test
  public void anOperatorThatDoesNotApplyToTheTypeIsRefused() {
    assertInvalidFilters(AttributeListRequest.MSG_OPERATOR_NOT_FOR_TYPE, "[" + op(TXT, "greaterThan", ",\"value\":\"1\"") + "]");
    assertInvalidFilters(AttributeListRequest.MSG_OPERATOR_NOT_FOR_TYPE, "[" + op(NUM, "iContains", ",\"value\":\"1\"") + "]");
    assertInvalidFilters(AttributeListRequest.MSG_OPERATOR_NOT_FOR_TYPE, "[" + op(DAT, "notEqual", ",\"value\":\"2026-01-01\"")
        + "]");
    assertInvalidFilters(AttributeListRequest.MSG_OPERATOR_NOT_FOR_TYPE, "[" + op(LST, "iContains", ",\"value\":\"K\"") + "]");
    assertInvalidFilters(AttributeListRequest.MSG_OPERATOR_NOT_FOR_TYPE, "[" + op(TXT, "startsWith", ",\"value\":\"K\"") + "]");
    assertInvalidFilters(AttributeListRequest.MSG_OPERATOR_NOT_FOR_TYPE,
        "[{\"definitionId\":\"" + TXT + "\",\"operator\":null,\"value\":\"x\"}]");
  }

  @Test
  public void theOperatorFormMixedWithTheLegacyFormIsRefused() {
    for (String legacy : new String[] { "\"min\":1", "\"max\":1", "\"prefix\":\"a\"", "\"equals\":1" }) {
      assertInvalidFilters(AttributeListRequest.MSG_MIXED_FILTER_FORMS, "[" + op(NUM, "equals", ",\"value\":1," + legacy) + "]");
    }
  }

  @Test
  public void aBetweenNeedsStartAndEndAndNoValue() {
    assertInvalidFilters(AttributeListRequest.MSG_BETWEEN_NEEDS_RANGE, "[" + op(NUM, "between", ",\"start\":1") + "]");
    assertInvalidFilters(AttributeListRequest.MSG_BETWEEN_NEEDS_RANGE, "[" + op(NUM, "between", ",\"end\":1") + "]");
    assertInvalidFilters(AttributeListRequest.MSG_BETWEEN_NEEDS_RANGE,
        "[" + op(NUM, "between", ",\"start\":1,\"end\":2,\"value\":1") + "]");
    assertInvalidFilters(AttributeListRequest.MSG_RANGE_REVERSED, "[" + op(NUM, "between", ",\"start\":3,\"end\":2")
        + "]");
    assertInvalidFilters(AttributeListRequest.MSG_RANGE_REVERSED,
        "[" + op(DAT, "between", ",\"start\":\"2026-02-01\",\"end\":\"2026-01-31\"") + "]");
    assertInvalidFilters(AttributeListRequest.MSG_NOT_A_NUMBER, "[" + op(NUM, "between", ",\"start\":\"x\",\"end\":2") + "]");
  }

  @Test
  public void aSingleValueOperatorNeedsAValueAndNoRange() {
    assertInvalidFilters(AttributeListRequest.MSG_OPERATOR_NEEDS_VALUE, "[" + op(NUM, "equals", "") + "]");
    assertInvalidFilters(AttributeListRequest.MSG_OPERATOR_NEEDS_VALUE, "[" + op(NUM, "equals", ",\"value\":1,\"start\":1") + "]");
    assertInvalidFilters(AttributeListRequest.MSG_EMPTY_OPERAND, "[" + op(TXT, "iContains", ",\"value\":\"  \"") + "]");
    assertInvalidFilters(AttributeListRequest.MSG_EMPTY_OPERAND, "[" + op(TXT, "iContains", ",\"value\":null") + "]");
    assertInvalidFilters(AttributeListRequest.MSG_NOT_A_DATE, "[" + op(DAT, "equals", ",\"value\":\"01/03/2026\"") + "]");
  }

  @Test
  public void aNullCheckTakesNoValue() {
    assertInvalidFilters(AttributeListRequest.MSG_OPERATOR_TAKES_NO_VALUE, "[" + op(NUM, "isNull", ",\"value\":1") + "]");
    assertInvalidFilters(AttributeListRequest.MSG_OPERATOR_TAKES_NO_VALUE, "[" + op(TXT, "isNotNull", ",\"start\":\"a\"") + "]");
  }

  @Test
  public void aListOfValuesIsRefusedUnlessItHoldsOneToAHundredNonBlankStringsOfAListDefinition() {
    assertInvalidFilters(AttributeListRequest.MSG_VALUE_LIST_NOT_FOR_TYPE, "[" + op(TXT, "iEquals", ",\"value\":[\"a\"]") + "]");
    assertInvalidFilters(AttributeListRequest.MSG_VALUE_LIST_NOT_FOR_TYPE, "[" + op(NUM, "equals", ",\"value\":[1]") + "]");
    assertInvalidFilters(AttributeListRequest.MSG_VALUE_LIST_SIZE, "[" + op(LST, "equals", ",\"value\":[]") + "]");
    StringBuilder many = new StringBuilder();
    for (int i = 0; i <= 100; i++) {
      many.append(i == 0 ? "" : ",").append("\"K").append(i).append('"');
    }
    assertInvalidFilters(AttributeListRequest.MSG_VALUE_LIST_SIZE, "[" + op(LST, "equals", ",\"value\":[" + many + "]") + "]");
    assertInvalidFilters(AttributeListRequest.MSG_VALUE_LIST_ENTRIES, "[" + op(LST, "equals", ",\"value\":[\"A\",1]") + "]");
    assertInvalidFilters(AttributeListRequest.MSG_VALUE_LIST_ENTRIES, "[" + op(LST, "equals", ",\"value\":[\"A\",\" \"]") + "]");

    String hundred = many.substring(0, many.lastIndexOf(","));
    assertEquals(100, ((List<?>) filters("[" + op(LST, "equals", ",\"value\":[" + hundred + "]") + "]")
        .getFilters().get(0).getValues().get(0)).size());
  }

  @Test
  public void theLegacyFormMapsToTheOperatorItMeans() {
    String[][] cases = {
        { "{\"definitionId\":\"" + TXT + "\",\"prefix\":\"ab\"}", "startsWith", "ab" },
        { "{\"definitionId\":\"" + TXT + "\",\"equals\":\"ab\"}", "equals", "ab" },
        { "{\"definitionId\":\"" + NUM + "\",\"min\":2}", "greaterOrEqual", "2" },
        { "{\"definitionId\":\"" + NUM + "\",\"max\":2}", "lessOrEqual", "2" },
        { "{\"definitionId\":\"" + NUM + "\",\"equals\":2}", "equals", "2" },
        { "{\"definitionId\":\"" + DAT + "\",\"equals\":\"2026-03-01\"}", "equals", "2026-03-01" },
        { "{\"definitionId\":\"" + DAT + "\",\"min\":\"2026-03-01\"}", "greaterOrEqual", "2026-03-01" } };
    for (String[] c : cases) {
      AttributeListRequest.Filter filter = filters("[" + c[0] + "]").getFilters().get(0);
      assertEquals(c[0], c[1], filter.getOperator());
      assertEquals(c[0], c[2], String.valueOf(filter.getValues().get(0)));
    }
    // The legacy text prefix stays case-sensitive: no upper().
    String prefix = hqlOf("{\"definitionId\":\"" + TXT + "\",\"prefix\":\"ab\"}").getPredicate();
    assertTrue(prefix, prefix.contains("attrf0.textValue like :attrV0 escape '!'"));
    assertFalse(prefix, prefix.contains("upper("));
  }

  // ---- ETP-6591 live QA (BUG-3/BUG-5): keyed, translatable refusals ----

  private static NeoContext readContext(String recordId, String... kv) {
    return NeoContext.builder().httpMethod("GET").recordId(recordId).queryParams(params(kv)).build();
  }

  @Test
  public void attributeFiltersOrSortOnAReadByIdAreRefusedWithAKey() {
    try (MockedStatic<NeoMessageText> messages = mockStatic(NeoMessageText.class)) {
      messages.when(() -> NeoMessageText.text(any(String.class))).thenAnswer(i -> i.getArgument(0));
      NeoContext[] refused = {
          readContext(NUM, "attrFilters", "[]"),
          readContext(NUM, "attrSortDef", NUM),
          readContext(null, "id", NUM, "attrFilterDef", NUM, "attrFilterMin", "1"),
      };
      for (NeoContext context : refused) {
        NeoResponse response = AttributeListRequest.refusalWithRecordId(context);
        assertEquals(400, response.getHttpStatus());
        JSONObject error = response.getBody().optJSONObject("error");
        assertEquals(AttributeListRequest.CODE_WITH_RECORD_ID, error.optString("code"));
        assertEquals(AttributeListRequest.MSG_WITH_RECORD_ID, error.optJSONArray("messageKeys").optString(0));
      }
    }
  }

  @Test
  public void aListOrAReadByIdWithoutAttributeFiltersIsNotRefused() {
    assertNull(AttributeListRequest.refusalWithRecordId(null));
    assertNull(AttributeListRequest.refusalWithRecordId(readContext(null, "attrFilters", "[]")));
    assertNull(AttributeListRequest.refusalWithRecordId(readContext(NUM, "attrGrid", "true")));
    assertNull(AttributeListRequest.refusalWithRecordId(readContext(NUM)));
  }

  @Test
  public void aRefusalCarriesTheParameterItNames() {
    NeoRefusalException e = assertInvalidFilters(AttributeListRequest.MSG_NOT_A_NUMBER,
        "[" + op(NUM, "between", ",\"start\":\"x\",\"end\":2") + "]");
    assertEquals(AttributeListRequest.MSG_NOT_A_NUMBER + "|start", e.getMessage());
  }

  /** Every refusal key of the attribute list parameters is worded in both catalogs, so no language falls back. */
  @Test
  public void everyRefusalKeyIsInTheEnglishAndSpanishCatalogs() throws Exception {
    List<String> keys = new ArrayList<>();
    for (Class<?> type : new Class<?>[] { AttributeListRequest.class, AttributeListQuery.class }) {
      for (Field field : type.getDeclaredFields()) {
        if (field.getName().startsWith("MSG_") && Modifier.isStatic(field.getModifiers())) {
          field.setAccessible(true);
          keys.add((String) field.get(null));
        }
      }
    }
    assertTrue(keys.toString(), keys.size() >= 25);
    for (String language : new String[] { "en", "es" }) {
      ResourceBundle bundle = ResourceBundle.getBundle(
          "com.etendoerp.go.schemaforge.messages.neo_hints", new Locale(language),
          ResourceBundle.Control.getNoFallbackControl(ResourceBundle.Control.FORMAT_DEFAULT));
      for (String key : keys) {
        assertTrue(language + " lacks " + key, bundle.containsKey(key));
      }
    }
  }

  // ---- ETP-6828: a condition inside criteria ----

  @Test
  public void aCriteriaMemberNamedAttrFilterMakesTheRequestAnAttributeRequest() {
    String leaf = "{\"operator\":\"or\",\"criteria\":[{\"attrFilter\":{}}]}";

    assertTrue(AttributeListRequest.applies(params("criteria", leaf)));
    assertTrue(AttributeListRequest.applies(params("criteria", "[{\"attrFilter\" : {}}]")));
  }

  @Test
  public void aCriteriaValueThatMerelyNamesAttrFilterDoesNot() throws Exception {
    String value = new JSONObject().put("fieldName", "name").put("operator", "equals")
        .put("value", "\"attrFilter\": attrFilter").toString();

    assertFalse(AttributeListRequest.applies(params("criteria", value)));
    assertFalse(AttributeListRequest.applies(params("criteria", "{\"fieldName\":\"attrFilter\"}")));
  }

  @Test
  public void theKeyIsDetectedHoweverItIsSpelledAndWhereverAClauseCarriesIt() {
    for (String criteria : new String[] { "{\"attr\\u0046ilter\":{}}", "{attrFilter:{}}", "{'attrFilter':{}}",
        "{\"fieldName\":\"name\",\"value\":\"a\",\"criteria\":[{\"attrFilter\":{}}]}",
        "{\"attrFilter\":\"not an object\",\"operator\":\"or\"}" }) {
      assertTrue(criteria, AttributeListRequest.applies(params("criteria", criteria)));
    }
  }

  @Test
  public void theKeyAsAValueOrOutsideAClauseIsNotACondition() {
    for (String criteria : new String[] { "{\"fieldName\":\"name\",\"operator\":\"equals\",\"value\":\"attrFilter\"}",
        "{\"fieldName\":\"name\",\"value\":{\"attrFilter\":{}}}", "not json attrFilter", "" }) {
      assertFalse(criteria, AttributeListRequest.applies(params("criteria", criteria)));
    }
  }
}
