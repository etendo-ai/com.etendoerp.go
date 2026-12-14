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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.openbravo.service.json.JsonConstants;

import com.etendoerp.go.schemaforge.NeoResponse;

/**
 * ETP-5852: a list served by an entity's customization reaches the agent in the generic list shape,
 * paged and projected like any other list. ETP-6248: filtered and sorted like one too — a filter or
 * sort the customization does not take as its own input is applied to its rows before paging, and
 * one the rows do not carry is refused instead of dropped.
 *
 * @covers com.etendoerp.go.mcp.McpProvidedReadShaper
 * @covers com.etendoerp.go.mcp.McpProvidedListQuery
 * @covers com.etendoerp.go.mcp.McpReadProviderInputs
 */
class McpProvidedReadShaperTest {

  private static final String KEY_RESPONSE = "response";
  private static final String KEY_DATA = "data";
  private static final String KEY_TOTAL_ROWS = "totalRows";
  private static final String ENTITY = "stock";

  private static JSONObject nestedThreeRows() throws Exception {
    return new JSONObject("{\"response\":{\"status\":0,\"startRow\":0,\"endRow\":2,"
        + "\"totalRows\":3,\"data\":[{\"id\":\"a\",\"qty\":1,\"warehouse\":\"w\","
        + "\"warehouse$_identifier\":\"W\"},{\"id\":\"b\",\"qty\":2,\"warehouse\":\"w\"},"
        + "{\"id\":\"c\",\"qty\":3,\"warehouse\":\"w\"}]}}");
  }

  /** Four stock rows as a customization builds them: a reference, a number, a date, text, a flag. */
  private static JSONObject stockRows() throws Exception {
    return new JSONObject("{\"response\":{\"status\":0,\"data\":["
        + "{\"id\":\"r1\",\"warehouse\":\"w1\",\"warehouse$_identifier\":\"Central\","
        + "\"quantityOnHand\":5,\"lastCount\":\"2026-03-01\",\"note\":\"Back shelf\",\"active\":true},"
        + "{\"id\":\"r2\",\"warehouse\":\"w2\",\"warehouse$_identifier\":\"North\","
        + "\"quantityOnHand\":0,\"lastCount\":\"2026-01-15\",\"note\":\"front\",\"active\":false},"
        + "{\"id\":\"r3\",\"warehouse\":\"w1\",\"warehouse$_identifier\":\"Central\","
        + "\"quantityOnHand\":12.5,\"lastCount\":null,\"note\":\"BACK room\",\"active\":true},"
        + "{\"id\":\"r4\",\"warehouse\":\"w3\",\"warehouse$_identifier\":\"Annex\","
        + "\"quantityOnHand\":2,\"lastCount\":\"2026-02-10T08:00:00+01:00\",\"note\":\"\","
        + "\"active\":true}]}}");
  }

  /**
   * The params a list read hands its customization, after a customization that looked up
   * {@code readKeys} ran over them.
   */
  private static McpReadProviderInputs inputsRead(Map<String, String> params, String... readKeys) {
    McpReadProviderInputs inputs = new McpReadProviderInputs(params);
    for (String key : readKeys) {
      inputs.get(key);
    }
    return inputs;
  }

  private static McpProvidedListQuery query(String filters, String orderBy,
      McpReadProviderInputs inputs, List<String> declared) throws Exception {
    return new McpProvidedListQuery(filters == null ? null : new JSONObject(filters), orderBy,
        inputs, ENTITY, () -> declared, "product");
  }

  private static McpProvidedListQuery query(String filters, String orderBy) throws Exception {
    return query(filters, orderBy, inputsRead(Map.of(), "parentId"), List.of());
  }

  private static List<String> ids(JSONObject response) throws Exception {
    JSONArray data = response.getJSONArray(KEY_DATA);
    List<String> ids = new ArrayList<>();
    for (int i = 0; i < data.length(); i++) {
      ids.add(data.getJSONObject(i).getString("id"));
    }
    return ids;
  }

  private static List<String> filtered(String filters) throws Exception {
    JSONObject response = stockRows().getJSONObject(KEY_RESPONSE);
    query(filters, null).applyTo(response);
    return ids(response);
  }

  private static McpRoutingException refusal(String filters, String orderBy) throws Exception {
    JSONObject response = stockRows().getJSONObject(KEY_RESPONSE);
    McpProvidedListQuery query = query(filters, orderBy);
    return assertThrows(McpRoutingException.class, () -> query.applyTo(response));
  }

  private static Set<String> availableOf(McpRoutingException e) throws Exception {
    JSONArray available = e.toEnvelope().getJSONArray(McpConstants.KEY_AVAILABLE);
    Set<String> names = new HashSet<>();
    for (int i = 0; i < available.length(); i++) {
      names.add(available.getString(i));
    }
    return names;
  }

