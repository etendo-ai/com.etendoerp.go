/*
 *************************************************************************
 * The contents of this file are subject to the Etendo License
 * (the "License"), you may not use this file except in compliance
 * with the License.
 * You may obtain a copy of the License at
 * https://github.com/etendosoftware/etendo_core/blob/main/legal/Etendo_license.txt
 * Software distributed under the License is distributed on an
 * "AS IS" basis, WITHOUT WARRANTY OF ANY KIND, either express or
 * implied. See the License for the specific language governing rights
 * and limitations under the License.
 * All portions are Copyright (C) 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 *************************************************************************
 */
package com.etendoerp.go.schemaforge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.hibernate.Session;
import org.hibernate.query.NativeQuery;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;

/**
 * The "queued or reading" stage the invoice inbox list adds to a PROCESSING row (ETP-6615).
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxStage
 */
class InvoiceInboxStageTest {

  private static JSONObject row(String id, String status) throws Exception {
    return new JSONObject().put("id", id).put("status", status);
  }

  @Test
  @DisplayName("a page with no PROCESSING row never asks which ones are held")
  void noProcessingRowsNoLookup() throws Exception {
    JSONArray rows = new JSONArray().put(row("A", "PENDING_REVIEW")).put(row("B", "ERROR"));
    AtomicInteger calls = new AtomicInteger();

    InvoiceInboxStage.annotate(rows, ids -> {
      calls.incrementAndGet();
      return Set.of();
    });

    assertEquals(0, calls.get());
    assertFalse(rows.getJSONObject(0).has(InvoiceInboxStage.KEY_STAGE));
    assertFalse(rows.getJSONObject(1).has(InvoiceInboxStage.KEY_STAGE));
  }

  @Test
  @DisplayName("null and empty pages are left alone")
  void nullAndEmpty() throws Exception {
    InvoiceInboxStage.annotate(null, ids -> {
      throw new AssertionError("no lookup");
    });
    JSONArray empty = new JSONArray();
    InvoiceInboxStage.annotate(empty, ids -> {
      throw new AssertionError("no lookup");
    });
    assertEquals(0, empty.length());
  }

  @Test
  @DisplayName("a held PROCESSING row is reading, an unheld one queued; other statuses are untouched; one lookup")
  void readingQueuedAndUntouched() throws Exception {
    JSONArray rows = new JSONArray().put(row("A", "PROCESSING")).put(row("B", "PROCESSING"))
        .put(row("C", "PENDING_REVIEW")).put(row("D", "ERROR"));
    @SuppressWarnings("unchecked")
    java.util.function.Function<List<String>, Set<String>> lookup = mock(java.util.function.Function.class);
    when(lookup.apply(List.of("A", "B"))).thenReturn(Set.of("A"));

    InvoiceInboxStage.annotate(rows, lookup);

    assertEquals(InvoiceInboxStage.READING, rows.getJSONObject(0).getString("processingStage"));
    assertEquals(InvoiceInboxStage.QUEUED, rows.getJSONObject(1).getString("processingStage"));
    assertFalse(rows.getJSONObject(2).has("processingStage"));
    assertFalse(rows.getJSONObject(3).has("processingStage"));
    verify(lookup).apply(List.of("A", "B"));
  }

  @Test
  @DisplayName("a PROCESSING record without an id is not asked about and not annotated")
  void rowWithoutIdIsSkipped() throws Exception {
    JSONArray rows = new JSONArray().put(new JSONObject().put("status", "PROCESSING"));

    InvoiceInboxStage.annotate(rows, ids -> {
      throw new AssertionError("no lookup");
    });

    assertFalse(rows.getJSONObject(0).has(InvoiceInboxStage.KEY_STAGE));
  }

  @Test
  @DisplayName("the response key is declared to the projection validator")
  void declaredKey() {
    assertEquals(Set.of("processingStage"), InvoiceInboxStage.RESPONSE_KEYS);
  }

  @Test
  @DisplayName("enrich on a page without PROCESSING rows makes no database call")
  void enrichWithoutProcessingRowsDoesNotTouchTheDatabase() throws Exception {
    JSONArray rows = new JSONArray().put(row("A", "PENDING_REVIEW"));
    try (MockedStatic<OBDal> dalStatic = mockStatic(OBDal.class)) {
      InvoiceInboxStage.enrich(rows);

      dalStatic.verifyNoInteractions();
    }
    assertFalse(rows.getJSONObject(0).has(InvoiceInboxStage.KEY_STAGE));
  }

  @Test
  @DisplayName("enrich reads the leases of the PROCESSING ids in one query limited to the caller's clients")
  void enrichQueriesOnlyTheCallersClients() throws Exception {
    JSONArray rows = new JSONArray().put(row("A", "PROCESSING")).put(row("B", "PROCESSING"))
        .put(row("C", "DISCARDED"));
    OBDal dal = mock(OBDal.class);
    Session session = mock(Session.class);
    @SuppressWarnings("unchecked")
    NativeQuery<Object> query = mock(NativeQuery.class);
    OBContext obContext = mock(OBContext.class);
    String[] clients = { "CLIENT1", "0" };
    when(obContext.getReadableClients()).thenReturn(clients);
    when(dal.getSession()).thenReturn(session);
    when(session.createNativeQuery(anyString())).thenReturn((NativeQuery) query);
    when(query.setParameterList(anyString(), org.mockito.ArgumentMatchers.<java.util.Collection<?>>any()))
        .thenReturn(query);
    when(query.setParameterList(anyString(), org.mockito.ArgumentMatchers.<Object[]>any()))
        .thenReturn(query);
    when(query.list()).thenReturn(List.of("A"));

    try (MockedStatic<OBDal> dalStatic = mockStatic(OBDal.class);
        MockedStatic<OBContext> ctx = mockStatic(OBContext.class)) {
      dalStatic.when(OBDal::getInstance).thenReturn(dal);
      ctx.when(OBContext::getOBContext).thenReturn(obContext);

      InvoiceInboxStage.enrich(rows);
    }

    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    verify(session).createNativeQuery(sql.capture());
    assertTrue(sql.getValue().contains("ad_client_id IN (:clients)"), sql.getValue());
    assertTrue(sql.getValue().contains("status = 'PROCESSING'"), sql.getValue());
    assertTrue(sql.getValue().contains("processing_lease > now()"), sql.getValue());
    verify(query).setParameterList(eq("ids"), org.mockito.ArgumentMatchers.<java.util.Collection<?>>any());
    verify(query).setParameterList(eq("clients"), org.mockito.ArgumentMatchers.<Object[]>any());
    assertEquals(InvoiceInboxStage.READING, rows.getJSONObject(0).getString("processingStage"));
    assertEquals(InvoiceInboxStage.QUEUED, rows.getJSONObject(1).getString("processingStage"));
    assertFalse(rows.getJSONObject(2).has("processingStage"));
  }

  @Test
  @DisplayName("enrich never throws: a failing lookup leaves the page as it came")
  void enrichSwallowsAFailure() throws Exception {
    JSONArray rows = new JSONArray().put(row("A", "PROCESSING"));
    try (MockedStatic<OBDal> dalStatic = mockStatic(OBDal.class)) {
      dalStatic.when(OBDal::getInstance).thenThrow(new IllegalStateException("db down"));

      InvoiceInboxStage.enrich(rows);
    }
    assertFalse(rows.getJSONObject(0).has(InvoiceInboxStage.KEY_STAGE));
  }
}
