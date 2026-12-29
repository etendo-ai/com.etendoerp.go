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

package com.etendoerp.go.schemaforge.ocr;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.etendoerp.go.schemaforge.ocr.InboxProductDecision.Kind;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.Candidate;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.HistoryProduct;

/**
 * The decision order shared by the invoice inbox and the MCP review: identical history, catalog
 * exact name, history by proximity, catalog suggestion, doubtful, several identical-history
 * products, typo, new. The channels' rendering is tested with the channels
 * ({@code InboxLineMatcherTest}, {@code OcrReviewAssemblerTest}).
 *
 * @covers com.etendoerp.go.schemaforge.ocr.InboxProductDecision
 * @covers com.etendoerp.go.schemaforge.ocr.InboxProductTypo
 */
class InboxProductDecisionTest {

  private static Candidate cand(String id, String name, String score, String text) {
    return new Candidate(id, name, score, text, "fuzzy");
  }

  private static HistoryProduct hp(String id, int count) {
    return new HistoryProduct(id, "Name " + id, count);
  }

  private static InboxProductDecision decide(String description, List<Candidate> candidates,
      List<HistoryProduct> history, List<HistoryProduct> near) {
    return InboxProductDecision.decide(description, candidates, history, near, true);
  }

  @Test
  @DisplayName("one identical-history product wins over everything: an exact name, a near text, a typo")
  void identicalHistoryIsFirst() {
    InboxProductDecision decision = decide("Cerveza",
        List.of(cand("C1", "Cerveza", "100", "100")), List.of(hp("H1", 2)), List.of(hp("N1", 5)));
    assertEquals(Kind.HISTORY, decision.kind());
    assertEquals("H1", decision.chosen().id());
    assertFalse(decision.byProximity());
  }

  @Test
  @DisplayName("a unique catalog name beats the near history")
  void exactBeatsProximity() {
    InboxProductDecision decision = decide("Cerveza",
        List.of(cand("C1", "Cerveza", "100", "100")), List.of(), List.of(hp("N1", 5)));
    assertEquals(Kind.EXACT, decision.kind());
    assertEquals("C1", decision.chosen().id());
  }

  @Test
  @DisplayName("one near product is HISTORY_SIMILAR, flagged as by proximity; a 70 % suggestion and a doubtful one do not outrank it")
  void oneNearProductIsSimilar() {
    for (Candidate candidate : List.of(cand("C1", "Cerveza rubia", "100", "72.5"),
        cand("C2", "Cerveza", "100", "60"))) {
      InboxProductDecision decision = decide("Cerveza rubia 33", List.of(candidate), List.of(),
          List.of(hp("N1", 5)));
      assertEquals(Kind.HISTORY_SIMILAR, decision.kind());
      assertEquals("N1", decision.chosen().id());
      assertTrue(decision.byProximity());
      assertNull(decision.chosenSimilarity());
    }
  }

  @Test
  @DisplayName("several near products are a HISTORY_CHOICE by proximity, in the order given")
  void severalNearProductsAreAChoice() {
    InboxProductDecision decision = decide("Servicio (30 dias)", List.of(), List.of(),
        List.of(hp("N1", 5), hp("N2", 1)));
    assertEquals(Kind.HISTORY_CHOICE, decision.kind());
    assertTrue(decision.byProximity());
    assertEquals(List.of("N1", "N2"), decision.alternatives().stream().map(HistoryProduct::id)
        .toList());
    assertNull(decision.chosen());
  }

  @Test
  @DisplayName("near products without an id are ignored: nothing near falls through to the ranking")
  void nearProductsWithoutIdAreIgnored() {
    InboxProductDecision decision = decide("Cerveza rubia 33",
        List.of(cand("C1", "Cerveza rubia", "100", "72.5")), List.of(),
        List.of(new HistoryProduct(null, "x", 1)));
    assertEquals(Kind.SUGGESTED, decision.kind());
    assertFalse(decision.byProximity());
  }

  @Test
  @DisplayName("identical history with several products skips proximity and keeps the old flow")
  void severalIdenticalProductsKeepTheOldFlow() {
    InboxProductDecision decision = decide("Bebida", List.of(),
        List.of(hp("H1", 2), hp("H2", 1)), List.of(hp("N1", 5)));
    assertEquals(Kind.HISTORY_CHOICE, decision.kind());
    assertFalse(decision.byProximity());
    assertEquals(List.of("H1", "H2"), decision.alternatives().stream().map(HistoryProduct::id)
        .toList());
    // with a 70 % catalog candidate the ranking still decides before the several booked ones
    assertEquals(Kind.SUGGESTED, decide("Cerveza rubia 33",
        List.of(cand("C1", "Cerveza rubia", "100", "72.5")), List.of(hp("H1", 2), hp("H2", 1)),
        List.of(hp("N1", 5))).kind());
  }

