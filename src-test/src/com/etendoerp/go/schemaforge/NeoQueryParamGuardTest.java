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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.HashMap;
import java.util.Map;

import org.codehaus.jettison.json.JSONObject;
import org.junit.Test;

/**
 * The shape rules of the list parameters core would splice into the HQL text. Values are inert
 * placeholders: the guard judges the structure, never the content of a clause.
 *
 * @covers com.etendoerp.go.schemaforge.NeoQueryParamGuard
 */
public class NeoQueryParamGuardTest {

  private static final String CRITERIA = "criteria";
  private static final String SORT_BY = "_sortBy";
  private static final String SUMMARY = "_summary";

  private static String refused(String name, String value) {
    Map<String, String> params = new HashMap<>();
    params.put(name, value);
    return NeoQueryParamGuard.findRefusedParameter(params);
  }

  // ─── criteria: refused ───────────────────────────────────────────────────────

  @Test
  public void refusesExistsOperatorAtTopLevel() {
    assertEquals(CRITERIA, refused(CRITERIA,
        "[{\"operator\":\"exists\",\"existsQuery\":\"x\",\"value\":[]}]"));
  }

  @Test
  public void refusesExistsOperatorNestedInComposite() {
    assertEquals(CRITERIA, refused(CRITERIA,
        "[{\"_constructor\":\"AdvancedCriteria\",\"operator\":\"and\",\"criteria\":[{\"operator\":"
            + "\"or\",\"criteria\":[{\"operator\":\"exists\",\"existsQuery\":\"x\",\"value\":[]}]}]}]"));
  }

  @Test
  public void refusesExistsOperatorInAnyCaseAndAsSingleObject() {
    assertEquals(CRITERIA, refused(CRITERIA, "{\"operator\":\" EXISTS \",\"value\":[]}"));
  }

  @Test
  public void refusesExistsQueryKeyEvenWithAFieldName() {
    assertEquals(CRITERIA, refused(CRITERIA,
        "[{\"fieldName\":\"name\",\"operator\":\"equals\",\"value\":\"a\",\"existsQuery\":\"x\"}]"));
  }

  @Test
  public void refusesExistsAsTheOperatorOfAConstructorClause() {
    // core routes a _constructor clause whose operator is not and/or/not to the single-clause path
    assertEquals(CRITERIA, refused(CRITERIA,
        "[{\"_constructor\":\"AdvancedCriteria\",\"operator\":\"exists\",\"existsQuery\":\"x\"}]"));
  }

  @Test
  public void refusesLeafWithoutFieldName() {
    assertEquals(CRITERIA, refused(CRITERIA, "[{\"operator\":\"equals\",\"value\":\"a\"}]"));
  }

  @Test
  public void refusesTheInParameterSeparatorInsideAValue() {
    // core re-serializes the array and splits it on "__;__" regardless of quoting
    assertEquals(CRITERIA, refused(CRITERIA,
        "[{\"fieldName\":\"name\",\"operator\":\"equals\",\"value\":\"a__;__{'operator':'x'}\"}]"));
  }

  @Test
  public void refusesTheSeparatorSpelledWithJsonUnicodeEscapes() {
    // jettison decodes the escapes, so the text written back (by core, or by NEO's rewrites)
    // carries a real separator although the text as received does not
    String escaped = "\\u005f\\u005f;\\u005f\\u005f";
    assertEquals(CRITERIA, refused(CRITERIA,
        "[{\"fieldName\":\"name\",\"operator\":\"equals\",\"value\":\"a" + escaped + "b\"}]"));
    assertEquals(CRITERIA, refused(CRITERIA,
        "{\"fieldName\":\"name\",\"operator\":\"equals\",\"value\":\"a" + escaped + "b\"}"));
  }

  @Test
  public void refusesMalformedCriteriaAndNonObjectElements() {
    assertEquals(CRITERIA, refused(CRITERIA, "[{\"fieldName\":\"name\""));
    assertEquals(CRITERIA, refused(CRITERIA, "[\"name\"]"));
  }

  // ─── criteria: accepted ──────────────────────────────────────────────────────

  @Test
  public void acceptsGridCriteria() {
    assertNull(refused(CRITERIA,
        "[{\"fieldName\":\"documentNo\",\"operator\":\"iContains\",\"value\":\"10\"},"
            + "{\"_constructor\":\"AdvancedCriteria\",\"operator\":\"or\",\"criteria\":["
            + "{\"fieldName\":\"posted\",\"operator\":\"equals\",\"value\":\"Y\"},"
            + "{\"fieldName\":\"businessPartner\",\"operator\":\"inSet\",\"value\":[\"1\",\"2\"]}]}]"));
  }

  @Test
  public void acceptsEmptyCompositeAndBlankCriteria() {
    assertNull(refused(CRITERIA, "[{\"operator\":\"and\",\"criteria\":[]}]"));
    assertNull(refused(CRITERIA, ""));
    assertNull(NeoQueryParamGuard.findRefusedParameter(null));
  }

  // ─── _sortBy / _orderBy ──────────────────────────────────────────────────────

  @Test
  public void refusesSortTokensThatAreNotPlainPaths() {
    assertEquals(SORT_BY, refused(SORT_BY, "upper(name)"));
    assertEquals(SORT_BY, refused(SORT_BY, "name desc nulls"));
    assertEquals(SORT_BY, refused(SORT_BY, "name,length(name)"));
    assertEquals("_orderBy", refused("_orderBy", "upper(name)"));
  }

