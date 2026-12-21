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
import org.openbravo.base.provider.OBProvider;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.common.enterprise.Organization;
import org.openbravo.test.base.OBBaseTest;
import org.openbravo.test.base.TestConstants;

import com.etendoerp.go.schemaforge.data.IncomingDocument;

/**
 * Real-database specs of the review-time endpoint of the invoice inbox (ETP-6615): what the native
 * {@code UPDATE} does to a real row. {@code PROCESSING} takes time (the upload share arrives while
 * the documents are still being read); {@code CONFIRMED} and {@code DISCARDED} do not; a huge value
 * is clamped; the lifetime ceiling is 4 hours; and the {@code LEAST}/{@code NULL} trap, where Postgres
 * ignores NULLs, would turn a row that was never measured into a 14400-second one if the statement
 * did not carry {@code review_seconds IS NOT NULL}. A mock cannot show any of that. {@code UPDATED}
 * never moves, or an open review panel would turn stale at every ping.
 *
 * <p>The endpoint commits, so the fixtures are committed too: each file name carries a per-run
 * marker and {@link #deleteCommittedFixtures()} removes the rows.</p>
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxReviewTime
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxTiming
 */
public class InvoiceInboxReviewTimeIntegrationTest extends OBBaseTest {

  private static final String CLIENT_ID = TestConstants.Clients.FB_GRP;
  private static final String ORG_ID = TestConstants.Orgs.ESP;
  private static final String STAR_ORG = "0";
  private static final String ID_PARAM = "id";
  private static final String BY_ID = " FROM etgo_incoming_document"
      + " WHERE etgo_incoming_document_id = :id";

  private final String marker = "etgo-revtime-it-" + UUID.randomUUID().toString().substring(0, 8) + "-";
  private int counter;

  @Before
  public void prepareContext() {
    OBContext.clearAdminModeStack();
    login();
  }

  @After
  public void cleanUp() {
    try {
      deleteCommittedFixtures();
    } finally {
      OBDal.getInstance().rollbackAndClose();
      OBContext.setOBContext((OBContext) null);
    }
  }

  // ---------------------------------------------------------------- the states

  @Test
  public void aProcessingDocumentTakesTheUploadShareAndItsTokenDoesNotMove() throws Exception {
    String id = row("PROCESSING", ORG_ID, "0");
    String updated = text("SELECT CAST(updated AS text)" + BY_ID, id);

    JSONObject answer = report(entry(id, 41230, "upload"));

    assertEquals(1, answer.getInt("applied"));
    assertEquals("applied", answer.getJSONArray("results").getJSONObject(0).getString("outcome"));
    assertSeconds("41.230", id);
    assertEquals("UPDATED is never set: a ping cannot make an open panel stale", updated,
        text("SELECT CAST(updated AS text)" + BY_ID, id));
  }

  @Test
  public void everyStateThatCanStillBeWorkedOnTakesTheTime() throws Exception {
    for (String status : new String[] { "PROCESSING", "PENDING_REVIEW", "READY", "ERROR" }) {
      String id = row(status, ORG_ID, "1");

      JSONObject answer = report(entry(id, 2000, "panel"));

      assertEquals(status, 1, answer.getInt("applied"));
      assertSeconds("3.000", id);
    }
  }

  @Test
  public void aConfirmedOrDiscardedDocumentIgnoresTheTimeAndSaysWhy() throws Exception {
    String confirmed = row("CONFIRMED", ORG_ID, "5");
    String discarded = row("DISCARDED", ORG_ID, "5");
    String updated = text("SELECT CAST(updated AS text)" + BY_ID, confirmed);

    JSONObject answer = report(entry(confirmed, 9000, "panel"), entry(discarded, 9000, "upload"));

    assertEquals(0, answer.getInt("applied"));
    assertEquals(2, answer.getInt("ignored"));
    assertEquals("confirmed", answer.getJSONArray("results").getJSONObject(0).getString("reason"));
    assertEquals("discarded", answer.getJSONArray("results").getJSONObject(1).getString("reason"));
    assertSeconds("5", confirmed);
    assertSeconds("5", discarded);
    assertEquals("an ignored ping writes nothing at all", updated,
        text("SELECT CAST(updated AS text)" + BY_ID, confirmed));
  }

