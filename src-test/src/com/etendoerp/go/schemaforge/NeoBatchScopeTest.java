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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.hibernate.Session;
import org.junit.After;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.openbravo.dal.service.OBDal;

import com.etendoerp.go.featureflags.GoFeatureFlags;
import com.etendoerp.go.schemaforge.data.SFEntity;

/**
 * Unit tests for {@link NeoBatchScope}: the per-request lookup memo, the request options it
 * carries and its lifetime on the (pooled) request thread (ETP-5676).
 *
 * @covers com.etendoerp.go.schemaforge.NeoBatchScope
 */
public class NeoBatchScopeTest {

  /** A failed assertion must not leave a scope on the pooled test thread for the next test. */
  @After
  public void clearLeakedScope() {
    while (NeoBatchScope.current() != null) {
      NeoBatchScope.close(null);
    }
    NeoBatchScope.closeJob(null);
    NeoBatchScope.endDeferredAfterCommit(null);
  }

  @Test
  public void testMemoizeLoadsOncePerKeyInsideABatchAndNeverOutside() {
    try (MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      when(dal.getSession()).thenReturn(mock(Session.class));
      AtomicInteger loads = new AtomicInteger();

      NeoBatchScope.memoize("k", loads::incrementAndGet);
      NeoBatchScope.memoize("k", loads::incrementAndGet);
      assertEquals("outside a batch every call loads", 2, loads.get());

      NeoBatchScope previous = NeoBatchScope.open(false);
      try {
        assertEquals(Integer.valueOf(3), NeoBatchScope.memoize("k", loads::incrementAndGet));
        assertEquals(Integer.valueOf(3), NeoBatchScope.memoize("k", loads::incrementAndGet));
        NeoBatchScope.memoize("other", loads::incrementAndGet);
        assertEquals("one load per distinct key", 4, loads.get());
      } finally {
        NeoBatchScope.close(previous);
      }
      assertNull("the scope dies with the request", NeoBatchScope.current());

      NeoBatchScope next = NeoBatchScope.open(false);
      try {
        NeoBatchScope.memoize("k", loads::incrementAndGet);
        assertEquals("a new request starts with an empty memo", 5, loads.get());
      } finally {
        NeoBatchScope.close(next);
      }
    }
  }

  /** The close-time summary counts hits and misses per namespace (class|lookup), not per key. */
  @Test
  public void testMemoizeCountsHitsAndMissesPerNamespace() {
    try (MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      when(dal.getSession()).thenReturn(mock(Session.class));

      NeoBatchScope previous = NeoBatchScope.open(false);
      try {
        NeoBatchScope.memoize("a.Owner|spec|x", () -> 1);
        NeoBatchScope.memoize("a.Owner|spec|x", () -> 1);
        NeoBatchScope.memoize("a.Owner|spec|y", () -> 2);
        long[] spec = NeoBatchScope.currentMemoStats().get("a.Owner|spec");
        assertEquals(1L, spec[0]);
        assertEquals(2L, spec[1]);
      } finally {
        NeoBatchScope.close(previous);
      }
    }
  }

  /** A process that commits mid-batch closes the session; DAL objects loaded before are stale. */
  @Test
  public void testMemoizeForgetsEverythingWhenTheSessionChanges() {
    try (MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      when(dal.getSession()).thenReturn(mock(Session.class), mock(Session.class));
      AtomicInteger loads = new AtomicInteger();

      NeoBatchScope previous = NeoBatchScope.open(false);
      try {
        NeoBatchScope.memoize("k", loads::incrementAndGet);
        NeoBatchScope.memoize("k", loads::incrementAndGet);
        assertEquals(2, loads.get());
      } finally {
        NeoBatchScope.close(previous);
      }
    }
  }

