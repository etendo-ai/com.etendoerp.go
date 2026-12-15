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
 * All portions are Copyright (C) 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */

package com.etendoerp.go.schemaforge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.dal.core.DalUtil;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.security.OrganizationStructureProvider;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.common.currency.Currency;
import org.openbravo.model.common.businesspartner.BusinessPartner;
import org.openbravo.model.common.enterprise.Organization;
import org.openbravo.model.common.invoice.Invoice;
import org.openbravo.model.common.invoice.InvoiceLine;
import org.openbravo.model.common.order.OrderLine;
import org.openbravo.model.materialmgmt.transaction.ShipmentInOutLine;

import com.etendoerp.go.schemaforge.PurchaseInvoiceMatchingPlanner.Kind;
import com.etendoerp.go.schemaforge.PurchaseInvoiceMatchingPlanner.Ledger;
import com.etendoerp.go.schemaforge.PurchaseInvoiceMatchingPlanner.Line;
import com.etendoerp.go.schemaforge.PurchaseInvoiceMatchingPlanner.LinePlan;
import com.etendoerp.go.schemaforge.PurchaseInvoiceMatchingPlanner.Segment;
import com.etendoerp.go.schemaforge.PurchaseInvoiceMatchingPlanner.Source;
import com.etendoerp.go.schemaforge.PurchaseInvoiceMatchingService.Header;
import com.etendoerp.go.schemaforge.PurchaseInvoiceMatchingService.LineRow;
import com.etendoerp.go.schemaforge.PurchaseInvoiceMatchingService.Outcome;

/**
 * The orchestration of the purchase auto-matching: which lines take part, what is read, locked and
 * re-read, what is handed to the planner and to the write, the single retry of the lock phase on a
 * deadlock, and that any other failure propagates. The reads, the lock and the write are the
 * package-private seams of the class, stubbed here; their SQL and their DAL effects are proven on
 * a real database in {@code PurchaseInvoiceMatchingIntegrationTest}.
 *
 * @covers com.etendoerp.go.schemaforge.PurchaseInvoiceMatchingService
 */
public class PurchaseInvoiceMatchingServiceTest {

  private static final Header HEADER = new Header("INV", "C1", "ORG", "BP", "EUR", 2);

  private MockedStatic<OBContext> contextStatic;
  private MockedStatic<DocumentLineImport> lockStatic;

  @Before
  public void setUp() {
    contextStatic = Mockito.mockStatic(OBContext.class);
    lockStatic = Mockito.mockStatic(DocumentLineImport.class);
  }

  @After
  public void tearDown() {
    lockStatic.close();
    contextStatic.close();
  }

  /** The action of {@link #assertThrows}: may throw anything. */
  @FunctionalInterface
  private interface Action {
    void run() throws Exception;
  }

  /** Runs {@code action} and returns the {@code type} it throws; fails when it throws none. */
  private static <T extends Throwable> T assertThrows(Class<T> type, Action action) {
    try {
      action.run();
    } catch (Throwable t) {
      if (type.isInstance(t)) {
        return type.cast(t);
      }
      throw new AssertionError("expected " + type.getSimpleName() + " but got " + t, t);
    }
    throw new AssertionError("expected " + type.getSimpleName() + " but nothing was thrown");
  }

  private static BigDecimal q(String value) {
    return new BigDecimal(value);
  }

  // ── fixtures ───────────────────────────────────────────────────────────────────────────────

  /** An eligible item line: active, stocked item, unit set, no links. */
  private static LineRow item(String id, long lineNo, String qty) {
    return new LineRow(id, lineNo, true, "P1", "I", "U1", q(qty), q("5"), null, null, null, null);
  }

  private static LineRow linked(String id, long lineNo, String qty, String receiptLine,
      String orderLine, String receiptOrderLine) {
    return new LineRow(id, lineNo, true, "P1", "I", "U1", q(qty), q("5"), null, receiptLine,
        orderLine, receiptOrderLine);
  }

  private static Source receipt(String id, String pending, String orderLine, String orderPending) {
    return new Source(Kind.RECEIPT, id, "R-" + id, 10, "P1", "U1", q(pending), orderLine,
        orderPending == null ? null : q(orderPending), q("5"));
  }

  private static Source order(String id, String pending) {
    return new Source(Kind.ORDER, id, "O-" + id, 10, "P1", "U1", q(pending), null, null, q("5"));
  }

  /**
   * A service whose seams answer from the arguments: {@code first} for the unlocked read and
   * {@code afterLock} for the read after the lock.
   */
  private PurchaseInvoiceMatchingService service(List<LineRow> rows, List<Source> firstReceipts,
      List<Source> firstOrders, List<Source> receiptsAfterLock, List<Source> ordersAfterLock)
      throws Exception {
    PurchaseInvoiceMatchingService service = spy(new PurchaseInvoiceMatchingService());
    doNothing().when(service).flush();
    doReturn(rows).when(service).readLines("INV");
    doReturn(List.of("ORG")).when(service).candidateOrganizations(any());
    doAnswer(inv -> inv.getArgument(3) == null ? firstReceipts : receiptsAfterLock)
        .when(service).readReceipts(any(), anyCollection(), anyCollection(), any());
    doAnswer(inv -> inv.getArgument(3) == null ? firstOrders : ordersAfterLock)
        .when(service).readOrders(any(), anyCollection(), anyCollection(), any());
    doNothing().when(service).lock(anyCollection(), anyCollection());
    doReturn(0).when(service).apply(any(), any(), any());
    return service;
  }

  private PurchaseInvoiceMatchingService service(List<LineRow> rows, List<Source> receipts,
      List<Source> orders) throws Exception {
    return service(rows, receipts, orders, receipts, orders);
  }

  @SuppressWarnings("unchecked")
  private static List<LinePlan> plansPassedToApply(PurchaseInvoiceMatchingService service) {
    ArgumentCaptor<List<LinePlan>> plans = ArgumentCaptor.forClass(List.class);
    verify(service).apply(any(), any(), plans.capture());
    return plans.getValue();
  }

  // ── LineRow.isEligible ─────────────────────────────────────────────────────────────────────

  @Test
  public void anActiveStockedItemWithQuantityAndNoLinkIsEligible() {
    assertTrue(item("L1", 10, "5").isEligible());
  }

  @Test
  public void aServiceOrAChargeOrAnAccountLineIsNotEligible() {
    LineRow service = new LineRow("L", 10, true, "P1", "S", "U1", q("5"), q("5"), null, null, null,
        null);
    LineRow expense = new LineRow("L", 10, true, "P1", "E", "U1", q("5"), q("5"), null, null, null,
        null);
    LineRow charge = new LineRow("L", 10, true, null, null, null, q("1"), q("5"), "CHARGE", null,
        null, null);
    LineRow chargeWithProduct = new LineRow("L", 10, true, "P1", "I", "U1", q("1"), q("5"),
        "CHARGE", null, null, null);

    assertFalse(service.isEligible());
    assertFalse(expense.isEligible());
    assertFalse(charge.isEligible());
    assertFalse(chargeWithProduct.isEligible());
  }

  @Test
  public void theTotalDiscountLineIsNotEligible() {
    LineRow discount = new LineRow("L", 10, true, TotalDiscountService.DISCOUNT_PRODUCT_ID, "I",
        "U1", q("1"), q("-5"), null, null, null, null);

    assertFalse(discount.isEligible());
  }

  @Test
  public void aLineWithNoPositiveQuantityOrNoUnitOrInactiveIsNotEligible() {
    assertFalse(item("L", 10, "0").isEligible());
    assertFalse(item("L", 10, "-2").isEligible());
    assertFalse(new LineRow("L", 10, true, "P1", "I", "U1", null, q("5"), null, null, null, null)
        .isEligible());
    assertFalse(new LineRow("L", 10, true, "P1", "I", null, q("5"), q("5"), null, null, null, null)
        .isEligible());
    assertFalse(new LineRow("L", 10, false, "P1", "I", "U1", q("5"), q("5"), null, null, null, null)
        .isEligible());
  }

  @Test
  public void aLineAlreadyCarryingEitherLinkIsNeverTouched() {
    assertFalse(linked("L", 10, "5", "RL1", null, null).isEligible());
    assertFalse(linked("L", 10, "5", null, "OL1", null).isEligible());
    assertFalse(linked("L", 10, "5", "RL1", "OL1", "OL1").isEligible());
  }

