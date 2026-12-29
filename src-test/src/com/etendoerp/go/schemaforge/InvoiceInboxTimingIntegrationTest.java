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
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

import org.codehaus.jettison.json.JSONObject;
import org.hibernate.query.NativeQuery;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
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
 * Real-database specs of the processing-time freeze of a confirmed inbox document (ETP-6615): what
 * {@link InvoiceInboxTiming#freezeAtConfirm} and {@link InvoiceInboxTiming#addReview} do to a real
 * committed row, and the real path of {@link InvoiceInboxConfirm#confirm} through the freeze, with
 * the unit of work replaced by a stub (the completion of a real invoice commits and is covered by
 * {@code InvoiceInboxConfirmIntegrationTest}, which keeps the freeze out so that its rolled-back
 * transaction stays alive: the freeze commits a transaction of its own).
 *
 * <p>Pinned here: {@code processing = extraction + review + share}, frozen once and guarded by
 * {@code processing_seconds IS NULL}; a second confirm changes nothing; review time reported after
 * the confirmation is ignored; a row created before the columns (NULL) freezes to NULL and the event
 * carries no times; and {@code UPDATED} never moves.</p>
 *
 * <p>The freeze commits, so the fixtures are committed too: each file name carries a per-run marker
 * and {@link #deleteCommittedFixtures()} removes the rows.</p>
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxTiming
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxConfirm
 */
public class InvoiceInboxTimingIntegrationTest extends OBBaseTest {

  private static final String CLIENT_ID = TestConstants.Clients.FB_GRP;
  private static final String ORG_ID = TestConstants.Orgs.ESP;
  private static final String ID_PARAM = "id";
  private static final String BY_ID = " FROM etgo_incoming_document"
      + " WHERE etgo_incoming_document_id = :id";

  private final String marker = "etgo-timing-it-" + UUID.randomUUID().toString().substring(0, 8) + "-";
  private int counter;

  private MockedStatic<InvoiceInboxConfirmClaim> claim;
  private MockedStatic<InvoiceInboxConfirmChecks> checks;
  private MockedStatic<InvoiceInboxConfirmWork> work;
  private MockedStatic<InvoiceInboxReview> review;
  private MockedStatic<InvoiceInboxTelemetry> telemetry;
  private MockedStatic<InvoiceInboxSummary> summary;
  private MockedStatic<InvoiceInboxLiveChecks> liveChecks;

  @Before
  public void prepareContext() {
    OBContext.clearAdminModeStack();
    login();
  }

  @After
  public void cleanUp() {
    try {
      closeConfirmMocks();
      deleteCommittedFixtures();
    } finally {
      OBDal.getInstance().rollbackAndClose();
      OBContext.setOBContext((OBContext) null);
    }
  }

  // ---------------------------------------------------------------- the freeze statement

  @Test
  public void theFreezeAddsTheShareToTheReviewAndWritesTheTotalOnce() {
    String id = row("CONFIRMED", "10", "20", null);
    String updated = text("SELECT CAST(updated AS text)" + BY_ID, id);

    InvoiceInboxTiming.Times times = InvoiceInboxTiming.freezeAtConfirm(id, new BigDecimal("3.5"));
    login();

    assertTrue(times.measured());
    assertSeconds("10", "extraction_seconds", id);
    assertSeconds("23.5", "review_seconds", id);
    assertSeconds("33.5", "processing_seconds", id);
    assertEquals("what it answers is what it wrote", 0,
        new BigDecimal("33.5").compareTo(times.processing()));
    assertEquals(0, new BigDecimal("23.5").compareTo(times.review()));
    assertEquals(0, new BigDecimal("10").compareTo(times.extraction()));
    assertEquals("UPDATED never moves", updated, text("SELECT CAST(updated AS text)" + BY_ID, id));
  }

  @Test
  public void aSecondFreezeChangesNothing() {
    String id = row("CONFIRMED", "10", "20", null);
    InvoiceInboxTiming.freezeAtConfirm(id, new BigDecimal("3.5"));
    login();

    InvoiceInboxTiming.Times again = InvoiceInboxTiming.freezeAtConfirm(id, new BigDecimal("100"));
    login();

    assertSame(InvoiceInboxTiming.Times.NONE, again);
    assertSeconds("23.5", "review_seconds", id);
    assertSeconds("33.5", "processing_seconds", id);
  }

  @Test
  public void aTotalThatIsAlreadyWrittenIsNeverOverwritten() {
    String id = row("CONFIRMED", "10", "20", "50");

    InvoiceInboxTiming.Times times = InvoiceInboxTiming.freezeAtConfirm(id, new BigDecimal("3"));
    login();

    assertSame(InvoiceInboxTiming.Times.NONE, times);
    assertSeconds("20", "review_seconds", id);
    assertSeconds("50", "processing_seconds", id);
  }

  @Test
  public void aRowThatIsNotConfirmedIsNeverFrozen() {
    String pending = row("PENDING_REVIEW", "10", "20", null);
    String error = row("ERROR", "10", "20", null);

    assertSame(InvoiceInboxTiming.Times.NONE,
        InvoiceInboxTiming.freezeAtConfirm(pending, new BigDecimal("3")));
    login();
    assertSame(InvoiceInboxTiming.Times.NONE,
        InvoiceInboxTiming.freezeAtConfirm(error, new BigDecimal("3")));
    login();

    for (String id : new String[] { pending, error }) {
      assertSeconds("20", "review_seconds", id);
      assertNull(text("SELECT processing_seconds" + BY_ID, id));
    }
  }

  @Test
  public void aLegacyRowFreezesToNullAndTheAnswerIsNotMeasured() {
    String id = row("CONFIRMED", null, null, null);

    InvoiceInboxTiming.Times times = InvoiceInboxTiming.freezeAtConfirm(id, new BigDecimal("3"));
    login();

    assertFalse("the event is sent without times", times.measured());
    assertNull(text("SELECT extraction_seconds" + BY_ID, id));
    assertNull("NULL + 3 is NULL: never 3, never 0", text("SELECT review_seconds" + BY_ID, id));
    assertNull(text("SELECT processing_seconds" + BY_ID, id));
  }

  @Test
  public void aRowWithOnlyTheExtractionMeasuredIsNotMeasured() {
    // a partial row cannot be produced by the code; the shape of the answer still has to be safe
    String id = row("CONFIRMED", "10", null, null);

    InvoiceInboxTiming.Times times = InvoiceInboxTiming.freezeAtConfirm(id, new BigDecimal("3"));
    login();

    assertFalse("all three or nothing", times.measured());
    assertNull(text("SELECT processing_seconds" + BY_ID, id));
  }

  // ---------------------------------------------------------------- the review statement

  @Test
  public void reviewTimeAfterTheConfirmationIsIgnoredWhateverTheEndpointSays() {
    String id = row("CONFIRMED", "10", "20", null);
    InvoiceInboxTiming.freezeAtConfirm(id, new BigDecimal("3"));
    login();

    int updated = InvoiceInboxTiming.addReview(id, new String[] { CLIENT_ID },
        new BigDecimal("500"));
    OBDal.getInstance().commitAndClose();
    login();

    assertEquals("the statement matches no confirmed row", 0, updated);
    assertSeconds("23", "review_seconds", id);
    assertSeconds("33", "processing_seconds", id);
  }

  @Test
  public void theReviewStatementDoesNotTurnANullIntoTheCeiling() {
    String id = row("PENDING_REVIEW", null, null, null);

    int updated = InvoiceInboxTiming.addReview(id, new String[] { CLIENT_ID },
        new BigDecimal("60"));
    OBDal.getInstance().commitAndClose();
    login();

    assertEquals(0, updated);
    assertNull(text("SELECT review_seconds" + BY_ID, id));
  }

  @Test
  public void theReviewStatementIsScopedToTheClientsOfTheCaller() {
    String id = row("PENDING_REVIEW", "0", "0", null);

    int foreign = InvoiceInboxTiming.addReview(id, new String[] { "SOME-OTHER-CLIENT" },
        new BigDecimal("60"));
    OBDal.getInstance().commitAndClose();
    login();

    assertEquals(0, foreign);
    assertSeconds("0", "review_seconds", id);
  }

  // ---------------------------------------------------------------- the real confirm path

  private void openConfirmMocks() {
    claim = Mockito.mockStatic(InvoiceInboxConfirmClaim.class);
    checks = Mockito.mockStatic(InvoiceInboxConfirmChecks.class);
    work = Mockito.mockStatic(InvoiceInboxConfirmWork.class);
    review = Mockito.mockStatic(InvoiceInboxReview.class, Mockito.CALLS_REAL_METHODS);
    telemetry = Mockito.mockStatic(InvoiceInboxTelemetry.class);
    summary = Mockito.mockStatic(InvoiceInboxSummary.class);
    liveChecks = Mockito.mockStatic(InvoiceInboxLiveChecks.class);
    review.when(() -> InvoiceInboxReview.lookupsFor(any())).thenReturn(Optional.empty());
    work.when(() -> InvoiceInboxConfirmWork.run(any(), any(), any()))
        .thenReturn(new InvoiceInboxConfirmWork.Done("NO-INVOICE", false, false, 0, false));
  }

  private void closeConfirmMocks() {
    for (MockedStatic<?> mocked : new MockedStatic<?>[] { liveChecks, summary, telemetry, review,
        work, checks, claim }) {
      if (mocked != null) {
        mocked.close();
      }
    }
    liveChecks = null;
    summary = null;
    telemetry = null;
    review = null;
    work = null;
    checks = null;
    claim = null;
  }

  /** The claim opens the row as the unit would have left it: locked and loaded, or already done. */
  private void claimOpens(String id, boolean alreadyConfirmed) {
    IncomingDocument loaded = OBDal.getInstance().get(IncomingDocument.class, id);
    InvoiceInboxConfirmClaim.Opened opened = mock(InvoiceInboxConfirmClaim.Opened.class);
    when(opened.response()).thenReturn(null);
    when(opened.row()).thenReturn(loaded);
    when(opened.alreadyConfirmed()).thenReturn(alreadyConfirmed);
    claim.when(() -> InvoiceInboxConfirmClaim.open(eq(id), anyString())).thenReturn(opened);
  }

  @Test
  public void aRealConfirmFreezesTheTotalAsExtractionPlusReviewPlusShareAndSendsItWithTheEvent()
      throws Exception {
    // the unit of work leaves the row CONFIRMED; the row carries 10 s of reading and 20 s of review
    String id = row("CONFIRMED", "10", "20", null);
    String updated = text("SELECT CAST(updated AS text)" + BY_ID, id);
    openConfirmMocks();
    claimOpens(id, false);

    NeoResponse response = InvoiceInboxConfirm.confirm(id,
        new JSONObject().put("timing", new JSONObject().put("shareMs", 3000)));
    login();

    assertEquals(response.getBody().toString(), 200, response.getHttpStatus());
    BigDecimal reviewSeconds = decimal("review_seconds", id);
    BigDecimal processing = decimal("processing_seconds", id);
    assertTrue("20 + the 3 s share + the confirm's own (short) time: " + reviewSeconds,
        reviewSeconds.compareTo(new BigDecimal("23")) >= 0
            && reviewSeconds.compareTo(new BigDecimal("60")) < 0);
    assertEquals("processing = extraction + review (with the share already in it)", 0,
        new BigDecimal("10").add(reviewSeconds).compareTo(processing));
    assertSeconds("10", "extraction_seconds", id);
    assertEquals("UPDATED never moves", updated, text("SELECT CAST(updated AS text)" + BY_ID, id));

    ArgumentCaptor<InvoiceInboxTiming.Times> sent =
        ArgumentCaptor.forClass(InvoiceInboxTiming.Times.class);
    telemetry.verify(() -> InvoiceInboxTelemetry.documentConfirmed(eq(false), eq(CLIENT_ID),
        sent.capture()), Mockito.times(1));
    assertTrue(sent.getValue().measured());
    assertEquals("the event carries what the row stores", 0,
        processing.compareTo(sent.getValue().processing()));
    assertEquals(0, reviewSeconds.compareTo(sent.getValue().review()));
  }

  @Test
  public void aSecondConfirmAnswersAlreadyConfirmedAndChangesNoTimeAndSendsNoEvent()
      throws Exception {
    String id = row("CONFIRMED", "10", "20", null);
    openConfirmMocks();
    claimOpens(id, false);
    InvoiceInboxConfirm.confirm(id, new JSONObject().put("timing",
        new JSONObject().put("shareMs", 3000)));
    login();
    BigDecimal reviewBefore = decimal("review_seconds", id);
    BigDecimal processing = decimal("processing_seconds", id);

    claimOpens(id, true);
    NeoResponse again = InvoiceInboxConfirm.confirm(id, new JSONObject().put("timing",
        new JSONObject().put("shareMs", 500000)));
    login();

    assertEquals(200, again.getHttpStatus());
    assertTrue(again.getBody().getBoolean("alreadyConfirmed"));
    assertEquals(0, reviewBefore.compareTo(decimal("review_seconds", id)));
    assertEquals(0, processing.compareTo(decimal("processing_seconds", id)));
    telemetry.verify(() -> InvoiceInboxTelemetry.documentConfirmed(Mockito.anyBoolean(), any(),
        any()), Mockito.times(1));
  }

  @Test
  public void reviewTimeReportedAfterARealConfirmIsIgnored() throws Exception {
    String id = row("CONFIRMED", "10", "20", null);
    openConfirmMocks();
    claimOpens(id, false);
    InvoiceInboxConfirm.confirm(id, null);
    login();
    BigDecimal reviewBefore = decimal("review_seconds", id);
    BigDecimal processing = decimal("processing_seconds", id);

    NeoResponse late = InvoiceInboxReviewTime.apply("{\"entries\":[{\"id\":\"" + id
        + "\",\"ms\":250000,\"source\":\"panel\"}]}");
    login();

    assertEquals(200, late.getHttpStatus());
    assertEquals("confirmed", late.getBody().getJSONArray("results").getJSONObject(0)
        .getString("reason"));
    assertEquals(0, reviewBefore.compareTo(decimal("review_seconds", id)));
    assertEquals(0, processing.compareTo(decimal("processing_seconds", id)));
  }

  @Test
  public void aRealConfirmOfALegacyRowFreezesToNullAndTheEventCarriesNoTimes() throws Exception {
    String id = row("CONFIRMED", null, null, null);
    openConfirmMocks();
    claimOpens(id, false);

    NeoResponse response = InvoiceInboxConfirm.confirm(id, new JSONObject().put("timing",
        new JSONObject().put("shareMs", 3000)));
    login();

    assertEquals(200, response.getHttpStatus());
    assertNull(text("SELECT review_seconds" + BY_ID, id));
    assertNull(text("SELECT processing_seconds" + BY_ID, id));
    ArgumentCaptor<InvoiceInboxTiming.Times> sent =
        ArgumentCaptor.forClass(InvoiceInboxTiming.Times.class);
    telemetry.verify(() -> InvoiceInboxTelemetry.documentConfirmed(eq(false), eq(CLIENT_ID),
        sent.capture()), Mockito.times(1));
    assertFalse("a legacy document still counts as confirmed, without times",
        sent.getValue().measured());
  }

  @Test
  public void aMalformedTimingStillFreezesWithOnlyTheServerTime() throws Exception {
    String id = row("CONFIRMED", "10", "20", null);
    openConfirmMocks();
    claimOpens(id, false);

    NeoResponse response = InvoiceInboxConfirm.confirm(id,
        new JSONObject().put("timing", "not an object"));
    login();

    assertEquals(200, response.getHttpStatus());
    BigDecimal reviewSeconds = decimal("review_seconds", id);
    assertTrue("20 + the confirm's own time, no dialog share: " + reviewSeconds,
        reviewSeconds.compareTo(new BigDecimal("20")) >= 0
            && reviewSeconds.compareTo(new BigDecimal("50")) < 0);
    assertNotNull(text("SELECT processing_seconds" + BY_ID, id));
  }

  @Test
  public void aFailedConfirmThenReviewTimeThenASuccessfulRetryFreezesOnceWithOnlyTheLastShare()
      throws Exception {
    // 10 s of reading, 20 s of review; the first attempt fails (the unit of work throws), the user
    // keeps reviewing for 10 more seconds (ERROR accepts review time), the retry succeeds
    String id = row("PENDING_REVIEW", "10", "20", null);
    openConfirmMocks();
    InvoiceInboxFailureDetail.Detail reason = InvoiceInboxFailureDetail.of(
        InvoiceInboxFailureDetail.NO_PRODUCT_SEQUENCE);
    InvoiceInboxConfirmWork.Done done = new InvoiceInboxConfirmWork.Done("NO-INVOICE", false, false,
        0, false);
    work.when(() -> InvoiceInboxConfirmWork.run(any(), any(), any()))
        .thenThrow(new InvoiceInboxConfirmWork.Stop(reason))
        .thenAnswer(invocation -> {
          // what the real unit of work leaves behind when it commits the completion
          update("UPDATE etgo_incoming_document SET status = 'CONFIRMED'" + " WHERE "
              + "etgo_incoming_document_id = :id", id);
          return done;
        });

    // attempt 1: fails, the 5 s of the failed dialog are NOT counted
    claimOpens(id, false);
    NeoResponse failed = InvoiceInboxConfirm.confirm(id,
        new JSONObject().put("timing", new JSONObject().put("shareMs", 5000)));
    login();

    assertEquals(failed.getBody().toString(), 422, failed.getHttpStatus());
    assertEquals(InvoiceInboxConfirm.CODE_CONFIRM_FAILED,
        failed.getBody().getJSONObject("error").getString("code"));
    assertEquals("the failure is recorded", "ERROR", text("SELECT status" + BY_ID, id));
    assertSeconds("20", "review_seconds", id);
    assertNull("a failed confirm freezes nothing", text("SELECT processing_seconds" + BY_ID, id));
    telemetry.verify(() -> InvoiceInboxTelemetry.documentConfirmed(Mockito.anyBoolean(), any(),
        any()), Mockito.never());

    // between the attempts: 10 s of review on the ERROR row
    NeoResponse between = InvoiceInboxReviewTime.apply("{\"entries\":[{\"id\":\"" + id
        + "\",\"ms\":10000,\"source\":\"panel\"}]}");
    login();

    assertEquals(200, between.getHttpStatus());
    assertEquals("the ERROR row takes review time", 1, between.getBody().getInt("applied"));
    assertSeconds("30", "review_seconds", id);
    assertNull(text("SELECT processing_seconds" + BY_ID, id));

    // attempt 2: succeeds with a 3 s share
    claimOpens(id, false);
    NeoResponse retried = InvoiceInboxConfirm.confirm(id,
        new JSONObject().put("timing", new JSONObject().put("shareMs", 3000)));
    login();

    assertEquals(retried.getBody().toString(), 200, retried.getHttpStatus());
    assertEquals("CONFIRMED", text("SELECT status" + BY_ID, id));
    BigDecimal reviewSeconds = decimal("review_seconds", id);
    BigDecimal processing = decimal("processing_seconds", id);
    assertTrue("20 + 10 between + 3 s share + the retry's own time, never the failed 5 s: "
        + reviewSeconds, reviewSeconds.compareTo(new BigDecimal("33")) >= 0
        && reviewSeconds.compareTo(new BigDecimal("38")) < 0);
    assertEquals("processing = extraction + review", 0,
        new BigDecimal("10").add(reviewSeconds).compareTo(processing));
    assertSeconds("10", "extraction_seconds", id);

    ArgumentCaptor<InvoiceInboxTiming.Times> sent =
        ArgumentCaptor.forClass(InvoiceInboxTiming.Times.class);
    telemetry.verify(() -> InvoiceInboxTelemetry.documentConfirmed(eq(false), eq(CLIENT_ID),
        sent.capture()), Mockito.times(1));
    assertTrue(sent.getValue().measured());
    assertEquals("the one event carries what the row stores", 0,
        processing.compareTo(sent.getValue().processing()));
    assertEquals(0, reviewSeconds.compareTo(sent.getValue().review()));

    // the freeze happened once: a second one finds the total written and changes nothing
    assertSame(InvoiceInboxTiming.Times.NONE,
        InvoiceInboxTiming.freezeAtConfirm(id, new BigDecimal("100")));
    login();
    assertEquals(0, processing.compareTo(decimal("processing_seconds", id)));
  }

  // ---------------------------------------------------------------- helpers

  private static void login() {
    OBContext.setOBContext(TestConstants.Users.ADMIN, TestConstants.Roles.FB_GRP_ADMIN, CLIENT_ID,
        ORG_ID);
  }

  /**
   * A committed row with its clock columns set (SQL literals; {@code null} for NULL, a row created
   * before the columns existed).
   */
  private String row(String status, String extraction, String review, String processing) {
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
      row.setProcessingAttempts(1L);
      OBDal.getInstance().save(row);
      OBDal.getInstance().flush();
      id = row.getId();
      OBDal.getInstance().commitAndClose();
    } finally {
      OBContext.restorePreviousMode();
    }
    login();
    update("UPDATE etgo_incoming_document SET extraction_seconds = " + literal(extraction)
        + ", review_seconds = " + literal(review) + ", processing_seconds = " + literal(processing)
        + " WHERE etgo_incoming_document_id = :id", id);
    return id;
  }

  private static String literal(String value) {
    return value == null ? "NULL" : value;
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

  private static BigDecimal decimal(String column, String id) {
    String value = text("SELECT " + column + BY_ID, id);
    return value == null ? null : new BigDecimal(value);
  }

  private static void assertSeconds(String expected, String column, String id) {
    BigDecimal value = decimal(column, id);
    assertNotNull(column + " is NULL", value);
    assertEquals(column + " is " + value, 0, new BigDecimal(expected).compareTo(value));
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