  /**
   * After the session change the memo refills in the new session and is reused from there: the
   * clear is a one-off per session, not a permanent bypass.
   */
  @Test
  public void testMemoizeRefillsInTheNewSessionAndReusesIt() {
    try (MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      Session before = mock(Session.class);
      Session after = mock(Session.class);
      when(dal.getSession()).thenReturn(before, before, after, after);
      AtomicInteger loads = new AtomicInteger();

      NeoBatchScope previous = NeoBatchScope.open(false);
      try {
        assertEquals(Integer.valueOf(1), NeoBatchScope.memoize("k", loads::incrementAndGet));
        assertEquals(Integer.valueOf(1), NeoBatchScope.memoize("k", loads::incrementAndGet));
        assertEquals("the commit closed the session: the stale answer is dropped",
            Integer.valueOf(2), NeoBatchScope.memoize("k", loads::incrementAndGet));
        assertEquals("and the fresh one is reused in the new session",
            Integer.valueOf(2), NeoBatchScope.memoize("k", loads::incrementAndGet));
        assertEquals(2, loads.get());
      } finally {
        NeoBatchScope.close(previous);
      }
    }
  }

  /** A lookup that answers "nothing" is not repeated for every operation of the batch either. */
  @Test
  public void testMemoizeRemembersANullAnswer() {
    try (MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      AtomicInteger loads = new AtomicInteger();

      NeoBatchScope previous = NeoBatchScope.open(false);
      try {
        assertNull(NeoBatchScope.memoize("k", () -> {
          loads.incrementAndGet();
          return null;
        }));
        assertNull(NeoBatchScope.memoize("k", () -> {
          loads.incrementAndGet();
          return null;
        }));
        assertEquals(1, loads.get());
      } finally {
        NeoBatchScope.close(previous);
      }
    }
  }

