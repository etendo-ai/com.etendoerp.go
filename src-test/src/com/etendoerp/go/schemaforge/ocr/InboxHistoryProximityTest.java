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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.etendoerp.go.schemaforge.ocr.InboxHistoryProximity.HistoryText;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.HistoryProduct;

/**
 * The history by proximity: the products a vendor booked for a text that differs from the line's
 * only by period noise. Texts are given already normalized (lower case, accents folded), as the
 * history query hands them over.
 *
 * @covers com.etendoerp.go.schemaforge.ocr.InboxHistoryProximity
 */
class InboxHistoryProximityTest {

  private static HistoryText booked(String term, String product) {
    return new HistoryText(term, product, "Name " + product, 1, "20260101");
  }

  private static List<String> idsFor(String line, HistoryText... corpus) {
    List<String> ids = new ArrayList<>();
    for (HistoryProduct found : InboxHistoryProximity.similar(line, List.of(corpus))) {
      ids.add(found.id());
    }
    return ids;
  }

  // ---------------------------------------------------------------- what matches

  @Test
  @DisplayName("a different number of days, months or weeks is noise: the same service, the same product")
  void periodNoiseMatches() {
    assertEquals(List.of("P1"), idsFor("alquiler equipo de medida (30 dias)",
        booked("alquiler equipo de medida (13 dias)", "P1")));
    assertEquals(List.of("P1"), idsFor("alquiler equipo de medida (13 dias)",
        booked("alquiler equipo de medida (5 dias)", "P1")));
    assertEquals(List.of("P2"), idsFor("mantenimiento cava (2 meses)",
        booked("mantenimiento cava (3 meses)", "P2")));
    assertEquals(List.of("P3"), idsFor("termino de potencia p1 (30 dias)",
        booked("termino de potencia p1 (31 dias)", "P3")));
    assertEquals(List.of("P4"), idsFor("cuota (2 semanas)", booked("cuota (4 semanas)", "P4")));
    assertEquals(List.of("P5"), idsFor("licencia (2 anos)", booked("licencia (3 anos)", "P5")));
    assertEquals(List.of("P5"), idsFor("licencia (2 a\u00f1os)", booked("licencia (3 a\u00f1os)", "P5")));
    assertEquals(List.of("P6"), idsFor("alquiler (1,5 meses)", booked("alquiler (2 meses)", "P6")));
  }

  @Test
  @DisplayName("an extra word still passes while the masked texts stay 90 % similar")
  void anExtraWordStillMatches() {
    assertEquals(List.of("P1"), idsFor("suministro de agua mineral (30 dias)",
        booked("suministro agua mineral (13 dias)", "P1")));
  }

  @Test
  @DisplayName("a booked text identical to the line is not proximity (the identical history owns it)")
  void theIdenticalTextIsSkipped() {
    assertEquals(List.of(), idsFor("alquiler (30 dias)", booked("alquiler (30 dias)", "P1")));
    assertEquals(List.of("P2"), idsFor("alquiler (30 dias)", booked("alquiler (30 dias)", "P1"),
        booked("alquiler (31 dias)", "P2")));
  }

  // ---------------------------------------------------------------- what does not

  @Test
  @DisplayName("another code is another item: P1 vs P2 in the same period, J629 vs J630")
  void aDifferentCodeNeverMatches() {
    assertEquals(List.of(), idsFor("termino de potencia p2 (30 dias)",
        booked("termino de potencia p1 (30 dias)", "P1")));
    assertEquals(List.of(), idsFor("bebida lote release j630",
        booked("bebida lote release j629", "P1")));
    // the same code with another plain number is not the same item either
    assertEquals(List.of(), idsFor("bebida j629 lote 13", booked("bebida j629 lote 12", "P1")));
  }

  @Test
  @DisplayName("in a long text the guards, not the similarity, reject another code or another plain number")
  void theGuardsHoldWhereSimilarityWouldPass() {
    String base = "suministro mensual de agua mineral natural para oficinas centrales ";
    for (String[] pair : new String[][] { { "lote j629", "lote j630" },
        { "termino p1", "termino p2" }, { "lote 12", "lote 13" }, { "planta 2", "planta 3" } }) {
      String line = base + pair[0];
      String booked = base + pair[1];
      assertTrue(InboxHistoryProximity.similarityPercent(line, booked) >= 90.0,
          "similarity alone would accept " + pair[0] + " / " + pair[1]);
      assertEquals(List.of(), idsFor(line, booked(booked, "P1")), pair[0] + " vs " + pair[1]);
    }
    // the same long text with the same code and a different period still matches
    assertEquals(List.of("P1"), idsFor(base + "lote j629 (30 dias)",
        booked(base + "lote j629 (13 dias)", "P1")));
  }

