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

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.Test;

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

  private static AttributeListRequest.Definition stub(String id) {
    if (NUM.equals(id)) {
      return new AttributeListRequest.Definition(NUM, true);
    }
    if (TXT.equals(id)) {
      return new AttributeListRequest.Definition(TXT, false);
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

  @Test
  public void likeWildcardsInAPrefixAreEscaped() {
    assertEquals("a!%b!_c!!", AttributeListHql.escapeLike("a%b_c!"));
  }
}
