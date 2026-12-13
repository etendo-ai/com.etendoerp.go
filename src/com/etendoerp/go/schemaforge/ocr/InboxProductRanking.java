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

package com.etendoerp.go.schemaforge.ocr;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;

import com.etendoerp.go.schemaforge.ocr.OcrLookups.Candidate;

/**
 * How the invoice inbox decides a line's product from the similarity search (ETP-6361), apart from
 * {@link OcrProductMatch}, which the single-document review and the MCP tool keep using unchanged.
 *
 * <p>The similarity is the WHOLE-string one ({@code text_similarity_percent}), never the search's
 * score ({@code similarity_percent}, the greater of whole-string and word similarity, which counts a
 * name that merely contains the text as 100). The search ranks and truncates by that score, so the
 * caller asks for {@value #SEARCH_CANDIDATES} candidates and they are re-ranked here: whole-string
 * similarity descending, then name (case-insensitive), then id, so ties are deterministic; those under
 * {@value #FLOOR_PERCENT} % (or reporting no whole-string similarity) are dropped and {@value #KEPT}
 * are kept.</p>
 *
 * <p>Rules, in order: exactly one candidate with the description's own name (accents and case aside,
 * and, when the vendor memory is on, exactly one the search marks equal) is {@link Kind#EXACT}; the
 * best from {@value #LINK_MIN_PERCENT} % up is {@link Kind#SUGGESTED} (chosen for the user, who can
 * change it); the best from {@value #FLOOR_PERCENT} % up is {@link Kind#DOUBTFUL} (listed, nothing
 * chosen); otherwise {@link Kind#NONE}. There is no automatic link by similarity.</p>
 */
final class InboxProductRanking {

  /** Candidates asked of the search per line. */
  static final int SEARCH_CANDIDATES = 10;
  /** Lowest whole-string similarity, in percent, worth listing. */
  static final int FLOOR_PERCENT = 50;
  /** The best candidate's similarity, in percent, from which it is chosen (inclusive). */
  static final int LINK_MIN_PERCENT = 70;
  /** Candidates kept per line. */
  static final int KEPT = 3;

  private static final int PERCENT_SCALE = 2;
  private static final BigDecimal FLOOR = BigDecimal.valueOf(FLOOR_PERCENT);
  private static final BigDecimal LINK_MIN = BigDecimal.valueOf(LINK_MIN_PERCENT);

  /** What the search result amounts to for the line. */
  enum Kind { EXACT, SUGGESTED, DOUBTFUL, NONE }

  /** A kept candidate with its whole-string similarity (scale 2). */
  record Ranked(Candidate candidate, BigDecimal similarity) {
  }

  /** The kind, the kept candidates (best first) and the one chosen, {@code null} unless chosen. */
  record Outcome(Kind kind, List<Ranked> ranked, Ranked chosen) {
  }

  private InboxProductRanking() {
  }

  /**
   * Classifies the candidates of one line.
   *
   * @param description  the line description
   * @param candidates   the search's candidates, in the order it gave
   * @param memoryOn     whether the vendor memory is configured for the line entity
   * @return the outcome
   */
  static Outcome classify(String description, List<Candidate> candidates, boolean memoryOn) {
    List<Candidate> usable = candidates.stream().filter(c -> c.id() != null)
        .collect(Collectors.toList());
    List<Ranked> ranked = rank(usable);
    Candidate exact = exactOne(description, usable, memoryOn);
    if (exact != null) {
      return new Outcome(Kind.EXACT, ranked, new Ranked(exact, similarityOf(exact)));
    }
    if (ranked.isEmpty()) {
      return new Outcome(Kind.NONE, ranked, null);
    }
    Ranked best = ranked.get(0);
    if (best.similarity().compareTo(LINK_MIN) >= 0) {
      return new Outcome(Kind.SUGGESTED, ranked, best);
    }
    return new Outcome(Kind.DOUBTFUL, ranked, null);
  }

  /** The kept candidates: whole-string similarity from the floor up, best first, at most {@link #KEPT}. */
  static List<Ranked> rank(List<Candidate> usable) {
    List<Ranked> all = new ArrayList<>();
    for (Candidate candidate : usable) {
      BigDecimal similarity = similarityOf(candidate);
      if (similarity.compareTo(FLOOR) >= 0) {
        all.add(new Ranked(candidate, similarity));
      }
    }
    all.sort(Comparator.comparing((Ranked r) -> r.similarity()).reversed()
        .thenComparing(r -> String.valueOf(r.candidate().name()), String.CASE_INSENSITIVE_ORDER)
        .thenComparing(r -> r.candidate().id()));
    return all.subList(0, Math.min(all.size(), KEPT));
  }

  /** The whole-string similarity of a candidate, zero when the search did not report a number. */
  private static BigDecimal similarityOf(Candidate candidate) {
    String raw = candidate.textSimilarity();
    if (raw == null || raw.trim().isEmpty()) {
      return BigDecimal.ZERO;
    }
    try {
      return new BigDecimal(raw.trim()).setScale(PERCENT_SCALE, RoundingMode.HALF_UP);
    } catch (NumberFormatException e) {
      return BigDecimal.ZERO;
    }
  }

  private static Candidate exactOne(String description, List<Candidate> usable, boolean memoryOn) {
    String wanted = OcrProductMatch.normalizeProductName(description);
    List<Candidate> same = wanted.isEmpty() ? List.of() : usable.stream()
        .filter(c -> OcrProductMatch.normalizeProductName(c.name()).equals(wanted))
        .collect(Collectors.toList());
    if (same.size() == 1) {
      return same.get(0);
    }
    return same.isEmpty() && memoryOn ? uniqueBySearchEquality(usable) : null;
  }

  /** The one candidate the search marks equal, at the best rank (exact before normalized). */
  private static Candidate uniqueBySearchEquality(List<Candidate> usable) {
    int bestRank = usable.stream().mapToInt(InboxProductRanking::equalityRank).max().orElse(0);
    if (bestRank == 0) {
      return null;
    }
    List<Candidate> equal = usable.stream().filter(c -> equalityRank(c) == bestRank)
        .collect(Collectors.toList());
    return equal.size() == 1 ? equal.get(0) : null;
  }

  private static int equalityRank(Candidate candidate) {
    if ("exact".equals(candidate.matchType())) {
      return 2;
    }
    return "normalized".equals(candidate.matchType()) ? 1 : 0;
  }
}