  @Test
  void nestedOrFlatBodiesBecomeTheCoreShape() throws Exception {
    assertTrue(McpProvidedReadShaper.wrapped(nestedThreeRows()).getJSONObject("response")
        .has("data"));
    JSONObject flat = new JSONObject("{\"data\":[{\"id\":\"a\"}],\"totalRows\":1}");
    assertEquals(1, McpProvidedReadShaper.wrapped(flat).getJSONObject("response")
        .getInt("totalRows"));
    assertNull(McpProvidedReadShaper.wrapped(new JSONObject("{\"kpi\":3}")),
        "a body with no row array is not a list");
  }

  @Test
  void aProviderThatIgnoredPagingIsPagedAndKeepsTheTotal() throws Exception {
    JSONObject response = nestedThreeRows().getJSONObject("response");

    McpProvidedReadShaper.page(response, 1, 1, false, false);

    assertEquals(1, response.getJSONArray("data").length());
    assertEquals("b", response.getJSONArray("data").getJSONObject(0).getString("id"));
    assertEquals(1, response.getInt("startRow"));
    assertEquals(1, response.getInt("endRow"));
    assertEquals(3, response.getInt("totalRows"));
  }

  @Test
  void aProviderThatPagedItselfIsLeftAlone() throws Exception {
    JSONObject response = nestedThreeRows().getJSONObject("response");

    McpProvidedReadShaper.page(response, 0, 10, false, false);

    assertEquals(3, response.getJSONArray("data").length());
    assertEquals(0, response.getInt("startRow"));
  }

  @Test
  void fieldsTrimRowsKeepCompanionsAndReportUnknownNames() throws Exception {
    JSONObject wrapped = McpProvidedReadShaper.wrapped(nestedThreeRows());

    McpProvidedReadShaper.project(wrapped,
        new JSONObject("{\"fields\":[\"warehouse\",\"nope\"]}"));

    JSONObject row = wrapped.getJSONObject("response").getJSONArray("data").getJSONObject(0);
    assertTrue(row.has("id") && row.has("warehouse") && row.has("warehouse$_identifier"));
    assertFalse(row.has("qty"));
    assertEquals("[\"nope\"]",
        wrapped.getJSONObject("response").getJSONArray("unknownFields").toString());
  }

  @Test
  void aFilterNoRowCarriesIsRefusedNamingTheRowFields() throws Exception {
    McpRoutingException e = refusal("{\"nope\":1}", null);

    assertEquals(McpConstants.ERROR_UNKNOWN_FILTER_FIELD, e.getErrorCode());
    assertEquals("nope", e.getField());
    String available = e.toEnvelope().getJSONArray(McpConstants.KEY_AVAILABLE).toString();
    assertTrue(available.contains("\"warehouse\"") && available.contains("\"quantityOnHand\""),
        available);
    assertFalse(available.contains("$_identifier"), available);
  }

  @Test
  void aFilterOnACompanionKeyARowCarriesIsRefusedAsOnTheGenericPath() throws Exception {
    McpRoutingException e = refusal("{\"warehouse$_identifier\":\"Central\"}", null);

    assertEquals(McpConstants.ERROR_UNKNOWN_FILTER_FIELD, e.getErrorCode());
    assertEquals("warehouse$_identifier", e.getField());
    assertEquals("Field 'warehouse$_identifier' is not available for filtering on entity '"
        + ENTITY + "'", e.getMessage());
    assertTrue(availableOf(e).contains("warehouse"), "the field to filter on instead");
  }

  @Test
  void filtersMatchRowsWithTheGenericOperators() throws Exception {
    assertEquals(List.of("r1", "r3"), filtered("{\"warehouse\":\"w1\"}"),
        "a reference matches by id");
    assertEquals(List.of("r1", "r3"), filtered("{\"quantityOnHand\":{\"gte\":5}}"));
    assertEquals(List.of("r2"), filtered("{\"quantityOnHand\":\"0.00\"}"),
        "a number matches by value, whatever its scale");
    assertEquals(List.of("r1", "r4"),
        filtered("{\"lastCount\":{\"between\":[\"2026-02-01\",\"2026-03-01\"]}}"),
        "a date-time row compares by its date; a null date is outside every range");
    assertEquals(List.of("r2", "r4"), filtered("{\"warehouse\":{\"in\":[\"w2\",\"w3\"]}}"));
    assertEquals(List.of("r1", "r3"), filtered("{\"note\":{\"contains\":\"back\"}}"),
        "contains is case-insensitive");
    assertEquals(List.of("r2"), filtered("{\"active\":false}"));
    assertEquals(List.of("r1"), filtered("{\"warehouse\":\"w1\",\"quantityOnHand\":{\"lt\":10}}"),
        "several filters are ANDed");
  }

