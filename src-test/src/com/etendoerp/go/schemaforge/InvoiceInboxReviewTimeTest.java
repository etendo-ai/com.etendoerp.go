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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import javax.servlet.http.HttpServletRequest;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.hibernate.Session;
import org.hibernate.query.NativeQuery;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.erpCommon.utility.OBMessageUtils;

import com.etendoerp.go.schemaforge.util.NeoAccessHelper;

/**
 * The review-time endpoint of the invoice inbox (ETP-6615): which request it serves, the refusals in
 * their order (flag, window access, body), how a body is read (1-50 entries, whole non-negative
 * milliseconds, a known source, 16 KB), how repeated ids are summed per source BEFORE the caps, the
 * outcome of each document and the single commit. The native statement itself runs against the
 * database in {@code InvoiceInboxReviewTimeIntegrationTest}; here the statement is a seam.
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxReviewTime
 */
class InvoiceInboxReviewTimeTest {

  private static final String ORG = "ORG-1";
  private static final String[] CLIENTS = { "C1", "0" };
  private static final String ID_A = "A".repeat(32);
  private static final String ID_B = "B".repeat(32);
  private static final String ID_C = "C".repeat(32);
  private static final String ID_D = "D".repeat(32);
  private static final String ID_E = "E".repeat(32);
  private static final String ID_F = "F".repeat(32);

  private MockedStatic<OBDal> dalStatic;
  private MockedStatic<OBContext> contextStatic;
  private MockedStatic<OBMessageUtils> messages;
  private MockedStatic<InvoiceInboxFlag> flag;
  private MockedStatic<NeoAccessHelper> access;
  private MockedStatic<InvoiceInboxTiming> timing;
  private OBDal dal;

  /** {status, org} of every row the fake database holds, by id. */
  private final Map<String, Object[]> rows = new HashMap<>();
  /** Ids of rows with a NULL REVIEW_SECONDS (never measured). */
  private final Set<String> unmeasured = new HashSet<>();
  /** Seconds each applied document received, by id. */
  private final Map<String, BigDecimal> added = new HashMap<>();
  /** The id the next uniqueResult answers for. */
  private final AtomicReference<String> queried = new AtomicReference<>();

  @BeforeEach
  @SuppressWarnings({ "unchecked", "rawtypes" })
  void setUp() {
    dal = mock(OBDal.class);
    dalStatic = mockStatic(OBDal.class);
    dalStatic.when(OBDal::getInstance).thenReturn(dal);
    Session session = mock(Session.class);
    when(dal.getSession()).thenReturn(session);
    NativeQuery query = mock(NativeQuery.class);
    when(session.createNativeQuery(anyString())).thenReturn(query);
    when(query.setParameter(eq("id"), any())).thenAnswer(inv -> {
      queried.set(inv.getArgument(1));
      return query;
    });
    when(query.setParameterList(anyString(), any(Object[].class))).thenReturn(query);
    when(query.uniqueResult()).thenAnswer(inv -> rows.get(queried.get()));

    OBContext context = mock(OBContext.class);
    when(context.getReadableClients()).thenReturn(CLIENTS);
    when(context.getWritableOrganizations()).thenReturn(Set.of(ORG));
    contextStatic = mockStatic(OBContext.class);
    contextStatic.when(OBContext::getOBContext).thenReturn(context);
    messages = mockStatic(OBMessageUtils.class);
    flag = mockStatic(InvoiceInboxFlag.class);
    access = mockStatic(NeoAccessHelper.class);

    // The real constants and helpers; only the native statement is the seam.
    timing = mockStatic(InvoiceInboxTiming.class, org.mockito.Mockito.CALLS_REAL_METHODS);
    timing.when(() -> InvoiceInboxTiming.addReview(anyString(), any(), any())).thenAnswer(inv -> {
      String id = inv.getArgument(0);
      Object[] row = rows.get(id);
      boolean open = row != null && Set.of("PROCESSING", "PENDING_REVIEW", "READY", "ERROR")
          .contains(row[0]) && !unmeasured.contains(id);
      if (open) {
        added.merge(id, inv.getArgument(2), BigDecimal::add);
      }
      return open ? 1 : 0;
    });
    // the stubbing call above is itself recorded as an invocation
    timing.clearInvocations();
  }

