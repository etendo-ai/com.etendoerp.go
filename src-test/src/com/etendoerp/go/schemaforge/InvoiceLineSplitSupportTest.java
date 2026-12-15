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
import static org.junit.Assert.assertTrue;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import com.etendoerp.go.schemaforge.InvoiceLineSplitSupport.Numbered;
import com.etendoerp.go.schemaforge.InvoiceLineSplitSupport.Numbering;

/**
 * The arithmetic of splitting an invoice line: how the amounts are shared between the pieces so
 * the invoice total never moves, and which line numbers the new pieces take.
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceLineSplitSupport
 */
public class InvoiceLineSplitSupportTest {

  private static BigDecimal q(String value) {
    return new BigDecimal(value);
  }

  private static List<BigDecimal> qs(String... values) {
    return java.util.Arrays.stream(values).map(BigDecimal::new).collect(
        java.util.stream.Collectors.toList());
  }

  private static BigDecimal sum(List<BigDecimal> values) {
    BigDecimal total = BigDecimal.ZERO;
    for (BigDecimal value : values) {
      total = total.add(value);
    }
    return total;
  }

  // ── shareAmount ────────────────────────────────────────────────────────────────────────────

  @Test
  public void aSinglePieceKeepsTheWholeAmount() {
    List<BigDecimal> shares = InvoiceLineSplitSupport.shareAmount(q("123.45"), qs("10"), q("10"),
        2);

    assertEquals(1, shares.size());
    assertEquals(0, q("123.45").compareTo(shares.get(0)));
  }

  @Test
  public void aSixtyFortySplitSharesTheAmountByQuantity() {
    List<BigDecimal> shares = InvoiceLineSplitSupport.shareAmount(q("500.00"), qs("60", "40"),
        q("100"), 2);

    assertEquals(0, q("300.00").compareTo(shares.get(0)));
    assertEquals(0, q("200.00").compareTo(shares.get(1)));
  }

  @Test
  public void aThreeWaySplitThatDoesNotDivideEvenlyKeepsTheExactTotal() {
    // Cumulative rounding of 100.01 over 33 / 33 / 34: the running share is 33.00, then 66.01
    // (66.0066 rounded), and the last piece closes to the exact total.
    List<BigDecimal> shares = InvoiceLineSplitSupport.shareAmount(q("100.01"),
        qs("33", "33", "34"), q("100"), 2);

    assertEquals(3, shares.size());
    assertEquals(0, q("33.00").compareTo(shares.get(0)));
    assertEquals(0, q("33.01").compareTo(shares.get(1)));
    assertEquals(0, q("34.00").compareTo(shares.get(2)));
    assertEquals(0, q("100.01").compareTo(sum(shares)));
  }

  @Test
  public void equalThirdsAreRoundedCumulativelyAndTheLastPieceClosesToTheTotal() {
    // Running share of 10.00: 3.33, then 6.67 (6.666 rounded half up), then 10.00. The pieces are
    // therefore 3.33 / 3.34 / 3.33: the extra cent lands where the running share crosses a
    // rounding boundary, not on the last piece.
    List<BigDecimal> shares = InvoiceLineSplitSupport.shareAmount(q("10.00"),
        qs("1", "1", "1"), q("3"), 2);

    assertEquals(0, q("3.33").compareTo(shares.get(0)));
    assertEquals(0, q("3.34").compareTo(shares.get(1)));
    assertEquals(0, q("3.33").compareTo(shares.get(2)));
    assertEquals(0, q("10.00").compareTo(sum(shares)));
  }

  @Test
  public void aTinyLastQuantityNeverMakesAPieceNegative() {
    // Rounding each piece on its own would leave -0.02 for the last piece (0.10 - 4 * 0.03 - ...):
    // the cumulative running share is monotonic, so no piece can be negative.
    List<BigDecimal> shares = InvoiceLineSplitSupport.shareAmount(q("0.10"),
        qs("1", "1", "1", "1", "0.000001"), q("4.000001"), 2);

    assertEquals(List.of(q("0.02"), q("0.03"), q("0.02"), q("0.03"), q("0.00")),
        shares.stream().map(v -> v.setScale(2)).collect(java.util.stream.Collectors.toList()));
    assertEquals(0, q("0.10").compareTo(sum(shares)));
  }

  @Test
  public void aSmallTotalOverUnequalQuantitiesPutsTheRoundedShareFirstAndTheRestLast() {
    List<BigDecimal> shares = InvoiceLineSplitSupport.shareAmount(q("0.07"), qs("4", "3"), q("7"),
        2);

    assertEquals(0, q("0.04").compareTo(shares.get(0)));
    assertEquals(0, q("0.03").compareTo(shares.get(1)));
    assertEquals(0, q("0.07").compareTo(sum(shares)));
  }