  @Test
  public void acceptsTheSortFormsTheClientsSend() {
    assertNull(refused(SORT_BY, "creationDate desc"));
    assertNull(refused(SORT_BY, "-validFromDate"));
    assertNull(refused(SORT_BY, "sEQNoAsset asc"));
    assertNull(refused(SORT_BY, "startingDate desc,creationDate desc"));
    assertNull(refused(SORT_BY, "-bp$_identifier,id"));
    assertNull(refused(SORT_BY, "businessPartner.name DESC"));
    assertTrue(NeoQueryParamGuard.isPlainSortExpression(null));
    assertFalse(NeoQueryParamGuard.isPlainSortExpression("(name)"));
  }

  // ─── _summary ────────────────────────────────────────────────────────────────

  @Test
  public void refusesSummaryFunctionsOutsideTheAggregates() {
    assertEquals(SUMMARY, refused(SUMMARY, "{\"amount\":\"upper\"}"));
    assertEquals(SUMMARY, refused(SUMMARY, "{\"amount\":\"sum(x) + sum\"}"));
    assertEquals(SUMMARY, refused(SUMMARY, "{\"amount)\":\"sum\"}"));
    assertEquals(SUMMARY, refused(SUMMARY, "{\"amount\":1}"));
  }

  @Test
  public void acceptsTheGridSummary() {
    assertNull(refused(SUMMARY, "{\"amount\":\"sum\",\"id\":\"count\"}"));
    assertNull(refused(SUMMARY, "{\"line.amount\":\"max\",\"qty\":\"avg\",\"price\":\"min\"}"));
  }

  @Test
  public void refusalNamesTheParameterKeyedAndWithoutTheValue() throws Exception {
    NeoResponse response = NeoQueryParamGuard.refusal(CRITERIA);
    assertEquals(400, response.getHttpStatus());
    JSONObject error = response.getBody().getJSONObject("error");
    assertEquals(NeoQueryParamGuard.CODE_REFUSED, error.getString("code"));
    assertEquals(NeoQueryParamGuard.MSG_REFUSED, error.getJSONArray("messageKeys").getString(0));
    String message = error.getString("message");
    assertTrue(message, message.contains("'criteria'"));
    assertFalse(message, message.contains("{0}"));
  }

  @Test
  public void reportsTheFirstRefusedParameterAndIgnoresOthers() {
    Map<String, String> params = new HashMap<>();
    params.put("q", "upper(name)");
    params.put(SORT_BY, "upper(name)");
    assertEquals(SORT_BY, NeoQueryParamGuard.findRefusedParameter(params));
    assertTrue(NeoQueryParamGuard.isAcceptable("q", "upper(name)"));
  }

  // ─── edge cases ──────────────────────────────────────────────────────────────

  @Test
  public void aNonStringOperatorIsJudgedByTheRestOfTheClause() {
    assertEquals(CRITERIA, refused(CRITERIA, "[{\"operator\":5}]"));
    assertEquals(CRITERIA, refused(CRITERIA,
        "[{\"operator\":[\"exists\"],\"existsQuery\":\"x\",\"fieldName\":\"a\"}]"));
    assertEquals(CRITERIA, refused(CRITERIA, "[{\"operator\":{\"k\":1}}]"));
  }

  @Test
  public void aCompositeWhoseCriteriaIsNotAnArrayIsRefused() {
    assertEquals(CRITERIA, refused(CRITERIA, "{\"operator\":\"and\",\"criteria\":\"x\"}"));
    assertEquals(CRITERIA, refused(CRITERIA, "{\"operator\":\"or\",\"criteria\":{\"a\":1}}"));
    assertEquals(CRITERIA, refused(CRITERIA, "[{\"operator\":\"not\",\"criteria\":1}]"));
  }

  @Test
  public void aNamedLeafWithAScalarCriteriaKeyIsNotAComposite() {
    assertNull(refused(CRITERIA,
        "[{\"fieldName\":\"name\",\"operator\":\"equals\",\"criteria\":\"x\"}]"));
  }

  @Test
  public void sortAcceptsPrefixAndSuffixTogetherAndIgnoresBlankTokens() {
    assertNull(refused(SORT_BY, "-name desc"));
    assertNull(refused(SORT_BY, "name,"));
    assertNull(refused(SORT_BY, ",name"));
    assertNull(refused(SORT_BY, "name,, amount desc"));
  }

  @Test
  public void sortRefusesExtraSpacingAndFurtherWords() {
    assertEquals(SORT_BY, refused(SORT_BY, "name  desc"));
    assertEquals(SORT_BY, refused(SORT_BY, "name descx"));
    assertEquals(SORT_BY, refused(SORT_BY, "name desc nulls"));
    assertEquals(SORT_BY, refused(SORT_BY, "name,fn(amount)"));
  }

  @Test
  public void orderByIsJudgedLikeSortBy() {
    for (String ok : new String[] { "name", "-name", "name desc", "NAME ASC", "a.b,-c",
        "lines.product$_identifier" }) {
      assertNull(ok, refused("_orderBy", ok));
    }
    assertEquals("_orderBy", refused("_orderBy", "fn(name)"));
    assertEquals("_orderBy", refused("_orderBy", "name asc, fn(amount)"));
  }

  @Test
  public void summaryAcceptsCountOnAPathKey() {
    assertNull(refused(SUMMARY, "{\"lines.product.name\":\"count\"}"));
    assertNull(refused(SUMMARY, "{\"product$_identifier\":\"count\"}"));
    assertNull(refused(SUMMARY, "{}"));
  }

  @Test
  public void summaryRefusesANonObjectOrAFunctionThatIsNotAString() {
    assertEquals(SUMMARY, refused(SUMMARY, "[\"sum\"]"));
    assertEquals(SUMMARY, refused(SUMMARY, "{\"amount\":[\"sum\"]}"));
    assertEquals(SUMMARY, refused(SUMMARY, "{\"amount\":\"COUNT\"}"));
  }
}
