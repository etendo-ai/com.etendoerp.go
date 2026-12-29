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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The inbox list search by linked vendor (ETP-6361): the vendor-identifier leaf becomes a join-free
 * condition on the vendor id, so an {@code or} keeps the documents that have no vendor yet.
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxVendorSearch
 */
class InvoiceInboxVendorSearchTest {

  private static final String OR_SEARCH = "{\"_constructor\":\"AdvancedCriteria\",\"operator\":\"or\","
      + "\"criteria\":[{\"fieldName\":\"fileName\",\"operator\":\"iContains\",\"value\":\"acme\"},"
      + "{\"fieldName\":\"businessPartner$_identifier\",\"operator\":\"iContains\",\"value\":\"acme\"}]}";

  @Test
  @DisplayName("the vendor leaf of an or becomes an inSet on the document id, the other leaves are kept")
  void rewritesTheVendorLeafInsideAnOr() throws JSONException {
    List<String> asked = new ArrayList<>();

    String out = InvoiceInboxVendorSearch.rewriteCriteria(OR_SEARCH, text -> {
      asked.add(text);
      return List.of("D1", "D2");
    });

    JSONObject root = new JSONObject(out);
    assertEquals("or", root.getString("operator"));
    assertEquals("AdvancedCriteria", root.getString("_constructor"));
    JSONArray leaves = root.getJSONArray("criteria");
    assertEquals("fileName", leaves.getJSONObject(0).getString("fieldName"));
    JSONObject vendor = leaves.getJSONObject(1);
    assertEquals("id", vendor.getString("fieldName"));
    assertEquals("inSet", vendor.getString("operator"));
    assertEquals("[\"D1\",\"D2\"]", vendor.getJSONArray("value").toString());
    assertEquals(List.of("acme"), asked);
  }

  @Test
  @DisplayName("no vendor matching leaves a leaf that matches nothing, not an empty set")
  void noVendorMatchesNothing() throws JSONException {
    String out = InvoiceInboxVendorSearch.rewriteCriteria(OR_SEARCH, text -> List.of());

    JSONObject vendor = new JSONObject(out).getJSONArray("criteria").getJSONObject(1);
    assertEquals("id", vendor.getString("fieldName"));
    assertEquals("equals", vendor.getString("operator"));
    assertEquals(InvoiceInboxVendorSearch.NO_DOCUMENT, vendor.getString("value"));
  }

  @Test
  @DisplayName("an array of criteria keeps its shape and nested groups are visited")
  void arrayAndNestedShapes() throws JSONException {
    String raw = "[{\"fieldName\":\"status\",\"operator\":\"equals\",\"value\":\"ERROR\"},"
        + "{\"operator\":\"or\",\"criteria\":[{\"fieldName\":\"businessPartner$_identifier\","
        + "\"operator\":\"contains\",\"value\":\"x\"}]}]";

    String out = InvoiceInboxVendorSearch.rewriteCriteria(raw, text -> List.of("V"));

    assertTrue(out.startsWith("["), out);
    JSONArray array = new JSONArray(out);
    assertEquals("status", array.getJSONObject(0).getString("fieldName"));
    JSONObject nested = array.getJSONObject(1).getJSONArray("criteria").getJSONObject(0);
    assertEquals("id", nested.getString("fieldName"));
    assertEquals("inSet", nested.getString("operator"));
  }

  @Test
  @DisplayName("other operators, other fields and a blank text are left as they came")
  void leavesWhatItDoesNotOwn() throws JSONException {
    String raw = "[{\"fieldName\":\"businessPartner$_identifier\",\"operator\":\"equals\",\"value\":\"a\"},"
        + "{\"fieldName\":\"businessPartner$_identifier\",\"operator\":\"iContains\",\"value\":\"  \"},"
        + "{\"fieldName\":\"extractedName\",\"operator\":\"iContains\",\"value\":\"a\"}]";

    String out = InvoiceInboxVendorSearch.rewriteCriteria(raw, text -> {
      throw new AssertionError("no lookup expected");
    });

    assertEquals(new JSONArray(raw).toString(), out);
  }

  @Test
  @DisplayName("rewrite replaces the criteria param in place, and ignores a request without a vendor leaf")
  void rewriteWorksOnTheQueryParams() {
    Map<String, String> params = new HashMap<>();
    params.put("criteria", "[{\"fieldName\":\"fileName\",\"operator\":\"iContains\",\"value\":\"a\"}]");
    NeoContext context = mock(NeoContext.class);
    when(context.getQueryParams()).thenReturn(params);
    String before = params.get("criteria");

    InvoiceInboxVendorSearch.rewrite(context);
    InvoiceInboxVendorSearch.rewrite(null);

    assertEquals(before, params.get("criteria"));
  }

  @Test
  @DisplayName("criteria that cannot be parsed are left untouched")
  void garbageIsLeftAlone() {
    Map<String, String> params = new HashMap<>();
    params.put("criteria", "{not json businessPartner$_identifier");
    NeoContext context = mock(NeoContext.class);
    when(context.getQueryParams()).thenReturn(params);

    InvoiceInboxVendorSearch.rewrite(context);

    assertEquals("{not json businessPartner$_identifier", params.get("criteria"));
  }

  @Test
  @DisplayName("LIKE wildcards and the escape character in the text are taken literally")
  void escapesLikeWildcards() {
    assertEquals("100\\% a\\_b \\\\", InvoiceInboxVendorSearch.escapeLike("100% a_b \\"));
    assertEquals("plain", InvoiceInboxVendorSearch.escapeLike("plain"));
  }

  @Test
  @DisplayName("the statuses the request restricts the whole list to are read, never from inside an or")
  void readsTheWholeRequestsStatuses() {
    assertEquals(java.util.Set.of("ERROR"), InvoiceInboxVendorSearch.statusesOf(
        "[{\"fieldName\":\"status\",\"operator\":\"equals\",\"value\":\"ERROR\"}]"));
    assertEquals(java.util.Set.of("READY", "ERROR"), InvoiceInboxVendorSearch.statusesOf(
        "{\"_constructor\":\"AdvancedCriteria\",\"operator\":\"and\",\"criteria\":["
            + "{\"fieldName\":\"status\",\"operator\":\"inSet\",\"value\":[\"READY\",\"ERROR\"]},"
            + "{\"operator\":\"or\",\"criteria\":[{\"fieldName\":\"status\",\"operator\":\"equals\","
            + "\"value\":\"CONFIRMED\"}]}]}"));
    assertEquals(java.util.Set.of(), InvoiceInboxVendorSearch.statusesOf(
        "{\"operator\":\"or\",\"criteria\":[{\"fieldName\":\"status\",\"operator\":\"equals\","
            + "\"value\":\"ERROR\"}]}"));
    assertEquals(java.util.Set.of("ERROR"), InvoiceInboxVendorSearch.statusesOf(
        "[{\"fieldName\":\"status\",\"operator\":\"inSet\",\"value\":[\"READY\",\"ERROR\"]},"
            + "{\"fieldName\":\"status\",\"operator\":\"equals\",\"value\":\"ERROR\"}]"));
    assertEquals(java.util.Set.of("NONE"), InvoiceInboxVendorSearch.statusesOf(
        "[{\"fieldName\":\"status\",\"operator\":\"equals\",\"value\":\"READY\"},"
            + "{\"fieldName\":\"status\",\"operator\":\"equals\",\"value\":\"ERROR\"}]"));
    assertEquals(java.util.Set.of(), InvoiceInboxVendorSearch.statusesOf("not json"));
  }
}
