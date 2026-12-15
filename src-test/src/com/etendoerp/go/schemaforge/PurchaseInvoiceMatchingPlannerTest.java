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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.math.BigDecimal;
import java.util.List;

import org.junit.Test;

import com.etendoerp.go.schemaforge.PurchaseInvoiceMatchingPlanner.Kind;
import com.etendoerp.go.schemaforge.PurchaseInvoiceMatchingPlanner.Ledger;
import com.etendoerp.go.schemaforge.PurchaseInvoiceMatchingPlanner.Line;
import com.etendoerp.go.schemaforge.PurchaseInvoiceMatchingPlanner.LinePlan;
import com.etendoerp.go.schemaforge.PurchaseInvoiceMatchingPlanner.Segment;
import com.etendoerp.go.schemaforge.PurchaseInvoiceMatchingPlanner.Source;

/**
 * The allocation rules of the purchase-invoice auto-matching, as pure logic: which source a line
 * is linked to, how a line is split, what stays unlinked, and how the ledger keeps all the lines of
 * one invoice from taking the same quantity twice. No DAL, no SQL: the candidates are handed in
 * already ordered oldest first, as the service reads them.
 *
 * @covers com.etendoerp.go.schemaforge.PurchaseInvoiceMatchingPlanner
 */
public class PurchaseInvoiceMatchingPlannerTest {

  private static final String PRODUCT = "P1";
  private static final String UOM = "U1";

  private static BigDecimal q(String value) {
    return new BigDecimal(value);
  }

  private static Line line(String id, String qty, String price) {
    return new Line(id, 10, PRODUCT, UOM, q(qty), price == null ? null : q(price));
  }

  /** A receipt line without order line. */
  private static Source receipt(String id, String pending, String price) {
    return new Source(Kind.RECEIPT, id, "R-" + id, 10, PRODUCT, UOM, q(pending), null, null,
        price == null ? null : q(price));
  }

  /** A receipt line of an order line, with the order line's own pending. */
  private static Source receiptOf(String id, String pending, String orderLine,
      String orderPending, String price) {
    return new Source(Kind.RECEIPT, id, "R-" + id, 10, PRODUCT, UOM, q(pending), orderLine,
        q(orderPending), q(price));
  }

  private static Source order(String id, String pending, String price) {
    return new Source(Kind.ORDER, id, "O-" + id, 10, PRODUCT, UOM, q(pending), null, null,
        q(price));
  }

  private static List<LinePlan> plan(List<Line> lines, List<Source> receipts, List<Source> orders) {
    return PurchaseInvoiceMatchingPlanner.plan(lines, receipts, orders, new Ledger());
  }

  private static void assertSegment(Segment segment, String sourceId, String qty) {
    assertEquals(sourceId, segment.source.id);
    assertEquals(0, q(qty).compareTo(segment.quantity));
  }

  // ── receipts first ─────────────────────────────────────────────────────────────────────────

  @Test
  public void anExactQuantityLinksThatReceiptLineWhole() {
    List<LinePlan> plans = plan(List.of(line("L1", "40", "5")),
        List.of(receipt("R1", "100", "5"), receipt("R2", "40", "5")), List.of());

    assertEquals(1, plans.size());
    LinePlan plan = plans.get(0);
    assertTrue("the line stays one piece", plan.isWhole());
    assertEquals(1, plan.segments.size());
    assertSegment(plan.segments.get(0), "R2", "40");
    assertEquals(0, plan.remainder.signum());
  }

  @Test
  public void severalExactReceiptsPreferTheOnePricedLikeTheLine() {
    // R1 is the oldest, but only R2 was bought at the invoiced price.
    List<LinePlan> plans = plan(List.of(line("L1", "40", "6")),
        List.of(receipt("R1", "40", "5"), receipt("R2", "40", "6")), List.of());

    assertSegment(plans.get(0).segments.get(0), "R2", "40");
  }

  @Test
  public void severalExactReceiptsWithNoEqualPriceTakeTheOldest() {
    List<LinePlan> plans = plan(List.of(line("L1", "40", "9")),
        List.of(receipt("R1", "40", "5"), receipt("R2", "40", "6")), List.of());

    assertEquals("R1", plans.get(0).segments.get(0).source.id);
  }