  @Test
  @DisplayName("a plain number is not period noise: lote 12 vs lote 13 differ")
  void aPlainNumberIsNotMasked() {
    assertEquals(List.of(), idsFor("agua lote 13", booked("agua lote 12", "P1")));
    assertEquals("agua lote 12", InboxHistoryProximity.mask("agua lote 12"));
  }

  @Test
  @DisplayName("month names and years are not masked: another month is another text")
  void monthNamesAndYearsAreNotNoise() {
    assertEquals(List.of(), idsFor("mantenimiento cava enero 2026",
        booked("mantenimiento cava (2 meses)", "P1")));
    assertEquals(List.of(), idsFor("alquiler febrero 2026", booked("alquiler enero 2026", "P1")));
    assertEquals(List.of(), idsFor("alquiler enero 2027", booked("alquiler enero 2026", "P1")));
  }

  @Test
  @DisplayName("a number inside a word is not masked: p1 dias keeps its p1")
  void aNumberInsideAWordIsNotMasked() {
    assertEquals("p1 dias", InboxHistoryProximity.mask("p1 dias"));
    assertEquals("x30 dias", InboxHistoryProximity.mask("x30 dias"));
    assertEquals("# dias", InboxHistoryProximity.mask("30 dias"));
  }

  @Test
  @DisplayName("an unrelated text, a blank line and a null line match nothing")
  void unrelatedAndBlankMatchNothing() {
    assertEquals(List.of(), idsFor("tornillo m8", booked("alquiler equipo (13 dias)", "P1")));
    assertEquals(List.of(), idsFor("", booked("alquiler (13 dias)", "P1")));
    assertEquals(List.<HistoryProduct>of(),
        InboxHistoryProximity.similar(null, List.of(booked("alquiler (13 dias)", "P1"))));
    assertEquals(List.<HistoryProduct>of(), InboxHistoryProximity.similar("alquiler", List.of()));
  }

  // ---------------------------------------------------------------- the threshold

  @Test
  @DisplayName("exactly 90 % qualifies (27 vs 30 trigrams) and 89.7 % does not (integer comparison)")
  void theThresholdIsInclusive() {
    String exact = "abcdefghijklmnopqrstuvwxyza";
    String below = "abcdefghijklmnopqrstuvwxyz";
    assertEquals(90.0, InboxHistoryProximity.similarityPercent(exact, exact + "s"), 0.0);
    assertTrue(InboxHistoryProximity.similarityPercent(below, below + "s") < 90.0);
    assertEquals(List.of("P1"), idsFor(exact, booked(exact + "s", "P1")));
    assertEquals(List.of(), idsFor(below, booked(below + "s", "P1")));
  }

  // ---------------------------------------------------------------- guards and parts

  @Test
  @DisplayName("the code and number tokens are compared as multisets")
  void codesAndNumbersAreMultisets() {
    assertEquals(List.of("j629", "p1"), InboxHistoryProximity.codes("p1 de j629 plain 12"));
    assertEquals(List.of("12", "7"), InboxHistoryProximity.numbers("lote 7 y 12 p1"));
    assertEquals(List.of(), InboxHistoryProximity.codes("# dias"));
    // the same tokens in another order still match
    assertEquals(List.of("P1"), idsFor("p1 j629 (30 dias)", booked("j629 p1 (31 dias)", "P1")));
    // a repeated code is a different multiset
    assertEquals(List.of(), idsFor("p1 p1 (30 dias)", booked("p1 (31 dias)", "P1")));
  }

  @Test
  @DisplayName("the trigram similarity is the one of pg_trgm: padded words, no repeats, 0 to 100")
  void theTrigramMeasure() {
    assertEquals(100.0, InboxHistoryProximity.similarityPercent("agua", "AGUA"), 0.0);
    assertEquals(0.0, InboxHistoryProximity.similarityPercent("", ""), 0.0);
    assertEquals(0.0, InboxHistoryProximity.similarityPercent("abc", "xyz"), 0.0);
    // "agua": {"  a"," ag","agu","gua","ua "} against "agau": {"  a"," ag","aga","gau","au "}
    assertEquals(100.0 * 2 / 8, InboxHistoryProximity.similarityPercent("agua", "agau"), 1e-9);
  }

  // ---------------------------------------------------------------- the products

