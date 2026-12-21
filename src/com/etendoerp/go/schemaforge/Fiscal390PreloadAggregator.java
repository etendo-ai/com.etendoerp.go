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

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Modelo 390 preload from the Modelo 303 self-assessments of the exercise, and the "cuadre"
 * (reconciliation) of the annual result with them (ETP-5716). Pure: no DAL, no request — the
 * caller ({@link Fiscal390PreloadSupport}) loads the declarations and their boxes.
 *
 * <p><b>Which 303 counts for a period.</b> A period can have several declarations (the
 * rectificativa flow, {@code DECL_SEQ}). The winner is the latest SUBMITTED one; a period with no
 * submitted declaration uses its latest draft ({@link #selectWinners}). A submitted declaration
 * also wins over a draft of an OVERLAPPING period of the other periodicity (a monthly draft 01
 * under a submitted T1, a draft T1 over a submitted 01): such a draft is ignored entirely
 * ({@link #draftsCoveredBySubmitted}, warning {@link #W_DRAFT_IGNORED}), so it never adds a month
 * twice nor flips the year's periodicity.
 *
 * <p><b>The figure of a period</b> is box [69] of the winner minus its fuel advance payment [112],
 * after its manual overrides and the 303 derivation ({@link #effectiveBoxes}, a port of the
 * frontend {@code recomputeDerivedBoxes}): the full result of the period after the compensation
 * [78] it applied and the modelo 319 advance payments it deducted. [71] is not used because a
 * rectificativa subtracts in [70] what the replaced declaration already declared — [69] − [112] is
 * the period's complete result either way (an ordinary declaration has [70] = [109] = 0, so
 * [69] − [112] = [71]). [112] only exists from the 2026 design on, and only for a MONTHLY 303 of
 * periods 02-12 (DR303e26v101 page 3 [112] Nota 2): a [112] stored on a quarter or on a monthly
 * January is dropped ({@link #effectiveBoxes}), like the screen and the file drop it; earlier 303s
 * have none (0).
 *
 * <p><b>303 → 390 mapping</b> (AEAT "Instrucciones del modelo 390", block 9 and boxes 85/93):
 * <pre>
 *   [69] &gt; 0                        → INGRESAR_&lt;end month&gt;          (Σ = [95])
 *   [69] &lt; 0, tipo D/V/X (refund)    → monthly register: DEVOLVER_&lt;end month&gt; (Σ = [96])
 *                                     otherwise, last period: [98] TOTAL_LASTPERIOD_DEVOLVER
 *   [69] &lt; 0, otherwise (compensate) → last period: [97] TOTAL_LASTPERIOD
 *                                     earlier period: a credit generated in the year (pool)
 *   Σ [78], oldest credits first     → [85] LIQANUAL_COMPENSATION (prior-year credits applied),
 *                                     or [93] COMMON_TERRITORY_COMPENSATION in territory mode
 *   in-year credits never applied    → [662] LIQANUAL_ENDCOMPENSATION
 *   last 303 [65] / [89] [90] [91] [92] → [87] COMMON_TERRITORY / [88] ALAVA / [89] GUIPUZCOA /
 *                                       [90] VIZCAYA / [91] NAVARRA, only when Σ 303[89..92] &gt; 0
 *   Σ [43]                           → [63] 390INVESTMENT_REGULARIZATION (regularización de bienes
 *                                     de inversión: entered by hand in the 303s, it is part of
 *                                     their [45], so the 390 must carry the same amount or its
 *                                     result no longer matches theirs)
 *   Σ [112]                          → [112] 390FUEL_ADVANCE_PAYMENT (pago a cuenta de entregas de
 *                                     gasolinas, gasóleos y biocarburantes; 2026 design on only,
 *                                     {@link #addFuelAdvancePayment}): the 390 takes it off [86] /
 *                                     [94] exactly as each 303 took it off its result, so block 9
 *                                     and the annual result keep matching (PAR016)
 * </pre>
 * A quarter's amount goes to its closing month (T1 → 03 … T4 → 12): classic only has per-month
 * inputs and AEAT only reads their sums. A refund outside the last period without the monthly
 * register cannot be a 390 refund (classic {@code AEAT390_MonthlyReturn_Check}); it is treated as a
 * credit to compensate and reported ({@code REFUND_WITHOUT_MONTHLY_REGISTER}).
 *
 * <p><b>[85] / [662] — credits, oldest first.</b> AEAT: [85] are the credits "generadas en
 * ejercicios anteriores y aplicadas en el ejercicio"; [662] the credits "generadas en el ejercicio
 * en alguno de los períodos distintos del último cuando no se hubiesen aplicado". Both come from
 * one walk in period order: each period's [78] consumes the prior-year carry first (the first
 * 303's [110], "cuotas a compensar pendientes de periodos anteriores"), then the credits generated
 * earlier in the year. When the first 303 carries no [110] the carry is unknown and every [78] is
 * taken as prior-year (the literal AEAT text, "consignadas en la casilla 78");
 * {@code PRIOR_CARRY_UNKNOWN} reports it.
 *
 * <p><b>Cuadre.</b> {@code expectedResult = [95] − [96] − [97] − [98] − [662]}, all from the 303s.
 * Over the year Σ[69] = Σ([66] + [77] + [68] + [108]) − Σ[78], and the annual result is
 * [86] = [84] + [659] − [85] (territory: [94] = [92] + [659] − [93]); with [84] ≈ Σ([66] + [68] +
 * [108]) and [659] ≈ Σ[77] both sides reduce to Σ[69] + (in-year credits applied), so a 390 that
 * matches its 303s has {@code annualResult = expectedResult}. The 303 figures are the common
 * territory's share ([66] = [64] × [65] %), hence [94] in territory mode.
 */
final class Fiscal390PreloadAggregator {


  static final String PERIODICITY_MONTHLY = "monthly";
  static final String PERIODICITY_QUARTERLY = "quarterly";

  static final String KIND_PAY = "pay";
  static final String KIND_REFUND = "refund";
  static final String KIND_COMPENSATE = "compensate";
  static final String KIND_ZERO = "zero";

  static final String W_MISSING = "MISSING_303";
  static final String W_LAST_PERIOD_MISSING = "LAST_PERIOD_MISSING";
  static final String W_DRAFT = "DRAFT_303";
  static final String W_DRAFT_IGNORED = "DRAFT_303_IGNORED";
  static final String W_PRIOR_CARRY_UNKNOWN = "PRIOR_CARRY_UNKNOWN";
  static final String W_REFUND_WITHOUT_REGISTER = "REFUND_WITHOUT_MONTHLY_REGISTER";
  static final String W_COMPUTE_FAILED = "COMPUTE_FAILED";

  /** {@link Decl303#source} of a period whose compute failed (its figures are unusable). */
  static final String SOURCE_ERROR = "error";

  /** 303 declaration types that ask for a refund (Devolución, cuenta corriente, extranjero). */
  static final Set<String> REFUND_TYPES =
      Collections.unmodifiableSet(new LinkedHashSet<>(Arrays.asList("D", "V", "X")));

  /** 303 boxes AEAT defines as unsigned (frontend {@code NEGATIVE_NOT_ALLOWED_BOXES}). */
  static final Set<Integer> NON_NEGATIVE_303_BOXES = Collections.unmodifiableSet(
      new LinkedHashSet<>(Arrays.asList(111, 77, 70, 78, 109, 110, 112)));

  /** 303 box [112]: pago a cuenta de entregas de gasolinas, gasóleos y biocarburantes (2026 on). */
  static final int FUEL_ADVANCE_PAYMENT_303_BOX = 112;

  private static final int[] DEDUCTIBLE_303_BOXES = { 29, 31, 33, 35, 37, 39, 41, 42, 43, 44 };
  private static final int[] FORAL_303_BOXES = { 89, 90, 91, 92 };
  private static final String[] FORAL_390_KEYS = { "ALAVA", "GUIPUZCOA", "VIZCAYA", "NAVARRA" };
  private static final BigDecimal HUNDRED = new BigDecimal("100");
  private static final int MONTHS = 12;
  private static final int LAST_MONTH = 12;

  static final String INGRESAR_PREFIX = "INGRESAR_";
  static final String DEVOLVER_PREFIX = "DEVOLVER_";
  static final String TOTAL_LASTPERIOD = "TOTAL_LASTPERIOD";
  static final String TOTAL_LASTPERIOD_DEVOLVER = "TOTAL_LASTPERIOD_DEVOLVER";
  static final String END_COMPENSATION = "LIQANUAL_ENDCOMPENSATION";

  private Fiscal390PreloadAggregator() {
  }

  /** One Modelo 303 declaration as the aggregation sees it. */
  static final class Decl303 {
    final String id;
    final String period;
    final String status;
    final boolean submitted;
    final long seq;
    /** {@code snapshot} (frozen at submission), {@code live} (computed now) or {@code error}. */
    String source;
    /** Effective boxes (raw + overrides + derivation, {@link #effectiveBoxes}); empty on error. */
    Map<Integer, BigDecimal> boxes = Collections.emptyMap();
    /** {@code identification.tipo_declaracion}, or {@code null}. */
    String tipo;
    /** Message of a failed live compute ({@code source = error}). */
    String error;
    /** How many other declarations of the same period this one replaced. */
    int superseded;

    Decl303(String id, String period, String status, boolean submitted, long seq) {
      this.id = id;
      this.period = period;
      this.status = status;
      this.submitted = submitted;
      this.seq = seq;
    }
  }

  /** The aggregation of the year. */
  static final class Result {
    String periodicity = PERIODICITY_QUARTERLY;
    final List<Decl303> declarations = new ArrayList<>();
    final List<String> missingPeriods = new ArrayList<>();
    String lastPeriod;
    /** 390 input key → amount (2 decimals). Only the keys the 303s determine. */
    final Map<String, BigDecimal> inputs = new LinkedHashMap<>();
    /** AEAT box → amount: 85 (or 93), 95, 96, 97, 98, 662. */
    final Map<Integer, BigDecimal> totals = new LinkedHashMap<>();
    boolean territory;
    boolean carryOverKnown = true;
    /** [95] − [96] − [97] − [98] − [662]; {@code null} when the year has no usable 303. */
    BigDecimal expectedResult;
    /** Σ [112] of the usable 303s (see {@link #addFuelAdvancePayment}). */
    BigDecimal fuelAdvancePayment = BigDecimal.ZERO;
    final List<Map<String, String>> warnings = new ArrayList<>();
  }

  // ── Selection ───────────────────────────────────────────────────────────

  /**
   * One declaration per period: the latest submitted one (highest {@code seq}), else the latest
   * draft. Sets {@link Decl303#superseded}. Periods are returned in calendar order.
   */
  static List<Decl303> selectWinners(Collection<Decl303> all) {
    Map<String, List<Decl303>> byPeriod = new HashMap<>();
    for (Decl303 d : all) {
      if (endMonth(d.period) > 0) {
        byPeriod.computeIfAbsent(d.period, k -> new ArrayList<>()).add(d);
      }
    }
    List<Decl303> winners = new ArrayList<>();
    for (List<Decl303> group : byPeriod.values()) {
      Decl303 best = null;
      for (Decl303 d : group) {
        if (best == null || better(d, best)) {
          best = d;
        }
      }
      // A group is created with its first declaration, so it is never empty.
      if (best != null) {
        best.superseded = group.size() - 1;
        winners.add(best);
      }
    }
    winners.sort(PERIOD_ORDER);
    return winners;
  }

  /**
   * The draft winners that cover a month a SUBMITTED winner already covers, whatever the
   * periodicity of either (a quarter covers its three months): a submitted declaration wins over a
   * draft of any overlapping period, so such a draft is ignored entirely — it never adds a month
   * twice (a monthly draft 01 over a submitted T1) and never sets the year's periodicity. Identity
   * set ({@code Decl303} has no equals).
   *
   * @param winners the period winners ({@link #selectWinners})
   * @return the drafts to ignore; empty when none
   */
  static Set<Decl303> draftsCoveredBySubmitted(Collection<Decl303> winners) {
    Set<Integer> submittedMonths = new TreeSet<>();
    for (Decl303 d : winners) {
      if (d.submitted) {
        submittedMonths.addAll(coveredMonths(d.period));
      }
    }
    Set<Decl303> out = Collections.newSetFromMap(new IdentityHashMap<>());
    for (Decl303 d : winners) {
      if (!d.submitted && !Collections.disjoint(coveredMonths(d.period), submittedMonths)) {
        out.add(d);
      }
    }
    return out;
  }

  private static boolean better(Decl303 candidate, Decl303 current) {
    if (candidate.submitted != current.submitted) {
      return candidate.submitted;
    }
    return candidate.seq > current.seq;
  }

  /** Calendar order: by closing month, a quarter before a month closing on the same month. */
  static final Comparator<Decl303> PERIOD_ORDER = Comparator
      .comparingInt((Decl303 d) -> endMonth(d.period))
      .thenComparing(d -> d.period.startsWith("T") ? 0 : 1);

  // ── Periods ─────────────────────────────────────────────────────────────

  /** Closing month (1-12) of a 303 period code ({@code T1}-{@code T4}, {@code 01}-{@code 12}); 0 if invalid. */
  static int endMonth(String period) {
    if (period == null) {
      return 0;
    }
    try {
      if (period.length() == 2 && period.charAt(0) == 'T') {
        int q = Integer.parseInt(period.substring(1));
        return q >= 1 && q <= 4 ? q * 3 : 0;
      }
      if (period.length() == 2) {
        int m = Integer.parseInt(period);
        return m >= 1 && m <= MONTHS ? m : 0;
      }
    } catch (NumberFormatException e) {
      return 0;
    }
    return 0;
  }

  private static Set<Integer> coveredMonths(String period) {
    int end = endMonth(period);
    Set<Integer> out = new TreeSet<>();
    if (end == 0) {
      return out;
    }
    int start = period.startsWith("T") ? end - 2 : end;
    for (int m = start; m <= end; m++) {
      out.add(m);
    }
    return out;
  }

  static String monthCode(int month) {
    return month < 10 ? "0" + month : String.valueOf(month);
  }

  // ── 303 boxes ───────────────────────────────────────────────────────────

  /**
   * The boxes a 303 declaration shows: {@code raw} (backend compute or submission snapshot) with
   * {@code overrides} ({@code manualData.manualOverrides}) on top, the unsigned boxes floored at 0
   * and [45] [46] [64] [66] [69] [71] re-derived — the Java port of the frontend
   * {@code applyOverrides} + {@code recomputeDerivedBoxes} (fiscalModelsUtils.js):
   * <pre>
   *   45 = Σ(29,31,33,35,37,39,41,42,43,44)   46 = 27 − 45   64 = 46 + 58 + 76
   *   66 = 64 × 65 / 100 (65 defaults to 100)  69 = 66 + 77 − 78 + 68 + 108
   *   71 = 69 − 70 + 109 − 112
   * </pre>
   * [112] is dropped for an exercise before 2026 and for a period that cannot carry it (a quarter
   * or, before 2027, a monthly January, {@link Fiscal303SubmissionSupport#isFuelAdvancePaymentPeriod(String, int)}), as the
   * frontend ({@code isBox112Unavailable303}) and the file generation do, so a value stored before
   * that rule is not subtracted here either.
   *
   * @param raw       the backend compute or the submission snapshot
   * @param overrides {@code manualData.manualOverrides}
   * @param year      the exercise
   * @param period    the declaration's period ({@code T1}-{@code T4}, {@code 01}-{@code 12})
   * @return the effective boxes
   */
  static Map<Integer, BigDecimal> effectiveBoxes(Map<Integer, BigDecimal> raw,
      Map<Integer, BigDecimal> overrides, int year, String period) {
    Map<Integer, BigDecimal> b = new HashMap<>(raw != null ? raw : Collections.emptyMap());
    if (overrides != null) {
      b.putAll(overrides);
    }
    if (year < Fiscal303SubmissionSupport.FUEL_ADVANCE_PAYMENT_FIRST_YEAR
        || !Fiscal303SubmissionSupport.isFuelAdvancePaymentPeriod(period, year)) {
      b.remove(FUEL_ADVANCE_PAYMENT_303_BOX);
    }
    for (Integer box : NON_NEGATIVE_303_BOXES) {
      BigDecimal v = b.get(box);
      if (v != null && v.signum() < 0) {
        b.put(box, BigDecimal.ZERO);
      }
    }
    BigDecimal box65 = b.containsKey(65) ? b.get(65) : HUNDRED;
    BigDecimal box45 = BigDecimal.ZERO;
    for (int n : DEDUCTIBLE_303_BOXES) {
      box45 = box45.add(get(b, n));
    }
    box45 = r2(box45);
    BigDecimal box46 = r2(get(b, 27).subtract(box45));
    BigDecimal box64 = r2(box46.add(get(b, 58)).add(get(b, 76)));
    BigDecimal box66 = r2(box64.multiply(box65).divide(HUNDRED, 10, RoundingMode.HALF_UP));
    BigDecimal box69 = r2(box66.add(get(b, 77)).subtract(get(b, 78)).add(get(b, 68))
        .add(get(b, 108)));
    BigDecimal box71 = r2(box69.subtract(get(b, 70)).add(get(b, 109)).subtract(get(b, 112)));
    b.put(45, box45);
    b.put(46, box46);
    b.put(64, box64);
    b.put(66, box66);
    b.put(69, box69);
    b.put(71, box71);
    return b;
  }

  private static BigDecimal get(Map<Integer, BigDecimal> b, int box) {
    BigDecimal v = b.get(box);
    return v != null ? v : BigDecimal.ZERO;
  }

  static BigDecimal r2(BigDecimal v) {
    return v.setScale(2, RoundingMode.HALF_UP);
  }

  /** The figure of a period ({@code [69] − [112]}, see the class comment). */
  static BigDecimal periodResult(Decl303 d) {
    return get(d.boxes, 69).subtract(get(d.boxes, FUEL_ADVANCE_PAYMENT_303_BOX));
  }

  /** {@code pay} / {@code refund} / {@code compensate} / {@code zero} for a period's [69]. */
  static String kindOf(Decl303 d) {
    int sign = periodResult(d).signum();
    if (sign > 0) {
      return KIND_PAY;
    }
    if (sign == 0) {
      return KIND_ZERO;
    }
    return d.tipo != null && REFUND_TYPES.contains(d.tipo) ? KIND_REFUND : KIND_COMPENSATE;
  }

  // ── Aggregation ─────────────────────────────────────────────────────────

  /**
   * Aggregates the period winners ({@link #selectWinners}) of the exercise.
   *
   * @param winners       one declaration per period, any order
   * @param monthlyReturn the 390 declarant is in the monthly refund register
   *                      ({@code ISMONTHLYRETURN = Y})
   */
  static Result aggregate(List<Decl303> winners, boolean monthlyReturn) {
    Result r = new Result();
    Set<Decl303> ignored = draftsCoveredBySubmitted(winners);
    List<Decl303> ordered = countedInCalendarOrder(winners, ignored);
    r.declarations.addAll(ordered);
    reportIgnoredDrafts(r, ignored);

    fillPeriodicityAndMissing(r, ordered);
    Decl303 last = lastUsablePeriod(ordered);
    r.lastPeriod = last != null ? last.period : null;
    if (last == null) {
      r.warnings.add(warning(W_LAST_PERIOD_MISSING, null));
    }
    reportDraftsAndFailures(r, ordered);

    List<Decl303> usable = withoutComputeFailures(ordered);
    if (usable.isEmpty()) {
      return r;
    }
    r.territory = last != null && isTerritory(last);

    PeriodTotals t = new PeriodTotals();
    BigDecimal priorLeft = priorCarry(usable.get(0));
    r.carryOverKnown = priorLeft != null;
    BigDecimal totalApplied = BigDecimal.ZERO;
    BigDecimal investmentRegularization = BigDecimal.ZERO;
    BigDecimal fuelAdvancePayment = BigDecimal.ZERO;
    for (Decl303 d : usable) {
      investmentRegularization = investmentRegularization.add(get(d.boxes, 43));
      fuelAdvancePayment = fuelAdvancePayment.add(get(d.boxes, FUEL_ADVANCE_PAYMENT_303_BOX));
      // [78] of this period: the prior-year carry first, then this year's earlier credits.
      BigDecimal applied = get(d.boxes, 78);
      totalApplied = totalApplied.add(applied);
      BigDecimal fromPrior = priorLeft == null ? applied : applied.min(priorLeft);
      if (priorLeft != null) {
        priorLeft = priorLeft.subtract(fromPrior);
      }
      t.priorApplied = t.priorApplied.add(fromPrior);
      t.yearPool = t.yearPool.subtract(applied.subtract(fromPrior)).max(BigDecimal.ZERO);
      addPeriodResult(r, t, d, d == last, monthlyReturn);
    }
    if (!r.carryOverKnown && totalApplied.signum() > 0) {
      r.warnings.add(warning(W_PRIOR_CARRY_UNKNOWN, null));
    }
    putResults(r, t, last, monthlyReturn);
    r.inputs.put(Fiscal390DerivedBoxes.INVESTMENT_REGULARIZATION, r2(investmentRegularization));
    r.fuelAdvancePayment = r2(fuelAdvancePayment);
    return r;
  }

  /** The winners that count (not in {@code ignored}), in calendar order ({@link #PERIOD_ORDER}). */
  private static List<Decl303> countedInCalendarOrder(List<Decl303> winners,
      Set<Decl303> ignored) {
    List<Decl303> ordered = new ArrayList<>();
    for (Decl303 d : winners) {
      if (!ignored.contains(d)) {
        ordered.add(d);
      }
    }
    ordered.sort(PERIOD_ORDER);
    return ordered;
  }

  /** The declarations whose boxes could be computed ({@link #isComputeFailure} left out). */
  private static List<Decl303> withoutComputeFailures(List<Decl303> ordered) {
    List<Decl303> usable = new ArrayList<>();
    for (Decl303 d : ordered) {
      if (!isComputeFailure(d)) {
        usable.add(d);
      }
    }
    return usable;
  }

  /**
   * Adds the 390 [112] input ({@link Fiscal390DerivedBoxes#FUEL_ADVANCE_PAYMENT}) = Σ 303 [112]
   * ({@link Result#fuelAdvancePayment}) to the preload, only for an exercise of the 2026 design on
   * ({@link Fiscal390DerivedBoxes#FUEL_ADVANCE_PAYMENT_FIRST_YEAR}) and only when the year has a
   * usable 303 ({@link Result#expectedResult} set). A 303 without [112] counts 0, so a zero sum is
   * preloaded too (it clears an input the user did not change, like every other preloaded key).
   *
   * @param r    the aggregation of the year ({@link #aggregate}); its inputs are modified in place
   * @param year the exercise
   * @return {@code r}
   */
  static Result addFuelAdvancePayment(Result r, int year) {
    if (year >= Fiscal390DerivedBoxes.FUEL_ADVANCE_PAYMENT_FIRST_YEAR && r.expectedResult != null) {
      r.inputs.put(Fiscal390DerivedBoxes.FUEL_ADVANCE_PAYMENT, r2(r.fuelAdvancePayment));
    }
    return r;
  }

  /** Running figures of {@link #aggregate}: per-month [ingresar]/[devolver] and the year boxes. */
  private static final class PeriodTotals {
    final BigDecimal[] ingresar = zeros(MONTHS + 1);
    final BigDecimal[] devolver = zeros(MONTHS + 1);
    BigDecimal box97 = BigDecimal.ZERO;
    BigDecimal box98 = BigDecimal.ZERO;
    BigDecimal yearPool = BigDecimal.ZERO;
    BigDecimal priorApplied = BigDecimal.ZERO;

    private static BigDecimal[] zeros(int n) {
      BigDecimal[] out = new BigDecimal[n];
      Arrays.fill(out, BigDecimal.ZERO);
      return out;
    }
  }

  private static boolean isComputeFailure(Decl303 d) {
    return SOURCE_ERROR.equals(d.source);
  }

  /**
   * Sets {@link Result#periodicity} and the missing periods from the months the 303s cover: monthly
   * when any counted 303 is monthly. A draft overlapping a submitted 303 was already left out
   * ({@link #draftsCoveredBySubmitted}), so it cannot flip the year; a monthly draft of months no
   * submitted 303 covers does make it monthly, so a month nobody declared is still reported.
   */
  private static void fillPeriodicityAndMissing(Result r, List<Decl303> ordered) {
    Set<Integer> covered = new TreeSet<>();
    boolean anyMonthly = false;
    for (Decl303 d : ordered) {
      covered.addAll(coveredMonths(d.period));
      anyMonthly |= !d.period.startsWith("T");
    }
    r.periodicity = anyMonthly ? PERIODICITY_MONTHLY : PERIODICITY_QUARTERLY;
    fillMissing(r, covered, anyMonthly);
  }

  /** The last usable declaration closing in December, or {@code null}. */
  private static Decl303 lastUsablePeriod(List<Decl303> ordered) {
    Decl303 last = null;
    for (Decl303 d : ordered) {
      if (endMonth(d.period) == LAST_MONTH && !isComputeFailure(d)) {
        last = d;
      }
    }
    return last;
  }

  /**
   * Books a period's [69] by its kind: an amount to pay goes to its month's [ingresar]; a refund
   * to its month's [devolver] (monthly register) or [98] (last period); any other non-zero result
   * — a compensation, or a refund outside the register — to [97] (last period) or the year pool.
   */
  private static void addPeriodResult(Result r, PeriodTotals t, Decl303 d, boolean isLast,
      boolean monthlyReturn) {
    int month = endMonth(d.period);
    BigDecimal amount = periodResult(d).abs();
    String kind = kindOf(d);
    if (KIND_PAY.equals(kind)) {
      t.ingresar[month] = t.ingresar[month].add(amount);
    } else if (KIND_REFUND.equals(kind) && monthlyReturn) {
      t.devolver[month] = t.devolver[month].add(amount);
    } else if (KIND_REFUND.equals(kind) && isLast) {
      t.box98 = t.box98.add(amount);
    } else if (!KIND_ZERO.equals(kind)) {
      if (KIND_REFUND.equals(kind)) {
        r.warnings.add(warning(W_REFUND_WITHOUT_REGISTER, d.period));
      }
      if (isLast) {
        t.box97 = t.box97.add(amount);
      } else {
        t.yearPool = t.yearPool.add(amount);
      }
    }
  }

  /** Writes the aggregated figures into {@link Result#inputs}, {@code totals} and the cuadre. */
  private static void putResults(Result r, PeriodTotals t, Decl303 last, boolean monthlyReturn) {
    BigDecimal box95 = BigDecimal.ZERO;
    BigDecimal box96 = BigDecimal.ZERO;
    for (int m = 1; m <= MONTHS; m++) {
      box95 = box95.add(t.ingresar[m]);
      box96 = box96.add(t.devolver[m]);
      r.inputs.put(INGRESAR_PREFIX + monthCode(m), r2(t.ingresar[m]));
      if (monthlyReturn) {
        r.inputs.put(DEVOLVER_PREFIX + monthCode(m), r2(t.devolver[m]));
      }
    }
    String compensationKey = r.territory ? Fiscal390DerivedBoxes.COMMON_TERRITORY_COMPENSATION
        : Fiscal390DerivedBoxes.LIQANUAL_COMPENSATION;
    r.inputs.put(compensationKey, r2(t.priorApplied));
    r.inputs.put(END_COMPENSATION, r2(t.yearPool));
    if (last != null) {
      r.inputs.put(TOTAL_LASTPERIOD, r2(t.box97));
      r.inputs.put(TOTAL_LASTPERIOD_DEVOLVER, r2(t.box98));
      if (r.territory) {
        putTerritory(r, last);
      }
    }

    r.totals.put(r.territory ? 93 : 85, r2(t.priorApplied));
    r.totals.put(95, r2(box95));
    r.totals.put(96, r2(box96));
    r.totals.put(97, r2(t.box97));
    r.totals.put(98, r2(t.box98));
    r.totals.put(662, r2(t.yearPool));
    r.expectedResult = r2(box95.subtract(box96).subtract(t.box97).subtract(t.box98)
        .subtract(t.yearPool));
  }

  /** The first 303's [110] (prior-year credits pending at the start of the year), or {@code null}. */
  private static BigDecimal priorCarry(Decl303 first) {
    BigDecimal v = first.boxes.get(110);
    return v != null ? v.max(BigDecimal.ZERO) : null;
  }

  private static void fillMissing(Result r, Set<Integer> covered, boolean monthly) {
    if (monthly) {
      for (int m = 1; m <= MONTHS; m++) {
        if (!covered.contains(m)) {
          r.missingPeriods.add(monthCode(m));
        }
      }
    } else {
      for (int q = 1; q <= 4; q++) {
        if (!covered.contains(q * 3)) {
          r.missingPeriods.add("T" + q);
        }
      }
    }
    if (!r.missingPeriods.isEmpty()) {
      r.warnings.add(warning(W_MISSING, String.join(",", r.missingPeriods)));
    }
  }

  private static void reportDraftsAndFailures(Result r, List<Decl303> ordered) {
    List<String> drafts = new ArrayList<>();
    for (Decl303 d : ordered) {
      if (isComputeFailure(d)) {
        r.warnings.add(warning(W_COMPUTE_FAILED, d.period));
      } else if (!d.submitted) {
        drafts.add(d.period);
      }
    }
    if (!drafts.isEmpty()) {
      r.warnings.add(warning(W_DRAFT, String.join(",", drafts)));
    }
  }

  /** {@link #W_DRAFT_IGNORED} for the drafts {@link #draftsCoveredBySubmitted} left out. */
  private static void reportIgnoredDrafts(Result r, Set<Decl303> ignored) {
    if (ignored.isEmpty()) {
      return;
    }
    List<Decl303> sorted = new ArrayList<>(ignored);
    sorted.sort(PERIOD_ORDER);
    List<String> periods = new ArrayList<>();
    for (Decl303 d : sorted) {
      periods.add(d.period);
    }
    r.warnings.add(warning(W_DRAFT_IGNORED, String.join(",", periods)));
  }

  /** The last 303 files to several administrations: any foral percentage [89]-[92] &gt; 0. */
  static boolean isTerritory(Decl303 last) {
    for (int box : FORAL_303_BOXES) {
      if (get(last.boxes, box).signum() > 0) {
        return true;
      }
    }
    return false;
  }

  private static void putTerritory(Result r, Decl303 last) {
    BigDecimal common = last.boxes.containsKey(65) ? last.boxes.get(65) : HUNDRED;
    r.inputs.put(Fiscal390DerivedBoxes.COMMON_TERRITORY, r2(common));
    for (int i = 0; i < FORAL_303_BOXES.length; i++) {
      r.inputs.put(FORAL_390_KEYS[i], r2(get(last.boxes, FORAL_303_BOXES[i])));
    }
  }

  private static Map<String, String> warning(String code, String periods) {
    Map<String, String> w = new LinkedHashMap<>();
    w.put("code", code);
    if (periods != null) {
      w.put("periods", periods);
    }
    return w;
  }

  // ── Cuadre ──────────────────────────────────────────────────────────────

  /**
   * The 303 preload applied to the 390 inputs SERVER-SIDE (ETP-5716), with the frontend's rule
   * ({@code applyPreload390} of preload390.js): for every key the 303s determine
   * ({@code fresh}), an input the user has not overridden takes the fresh value (a zero clears
   * it). "Not overridden" = it is absent / blank, or its value still equals the one preloaded
   * before ({@code previous}, {@code manualData.aeatPreloaded}). A value the user set — a zero
   * included — wins. So the file, the boxes and the incidents always carry the current 303 figures
   * without depending on a client save (AEAT PAR016). Pure; returns a new map.
   */
  static Map<String, String> applyPreload(Map<String, String> inputs, Map<String, String> previous,
      Map<String, BigDecimal> fresh) {
    Map<String, String> out = new LinkedHashMap<>(inputs != null ? inputs : Map.of());
    if (fresh == null) {
      return out;
    }
    for (Map.Entry<String, BigDecimal> e : fresh.entrySet()) {
      String key = e.getKey();
      if (e.getValue() == null || !isUnmodified(out.get(key),
          previous != null ? previous.get(key) : null, previous != null && previous.containsKey(key))) {
        continue;
      }
      BigDecimal value = r2(e.getValue());
      if (value.signum() == 0) {
        out.remove(key);
      } else {
        out.put(key, value.toPlainString());
      }
    }
    return out;
  }

  /**
   * "Untouched" (review N2): absent / blank, or still equal to the value preloaded before. An
   * input explicitly set — a zero included — with no preloaded entry is the user's edit and wins.
   * A preloaded non-zero value the user cleared stays cleared (as the frontend's isUnmodified).
   */
  private static boolean isUnmodified(String current, String previous, boolean wasPreloaded) {
    if (current == null || current.trim().isEmpty()) {
      return !wasPreloaded || cents(previous) == 0;
    }
    return wasPreloaded && cents(current) == cents(previous);
  }

  /** An input in cents; blank or not a number is zero (as the frontend's {@code cents}). */
  private static long cents(String raw) {
    if (raw == null || raw.trim().isEmpty()) {
      return 0L;
    }
    try {
      return new BigDecimal(raw.trim().replace(",", ".")).movePointRight(2)
          .setScale(0, java.math.RoundingMode.HALF_UP).longValueExact();
    } catch (NumberFormatException | ArithmeticException e) {
      return 0L;
    }
  }

  /**
   * The cuadre of {@code annualResult} ([86], or [94] in territory mode) with
   * {@code expectedResult} ({@link Result#expectedResult}): {@code status} {@code ok} /
   * {@code difference} (any difference at cent precision — the AEAT publishes no tolerance, so
   * none is applied) / {@code no303}
   * (nothing to compare with), and {@code difference = annualResult − expectedResult}. For the
   * incidents phase ("Diferencia con los 303").
   */
  static Map<String, Object> reconcile(BigDecimal annualResult, BigDecimal expectedResult) {
    Map<String, Object> out = new LinkedHashMap<>();
    if (expectedResult == null || annualResult == null) {
      out.put("status", "no303");
      return out;
    }
    BigDecimal diff = r2(annualResult).subtract(r2(expectedResult)); // both sides to cents
    out.put("status", diff.signum() != 0 ? "difference" : "ok");
    out.put("difference", diff);
    return out;
  }
}