  @Test
  @DisplayName("the catalog ranks as before without history: suggested from 70 %, doubtful from 50 %")
  void rankingKeepsItsOutcomes() {
    assertEquals(Kind.SUGGESTED, decide("Cerveza rubia 33",
        List.of(cand("C1", "Cerveza rubia", "100", "72.5")), List.of(), List.of()).kind());
    assertEquals(Kind.DOUBTFUL, decide("Cerveza rubia 33 cl",
        List.of(cand("C1", "Cerveza", "100", "60")), List.of(), List.of()).kind());
    assertEquals(Kind.NEW, decide("Zzzz", List.of(), List.of(), List.of()).kind());
  }

  @Test
  @DisplayName("the typo fires only when the ranking returned nothing, and a candidate scoring exactly 40.0 reaches it")
  void typoRunsOnlyWhenNothingRanks() {
    InboxProductDecision typo = decide("Cervzea", List.of(cand("C1", "Cerveza", "40.0", "40.0")),
        List.of(), List.of());
    assertEquals(Kind.TYPO, typo.kind());
    assertEquals("C1", typo.chosen().id());
    assertNull(typo.chosenSimilarity());
    // a typo-like candidate that ranks (50 % whole-string) is DOUBTFUL, never TYPO
    assertEquals(Kind.DOUBTFUL, decide("Cervza", List.of(cand("C1", "Cerveza", "50", "50.0")),
        List.of(), List.of()).kind());
    // an exact name, a suggestion and a history never reach it
    assertEquals(Kind.EXACT, decide("Cerveza", List.of(cand("C1", "Cerveza", "100", "100"),
        cand("C2", "Cervezs", "50", "45")), List.of(), List.of()).kind());
    assertEquals(Kind.HISTORY, decide("Cervezs", List.of(cand("C1", "Cerveza", "45", "45")),
        List.of(hp("H1", 1)), List.of()).kind());
    // several booked products beat the typo
    assertEquals(Kind.HISTORY_CHOICE, decide("Cervezs", List.of(cand("C1", "Cerveza", "45", "45")),
        List.of(hp("H1", 1), hp("H2", 1)), List.of()).kind());
  }

  @Test
  @DisplayName("a typo with two candidates one edit away, or with a candidate of null id, is no typo")
  void aTypoNeedsExactlyOneCandidate() {
    assertEquals(Kind.NEW, decide("Cervexa", List.of(cand("C1", "Cerveza", "45", "45"),
        cand("C2", "Cervera", "45", "45")), List.of(), List.of()).kind());
    assertEquals(Kind.NEW, decide("Cervzea", List.of(cand(null, "Cerveza", "45", "45")),
        List.of(), List.of()).kind());
  }

  @Test
  @DisplayName("the typo rule: one edit only, same numbers, same single letters, same n-tildes, from four characters if a transposition")
  void theTypoGuards() {
    assertTrue(InboxProductTypo.isTypoAway("cervzea", "cerveza"));
    assertTrue(InboxProductTypo.isTypoAway("fernte", "fernet"));
    assertTrue(InboxProductTypo.isTypoAway("cervesa", "cerveza"));
    assertFalse(InboxProductTypo.isTypoAway("cerveza", "cerveza"), "the same name is no typo");
    assertFalse(InboxProductTypo.isTypoAway("zumo de pera 0,5l", "zumo de pi\u00f1a 0,5l"));
    assertFalse(InboxProductTypo.isTypoAway("discount 5%", "discount 10%"));
    assertFalse(InboxProductTypo.isTypoAway("service a", "service b"));
    assertFalse(InboxProductTypo.isTypoAway("manana", "ma\u00f1ana"), "the n-tilde count differs");
    assertEquals(1, InboxProductTypo.osaDistance("agau", "agua"), "a transposition counts one");
    assertEquals(3, InboxProductTypo.osaDistance("ca", "abc"), "optimal string alignment edits no substring twice");
    assertEquals(3, InboxProductTypo.osaDistance("", "abc"));
    assertEquals(0, InboxProductTypo.osaDistance("agua", "agua"));
    // the 4-character rule: transposition yes, any other edit no
    assertTrue(InboxProductTypo.uniqueTypo("Agau", List.of(cand("P1", "Agua", "40", "40")))
        .isPresent());
    assertFalse(InboxProductTypo.uniqueTypo("Agus", List.of(cand("P1", "Agua", "45", "45")))
        .isPresent());
    assertFalse(InboxProductTypo.uniqueTypo("Cer", List.of(cand("P1", "Cera", "45", "45")))
        .isPresent());
  }