  @Test
  public void aLineWithoutPriceTakesTheOldestExactReceipt() {
    List<LinePlan> plans = plan(List.of(line("L1", "40", null)),
        List.of(receipt("R1", "40", "5"), receipt("R2", "40", "6")), List.of());

    assertEquals("R1", plans.get(0).segments.get(0).source.id);
  }

  @Test
  public void exactReceiptsTiedOnPriceAndDateKeepTheDeterministicOrderOfTheCandidates() {
    // Same price and (by construction) the same date: the order the candidates arrive in is
    // the tie-break the service fixes (movementdate, created, documentno, line, id).
    List<LinePlan> plans = plan(List.of(line("L1", "40", "5")),
        List.of(receipt("R-OLDEST", "40", "5"), receipt("R-NEWER", "40", "5")), List.of());

    assertEquals("R-OLDEST", plans.get(0).segments.get(0).source.id);
  }

  @Test
  public void anExactReceiptWinsOverAnOlderPartialOne() {
    List<LinePlan> plans = plan(List.of(line("L1", "40", "5")),
        List.of(receipt("R-OLD", "100", "5"), receipt("R-NEW", "40", "5")), List.of());

    assertEquals("R-NEW", plans.get(0).segments.get(0).source.id);
  }

  @Test
  public void withNoExactReceiptTheOldestAreConsumedFirstAndTheLineIsSplit() {
    // 60 against receipts of 40 (older) and 100: 40 from the first, 20 from the second.
    List<LinePlan> plans = plan(List.of(line("L1", "60", "5")),
        List.of(receipt("R1", "40", "5"), receipt("R2", "100", "5")), List.of());

    LinePlan plan = plans.get(0);
    assertFalse(plan.isWhole());
    assertEquals(2, plan.segments.size());
    assertSegment(plan.segments.get(0), "R1", "40");
    assertSegment(plan.segments.get(1), "R2", "20");
    assertEquals(0, plan.remainder.signum());
    assertEquals("no remainder piece", 2, plan.pieces().size());
  }

  @Test
  public void aQuantityAboveEverythingPendingConsumesWhatExistsAndLeavesTheRemainder() {
    List<LinePlan> plans = plan(List.of(line("L1", "80", "5")),
        List.of(receipt("R1", "30", "5"), receipt("R2", "20", "5")), List.of());

    LinePlan plan = plans.get(0);
    assertEquals(2, plan.segments.size());
    assertSegment(plan.segments.get(0), "R1", "30");
    assertSegment(plan.segments.get(1), "R2", "20");
    assertEquals(0, q("30").compareTo(plan.remainder));
    List<Segment> pieces = plan.pieces();
    assertEquals(3, pieces.size());
    assertNull("the remainder carries no link", pieces.get(2).source);
    assertNull(pieces.get(2).receiptLineId());
    assertNull(pieces.get(2).orderLineId());
    assertEquals(0, q("30").compareTo(pieces.get(2).quantity));
  }

  @Test
  public void aSingleSmallerReceiptTakesWhatItHasAndTheRestStaysUnlinked() {
    LinePlan plan = plan(List.of(line("L1", "100", "5")), List.of(receipt("R1", "30", "5")),
        List.of()).get(0);

    assertFalse(plan.isWhole());
    assertSegment(plan.segments.get(0), "R1", "30");
    assertEquals(0, q("70").compareTo(plan.remainder));
  }

  // ── orders only when no receipt has pending ────────────────────────────────────────────────

  @Test
  public void withNoReceiptCandidateTheOrdersAreUsedWithTheSameCriteria() {
    List<LinePlan> exact = plan(List.of(line("L1", "50", "7")),
        List.of(), List.of(order("O1", "100", "5"), order("O2", "50", "7")));
    assertSegment(exact.get(0).segments.get(0), "O2", "50");

    List<LinePlan> split = plan(List.of(line("L1", "60", "7")),
        List.of(), List.of(order("O1", "40", "7"), order("O2", "100", "7")));
    assertEquals(2, split.get(0).segments.size());
    assertSegment(split.get(0).segments.get(0), "O1", "40");
    assertSegment(split.get(0).segments.get(1), "O2", "20");
  }

