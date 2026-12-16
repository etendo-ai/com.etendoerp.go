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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verifyNoInteractions;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.openbravo.dal.service.OBDal;

/**
 * {@link NeoWriteContributors}: which writes it claims, who ends the transaction (the runner, or the batch that owns
 * it), when the after-commit actions of the write run, and the id it hands to {@code afterWrite}.
 *
 * @covers com.etendoerp.go.schemaforge.NeoWriteContributors
 * @covers com.etendoerp.go.schemaforge.NeoWriteContribution
 */
class NeoWriteContributorsTest {

  private static final String TRANSLATED = "The record cannot be saved: the warehouse is closed.";
  private static final String ON_ABORTED_SESSION = "@ETGO_SomeTriggerRefusal@";

  /**
   * A trigger refuses the record write. Core classifies the refusal on the session the DB error aborted, so its
   * AD message can only be read after a rollback. A plain write is rolled back before it is translated; a write
   * that carries custom fields runs in a transaction the runner owns, so the classification skips that rollback.
   * The runner must then roll back and translate again, so both answer the same text.
   */
  @Test
  void aTriggerRefusalReadsTheSameWithAndWithoutCustomFields() throws Exception {
    AtomicBoolean rolledBack = new AtomicBoolean();
    OBDal dal = mock(OBDal.class);
    doAnswer(inv -> {
      rolledBack.set(true);
      return null;
    }).when(dal).rollbackAndClose();
    try (MockedStatic<OBDal> obDal = mockStatic(OBDal.class);
         MockedStatic<NeoErrorResponses> errors = mockStatic(NeoErrorResponses.class)) {
      obDal.when(OBDal::getInstance).thenReturn(dal);
      // The AD message is readable only once the aborted session is rolled back.
      errors.when(() -> NeoErrorResponses.retranslateBatchFailure(any())).thenAnswer(inv -> {
        if (rolledBack.get()) {
          ((JSONObject) inv.getArgument(0)).getJSONObject("error").put("message", TRANSLATED);
        }
        return null;
      });
      // Core's write path: it rolls back and translates itself unless a caller owns the transaction.
      Supplier<NeoResponse> write = () -> refusal(BatchService.callerOwnsTransaction() ? ON_ABORTED_SESSION
          : TRANSLATED);
      NeoContext context = mock(NeoContext.class);

      NeoResponse plain = NeoWriteContributors.run(List.of(), context, write, false);
      NeoResponse withCustomFields = NeoWriteContributors.run(List.of(ctx -> () -> true), context, write, false);

      assertEquals(422, withCustomFields.getHttpStatus());
      assertEquals(messageOf(plain), messageOf(withCustomFields));
      assertTrue(rolledBack.get(), "the owned transaction is rolled back");
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Transaction ownership and after-commit actions
  // ---------------------------------------------------------------------------------------------

  private static final NeoContext POST = NeoContext.builder().specName("spec").entityName("entity")
      .httpMethod("POST").requestBody(new JSONObject()).build();

  /** A failed assertion must not leave a claim or a deferred queue on the pooled test thread. */
  @AfterEach
  void releaseThreadState() {
    BatchService.endCallerOwnedTransaction();
    NeoBatchScope.endDeferredAfterCommit(null);
  }

  /** A contribution that records what the runner asked of it. */
  private static final class Recording implements NeoWriteContribution {
    private final boolean needsTransaction;
    private NeoResponse beforeRefusal;
    private NeoResponse afterRefusal;
    private NeoResponse enriched;
    private String recordId;
    private int afterWriteCalls;

    Recording(boolean needsTransaction) {
      this.needsTransaction = needsTransaction;
    }

    @Override
    public boolean needsTransaction() {
      return needsTransaction;
    }

    @Override
    public NeoResponse beforeWrite(NeoContext context) {
      return beforeRefusal;
    }

    @Override
    public NeoResponse afterWrite(NeoContext context, String recordId) {
      afterWriteCalls++;
      this.recordId = recordId;
      return afterRefusal;
    }

    @Override
    public NeoResponse enrich(NeoContext context, NeoResponse response) {
      return enriched != null ? enriched : response;
    }
  }

  private static List<NeoWriteContributor> claiming(NeoWriteContribution contribution) {
    return List.of(ctx -> contribution);
  }

  /** A record write that queues an after-commit action, as a customization's telemetry does. */
  private static Supplier<NeoResponse> writeQueuing(List<String> events, NeoResponse answer) {
    return () -> {
      events.add("write");
      NeoBatchScope.runAfterCommit(() -> events.add("after-commit"));
      return answer;
    };
  }

  private static NeoResponse created(String id) throws Exception {
    return NeoResponse.ok(new JSONObject().put("response",
        new JSONObject().put("data", new JSONArray().put(new JSONObject().put("id", id)))));
  }

  private static OBDal dalRecording(List<String> events) {
    OBDal dal = mock(OBDal.class);
    doAnswer(inv -> events.add("commit")).when(dal).commitAndClose();
    doAnswer(inv -> events.add("rollback")).when(dal).rollbackAndClose();
    return dal;
  }

  @Test
  void theAfterCommitActionsOfTheWriteRunOnlyAfterTheCommit() throws Exception {
    List<String> events = new ArrayList<>();
    Recording contribution = new Recording(true);
    NeoResponse enriched = NeoResponse.ok(new JSONObject().put("enriched", true));
    contribution.enriched = enriched;
    OBDal recordingDal = dalRecording(events);
    try (MockedStatic<OBDal> obDal = mockStatic(OBDal.class)) {
      obDal.when(OBDal::getInstance).thenReturn(recordingDal);

      NeoResponse result = NeoWriteContributors.run(claiming(contribution), POST,
          writeQueuing(events, created("REC-1")), false);

      assertSame(enriched, result);
      assertEquals(List.of("write", "commit", "after-commit"), events);
      assertEquals("REC-1", contribution.recordId);
      assertFalse(BatchService.callerOwnsTransaction(), "the claim is released");
    }
  }

  @Test
  void anAfterWriteRefusalRollsBackAndRunsNoAfterCommitAction() throws Exception {
    List<String> events = new ArrayList<>();
    Recording contribution = new Recording(true);
    contribution.afterRefusal = refusal("refused");
    OBDal recordingDal = dalRecording(events);
    try (MockedStatic<OBDal> obDal = mockStatic(OBDal.class);
         MockedStatic<NeoErrorResponses> errors = mockStatic(NeoErrorResponses.class)) {
      obDal.when(OBDal::getInstance).thenReturn(recordingDal);

      NeoResponse result = NeoWriteContributors.run(claiming(contribution), POST,
          writeQueuing(events, created("REC-1")), false);

      assertSame(contribution.afterRefusal, result);
      assertEquals(List.of("write", "rollback"), events);
      assertFalse(BatchService.callerOwnsTransaction());
    }
  }

  @Test
  void aFailedRecordWriteRollsBackSkipsAfterWriteAndRunsNoAfterCommitAction() throws Exception {
    List<String> events = new ArrayList<>();
    Recording contribution = new Recording(true);
    NeoResponse failure = refusal("the record write failed");
    OBDal recordingDal = dalRecording(events);
    try (MockedStatic<OBDal> obDal = mockStatic(OBDal.class);
         MockedStatic<NeoErrorResponses> errors = mockStatic(NeoErrorResponses.class)) {
      obDal.when(OBDal::getInstance).thenReturn(recordingDal);

      NeoResponse result = NeoWriteContributors.run(claiming(contribution), POST,
          writeQueuing(events, failure), false);

      assertSame(failure, result);
      assertEquals(0, contribution.afterWriteCalls);
      assertEquals(List.of("write", "rollback"), events);
    }
  }

  @Test
  void aFailingCommitIsClassifiedAndRunsNoAfterCommitAction() throws Exception {
    List<String> events = new ArrayList<>();
    OBDal dal = dalRecording(events);
    RuntimeException deferred = new IllegalStateException("deferred constraint");
    doThrow(deferred).when(dal).commitAndClose();
    NeoResponse classified = refusal("classified");
    try (MockedStatic<OBDal> obDal = mockStatic(OBDal.class);
         MockedStatic<NeoErrorResponses> errors = mockStatic(NeoErrorResponses.class)) {
      obDal.when(OBDal::getInstance).thenReturn(dal);
      errors.when(() -> NeoErrorResponses.fromException(any(), anyString(), anyString(), isNull()))
          .thenReturn(classified);

      NeoResponse result = NeoWriteContributors.run(claiming(new Recording(true)), POST,
          writeQueuing(events, created("REC-1")), false);

      assertSame(classified, result);
      errors.verify(() -> NeoErrorResponses.fromException(any(), anyString(), anyString(), isNull()));
      assertEquals(List.of("write"), events, "no after-commit action, and no rollback over the failed commit");
      assertFalse(BatchService.callerOwnsTransaction());
    }
  }

  @Test
  void aThrownWriteReleasesTheClaimRollsBackAndStopsDeferring() {
    List<String> events = new ArrayList<>();
    AtomicBoolean ownedDuringWrite = new AtomicBoolean();
    OBDal recordingDal = dalRecording(events);
    try (MockedStatic<OBDal> obDal = mockStatic(OBDal.class)) {
      obDal.when(OBDal::getInstance).thenReturn(recordingDal);
      Supplier<NeoResponse> write = () -> {
        ownedDuringWrite.set(BatchService.callerOwnsTransaction());
        NeoBatchScope.runAfterCommit(() -> events.add("after-commit"));
        throw new IllegalStateException("boom");
      };

      assertThrows(IllegalStateException.class,
          () -> NeoWriteContributors.run(claiming(new Recording(true)), POST, write, false));

      assertTrue(ownedDuringWrite.get(), "the record write saw a caller-owned transaction");
      assertFalse(BatchService.callerOwnsTransaction(), "the claim is released");
      assertEquals(List.of("rollback"), events);
      NeoBatchScope.runAfterCommit(() -> events.add("later"));
      assertEquals(List.of("rollback", "later"), events, "the write's queue is gone: actions run at once again");
    }
  }

  @Test
  void insideACallerOwnedBatchItNeitherCommitsNorRollsBack() throws Exception {
    OBDal dal = mock(OBDal.class);
    Recording refusing = new Recording(true);
    refusing.afterRefusal = refusal("refused");
    try (MockedStatic<OBDal> obDal = mockStatic(OBDal.class)) {
      obDal.when(OBDal::getInstance).thenReturn(dal);
      NeoResponse ok = created("REC-1");

      assertSame(ok, NeoWriteContributors.run(claiming(new Recording(true)), POST, () -> ok, true));
      assertSame(refusing.afterRefusal, NeoWriteContributors.run(claiming(refusing), POST, () -> ok, true));

      verifyNoInteractions(dal);
    }
  }

  @Test
  void aContributionThatNeedsNoTransactionLeavesTheCommitToCore() throws Exception {
    OBDal dal = mock(OBDal.class);
    Recording plain = new Recording(false);
    try (MockedStatic<OBDal> obDal = mockStatic(OBDal.class)) {
      obDal.when(OBDal::getInstance).thenReturn(dal);
      AtomicBoolean ownedDuringWrite = new AtomicBoolean();

      NeoWriteContributors.run(claiming(plain), POST, () -> {
        ownedDuringWrite.set(BatchService.callerOwnsTransaction());
        return NeoResponse.ok(new JSONObject());
      }, false);

      assertFalse(ownedDuringWrite.get());
      assertEquals(1, plain.afterWriteCalls);
      verifyNoInteractions(dal);
    }
  }

  /**
   * Core refuses a stale {@code updated} inside the record write, while it converts the request and before anything
   * is flushed or committed. Whether the runner owns the transaction does not change that refusal: both paths answer
   * the record write's own 409, and only the owned one rolls back.
   */
  @Test
  void aStaleRecordRefusalOfTheRecordWriteIsTheSameWhetherTheRunnerOwnsTheTransactionOrNot() throws Exception {
    List<String> events = new ArrayList<>();
    OBDal recordingDal = dalRecording(events);
    try (MockedStatic<OBDal> obDal = mockStatic(OBDal.class);
         MockedStatic<NeoErrorResponses> errors = mockStatic(NeoErrorResponses.class)) {
      obDal.when(OBDal::getInstance).thenReturn(recordingDal);
      Supplier<NeoResponse> staleWrite = () -> {
        events.add(BatchService.callerOwnsTransaction() ? "write owned" : "write plain");
        return stale();
      };
      Recording owning = new Recording(true);
      Recording plain = new Recording(false);

      NeoResponse fromPlain = NeoWriteContributors.run(claiming(plain), POST, staleWrite, false);
      NeoResponse fromOwned = NeoWriteContributors.run(claiming(owning), POST, staleWrite, false);

      assertEquals(409, fromPlain.getHttpStatus());
      assertEquals(fromPlain.getHttpStatus(), fromOwned.getHttpStatus());
      assertEquals(fromPlain.getBody().toString(), fromOwned.getBody().toString());
      assertEquals(0, owning.afterWriteCalls);
      assertEquals(List.of("write plain", "write owned", "rollback"), events);
      assertFalse(BatchService.callerOwnsTransaction());
    }
  }

  @Test
  void aBeforeWriteRefusalWritesNothing() {
    Recording contribution = new Recording(true);
    contribution.beforeRefusal = NeoResponse.error(403, "off");
    AtomicBoolean written = new AtomicBoolean();
    try (MockedStatic<OBDal> obDal = mockStatic(OBDal.class)) {
      NeoResponse result = NeoWriteContributors.run(claiming(contribution), POST, () -> {
        written.set(true);
        return NeoResponse.ok(new JSONObject());
      }, false);

      assertSame(contribution.beforeRefusal, result);
      assertFalse(written.get());
      assertEquals(0, contribution.afterWriteCalls);
      obDal.verifyNoInteractions();
    }
  }

  @Test
  void whenEveryContributorDeclinesTheWriteRunsAlone() {
    NeoResponse ok = NeoResponse.ok(new JSONObject());
    try (MockedStatic<OBDal> obDal = mockStatic(OBDal.class)) {
      assertSame(ok, NeoWriteContributors.run(List.of(ctx -> null), POST, () -> ok, false));
      assertFalse(BatchService.callerOwnsTransaction());
      obDal.verifyNoInteractions();
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Which requests are record writes
  // ---------------------------------------------------------------------------------------------

  @Test
  void aReadADeleteAndABodylessWritePassStraightThrough() {
    NeoResponse ok = NeoResponse.ok(new JSONObject());
    List<NeoContext> passing = List.of(
        NeoContext.builder().httpMethod("GET").requestBody(new JSONObject()).build(),
        NeoContext.builder().httpMethod("DELETE").requestBody(new JSONObject()).build(),
        NeoContext.builder().httpMethod("POST").build());
    try (MockedStatic<NeoContributorDiscovery> discovery = mockStatic(NeoContributorDiscovery.class)) {
      for (NeoContext context : passing) {
        assertSame(ok, NeoWriteContributors.run(context, () -> ok));
      }
      assertSame(ok, NeoWriteContributors.run(null, () -> ok));
      discovery.verifyNoInteractions();
    }
  }

  @Test
  void aWriteWithABodyAsksDiscoveryForTheContributors() {
    NeoResponse ok = NeoResponse.ok(new JSONObject());
    try (MockedStatic<NeoContributorDiscovery> discovery = mockStatic(NeoContributorDiscovery.class)) {
      discovery.when(() -> NeoContributorDiscovery.instances(NeoWriteContributor.class)).thenReturn(List.of());
      for (String method : new String[] { "POST", "PUT", "PATCH" }) {
        NeoContext context = NeoContext.builder().httpMethod(method).requestBody(new JSONObject()).build();
        assertSame(ok, NeoWriteContributors.run(context, () -> ok));
      }
      discovery.verify(() -> NeoContributorDiscovery.instances(NeoWriteContributor.class),
          times(3));
    }
  }

  // ---------------------------------------------------------------------------------------------
  // recordIdOf
  // ---------------------------------------------------------------------------------------------

  @Test
  void recordIdOfPrefersTheRequestsRecordId() throws Exception {
    NeoContext update = NeoContext.builder().httpMethod("PATCH").recordId("REQ-ID").build();

    assertEquals("REQ-ID", NeoWriteContributors.recordIdOf(update, created("ECHOED")));
  }

  @Test
  void recordIdOfReadsTheFirstRowOfAnArrayOrTheDataObject() throws Exception {
    NeoContext create = NeoContext.builder().httpMethod("POST").build();
    NeoResponse asObject = NeoResponse.ok(new JSONObject().put("response",
        new JSONObject().put("data", new JSONObject().put("id", "OBJ-ID"))));

    assertEquals("ECHOED", NeoWriteContributors.recordIdOf(create, created("ECHOED")));
    assertEquals("OBJ-ID", NeoWriteContributors.recordIdOf(create, asObject));
  }

  @Test
  void recordIdOfIsNullWhenTheResponseEchoesNoRecord() throws Exception {
    NeoContext create = NeoContext.builder().httpMethod("POST").build();

    assertNull(NeoWriteContributors.recordIdOf(create, null));
    assertNull(NeoWriteContributors.recordIdOf(create, NeoResponse.noContent()));
    assertNull(NeoWriteContributors.recordIdOf(create, NeoResponse.ok(new JSONObject().put("response",
        new JSONObject().put("data", new JSONArray())))));
    assertNull(NeoWriteContributors.recordIdOf(create, NeoResponse.ok(new JSONObject().put("response",
        new JSONObject().put("data", new JSONArray().put(new JSONObject()))))));
  }

  private static NeoResponse refusal(String message) {
    try {
      return NeoResponse.error(422, new JSONObject().put("error",
          new JSONObject().put("message", message).put("status", 422)));
    } catch (org.codehaus.jettison.json.JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  private static NeoResponse stale() {
    try {
      return NeoResponse.error(409, new JSONObject().put("error", "stale_record")
          .put("message", "The record was changed by someone else."));
    } catch (org.codehaus.jettison.json.JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String messageOf(NeoResponse response) throws Exception {
    return response.getBody().getJSONObject("error").getString("message");
  }
}