  @Test
  void aFilterValueOrOperatorTheGenericPathRefusesIsRefusedHereToo() throws Exception {
    assertEquals("quantityOnHand", refusal("{\"quantityOnHand\":\"many\"}", null).getField());
    assertEquals("lastCount", refusal("{\"lastCount\":{\"gt\":\"yesterday\"}}", null).getField());
    assertEquals("active", refusal("{\"active\":\"maybe\"}", null).getField());
    assertEquals("warehouse", refusal("{\"warehouse\":{\"contains\":\"Cen\"}}", null).getField(),
        "contains cannot match a reference by its name");
    assertEquals("quantityOnHand",
        refusal("{\"quantityOnHand\":{\"between\":[1]}}", null).getField());
    assertTrue(refusal("{\"quantityOnHand\":{\"greaterThan\":1}}", null).getMessage()
        .contains("'greaterThan'"));
  }

  @Test
  void aFilterTheCustomizationReadsIsLeftToItAsItsInput() throws Exception {
    JSONObject response = stockRows().getJSONObject(KEY_RESPONSE);
    McpReadProviderInputs inputs = inputsRead(Map.of("businessPartnerId", "bp1"),
        "businessPartnerId");

    boolean filtered = query("{\"businessPartnerId\":\"bp1\"}", null, inputs, List.of())
        .applyTo(response);

    assertFalse(filtered);
    assertEquals(4, response.getJSONArray(KEY_DATA).length());
  }

  @Test
  void aFilterOnTheParentLinkNamingTheParentIdIsTheScopeNotARowCondition() throws Exception {
    JSONObject response = stockRows().getJSONObject(KEY_RESPONSE);
    McpReadProviderInputs inputs = inputsRead(Map.of("parentId", "p1"), "parentId");

    query("{\"product\":\"p1\"}", null, inputs, List.of()).applyTo(response);

    assertEquals(4, response.getJSONArray(KEY_DATA).length(),
        "the rows do not name their product, and the customization already scoped them");
    McpProvidedListQuery otherParent = query("{\"product\":\"p2\"}", null, inputs, List.of());
    assertThrows(McpRoutingException.class, () -> otherParent.applyTo(response));
  }

  @Test
  void aSummaryBodyAcceptsTheCustomizationInputsAndRefusesAnythingElse() throws Exception {
    McpReadProviderInputs inputs = inputsRead(Map.of("businessPartnerId", "bp1", "nope", "1",
        JsonConstants.STARTROW_PARAMETER, "0"), "businessPartnerId", "months");

    query("{\"businessPartnerId\":\"bp1\"}", null, inputs, List.of()).requireConsumed();
    McpProvidedListQuery withUnknown = query("{\"businessPartnerId\":\"bp1\",\"nope\":1}", null,
        inputs, List.of());
    McpRoutingException e = assertThrows(McpRoutingException.class,
        withUnknown::requireConsumed);

    assertEquals(McpConstants.ERROR_UNKNOWN_FILTER_FIELD, e.getErrorCode());
    assertEquals(Set.of("businessPartnerId", "months"), availableOf(e),
        "the inputs the customization reads, not the params the read builds itself");
  }

  @Test
  void filteringBeforePagingMakesTotalRowsTheFilteredCount() throws Exception {
    JSONObject response = stockRows().getJSONObject(KEY_RESPONSE);
    response.put(KEY_TOTAL_ROWS, 4);
    McpProvidedListQuery query = query("{\"quantityOnHand\":{\"gt\":0}}", null);

    boolean filtered = query.applyTo(response);
    McpProvidedReadShaper.page(response, 1, 1, !query.pagedByProvider(), filtered);

    assertEquals(List.of("r3"), ids(response));
    assertEquals(1, response.getInt("startRow"));
    assertEquals(3, response.getInt(KEY_TOTAL_ROWS));
  }

  @Test
  void aCustomizationKnownNotToPageHasTheOffsetAppliedEvenOnAShortList() throws Exception {
    JSONObject response = nestedThreeRows().getJSONObject(KEY_RESPONSE);

    McpProvidedReadShaper.page(response, 2, 10, true, false);

    assertEquals(List.of("c"), ids(response));
    assertEquals(3, response.getInt(KEY_TOTAL_ROWS));
  }

  @Test
  void anOffsetPastTheEndAnswersTheGenericEmptyPage() throws Exception {
    JSONObject response = nestedThreeRows().getJSONObject(KEY_RESPONSE);

    McpProvidedReadShaper.page(response, 5, 10, true, false);

    assertEquals(0, response.getJSONArray(KEY_DATA).length());
    assertEquals(5, response.getInt("startRow"));
    assertEquals(4, response.getInt("endRow"));
    assertEquals(3, response.getInt(KEY_TOTAL_ROWS));
  }