  @Test
  public void aNegativeTotalKeepsEveryPieceNegativeAndAddsUpExactly() {
    // A credit amount: the running share moves monotonically downwards.
    List<BigDecimal> shares = InvoiceLineSplitSupport.shareAmount(q("-10.00"),
        qs("1", "1", "1"), q("3"), 2);

    assertEquals(3, shares.size());
    for (BigDecimal share : shares) {
      assertTrue("every piece of a negative total is negative: " + share, share.signum() < 0);
    }
    assertEquals(0, q("-3.33").compareTo(shares.get(0)));
    assertEquals(0, q("-3.34").compareTo(shares.get(1)));
    assertEquals(0, q("-3.33").compareTo(shares.get(2)));
    assertEquals(0, q("-10.00").compareTo(sum(shares)));
  }

  @Test
  public void forManyRandomSplitsNoPieceIsNegativeAndTheSumIsExact() {
    java.util.Random random = new java.util.Random(6520L);
    for (int round = 0; round < 2000; round++) {
      int pieces = 1 + random.nextInt(6);
      List<BigDecimal> quantities = new java.util.ArrayList<>();
      BigDecimal totalQuantity = BigDecimal.ZERO;
      for (int i = 0; i < pieces; i++) {
        // From a tiny fraction to a large quantity, 6 decimals like the engine's quantities.
        BigDecimal quantity = BigDecimal.valueOf(1 + random.nextInt(2_000_000), 6)
            .multiply(BigDecimal.valueOf(1L + random.nextInt(50)));
        quantities.add(quantity);
        totalQuantity = totalQuantity.add(quantity);
      }
      BigDecimal total = BigDecimal.valueOf(1 + random.nextInt(2_000_000), 2);

      List<BigDecimal> shares = InvoiceLineSplitSupport.shareAmount(total, quantities,
          totalQuantity, 2);

      String context = "round " + round + " total " + total + " quantities " + quantities;
      assertEquals(context, pieces, shares.size());
      for (BigDecimal share : shares) {
        assertTrue(context + " share " + share, share.signum() >= 0);
      }
      assertEquals(context, 0, total.compareTo(sum(shares)));
    }
  }

  @Test
  public void halfUpRoundingIsUsedForTheRoundedPieces() {
    // 1.00 * 1 / 8 = 0.125 -> 0.13 (HALF_UP); the last takes 0.87.
    List<BigDecimal> shares = InvoiceLineSplitSupport.shareAmount(q("1.00"), qs("1", "7"), q("8"),
        2);

    assertEquals(0, q("0.13").compareTo(shares.get(0)));
    assertEquals(0, q("0.87").compareTo(shares.get(1)));
  }

  @Test
  public void netTaxableAndGrossAreEachSharedToTheirOwnExactTotal() {
    BigDecimal totalQty = q("100");
    List<BigDecimal> quantities = qs("33", "33", "34");
    for (String total : new String[] {"1234.57", "1000.00", "1210.01", "0.05"}) {
      List<BigDecimal> shares = InvoiceLineSplitSupport.shareAmount(q(total), quantities, totalQty,
          2);

      assertEquals("total " + total, 0, q(total).compareTo(sum(shares)));
    }
  }

  @Test
  public void aQuantityShareUsesTheScaleItIsGiven() {
    List<BigDecimal> shares = InvoiceLineSplitSupport.shareAmount(q("1"), qs("1", "2"), q("3"), 6);

    assertEquals(0, q("0.333333").compareTo(shares.get(0)));
    assertEquals(0, q("0.666667").compareTo(shares.get(1)));
    assertEquals(0, q("1").compareTo(sum(shares)));
  }

  // ── number ─────────────────────────────────────────────────────────────────────────────────

  private static Numbering number(List<Numbered> existing, Map<String, Integer> extra) {
    return InvoiceLineSplitSupport.number(existing, extra);
  }

  @Test
  public void anExtraPieceTakesTheNextFreeNumberRightAfterItsLine() {
    Numbering numbering = number(
        List.of(new Numbered("A", 10), new Numbered("B", 20), new Numbered("C", 30)),
        Map.of("A", 1));

    assertEquals(List.of(11L), numbering.extras.get("A"));
    assertTrue("nothing was renumbered", numbering.renumbered.isEmpty());
  }

