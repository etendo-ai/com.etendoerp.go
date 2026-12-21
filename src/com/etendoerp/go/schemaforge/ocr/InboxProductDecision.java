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
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

import com.etendoerp.go.schemaforge.ocr.OcrLookups.Candidate;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.HistoryProduct;

/**
 * The one decision about the product of an OCR line that the supplier-memory channels share
 * (ETP-6364): the invoice inbox renders it as its {@code product} block ({@link InboxLineMatcher})
 * and the MCP review renders it as a {@code product} decision ({@link OcrLineReview}), so the two
 * can no longer diverge on the same line of the same vendor.
 *
 * <p>Rules, in order. The vendor's history comes first: exactly one booked product is
 * {@link Kind#HISTORY}. Otherwise {@link InboxProductRanking} decides over the catalog candidates: a
 * unique same-name product is {@link Kind#EXACT}; then, when the identical-text history held nothing,
 * the history by proximity ({@link InboxHistoryProximity}: period noise masked, 90 % similar, same
 * codes and numbers): one product is {@link Kind#HISTORY_SIMILAR}, several are a
 * {@link Kind#HISTORY_CHOICE}; then the best from
 * {@value InboxProductRanking#LINK_MIN_PERCENT} % of whole-string similarity is
 * {@link Kind#SUGGESTED}; the best from {@value InboxProductRanking#FLOOR_PERCENT} % up is
 * {@link Kind#DOUBTFUL}. With no candidate from the floor up, several booked products are a
 * {@link Kind#HISTORY_CHOICE}; otherwise the one candidate a single edit away from the description
 * (over the search's unfiltered candidates, {@link InboxProductTypo}) is a {@link Kind#TYPO}, and
 * nothing is {@link Kind#NEW}. Nothing here links by similarity
 * alone: the channel decides what a suggestion is worth.</p>
 */
final class InboxProductDecision {

  /** What the decision amounts to. */
  enum Kind {
    /** Exactly one product was booked for this text and vendor. */
    HISTORY,
    /** Exactly one product was booked for a NEAR text of the vendor ({@link InboxHistoryProximity}). */
    HISTORY_SIMILAR,
    /** A unique catalog product has the description's own name. */
    EXACT,
    /** The best catalog candidate reaches the link threshold; chosen, but only a suggestion. */
    SUGGESTED,
    /** Candidates from the floor up, none reaching the link threshold; nothing chosen. */
    DOUBTFUL,
    /** Several products were booked for this text and nothing in the catalog decides. */
    HISTORY_CHOICE,
    /** Nothing ranks, but exactly one candidate is one edit away: a suggestion, never a link. */
    TYPO,
    /** Nothing from the floor up, no history. */
    NEW
  }

  /** The product a decision chose. */
  record Pick(String id, String name) {
  }

  /**
   * The decisions of a batch of lines and whether the line entity keeps supplier memory.
   *
   * @param memoryConfigured whether the entity opted into the memory (its history lookup answered)
   * @param decisions        one per description, in order
   */
  record Batch(boolean memoryConfigured, List<InboxProductDecision> decisions) {
  }

  private final Kind kind;
  private final Pick chosen;
  private final BigDecimal chosenSimilarity;
  private final List<InboxProductRanking.Ranked> ranked;
  private final List<HistoryProduct> alternatives;
  private final boolean byProximity;

  private InboxProductDecision(Kind kind, Pick chosen, BigDecimal chosenSimilarity,
      List<InboxProductRanking.Ranked> ranked, List<HistoryProduct> alternatives) {
    this(kind, chosen, chosenSimilarity, ranked, alternatives, false);
  }

  private InboxProductDecision(Kind kind, Pick chosen, BigDecimal chosenSimilarity,
      List<InboxProductRanking.Ranked> ranked, List<HistoryProduct> alternatives,
      boolean byProximity) {
    this.kind = kind;
    this.chosen = chosen;
    this.chosenSimilarity = chosenSimilarity;
    this.ranked = ranked;
    this.alternatives = alternatives;
    this.byProximity = byProximity;
  }