  // ---------------------------------------------------------------- the caps

  @Test
  public void anAbsurdValueIsClampedToItsSourceCap() throws Exception {
    String panel = row("PENDING_REVIEW", ORG_ID, "0");
    String upload = row("PENDING_REVIEW", ORG_ID, "0");

    JSONObject answer = report(entry(panel, "9000000000", "panel"),
        entry(upload, "9000000000", "upload"));

    assertEquals("clamped, never refused", 2, answer.getInt("applied"));
    assertSeconds("300.000", panel);
    assertSeconds("600.000", upload);
  }

  @Test
  public void repeatedIdsAreSummedPerSourceBeforeTheCap() throws Exception {
    String id = row("PENDING_REVIEW", ORG_ID, "0");

    JSONObject answer = report(entry(id, 200000, "panel"), entry(id, 200000, "panel"));

    assertEquals("one document, one result", 1, answer.getJSONArray("results").length());
    assertSeconds("300.000", id);
  }

  @Test
  public void theLifetimeCeilingIsFourHoursAndIsNeverExceeded() throws Exception {
    String id = row("PENDING_REVIEW", ORG_ID, "14390");

    report(entry(id, 300000, "panel"));
    assertSeconds("14400", id);

    JSONObject again = report(entry(id, 300000, "panel"));
    assertEquals("still applied: the ceiling clamps, it does not refuse", 1,
        again.getInt("applied"));
    assertSeconds("14400", id);
  }

  @Test
  public void successiveReportsAccumulate() throws Exception {
    String id = row("PENDING_REVIEW", ORG_ID, "0");

    report(entry(id, 10000, "panel"));
    report(entry(id, 10000, "panel"));
    report(entry(id, 1500, "upload"));

    assertSeconds("21.500", id);
  }

  // ---------------------------------------------------------------- the NULL trap

  @Test
  public void aRowThatWasNeverMeasuredStaysNullInsteadOfBecomingTheCeiling() throws Exception {
    String legacy = row("PENDING_REVIEW", ORG_ID, null);

    JSONObject answer = report(entry(legacy, 60000, "panel"));

    assertEquals(0, answer.getInt("applied"));
    JSONObject result = answer.getJSONArray("results").getJSONObject(0);
    assertEquals("ignored", result.getString("outcome"));
    assertEquals("not_measured", result.getString("reason"));
    assertNull("LEAST(NULL + 60, 14400) would be 14400 without IS NOT NULL: the row is not measured",
        text("SELECT review_seconds" + BY_ID, legacy));
  }

  // ---------------------------------------------------------------- who and where

  @Test
  public void aRowOfAnOrganizationTheRoleCannotWriteIsNotTouched() throws Exception {
    String id = row("PENDING_REVIEW", STAR_ORG, "5");

    JSONObject answer = report(entry(id, 9000, "panel"));

    assertEquals("org_not_allowed",
        answer.getJSONArray("results").getJSONObject(0).getString("reason"));
    assertSeconds("5", id);
  }

  @Test
  public void anUnknownIdIsNotFoundAndDoesNotStopTheOthers() throws Exception {
    String known = row("PENDING_REVIEW", ORG_ID, "0");
    String unknown = "0123456789ABCDEF0123456789ABCDEF";

    JSONObject answer = report(entry(unknown, 1000, "panel"), entry(known, 1000, "panel"));

    assertEquals(1, answer.getInt("applied"));
    assertEquals(1, answer.getInt("ignored"));
    assertEquals("not_found", answer.getJSONArray("results").getJSONObject(0).getString("reason"));
    assertEquals("applied", answer.getJSONArray("results").getJSONObject(1).getString("outcome"));
    assertSeconds("1.000", known);
  }

