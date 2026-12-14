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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.math.BigDecimal;
import java.util.UUID;

import org.codehaus.jettison.json.JSONObject;
import org.hibernate.query.NativeQuery;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.openbravo.base.provider.OBProvider;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.common.enterprise.Organization;
import org.openbravo.test.base.OBBaseTest;
import org.openbravo.test.base.TestConstants;

import com.etendoerp.go.schemaforge.data.IncomingDocument;

/**
 * Real-database specs of what the "reprocess with AI" claim does to the processing-time clock of an
 * inbox row (ETP-6615): the claim restarts {@code EXTRACTION_STARTED} on the database clock and keeps
 * {@code EXTRACTION_SECONDS} and {@code REVIEW_SECONDS}, so the passes of one document add up; a row
 * that is not reprocessable is not touched; a row created before the columns (NULL) stays "not
 * measured". The pure parts of the endpoint are in {@code InvoiceInboxReprocessTest}; a mock cannot
 * show the effect of the {@code UPDATE}.
 *
 * <p>The worker is not started: {@link InvoiceInboxProcessor#submit} is replaced by a recorder. The
 * claim commits, so the fixtures are committed too: each file name carries a per-run marker and
 * {@link #deleteCommittedFixtures()} removes the rows.</p>
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxReprocess
 */
public class InvoiceInboxReprocessIntegrationTest extends OBBaseTest {

  private static final String CLIENT_ID = TestConstants.Clients.FB_GRP;
  private static final String ORG_ID = TestConstants.Orgs.ESP;
  private static final String ID_PARAM = "id";
  private static final String BY_ID = " FROM etgo_incoming_document"
      + " WHERE etgo_incoming_document_id = :id";
  private static final int MAX_ATTEMPTS = 3;

  private final String marker = "etgo-reproc-it-" + UUID.randomUUID().toString().substring(0, 8) + "-";
  private int counter;
  private MockedStatic<InvoiceInboxProcessor> processor;

  @Before
  public void prepareContext() {
    OBContext.clearAdminModeStack();
    login();
    processor = Mockito.mockStatic(InvoiceInboxProcessor.class);
  }

  @After
  public void cleanUp() {
    try {
      processor.close();
      deleteCommittedFixtures();
    } finally {
      OBDal.getInstance().rollbackAndClose();
      OBContext.setOBContext((OBContext) null);
    }
  }

  // ---------------------------------------------------------------- the claim

  @Test
  public void aClaimRestartsTheClockAndKeepsTheExtractionAndReviewTimeOfTheRow() throws Exception {
    String id = row("ERROR", "12.5", "30", null);

    JSONObject answer = reprocess(id);

    assertEquals("queued", answer.getJSONArray("results").getJSONObject(0).getString("outcome"));
    assertEquals("PROCESSING", text("SELECT status" + BY_ID, id));
    assertEquals("the pass restarted on the database clock", 1L, number("SELECT count(*)" + BY_ID
        + " AND extraction_started IS NOT NULL AND extraction_started <= now()"
        + " AND extraction_started > now() - interval '5 minutes'", id));
    assertEquals("the previous passes are kept", 0, new BigDecimal("12.5")
        .compareTo(decimal("extraction_seconds", id)));
    assertEquals("the person's time is kept", 0, new BigDecimal("30")
        .compareTo(decimal("review_seconds", id)));
    assertNull("the total is written once, at the confirmation", text(
        "SELECT processing_seconds" + BY_ID, id));
    processor.verify(() -> InvoiceInboxProcessor.submit(id), Mockito.times(1));
  }

  @Test
  public void aReprocessAfterASuccessfulReadAddsAnotherPassToThePrevious() throws Exception {
    String id = row("PENDING_REVIEW", "8", "20", null);

    reprocess(id);
    // the second pass ends as the worker would end a failure
    new InvoiceInboxWorkStore().fail(id, "UNREADABLE");
    login();

    BigDecimal total = decimal("extraction_seconds", id);
    assertTrue("8 s of the first pass + the (short) second one: " + total,
        total.compareTo(new BigDecimal("8")) >= 0 && total.compareTo(new BigDecimal("60")) < 0);
    assertNull("the second pass ended", text("SELECT extraction_started" + BY_ID, id));
    assertEquals("ERROR", text("SELECT status" + BY_ID, id));

    // and a third pass (the user retries the failed one) keeps every previous second
    BigDecimal afterTwo = total;
    reprocess(id);
    assertEquals(0, afterTwo.compareTo(decimal("extraction_seconds", id)));
    assertNotNull(text("SELECT extraction_started" + BY_ID, id));
    assertEquals(0, new BigDecimal("20").compareTo(decimal("review_seconds", id)));
  }

  @Test
  public void aLegacyRowWithNullColumnsGetsAStartButStaysNotMeasured() throws Exception {
    String id = row("ERROR", null, null, null);

    reprocess(id);

    assertEquals("PROCESSING", text("SELECT status" + BY_ID, id));
    assertNotNull("the clock runs", text("SELECT extraction_started" + BY_ID, id));
    assertNull("but a NULL total stays NULL, never 0", text("SELECT extraction_seconds" + BY_ID, id));
    assertNull(text("SELECT review_seconds" + BY_ID, id));
    // and the end of that pass keeps it NULL
    new InvoiceInboxWorkStore().fail(id, "UNREADABLE");
    login();
    assertNull(text("SELECT extraction_seconds" + BY_ID, id));
  }

  // ---------------------------------------------------------------- the rows it must not touch