  // ── run: what takes part and what is skipped ───────────────────────────────────────────────

  @Test
  public void anInvoiceWithoutVendorOrCurrencyIsLeftAlone() throws Exception {
    PurchaseInvoiceMatchingService service = service(List.of(item("L1", 10, "5")),
        List.of(receipt("R1", "5", null, null)), List.of());

    assertSame(Outcome.NONE,
        service.run(new Header("INV", "C1", "ORG", null, "EUR", 2)));
    assertSame(Outcome.NONE, service.run(new Header("INV", "C1", "ORG", "BP", null, 2)));

    verify(service, never()).readLines(anyString());
    contextStatic.verifyNoInteractions();
  }

  @Test
  public void runsInAdminModeAndRestoresItWhateverHappens() throws Exception {
    PurchaseInvoiceMatchingService service = service(List.of(), List.of(), List.of());
    service.run(HEADER);

    contextStatic.verify(() -> OBContext.setAdminMode(false));
    contextStatic.verify(OBContext::restorePreviousMode);

    PurchaseInvoiceMatchingService failing = service(List.of(item("L1", 10, "5")),
        List.of(receipt("R1", "5", null, null)), List.of());
    doThrow(new IllegalStateException("boom")).when(failing).apply(any(), any(), any());
    assertThrows(IllegalStateException.class, () -> failing.run(HEADER));

    contextStatic.verify(OBContext::restorePreviousMode, times(2));
  }

  @Test
  public void anInvoiceWithNoEligibleLineReadsNoCandidateAndWritesNothing() throws Exception {
    LineRow service = new LineRow("L1", 10, true, "P1", "S", "U1", q("5"), q("5"), null, null,
        null, null);
    PurchaseInvoiceMatchingService svc = service(List.of(service), List.of(receipt("R1", "5",
        null, null)), List.of());

    assertSame(Outcome.NONE, svc.run(HEADER));

    verify(svc, never()).readReceipts(any(), anyCollection(), anyCollection(), any());
    verify(svc, never()).readOrders(any(), anyCollection(), anyCollection(), any());
    verify(svc, never()).lock(anyCollection(), anyCollection());
    verify(svc, never()).apply(any(), any(), any());
  }

  @Test
  public void aServiceLineNextToAnItemOnlyTheItemTakesPart() throws Exception {
    LineRow serviceLine = new LineRow("LS", 20, true, "P2", "S", "U1", q("5"), q("5"), null,
        null, null, null);
    PurchaseInvoiceMatchingService svc = service(List.of(item("L1", 10, "5"), serviceLine),
        List.of(receipt("R1", "5", null, null)), List.of());

    Outcome outcome = svc.run(HEADER);

    assertEquals(1, outcome.linkedLines);
    List<LinePlan> plans = plansPassedToApply(svc);
    assertEquals(1, plans.size());
    assertEquals("L1", plans.get(0).line.id);
  }

  @Test
  public void aSecondRunOnAnAlreadyMatchedAndSplitInvoiceIsANoOp() throws Exception {
    // After the first run the invoice holds a 60 + 40 split, each piece linked to its receipt line.
    PurchaseInvoiceMatchingService svc = service(List.of(
        linked("L1", 10, "60", "RL1", "OL1", "OL1"), linked("L2", 11, "40", "RL2", "OL1", "OL1")),
        List.of(receipt("RL1", "60", "OL1", "100"), receipt("RL2", "40", "OL1", "100")), List.of());

    assertSame(Outcome.NONE, svc.run(HEADER));

    verify(svc, never()).lock(anyCollection(), anyCollection());
    verify(svc, never()).apply(any(), any(), any());
    verify(svc, never()).readReceipts(any(), anyCollection(), anyCollection(), any());
  }

  @Test
  public void noReadableOrganizationInTheInvoiceTreeMeansNothingToMatch() throws Exception {
    PurchaseInvoiceMatchingService svc = service(List.of(item("L1", 10, "5")),
        List.of(receipt("R1", "5", null, null)), List.of());
    doReturn(List.of()).when(svc).candidateOrganizations(any());

    assertSame(Outcome.NONE, svc.run(HEADER));

    verify(svc, never()).readReceipts(any(), anyCollection(), anyCollection(), any());
    verify(svc, never()).apply(any(), any(), any());
  }

  @Test
  public void noCandidateAtAllLocksAndWritesNothing() throws Exception {
    PurchaseInvoiceMatchingService svc = service(List.of(item("L1", 10, "5")), List.of(),
        List.of());

    assertSame(Outcome.NONE, svc.run(HEADER));

    verify(svc, never()).lock(anyCollection(), anyCollection());
    verify(svc, never()).apply(any(), any(), any());
  }

  @Test
  public void candidatesThatDisappearAfterTheLockLeaveNothingToWrite() throws Exception {
    PurchaseInvoiceMatchingService svc = service(List.of(item("L1", 10, "5")),
        List.of(receipt("R1", "5", null, null)), List.of(), List.of(), List.of());

    assertSame(Outcome.NONE, svc.run(HEADER));

    verify(svc).lock(anyCollection(), anyCollection());
    verify(svc, never()).apply(any(), any(), any());
  }

  // ── run: the read, lock, re-read, plan, write sequence ─────────────────────────────────────

  @Test
  public void theSequenceIsFlushReadLockReReadThenWrite() throws Exception {
    PurchaseInvoiceMatchingService svc = service(List.of(item("L1", 10, "100")),
        List.of(receipt("R1", "100", "OL1", "100")), List.of(order("OL9", "50")));

    Outcome outcome = svc.run(HEADER);

    assertEquals(1, outcome.linkedLines);
    assertEquals(0, outcome.addedLines);
    InOrder sequence = inOrder(svc);
    sequence.verify(svc).flush();
    sequence.verify(svc).readLines("INV");
    sequence.verify(svc).candidateOrganizations(HEADER);
    sequence.verify(svc).readReceipts(eq(HEADER), eq(List.of("ORG")), eq(List.of("P1")), eq(null));
    sequence.verify(svc).readOrders(eq(HEADER), eq(List.of("ORG")), eq(List.of("P1")), eq(null));
    sequence.verify(svc).lock(anyCollection(), anyCollection());
    sequence.verify(svc).readReceipts(eq(HEADER), eq(List.of("ORG")), eq(List.of("P1")),
        eq(Set.of("R1")));
    sequence.verify(svc).readOrders(eq(HEADER), eq(List.of("ORG")), eq(List.of("P1")),
        eq(Set.of("OL1", "OL9")));
    sequence.verify(svc).apply(eq(HEADER), any(), any());
  }

  @Test
  public void itLocksTheReceiptLinesAndEveryOrderLineTheyDrawOn() throws Exception {
    PurchaseInvoiceMatchingService svc = service(List.of(item("L1", 10, "100")),
        List.of(receipt("R1", "50", "OL1", "50"), receipt("R2", "50", "OL2", "50")),
        List.of(order("OL3", "10")));

    svc.run(HEADER);

    ArgumentCaptor<java.util.Collection<String>> receipts = captorOfIds();
    ArgumentCaptor<java.util.Collection<String>> orders = captorOfIds();
    verify(svc).lock(receipts.capture(), orders.capture());
    assertEquals(Set.of("R1", "R2"), new LinkedHashSet<>(receipts.getValue()));
    assertEquals("the order lines of the receipts and the order candidates",
        Set.of("OL1", "OL2", "OL3"), new LinkedHashSet<>(orders.getValue()));
  }

  @SuppressWarnings("unchecked")
  private static ArgumentCaptor<java.util.Collection<String>> captorOfIds() {
    return ArgumentCaptor.forClass(java.util.Collection.class);
  }

  @Test
  public void whatIsPlannedIsWhatTheReReadAfterTheLockShows() throws Exception {
    // Unlocked: 100 pending. Another transaction took 70 before the lock: the plan sees 30.
    PurchaseInvoiceMatchingService svc = service(List.of(item("L1", 10, "100")),
        List.of(receipt("R1", "100", null, null)), List.of(),
        List.of(receipt("R1", "30", null, null)), List.of());

    svc.run(HEADER);

    LinePlan plan = plansPassedToApply(svc).get(0);
    assertEquals(1, plan.segments.size());
    assertEquals(0, q("30").compareTo(plan.segments.get(0).quantity));
    assertEquals(0, q("70").compareTo(plan.remainder));
  }