  @Test
  public void receiptsWithNoPendingLeftDoNotBlockTheOrders() {
    List<LinePlan> plans = plan(List.of(line("L1", "50", "7")),
        List.of(receipt("R1", "0", "7")), List.of(order("O1", "50", "7")));

    assertSegment(plans.get(0).segments.get(0), "O1", "50");
  }

  @Test
  public void ordersAreNotUsedForTheRemainderLeftAfterTheReceipts() {
    List<LinePlan> plans = plan(List.of(line("L1", "100", "5")),
        List.of(receipt("R1", "30", "5")), List.of(order("O1", "500", "5")));

    LinePlan plan = plans.get(0);
    assertEquals(1, plan.segments.size());
    assertSegment(plan.segments.get(0), "R1", "30");
    assertEquals(0, q("70").compareTo(plan.remainder));
    assertEquals("the order is untouched", 0,
        BigDecimal.ZERO.compareTo(ledgerUsedOrder(plans, "O1")));
  }

  private static BigDecimal ledgerUsedOrder(List<LinePlan> plans, String orderId) {
    BigDecimal used = BigDecimal.ZERO;
    for (LinePlan plan : plans) {
      for (Segment segment : plan.segments) {
        if (orderId.equals(segment.orderLineId())) {
          used = used.add(segment.quantity);
        }
      }
    }
    return used;
  }

  // ── no candidate: nothing is written ───────────────────────────────────────────────────────

  @Test
  public void noCandidatesMeansNoPlan() {
    assertTrue(plan(List.of(line("L1", "10", "5")), List.of(), List.of()).isEmpty());
  }

  @Test
  public void aCandidateOfAnotherProductOrUnitIsNotACandidate() {
    Source otherProduct = new Source(Kind.RECEIPT, "RX", "R-X", 10, "OTHER", UOM, q("10"), null,
        null, q("5"));
    Source otherUom = new Source(Kind.RECEIPT, "RY", "R-Y", 10, PRODUCT, "OTHER-UOM", q("10"),
        null, null, q("5"));
    Source otherOrder = new Source(Kind.ORDER, "OX", "O-X", 10, "OTHER", UOM, q("10"), null, null,
        q("5"));

    assertTrue(plan(List.of(line("L1", "10", "5")), List.of(otherProduct, otherUom),
        List.of(otherOrder)).isEmpty());
  }

  @Test
  public void aLineWithNoPositiveQuantityIsNotPlanned() {
    assertTrue(plan(List.of(line("L0", "0", "5")), List.of(receipt("R1", "10", "5")),
        List.of()).isEmpty());
    assertTrue(plan(List.of(line("LN", "-3", "5")), List.of(receipt("R1", "10", "5")),
        List.of()).isEmpty());
    assertTrue(plan(List.of(new Line("LNULL", 10, PRODUCT, UOM, null, q("5"))),
        List.of(receipt("R1", "10", "5")), List.of()).isEmpty());
  }

  @Test
  public void onlyTheLinesThatGotASegmentAreInThePlan() {
    Line served = line("L1", "10", "5");
    Line other = new Line("L2", 20, "NO-CANDIDATE", UOM, q("10"), q("5"));

    List<LinePlan> plans = plan(List.of(served, other), List.of(receipt("R1", "10", "5")),
        List.of());

    assertEquals(1, plans.size());
    assertEquals("L1", plans.get(0).line.id);
  }

  // ── effective pending: min(receipt, order line) ────────────────────────────────────────────

  @Test
  public void aReceiptLineCoveredByAnOrderOnlyInvoiceHasNoEffectivePending() {
    // The double-invoicing case: the order line was already invoiced in full by an order-only
    // invoice (order pending 0) while the receipt still shows its 100 as not matched. The
    // minimum is 0: nothing is linked, from the receipt or from the (exhausted) order.
    List<LinePlan> plans = plan(List.of(line("L1", "100", "5")),
        List.of(receiptOf("R1", "100", "OL1", "0", "5")), List.of(order("OL1", "0", "5")));

    assertTrue(plans.isEmpty());
  }

  @Test
  public void theEffectivePendingIsTheSmallerOfTheReceiptAndItsOrderLine() {
    LinePlan plan = plan(List.of(line("L1", "100", "5")),
        List.of(receiptOf("R1", "100", "OL1", "40", "5")), List.of()).get(0);

    assertSegment(plan.segments.get(0), "R1", "40");
    assertEquals(0, q("60").compareTo(plan.remainder));
  }

