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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.openbravo.dal.service.OBDal;

import com.etendoerp.go.schemaforge.ocr.InboxDocument;

/**
 * The vendor state the inbox list adds to every record (ETP-6361): linked / new / ambiguous with its
 * candidate count / none, from the stored document, and no state where it would lie.
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxVendorState
 */
class InvoiceInboxVendorStateTest {

  private static String document(String state, int candidates) throws JSONException {
    JSONArray list = new JSONArray();
    for (int i = 0; i < candidates; i++) {
      list.put(new JSONObject().put("id", "B" + i).put("name", "Vendor " + i));
    }
    return new JSONObject().put("header", new JSONObject()
        .put("vendor", new JSONObject().put("state", state).put("candidates", list))).toString();
  }

  private static JSONObject row(String id, String status, String partner, String name, String taxId)
      throws JSONException {
    JSONObject row = new JSONObject().put("id", id).put("status", status);
    row.put("businessPartner", partner == null ? JSONObject.NULL : partner);
    row.put("extractedName", name == null ? JSONObject.NULL : name);
    row.put("extractedTaxID", taxId == null ? JSONObject.NULL : taxId);
    return row;
  }

  @Test
  @DisplayName("parseVendor reads new, linked and the ambiguous candidate count")
  void parsesTheStoredVendor() throws JSONException {
    assertEquals(new InvoiceInboxVendorState.State("new", 0),
        InvoiceInboxVendorState.parseVendor(document("new", 0)));
    assertEquals(new InvoiceInboxVendorState.State("linked", 0),
        InvoiceInboxVendorState.parseVendor(document("linked", 0)));
    assertEquals(new InvoiceInboxVendorState.State("ambiguous", 3),
        InvoiceInboxVendorState.parseVendor(document("ambiguous", 3)));
    assertEquals(new InvoiceInboxVendorState.State("ambiguous", 1),
        InvoiceInboxVendorState.parseVendor(document("ambiguous", 1)));
  }

  @Test
  @DisplayName("ETP-6361: a vendor the matcher linked by similarity, with its candidates, is linked")
  void aSimilarityLinkedVendorIsLinked() throws JSONException {
    String stored = new JSONObject().put("header", new JSONObject().put("vendor", new JSONObject()
        .put("state", "linked").put("matchedBy", "similarity").put("similarity", 78.5)
        .put("candidates", new JSONArray().put(new JSONObject().put("id", "B0").put("similarity", 78.5))
            .put(new JSONObject().put("id", "B1").put("similarity", 71))))).toString();

    assertEquals("linked", InvoiceInboxVendorState.parseVendor(stored).state());
  }

  @Test
  @DisplayName("parseVendor answers none for a missing, unreadable or unknown document and for an ambiguous vendor with no candidate")
  void parseVendorFallsBackToNone() throws JSONException {
    InvoiceInboxVendorState.State none = new InvoiceInboxVendorState.State("none", 0);
    assertEquals(none, InvoiceInboxVendorState.parseVendor(null));
    assertEquals(none, InvoiceInboxVendorState.parseVendor("  "));
    assertEquals(none, InvoiceInboxVendorState.parseVendor("{not json"));
    assertEquals(none, InvoiceInboxVendorState.parseVendor("{\"header\":{}}"));
    assertEquals(none, InvoiceInboxVendorState.parseVendor(document("mystery", 2)));
    assertEquals(none, InvoiceInboxVendorState.parseVendor(document("ambiguous", 0)));
  }

  @Test
  @DisplayName("a linked partner is linked without reading the document; the others are read in one batch")
  void annotatesAPage() throws JSONException {
    JSONArray rows = new JSONArray()
        .put(row("L", "PENDING_REVIEW", "BP1", "Acme", "B1"))
        .put(row("N", "PENDING_REVIEW", null, "Nueva SL", "B2"))
        .put(row("A", "READY", null, "Dudosa SA", null))
        .put(row("X", "DISCARDED", null, "Otra", "B4"));
    List<List<String>> asked = new ArrayList<>();
    Map<String, String> stored = Map.of("N", document("new", 0), "A", document("ambiguous", 3),
        "X", document("new", 0));

    InvoiceInboxVendorState.annotate(rows, ids -> {
      asked.add(ids);
      return stored;
    });

    assertEquals(List.of(List.of("N", "A", "X")), asked);
    assertEquals("linked", rows.getJSONObject(0).getString("vendorState"));
    assertFalse(rows.getJSONObject(0).has("vendorCandidates"));
    assertEquals("new", rows.getJSONObject(1).getString("vendorState"));
    assertEquals("ambiguous", rows.getJSONObject(2).getString("vendorState"));
    assertEquals(3, rows.getJSONObject(2).getInt("vendorCandidates"));
    assertFalse(rows.getJSONObject(2).getBoolean("vendorCandidatesCapped"));
    assertEquals("new", rows.getJSONObject(3).getString("vendorState"));
  }