  /**
   * A DAL that cannot hand out a session (no context yet) does not break the memo: the session is
   * then treated as one stable "none", and the answer is still reused.
   */
  @Test
  public void testMemoizeStillWorksWhenTheSessionCannotBeRead() {
    try (MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {
      dalMock.when(OBDal::getInstance).thenThrow(new IllegalStateException("no DAL"));
      AtomicInteger loads = new AtomicInteger();

      NeoBatchScope previous = NeoBatchScope.open(false);
      try {
        NeoBatchScope.memoize("k", loads::incrementAndGet);
        NeoBatchScope.memoize("k", loads::incrementAndGet);
        assertEquals(1, loads.get());
      } finally {
        NeoBatchScope.close(previous);
      }
    }
  }

  @Test
  public void testScopeCarriesTheOnlyReturnIdsOption() {
    NeoBatchScope previous = NeoBatchScope.open(true);
    try {
      assertTrue(NeoBatchScope.current().isOnlyReturnIds());
    } finally {
      NeoBatchScope.close(previous);
    }
    previous = NeoBatchScope.open(false);
    try {
      assertFalse(NeoBatchScope.current().isOnlyReturnIds());
    } finally {
      NeoBatchScope.close(previous);
    }
  }

  /**
   * Closing an inner scope puts the outer one back — with its own options and its own memory —
   * and closing the outer one leaves the thread clean.
   */
  @Test
  public void testCloseRestoresThePreviousScope() {
    assertNull(NeoBatchScope.open(true, true));
    NeoBatchScope outer = NeoBatchScope.current();
    NeoCalloutDiscardMemory outerMemory = NeoBatchScope.currentCalloutDiscardMemory();

    NeoBatchScope previous = NeoBatchScope.open(false, true);
    assertSame(outer, previous);
    assertNotSame(outer, NeoBatchScope.current());
    assertNotSame(outerMemory, NeoBatchScope.currentCalloutDiscardMemory());
    NeoBatchScope.close(previous);

    assertSame(outer, NeoBatchScope.current());
    assertTrue(NeoBatchScope.current().isOnlyReturnIds());
    assertSame(outerMemory, NeoBatchScope.currentCalloutDiscardMemory());

    NeoBatchScope.close(null);
    assertNull(NeoBatchScope.current());
  }

  /** Outside a batch there is no memory, so the create cascade runs every callout as before. */
  @Test
  public void testCalloutDiscardMemoryExistsOnlyInsideABatchAndIsFreshPerRequest() {
    assertNull(NeoBatchScope.currentCalloutDiscardMemory());

    NeoBatchScope previous = NeoBatchScope.open(false, true);
    NeoCalloutDiscardMemory first;
    try {
      first = NeoBatchScope.currentCalloutDiscardMemory();
      assertNotNull(first);
      assertSame("one memory for the whole request", first,
          NeoBatchScope.currentCalloutDiscardMemory());
    } finally {
      NeoBatchScope.close(previous);
    }
    assertNull(NeoBatchScope.currentCalloutDiscardMemory());

    previous = NeoBatchScope.open(false, true);
    try {
      assertNotSame("a new request does not inherit what the last one learned", first,
          NeoBatchScope.currentCalloutDiscardMemory());
    } finally {
      NeoBatchScope.close(previous);
    }
  }

  /**
   * The skip is opt-in: a batch sent without {@code _skipRedundantCallouts} has no memory, so the
   * cascade runs every callout exactly as on develop.
   */
  @Test
  public void testCalloutDiscardMemoryIsAbsentWithoutTheOptIn() {
    NeoBatchScope previous = NeoBatchScope.open(true);
    try {
      assertNull(NeoBatchScope.currentCalloutDiscardMemory());
    } finally {
      NeoBatchScope.close(previous);
    }
    previous = NeoBatchScope.open(false, false);
    try {
      assertNull(NeoBatchScope.currentCalloutDiscardMemory());
    } finally {
      NeoBatchScope.close(previous);
    }
  }

  /**
   * The {@code batch-callout-skip-disabled} kill switch wins over the request: with it on, a batch
   * that opted in still gets no memory and runs every callout.
   */
  @Test
  public void testKillSwitchDisablesTheSkipEvenWhenTheRequestOptsIn() {
    try (MockedStatic<GoFeatureFlags> flags = Mockito.mockStatic(GoFeatureFlags.class)) {
      flags.when(() -> GoFeatureFlags.isEnabled(
          eq(GoFeatureFlags.FLAG_BATCH_CALLOUT_SKIP_DISABLED), any())).thenReturn(true);
      NeoBatchScope previous = NeoBatchScope.open(false, true);
      try {
        assertNull(NeoBatchScope.currentCalloutDiscardMemory());
      } finally {
        NeoBatchScope.close(previous);
      }

      flags.when(() -> GoFeatureFlags.isEnabled(
          eq(GoFeatureFlags.FLAG_BATCH_CALLOUT_SKIP_DISABLED), any())).thenReturn(false);
      previous = NeoBatchScope.open(false, true);
      try {
        assertNotNull("kill switch off: the opt-in is honoured",
            NeoBatchScope.currentCalloutDiscardMemory());
      } finally {
        NeoBatchScope.close(previous);
      }
    }
  }

  /** Outside a batch the write already committed: the after-commit action runs at once. */
  @Test
  public void testRunAfterCommitRunsImmediatelyOutsideABatch() {
    AtomicInteger runs = new AtomicInteger();

    NeoBatchScope.runAfterCommit(runs::incrementAndGet);

    assertEquals(1, runs.get());
  }

  /**
   * Inside a batch the action waits for the commit, runs once then, and a failing action neither
   * propagates nor stops the next one.
   */
  @Test
  public void testRunAfterCommitIsQueuedInsideABatchAndRunsOnceAfterTheCommit() {
    AtomicInteger runs = new AtomicInteger();
    NeoBatchScope previous = NeoBatchScope.open(false);
    try {
      NeoBatchScope.runAfterCommit(() -> {
        throw new IllegalStateException("telemetry down");
      });
      NeoBatchScope.runAfterCommit(runs::incrementAndGet);
      assertEquals("nothing runs before the commit", 0, runs.get());

      NeoBatchScope.runAfterCommitActions();
      assertEquals(1, runs.get());

      NeoBatchScope.runAfterCommitActions();
      assertEquals("the queue is drained by the commit", 1, runs.get());
    } finally {
      NeoBatchScope.close(previous);
    }
  }

  /** A batch that rolls back closes its scope without the commit hook: its actions never run. */
  @Test
  public void testRunAfterCommitActionsAreDroppedWhenTheBatchRollsBack() {
    AtomicInteger runs = new AtomicInteger();
    NeoBatchScope previous = NeoBatchScope.open(false);
    try {
      NeoBatchScope.runAfterCommit(runs::incrementAndGet);
    } finally {
      NeoBatchScope.close(previous);
    }

    NeoBatchScope next = NeoBatchScope.open(false);
    try {
      NeoBatchScope.runAfterCommitActions();
    } finally {
      NeoBatchScope.close(next);
    }
    assertEquals("a rolled-back batch leaks nothing into the next one", 0, runs.get());
  }

  /**
   * ETP-6584: a single write whose commit its caller defers queues its actions without becoming a
   * batch; they are handed back, not run, and run only through {@code runAll}.
   */
  @Test
  public void testADeferredWriteQueuesItsActionsAndHandsThemBack() {
    AtomicInteger runs = new AtomicInteger();
    List<Runnable> previous = NeoBatchScope.deferAfterCommit();
    NeoBatchScope.runAfterCommit(runs::incrementAndGet);
    List<Runnable> queued = NeoBatchScope.endDeferredAfterCommit(previous);

    assertNull("deferring is not a batch", NeoBatchScope.current());
    assertEquals("nothing runs before the caller commits", 0, runs.get());
    assertEquals(1, queued.size());
    NeoBatchScope.runAll(queued);
    assertEquals(1, runs.get());
    NeoBatchScope.runAfterCommit(runs::incrementAndGet);
    assertEquals("after the end, actions run at once again", 2, runs.get());
  }

  @Test
  public void testEndingANestedDeferralRestoresTheOuterQueue() {
    AtomicInteger outer = new AtomicInteger();
    AtomicInteger inner = new AtomicInteger();
    List<Runnable> beforeOuter = NeoBatchScope.deferAfterCommit();
    List<Runnable> beforeInner = NeoBatchScope.deferAfterCommit();
    NeoBatchScope.runAfterCommit(inner::incrementAndGet);
    List<Runnable> innerQueue = NeoBatchScope.endDeferredAfterCommit(beforeInner);
    NeoBatchScope.runAfterCommit(outer::incrementAndGet);
    List<Runnable> outerQueue = NeoBatchScope.endDeferredAfterCommit(beforeOuter);

    assertNull("the outermost deferral had no queue before it", beforeOuter);
    assertNotNull(beforeInner);
    assertEquals(1, innerQueue.size());
    assertEquals("the outer queue takes the actions queued after the inner end", 1, outerQueue.size());
    NeoBatchScope.runAll(innerQueue);
    assertEquals(1, inner.get());
    assertEquals(0, outer.get());
    NeoBatchScope.runAll(outerQueue);
    assertEquals(1, outer.get());
  }

  @Test
  public void testABatchScopeOpenedInsideADeferralKeepsItsOwnActions() {
    AtomicInteger batchRuns = new AtomicInteger();
    List<Runnable> previous = NeoBatchScope.deferAfterCommit();
    NeoBatchScope before = NeoBatchScope.open(false);
    try {
      NeoBatchScope.runAfterCommit(batchRuns::incrementAndGet);
      NeoBatchScope.runAfterCommitActions();
    } finally {
      NeoBatchScope.close(before);
    }
    List<Runnable> deferred = NeoBatchScope.endDeferredAfterCommit(previous);

    assertEquals("the batch ran its action at its own commit", 1, batchRuns.get());
    assertTrue("the deferred queue never saw it", deferred.isEmpty());
  }

  @Test
  public void testEndingWithoutADeferralHandsBackNothing() {
    assertTrue(NeoBatchScope.endDeferredAfterCommit(null).isEmpty());
  }

  @Test
  public void testRunAllSwallowsAFailingActionAndRunsTheNext() {
    AtomicInteger runs = new AtomicInteger();
    List<Runnable> actions = new ArrayList<>();
    actions.add(() -> {
      throw new IllegalStateException("telemetry down");
    });
    actions.add(runs::incrementAndGet);

    NeoBatchScope.runAll(actions);

    assertEquals(1, runs.get());
  }

  @Test
  public void testCurrentMemoStatsIsEmptyOutsideABatch() {
    assertTrue(NeoBatchScope.currentMemoStats().isEmpty());
  }

  @Test
  public void testNamespaceOfKeepsTheFirstTwoSegments() {
    assertEquals("a.Owner|spec", NeoBatchScope.namespaceOf("a.Owner|spec|sales-order"));
    assertEquals("a.Owner|entity", NeoBatchScope.namespaceOf("a.Owner|entity|S1|header"));
    assertEquals("a.Owner|spec", NeoBatchScope.namespaceOf("a.Owner|spec"));
    assertEquals("plain", NeoBatchScope.namespaceOf("plain"));
  }

  // ── async job carry: the rows of one job share what the committed rows learned ──

  private static final Set<String> NONE = Set.of();

  /** Runs one row of a job: opens a scope, runs {@code body}, closes it. */
  private static void row(boolean commit, Runnable body) {
    NeoBatchScope previous = NeoBatchScope.open(true, true);
    try {
      body.run();
      if (commit) {
        NeoBatchScope.markCommitted();
      }
    } finally {
      NeoBatchScope.close(previous);
    }
  }

  private static boolean skipsKey(String key) {
    return NeoBatchScope.currentCalloutDiscardMemory().shouldSkip(key);
  }

  @Test
  public void testCommittedRowsOfOneJobShareTheCalloutDiscardDecisions() {
    try (MockedStatic<GoFeatureFlags> flags = Mockito.mockStatic(GoFeatureFlags.class)) {
      flags.when(() -> GoFeatureFlags.isEnabled(any(), any())).thenReturn(false);
      NeoBatchScope.JobCarry job = NeoBatchScope.openJob();
      try {
        String key = NeoCalloutDiscardMemory.keyFor("T", "f", "v", NONE);
        row(true, () -> {
          assertFalse(skipsKey(key));
          NeoBatchScope.currentCalloutDiscardMemory().recordOutcome(key, NONE, NONE, false);
        });
        row(true, () -> assertTrue("row 2 reuses what row 1 learned", skipsKey(key)));
      } finally {
        NeoBatchScope.closeJob(job);
      }
      assertNull(NeoBatchScope.currentJob());
      NeoBatchScope.JobCarry next = NeoBatchScope.openJob();
      try {
        String key = NeoCalloutDiscardMemory.keyFor("T", "f", "v", NONE);
        row(true, () -> assertFalse("a new job starts empty", skipsKey(key)));
      } finally {
        NeoBatchScope.closeJob(next);
      }
    }
  }

  @Test
  public void testARowThatFailsHandsNothingToTheNextRows() {
    try (MockedStatic<GoFeatureFlags> flags = Mockito.mockStatic(GoFeatureFlags.class);
        MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {
      flags.when(() -> GoFeatureFlags.isEnabled(any(), any())).thenReturn(false);
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      when(dal.getSession()).thenReturn(mock(Session.class));
      AtomicInteger loads = new AtomicInteger();
      String key = NeoCalloutDiscardMemory.keyFor("T", "f", "v", NONE);
      NeoBatchScope.JobCarry job = NeoBatchScope.openJob();
      try {
        row(true, () -> NeoBatchScope.memoize("a.Owner|k|committed", () -> "ok"));
        row(false, () -> {
          NeoBatchScope.memoize("a.Owner|k|failed", () -> {
            loads.incrementAndGet();
            return "rolled-back";
          });
          NeoBatchScope.currentCalloutDiscardMemory().recordOutcome(key, NONE, NONE, false);
        });
        row(true, () -> {
          assertEquals("committed answer is a hit", "ok",
              NeoBatchScope.memoize("a.Owner|k|committed", () -> "reloaded"));
          NeoBatchScope.memoize("a.Owner|k|failed", () -> {
            loads.incrementAndGet();
            return "again";
          });
          assertFalse("the failed row's decision is dropped", skipsKey(key));
        });
        assertEquals("the failed row's answer is reloaded", 2, loads.get());
      } finally {
        NeoBatchScope.closeJob(job);
      }
    }
  }

  @Test
  public void testTheKillSwitchIsEvaluatedOncePerJobAndOnMeansNoMemory() {
    try (MockedStatic<GoFeatureFlags> flags = Mockito.mockStatic(GoFeatureFlags.class)) {
      AtomicInteger reads = new AtomicInteger();
      flags.when(() -> GoFeatureFlags.isEnabled(
          eq(GoFeatureFlags.FLAG_BATCH_CALLOUT_SKIP_DISABLED), any())).thenAnswer(i -> {
            reads.incrementAndGet();
            return false;
          });
      NeoBatchScope.JobCarry job = NeoBatchScope.openJob();
      try {
        for (int i = 0; i < 3; i++) {
          row(true, () -> assertNotNull(NeoBatchScope.currentCalloutDiscardMemory()));
        }
      } finally {
        NeoBatchScope.closeJob(job);
      }
      assertEquals(1, reads.get());

      flags.when(() -> GoFeatureFlags.isEnabled(
          eq(GoFeatureFlags.FLAG_BATCH_CALLOUT_SKIP_DISABLED), any())).thenReturn(true);
      NeoBatchScope.JobCarry off = NeoBatchScope.openJob();
      try {
        for (int i = 0; i < 2; i++) {
          row(true, () -> assertNull(NeoBatchScope.currentCalloutDiscardMemory()));
        }
      } finally {
        NeoBatchScope.closeJob(off);
      }
    }
  }

  @Test
  public void testOnlySessionIndependentValuesSurviveANewSession() {
    assertTrue(NeoBatchScope.isCarriable(null));
    assertTrue(NeoBatchScope.isCarriable("s"));
    assertTrue(NeoBatchScope.isCarriable(Boolean.TRUE));
    assertTrue(NeoBatchScope.isCarriable(3));
    assertTrue(NeoBatchScope.isCarriable(TimeUnit.SECONDS));
    assertFalse(NeoBatchScope.isCarriable(new Object()));
    assertFalse(NeoBatchScope.isCarriable(new ArrayList<String>()));

    try (MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class);
        MockedStatic<GoFeatureFlags> flags = Mockito.mockStatic(GoFeatureFlags.class)) {
      flags.when(() -> GoFeatureFlags.isEnabled(any(), any())).thenReturn(false);
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      AtomicReference<Session> session = new AtomicReference<>(mock(Session.class));
      when(dal.getSession()).thenAnswer(i -> session.get());
      AtomicInteger objectLoads = new AtomicInteger();
      NeoBatchScope.JobCarry job = NeoBatchScope.openJob();
      try {
        row(true, () -> {
          NeoBatchScope.memoize("a.Owner|str|1", () -> "id");
          NeoBatchScope.memoize("a.Owner|nil|1", () -> null);
          NeoBatchScope.memoize("a.Owner|obj|1", () -> {
            objectLoads.incrementAndGet();
            return new Object();
          });
        });
        assertEquals(Set.of("a.Owner|str|1", "a.Owner|nil|1"), job.memoAnswers().keySet());
        session.set(mock(Session.class)); // the job closed the session between the rows
        row(true, () -> {
          assertEquals("id", NeoBatchScope.memoize("a.Owner|str|1", () -> "other"));
          assertNull(NeoBatchScope.memoize("a.Owner|nil|1", () -> "other"));
          NeoBatchScope.memoize("a.Owner|obj|1", () -> {
            objectLoads.incrementAndGet();
            return new Object();
          });
        });
        assertEquals("the DAL-bound answer is a miss in a new session", 2, objectLoads.get());
      } finally {
        NeoBatchScope.closeJob(job);
      }
    }
  }

  /**
   * C4/C3: while the job keeps the DAL session open across committed rows, the next row reuses the
   * DAL objects the committed row loaded instead of querying them again; a row that rolled back
   * hands none of its own on.
   */
  @Test
  public void testDalAnswersOfACommittedRowAreReusedWhileItsSessionLives() {
    try (MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class);
        MockedStatic<GoFeatureFlags> flags = Mockito.mockStatic(GoFeatureFlags.class)) {
      flags.when(() -> GoFeatureFlags.isEnabled(any(), any())).thenReturn(false);
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      when(dal.getSession()).thenReturn(mock(Session.class));
      Object spec = new Object();
      AtomicInteger loads = new AtomicInteger();
      NeoBatchScope.JobCarry job = NeoBatchScope.openJob();
      try {
        row(true, () -> NeoBatchScope.memoize("a.Owner|spec|x", () -> {
          loads.incrementAndGet();
          return spec;
        }));
        row(false, () -> NeoBatchScope.memoize("a.Owner|spec|y", () -> {
          loads.incrementAndGet();
          return new Object();
        }));
        row(true, () -> {
          assertSame(spec, NeoBatchScope.memoize("a.Owner|spec|x", Object::new));
          NeoBatchScope.memoize("a.Owner|spec|y", () -> {
            loads.incrementAndGet();
            return new Object();
          });
        });
        assertEquals("x loaded once; y once in the failed row and again after it", 3, loads.get());
      } finally {
        NeoBatchScope.closeJob(job);
      }
    }
  }