  @Test
  public void aSplitReportsTheLinesTheWriteAdded() throws Exception {
    PurchaseInvoiceMatchingService svc = service(List.of(item("L1", 10, "100")),
        List.of(receipt("R1", "60", null, null), receipt("R2", "40", null, null)), List.of());
    doReturn(1).when(svc).apply(any(), any(), any());

    Outcome outcome = svc.run(HEADER);

    assertEquals(1, outcome.linkedLines);
    assertEquals(1, outcome.addedLines);
    assertEquals(2, plansPassedToApply(svc).get(0).segments.size());
  }

  @Test
  public void twoLinesOfTheInvoiceShareOneLedgerAgainstTheSameReceiptLine() throws Exception {
    PurchaseInvoiceMatchingService svc = service(
        List.of(item("L1", 10, "60"), item("L2", 20, "60")),
        List.of(receipt("R1", "100", null, null)), List.of());

    svc.run(HEADER);

    List<LinePlan> plans = plansPassedToApply(svc);
    assertEquals(2, plans.size());
    assertEquals(0, q("60").compareTo(plans.get(0).segments.get(0).quantity));
    assertEquals(0, q("40").compareTo(plans.get(1).segments.get(0).quantity));
    assertEquals(0, q("20").compareTo(plans.get(1).remainder));
  }

  @Test
  public void aLineThatAlreadyHoldsALinkOfTheSameInvoiceSeedsTheLedger() throws Exception {
    // L1 was linked (by CRUD, say) to R1 for 60; L2 is new and finds only 40 of R1.
    PurchaseInvoiceMatchingService svc = service(
        List.of(linked("L1", 10, "60", "R1", null, "OL1"), item("L2", 20, "60")),
        List.of(receipt("R1", "100", "OL1", "100")), List.of());

    svc.run(HEADER);

    LinePlan plan = plansPassedToApply(svc).get(0);
    assertEquals("L2", plan.line.id);
    assertEquals(0, q("40").compareTo(plan.segments.get(0).quantity));
    assertEquals(0, q("20").compareTo(plan.remainder));
  }

  @Test
  public void anOrderOnlyLinkOfTheSameInvoiceSeedsTheOrderLine() throws Exception {
    PurchaseInvoiceMatchingService svc = service(
        List.of(linked("L1", 10, "80", null, "OL1", null), item("L2", 20, "50")),
        List.of(), List.of(order("OL1", "100")));

    svc.run(HEADER);

    LinePlan plan = plansPassedToApply(svc).get(0);
    assertEquals(0, q("20").compareTo(plan.segments.get(0).quantity));
    assertEquals(0, q("30").compareTo(plan.remainder));
  }

  @Test
  public void anInactiveOrZeroQuantityLinkDoesNotSeedTheLedger() throws Exception {
    LineRow inactive = new LineRow("L1", 10, false, "P1", "I", "U1", q("60"), q("5"), null, "R1",
        null, "OL1");
    LineRow zero = linked("L0", 5, "0", "R1", null, "OL1");
    PurchaseInvoiceMatchingService svc = service(List.of(zero, inactive, item("L2", 20, "100")),
        List.of(receipt("R1", "100", "OL1", "100")), List.of());

    svc.run(HEADER);

    LinePlan plan = plansPassedToApply(svc).get(0);
    assertTrue(plan.isWhole());
  }

  @Test
  public void aReceiptCoveredByAnOrderOnlyInvoiceIsNotInvoicedAgain() throws Exception {
    // The double-invoicing case end to end through the service: the receipt shows 100 pending
    // while its order line was already invoiced (order pending 0). Nothing may be written.
    PurchaseInvoiceMatchingService svc = service(List.of(item("L1", 10, "100")),
        List.of(receipt("R1", "100", "OL1", "0")), List.of());

    assertSame(Outcome.NONE, svc.run(HEADER));

    verify(svc, never()).apply(any(), any(), any());
  }

  // ── run: failures ──────────────────────────────────────────────────────────────────────────

  @Test
  public void aSqlFailureWhileReadingBecomesAnIllegalStateAndKeepsTheCause() throws Exception {
    PurchaseInvoiceMatchingService svc = service(List.of(), List.of(), List.of());
    SQLException cause = new SQLException("read failed", "08006");
    doThrow(cause).when(svc).readLines("INV");

    IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> svc.run(HEADER));

