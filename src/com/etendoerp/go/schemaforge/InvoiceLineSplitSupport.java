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

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The arithmetic of splitting an invoice line into several (ETP-6520), as pure functions: how the
 * amounts are shared between the pieces and which line numbers the new pieces take.
 */
final class InvoiceLineSplitSupport {

  /** Step of a renumbered invoice (10, 20, 30, ...), the convention of the document windows. */
  static final long RENUMBER_STEP = 10L;

  private InvoiceLineSplitSupport() {
  }

  /**
   * Shares {@code total} between pieces of the given quantities by CUMULATIVE rounding: piece i is
   * {@code round(total * cum_i / totalQuantity) - round(total * cum_(i-1) / totalQuantity)} (HALF_UP,
   * {@code scale} decimals, {@code cum_i} the quantity of the pieces up to and including i), and the
   * last piece closes to the exact total. The running share is monotonic, so no piece is ever
   * negative for a positive total (rounding each piece on its own and leaving the rest to the last
   * one is not: {@code 0.10} over {@code 1/1/1/1/0.000001} would leave the last piece at
   * {@code -0.02}), and the pieces always add up to {@code total}.
   *
   * @param total         the amount of the whole line
   * @param quantities    the quantity of each piece, in order
   * @param totalQuantity the quantity of the whole line (the sum of {@code quantities})
   * @param scale         the decimals of the rounded shares
   * @return one amount per piece
   */
  static List<BigDecimal> shareAmount(BigDecimal total, List<BigDecimal> quantities,
      BigDecimal totalQuantity, int scale) {
    List<BigDecimal> shares = new ArrayList<>();
    BigDecimal assigned = BigDecimal.ZERO;
    BigDecimal cumulative = BigDecimal.ZERO;
    for (int i = 0; i < quantities.size(); i++) {
      if (i == quantities.size() - 1) {
        shares.add(total.subtract(assigned));
      } else {
        cumulative = cumulative.add(quantities.get(i));
        BigDecimal running = total.multiply(cumulative)
            .divide(totalQuantity, scale, RoundingMode.HALF_UP);
        shares.add(running.subtract(assigned));
        assigned = running;
      }
    }
    return shares;
  }

  /** An existing invoice line, for numbering: its id and its current number. */
  static final class Numbered {
    final String id;
    final long lineNo;

    Numbered(String id, long lineNo) {
      this.id = id;
      this.lineNo = lineNo;
    }
  }

  /** The numbers decided: the extra pieces of each split line, and the lines that moved. */
  static final class Numbering {
    /** The numbers of the extra pieces of a split line, in order (one per extra piece). */
    final Map<String, List<Long>> extras;
    /** The new number of an EXISTING line, only for the lines that changed (empty when none). */
    final Map<String, Long> renumbered;

    Numbering(Map<String, List<Long>> extras, Map<String, Long> renumbered) {
      this.extras = extras;
      this.renumbered = renumbered;
    }
  }

  /** The {@code count} line numbers that follow {@code lineNo}, one by one. */
  private static List<Long> consecutiveAfter(long lineNo, int count) {
    List<Long> numbers = new ArrayList<>();
    for (int k = 1; k <= count; k++) {
      numbers.add(lineNo + k);
    }
    return numbers;
  }

  /**
   * The line numbers of the extra pieces. Each extra piece takes the next free number right after
   * its line ({@code L+1}, {@code L+2}, ...) as long as it stays below the number of the next
   * line; when any split line has no such gap the whole invoice is renumbered in steps of
   * {@value #RENUMBER_STEP} (each line followed by its extra pieces), so the order is kept.
   *
   * @param existing the lines of the invoice (all of them), in any order
   * @param extra    for each split line, how many pieces it adds besides itself (&gt;= 1)
   * @return the numbering to apply
   */
  static Numbering number(List<Numbered> existing, Map<String, Integer> extra) {
    List<Numbered> sorted = new ArrayList<>(existing);
    sorted.sort((a, b) -> a.lineNo != b.lineNo ? Long.compare(a.lineNo, b.lineNo)
        : a.id.compareTo(b.id));
    Map<String, List<Long>> extras = new LinkedHashMap<>();
    boolean fits = true;
    for (int i = 0; i < sorted.size() && fits; i++) {
      Numbered line = sorted.get(i);
      int count = extra.getOrDefault(line.id, 0);
      if (count == 0) {
        continue;
      }
      long limit = i + 1 < sorted.size() ? sorted.get(i + 1).lineNo : Long.MAX_VALUE;
      if (line.lineNo + count >= limit) {
        fits = false; // ends the loop through its condition
      } else {
        extras.put(line.id, consecutiveAfter(line.lineNo, count));
      }
    }
    if (fits) {
      return new Numbering(extras, new HashMap<>());
    }
    return renumberAll(sorted, extra);
  }

  private static Numbering renumberAll(List<Numbered> sorted, Map<String, Integer> extra) {
    Map<String, List<Long>> extras = new LinkedHashMap<>();
    Map<String, Long> renumbered = new LinkedHashMap<>();
    long next = RENUMBER_STEP;
    for (Numbered line : sorted) {
      if (line.lineNo != next) {
        renumbered.put(line.id, next);
      }
      next += RENUMBER_STEP;
      int count = extra.getOrDefault(line.id, 0);
      if (count > 0) {
        List<Long> numbers = new ArrayList<>();
        for (int k = 0; k < count; k++) {
          numbers.add(next);
          next += RENUMBER_STEP;
        }
        extras.put(line.id, numbers);
      }
    }
    return new Numbering(extras, renumbered);
  }
}