  @Test
  public void aReceiptWithoutOrderLineUsesItsOwnPending() {
    LinePlan plan = plan(List.of(line("L1", "100", "5")),
        List.of(receipt("R1", "100", "5")), List.of()).get(0);

    assertTrue(plan.isWhole());
  }

  @Test
  public void aReceiptLineLinksItsOrderLineToo() {
    Segment segment = plan(List.of(line("L1", "40", "5")),
        List.of(receiptOf("R1", "40", "OL1", "100", "5")), List.of()).get(0).segments.get(0);

    assertEquals("R1", segment.receiptLineId());
    assertEquals("OL1", segment.orderLineId());
  }

  @Test
  public void aReceiptWithoutOrderLineLinksOnlyTheReceipt() {
    Segment segment = plan(List.of(line("L1", "40", "5")), List.of(receipt("R1", "40", "5")),
        List.of()).get(0).segments.get(0);

    assertEquals("R1", segment.receiptLineId());
    assertNull(segment.orderLineId());
  }

  @Test
  public void anOrderSegmentLinksOnlyTheOrderLine() {
    Segment segment = plan(List.of(line("L1", "40", "5")), List.of(), List.of(order("OL1", "40",
        "5"))).get(0).segments.get(0);

    assertNull(segment.receiptLineId());
    assertEquals("OL1", segment.orderLineId());
  }

  // ── the ledger is shared by all the lines of the invoice ───────────────────────────────────

  @Test
  public void twoLinesOfTheSameInvoiceNeverTakeTheSameReceiptQuantityTwice() {
    List<LinePlan> plans = plan(List.of(line("L1", "60", "5"), line("L2", "60", "5")),
        List.of(receipt("R1", "100", "5")), List.of());

    assertEquals(2, plans.size());
    assertSegment(plans.get(0).segments.get(0), "R1", "60");
    assertEquals(0, plans.get(0).remainder.signum());
    // The second line finds 40 left: it takes them and 20 stay unlinked.
    assertEquals(1, plans.get(1).segments.size());
    assertSegment(plans.get(1).segments.get(0), "R1", "40");
    assertEquals(0, q("20").compareTo(plans.get(1).remainder));
  }

  @Test
  public void aSecondLineFindingTheReceiptExhaustedGetsNoPlan() {
    List<LinePlan> plans = plan(List.of(line("L1", "100", "5"), line("L2", "10", "5")),
        List.of(receipt("R1", "100", "5")), List.of());

    assertEquals(1, plans.size());
    assertEquals("L1", plans.get(0).line.id);
  }

  @Test
  public void anExactQuantityIsNotExactOnceTheLedgerReducedIt() {
    // L1 takes 20 of R1 (pending 100 -> 80). L2 asks for 100: it is no longer an exact match.
    List<LinePlan> plans = plan(List.of(line("L1", "20", "5"), line("L2", "100", "5")),
        List.of(receipt("R1", "100", "5")), List.of());

    assertSegment(plans.get(1).segments.get(0), "R1", "80");
    assertEquals(0, q("20").compareTo(plans.get(1).remainder));
  }

  @Test
  public void receiptsOfTheSameOrderLineShareItsPendingThroughTheLedger() {
    // The order line has 100 pending; each receipt shows 60. The line asks for 120: R1 gives 60
    // (order left 40), R2 gives min(60, 40) = 40, 20 stay unlinked.
    List<Source> receipts = List.of(receiptOf("R1", "60", "OL1", "100", "5"),
        receiptOf("R2", "60", "OL1", "100", "5"));

    LinePlan plan = plan(List.of(line("L1", "120", "5")), receipts, List.of()).get(0);

    assertEquals(2, plan.segments.size());
    assertSegment(plan.segments.get(0), "R1", "60");
    assertSegment(plan.segments.get(1), "R2", "40");
    assertEquals(0, q("20").compareTo(plan.remainder));
  }