  /**
   * The load time of a miss is summed in nanoseconds: three sub-millisecond loads must not each be
   * truncated to 0 ms, and a hit adds nothing.
   */
  @Test
  public void testMemoizeReportsLoadTimeOnMissesOnly() {
    try (MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      when(dal.getSession()).thenReturn(mock(Session.class));
      NeoBatchScope previous = NeoBatchScope.open(false);
      try {
        long spent = 0;
        for (String key : new String[] { "x", "y", "z" }) {
          long started = System.nanoTime();
          NeoBatchScope.memoize("a.Owner|slow|" + key, () -> {
            long until = System.nanoTime() + TimeUnit.MICROSECONDS.toNanos(400);
            while (System.nanoTime() < until) {
              Thread.onSpinWait();
            }
            return key;
          });
          spent += System.nanoTime() - started;
        }
        long loadAfterMisses = NeoBatchScope.currentMemoStats().get("a.Owner|slow")[2];
        assertTrue("three 400 us loads add up to at least 1.2 ms, got " + loadAfterMisses + " ns",
            loadAfterMisses >= TimeUnit.MICROSECONDS.toNanos(1200));
        assertTrue("the load time never exceeds the time spent in memoize",
            loadAfterMisses <= spent);
        NeoBatchScope.memoize("a.Owner|slow|x", () -> "reloaded");
        assertEquals("a hit adds no load time", loadAfterMisses,
            NeoBatchScope.currentMemoStats().get("a.Owner|slow")[2]);
      } finally {
        NeoBatchScope.close(previous);
      }
    }
  }

