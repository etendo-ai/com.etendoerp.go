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

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.Temporal;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.Test;
import org.mockito.MockedStatic;

import com.etendoerp.go.schemaforge.NeoMessageText;
import com.etendoerp.go.schemaforge.NeoResponse;

/**
 * Parsing and shape checks of the attribute part of a Product list request, and the HQL built from it (ETP-5977, H9).
 * Pure: definitions come from a stub, nothing touches the database or the session.
 *
 * @covers com.etendoerp.go.attributes.AttributeListRequest
 * @covers com.etendoerp.go.attributes.AttributeListHql
 */
public class AttributeListRequestTest {

  private static final String NUM = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
  private static final String TXT = "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB";
  private static final String DAT = "DDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDD";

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
    throw new IllegalArgumentException("unknown definition");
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

  private static void assertInvalid(String expected, String... kv) {
    try {
      parse(kv);
      fail("expected: " + expected);
    } catch (IllegalArgumentException e) {
      assertTrue(e.getMessage(), e.getMessage().contains(expected));
    }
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
    assertEquals(new BigDecimal("100"), filter.getMinNumber());
    assertEquals(new BigDecimal("110.5"), filter.getMaxNumber());
    assertNull(filter.getPrefix());
  }

  @Test
  public void sortDefaultsToAscendingAndAcceptsDesc() {
    assertFalse(parse("attrSortDef", NUM).isDescending());
    assertTrue(parse("attrSortDef", NUM, "attrSortDir", "DESC").isDescending());
  }

  @Test
  public void malformedAndUnknownDefinitionsAreRefused() {
    assertInvalid("not a valid attribute definition id", "attrFilterDef", "' or 1=1 --", "attrFilterMin", "1");
    assertInvalid("not a valid attribute definition id", "attrSortDef", "");
    assertInvalid("unknown definition", "attrSortDef", "CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC");
  }

  @Test
  public void badValuesAreRefused() {
    assertInvalid("is not a number", "attrFilterDef", NUM, "attrFilterMin", "1;drop");
    assertInvalid("is not a number", "attrFilterDef", NUM, "attrFilterEq", "x");
    assertInvalid("must be asc or desc", "attrSortDef", NUM, "attrSortDir", "asc;drop");
  }

  @Test
  public void aFilterParameterOfTheWrongTypeIsRefused() {
    assertInvalid("text attributes only", "attrFilterDef", NUM, "attrFilterPrefix", "x");
    assertInvalid("numeric or date attributes only", "attrFilterDef", TXT, "attrFilterMin", "1");
  }

  @Test
  public void aFilterDefinitionWithoutAConditionIsRefused() {
    assertInvalid("needs min, max, prefix or equals", "attrFilterDef", NUM);
  }

  @Test
  public void everyRequestValueIsABindParameterNotHql() {
    AttributeListRequest r = parse("attrFilterDef", TXT, "attrFilterPrefix", "x' or '1'='1", "attrSortDef", NUM,
        "attrSortDir", "desc");
    AttributeListHql hql = AttributeListHql.build(r, "Product", "e.x = 1", List.of("C"), List.of("O"));
    assertFalse(hql.getIdsHql(), hql.getIdsHql().contains("x' or"));
    assertTrue(hql.getIdsHql(), hql.getIdsHql().contains("f0.textValue like :fprefix0 escape '!'"));
    assertTrue(hql.getIdsHql(), hql.getIdsHql().contains("v.attributeDefinition.id = :sortDef"));
    assertTrue(hql.getIdsHql(), hql.getIdsHql().endsWith("order by v.numberValue desc nulls last, e.id"));
    assertEquals("x' or '1'='1%", hql.getIdsBinds().get("fprefix0"));
    assertEquals(NUM, hql.getIdsBinds().get("sortDef"));
  }