    assertSame(cause, thrown.getCause());
    assertTrue(thrown.getMessage(), thrown.getMessage().contains("read failed"));
    contextStatic.verify(OBContext::restorePreviousMode);
  }

  @Test
  public void aFailureOfTheWritePhasePropagatesAndIsNeverRetried() throws Exception {
    PurchaseInvoiceMatchingService svc = service(List.of(item("L1", 10, "5")),
        List.of(receipt("R1", "5", null, null)), List.of());
    IllegalStateException failure = new IllegalStateException("write failed");
    doThrow(failure).when(svc).apply(any(), any(), any());

    IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> svc.run(HEADER));

    assertSame(failure, thrown);
    verify(svc, times(1)).lock(anyCollection(), anyCollection());
    verify(svc, times(1)).apply(any(), any(), any());
  }

  @Test
  public void aDeadlockAfterTheLockPhaseIsNotRetried() throws Exception {
    // Only the lock phase is safe to retry: a 40P01 while re-reading (after the locks were
    // taken) or later is a failure of the whole confirm.
    PurchaseInvoiceMatchingService svc = service(List.of(item("L1", 10, "5")),
        List.of(receipt("R1", "5", null, null)), List.of());
    doAnswer(inv -> {
      if (inv.getArgument(3) != null) {
        throw new SQLException("deadlock detected", "40P01");
      }
      return List.of(receipt("R1", "5", null, null));
    }).when(svc).readReceipts(any(), anyCollection(), anyCollection(), any());

    IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> svc.run(HEADER));

    assertEquals("40P01", ((SQLException) thrown.getCause()).getSQLState());
    verify(svc, times(1)).lock(anyCollection(), anyCollection());
    verify(svc, never()).apply(any(), any(), any());
  }

  // ── lock and the retry of the lock phase ───────────────────────────────────────────────────

  private static Connection connectionWithSavepoints(List<Savepoint> savepoints) throws Exception {
    return lockConnection(savepoints, "0", new ArrayList<>(), new ArrayList<>());
  }

  /**
   * A connection for the lock phase: savepoints are recorded, {@code current_setting('lock_timeout')}
   * answers {@code previousTimeout}, and every {@code set_config('lock_timeout', ?, true)} value is
   * added to {@code timeouts} (and as {@code set:<value>} to {@code events}, with the savepoint
   * calls as {@code savepoint} / {@code rollback} / {@code release}).
   */
  private static Connection lockConnection(List<Savepoint> savepoints, String previousTimeout,
      List<String> timeouts, List<String> events) throws Exception {
    Connection conn = mock(Connection.class);
    when(conn.setSavepoint()).thenAnswer(inv -> {
      Savepoint savepoint = mock(Savepoint.class);
      savepoints.add(savepoint);
      events.add("savepoint");
      return savepoint;
    });
    doAnswer(inv -> events.add("rollback")).when(conn).rollback(any(Savepoint.class));
    doAnswer(inv -> events.add("release")).when(conn).releaseSavepoint(any(Savepoint.class));
    java.sql.Statement currentSetting = mock(java.sql.Statement.class);
    ResultSet current = mock(ResultSet.class);
    when(current.next()).thenReturn(true);
    when(current.getString(1)).thenReturn(previousTimeout);
    when(currentSetting.executeQuery(anyString())).thenReturn(current);
    when(conn.createStatement()).thenReturn(currentSetting);
    when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
      String sql = inv.getArgument(0);
      assertTrue(sql, sql.contains("set_config('lock_timeout', ?, true)"));
      PreparedStatement ps = mock(PreparedStatement.class);
      doAnswer(set -> {
        timeouts.add(set.getArgument(1));
        events.add("set:" + set.getArgument(1));
        return null;
      }).when(ps).setString(eq(1), anyString());
      ResultSet rs = mock(ResultSet.class);
      when(rs.next()).thenReturn(true);
      when(ps.executeQuery()).thenReturn(rs);
      return ps;
    });
    return conn;
  }

  @Test
  public void lockTakesTheReceiptLinesThenTheOrderLinesInsideASavepoint() throws Exception {
    List<Savepoint> savepoints = new ArrayList<>();
    Connection conn = connectionWithSavepoints(savepoints);
    PurchaseInvoiceMatchingService svc = spy(new PurchaseInvoiceMatchingService());
    doReturn(conn).when(svc).connection();
    List<String> receipts = List.of("R1", "R2");
    List<String> orders = List.of("O1");

    svc.lock(receipts, orders);

    InOrder sequence = inOrder(conn);
    sequence.verify(conn).setSavepoint();
    lockStatic.verify(() -> DocumentLineImport.lockInOutLines(receipts));
    lockStatic.verify(() -> DocumentLineImport.lockOrderLines(orders));
    sequence.verify(conn).releaseSavepoint(savepoints.get(0));
    verify(conn, never()).rollback(any(Savepoint.class));
  }

  @Test
  public void aDeadlockWhileLockingIsRetriedOnceAndTheSecondAttemptSucceeds() throws Exception {
    List<Savepoint> savepoints = new ArrayList<>();
    Connection conn = connectionWithSavepoints(savepoints);
    PurchaseInvoiceMatchingService svc = spy(new PurchaseInvoiceMatchingService());
    doReturn(conn).when(svc).connection();
    AtomicInteger attempts = new AtomicInteger();
    lockStatic.when(() -> DocumentLineImport.lockInOutLines(any())).thenAnswer(inv -> {
      if (attempts.incrementAndGet() == 1) {
        throw new SQLException("deadlock detected", "40P01");
      }
      return null;
    });

    svc.lock(List.of("R1"), List.of("O1"));

    assertEquals(2, attempts.get());
    assertEquals("one savepoint per attempt", 2, savepoints.size());
    verify(conn).rollback(savepoints.get(0));
    verify(conn).releaseSavepoint(savepoints.get(1));
    lockStatic.verify(() -> DocumentLineImport.lockOrderLines(any()), times(1));
  }

  @Test
  public void aWholeRunSurvivesADeadlockOnTheFirstLockAttempt() throws Exception {
    List<Savepoint> savepoints = new ArrayList<>();
    Connection conn = connectionWithSavepoints(savepoints);
    PurchaseInvoiceMatchingService svc = service(List.of(item("L1", 10, "5")),
        List.of(receipt("R1", "5", null, null)), List.of());
    doReturn(conn).when(svc).connection();
    doCallRealLock(svc);
    AtomicInteger attempts = new AtomicInteger();
    lockStatic.when(() -> DocumentLineImport.lockInOutLines(any())).thenAnswer(inv -> {
      if (attempts.incrementAndGet() == 1) {
        throw new SQLException("could not obtain lock", "55P03");
      }
      return null;
    });

    Outcome outcome = svc.run(HEADER);

    assertEquals(2, attempts.get());
    assertEquals(1, outcome.linkedLines);
    verify(svc).apply(any(), any(), any());
  }

  private static void doCallRealLock(PurchaseInvoiceMatchingService svc) throws Exception {
    doAnswer(Mockito.CALLS_REAL_METHODS).when(svc).lock(anyCollection(), anyCollection());
  }

  @Test
  public void runWithRetryRunsTheActionOnceWhenItSucceeds() throws Exception {
    List<Savepoint> savepoints = new ArrayList<>();
    Connection conn = connectionWithSavepoints(savepoints);
    AtomicInteger runs = new AtomicInteger();

    PurchaseInvoiceMatchingService.runWithRetry(conn, runs::incrementAndGet);

    assertEquals(1, runs.get());
    verify(conn).releaseSavepoint(savepoints.get(0));
    verify(conn, never()).rollback(any(Savepoint.class));
  }

  @Test
  public void runWithRetryRetriesEachRetriableStateExactlyOnce() throws Exception {
    for (String state : new String[] {PurchaseInvoiceMatchingService.SQLSTATE_DEADLOCK,
        PurchaseInvoiceMatchingService.SQLSTATE_SERIALIZATION,
        PurchaseInvoiceMatchingService.SQLSTATE_LOCK_NOT_AVAILABLE}) {
      List<Savepoint> savepoints = new ArrayList<>();
      Connection conn = connectionWithSavepoints(savepoints);
      AtomicInteger runs = new AtomicInteger();

      PurchaseInvoiceMatchingService.runWithRetry(conn, () -> {
        if (runs.incrementAndGet() == 1) {
          throw new SQLException("retry me", state);
        }
      });

      assertEquals(state, 2, runs.get());
      verify(conn).rollback(savepoints.get(0));
    }
  }

  @Test
  public void aSecondRetriableFailureIsNotRetriedAgain() throws Exception {
    Connection conn = connectionWithSavepoints(new ArrayList<>());
    AtomicInteger runs = new AtomicInteger();
    SQLException last = new SQLException("still deadlocked", "40P01");

    SQLException thrown = assertThrows(SQLException.class,
        () -> PurchaseInvoiceMatchingService.runWithRetry(conn, () -> {
          runs.incrementAndGet();
          throw last;
        }));

    assertSame(last, thrown);
    assertEquals(PurchaseInvoiceMatchingService.LOCK_ATTEMPTS, runs.get());
    assertEquals("one retry in all", 2, runs.get());
  }

  @Test
  public void aNonRetriableFailurePropagatesAtOnceWithoutRollingBackTheSavepoint() throws Exception {
    Connection conn = connectionWithSavepoints(new ArrayList<>());
    AtomicInteger runs = new AtomicInteger();
    SQLException constraint = new SQLException("duplicate key", "23505");

    SQLException thrown = assertThrows(SQLException.class,
        () -> PurchaseInvoiceMatchingService.runWithRetry(conn, () -> {
          runs.incrementAndGet();
          throw constraint;
        }));

    assertSame(constraint, thrown);
    assertEquals(1, runs.get());
    verify(conn, never()).rollback(any(Savepoint.class));
  }

  // ── isRetriable ────────────────────────────────────────────────────────────────────────────

  @Test
  public void onlyDeadlockSerializationAndLockTimeoutAreRetriable() {
    assertTrue(PurchaseInvoiceMatchingService.isRetriable(new SQLException("x", "40P01")));
    assertTrue(PurchaseInvoiceMatchingService.isRetriable(new SQLException("x", "40001")));
    assertTrue(PurchaseInvoiceMatchingService.isRetriable(new SQLException("x", "55P03")));
    assertFalse(PurchaseInvoiceMatchingService.isRetriable(new SQLException("x", "23505")));
    assertFalse(PurchaseInvoiceMatchingService.isRetriable(new SQLException("x", "57014")));
    assertFalse(PurchaseInvoiceMatchingService.isRetriable(new SQLException("x")));
    assertFalse(PurchaseInvoiceMatchingService.isRetriable(new IllegalStateException("x")));
  }

  @Test
  public void aRetriableCauseBuriedInAWrapperIsStillRetriable() {
    Throwable wrapped = new RuntimeException("could not lock",
        new IllegalStateException("inner", new SQLException("deadlock", "40P01")));

    assertTrue(PurchaseInvoiceMatchingService.isRetriable(wrapped));
  }

  @Test
  public void aSelfReferencingCauseDoesNotLoopForever() {
    RuntimeException selfCaused = new RuntimeException("loop") {
      @Override
      public synchronized Throwable getCause() {
        return this;
      }
    };

    assertFalse(PurchaseInvoiceMatchingService.isRetriable(selfCaused));
  }

  // ── candidate organizations ────────────────────────────────────────────────────────────────

  @Test
  public void candidatesAreInTheInvoiceTreeAndReadableByTheRoleNotInEitherAlone() {
    OBContext context = mock(OBContext.class);
    OrganizationStructureProvider osp = mock(OrganizationStructureProvider.class);
    contextStatic.when(OBContext::getOBContext).thenReturn(context);
    when(context.getOrganizationStructureProvider("C1")).thenReturn(osp);
    when(osp.getNaturalTree("ORG")).thenReturn(Set.of("ORG", "CHILD", "NOT-READABLE"));
    when(context.getReadableOrganizations()).thenReturn(
        new String[] {"CHILD", "ORG", "OUTSIDE-THE-TREE"});

    List<String> orgs = new PurchaseInvoiceMatchingService().candidateOrganizations(HEADER);

    assertEquals("sorted, the intersection only", List.of("CHILD", "ORG"), orgs);
  }

  @Test
  public void aRoleThatReadsNothingOfTheTreeHasNoCandidateOrganization() {
    OBContext context = mock(OBContext.class);
    OrganizationStructureProvider osp = mock(OrganizationStructureProvider.class);
    contextStatic.when(OBContext::getOBContext).thenReturn(context);
    when(context.getOrganizationStructureProvider("C1")).thenReturn(osp);
    when(osp.getNaturalTree("ORG")).thenReturn(Set.of("ORG"));
    when(context.getReadableOrganizations()).thenReturn(new String[] {"OTHER-ORG"});

    assertTrue(new PurchaseInvoiceMatchingService().candidateOrganizations(HEADER).isEmpty());
  }

  // ── the candidate queries: what is bound, what is filtered ─────────────────────────────────

  private static ResultSet rows(String[][] data, String... columns) throws SQLException {
    ResultSet rs = mock(ResultSet.class);
    int[] cursor = {-1};
    when(rs.next()).thenAnswer(i -> ++cursor[0] < data.length);
    for (int c = 0; c < columns.length; c++) {
      final int column = c;
      when(rs.getString(columns[c])).thenAnswer(i -> data[cursor[0]][column]);
      when(rs.getLong(columns[c])).thenAnswer(i -> Long.parseLong(data[cursor[0]][column]));
      when(rs.getBigDecimal(columns[c])).thenAnswer(i -> data[cursor[0]][column] == null ? null
          : new BigDecimal(data[cursor[0]][column]));
    }
    return rs;
  }

  /** A connection whose single prepared statement answers {@code rs}; the SQL is captured. */
  private static Connection queryConnection(ResultSet rs, PreparedStatement ps, String[] sql)
      throws SQLException {
    Connection conn = mock(Connection.class);
    when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
      sql[0] = inv.getArgument(0);
      return ps;
    });
    when(conn.createArrayOf(eq("varchar"), any())).thenAnswer(
        inv -> mock(java.sql.Array.class));
    when(ps.executeQuery()).thenReturn(rs);
    return conn;
  }

  @Test
  public void readReceiptsBindsClientOrgsVendorProductsAndCurrencyAndMapsTheRows()
      throws Exception {
    ResultSet rs = rows(new String[][] {{"RL1", "ALB-1", "10", "P1", "U1", "OL1", "40", "100",
        "5.5"}}, "id", "documentno", "line", "product_id", "uom_id", "orderline_id", "pending",
        "order_pending", "price");
    PreparedStatement ps = mock(PreparedStatement.class);
    String[] sql = new String[1];
    Connection conn = queryConnection(rs, ps, sql);
    PurchaseInvoiceMatchingService svc = spy(new PurchaseInvoiceMatchingService());
    doReturn(conn).when(svc).connection();

    List<Source> sources = svc.readReceipts(HEADER, List.of("ORG", "CHILD"), List.of("P1"), null);

    assertEquals(1, sources.size());
    Source source = sources.get(0);
    assertEquals(Kind.RECEIPT, source.kind);
    assertEquals("RL1", source.id);
    assertEquals("ALB-1", source.documentNo);
    assertEquals("OL1", source.orderLineId);
    assertEquals(0, q("40").compareTo(source.pending));
    assertEquals(0, q("100").compareTo(source.orderPending));
    assertEquals(0, q("5.5").compareTo(source.price));
    verify(ps).setString(1, "C1");
    verify(ps).setString(3, "BP");
    verify(ps).setString(5, "EUR");
    verify(conn).createArrayOf("varchar", new String[] {"ORG", "CHILD"});
    verify(conn).createArrayOf("varchar", new String[] {"P1"});
    // purchase side, completed, not a return, the role's organizations, currency of the order line
    // (or the receipt's own when it has none) and the pending still above zero
    assertTrue(sql[0], sql[0].contains("io.issotrx = 'N'"));
    assertTrue(sql[0], sql[0].contains("io.docstatus = 'CO'"));
    assertTrue(sql[0], sql[0].contains("io.ad_org_id = ANY(?)"));
    assertTrue(sql[0], sql[0].contains("dt.isreturn"));
    assertTrue(sql[0], sql[0].contains("em_etgo_currency_id"));
    assertTrue(sql[0], sql[0].contains("o.c_currency_id"));
    assertTrue(sql[0], sql[0].contains("c.pending > 0"));
    assertFalse("no id restriction on the unlocked read", sql[0].contains("m_inoutline_id = ANY"));
  }

  @Test
  public void readReceiptsAfterTheLockIsRestrictedToTheLockedIds() throws Exception {
    ResultSet rs = rows(new String[][] {}, "id");
    PreparedStatement ps = mock(PreparedStatement.class);
    String[] sql = new String[1];
    Connection conn = queryConnection(rs, ps, sql);
    PurchaseInvoiceMatchingService svc = spy(new PurchaseInvoiceMatchingService());
    doReturn(conn).when(svc).connection();

    List<Source> sources = svc.readReceipts(HEADER, List.of("ORG"), List.of("P1"),
        List.of("RL1", "RL2"));

    assertTrue(sources.isEmpty());
    assertTrue(sql[0], sql[0].contains("iol.m_inoutline_id = ANY(?)"));
    verify(conn).createArrayOf("varchar", new String[] {"RL1", "RL2"});
    verify(ps, times(3)).setArray(anyInt(), any());
  }

  private static int anyInt() {
    return org.mockito.ArgumentMatchers.anyInt();
  }

  @Test
  public void readOrdersBindsItsParametersInItsOwnOrderAndFiltersChargesAndReturns()
      throws Exception {
    ResultSet rs = rows(new String[][] {{"OL1", "PED-1", "20", "P1", "U1", "50", "4"}}, "id",
        "documentno", "line", "product_id", "uom_id", "pending", "price");
    PreparedStatement ps = mock(PreparedStatement.class);
    String[] sql = new String[1];
    Connection conn = queryConnection(rs, ps, sql);
    PurchaseInvoiceMatchingService svc = spy(new PurchaseInvoiceMatchingService());
    doReturn(conn).when(svc).connection();

    List<Source> sources = svc.readOrders(HEADER, List.of("ORG"), List.of("P1"), List.of("OL1"));

    Source source = sources.get(0);
    assertEquals(Kind.ORDER, source.kind);
    assertEquals("PED-1", source.documentNo);
    assertEquals(0, q("50").compareTo(source.pending));
    assertEquals(null, source.orderLineId);
    verify(ps).setString(1, "C1");
    verify(ps).setString(3, "BP");
    verify(ps).setString(4, "EUR");
    assertTrue(sql[0], sql[0].contains("o.docstatus = 'CO'"));
    assertTrue(sql[0], sql[0].contains("o.issotrx = 'N'"));
    assertTrue(sql[0], sql[0].contains("o.ad_org_id = ANY(?)"));
    assertTrue(sql[0], sql[0].contains("o.c_currency_id = ?"));
    assertTrue(sql[0], sql[0].contains("ol.c_charge_id IS NULL"));
    assertTrue(sql[0], sql[0].contains("dt.isreturn"));
    assertTrue(sql[0], sql[0].contains("ol.c_orderline_id = ANY(?)"));
  }

  // ── headerOf ───────────────────────────────────────────────────────────────────────────────

  @Test
  public void headerOfReadsTheFactsOfTheInvoice() {
    Invoice invoice = mock(Invoice.class);
    Client client = mock(Client.class);
    Organization org = mock(Organization.class);
    BusinessPartner partner = mock(BusinessPartner.class);
    Currency currency = mock(Currency.class);
    when(invoice.getId()).thenReturn("INV");
    when(invoice.getClient()).thenReturn(client);
    when(client.getId()).thenReturn("C1");
    when(invoice.getOrganization()).thenReturn(org);
    when(org.getId()).thenReturn("ORG");
    when(invoice.getBusinessPartner()).thenReturn(partner);
    when(partner.getId()).thenReturn("BP");
    when(invoice.getCurrency()).thenReturn(currency);
    when(currency.getId()).thenReturn("EUR");
    when(currency.getStandardPrecision()).thenReturn(4L);

    Header header = PurchaseInvoiceMatchingService.headerOf(invoice);

    assertEquals("INV", header.invoiceId);
    assertEquals("C1", header.clientId);
    assertEquals("ORG", header.orgId);
    assertEquals("BP", header.partnerId);
    assertEquals("EUR", header.currencyId);
    assertEquals(4, header.amountScale);
  }

  @Test
  public void headerOfToleratesAMissingVendorAndCurrency() {
    Invoice invoice = mock(Invoice.class);
    Client client = mock(Client.class);
    Organization org = mock(Organization.class);
    when(invoice.getId()).thenReturn("INV");
    when(invoice.getClient()).thenReturn(client);
    when(client.getId()).thenReturn("C1");
    when(invoice.getOrganization()).thenReturn(org);
    when(org.getId()).thenReturn("ORG");

    Header header = PurchaseInvoiceMatchingService.headerOf(invoice);

    assertEquals(null, header.partnerId);
    assertEquals(null, header.currencyId);
    assertEquals("a missing currency falls back to two decimals", 2, header.amountScale);
  }

  // ── apply: what is written ─────────────────────────────────────────────────────────────────

  /** The DAL and the invoice lines a write is run against. */
  private static final class WriteFixture {
    final OBDal dal = mock(OBDal.class);
    final Invoice invoice = mock(Invoice.class);
    final List<InvoiceLine> invoiceLines = new ArrayList<>();
    final Map<String, InvoiceLine> byId = new HashMap<>();
    final List<InvoiceLine> copies = new ArrayList<>();
    final ShipmentInOutLine receiptLine = mock(ShipmentInOutLine.class);
    final OrderLine orderLine = mock(OrderLine.class);

    WriteFixture() {
      when(dal.get(Invoice.class, "INV")).thenReturn(invoice);
      when(invoice.getInvoiceLineList()).thenReturn(invoiceLines);
      when(dal.get(eq(ShipmentInOutLine.class), anyString())).thenReturn(receiptLine);
      when(dal.get(eq(OrderLine.class), anyString())).thenReturn(orderLine);
    }

    InvoiceLine line(String id, String qty, String net, String taxable, String gross) {
      InvoiceLine line = mock(InvoiceLine.class);
      when(line.getInvoicedQuantity()).thenReturn(q(qty));
      when(line.getLineNetAmount()).thenReturn(q(net));
      when(line.getTaxableAmount()).thenReturn(q(taxable));
      when(line.getGrossAmount()).thenReturn(q(gross));
      when(dal.get(InvoiceLine.class, id)).thenReturn(line);
      byId.put(id, line);
      return line;
    }

    InvoiceLine nextCopy() {
      InvoiceLine copy = mock(InvoiceLine.class);
      copies.add(copy);
      return copy;
    }
  }

  private static Segment segment(String qty, Source source) {
    return new Segment(q(qty), source);
  }

  private static LinePlan plan(String lineId, String qty, BigDecimal remainder,
      Segment... segments) {
    return new LinePlan(new Line(lineId, 10, "P1", "U1", q(qty), q("5")), List.of(segments),
        remainder);
  }

  private static List<BigDecimal> netsWritten(InvoiceLine... lines) {
    List<BigDecimal> nets = new ArrayList<>();
    for (InvoiceLine line : lines) {
      ArgumentCaptor<BigDecimal> net = ArgumentCaptor.forClass(BigDecimal.class);
      verify(line).setLineNetAmount(net.capture());
      nets.add(net.getValue());
    }
    return nets;
  }

  private static BigDecimal sum(List<BigDecimal> values) {
    BigDecimal total = BigDecimal.ZERO;
    for (BigDecimal value : values) {
      total = total.add(value);
    }
    return total;
  }

  private int applyWith(WriteFixture fixture, List<LineRow> rows, List<LinePlan> plans) {
    try (MockedStatic<OBDal> dalStatic = Mockito.mockStatic(OBDal.class);
        MockedStatic<DalUtil> dalUtil = Mockito.mockStatic(DalUtil.class)) {
      dalStatic.when(OBDal::getInstance).thenReturn(fixture.dal);
      dalUtil.when(() -> DalUtil.copy(any(BaseOBObject.class), eq(false)))
          .thenAnswer(inv -> fixture.nextCopy());
      return new PurchaseInvoiceMatchingService().apply(HEADER, rows, plans);
    }
  }

  @Test
  public void aWholeLineKeepsItsIdentityAndOnlyGetsItsLinks() {
    WriteFixture fixture = new WriteFixture();
    InvoiceLine original = fixture.line("L1", "100", "500.00", "500.00", "605.00");
    Source source = receipt("RL1", "100", "OL1", "100");

    int added = applyWith(fixture, List.of(item("L1", 10, "100")),
        List.of(plan("L1", "100", BigDecimal.ZERO, segment("100", source))));

    assertEquals(0, added);
    assertTrue("no copy for a line that stays whole", fixture.copies.isEmpty());
    verify(original).setInvoicedQuantity(q("100"));
    verify(original).setGoodsShipmentLine(fixture.receiptLine);
    verify(original).setSalesOrderLine(fixture.orderLine);
    verify(fixture.dal).save(original);
    verify(fixture.dal).flush();
    assertTrue(fixture.invoiceLines.isEmpty());
  }

  @Test
  public void anOrderSegmentLinksTheOrderLineAndClearsTheReceiptLine() {
    WriteFixture fixture = new WriteFixture();
    InvoiceLine original = fixture.line("L1", "50", "250.00", "250.00", "302.50");

    applyWith(fixture, List.of(item("L1", 10, "50")),
        List.of(plan("L1", "50", BigDecimal.ZERO, segment("50", order("OL1", "50")))));

    verify(original).setGoodsShipmentLine(null);
    verify(original).setSalesOrderLine(fixture.orderLine);
  }

  @Test
  public void aSixtyFortySplitCreatesOneCopyWithTheNextFreeNumberAndSharesTheAmounts() {
    WriteFixture fixture = new WriteFixture();
    InvoiceLine original = fixture.line("L1", "100", "500.00", "500.00", "605.00");
    Source first = receipt("RL1", "60", "OL1", "100");
    Source second = receipt("RL2", "40", "OL1", "100");

    int added = applyWith(fixture, List.of(item("L1", 10, "100"), item("L2", 20, "5")),
        List.of(plan("L1", "100", BigDecimal.ZERO, segment("60", first), segment("40", second))));

    assertEquals(1, added);
    assertEquals(1, fixture.copies.size());
    InvoiceLine copy = fixture.copies.get(0);
    verify(copy).setLineNo(11L);
    verify(original).setInvoicedQuantity(q("60"));
    verify(copy).setInvoicedQuantity(q("40"));
    assertEquals(0, q("300.00").compareTo(netsWritten(original).get(0)));
    assertEquals(0, q("200.00").compareTo(netsWritten(copy).get(0)));
    verify(original).setGoodsShipmentLine(fixture.receiptLine);
    verify(copy).setGoodsShipmentLine(fixture.receiptLine);
    verify(fixture.dal).save(copy);
    assertEquals("the copy is added to the invoice's lines", List.of(copy), fixture.invoiceLines);
  }

  @Test
  public void aThreeWaySplitWithARemainderKeepsNetTaxableAndGrossExact() {
    WriteFixture fixture = new WriteFixture();
    InvoiceLine original = fixture.line("L1", "100", "100.01", "100.01", "121.01");
    Source first = receipt("RL1", "33", null, null);
    Source second = receipt("RL2", "33", null, null);

    applyWith(fixture, List.of(item("L1", 10, "100"), item("L2", 20, "5")),
        List.of(plan("L1", "100", q("34"), segment("33", first), segment("33", second))));

    assertEquals(2, fixture.copies.size());
    InvoiceLine remainder = fixture.copies.get(1);
    verify(fixture.copies.get(0)).setLineNo(11L);
    verify(remainder).setLineNo(12L);
    verify(remainder).setInvoicedQuantity(q("34"));
    verify(remainder).setGoodsShipmentLine(null);
    verify(remainder).setSalesOrderLine(null);
    InvoiceLine[] pieces = {original, fixture.copies.get(0), remainder};
    assertEquals(0, q("100.01").compareTo(sum(netsWritten(pieces))));
    List<BigDecimal> taxables = new ArrayList<>();
    List<BigDecimal> grosses = new ArrayList<>();
    for (InvoiceLine piece : pieces) {
      ArgumentCaptor<BigDecimal> taxable = ArgumentCaptor.forClass(BigDecimal.class);
      ArgumentCaptor<BigDecimal> gross = ArgumentCaptor.forClass(BigDecimal.class);
      verify(piece).setTaxableAmount(taxable.capture());
      verify(piece).setGrossAmount(gross.capture());
      taxables.add(taxable.getValue());
      grosses.add(gross.getValue());
    }
    assertEquals(0, q("100.01").compareTo(sum(taxables)));
    assertEquals(0, q("121.01").compareTo(sum(grosses)));
  }

  @Test
  public void noGapAfterALineRenumbersTheInvoiceInStepsOfTen() {
    WriteFixture fixture = new WriteFixture();
    InvoiceLine first = fixture.line("L1", "100", "500.00", "500.00", "605.00");
    InvoiceLine second = fixture.line("L2", "5", "25.00", "25.00", "30.25");
    Source r1 = receipt("RL1", "60", null, null);
    Source r2 = receipt("RL2", "40", null, null);

    applyWith(fixture, List.of(item("L1", 10, "100"), item("L2", 11, "5")),
        List.of(plan("L1", "100", BigDecimal.ZERO, segment("60", r1), segment("40", r2))));

    verify(fixture.copies.get(0)).setLineNo(20L);
    verify(second).setLineNo(30L);
    verify(fixture.dal).save(second);
    verify(first, never()).setLineNo(any());
  }

  @Test
  public void quantitiesOfTheOrderAndOperativeUnitAreSharedWhenTheLineHasThem() {
    WriteFixture fixture = new WriteFixture();
    InvoiceLine original = fixture.line("L1", "100", "500.00", "500.00", "605.00");
    when(original.getOrderQuantity()).thenReturn(q("100"));
    when(original.getOperativeQuantity()).thenReturn(q("100"));

    applyWith(fixture, List.of(item("L1", 10, "100")), List.of(plan("L1", "100", BigDecimal.ZERO,
        segment("75", receipt("RL1", "75", null, null)),
        segment("25", receipt("RL2", "25", null, null)))));

    InvoiceLine copy = fixture.copies.get(0);
    verify(original).setOrderQuantity(q("75.000000"));
    verify(copy).setOrderQuantity(q("25.000000"));
    verify(original).setOperativeQuantity(q("75.000000"));
    verify(copy).setOperativeQuantity(q("25.000000"));
  }

  @Test
  public void aMissingAmountIsNotWrittenOnAnyPiece() {
    WriteFixture fixture = new WriteFixture();
    InvoiceLine original = fixture.line("L1", "100", "500.00", "500.00", "605.00");
    when(original.getOrderQuantity()).thenReturn(null);
    when(original.getOperativeQuantity()).thenReturn(null);

    applyWith(fixture, List.of(item("L1", 10, "100")), List.of(plan("L1", "100", BigDecimal.ZERO,
        segment("75", receipt("RL1", "75", null, null)),
        segment("25", receipt("RL2", "25", null, null)))));

    verify(original, never()).setOrderQuantity(any());
    verify(original, never()).setOperativeQuantity(any());
    verify(fixture.copies.get(0), never()).setOrderQuantity(any());
  }

  // ── the OCR memory of a split copy ─────────────────────────────────────────────────────────

  @Test
  public void aSplitCopyDoesNotKeepTheOcrTextAndTheOriginalDoes() {
    WriteFixture fixture = new WriteFixture();
    InvoiceLine original = fixture.line("L1", "100", "500.00", "500.00", "605.00");

    applyWith(fixture, List.of(item("L1", 10, "100")), List.of(plan("L1", "100", BigDecimal.ZERO,
        segment("60", receipt("RL1", "60", null, null)),
        segment("40", receipt("RL2", "40", null, null)))));

    verify(fixture.copies.get(0)).setOCRSourceText(null);
    verify(original, never()).setOCRSourceText(any());
  }

  @Test
  public void everyExtraPieceOfAThreeWaySplitLosesTheOcrText() {
    WriteFixture fixture = new WriteFixture();
    InvoiceLine original = fixture.line("L1", "100", "100.01", "100.01", "121.01");

    applyWith(fixture, List.of(item("L1", 10, "100")), List.of(plan("L1", "100", q("34"),
        segment("33", receipt("RL1", "33", null, null)),
        segment("33", receipt("RL2", "33", null, null)))));

    assertEquals(2, fixture.copies.size());
    for (InvoiceLine copy : fixture.copies) {
      verify(copy).setOCRSourceText(null);
    }
    verify(original, never()).setOCRSourceText(any());
  }

  @Test
  public void aLineThatStaysWholeKeepsItsOcrText() {
    WriteFixture fixture = new WriteFixture();
    InvoiceLine original = fixture.line("L1", "100", "500.00", "500.00", "605.00");

    applyWith(fixture, List.of(item("L1", 10, "100")), List.of(plan("L1", "100", BigDecimal.ZERO,
        segment("100", receipt("RL1", "100", null, null)))));

    verify(original, never()).setOCRSourceText(any());
  }

  // ── lines that cannot be split ─────────────────────────────────────────────────────────────

  private static LineRow nonSplittable(String id, long lineNo, String qty) {
    return new LineRow(id, lineNo, true, "P1", "I", "U1", q(qty), q("5"), null, null, null, null,
        false);
  }

  @Test
  public void theOldLineRowConstructorIsSplittableAndTheNewOneCarriesTheFlag() {
    assertTrue(item("L1", 10, "5").splittable);
    assertFalse(nonSplittable("L1", 10, "5").splittable);
    assertTrue("being non-splittable does not make a line ineligible",
        nonSplittable("L1", 10, "5").isEligible());
  }

  @Test
  public void aNonSplittableRowReachesThePlannerAsANonSplittableLine() throws Exception {
    PurchaseInvoiceMatchingService svc = service(
        List.of(nonSplittable("L1", 10, "60"), item("L2", 20, "30")),
        List.of(receipt("R1", "30", null, null), receipt("R2", "30", null, null)), List.of());

    Outcome outcome = svc.run(HEADER);

    // L1 would need a split of R1 + R2 and is refused; L2 (30) takes R1 whole, untouched by the
    // refused attempt.
    List<LinePlan> plans = plansPassedToApply(svc);
    assertEquals(1, plans.size());
    assertEquals("L2", plans.get(0).line.id);
    assertEquals(1, outcome.linkedLines);
  }

  @Test
  public void aNonSplittableRowThatFitsOneSourceIsPlannedWhole() throws Exception {
    PurchaseInvoiceMatchingService svc = service(List.of(nonSplittable("L1", 10, "40")),
        List.of(receipt("R1", "100", null, null)), List.of());

    svc.run(HEADER);

    List<LinePlan> plans = plansPassedToApply(svc);
    assertEquals(1, plans.size());
    assertTrue(plans.get(0).isWhole());
    assertFalse(plans.get(0).line.splittable);
  }

  /** A result set of one invoice line as {@code LINES_SQL} answers it. */
  private static ResultSet lineRow(boolean notSplittable) throws SQLException {
    ResultSet rs = rows(new String[][] {{"L1", "10", "Y", "P1", "I", "U1", "5", "7.5", null, null,
        null, null}}, "c_invoiceline_id", "line", "isactive", "m_product_id", "producttype",
        "c_uom_id", "qtyinvoiced", "priceactual", "c_charge_id", "m_inoutline_id", "c_orderline_id",
        "rcpt_orderline");
    when(rs.getBoolean("not_splittable")).thenReturn(notSplittable);
    return rs;
  }

  @Test
  public void readLinesInvertsTheNotSplittableColumnIntoTheSplittableFlag() throws Exception {
    PreparedStatement ps = mock(PreparedStatement.class);
    String[] sql = new String[1];
    Connection conn = queryConnection(lineRow(true), ps, sql);
    PurchaseInvoiceMatchingService svc = spy(new PurchaseInvoiceMatchingService());
    doReturn(conn).when(svc).connection();

    List<LineRow> rows = svc.readLines("INV");

    assertEquals(1, rows.size());
    assertFalse(rows.get(0).splittable);
    verify(ps).setString(1, "INV");

    Connection splittableConn = queryConnection(lineRow(false), mock(PreparedStatement.class),
        new String[1]);
    doReturn(splittableConn).when(svc).connection();
    assertTrue(svc.readLines("INV").get(0).splittable);
  }

  @Test
  public void theLinesQueryAsksForEveryReasonALineCannotBeSplit() throws Exception {
    PreparedStatement ps = mock(PreparedStatement.class);
    String[] sql = new String[1];
    Connection conn = queryConnection(lineRow(false), ps, sql);
    PurchaseInvoiceMatchingService svc = spy(new PurchaseInvoiceMatchingService());
    doReturn(conn).when(svc).connection();

    svc.readLines("INV");

    assertTrue(sql[0], sql[0].contains(" AS not_splittable"));
    // the line's own tax, or a member of a summary tax, rounding per line
    assertTrue(sql[0], sql[0].contains("lt.c_tax_id = il.c_tax_id"));
    assertTrue(sql[0], sql[0].contains("lt.parent_tax_id = il.c_tax_id"));
    assertTrue(sql[0], sql[0].contains("lt.doctaxamount = 'L'"));
    // a tax row the line already holds
    assertTrue(sql[0], sql[0].contains("FROM c_invoicelinetax ilt"));
    assertTrue(sql[0], sql[0].contains("lt2.doctaxamount = 'L'"));
    // children a copy would not follow
    assertTrue(sql[0], sql[0].contains("FROM c_invoiceline_acctdimension d"));
    assertTrue(sql[0], sql[0].contains("FROM c_invoiceline_offer o"));
    assertEquals("the same fragment is the one the query embeds", true,
        sql[0].contains(PurchaseInvoiceMatchingService.NOT_SPLITTABLE_SQL));
  }

  // ── the bounded wait of the lock phase ─────────────────────────────────────────────────────

  @Test
  public void theLockWaitIsFiveSeconds() {
    assertEquals("5s", PurchaseInvoiceMatchingService.LOCK_WAIT);
  }

  @Test
  public void theTimeoutIsSetFirstInsideTheSavepointAndTheOldOneIsRestoredAfterTheLocks()
      throws Exception {
    List<Savepoint> savepoints = new ArrayList<>();
    List<String> timeouts = new ArrayList<>();
    List<String> events = new ArrayList<>();
    Connection conn = lockConnection(savepoints, "30s", timeouts, events);
    PurchaseInvoiceMatchingService svc = spy(new PurchaseInvoiceMatchingService());
    doReturn(conn).when(svc).connection();
    lockStatic.when(() -> DocumentLineImport.lockInOutLines(any())).thenAnswer(inv -> {
      events.add("lock-receipts");
      return null;
    });
    lockStatic.when(() -> DocumentLineImport.lockOrderLines(any())).thenAnswer(inv -> {
      events.add("lock-orders");
      return null;
    });

    svc.lock(List.of("R1"), List.of("O1"));

    assertEquals(List.of("savepoint", "set:5s", "lock-receipts", "lock-orders", "release",
        "set:30s"), events);
    assertEquals("the wait, then what was there before", List.of("5s", "30s"), timeouts);
  }

  @Test
  public void aLockTimeoutIsRetriedOnceWithTheWaitSetAgainAndThePreviousValueRestoredAtTheEnd()
      throws Exception {
    List<Savepoint> savepoints = new ArrayList<>();
    List<String> timeouts = new ArrayList<>();
    List<String> events = new ArrayList<>();
    Connection conn = lockConnection(savepoints, "0", timeouts, events);
    PurchaseInvoiceMatchingService svc = spy(new PurchaseInvoiceMatchingService());
    doReturn(conn).when(svc).connection();
    AtomicInteger attempts = new AtomicInteger();
    lockStatic.when(() -> DocumentLineImport.lockInOutLines(any())).thenAnswer(inv -> {
      events.add("lock-receipts");
      if (attempts.incrementAndGet() == 1) {
        throw new SQLException("canceling statement due to lock timeout", "55P03");
      }
      return null;
    });

    svc.lock(List.of("R1"), List.of("O1"));

    assertEquals(List.of("savepoint", "set:5s", "lock-receipts", "rollback", "savepoint",
        "set:5s", "lock-receipts", "release", "set:0"), events);
    assertEquals(List.of("5s", "5s", "0"), timeouts);
    assertEquals("one savepoint per attempt", 2, savepoints.size());
  }

  @Test
  public void aSecondLockTimeoutSurfacesAndTheTimeoutIsNotRestoredByTheMatching() throws Exception {
    List<String> timeouts = new ArrayList<>();
    List<String> events = new ArrayList<>();
    Connection conn = lockConnection(new ArrayList<>(), "0", timeouts, events);
    PurchaseInvoiceMatchingService svc = spy(new PurchaseInvoiceMatchingService());
    doReturn(conn).when(svc).connection();
    AtomicInteger attempts = new AtomicInteger();
    lockStatic.when(() -> DocumentLineImport.lockInOutLines(any())).thenAnswer(inv -> {
      attempts.incrementAndGet();
      throw new SQLException("canceling statement due to lock timeout", "55P03");
    });

    SQLException thrown = assertThrows(SQLException.class,
        () -> svc.lock(List.of("R1"), List.of("O1")));

    assertEquals("55P03", thrown.getSQLState());
    assertEquals(2, attempts.get());
    assertEquals("only the two sets of the wait: SET LOCAL ends with the rolled-back transaction",
        List.of("5s", "5s"), timeouts);
    lockStatic.verify(() -> DocumentLineImport.lockOrderLines(any()), never());
  }

  @Test
  public void aWholeRunWhoseLocksTimeOutTwiceTakesTheFailurePathAndWritesNothing()
      throws Exception {
    Connection conn = lockConnection(new ArrayList<>(), "0", new ArrayList<>(),
        new ArrayList<>());
    PurchaseInvoiceMatchingService svc = service(List.of(item("L1", 10, "5")),
        List.of(receipt("R1", "5", null, null)), List.of());
    doReturn(conn).when(svc).connection();
    doCallRealLock(svc);
    lockStatic.when(() -> DocumentLineImport.lockInOutLines(any()))
        .thenThrow(new SQLException("canceling statement due to lock timeout", "55P03"));

    IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> svc.run(HEADER));

    assertEquals("55P03", ((SQLException) thrown.getCause()).getSQLState());
    verify(svc, never()).apply(any(), any(), any());
  }

  @Test
  public void aNonRetriableFailureWhileLockingPropagatesAtOnceAfterSettingTheWaitOnce()
      throws Exception {
    List<String> timeouts = new ArrayList<>();
    Connection conn = lockConnection(new ArrayList<>(), "0", timeouts, new ArrayList<>());
    PurchaseInvoiceMatchingService svc = spy(new PurchaseInvoiceMatchingService());
    doReturn(conn).when(svc).connection();
    lockStatic.when(() -> DocumentLineImport.lockInOutLines(any()))
        .thenThrow(new SQLException("syntax", "42601"));

    assertThrows(SQLException.class, () -> svc.lock(List.of("R1"), List.of("O1")));

    assertEquals(List.of("5s"), timeouts);
  }

  @Test
  public void theFlushSeamFlushesTheDalAndTheConnectionSeamHandsOutItsConnection() {
    OBDal dal = mock(OBDal.class);
    Connection conn = mock(Connection.class);
    when(dal.getConnection()).thenReturn(conn);

    try (MockedStatic<OBDal> dalStatic = Mockito.mockStatic(OBDal.class)) {
      dalStatic.when(OBDal::getInstance).thenReturn(dal);
      PurchaseInvoiceMatchingService svc = new PurchaseInvoiceMatchingService();

      svc.flush();
      Connection handedOut = svc.connection();

      verify(dal, times(1)).flush();
      assertSame("the connection of the current DAL session", conn, handedOut);
    }
  }
}