  @AfterEach
  void tearDown() {
    timing.close();
    access.close();
    flag.close();
    messages.close();
    contextStatic.close();
    dalStatic.close();
  }

  private void row(String id, String status) {
    rows.put(id, new Object[] { status, ORG });
  }

  private static String body(Object... idMsSource) {
    StringBuilder entries = new StringBuilder();
    for (int i = 0; i < idMsSource.length; i += 3) {
      entries.append(i == 0 ? "" : ",").append("{\"id\":\"").append(idMsSource[i])
          .append("\",\"ms\":").append(idMsSource[i + 1]).append(",\"source\":\"")
          .append(idMsSource[i + 2]).append("\"}");
    }
    return "{\"entries\":[" + entries + "]}";
  }

  private static void assertRefusal(NeoResponse response, int status, String code)
      throws Exception {
    assertEquals(status, response.getHttpStatus());
    assertEquals(code, response.getBody().getJSONObject("error").getString("code"));
  }

  private static JSONObject result(NeoResponse response, int index) throws Exception {
    return response.getBody().getJSONArray("results").getJSONObject(index);
  }

  // ---------------------------------------------------------------- routing

  @Test
  @DisplayName("it serves POST /invoice-inbox/review-time and nothing else")
  void routing() {
    assertTrue(InvoiceInboxReviewTime.serves("invoice-inbox", "review-time", "POST"));
    assertFalse(InvoiceInboxReviewTime.serves("invoice-inbox", "review-time", "GET"));
    assertFalse(InvoiceInboxReviewTime.serves("invoice-inbox", "reprocess", "POST"));
    assertFalse(InvoiceInboxReviewTime.serves("invoice-inbox", "header", "POST"));
    assertFalse(InvoiceInboxReviewTime.serves("purchase-invoice", "review-time", "POST"));
  }

  // ---------------------------------------------------------------- the refusals, in order

  @Test
  @DisplayName("flag off: 403 feature_disabled, with no access check, no body read and no write")
  void flagOffRefusesBeforeAnything() throws Exception {
    flag.when(InvoiceInboxFlag::isEnabled).thenReturn(false);
    HttpServletRequest request = mock(HttpServletRequest.class);

    NeoResponse response = InvoiceInboxReviewTime.handle(request);

    assertRefusal(response, 403, "feature_disabled");
    access.verifyNoInteractions();
    verify(request, never()).getReader();
    timing.verify(() -> InvoiceInboxTiming.addReview(any(), any(), any()), never());
  }

  @Test
  @DisplayName("flag on but no window access: 403 access_denied before the body is read")
  void noWindowAccessRefusesBeforeTheBody() throws Exception {
    flag.when(InvoiceInboxFlag::isEnabled).thenReturn(true);
    access.when(() -> NeoAccessHelper.hasWindowAccess(InvoiceInboxUploadEndpoint.WINDOW_ID, "POST"))
        .thenReturn(false);
    HttpServletRequest request = mock(HttpServletRequest.class);

    NeoResponse response = InvoiceInboxReviewTime.handle(request);

    assertRefusal(response, 403, "access_denied");
    verify(request, never()).getReader();
    timing.verify(() -> InvoiceInboxTiming.addReview(any(), any(), any()), never());
  }