  @Test
  public void aRowStillProcessingKeepsItsRunningPassUntouched() throws Exception {
    String id = row("PROCESSING", "3", "4", "100 seconds");
    String started = text("SELECT CAST(extraction_started AS text)" + BY_ID, id);

    JSONObject answer = reprocess(id);

    assertEquals("skipped", answer.getJSONArray("results").getJSONObject(0).getString("outcome"));
    assertEquals("processing", answer.getJSONArray("results").getJSONObject(0).getString("reason"));
    assertEquals("passes never overlap: the running start is the original one", started,
        text("SELECT CAST(extraction_started AS text)" + BY_ID, id));
    assertEquals(0, new BigDecimal("3").compareTo(decimal("extraction_seconds", id)));
    processor.verify(() -> InvoiceInboxProcessor.submit(Mockito.anyString()), Mockito.never());
  }

  @Test
  public void aConfirmedOrDiscardedRowIsNotClaimedAndGetsNoClock() throws Exception {
    String confirmed = row("CONFIRMED", "3", "4", null);
    String discarded = row("DISCARDED", "3", "4", null);

    JSONObject answer = reprocess(confirmed, discarded);

    assertEquals("confirmed", answer.getJSONArray("results").getJSONObject(0).getString("reason"));
    assertEquals("discarded", answer.getJSONArray("results").getJSONObject(1).getString("reason"));
    for (String id : new String[] { confirmed, discarded }) {
      assertNull("no clock for a row that was not requeued", text(
          "SELECT extraction_started" + BY_ID, id));
      assertEquals(0, new BigDecimal("3").compareTo(decimal("extraction_seconds", id)));
    }
    processor.verify(() -> InvoiceInboxProcessor.submit(Mockito.anyString()), Mockito.never());
  }

  // ---------------------------------------------------------------- helpers

  private static void login() {
    OBContext.setOBContext(TestConstants.Users.ADMIN, TestConstants.Roles.FB_GRP_ADMIN, CLIENT_ID,
        ORG_ID);
  }

  /** Reprocesses the ids (the claim commits and closes the session, so log in again). */
  private JSONObject reprocess(String... ids) throws Exception {
    StringBuilder list = new StringBuilder();
    for (String id : ids) {
      list.append(list.length() == 0 ? "" : ",").append('"').append(id).append('"');
    }
    NeoResponse response = InvoiceInboxReprocess.reprocess("{\"ids\":[" + list + "]}");
    login();
    assertEquals(response.getBody().toString(), 200, response.getHttpStatus());
    return response.getBody();
  }

  /**
   * A committed row with its clock columns set: totals as SQL literals ({@code null} for a row
   * created before the columns) and a start {@code startedAgo} before now ({@code null} for none).
   */
  private String row(String status, String extraction, String review, String startedAgo) {
    OBContext.setAdminMode(false);
    String id;
    try {
      IncomingDocument row = OBProvider.getInstance().get(IncomingDocument.class);
      row.setClient(OBDal.getInstance().get(Client.class, CLIENT_ID));
      row.setOrganization(OBDal.getInstance().get(Organization.class, ORG_ID));
      row.setActive(true);
      row.setFileName(marker + (++counter) + ".pdf");
      row.setSource("UPLOAD");
      row.setTargetType("PURCHASE_INVOICE");
      row.setStatus(status);
      row.setAdjusted(false);
      row.setReviewed(false);
      row.setProcessingAttempts((long) MAX_ATTEMPTS);
      OBDal.getInstance().save(row);
      OBDal.getInstance().flush();
      id = row.getId();
      OBDal.getInstance().commitAndClose();
    } finally {
      OBContext.restorePreviousMode();
    }
    login();
    update("UPDATE etgo_incoming_document SET extraction_seconds = "
        + (extraction == null ? "NULL" : extraction) + ", review_seconds = "
        + (review == null ? "NULL" : review) + ", extraction_started = "
        + (startedAgo == null ? "NULL" : "now() - interval '" + startedAgo + "'")
        + " WHERE etgo_incoming_document_id = :id", id);
    return id;
  }

  private static void update(String sql, String id) {
    NativeQuery<?> query = OBDal.getInstance().getSession().createNativeQuery(sql);
    query.setParameter(ID_PARAM, id);
    query.executeUpdate();
    OBDal.getInstance().commitAndClose();
    login();
  }

  private static long number(String sql, String id) {
    NativeQuery<?> query = OBDal.getInstance().getSession().createNativeQuery(sql);
    query.setParameter(ID_PARAM, id);
    return ((Number) query.uniqueResult()).longValue();
  }

  private static String text(String sql, String id) {
    NativeQuery<?> query = OBDal.getInstance().getSession().createNativeQuery(sql);
    query.setParameter(ID_PARAM, id);
    Object value = query.uniqueResult();
    return value == null ? null : String.valueOf(value);
  }

  private static BigDecimal decimal(String column, String id) {
    String value = text("SELECT " + column + BY_ID, id);
    return value == null ? null : new BigDecimal(value);
  }

  /** Removes every row this run committed. */
  private void deleteCommittedFixtures() {
    login();
    OBContext.setAdminMode(false);
    try {
      NativeQuery<?> delete = OBDal.getInstance().getSession().createNativeQuery(
          "DELETE FROM etgo_incoming_document WHERE file_name LIKE :p");
      delete.setParameter("p", marker + "%");
      delete.executeUpdate();
      OBDal.getInstance().commitAndClose();
    } finally {
      OBContext.restorePreviousMode();
    }
  }
}