  @Test
  @DisplayName("decideAll asks the near history only for lines with an empty identical history and for a vendor")
  void decideAllAsksProximityForOpenLines() {
    InboxFakeLookups lookups = new InboxFakeLookups();
    lookups.products = List.of(List.of(), List.of());
    lookups.near = Optional.of(List.of(List.of(hp("N1", 2))));
    Optional<List<List<HistoryProduct>>> history = Optional.of(List.of(List.of(hp("H0", 1)),
        List.of()));

    InboxProductDecision.Batch batch = InboxProductDecision.decideAll(lookups, "V1", history,
        List.of("A (1 dia)", "B (2 dias)"));

    assertTrue(batch.memoryConfigured());
    assertEquals(List.of("V1|[B (2 dias)]"), lookups.nearAsks);
    assertEquals(Kind.HISTORY, batch.decisions().get(0).kind());
    assertEquals(Kind.HISTORY_SIMILAR, batch.decisions().get(1).kind());

    lookups.nearAsks.clear();
    InboxProductDecision.decideAll(lookups, null, history, List.of("A", "B"));
    InboxProductDecision.decideAll(lookups, "V1", Optional.empty(), List.of("A", "B"));
    InboxProductDecision.decideAll(lookups, "V1", Optional.of(List.of(List.of(hp("H0", 1)),
        List.of(hp("H1", 1)))), List.of("A", "B"));
    assertTrue(lookups.nearAsks.isEmpty());
  }

  @Test
  @DisplayName("ETP-6364 CP-9/CP-10: a SUGGESTED band candidate with other numbers is DOUBTFUL: listed, nothing chosen")
  void incompatibleNumbersDowngradeASuggestionToDoubtful() {
    String[][] pairs = { { "Archivadores A7", "Archivadores A4" },
        { "Portaminas 0,5 mm", "Portaminas 0,7 mm" }, { "Notas 74 x 76", "Notas 76 x 76" },
        { "Etiquetas 500ml", "Etiquetas 330ml" }, { "Camiseta talla M", "Camiseta talla L" } };
    for (String[] pair : pairs) {
      InboxProductDecision decision = decide(pair[0], List.of(cand("C1", pair[1], "100", "85")),
          List.of(), List.of());
      assertEquals(Kind.DOUBTFUL, decision.kind(), pair[0]);
      assertNull(decision.chosen(), pair[0]);
      assertNull(decision.chosenSimilarity(), pair[0]);
      assertEquals(1, decision.ranked().size(), pair[0]);
      assertEquals("C1", decision.ranked().get(0).candidate().id(), pair[0]);
    }
  }

  @Test
  @DisplayName("ETP-6364 CP-9/CP-10: compatible numbers stay SUGGESTED (same numbers, a number on one side only, a different word)")
  void compatibleNumbersStaySuggested() {
    String[][] pairs = { { "Archivadores A4", "Archivadores A4 lomo ancho" },
        { "Cerveza pack 12", "Cerveza" }, { "Cerveza rubia 33", "Cerveza rubia" } };
    for (String[] pair : pairs) {
      InboxProductDecision decision = decide(pair[0], List.of(cand("C1", pair[1], "100", "85")),
          List.of(), List.of());
      assertEquals(Kind.SUGGESTED, decision.kind(), pair[0]);
      assertEquals("C1", decision.chosen().id(), pair[0]);
    }
  }

  @Test
  @DisplayName("ETP-6364 CP-9/CP-10: the guard does not apply to an exact name, an identical history or a near history")
  void theGuardDoesNotTouchOtherKinds() {
    Candidate other = cand("C2", "Archivadores A4", "90", "90");
    InboxProductDecision exact = decide("Archivadores A7",
        List.of(cand("C1", "Archivadores A7", "100", "100"), other), List.of(), List.of());
    assertEquals(Kind.EXACT, exact.kind());
    assertEquals("C1", exact.chosen().id());
    InboxProductDecision history = decide("Archivadores A7", List.of(other), List.of(hp("H1", 2)),
        List.of());
    assertEquals(Kind.HISTORY, history.kind());
    InboxProductDecision near = decide("Archivadores A7", List.of(other), List.of(), List.of(hp("N1", 2)));
    assertEquals(Kind.HISTORY_SIMILAR, near.kind());
    // the 50-70 % band was already doubtful, with or without the guard
    assertEquals(Kind.DOUBTFUL, decide("Archivadores A7", List.of(cand("C3", "Archivadores", "100", "60")),
        List.of(), List.of()).kind());
  }
}