  @Test
  @DisplayName("no key where the state is unknowable: processing, and confirmed without a partner (the vendor may have been created at confirm)")
  void leavesUnknowableRowsAlone() throws JSONException {
    JSONArray rows = new JSONArray()
        .put(row("P", "PROCESSING", null, null, null))
        .put(row("C", "CONFIRMED", null, "Creada", "B9"))
        .put(row("K", "CONFIRMED", "BP2", "Enlazada", "B8"));

    InvoiceInboxVendorState.annotate(rows, ids -> {
      throw new AssertionError("no document should be read");
    });

    assertFalse(rows.getJSONObject(0).has("vendorState"));
    assertFalse(rows.getJSONObject(1).has("vendorState"));
    assertEquals("linked", rows.getJSONObject(2).getString("vendorState"));
  }

  @Test
  @DisplayName("a row with no extracted NAME and no partner is none, with no document read (a tax id alone is not enough: the cell shows \"Sin datos\")")
  void noReadWhenNothingToDecide() throws JSONException {
    JSONArray rows = new JSONArray().put(row("E", "ERROR", null, null, null)).put(row("B", "ERROR", null, "  ", ""))
        .put(row("T", "PENDING_REVIEW", null, null, "B123"));

    InvoiceInboxVendorState.annotate(rows, ids -> {
      throw new AssertionError("no document should be read");
    });

    assertEquals("none", rows.getJSONObject(0).getString("vendorState"));
    assertEquals("none", rows.getJSONObject(1).getString("vendorState"));
    assertEquals("none", rows.getJSONObject(2).getString("vendorState"));
  }

  @Test
  @DisplayName("the candidate count is flagged as capped when it reaches the matcher's limit, and not below it")
  void flagsACappedCandidateCount() throws JSONException {
    int limit = InboxDocument.VENDOR_CANDIDATE_LIMIT;
    JSONArray rows = new JSONArray().put(row("A", "READY", null, "Acme", null)).put(row("B", "READY", null, "Beta", null));
    Map<String, String> stored = Map.of("A", document("ambiguous", limit), "B", document("ambiguous", limit - 1));

    InvoiceInboxVendorState.annotate(rows, ids -> stored);

    assertEquals(limit, rows.getJSONObject(0).getInt("vendorCandidates"));
    assertTrue(rows.getJSONObject(0).getBoolean("vendorCandidatesCapped"));
    assertFalse(rows.getJSONObject(1).getBoolean("vendorCandidatesCapped"));
    assertEquals(10, limit);
  }

  @Test
  @DisplayName("a failure while reading the documents leaves the whole page unchanged, rows with a partner included")
  void aFailureLeavesThePageUnchanged() throws JSONException {
    JSONArray rows = new JSONArray().put(row("L", "READY", "BP1", "Acme", "B1")).put(row("N", "READY", null, "Nueva", "B2"));
    String before = rows.toString();

    try (MockedStatic<OBDal> dal = Mockito.mockStatic(OBDal.class)) {
      dal.when(OBDal::getInstance).thenThrow(new IllegalStateException("db down"));
      InvoiceInboxVendorState.enrich(rows);
    }

    assertEquals(before, rows.toString());
  }

  @Test
  @DisplayName("a JSON failure while writing a key is swallowed by enrich")
  void aJsonFailureIsSwallowed() throws JSONException {
    JSONObject linked = Mockito.spy(row("L", "READY", "BP1", "Acme", "B1"));
    Mockito.doThrow(new JSONException("boom")).when(linked).put(Mockito.eq("vendorState"), Mockito.any(Object.class));
    JSONArray rows = new JSONArray().put(linked);

    InvoiceInboxVendorState.enrich(rows);

    assertFalse(rows.getJSONObject(0).has("vendorState"));
  }

  @Test
  @DisplayName("a row whose document is not found is none; a null page is a no-op; the keys are declared")
  void edgeCases() throws JSONException {
    JSONArray rows = new JSONArray().put(row("M", "PENDING_REVIEW", null, "Acme", "B1"));
    InvoiceInboxVendorState.annotate(rows, ids -> Map.of());
    assertEquals("none", rows.getJSONObject(0).getString("vendorState"));
    InvoiceInboxVendorState.annotate(null, ids -> Map.of());
    assertTrue(InvoiceInboxVendorState.RESPONSE_KEYS.contains("vendorState"));
    assertTrue(InvoiceInboxVendorState.RESPONSE_KEYS.contains("vendorCandidates"));
    assertTrue(InvoiceInboxVendorState.RESPONSE_KEYS.contains("vendorCandidatesCapped"));
    assertTrue(new InvoiceInboxHeaderHandler().responseEnrichedFields().contains("vendorCandidates"));
  }
}