  @Test
  @DisplayName("two near texts booked to the same product are one product, with their lines added")
  void sameProductIsGrouped() {
    List<HistoryProduct> found = InboxHistoryProximity.similar("servicio reparto (30 dias)",
        List.of(new HistoryText("servicio reparto (7 dias)", "P1", "Fernet", 2, "20260101"),
            new HistoryText("servicio reparto (15 dias)", "P1", "Fernet", 3, "20260201")));
    assertEquals(1, found.size());
    assertEquals("P1", found.get(0).id());
    assertEquals(5, found.get(0).count());
  }

  @Test
  @DisplayName("several products: most lines first, then the most recent, then the id; at most three")
  void productsAreOrderedAndCapped() {
    String line = "servicio reparto (30 dias)";
    List<HistoryProduct> found = InboxHistoryProximity.similar(line, List.of(
        new HistoryText("servicio reparto (7 dias)", "PB", "B", 1, "20260301"),
        new HistoryText("servicio reparto (8 dias)", "PA", "A", 1, "20260301"),
        new HistoryText("servicio reparto (9 dias)", "PC", "C", 1, "20260401"),
        new HistoryText("servicio reparto (10 dias)", "PD", "D", 4, "20250101"),
        new HistoryText("servicio reparto (11 dias)", "PE", "E", 1, null)));
    List<String> ids = new ArrayList<>();
    found.forEach(h -> ids.add(h.id()));
    // PD has the most lines; PC is the most recent of the single ones; PA before PB by id
    assertEquals(List.of("PD", "PC", "PA"), ids);
  }

  @Test
  @DisplayName("a history text with no product is ignored")
  void aTextWithoutProductIsIgnored() {
    assertEquals(List.of(), idsFor("alquiler (30 dias)",
        new HistoryText("alquiler (31 dias)", null, null, 1, null)));
  }

  // ---------------------------------------------------------------- the prepared corpus

  private static List<HistoryText> mixedCorpus() {
    return List.of(booked("alquiler equipo de medida (13 dias)", "P1"),
        booked("alquiler equipo de medida (5 dias)", "P1"),
        booked("mantenimiento cava (3 meses)", "P2"),
        booked("termino de potencia p1 (31 dias)", "P3"),
        booked("lote 12", "P4"),
        new HistoryText("alquiler (3 dias)", null, "No product", 9, "20260101"),
        new HistoryText(null, "P9", "No text", 9, "20260101"));
  }

  private static List<String> ids(List<HistoryProduct> found) {
    List<String> out = new ArrayList<>();
    for (HistoryProduct product : found) {
      out.add(product.id());
    }
    return out;
  }

  @Test
  @DisplayName("a prepared corpus answers every line exactly like the one-shot form, in any order and repeatedly")
  void aPreparedCorpusGivesTheSameAnswersAsTheOneShotForm() {
    List<HistoryText> corpus = mixedCorpus();
    InboxHistoryProximity.Corpus prepared = InboxHistoryProximity.prepare(corpus);
    String[] lines = { "alquiler equipo de medida (30 dias)", "mantenimiento cava (2 meses)",
        "termino de potencia p1 (30 dias)", "termino de potencia p2 (30 dias)", "lote 13",
        "unrelated text", "", null };
    List<List<String>> expected = new ArrayList<>();
    for (String line : lines) {
      expected.add(ids(InboxHistoryProximity.similar(line, corpus)));
    }
    assertEquals(List.of("P1"), expected.get(0));
    assertEquals(List.of("P2"), expected.get(1));
    assertEquals(List.of("P3"), expected.get(2));
    assertEquals(List.of(), expected.get(3));
    assertEquals(List.of(), expected.get(4));
    for (int pass = 0; pass < 2; pass++) {
      for (int i = lines.length - 1; i >= 0; i--) {
        assertEquals(expected.get(i), ids(prepared.similar(lines[i])), "line " + i + " pass " + pass);
      }
    }
  }

  @Test
  @DisplayName("preparing skips rows without a product or a text, and an empty corpus matches nothing")
  void preparingSkipsIncompleteRowsAndHandlesEmpty() {
    InboxHistoryProximity.Corpus prepared = InboxHistoryProximity.prepare(mixedCorpus());
    assertEquals(List.of(), ids(prepared.similar("alquiler (30 dias)")));
    assertEquals(List.of(), ids(InboxHistoryProximity.prepare(List.of()).similar("alquiler (30 dias)")));
    assertEquals(List.of(), ids(prepared.similar(null)));
  }
}
