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

package com.etendoerp.go.schemaforge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;

/**
 * The conditions a list contributor serves inside a {@code criteria} tree (ETP-6828): each leaf becomes a native
 * {@code id equals <token>} marker, and the clause core compiled for the marker becomes the contributor's predicate.
 * New class: {@code NeoListContributorsTest} covers how contributors are combined, not the criteria rewrite.
 *
 * @covers com.etendoerp.go.schemaforge.NeoContributedCriteria
 */
public class NeoContributedCriteriaTest {

  private static final String KEY = "attrFilter";

  private MockedStatic<NeoContributorDiscovery> discovery;
  private final NeoContext context = NeoContext.builder().specName("s").entityName("e").httpMethod("GET").build();
  private final List<String> served = new ArrayList<>();

  @Before
  public void discoverOneContributor() {
    NeoListContributor contributor = mock(NeoListContributor.class);
    when(contributor.criteriaKey()).thenReturn(KEY);
    when(contributor.criteriaPredicate(any(), any(), anyInt())).thenAnswer(inv -> {
      String value = ((JSONObject) inv.getArgument(1)).getString("value");
      int index = inv.getArgument(2);
      served.add(index + ":" + value);
      Map<String, Object> binds = new HashMap<>();
      binds.put("v" + index, value);
      binds.put("orgs", List.of("O1", "O2"));
      return NeoListNarrowing.of("exists (p" + index + " = :v" + index + " and o in (:orgs))", binds);
    });
    discovery = mockStatic(NeoContributorDiscovery.class);
    discovery.when(() -> NeoContributorDiscovery.instances(NeoListContributor.class))
        .thenReturn(List.of(contributor));
  }

  @After
  public void closeDiscovery() {
    discovery.close();
  }

  private static JSONObject leaf(String value) throws JSONException {
    return new JSONObject().put(KEY, new JSONObject().put("value", value));
  }

  private static JSONObject group(String operator, JSONObject... clauses) throws JSONException {
    JSONArray array = new JSONArray();
    for (JSONObject clause : clauses) {
      array.put(clause);
    }
    return new JSONObject().put("_constructor", "AdvancedCriteria").put("operator", operator).put("criteria", array);
  }

  private static JSONObject nativeClause(String field, String value) throws JSONException {
    return new JSONObject().put("fieldName", field).put("operator", "equals").put("value", value);
  }

  private Map<String, String> rewritten(Object criteria) {
    Map<String, String> params = new HashMap<>();
    params.put("criteria", String.valueOf(criteria));
    NeoContributedCriteria.rewrite(context, params);
    return params;
  }

  /** The token of a marker clause, checking its shape: the only thing core is given. */
  private static String token(JSONObject marker) throws JSONException {
    assertEquals(3, marker.length());
    assertEquals("id", marker.getString("fieldName"));
    assertEquals("equals", marker.getString("operator"));
    String token = marker.getString("value");
    assertTrue(token, token.matches("[0-9a-f]{32}"));
    return token;
  }

  @Test
  public void aRootLeafBecomesAMarker() throws Exception {
    Map<String, String> params = rewritten(leaf("a"));

    token(new JSONObject(params.get("criteria")));
    assertNotNull(NeoContributedCriteria.of(context));
    assertEquals(List.of("0:a"), served);
  }

  @Test
  public void leavesAtAnyDepthAreReplacedInOrderAndNativeClausesStay() throws Exception {
    JSONObject criteria = group("and", nativeClause("name", "n"),
        group("or", leaf("a"), group("not", leaf("b"))));

    JSONObject result = new JSONObject(rewritten(criteria).get("criteria"));

    JSONArray top = result.getJSONArray("criteria");
    assertEquals("n", top.getJSONObject(0).getString("value"));
    JSONObject or = top.getJSONObject(1);
    assertEquals("or", or.getString("operator"));
    String first = token(or.getJSONArray("criteria").getJSONObject(0));
    String second = token(or.getJSONArray("criteria").getJSONObject(1).getJSONArray("criteria").getJSONObject(0));
    assertNotEquals(first, second);
    assertEquals(List.of("0:a", "1:b"), served);
    assertFalse(result.toString().contains(KEY));
  }

  @Test
  public void leavesOfARootArrayAreReplaced() throws Exception {
    JSONArray criteria = new JSONArray().put(leaf("a")).put(nativeClause("name", "n")).put(leaf("b"));

    JSONArray result = new JSONArray(rewritten(criteria).get("criteria"));

    token(result.getJSONObject(0));
    assertEquals("name", result.getJSONObject(1).getString("fieldName"));
    token(result.getJSONObject(2));
  }

  @Test
  public void criteriaWithoutALeafIsLeftExactlyAsReceived() {
    String raw = "{ \"fieldName\":\"name\",  \"operator\":\"equals\",\"value\":\"attrFilter\" }";

    assertEquals(raw, rewritten(raw).get("criteria"));
    assertNull(NeoContributedCriteria.of(context));
    assertTrue(served.isEmpty());
  }

  @Test
  public void aBlankOrUnparseableCriteriaIsLeftForTheGuard() {
    for (String raw : new String[] { "", "{\"attrFilter\":", "[" }) {
      assertEquals(raw, rewritten(raw).get("criteria"));
    }
    assertNull(NeoContributedCriteria.of(context));
    assertNull(NeoContributedCriteria.of(null));
  }

  @Test
  public void aLeafNextToAnotherKeyOrWithANonObjectValueIsNotTaken() throws Exception {
    String withSibling = leaf("a").put("fieldName", "name").toString();
    String scalar = "{\"attrFilter\":\"a\"}";

    assertEquals(withSibling, rewritten(withSibling).get("criteria"));
    assertEquals(scalar, rewritten(scalar).get("criteria"));
    assertTrue(served.isEmpty());
  }