  Kind kind() {
    return kind;
  }

  /** Whether the history that decided came from a NEAR text, not from the identical one. */
  boolean byProximity() {
    return byProximity;
  }

  /** The chosen product for HISTORY, HISTORY_SIMILAR, EXACT, SUGGESTED and TYPO; else null. */
  Pick chosen() {
    return chosen;
  }

  /** The whole-string similarity of the chosen product, only for {@link Kind#SUGGESTED}. */
  BigDecimal chosenSimilarity() {
    return chosenSimilarity;
  }

  /** The catalog candidates kept for the line, best first (whole-string similarity from the floor up). */
  List<InboxProductRanking.Ranked> ranked() {
    return ranked;
  }

  /** The booked products to choose from, only for {@link Kind#HISTORY_CHOICE}. */
  List<HistoryProduct> alternatives() {
    return alternatives;
  }

  /**
   * Resolves a batch of descriptions: one catalog search of {@value InboxProductRanking#SEARCH_CANDIDATES}
   * candidates per line, ranked by {@link InboxProductRanking}, with the vendor's history on top and,
   * for the lines whose identical-text history found nothing, the history by proximity
   * ({@link OcrLookups#productHistoryNear}).
   *
   * @param lookups      the catalog lookups
   * @param vendorId     the linked vendor, {@code null} when unresolved
   * @param history      the vendor's history for the descriptions, as {@link OcrLookups#productHistory};
   *                     an empty optional when the entity has no memory
   * @param descriptions the OCR line descriptions, in document order
   * @return the decisions in the same order
   */
  static Batch decideAll(OcrLookups lookups, String vendorId,
      Optional<List<List<HistoryProduct>>> history, List<String> descriptions) {
    List<List<Candidate>> candidates = lookups.productCandidates(descriptions,
        InboxProductRanking.SEARCH_CANDIDATES);
    List<List<HistoryProduct>> booked = history.orElseGet(List::of);
    List<List<HistoryProduct>> near = nearHistory(lookups, vendorId, history, descriptions);
    List<InboxProductDecision> out = new ArrayList<>();
    for (int i = 0; i < descriptions.size(); i++) {
      List<Candidate> forLine = i < candidates.size() ? candidates.get(i) : List.of();
      List<HistoryProduct> forHistory = i < booked.size() ? booked.get(i) : List.of();
      List<HistoryProduct> forNear = i < near.size() ? near.get(i) : List.of();
      out.add(decide(descriptions.get(i), forLine, forHistory, forNear, history.isPresent()));
    }
    return new Batch(history.isPresent(), out);
  }

  /** The proximity history of the lines with no identical-text history, aligned to the descriptions. */
  private static List<List<HistoryProduct>> nearHistory(OcrLookups lookups, String vendorId,
      Optional<List<List<HistoryProduct>>> history, List<String> descriptions) {
    List<List<HistoryProduct>> out = new ArrayList<>();
    if (history.isEmpty() || vendorId == null || vendorId.trim().isEmpty()) {
      return out;
    }
    List<List<HistoryProduct>> booked = history.get();
    List<Integer> open = new ArrayList<>();
    List<String> asked = new ArrayList<>();
    for (int i = 0; i < descriptions.size(); i++) {
      out.add(List.of());
      if (i >= booked.size() || booked.get(i).isEmpty()) {
        open.add(i);
        asked.add(descriptions.get(i));
      }
    }
    if (open.isEmpty()) {
      return out;
    }
    List<List<HistoryProduct>> found = lookups.productHistoryNear(vendorId, asked)
        .orElseGet(List::of);
    for (int k = 0; k < open.size() && k < found.size(); k++) {
      out.set(open.get(k), found.get(k));
    }
    return out;
  }