  @Test
  public void testASynchronousScopeIgnoresMarkCommitted() {
    NeoBatchScope previous = NeoBatchScope.open(false);
    try {
      NeoBatchScope.markCommitted();
      assertNull(NeoBatchScope.currentJob());
    } finally {
      NeoBatchScope.close(previous);
    }
  }

  /** What a job's committed rows learned dies with the job: the next job on the thread starts empty. */
  @Test
  public void testCloseJobClearsTheThreadAndTheNextJobStartsEmpty() {
    try (MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class);
        MockedStatic<GoFeatureFlags> flags = Mockito.mockStatic(GoFeatureFlags.class)) {
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      when(dal.getSession()).thenReturn(mock(Session.class));
      flags.when(() -> GoFeatureFlags.isEnabled(any(), any())).thenReturn(false);
      NeoBatchScope.JobCarry job = NeoBatchScope.openJob();
      row(true, () -> NeoBatchScope.memoize("a.Owner|str|1", () -> "id"));
      assertEquals(Set.of("a.Owner|str|1"), job.memoAnswers().keySet());

      NeoBatchScope.closeJob(job);

      assertNull(NeoBatchScope.currentJob());
      AtomicInteger loads = new AtomicInteger();
      NeoBatchScope.JobCarry next = NeoBatchScope.openJob();
      try {
        row(true, () -> NeoBatchScope.memoize("a.Owner|str|1", () -> "id" + loads.incrementAndGet()));
        assertEquals("the previous job's answer is not reused", 1, loads.get());
      } finally {
        NeoBatchScope.closeJob(next);
      }
    }
  }

  /**
   * {@code session.clear()} keeps the same session but detaches every DAL object in it: the memo
   * must reload such an answer instead of handing out a detached object whose lazy reads fail.
   */
  @Test
  public void testMemoizeReloadsADalObjectTheSessionNoLongerContains() {
    try (MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      Session session = mock(Session.class);
      when(dal.getSession()).thenReturn(session);
      AtomicInteger loads = new AtomicInteger();

      NeoBatchScope previous = NeoBatchScope.open(false);
      try {
        SFEntity first = NeoBatchScope.memoize("a.Owner|entity|x", () -> {
          loads.incrementAndGet();
          return mock(SFEntity.class);
        });
        when(session.contains(first)).thenReturn(false);
        SFEntity second = NeoBatchScope.memoize("a.Owner|entity|x", () -> {
          loads.incrementAndGet();
          return mock(SFEntity.class);
        });

        assertEquals("the detached answer is reloaded", 2, loads.get());
        assertNotSame(first, second);
        long[] stats = NeoBatchScope.currentMemoStats().get("a.Owner|entity");
        assertEquals("a reload is a miss, not a hit", 0, stats[0]);
        assertEquals(2, stats[1]);
      } finally {
        NeoBatchScope.close(previous);
      }
    }
  }

  @Test
  public void testMemoizeReusesADalObjectTheSessionStillContains() {
    try (MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      Session session = mock(Session.class);
      when(dal.getSession()).thenReturn(session);
      when(session.contains(any())).thenReturn(true);
      AtomicInteger loads = new AtomicInteger();

      NeoBatchScope previous = NeoBatchScope.open(false);
      try {
        SFEntity first = NeoBatchScope.memoize("a.Owner|entity|x", () -> {
          loads.incrementAndGet();
          return mock(SFEntity.class);
        });
        SFEntity second = NeoBatchScope.memoize("a.Owner|entity|x", () -> {
          loads.incrementAndGet();
          return mock(SFEntity.class);
        });

        assertEquals(1, loads.get());
        assertSame(first, second);
        long[] stats = NeoBatchScope.currentMemoStats().get("a.Owner|entity");
        assertEquals(1, stats[0]);
        assertEquals(1, stats[1]);
      } finally {
        NeoBatchScope.close(previous);
      }
    }
  }

  @Test
  public void testMemoizeReusesNonDalAnswersWithoutAskingTheSession() {
    try (MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      Session session = mock(Session.class);
      when(dal.getSession()).thenReturn(session);
      AtomicInteger loads = new AtomicInteger();

      NeoBatchScope previous = NeoBatchScope.open(false);
      try {
        for (int i = 0; i < 2; i++) {
          NeoBatchScope.memoize("a.Owner|text", () -> {
            loads.incrementAndGet();
            return "answer";
          });
          NeoBatchScope.memoize("a.Owner|flag", () -> {
            loads.incrementAndGet();
            return Boolean.TRUE;
          });
          NeoBatchScope.memoize("a.Owner|none", () -> {
            loads.incrementAndGet();
            return null;
          });
        }
        assertEquals("each non-DAL answer loads once", 3, loads.get());
        verify(session, never()).contains(any());
      } finally {
        NeoBatchScope.close(previous);
      }
    }
  }

  /** When the session cannot say whether it holds the object, today's behaviour is kept. */
  @Test
  public void testMemoizeKeepsTheOldAnswerWhenTheSessionCannotAnswerContains() {
    try (MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      Session session = mock(Session.class);
      when(session.contains(any())).thenThrow(new IllegalArgumentException("Not an entity"));
      when(dal.getSession()).thenReturn(session);
      AtomicInteger loads = new AtomicInteger();

      NeoBatchScope previous = NeoBatchScope.open(false);
      try {
        SFEntity first = NeoBatchScope.memoize("a.Owner|entity|x", () -> {
          loads.incrementAndGet();
          return mock(SFEntity.class);
        });
        assertSame("contains throws: the remembered object is returned", first,
            NeoBatchScope.memoize("a.Owner|entity|x", () -> mock(SFEntity.class)));
        assertEquals(1, loads.get());
      } finally {
        NeoBatchScope.close(previous);
      }
    }
  }

  @Test
  public void testMemoizeKeepsTheOldAnswerWhenThereIsNoSession() {
    try (MockedStatic<OBDal> dalMock = Mockito.mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      when(dal.getSession()).thenReturn(null);
      AtomicInteger loads = new AtomicInteger();

      NeoBatchScope previous = NeoBatchScope.open(false);
      try {
        SFEntity first = NeoBatchScope.memoize("a.Owner|entity|x", () -> {
          loads.incrementAndGet();
          return mock(SFEntity.class);
        });
        assertSame(first, NeoBatchScope.memoize("a.Owner|entity|x", () -> mock(SFEntity.class)));
        assertEquals(1, loads.get());
      } finally {
        NeoBatchScope.close(previous);
      }
    }
  }
}