  @Test
  public void resolveSwapsEachCompiledMarkerForItsPredicateAndBindsItsValues() throws Exception {
    JSONArray criteria = new JSONObject(rewritten(group("or", leaf("a"), leaf("b"))).get("criteria"))
        .getJSONArray("criteria");
    Map<String, Object> named = new HashMap<>();
    named.put("alias_0", "native");
    // alias_1 is a prefix of alias_10: each marker must match its own bind only
    named.put("alias_1", token(criteria.getJSONObject(0)));
    named.put("alias_10", token(criteria.getJSONObject(1)));

    String hql = NeoContributedCriteria.of(context)
        .resolve(" where (e.name = :alias_0 or e.id = :alias_10 or e.id = :alias_1)", named);

    assertEquals(" where (e.name = :alias_0 or (exists (p1 = :v1 and o in (:orgs)))"
        + " or (exists (p0 = :v0 and o in (:orgs))))", hql);
    assertEquals(Map.of("alias_0", "native", "v0", "a", "v1", "b", "orgs", List.of("O1", "O2")), named);
  }

  @Test
  public void aRealIdClauseOfTheClientIsNotTakenForAMarker() throws Exception {
    String token = token(new JSONObject(rewritten(group("or", nativeClause("id", "REC"), leaf("a")))
        .get("criteria")).getJSONArray("criteria").getJSONObject(1));
    Map<String, Object> named = new HashMap<>(Map.of("alias_0", "REC", "alias_1", token));

    String hql = NeoContributedCriteria.of(context).resolve("e.id = :alias_0 or e.id = :alias_1", named);

    assertEquals("e.id = :alias_0 or (exists (p0 = :v0 and o in (:orgs)))", hql);
    assertEquals("REC", named.get("alias_0"));
  }

  /** By design a 400: core did not compile the leaf, or compiled it more than once, so the read cannot be served. */
  @Test
  public void aMarkerNotFoundExactlyOnceRefusesTheRead() throws Exception {
    String token = token(new JSONObject(rewritten(leaf("a")).get("criteria")));
    NeoContributedCriteria contributed = NeoContributedCriteria.of(context);

    // no parameter holds the token: core never compiled the leaf
    assertRefused(contributed, "e.id = :alias_0", Map.of("alias_0", "other"));
    // two parameters hold it
    assertRefused(contributed, "e.id = :alias_0", Map.of("alias_0", token, "alias_1", token));
    // the clause is not in the text
    assertRefused(contributed, "e.name = :alias_0", Map.of("alias_0", token));
    // it is there twice
    assertRefused(contributed, "e.id = :alias_0 or e.id = :alias_0", Map.of("alias_0", token));
    // another alias's id is not the marker
    assertRefused(contributed, "join_0.id = :alias_0 or te.id = :alias_0", Map.of("alias_0", token));
  }

  private static void assertRefused(NeoContributedCriteria contributed, String hql, Map<String, Object> named) {
    NeoRefusalException refusal = assertThrows(NeoRefusalException.class,
        () -> contributed.resolve(hql, new HashMap<>(named)));
    assertEquals(400, refusal.getResponse().getHttpStatus());
    assertEquals(NeoQueryParamGuard.MSG_REFUSED, refusal.getMessageKey());
  }

  @Test
  public void everySpellingOfTheKeyBecomesAMarker() throws Exception {
    for (String spelled : new String[] { "{\"attr\\u0046ilter\":{\"value\":\"a\"}}", "{attrFilter:{value:'a'}}",
        "{'attrFilter':{'value':'a'}}" }) {
      token(new JSONObject(rewritten(spelled).get("criteria")));
    }
    assertEquals(List.of("0:a", "0:a", "0:a"), served);
  }

  @Test
  public void aGroupThatAlsoCarriesTheKeyIsLeftAsItIsForTheGuard() throws Exception {
    String group = group("or", leaf("a")).put(KEY, new JSONObject()).toString();

    assertEquals(group, rewritten(group).get("criteria"));
    assertTrue(served.isEmpty());
  }

  @Test
  public void twoLeavesBindingOneNameToDifferentValuesFail() throws Exception {
    NeoListContributor contributor = mock(NeoListContributor.class);
    when(contributor.criteriaKey()).thenReturn(KEY);
    when(contributor.criteriaPredicate(any(), any(), anyInt())).thenAnswer(inv -> NeoListNarrowing.of("x = :v",
        Map.of("v", ((JSONObject) inv.getArgument(1)).getString("value"))));
    discovery.when(() -> NeoContributorDiscovery.instances(NeoListContributor.class))
        .thenReturn(List.of(contributor));
    JSONObject criteria = group("or", leaf("a"), leaf("b"));

    assertThrows(IllegalStateException.class, () -> rewritten(criteria));
  }

  @Test
  public void aContributorRefusalPropagatesAndNothingIsRemembered() throws Exception {
    NeoListContributor contributor = mock(NeoListContributor.class);
    NeoRefusalException refusal = new NeoRefusalException(NeoResponse.error(403, "no"), "KEY");
    when(contributor.criteriaKey()).thenReturn(KEY);
    when(contributor.criteriaPredicate(any(), any(), anyInt())).thenThrow(refusal);
    discovery.when(() -> NeoContributorDiscovery.instances(NeoListContributor.class))
        .thenReturn(List.of(contributor));
    String raw = leaf("a").toString();
    Map<String, String> params = new HashMap<>(Map.of("criteria", raw));

    assertEquals(refusal,
        assertThrows(NeoRefusalException.class, () -> NeoContributedCriteria.rewrite(context, params)));
    assertEquals(raw, params.get("criteria"));
    assertNull(NeoContributedCriteria.of(context));
  }
}