  @Test
  public void aReceiptWhoseOrderLineIsUsedUpByAnEarlierSegmentIsSkipped() {
    // The order line has only 60 pending and both receipts show 60: R1 takes all of it, so R2 has
    // nothing left to give and takes no segment; the rest of the line stays unlinked.
    List<Source> receipts = List.of(receiptOf("R1", "60", "OL1", "60", "5"),
        receiptOf("R2", "60", "OL1", "60", "5"));

    LinePlan plan = plan(List.of(line("L1", "100", "5")), receipts, List.of()).get(0);

    assertEquals(1, plan.segments.size());
    assertSegment(plan.segments.get(0), "R1", "60");
    assertEquals(0, q("40").compareTo(plan.remainder));
  }

  @Test
  public void theLedgerIsUpdatedWithEverySegmentPlanned() {
    Ledger ledger = new Ledger();

    PurchaseInvoiceMatchingPlanner.plan(List.of(line("L1", "70", "5")),
        List.of(receiptOf("R1", "50", "OL1", "100", "5"), receipt("R2", "50", "5")), List.of(),
        ledger);

    assertEquals(0, q("50").compareTo(ledger.used(Kind.RECEIPT, "R1")));
    assertEquals(0, q("20").compareTo(ledger.used(Kind.RECEIPT, "R2")));
    assertEquals("a receipt with an order line counts on the order line too", 0,
        q("50").compareTo(ledger.used(Kind.ORDER, "OL1")));
  }

  @Test
  public void aLedgerSeededWithAlreadyLinkedLinesReducesWhatIsPending() {
    Ledger ledger = new Ledger();
    ledger.seed("R1", "OL1", q("60"));

    LinePlan plan = PurchaseInvoiceMatchingPlanner.plan(List.of(line("L2", "60", "5")),
        List.of(receiptOf("R1", "100", "OL1", "100", "5")), List.of(), ledger).get(0);

    assertSegment(plan.segments.get(0), "R1", "40");
    assertEquals(0, q("20").compareTo(plan.remainder));
  }

  @Test
  public void seedCountsAnOrderOnlyLinkAgainstTheOrderLineAndAReceiptOnlyLinkAgainstTheReceipt() {
    Ledger ledger = new Ledger();
    ledger.seed(null, "OL1", q("30"));
    ledger.seed("R9", null, q("5"));
    ledger.seed(null, null, q("99"));

    assertEquals(0, q("30").compareTo(ledger.used(Kind.ORDER, "OL1")));
    assertEquals(0, q("5").compareTo(ledger.used(Kind.RECEIPT, "R9")));
    assertEquals(0, BigDecimal.ZERO.compareTo(ledger.used(Kind.ORDER, "R9")));
    assertEquals(0, BigDecimal.ZERO.compareTo(ledger.used(Kind.RECEIPT, "OL1")));
  }

  @Test
  public void takingFromAReceiptAccumulatesAndReducesTheEffectivePending() {
    Ledger ledger = new Ledger();
    ledger.takeFromReceipt("R1", "OL1", q("10"));
    ledger.takeFromReceipt("R1", "OL1", q("15"));
    ledger.takeFromOrder("OL1", q("5"));
    Source source = receiptOf("R1", "100", "OL1", "100", "5");

    assertEquals(0, q("25").compareTo(ledger.used(Kind.RECEIPT, "R1")));
    assertEquals(0, q("30").compareTo(ledger.used(Kind.ORDER, "OL1")));
    // receipt: 100 - 25 = 75; order line: 100 - 30 = 70 -> the smaller
    assertEquals(0, q("70").compareTo(source.effectivePending(ledger)));
  }

  // ── plan structure ─────────────────────────────────────────────────────────────────────────

  @Test
  public void aWholeLineIsOneSegmentWithNoRemainderPiece() {
    LinePlan plan = plan(List.of(line("L1", "40", "5")), List.of(receipt("R1", "40", "5")),
        List.of()).get(0);

    assertTrue(plan.isWhole());
    assertEquals(1, plan.pieces().size());
  }

  @Test
  public void aLineThatOnlyHasARemainderOnTopOfOneSegmentIsNotWhole() {
    LinePlan plan = plan(List.of(line("L1", "50", "5")), List.of(receipt("R1", "30", "5")),
        List.of()).get(0);

    assertFalse(plan.isWhole());
    assertEquals(2, plan.pieces().size());
  }