  @Test
  public void severalExtraPiecesTakeConsecutiveNumbers() {
    Numbering numbering = number(List.of(new Numbered("A", 10), new Numbered("B", 20)),
        Map.of("A", 3));

    assertEquals(List.of(11L, 12L, 13L), numbering.extras.get("A"));
    assertTrue(numbering.renumbered.isEmpty());
  }

  @Test
  public void twoLinesWithTheSameNumberAreOrderedByIdSoTheNumberingIsStable() {
    // Both lines are 10: the id breaks the tie, so A comes first and B is the line right after it,
    // which leaves A no free number (it would be the last one, with room, if B came first).
    Numbering numbering = number(List.of(new Numbered("B", 10), new Numbered("A", 10)),
        Map.of("A", 1));

    assertEquals("the piece follows A", List.of(20L), numbering.extras.get("A"));
    assertEquals("B moves after the piece", Long.valueOf(30), numbering.renumbered.get("B"));
  }

  @Test
  public void theLastLineHasNoUpperBound() {
    Numbering numbering = number(List.of(new Numbered("A", 10), new Numbered("B", 20)),
        Map.of("B", 5));

    assertEquals(List.of(21L, 22L, 23L, 24L, 25L), numbering.extras.get("B"));
    assertTrue(numbering.renumbered.isEmpty());
  }

  @Test
  public void splittingSeveralLinesWithRoomKeepsEveryExistingNumber() {
    Numbering numbering = number(
        List.of(new Numbered("A", 10), new Numbered("B", 20), new Numbered("C", 30)),
        Map.of("A", 1, "C", 2));

    assertEquals(List.of(11L), numbering.extras.get("A"));
    assertEquals(List.of(31L, 32L), numbering.extras.get("C"));
    assertTrue(numbering.renumbered.isEmpty());
  }

  @Test
  public void withNoGapTheWholeInvoiceIsRenumberedInStepsOfTenKeepingTheOrder() {
    // 10, 11, 12: line 10 cannot place a piece between 10 and 11.
    Numbering numbering = number(
        List.of(new Numbered("A", 10), new Numbered("B", 11), new Numbered("C", 12)),
        Map.of("A", 1));

    assertEquals("the piece follows its line", List.of(20L), numbering.extras.get("A"));
    assertEquals(Long.valueOf(30), numbering.renumbered.get("B"));
    assertEquals(Long.valueOf(40), numbering.renumbered.get("C"));
    assertEquals("A already is 10: it does not move", null, numbering.renumbered.get("A"));
  }

  @Test
  public void aGapTooSmallForTheExtraPiecesAlsoRenumbers() {
    // 10 and 12: one piece fits (11) but two do not.
    Numbering one = number(List.of(new Numbered("A", 10), new Numbered("B", 12)), Map.of("A", 1));
    Numbering two = number(List.of(new Numbered("A", 10), new Numbered("B", 12)), Map.of("A", 2));

    assertEquals(List.of(11L), one.extras.get("A"));
    assertTrue(one.renumbered.isEmpty());
    assertEquals(List.of(20L, 30L), two.extras.get("A"));
    assertEquals(Long.valueOf(40), two.renumbered.get("B"));
  }

  @Test
  public void oneLineWithoutRoomRenumbersEvenTheLinesThatWouldHaveFit() {
    // A (10..20) has room, B (21..22) does not: the invoice is renumbered as a whole.
    Numbering numbering = number(
        List.of(new Numbered("A", 10), new Numbered("B", 21), new Numbered("C", 22)),
        Map.of("A", 1, "B", 1));

    assertEquals(List.of(20L), numbering.extras.get("A"));
    assertEquals(Long.valueOf(30), numbering.renumbered.get("B"));
    assertEquals(List.of(40L), numbering.extras.get("B"));
    assertEquals(Long.valueOf(50), numbering.renumbered.get("C"));
  }

  @Test
  public void inactiveOrUnsortedLinesAreAllCountedAndTheOrderIsByLineThenId() {
    // The service hands ALL the lines of the invoice, in any order.
    Numbering numbering = number(
        List.of(new Numbered("C", 30), new Numbered("A", 10), new Numbered("B", 20)),
        Map.of("A", 1));

    assertEquals(List.of(11L), numbering.extras.get("A"));
    assertTrue(numbering.renumbered.isEmpty());
  }

  @Test
  public void aSplitThatNeedsNoExtraNumbersReturnsEmptyMaps() {
    Numbering numbering = number(List.of(new Numbered("A", 10)), Map.of());

    assertTrue(numbering.extras.isEmpty());
    assertTrue(numbering.renumbered.isEmpty());
  }
}