  @Test
  public void aBatchOfDocumentsInDifferentStatesAnswersEachOneAndWritesOnlyTheOpenOnes()
      throws Exception {
    String processing = row("PROCESSING", ORG_ID, "0");
    String confirmed = row("CONFIRMED", ORG_ID, "0");
    String legacy = row("READY", ORG_ID, null);
    String error = row("ERROR", ORG_ID, "2");

    JSONObject answer = report(entry(processing, 1000, "upload"), entry(confirmed, 1000, "panel"),
        entry(legacy, 1000, "panel"), entry(error, 1000, "panel"));

    assertEquals(2, answer.getInt("applied"));
    assertEquals(2, answer.getInt("ignored"));
    assertSeconds("1.000", processing);
    assertSeconds("0", confirmed);
    assertNull(text("SELECT review_seconds" + BY_ID, legacy));
    assertSeconds("3.000", error);
  }

  @Test
  public void aBodyThatBreaksTheContractWritesNothing() throws Exception {
    String id = row("PENDING_REVIEW", ORG_ID, "0");

    NeoResponse refused = InvoiceInboxReviewTime.apply("{\"entries\":[{\"id\":\"" + id
        + "\",\"ms\":1000,\"source\":\"panel\"},{\"id\":\"" + id
        + "\",\"ms\":-1,\"source\":\"panel\"}]}");
    login();

    assertEquals(400, refused.getHttpStatus());
    assertSeconds("0", id);
  }

  // ---------------------------------------------------------------- helpers

  private static void login() {
    OBContext.setOBContext(TestConstants.Users.ADMIN, TestConstants.Roles.FB_GRP_ADMIN, CLIENT_ID,
        ORG_ID);
  }

  private static String entry(String id, Object ms, String source) {
    return "{\"id\":\"" + id + "\",\"ms\":" + ms + ",\"source\":\"" + source + "\"}";
  }

  /** Posts the entries as one request (it commits and closes the session) and answers the body. */
  private JSONObject report(String... entries) throws Exception {
    NeoResponse response = InvoiceInboxReviewTime.apply(
        "{\"entries\":[" + String.join(",", entries) + "]}");
    login();
    assertEquals(response.getBody().toString(), 200, response.getHttpStatus());
    return response.getBody();
  }

  private void assertSeconds(String expected, String id) {
    String value = text("SELECT review_seconds" + BY_ID, id);
    assertNotNull("review_seconds is NULL", value);
    assertEquals(0, new BigDecimal(expected).compareTo(new BigDecimal(value)));
  }

  /**
   * A committed row. {@code reviewSeconds} is an SQL literal, {@code null} for a row created before
   * the columns existed. The id doubles as the 32-hex id of the request.
   */
  private String row(String status, String orgId, String reviewSeconds) {
    OBContext.setAdminMode(false);
    String id;
    try {
      IncomingDocument row = OBProvider.getInstance().get(IncomingDocument.class);
      row.setClient(OBDal.getInstance().get(Client.class, CLIENT_ID));
      row.setOrganization(OBDal.getInstance().get(Organization.class, orgId));
      row.setActive(true);
      row.setFileName(marker + (++counter) + ".pdf");
      row.setSource("UPLOAD");
      row.setTargetType("PURCHASE_INVOICE");
      row.setStatus(status);
      row.setAdjusted(false);
      row.setReviewed(false);
      row.setProcessingAttempts(0L);
      OBDal.getInstance().save(row);
      OBDal.getInstance().flush();
      id = row.getId();
      OBDal.getInstance().commitAndClose();
    } finally {
      OBContext.restorePreviousMode();
    }
    login();
    update("UPDATE etgo_incoming_document SET review_seconds = "
        + (reviewSeconds == null ? "NULL" : reviewSeconds)
        + " WHERE etgo_incoming_document_id = :id", id);
    assertTrue("a 32-hex id, as the contract requires", id.matches("[0-9A-Fa-f]{32}"));
    return id;
  }

  private static void update(String sql, String id) {
    NativeQuery<?> query = OBDal.getInstance().getSession().createNativeQuery(sql);
    query.setParameter(ID_PARAM, id);
    query.executeUpdate();
    OBDal.getInstance().commitAndClose();
    login();
  }

  private static String text(String sql, String id) {
    NativeQuery<?> query = OBDal.getInstance().getSession().createNativeQuery(sql);
    query.setParameter(ID_PARAM, id);
    Object value = query.uniqueResult();
    return value == null ? null : String.valueOf(value);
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