  @Test
  void orderBySortsTheRowsAsTheGenericListDoes() throws Exception {
    JSONObject response = stockRows().getJSONObject(KEY_RESPONSE);
    query(null, "-quantityOnHand").applyTo(response);
    assertEquals(List.of("r3", "r1", "r4", "r2"), ids(response));

    query(null, "lastCount").applyTo(response);
    assertEquals(List.of("r2", "r4", "r1", "r3"), ids(response), "nulls last ascending");

    query(null, "lastCount desc").applyTo(response);
    assertEquals(List.of("r3", "r1", "r4", "r2"), ids(response), "nulls first descending");

    query(null, "warehouse").applyTo(response);
    assertEquals(List.of("r4", "r1", "r3", "r2"), ids(response),
        "a reference sorts by its identifier, ties by id");
  }

  @Test
  void anOrderByOnAFieldNoRowCarriesIsRefused() throws Exception {
    McpRoutingException e = refusal(null, "nope");

    assertEquals("orderBy", e.getField());
    assertTrue(e.getMessage().contains("'nope'"), e.getMessage());
  }

  @Test
  void anOrderByTheCustomizationReadsIsLeftToIt() throws Exception {
    JSONObject response = stockRows().getJSONObject(KEY_RESPONSE);
    McpReadProviderInputs inputs = inputsRead(
        Map.of(JsonConstants.SORTBY_PARAMETER, "nope"), JsonConstants.SORTBY_PARAMETER);

    query(null, "nope", inputs, List.of()).applyTo(response);

    assertEquals(List.of("r1", "r2", "r3", "r4"), ids(response));
  }

  @Test
  void aCustomizationThatPagedItselfCannotHaveItsPageFiltered() throws Exception {
    JSONObject response = stockRows().getJSONObject(KEY_RESPONSE);
    McpReadProviderInputs inputs = inputsRead(Map.of(JsonConstants.STARTROW_PARAMETER, "0",
        JsonConstants.ENDROW_PARAMETER, "9"), JsonConstants.STARTROW_PARAMETER);
    McpProvidedListQuery query = query("{\"warehouse\":\"w1\"}", null, inputs, List.of());

    assertTrue(query.pagedByProvider());
    McpRoutingException e = assertThrows(McpRoutingException.class,
        () -> query.applyTo(response));
    assertEquals(McpConstants.ERROR_UNKNOWN_FILTER_FIELD, e.getErrorCode());
  }

  @Test
  void anEmptyListJudgesFiltersAgainstTheDeclaredFields() throws Exception {
    JSONObject empty = new JSONObject("{\"data\":[]}");
    List<String> declared = List.of("listPrice", "product");

    query("{\"listPrice\":{\"gt\":1}}", null, inputsRead(Map.of()), declared).applyTo(empty);
    assertEquals(0, empty.getJSONArray(KEY_DATA).length());
    McpProvidedListQuery unknown = query("{\"nope\":1}", null, inputsRead(Map.of()), declared);
    McpRoutingException e = assertThrows(McpRoutingException.class, () -> unknown.applyTo(empty));
    assertEquals(Set.copyOf(declared), availableOf(e));
  }

  @Test
  void readingTheWholeParamMapCountsAsReadingEveryKeyButLoggingItDoesNot() {
    McpReadProviderInputs logged = new McpReadProviderInputs(Map.of("nope", "1"));
    assertTrue(logged.toString().contains("nope"));
    assertFalse(logged.wasRead("nope"));

    McpReadProviderInputs copied = new McpReadProviderInputs(Map.of("nope", "1"));
    Map<String, String> copy = new HashMap<>(copied);
    assertEquals("1", copy.get("nope"));
    assertTrue(copied.wasReadWhole() && copied.wasRead("nope"));
  }

  @Test
  void shapeFiltersSortsPagesAndProjectsAProvidedList() throws Exception {
    McpProvidedListQuery query = query("{\"warehouse\":\"w1\"}", "-quantityOnHand");
    JSONObject args = new JSONObject("{\"fields\":[\"quantityOnHand\"]}");

    JSONObject result = McpProvidedReadShaper.shape(NeoResponse.ok(stockRows()), args, 0, 1,
        query);

    JSONObject list = new JSONObject(
        result.getJSONArray("content").getJSONObject(0).getString("text"));
    assertEquals(2, list.getInt(KEY_TOTAL_ROWS));
    JSONArray data = list.getJSONArray(KEY_DATA);
    assertEquals(1, data.length());
    assertEquals("r3", data.getJSONObject(0).getString("id"));
    assertFalse(data.getJSONObject(0).has("note"));
  }
}