  @Test
  public void theQuantitiesOfThePiecesAddUpToTheLine() {
    LinePlan plan = plan(List.of(line("L1", "100", "5")),
        List.of(receipt("R1", "33", "5"), receipt("R2", "33", "5"), receipt("R3", "20", "5")),
        List.of()).get(0);

    BigDecimal total = BigDecimal.ZERO;
    for (Segment piece : plan.pieces()) {
      total = total.add(piece.quantity);
    }
    assertEquals(0, q("100").compareTo(total));
    assertEquals(4, plan.pieces().size());
  }

  // ── lines that cannot be split ─────────────────────────────────────────────────────────────

  /** A line the engine must not split (a line-level tax, accounting dimensions or offers). */
  private static Line unsplittable(String id, String qty, String price) {
    return new Line(id, 10, PRODUCT, UOM, q(qty), price == null ? null : q(price), false);
  }

  @Test
  public void theSixArgumentLineConstructorDefaultsToSplittable() {
    assertTrue(line("L1", "5", "1").splittable);
    assertFalse(unsplittable("L1", "5", "1").splittable);
  }

  @Test
  public void aNonSplittableLineWithAnExactReceiptIsLinkedWhole() {
    List<LinePlan> plans = plan(List.of(unsplittable("L1", "40", "5")),
        List.of(receipt("R1", "100", "5"), receipt("R2", "40", "5")), List.of());

    assertEquals(1, plans.size());
    assertTrue(plans.get(0).isWhole());
    assertSegment(plans.get(0).segments.get(0), "R2", "40");
  }

  @Test
  public void aNonSplittableLineWithOneCandidateAbleToTakeEverythingIsLinkedWhole() {
    // Pending 100 > 40: no exact candidate, but a single source covers the whole quantity.
    List<LinePlan> plans = plan(List.of(unsplittable("L1", "40", "5")),
        List.of(receipt("R1", "100", "5")), List.of());

    assertEquals(1, plans.size());
    assertTrue(plans.get(0).isWhole());
    assertSegment(plans.get(0).segments.get(0), "R1", "40");
    assertEquals(0, plans.get(0).remainder.signum());
  }

  @Test
  public void aNonSplittableLineThatWouldNeedASplitStaysUnlinked() {
    // 30 + 30 would take two receipts: the line cannot be split, so it gets no plan.
    List<LinePlan> plans = plan(List.of(unsplittable("L1", "60", "5")),
        List.of(receipt("R1", "30", "5"), receipt("R2", "30", "5")), List.of());

    assertTrue(plans.isEmpty());
  }

  @Test
  public void aNonSplittableLineThatWouldLeaveARemainderStaysUnlinked() {
    List<LinePlan> plans = plan(List.of(unsplittable("L1", "50", "5")),
        List.of(receipt("R1", "30", "5")), List.of());

    assertTrue(plans.isEmpty());
  }

  @Test
  public void aNonSplittableLineThatCannotBePlacedLeavesTheLedgerIntactForTheNextLine() {
    // L1 (not splittable, 60) would consume R1 and R2 through a split and is refused; the ledger
    // must not remember that attempt, so L2 (splittable, 60) still gets the whole 30 + 30.
    Ledger ledger = new Ledger();
    Source r1 = receipt("R1", "30", "5");
    Source r2 = receipt("R2", "30", "5");

    List<LinePlan> plans = PurchaseInvoiceMatchingPlanner.plan(
        List.of(unsplittable("L1", "60", "5"), line("L2", "60", "5")), List.of(r1, r2), List.of(),
        ledger);

    assertEquals(1, plans.size());
    assertEquals("L2", plans.get(0).line.id);
    assertEquals(2, plans.get(0).segments.size());
    assertSegment(plans.get(0).segments.get(0), "R1", "30");
    assertSegment(plans.get(0).segments.get(1), "R2", "30");
    assertEquals(0, q("30").compareTo(ledger.used(Kind.RECEIPT, "R1")));
    assertEquals(0, q("30").compareTo(ledger.used(Kind.RECEIPT, "R2")));
  }

  @Test
  public void aRefusedNonSplittableLineNeverTouchesTheLedger() {
    Ledger ledger = new Ledger();

    PurchaseInvoiceMatchingPlanner.plan(List.of(unsplittable("L1", "60", "5")),
        List.of(receipt("R1", "30", "5"), receipt("R2", "30", "5")), List.of(), ledger);

    assertEquals(0, ledger.used(Kind.RECEIPT, "R1").signum());
    assertEquals(0, ledger.used(Kind.RECEIPT, "R2").signum());
  }

