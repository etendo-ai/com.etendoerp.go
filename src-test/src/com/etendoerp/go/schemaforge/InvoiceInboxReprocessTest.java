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

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The reprocess endpoint of the invoice inbox (ETP-6361): which request it serves, how the ids are
 * read, the marker that tells the worker a pass is a reprocess, the reason of each skip and the
 * whole-request refusals. The requeue SQL runs against the database and is covered by the live
 * verification; the pure parts are here.
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxReprocess
 */
class InvoiceInboxReprocessTest {

  @Test
  @DisplayName("it serves POST /invoice-inbox/reprocess and nothing else")
  void routing() {
    assertTrue(InvoiceInboxReprocess.serves("invoice-inbox", "reprocess", "POST"));
    assertFalse(InvoiceInboxReprocess.serves("invoice-inbox", "reprocess", "GET"));
    assertFalse(InvoiceInboxReprocess.serves("invoice-inbox", "upload", "POST"));
    assertFalse(InvoiceInboxReprocess.serves("purchase-invoice", "reprocess", "POST"));
  }

  @Test
  @DisplayName("the ids are read in request order, trimmed and without repeats")
  void idsAreDistinctAndOrdered() {
    assertEquals(List.of("A", "B", "C"),
        InvoiceInboxReprocess.parseIds("{\"ids\":[\"A\",\" B \",\"A\",\"C\",\"B\"]}"));
  }

  @Test
  @DisplayName("a body that is not the contract's has no ids")
  void badBodies() {
    assertTrue(InvoiceInboxReprocess.parseIds(null).isEmpty());
    assertTrue(InvoiceInboxReprocess.parseIds("").isEmpty());
    assertTrue(InvoiceInboxReprocess.parseIds("not json").isEmpty());
    assertTrue(InvoiceInboxReprocess.parseIds("[\"A\"]").isEmpty());
    assertTrue(InvoiceInboxReprocess.parseIds("{}").isEmpty());
    assertTrue(InvoiceInboxReprocess.parseIds("{\"ids\":\"A\"}").isEmpty());
    assertTrue(InvoiceInboxReprocess.parseIds("{\"ids\":[1,2]}").isEmpty());
    assertTrue(InvoiceInboxReprocess.parseIds("{\"ids\":[\"A\",\"\"]}").isEmpty());
    assertTrue(InvoiceInboxReprocess.parseIds("{\"ids\":[\"A\",null]}").isEmpty());
    assertTrue(InvoiceInboxReprocess.parseIds("{\"ids\":[]}").isEmpty());
  }

  @Test
  @DisplayName("an empty list, no body or a malformed one are refused as invalid_request")
  void invalidRequests() throws Exception {
    for (String body : new String[] { null, "", "{}", "{\"ids\":[]}", "{\"ids\":[7]}", "[" }) {
      NeoResponse response = InvoiceInboxReprocess.reprocess(body);

      assertEquals(400, response.getHttpStatus(), String.valueOf(body));
      assertEquals(InvoiceInboxReprocess.CODE_INVALID_REQUEST,
          response.getBody().getJSONObject("error").getString("code"));
    }
  }

  @Test
  @DisplayName("more than twenty distinct ids are refused as a whole with the count and the maximum")
  void tooManyDocuments() throws Exception {
    StringBuilder ids = new StringBuilder();
    for (int i = 0; i < 21; i++) {
      ids.append(i == 0 ? "" : ",").append("\"ID").append(i).append('"');
    }

    NeoResponse response = InvoiceInboxReprocess.reprocess("{\"ids\":[" + ids + "]}");

    assertEquals(400, response.getHttpStatus());
    org.codehaus.jettison.json.JSONObject error = response.getBody().getJSONObject("error");
    assertEquals(InvoiceInboxReprocess.CODE_TOO_MANY, error.getString("code"));
    assertTrue(error.getString("message").contains("20"), error.getString("message"));
    assertTrue(error.getString("message").contains("21"), error.getString("message"));
    assertEquals(20, InvoiceInboxReprocess.MAX_DOCUMENTS);
  }

  @Test
  @DisplayName("repeated ids count once towards the limit")
  void repeatsDoNotCountTwice() {
    StringBuilder ids = new StringBuilder();
    for (int i = 0; i < 40; i++) {
      ids.append(i == 0 ? "" : ",").append("\"SAME\"");
    }

    assertEquals(List.of("SAME"), InvoiceInboxReprocess.parseIds("{\"ids\":[" + ids + "]}"));
  }

  @Test
  @DisplayName("the marker is recognized, and nothing else is taken for it")
  void theMarker() {
    assertTrue(InvoiceInboxReprocess.isMarker(InvoiceInboxReprocess.MARKER));
    assertFalse(InvoiceInboxReprocess.isMarker(null));
    assertFalse(InvoiceInboxReprocess.isMarker(""));
    assertFalse(InvoiceInboxReprocess.isMarker("free text"));
    assertFalse(InvoiceInboxReprocess.isMarker(
        "{\"v\":1,\"code\":\"completion_error\",\"params\":{},\"text\":\"x\"}"));
  }

  @Test
  @DisplayName("the marker is a valid stored failure detail that fits the column")
  void theMarkerFitsTheColumn() {
    assertTrue(InvoiceInboxFailureDetail.parse(InvoiceInboxReprocess.MARKER).isPresent());
    assertTrue(InvoiceInboxReprocess.MARKER.length() < InvoiceInboxFailureDetail.MAX_STORED);
  }

  @Test
  @DisplayName("each state that cannot be reprocessed has its reason")
  void reasons() {
    assertEquals("confirmed", InvoiceInboxReprocess.reasonFor("CONFIRMED"));
    assertEquals("discarded", InvoiceInboxReprocess.reasonFor("DISCARDED"));
    assertEquals("processing", InvoiceInboxReprocess.reasonFor("PROCESSING"));
  }
}