  private HttpServletRequest allowedRequest(Reader reader) throws Exception {
    flag.when(InvoiceInboxFlag::isEnabled).thenReturn(true);
    access.when(() -> NeoAccessHelper.hasWindowAccess(InvoiceInboxUploadEndpoint.WINDOW_ID, "POST"))
        .thenReturn(true);
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getReader()).thenReturn(new BufferedReader(reader));
    return request;
  }

  @Test
  @DisplayName("an allowed request applies its body: 200 with the per-document results")
  void anAllowedRequestIsApplied() throws Exception {
    row(ID_A, "PENDING_REVIEW");
    HttpServletRequest request = allowedRequest(new StringReader(body(ID_A, 41230, "panel")));

    NeoResponse response = InvoiceInboxReviewTime.handle(request);

    assertEquals(200, response.getHttpStatus());
    assertEquals(1, response.getBody().getInt("applied"));
    assertEquals(0, response.getBody().getInt("ignored"));
    assertEquals("applied", result(response, 0).getString("outcome"));
    assertEquals(0, new BigDecimal("41.230").compareTo(added.get(ID_A)));
  }

  @Test
  @DisplayName("a body over 16 KB is refused 400 invalid_request and the reader stops early")
  void anOversizedBodyIsRefused() throws Exception {
    // An endless source: a reader that did not stop at the limit would never return.
    Reader endless = new Reader() {
      @Override
      public int read(char[] buffer, int offset, int length) {
        java.util.Arrays.fill(buffer, offset, offset + length, ' ');
        return length;
      }

      @Override
      public void close() {
        // nothing to release: the reader holds no resource
      }
    };
    HttpServletRequest request = allowedRequest(endless);

    NeoResponse response = InvoiceInboxReviewTime.handle(request);

    assertRefusal(response, 400, "invalid_request");
    timing.verify(() -> InvoiceInboxTiming.addReview(any(), any(), any()), never());
  }

  @Test
  @DisplayName("a body that cannot be read is refused 400 invalid_request")
  void anUnreadableBodyIsRefused() throws Exception {
    flag.when(InvoiceInboxFlag::isEnabled).thenReturn(true);
    access.when(() -> NeoAccessHelper.hasWindowAccess(InvoiceInboxUploadEndpoint.WINDOW_ID, "POST"))
        .thenReturn(true);
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getReader()).thenThrow(new IOException("closed"));

    assertRefusal(InvoiceInboxReviewTime.handle(request), 400, "invalid_request");
  }

  // ---------------------------------------------------------------- the body

  @Test
  @DisplayName("between 1 and 50 entries are accepted; none, or 51, is the contract's refusal")
  void entryCountLimits() throws Exception {
    StringBuilder fifty = new StringBuilder();
    StringBuilder fiftyOne = new StringBuilder();
    for (int i = 0; i < 51; i++) {
      String id = String.format("%032x", i + 1);
      String entry = (i == 0 ? "" : ",") + "{\"id\":\"" + id + "\",\"ms\":1,\"source\":\"panel\"}";
      fiftyOne.append(entry);
      if (i < 50) {
        fifty.append(entry);
      }
    }

    assertEquals(50, InvoiceInboxReviewTime.parse("{\"entries\":[" + fifty + "]}").size());
    assertTrue(InvoiceInboxReviewTime.parse("{\"entries\":[" + fiftyOne + "]}").isEmpty());
    assertTrue(InvoiceInboxReviewTime.parse("{\"entries\":[]}").isEmpty());
    assertEquals(50, InvoiceInboxReviewTime.MAX_ENTRIES);
    assertRefusal(InvoiceInboxReviewTime.apply("{\"entries\":[]}"), 400, "invalid_request");
  }

  @Test
  @DisplayName("a body that is not the contract's has no reports")
  void badBodies() {
    for (String text : new String[] { null, "", "   ", "not json", "[]", "{}", "{\"entries\":{}}",
        "{\"entries\":\"x\"}", "{\"entries\":[1]}", "{\"entries\":[null]}", "{\"entries\":[[]]}" }) {
      assertTrue(InvoiceInboxReviewTime.parse(text).isEmpty(), String.valueOf(text));
    }
  }

  @Test
  @DisplayName("each entry needs a 32-hex id, a finite whole ms of at least 0 and panel or upload")
  void entryValidation() {
    String[] bad = {
        "{\"ms\":1,\"source\":\"panel\"}",
        "{\"id\":\"" + ID_A + "\",\"source\":\"panel\"}",
        "{\"id\":\"" + ID_A + "\",\"ms\":1}",
        "{\"id\":\"SHORT\",\"ms\":1,\"source\":\"panel\"}",
        "{\"id\":\"" + "G".repeat(32) + "\",\"ms\":1,\"source\":\"panel\"}",
        "{\"id\":\"" + ID_A + "0\",\"ms\":1,\"source\":\"panel\"}",
        "{\"id\":7,\"ms\":1,\"source\":\"panel\"}",
        "{\"id\":\"" + ID_A + "\",\"ms\":-1,\"source\":\"panel\"}",
        "{\"id\":\"" + ID_A + "\",\"ms\":1.5,\"source\":\"panel\"}",
        "{\"id\":\"" + ID_A + "\",\"ms\":\"5\",\"source\":\"panel\"}",
        "{\"id\":\"" + ID_A + "\",\"ms\":null,\"source\":\"panel\"}",
        "{\"id\":\"" + ID_A + "\",\"ms\":true,\"source\":\"panel\"}",
        "{\"id\":\"" + ID_A + "\",\"ms\":1,\"source\":\"other\"}",
        "{\"id\":\"" + ID_A + "\",\"ms\":1,\"source\":\"PANEL\"}",
        "{\"id\":\"" + ID_A + "\",\"ms\":1,\"source\":5}" };
    for (String entry : bad) {
      assertTrue(InvoiceInboxReviewTime.parse("{\"entries\":[" + entry + "]}").isEmpty(), entry);
    }
    // one bad entry refuses the whole request, even among good ones
    assertTrue(InvoiceInboxReviewTime.parse("{\"entries\":[{\"id\":\"" + ID_A
        + "\",\"ms\":1,\"source\":\"panel\"}," + bad[7] + "]}").isEmpty());
    // a lowercase id, zero ms and both sources are fine
    assertFalse(InvoiceInboxReviewTime.parse(body("a".repeat(32), 0, "panel")).isEmpty());
    assertFalse(InvoiceInboxReviewTime.parse(body(ID_A, 0, "upload")).isEmpty());
  }

  @Test
  @DisplayName("an absurd ms (9e9, 1e300) is clamped to its source's cap, never refused and never an overflow")
  void absurdValuesAreClamped() {
    Map<String, InvoiceInboxReviewTime.Report> panel = InvoiceInboxReviewTime.parse(
        body(ID_A, "9000000000", "panel"));
    Map<String, InvoiceInboxReviewTime.Report> upload = InvoiceInboxReviewTime.parse(
        body(ID_A, "9000000000", "upload"));
    Map<String, InvoiceInboxReviewTime.Report> huge = InvoiceInboxReviewTime.parse(
        body(ID_A, "1e300", "panel"));

    assertEquals(0, new BigDecimal("300").compareTo(panel.get(ID_A).seconds()));
    assertEquals(0, new BigDecimal("600").compareTo(upload.get(ID_A).seconds()));
    assertNotNull(huge);
    assertEquals(0, new BigDecimal("300").compareTo(huge.get(ID_A).seconds()));
  }

  @Test
  @DisplayName("the caps are 300000 ms per panel report and 600000 ms per upload share")
  void theCaps() {
    assertEquals(300_000L, InvoiceInboxReviewTime.MAX_PANEL_MS);
    assertEquals(600_000L, InvoiceInboxReviewTime.MAX_UPLOAD_MS);

    Map<String, InvoiceInboxReviewTime.Report> reports = InvoiceInboxReviewTime.parse(
        body(ID_A, 299_999, "panel", ID_B, 300_000, "panel", ID_C, 300_001, "panel",
            ID_D, 599_999, "upload", ID_E, 600_001, "upload"));

    assertEquals(0, new BigDecimal("299.999").compareTo(reports.get(ID_A).seconds()));
    assertEquals(0, new BigDecimal("300").compareTo(reports.get(ID_B).seconds()));
    assertEquals(0, new BigDecimal("300").compareTo(reports.get(ID_C).seconds()));
    assertEquals(0, new BigDecimal("599.999").compareTo(reports.get(ID_D).seconds()));
    assertEquals(0, new BigDecimal("600").compareTo(reports.get(ID_E).seconds()));
  }

  @Test
  @DisplayName("an id repeated in the body is summed per source BEFORE the cap, not capped entry by entry")
  void duplicatesAreSummedBeforeTheCap() {
    Map<String, InvoiceInboxReviewTime.Report> reports = InvoiceInboxReviewTime.parse(
        body(ID_A, 200_000, "panel", ID_A, 200_000, "panel", ID_A, 400_000, "upload",
            ID_A, 400_000, "upload", ID_B, 100_000, "panel", ID_B, 50_000, "upload",
            ID_B, 25_000, "panel"));

    assertEquals(2, reports.size());
    assertEquals(List.of(ID_A, ID_B), new ArrayList<>(reports.keySet()), "request order");
    assertEquals(400_000L, reports.get(ID_A).panelMs());
    assertEquals(800_000L, reports.get(ID_A).uploadMs());
    // 400 s of panel is capped to 300 s, 800 s of upload to 600 s, and the two sources add up
    assertEquals(0, new BigDecimal("900").compareTo(reports.get(ID_A).seconds()));
    // the caps do not leak between sources: 125 s of panel and 50 s of upload are both below
    assertEquals(0, new BigDecimal("175").compareTo(reports.get(ID_B).seconds()));
  }

  @Test
  @DisplayName("a duplicated id is one result and one write")
  void aDuplicatedIdIsOneResultAndOneWrite() throws Exception {
    row(ID_A, "PENDING_REVIEW");

    NeoResponse response = InvoiceInboxReviewTime.apply(
        body(ID_A, 1000, "panel", ID_A, 2000, "panel"));

    assertEquals(200, response.getHttpStatus());
    assertEquals(1, response.getBody().getJSONArray("results").length());
    timing.verify(() -> InvoiceInboxTiming.addReview(eq(ID_A), any(), any()), times(1));
    assertEquals(0, new BigDecimal("3").compareTo(added.get(ID_A)));
  }

  // ---------------------------------------------------------------- the outcomes

  @Test
  @DisplayName("each document answers applied or ignored with its reason, in request order, in one commit")
  void perDocumentOutcomes() throws Exception {
    row(ID_A, "PROCESSING");
    row(ID_B, "CONFIRMED");
    row(ID_C, "DISCARDED");
    // ID_D is not in the database (or not in a readable client)
    rows.put(ID_E, new Object[] { "PENDING_REVIEW", "OTHER-ORG" });
    row(ID_F, "READY");
    unmeasured.add(ID_F);

    NeoResponse response = InvoiceInboxReviewTime.apply(body(ID_A, 1000, "upload",
        ID_B, 1000, "panel", ID_C, 1000, "panel", ID_D, 1000, "panel", ID_E, 1000, "panel",
        ID_F, 1000, "panel"));

    assertEquals(200, response.getHttpStatus());
    JSONObject body = response.getBody();
    assertEquals(1, body.getInt("applied"));
    assertEquals(5, body.getInt("ignored"));
    JSONArray results = body.getJSONArray("results");
    assertEquals(6, results.length());
    String[] ids = { ID_A, ID_B, ID_C, ID_D, ID_E, ID_F };
    String[] outcomes = { "applied", "ignored", "ignored", "ignored", "ignored", "ignored" };
    String[] reasons = { null, "confirmed", "discarded", "not_found", "org_not_allowed",
        "not_measured" };
    for (int i = 0; i < ids.length; i++) {
      JSONObject one = results.getJSONObject(i);
      assertEquals(ids[i], one.getString("id"));
      assertEquals(outcomes[i], one.getString("outcome"));
      assertEquals(reasons[i], one.optString("reason", null), ids[i]);
    }
    assertTrue(added.containsKey(ID_A), "PROCESSING takes review time");
    assertEquals(1, added.size(), "nothing else was written");
    verify(dal, times(1)).commitAndClose();
    verify(dal, never()).rollbackAndClose();
  }

  @Test
  @DisplayName("a row that is not visible or not writable is never written: no statement is issued for it")
  void unreachableRowsAreNotWritten() {
    rows.put(ID_E, new Object[] { "PENDING_REVIEW", "0" });

    InvoiceInboxReviewTime.apply(body(ID_D, 1000, "panel", ID_E, 1000, "panel"));

    timing.verify(() -> InvoiceInboxTiming.addReview(any(), any(), any()), never());
  }

  @Test
  @DisplayName("a document that moved to CONFIRMED between the read and the write is judged by its state now")
  void aRaceIsJudgedByTheStateNow() throws Exception {
    // first read: PENDING_REVIEW; the write finds it confirmed; the re-read says so
    rows.put(ID_A, new Object[] { "PENDING_REVIEW", ORG });
    timing.when(() -> InvoiceInboxTiming.addReview(eq(ID_A), any(), any())).thenAnswer(inv -> {
      rows.put(ID_A, new Object[] { "CONFIRMED", ORG });
      return 0;
    });

    NeoResponse response = InvoiceInboxReviewTime.apply(body(ID_A, 1000, "panel"));

    assertEquals("confirmed", result(response, 0).getString("reason"));
    assertEquals(0, response.getBody().getInt("applied"));
  }

  @Test
  @DisplayName("a failure while writing rolls the transaction back and propagates")
  void aFailureRollsBack() {
    row(ID_A, "PENDING_REVIEW");
    timing.when(() -> InvoiceInboxTiming.addReview(any(), any(), any()))
        .thenThrow(new IllegalStateException("db down"));

    assertThrows(IllegalStateException.class,
        () -> InvoiceInboxReviewTime.apply(body(ID_A, 1000, "panel")));

    verify(dal).rollbackAndClose();
    verify(dal, never()).commitAndClose();
  }

  @Test
  @DisplayName("the seconds written are the entry's ms to the millisecond, readable clients passed to the write")
  void theWriteCarriesTheSecondsAndTheClients() {
    row(ID_A, "PENDING_REVIEW");

    InvoiceInboxReviewTime.apply(body(ID_A, 41230, "panel"));

    ArgumentCaptor<BigDecimal> seconds = ArgumentCaptor.forClass(BigDecimal.class);
    timing.verify(() -> InvoiceInboxTiming.addReview(eq(ID_A), eq(CLIENTS), seconds.capture()));
    assertEquals(0, new BigDecimal("41.230").compareTo(seconds.getValue()));
  }

  @Test
  @DisplayName("the reason of a row that cannot take time: confirmed, discarded, else not measured")
  void reasons() {
    assertEquals("confirmed", InvoiceInboxReviewTime.reasonFor(new Object[] { "CONFIRMED", ORG }));
    assertEquals("discarded", InvoiceInboxReviewTime.reasonFor(new Object[] { "DISCARDED", ORG }));
    assertEquals("not_measured", InvoiceInboxReviewTime.reasonFor(new Object[] { "READY", ORG }));
    assertEquals("not_measured",
        InvoiceInboxReviewTime.reasonFor(new Object[] { "PROCESSING", ORG }));
  }
}