  @Test
  public void anAcceptedNonSplittableLineDoesUpdateTheRealLedger() {
    Ledger ledger = new Ledger();

    PurchaseInvoiceMatchingPlanner.plan(List.of(unsplittable("L1", "40", "5")),
        List.of(receiptOf("R1", "100", "OL1", "100", "5")), List.of(), ledger);

    assertEquals(0, q("40").compareTo(ledger.used(Kind.RECEIPT, "R1")));
    assertEquals("the order line it draws on is counted too", 0,
        q("40").compareTo(ledger.used(Kind.ORDER, "OL1")));
  }

  @Test
  public void aSecondNonSplittableLineFindsWhatTheFirstOneTookAlreadyTaken() {
    // Both lines are 40 against one receipt of 60: the first fits whole, the second would need 20
    // more than exists, so it is refused.
    List<LinePlan> plans = plan(
        List.of(unsplittable("L1", "40", "5"), unsplittable("L2", "40", "5")),
        List.of(receipt("R1", "60", "5")), List.of());

    assertEquals(1, plans.size());
    assertEquals("L1", plans.get(0).line.id);
  }

  @Test
  public void aNonSplittableLineFallsBackToOrdersOnlyWhenNoReceiptHasPending() {
    List<LinePlan> plans = plan(List.of(unsplittable("L1", "40", "5")),
        List.of(receipt("R1", "0", "5")), List.of(order("O1", "100", "5")));

    assertEquals(1, plans.size());
    assertEquals(Kind.ORDER, plans.get(0).segments.get(0).source.kind);
    assertTrue(plans.get(0).isWhole());
  }

  @Test
  public void aNonSplittableLineNeedingTwoOrderLinesStaysUnlinked() {
    List<LinePlan> plans = plan(List.of(unsplittable("L1", "60", "5")), List.of(),
        List.of(order("O1", "30", "5"), order("O2", "30", "5")));

    assertTrue(plans.isEmpty());
  }

  @Test
  public void aLedgerCopyIsIndependentOfItsOriginal() {
    Ledger original = new Ledger();
    original.takeFromReceipt("R1", "OL1", q("10"));

    Ledger copy = original.copy();
    copy.takeFromReceipt("R1", "OL1", q("5"));
    copy.takeFromOrder("OL2", q("7"));

    assertEquals(0, q("10").compareTo(original.used(Kind.RECEIPT, "R1")));
    assertEquals(0, q("10").compareTo(original.used(Kind.ORDER, "OL1")));
    assertEquals(0, original.used(Kind.ORDER, "OL2").signum());
    assertEquals(0, q("15").compareTo(copy.used(Kind.RECEIPT, "R1")));
    assertEquals(0, q("15").compareTo(copy.used(Kind.ORDER, "OL1")));
    assertEquals(0, q("7").compareTo(copy.used(Kind.ORDER, "OL2")));
  }

  // ── a non-splittable line takes the FIRST candidate that fits it, not only the oldest ──────

  @Test
  public void aNonSplittableLineSkipsAnOlderCandidateThatIsTooSmallAndTakesTheNewerOneThatFits() {
    // 60 against R1 (older, pending 30) and R2 (newer, pending 100): R1 cannot take it, R2 can.
    List<LinePlan> plans = plan(List.of(unsplittable("L1", "60", "5")),
        List.of(receipt("R1", "30", "5"), receipt("R2", "100", "5")), List.of());

    assertEquals(1, plans.size());
    assertTrue(plans.get(0).isWhole());
    assertSegment(plans.get(0).segments.get(0), "R2", "60");
    assertEquals(0, plans.get(0).remainder.signum());
  }

  @Test
  public void aNonSplittableLineTakesTheOldestOfTheCandidatesThatFit() {
    List<LinePlan> plans = plan(List.of(unsplittable("L1", "60", "5")),
        List.of(receipt("R1", "30", "5"), receipt("R2", "100", "5"), receipt("R3", "80", "5")),
        List.of());

    assertSegment(plans.get(0).segments.get(0), "R2", "60");
  }