  /**
   * Decides the product of one line.
   *
   * @param description      the line description
   * @param candidates       the catalog search's candidates, in the order it gave
   * @param history          the products the vendor booked for this text (may hold null ids)
   * @param near             the products booked for NEAR texts, only read when {@code history} is
   *                         empty ({@link InboxHistoryProximity})
   * @param memoryConfigured whether the entity keeps supplier memory
   * @return the decision
   */
  static InboxProductDecision decide(String description, List<Candidate> candidates,
      List<HistoryProduct> history, List<HistoryProduct> near, boolean memoryConfigured) {
    InboxProductRanking.Outcome outcome = InboxProductRanking.classify(description, candidates,
        memoryConfigured);
    List<InboxProductRanking.Ranked> listed = outcome.ranked();
    List<HistoryProduct> booked = history.stream().filter(h -> h.id() != null)
        .collect(Collectors.toList());
    if (booked.size() == 1) {
      return new InboxProductDecision(Kind.HISTORY,
          new Pick(booked.get(0).id(), booked.get(0).name()), null, listed, List.of());
    }
    if (outcome.kind() == InboxProductRanking.Kind.EXACT) {
      return new InboxProductDecision(Kind.EXACT, pick(outcome.chosen()), null, listed, List.of());
    }
    // ETP-6364: products booked for a NEAR text (one or several) beat a >= 70 % catalog suggestion, since
    // they are what this vendor really bought; several products booked for an IDENTICAL text, by
    // contrast, lose to that suggestion (they only decide below it, as HISTORY_CHOICE).
    InboxProductDecision similar = history.isEmpty() ? byProximity(near, listed) : null;
    if (similar != null) {
      return similar;
    }
    switch (outcome.kind()) {
      case SUGGESTED:
        // ETP-6364 (QA CP-9/CP-10): a candidate whose numbers or codes differ from the line's
        // ("A7" / "A4", "0,5 mm" / "0,7 mm") is never preselected: the user chooses, the list stays.
        if (!InboxNumberGuard.compatible(description, outcome.chosen().candidate().name())) {
          return new InboxProductDecision(Kind.DOUBTFUL, null, null, listed, List.of());
        }
        // ETP-6051: the best of several doubtful candidates is chosen; the channel shows it as a
        // suggestion or as a link, the candidates stay to pick another one.
        return new InboxProductDecision(Kind.SUGGESTED, pick(outcome.chosen()),
            outcome.chosen().similarity(), listed, List.of());
      case DOUBTFUL:
        return new InboxProductDecision(Kind.DOUBTFUL, null, null, listed, List.of());
      default:
        if (history.size() > 1) {
          return new InboxProductDecision(Kind.HISTORY_CHOICE, null, null, listed, history);
        }
        // ETP-6364: only when nothing reached the ranking floor, over the unfiltered candidates.
        Optional<Candidate> typo = InboxProductTypo.uniqueTypo(description, candidates);
        return typo.isPresent()
            ? new InboxProductDecision(Kind.TYPO,
                new Pick(typo.get().id(), typo.get().name()), null, listed, List.of())
            : new InboxProductDecision(Kind.NEW, null, null, listed, List.of());
    }
  }

  /** ETP-6364: after the exact history and an exact catalog name; one product links, several ask. */
  private static InboxProductDecision byProximity(List<HistoryProduct> near,
      List<InboxProductRanking.Ranked> listed) {
    List<HistoryProduct> usable = near.stream().filter(h -> h.id() != null)
        .collect(Collectors.toList());
    if (usable.size() == 1) {
      return new InboxProductDecision(Kind.HISTORY_SIMILAR,
          new Pick(usable.get(0).id(), usable.get(0).name()), null, listed, List.of(), true);
    }
    return usable.isEmpty() ? null
        : new InboxProductDecision(Kind.HISTORY_CHOICE, null, null, listed, usable, true);
  }

  private static Pick pick(InboxProductRanking.Ranked ranked) {
    return new Pick(ranked.candidate().id(), ranked.candidate().name());
  }
}
