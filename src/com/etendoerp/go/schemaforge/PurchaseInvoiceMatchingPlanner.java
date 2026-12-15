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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The allocation rules of the purchase-invoice auto-matching (ETP-6520), as pure logic: no DAL, no
 * SQL, no session. {@link PurchaseInvoiceMatchingService} reads the lines and the candidates,
 * locks them, hands them here and writes the plan; this class only decides.
 *
 * <p>For each invoice line, in the order given:
 * <ol>
 *   <li>the candidates are the vendor receipt lines of the same product and unit that still have
 *       quantity to invoice; ONLY when none has any, the purchase order lines in the same
 *       situation;</li>
 *   <li>a candidate whose pending equals the line quantity wins (several: the one priced like the
 *       line first, else the oldest);</li>
 *   <li>otherwise the quantity is consumed oldest first, one segment per candidate (the line is
 *       split); what no candidate can take is the remainder, left unlinked;</li>
 *   <li>no candidate at all: the line is not in the plan, nothing is written for it.</li>
 * </ol>
 * A line that is not {@link Line#splittable} is matched whole or not at all: an exact match, else
 * the first candidate in age order that can take the whole quantity; otherwise it is left unlinked.
 *
 * <p>"Pending" is the EFFECTIVE pending ({@link Source#effectivePending}): for a receipt line that
 * has an order line, the smaller of the receipt's and the order line's, each reduced by what the
 * {@link Ledger} says this same invoice already took. The ledger is shared by all lines, so two
 * lines of one invoice never take the same quantity twice. Price only breaks ties between exact
 * candidates; it never excludes one.
 */
final class PurchaseInvoiceMatchingPlanner {

  private PurchaseInvoiceMatchingPlanner() {
  }

  /** One invoice line to match: its quantity and the unit price it was invoiced at. */
  static final class Line {
    final String id;
    final long lineNo;
    final String productId;
    final String uomId;
    final BigDecimal quantity;
    final BigDecimal price;
    /**
     * Whether the line may be split into several. A line that cannot (a line-level tax rounds per
     * piece, or it carries accounting-dimension or offer children a copy would not follow) is
     * only matched when ONE source takes its whole quantity.
     */
    final boolean splittable;

    Line(String id, long lineNo, String productId, String uomId, BigDecimal quantity,
        BigDecimal price) {
      this(id, lineNo, productId, uomId, quantity, price, true);
    }

    Line(String id, long lineNo, String productId, String uomId, BigDecimal quantity,
        BigDecimal price, boolean splittable) {
      this.id = id;
      this.lineNo = lineNo;
      this.productId = productId;
      this.uomId = uomId;
      this.quantity = quantity;
      this.price = price;
      this.splittable = splittable;
    }
  }

  /** Which document a {@link Source} is a line of. */
  enum Kind { RECEIPT, ORDER }

  /**
   * A line that can take invoiced quantity: a receipt line ({@code orderLineId} is its order line,
   * when it has one) or an order line. The candidates are handed over already in the order they are
   * consumed in (oldest first, deterministic).
   */
  static final class Source {
    final Kind kind;
    final String id;
    final String documentNo;
    final long lineNo;
    final String productId;
    final String uomId;
    /** The line's own pending: receipt (moved minus matched) or order line (ordered minus invoiced). */
    final BigDecimal pending;
    /** Receipt only: its order line; {@code null} for an order line or a receipt without order. */
    final String orderLineId;
    /** Receipt only: the order line's own pending; {@code null} when it has no order line. */
    final BigDecimal orderPending;
    /** The price the line was bought at (the order line's; a receipt is priced through it). */
    final BigDecimal price;

    // One value per column of the candidate query: a holder type would only repeat these fields.
    @SuppressWarnings("java:S107")
    Source(Kind kind, String id, String documentNo, long lineNo, String productId, String uomId,
        BigDecimal pending, String orderLineId, BigDecimal orderPending, BigDecimal price) {
      this.kind = kind;
      this.id = id;
      this.documentNo = documentNo;
      this.lineNo = lineNo;
      this.productId = productId;
      this.uomId = uomId;
      this.pending = pending;
      this.orderLineId = orderLineId;
      this.orderPending = orderPending;
      this.price = price;
    }

    /** The order line this source draws on: itself for an order line, its own for a receipt. */
    String orderLineKey() {
      return kind == Kind.ORDER ? id : orderLineId;
    }

    /**
     * What this source can still take: {@code min(receipt pending, order-line pending)} for a
     * receipt line with an order line, its own pending otherwise; each reduced by the ledger.
     */
    BigDecimal effectivePending(Ledger ledger) {
      BigDecimal own = pending.subtract(ledger.used(kind, id));
      if (kind == Kind.RECEIPT && orderLineId != null && orderPending != null) {
        own = own.min(orderPending.subtract(ledger.used(Kind.ORDER, orderLineId)));
      }
      return own;
    }
  }

  /** The quantity this invoice has already taken from each receipt line and each order line. */
  static final class Ledger {
    private final Map<String, BigDecimal> receipts = new HashMap<>();
    private final Map<String, BigDecimal> orders = new HashMap<>();

    /** A copy to plan on without touching this one. */
    Ledger copy() {
      Ledger copy = new Ledger();
      copy.receipts.putAll(receipts);
      copy.orders.putAll(orders);
      return copy;
    }

    BigDecimal used(Kind kind, String id) {
      return (kind == Kind.RECEIPT ? receipts : orders).getOrDefault(id, BigDecimal.ZERO);
    }

    /** Records {@code quantity} taken from a receipt line (and from its order line, when it has one). */
    void takeFromReceipt(String receiptLineId, String orderLineId, BigDecimal quantity) {
      receipts.merge(receiptLineId, quantity, BigDecimal::add);
      if (orderLineId != null) {
        orders.merge(orderLineId, quantity, BigDecimal::add);
      }
    }

    /** Records {@code quantity} taken from an order line alone. */
    void takeFromOrder(String orderLineId, BigDecimal quantity) {
      orders.merge(orderLineId, quantity, BigDecimal::add);
    }

    /**
     * Records what a line that already carries its links (written by something else) holds: the
     * quantity counts against its receipt line and the order line it draws on, so the engine never
     * hands the same quantity to a second line of the same invoice.
     */
    void seed(String receiptLineId, String orderLineId, BigDecimal quantity) {
      if (receiptLineId != null) {
        takeFromReceipt(receiptLineId, orderLineId, quantity);
      } else if (orderLineId != null) {
        takeFromOrder(orderLineId, quantity);
      }
    }
  }

  /**
   * One slice of an invoice line. {@code source} is {@code null} for the remainder, which keeps no
   * link.
   */
  static final class Segment {
    final BigDecimal quantity;
    final Source source;

    Segment(BigDecimal quantity, Source source) {
      this.quantity = quantity;
      this.source = source;
    }

    /** The receipt line to link, or {@code null}. */
    String receiptLineId() {
      return source != null && source.kind == Kind.RECEIPT ? source.id : null;
    }

    /** The order line to link (a receipt's own, or the order line itself), or {@code null}. */
    String orderLineId() {
      return source == null ? null : source.orderLineKey();
    }
  }

  /** What to write for one invoice line: its linked segments and the unlinked remainder (>= 0). */
  static final class LinePlan {
    final Line line;
    final List<Segment> segments;
    final BigDecimal remainder;

    LinePlan(Line line, List<Segment> segments, BigDecimal remainder) {
      this.line = line;
      this.segments = segments;
      this.remainder = remainder;
    }

    /** The pieces the line becomes, in order: the linked segments, then the remainder, if any. */
    List<Segment> pieces() {
      List<Segment> pieces = new ArrayList<>(segments);
      if (remainder.signum() > 0) {
        pieces.add(new Segment(remainder, null));
      }
      return pieces;
    }

    /** Whether the line stays one piece (the whole quantity on one source): no split needed. */
    boolean isWhole() {
      return segments.size() == 1 && remainder.signum() == 0;
    }
  }

  /**
   * Plans every line against the candidates, updating {@code ledger} as it goes.
   *
   * @param lines    the eligible lines, in invoice-line order
   * @param receipts the receipt candidates, oldest first
   * @param orders   the order-line candidates, oldest first
   * @param ledger   what this invoice already holds; mutated with every segment planned
   * @return the plan of the lines that got at least one segment (a line with no candidate is absent)
   */
  static List<LinePlan> plan(List<Line> lines, List<Source> receipts, List<Source> orders,
      Ledger ledger) {
    List<LinePlan> plans = new ArrayList<>();
    for (Line line : lines) {
      LinePlan plan = planLine(line, receipts, orders, ledger);
      if (plan != null) {
        plans.add(plan);
      }
    }
    return plans;
  }

  /**
   * Plans one line. A line that cannot be split is matched WHOLE or not at all: an exact match
   * (same rule as any line), else the first candidate in age order whose effective pending takes
   * the whole quantity, even when an older candidate with less pending was skipped. Anything else
   * (no candidate can take it all) leaves it unlinked and the ledger untouched.
   */
  private static LinePlan planLine(Line line, List<Source> receipts, List<Source> orders,
      Ledger ledger) {
    if (line.splittable) {
      return planSplittable(line, receipts, orders, ledger);
    }
    return planWhole(line, receipts, orders, ledger);
  }

  private static LinePlan planWhole(Line line, List<Source> receipts, List<Source> orders,
      Ledger ledger) {
    List<Source> pool = withPending(line, receipts, ledger);
    if (pool.isEmpty()) {
      pool = withPending(line, orders, ledger);
    }
    if (pool.isEmpty() || line.quantity == null || line.quantity.signum() <= 0) {
      return null;
    }
    Source chosen = exactMatch(line, pool, ledger);
    if (chosen == null) {
      for (Source source : pool) {
        if (source.effectivePending(ledger).compareTo(line.quantity) >= 0) {
          chosen = source;
          break;
        }
      }
    }
    if (chosen == null) {
      return null;
    }
    take(chosen, line.quantity, ledger);
    List<Segment> segments = new ArrayList<>();
    segments.add(new Segment(line.quantity, chosen));
    return new LinePlan(line, segments, BigDecimal.ZERO);
  }

  private static LinePlan planSplittable(Line line, List<Source> receipts, List<Source> orders,
      Ledger ledger) {
    List<Source> pool = withPending(line, receipts, ledger);
    if (pool.isEmpty()) {
      pool = withPending(line, orders, ledger);
    }
    if (pool.isEmpty() || line.quantity == null || line.quantity.signum() <= 0) {
      return null;
    }
    Source exact = exactMatch(line, pool, ledger);
    List<Segment> segments = new ArrayList<>();
    if (exact != null) {
      take(exact, line.quantity, ledger);
      segments.add(new Segment(line.quantity, exact));
      return new LinePlan(line, segments, BigDecimal.ZERO);
    }
    BigDecimal left = line.quantity;
    for (int i = 0; i < pool.size() && left.signum() != 0; i++) {
      Source source = pool.get(i);
      // Re-read at the moment of taking: a segment just planned may have used the order line this
      // source shares with it.
      BigDecimal available = source.effectivePending(ledger);
      if (available.signum() <= 0) {
        continue;
      }
      BigDecimal taken = left.min(available);
      take(source, taken, ledger);
      segments.add(new Segment(taken, source));
      left = left.subtract(taken);
    }
    return segments.isEmpty() ? null : new LinePlan(line, segments, left);
  }

  private static List<Source> withPending(Line line, List<Source> sources, Ledger ledger) {
    List<Source> pool = new ArrayList<>();
    for (Source source : sources) {
      if (line.productId.equals(source.productId) && line.uomId.equals(source.uomId)
          && source.effectivePending(ledger).signum() > 0) {
        pool.add(source);
      }
    }
    return pool;
  }

  /** The candidate whose pending equals the quantity: the one priced like the line, else the oldest. */
  private static Source exactMatch(Line line, List<Source> pool, Ledger ledger) {
    Source oldest = null;
    for (Source source : pool) {
      if (source.effectivePending(ledger).compareTo(line.quantity) != 0) {
        continue;
      }
      if (samePrice(line.price, source.price)) {
        return source;
      }
      if (oldest == null) {
        oldest = source;
      }
    }
    return oldest;
  }

  private static boolean samePrice(BigDecimal linePrice, BigDecimal sourcePrice) {
    return linePrice != null && sourcePrice != null && linePrice.compareTo(sourcePrice) == 0;
  }

  private static void take(Source source, BigDecimal quantity, Ledger ledger) {
    if (source.kind == Kind.RECEIPT) {
      ledger.takeFromReceipt(source.id, source.orderLineId, quantity);
    } else {
      ledger.takeFromOrder(source.id, quantity);
    }
  }
}