  @Test
  public void theCountQueryHasTheFilterButNeitherJoinNorOrder() {
    AttributeListRequest r = parse("attrFilterDef", NUM, "attrFilterMin", "1", "attrSortDef", NUM);
    AttributeListHql hql = AttributeListHql.build(r, "BusinessPartner", null, List.of("C"), List.of("O"));
    assertTrue(hql.getCountHql(), hql.getCountHql().startsWith("select count(e.id) from BusinessPartner e where "));
    assertTrue(hql.getCountHql(), hql.getCountHql().contains("f0.numberValue >= :fmin0"));
    assertFalse(hql.getCountHql(), hql.getCountHql().contains("left join"));
    assertFalse(hql.getCountHql(), hql.getCountHql().contains("order by"));
    assertFalse(hql.getCountBinds().containsKey("sortDef"));
    assertTrue(hql.getCountHql(), hql.getCountHql().contains("from BusinessPartner e"));
  }

  @Test
  public void sessionTenantFiltersAndTheReadPredicateAreAlwaysApplied() {
    AttributeListHql hql = AttributeListHql.build(parse("attrSortDef", NUM), "BusinessPartner", "e.y = 2", List.of("C"),
        List.of("O"));
    assertTrue(hql.getIdsHql(), hql.getIdsHql().contains("e.client.id in (:clients) and e.organization.id in (:orgs)"));
    assertTrue(hql.getIdsHql(), hql.getIdsHql().contains("(e.y = 2)"));
  }

  /**
   * The value column is a {@code java.util.Date}: a {@code LocalDate} bind failed with a ClassCastException (500).
   * Every date bound is the local midnight the writer stores, and equals/max cover the whole day.
   */
  @Test
  public void dateFiltersBindLocalMidnightsAndCoverTheWholeDay() {
    AttributeListHql eq = AttributeListHql.build(parse("attrFilterDef", DAT, "attrFilterEq", "2026-03-01"),
        "Order", null, List.of("C"), List.of("O"));
    assertTrue(eq.getIdsHql(), eq.getIdsHql().contains("f0.dateValue >= :fdateFrom0")
        && eq.getIdsHql().contains("f0.dateValue < :fdateTo0"));
    assertEquals(midnight("2026-03-01"), eq.getIdsBinds().get("fdateFrom0"));
    assertEquals(midnight("2026-03-02"), eq.getIdsBinds().get("fdateTo0"));

    AttributeListHql range = AttributeListHql.build(
        parse("attrFilterDef", DAT, "attrFilterMin", "2026-01-01", "attrFilterMax", "2026-01-31"),
        "Order", null, List.of("C"), List.of("O"));
    assertEquals(midnight("2026-01-01"), range.getIdsBinds().get("fdateFrom0"));
    assertEquals(midnight("2026-02-01"), range.getIdsBinds().get("fdateTo0"));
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
  public void listCriteriaCombinedWithAnAttributeFilterOrSortIsRefused() throws Exception {
    try (MockedStatic<NeoMessageText> messages = mockStatic(NeoMessageText.class)) {
      messages.when(() -> NeoMessageText.text(any(String.class))).thenAnswer(i -> i.getArgument(0));
      for (String list : new String[] { "criteria", "_sortBy" }) {
        for (String[] attr : new String[][] { { "attrFilters", "[]" }, { "attrFilterDef", NUM, "attrFilterMin", "1" },
            { "attrSortDef", NUM } }) {
          String[] kv = new String[attr.length + 2];
          System.arraycopy(attr, 0, kv, 0, attr.length);
          kv[attr.length] = list;
          kv[attr.length + 1] = "x";
          assertEquals(list + " + " + attr[0], "custom_fields_with_list_criteria", refusalCode(kv));
        }
      }
    }
  }

  @Test
  public void aSummaryFetchIsRefused() throws Exception {
    try (MockedStatic<NeoMessageText> messages = mockStatic(NeoMessageText.class)) {
      messages.when(() -> NeoMessageText.text(any(String.class))).thenAnswer(i -> i.getArgument(0));

      assertEquals("custom_fields_with_list_criteria", refusalCode("_summary", "x"));
      assertEquals("custom_fields_with_list_criteria", refusalCode("_summary", "x", "attrSortDef", NUM));
    }
  }

  @Test
  public void theGridPayloadWithListCriteriaPasses() throws Exception {
    try (MockedStatic<NeoMessageText> messages = mockStatic(NeoMessageText.class)) {
      messages.when(() -> NeoMessageText.text(any(String.class))).thenAnswer(i -> i.getArgument(0));

      assertNull(refusalCode("attrGrid", "true", "criteria", "x", "_sortBy", "name"));
    }
  }
}