  @Test
  public void aNonSplittableLineThatNoSingleCandidateCanTakeStaysUnlinkedAndLeavesTheLedgerAlone() {
    // 30 + 40 = 70 would cover 60, but only by splitting: no candidate fits on its own.
    Ledger ledger = new Ledger();

    List<LinePlan> plans = PurchaseInvoiceMatchingPlanner.plan(
        List.of(unsplittable("L1", "60", "5")),
        List.of(receipt("R1", "30", "5"), receipt("R2", "40", "5")), List.of(), ledger);

    assertTrue(plans.isEmpty());
    assertEquals(0, ledger.used(Kind.RECEIPT, "R1").signum());
    assertEquals(0, ledger.used(Kind.RECEIPT, "R2").signum());
  }

  @Test
  public void twoNonSplittableLinesAgainstOneReceiptOnlyTheFirstOneLinks() {
    // 60 takes 60 of the 100; the 50 that follows no longer fits in the 40 left.
    Ledger ledger = new Ledger();

    List<LinePlan> plans = PurchaseInvoiceMatchingPlanner.plan(
        List.of(unsplittable("L1", "60", "5"), unsplittable("L2", "50", "5")),
        List.of(receipt("R1", "100", "5")), List.of(), ledger);

    assertEquals(1, plans.size());
    assertEquals("L1", plans.get(0).line.id);
    assertSegment(plans.get(0).segments.get(0), "R1", "60");
    assertEquals("the real ledger holds only what L1 took", 0,
        q("60").compareTo(ledger.used(Kind.RECEIPT, "R1")));
  }

  @Test
  public void anExactCandidateIsPreferredOverAnOlderOneThatMerelyFits() {
    List<LinePlan> plans = plan(List.of(unsplittable("L1", "60", "5")),
        List.of(receipt("R1", "100", "5"), receipt("R2", "60", "5")), List.of());

    assertSegment(plans.get(0).segments.get(0), "R2", "60");
  }

  @Test
  public void amongExactCandidatesTheOneAtTheInvoicedPriceStillWins() {
    List<LinePlan> plans = plan(List.of(unsplittable("L1", "60", "7")),
        List.of(receipt("R1", "60", "5"), receipt("R2", "60", "7")), List.of());

    assertSegment(plans.get(0).segments.get(0), "R2", "60");
  }

  @Test
  public void aNonSplittableLineUsesTheFirstOrderLineThatFitsWhenNoReceiptHasPending() {
    List<LinePlan> plans = plan(List.of(unsplittable("L1", "60", "5")),
        List.of(receipt("R1", "0", "5")), List.of(order("O1", "30", "5"), order("O2", "100", "5")));

    assertEquals(1, plans.size());
    assertEquals(Kind.ORDER, plans.get(0).segments.get(0).source.kind);
    assertSegment(plans.get(0).segments.get(0), "O2", "60");
    assertNull(plans.get(0).segments.get(0).receiptLineId());
  }

  @Test
  public void ordersAreNotConsultedForANonSplittableLineWhileAReceiptStillHasPending() {
    // R1 has pending (30) but too little for 60: the order that would fit is NOT used, because
    // orders are only a fallback when no receipt has pending at all.
    List<LinePlan> plans = plan(List.of(unsplittable("L1", "60", "5")),
        List.of(receipt("R1", "30", "5")), List.of(order("O1", "100", "5")));

    assertTrue(plans.isEmpty());
  }

  @Test
  public void aNonSplittableReceiptTakenWholeAlsoDrawsOnItsOrderLineThroughTheLedger() {
    Ledger ledger = new Ledger();

    PurchaseInvoiceMatchingPlanner.plan(List.of(unsplittable("L1", "60", "5")),
        List.of(receiptOf("R1", "30", "OL1", "100", "5"), receiptOf("R2", "100", "OL1", "100", "5")),
        List.of(), ledger);

    assertEquals(0, q("60").compareTo(ledger.used(Kind.RECEIPT, "R2")));
    assertEquals(0, q("60").compareTo(ledger.used(Kind.ORDER, "OL1")));
    assertEquals(0, ledger.used(Kind.RECEIPT, "R1").signum());
  }

  @Test
  public void aNonSplittableLineWithNoPositiveQuantityIsNotPlanned() {
    assertTrue(plan(List.of(unsplittable("L1", "0", "5")), List.of(receipt("R1", "10", "5")),
        List.of()).isEmpty());
  }
}
