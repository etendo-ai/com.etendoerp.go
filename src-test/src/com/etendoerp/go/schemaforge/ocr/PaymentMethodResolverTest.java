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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.junit.Test;

import com.etendoerp.go.schemaforge.ocr.PaymentMethodResolver.Method;
import com.etendoerp.go.schemaforge.ocr.PaymentMethodResolver.Resolution;
import com.etendoerp.go.schemaforge.ocr.PaymentMethodResolver.Suggestion;

/**
 * The payment method read from a supplier document: the rules (what a text names, negations,
 * families, IBAN removal), the similarity pick and its constants, the suggestions and the chain
 * printed, memory, vendor card, default. The rules are exercised on the pure {@code select}; the
 * chain and the similarity through {@code resolve} over a scripted pool.
 *
 * @covers com.etendoerp.go.schemaforge.ocr.PaymentMethodResolver
 */
public class PaymentMethodResolverTest {

  private static final String CLIENT = "C";
  private static final String ORG = "O";

  private static List<Method> pool(String... names) {
    List<Method> pool = new ArrayList<>();
    for (int i = 0; i < names.length; i++) {
      pool.add(new Method("M" + (i + 1), names[i]));
    }
    return pool;
  }

  private static List<String> names(List<Method> methods) {
    return methods.stream().map(Method::name).toList();
  }

  private static List<String> select(String printed, String... poolNames) {
    return names(PaymentMethodResolver.select(printed, pool(poolNames)));
  }

  private static Resolution resolve(PaymentMethodPoolFake fake, String printed) {
    // The resolver reads the pool the open fake scripts: it must be the caller's live one.
    Objects.requireNonNull(fake);
    return PaymentMethodResolver.resolve(CLIENT, ORG, null, printed, null, Optional::empty);
  }

  private static final String[] COMMON = { "Efectivo", "Tarjeta", "Transferencia bancaria",
      "Transferencia BBVA", "Recibo domiciliado" };

  // ── Rules ───────────────────────────────────────────────────────────────────────────────────

  @Test
  public void aMethodNamedInFullByTheTextWinsAlone() {
    assertEquals(List.of("Transferencia bancaria"),
        select("Forma de pago: Transferencia bancaria", "Pago", "Banco", "Cuenta", "De", "A", "T",
            "Transferencia bancaria", "Transferencia BBVA"));
  }

  @Test
  public void genericNamedClonesNeverMatchByTheirGenericWords() {
    // "Pago", "Banco", "Cuenta", "De", "A", "T" have no evidence word: only a whole-text equality
    // would select them.
    assertEquals(List.of("Efectivo"), select("Pago en efectivo", "Pago", "Banco", "Cuenta", "De",
        "A", "T", "Efectivo"));
    assertEquals(List.of("Pago"), select("Pago", "Pago", "Efectivo"));
  }

  @Test
  public void negatedWordsAreNeverAHit() {
    assertEquals(List.of(), select("No se admite efectivo", COMMON));
    assertEquals(List.of(), select("Sin efectivo", COMMON));
    assertEquals(List.of("Transferencia bancaria", "Transferencia BBVA"),
        select("Transferencia, no efectivo", COMMON));
    assertEquals(List.of("Efectivo"), select("Efectivo, no transferencia", COMMON));
  }

  @Test
  public void aNegationOnlyDropsItsOwnLine() {
    assertEquals(List.of("Efectivo"), select("Pago en efectivo\nNo se aceptan tarjetas", COMMON));
    assertEquals(List.of("Efectivo"), select("Pago en efectivo; no se aceptan tarjetas", COMMON));
  }

  @Test
  public void loyaltyAndGiftCardsAreNotACardHit() {
    assertEquals(List.of(), select("Tarjeta de fidelidad", COMMON));
    assertEquals(List.of(), select("loyalty card", "Tarjeta", "Card"));
    assertEquals(List.of(), select("Tarjeta regalo", COMMON));
    assertEquals(List.of("Tarjeta"), select("Pago con tarjeta, tarjeta club", COMMON));
  }

  @Test
  public void aMethodNamedLikeALoyaltyCardStillMatchesExactly() {
    assertEquals(List.of("Tarjeta de fidelidad"),
        select("Tarjeta de fidelidad", "Tarjeta de fidelidad", "Tarjeta"));
  }

  @Test
  public void debitCardIsACardNeverADirectDebit() {
    assertEquals(List.of("Tarjeta"), select("Tarjeta de debito", COMMON));
    assertEquals(List.of("Tarjeta"), select("Debit card", COMMON));
  }

  @Test
  public void directDebitWordingOnlyConsidersDirectDebitMethods() {
    assertEquals(List.of("Recibo domiciliado"), select("Recibo domiciliado", COMMON));
    assertEquals(List.of("Recibo domiciliado"), select("Domiciliacion SEPA", COMMON));
    assertEquals(List.of("Recibo domiciliado"), select("direct debit", COMMON));
  }

  @Test
  public void sepaIsNotSeparado() {
    assertEquals(List.of(), select("Pago separado", COMMON));
  }

  @Test
  public void contadoIsCash() {
    assertEquals(List.of("Efectivo"), select("Contado", COMMON));
  }

  @Test
  public void severalMethodsInOneTextAreAllListedNamedFirst() {
    assertEquals(List.of("Transferencia BBVA", "Efectivo"),
        select("Transferencia BBVA o efectivo", COMMON));
    assertEquals(List.of("Efectivo", "Tarjeta", "Transferencia bancaria", "Transferencia BBVA"),
        select("Efectivo, tarjeta o transferencia", COMMON));
  }

  @Test
  public void aLoneBancariaWordIsNoEvidence() {
    assertEquals(List.of(), select("Cuenta bancaria", "Transferencia bancaria", "Cuenta"));
  }

  @Test
  public void aShortOrGenericOnlyTextMatchesNothing() {
    assertEquals(List.of(), select("de la a", COMMON));
    assertEquals(List.of(), select("", COMMON));
  }

  // ── Normalization, IBAN ─────────────────────────────────────────────────────────────────────

  @Test
  public void normalizeLowercasesStripsAccentsAndPunctuation() {
    assertEquals("transferencia bancaria", PaymentMethodResolver.normalize("  TRANSFERÉNCIA, bancaria! "));
    assertEquals("", PaymentMethodResolver.normalize(null));
  }

  @Test
  public void stripIbanRemovesGroupedAndUngroupedIbansKeepingTheWordsAroundThem() {
    assertEquals("Tarjeta", strip("ES91 2100 0418 4502 0005 1332 Tarjeta"));
    assertEquals("Tarjeta", strip("ES9121000418450200051332 Tarjeta"));
    assertEquals("Tarjeta", strip("ES9121000418450200051332Tarjeta"));
    assertEquals("Tarjeta", strip("FR76 3000 6000 0112 3456 7890 189 Tarjeta"));
    assertEquals("Tarjeta", strip("XX12 3456 7890 1234 5678 Tarjeta"));
  }

  @Test
  public void aShortCodeIsNotAnIban() {
    assertEquals("AB12 Tarjeta", strip("AB12 Tarjeta"));
  }

  @Test
  public void anIbanOnlyTextPrintsNoMethodAndFollowsTheChain() {
    assertNull(PaymentMethodResolver.printedText("ES91 2100 0418 4502 0005 1332", null));
    assertEquals("Recibo", strip("Recibo ES91 2100 0418 4502 0005 1332").trim());
  }

  private static String strip(String text) {
    return PaymentMethodResolver.stripIban(text).replaceAll("\\s+", " ").trim();
  }

  // ── Printed text, state words, terms fallback, echo ─────────────────────────────────────────

  @Test
  public void stateWordsPrintNoMethod() {
    for (String text : new String[] { "Pagado", "Cobrado", "Paid", "Factura pagada", "2026-03-01" }) {
      assertNull(text, PaymentMethodResolver.printedText(text, null));
    }
  }

  @Test
  public void instrumentWordsOfTheTermsStandInForAMissingMethod() {
    assertEquals("Pagare", PaymentMethodResolver.printedText(null, "Pagare a 60 dias"));
    assertEquals("Bizum", PaymentMethodResolver.printedText("", "Bizum a 30 dias"));
    assertEquals("Cheque", PaymentMethodResolver.printedText(null, "Cheque a 30 dias"));
    assertNull(PaymentMethodResolver.printedText(null, "30 dias fecha factura"));
  }

  @Test
  public void aNegatedInstrumentInTheTermsIsReturnedAsTheHintNeverDropped() {
    assertEquals("no se admite efectivo",
        PaymentMethodResolver.printedText(null, "30 dias, no se admite efectivo"));
  }

  @Test
  public void echoCapsAt200WithAnEllipsisAndStripsControlCharacters() {
    String echo = PaymentMethodResolver.echo("x".repeat(500));
    assertEquals(200, echo.length());
    assertTrue(echo.endsWith("\u2026"));
    assertEquals("a b", PaymentMethodResolver.echo("a\u0007\u0000b".replace("\u0007\u0000", " ")));
    assertEquals("Efectivo No", PaymentMethodResolver.echo("Efectivo\u0001\nNo"));
    assertNull(PaymentMethodResolver.echo("  \u0001 "));
    assertNull(PaymentMethodResolver.echo(null));
  }

  // ── resolve(): rules keep priority over similarity ──────────────────────────────────────────

  @Test
  public void oneRuleHitStaysPrintedEvenWhenAnotherMethodIsMoreSimilar() {
    try (PaymentMethodPoolFake fake = new PaymentMethodPoolFake().method("M1", "Tarjeta")
        .method("M2", "Debit cardd")) {
      Resolution resolution = resolve(fake, "Debit card");

      assertEquals("M1", resolution.method().id());
      assertEquals("printed", resolution.source());
      assertNull(resolution.similarity());
      assertTrue(resolution.suggestions().isEmpty());
    }
  }

  @Test
  public void efectivoCashStaysPrinted() {
    try (PaymentMethodPoolFake fake = new PaymentMethodPoolFake().method("M1", "Efectivo")
        .method("M2", "Efectivoo cashh")) {
      Resolution resolution = resolve(fake, "Efectivo cash");

      assertEquals("M1", resolution.method().id());
      assertEquals("printed", resolution.source());
      assertNull(resolution.similarity());
    }
  }

  @Test
  public void reciboDomiciliadoAndTransferenciaBbvaStayPrinted() {
    try (PaymentMethodPoolFake fake = new PaymentMethodPoolFake().method("M1", "Recibo domiciliado")
        .method("M2", "Transferencia BBVA").method("M3", "Transferencia bancaria")) {
      assertEquals("M1", resolve(fake, "Recibo domiciliado").method().id());
      Resolution bbva = resolve(fake, "Transferencia BBVA");
      assertEquals("M2", bbva.method().id());
      assertEquals("printed", bbva.source());
    }
  }

  @Test
  public void aNegatedTextNeverPicksOrSuggestsBySimilarity() {
    try (PaymentMethodPoolFake fake = new PaymentMethodPoolFake().method("M1", "Efectivo")
        .method("M2", "Transferencia")) {
      for (String text : new String[] { "No se admite efectivo", "Sin efectivo" }) {
        Resolution resolution = resolve(fake, text);
        assertNull(text, resolution.method());
        assertNull(text, resolution.source());
        assertTrue(text, resolution.suggestions().isEmpty());
        assertTrue(text, resolution.candidates().isEmpty());
        assertEquals(text, resolution.raw());
      }
    }
  }

  @Test
  public void multiLineTextWithANegationResolvesTheAffirmedLine() {
    try (PaymentMethodPoolFake fake = new PaymentMethodPoolFake().method("M1", "Efectivo")
        .method("M2", "Tarjeta")) {
      Resolution resolution = resolve(fake, "Pago en efectivo\nNo se aceptan tarjetas");

      assertEquals("M1", resolution.method().id());
      assertEquals("Pago en efectivo No se aceptan tarjetas", resolution.raw());
    }
  }

  @Test
  public void unknownInstrumentsLeaveTheMethodEmptyWithTheRawText() {
    try (PaymentMethodPoolFake fake = new PaymentMethodPoolFake().method("M1", "Efectivo")
        .method("M2", "Transferencia")) {
      for (String text : new String[] { "Bizum", "Pagaré", "Cheque" }) {
        Resolution resolution = resolve(fake, text);
        assertNull(text, resolution.method());
        assertEquals(text, resolution.raw());
      }
    }
  }

  @Test
  public void aPrintedButUnresolvedTextNeverFallsBackToTheChain() {
    try (PaymentMethodPoolFake fake = new PaymentMethodPoolFake().method("M1", "Efectivo")
        .history("M1", "M1", "M1").card("M1")) {
      Resolution resolution = PaymentMethodResolver.resolve(CLIENT, ORG, "V1", "Bizum", null,
          () -> Optional.of("M1"));

      assertNull(resolution.method());
      assertEquals("Bizum", resolution.raw());
    }
  }

  @Test
  public void stateWordsFollowTheChainWithoutAHint() {
    try (PaymentMethodPoolFake fake = new PaymentMethodPoolFake().method("M1", "Efectivo")
        .method("M2", "Tarjeta")) {
      Resolution resolution = PaymentMethodResolver.resolve(CLIENT, ORG, null, "Pagado", null,
          () -> Optional.of("M2"));

      assertEquals("M2", resolution.method().id());
      assertEquals("default", resolution.source());
      assertNull(resolution.raw());
    }
  }

  @Test
  public void contadoResolvesToCash() {
    try (PaymentMethodPoolFake fake = new PaymentMethodPoolFake().method("M1", "Efectivo")
        .method("M2", "Tarjeta")) {
      assertEquals("M1", resolve(fake, "Contado").method().id());
    }
  }

  @Test
  public void genericNamedClonesDoNotHijackATransferText() {
    try (PaymentMethodPoolFake fake = new PaymentMethodPoolFake().method("M1", "Pago")
        .method("M2", "Banco").method("M3", "Cuenta").method("M4", "De").method("M5", "A")
        .method("M6", "T").method("M7", "Transferencia bancaria")) {
      Resolution resolution = resolve(fake, "Forma de pago: Transferencia bancaria");

      assertEquals("M7", resolution.method().id());
      assertEquals("printed", resolution.source());
    }
  }

  @Test
  public void anIbanBesideAMethodWordStillResolvesIt() {
    try (PaymentMethodPoolFake fake = new PaymentMethodPoolFake().method("M1", "Efectivo")
        .method("M2", "Tarjeta")) {
      assertEquals("M2", resolve(fake, "ES91 2100 0418 4502 0005 1332 Tarjeta").method().id());
      assertEquals("M2", resolve(fake, "ES9121000418450200051332Tarjeta").method().id());
      assertEquals("M2", resolve(fake, "Tarjeta ES91 2100 0418 4502 0005 1332").method().id());
    }
  }

  @Test
  public void anIbanOnlyTextFollowsTheChain() {
    try (PaymentMethodPoolFake fake = new PaymentMethodPoolFake().method("M1", "Efectivo")) {
      Resolution resolution = PaymentMethodResolver.resolve(CLIENT, ORG, null,
          "ES91 2100 0418 4502 0005 1332", null, () -> Optional.of("M1"));

      assertEquals("default", resolution.source());
      assertNull(resolution.raw());
    }
  }

  @Test
  public void theEchoOfALongPrintedTextIsCappedButMatchingUsesTheFullText() {
    try (PaymentMethodPoolFake fake = new PaymentMethodPoolFake().method("M1", "Efectivo")) {
      String text = "Texto largo ".repeat(40) + " pago en efectivo";
      Resolution resolution = resolve(fake, text);

      assertEquals("M1", resolution.method().id());
      assertEquals(200, resolution.raw().length());
    }
  }

  // ── Similarity pick: thresholds ─────────────────────────────────────────────────────────────

  /** "Zorbalu Morquelia" scores exactly 80.00 against "Zorbalu Morquelit" (16 of 20 trigrams). */
  private static final String EXACT_80_TEXT = "Zorbalu Morquelia";
  private static final String EXACT_80_NAME = "Zorbalu Morquelit";

  @Test
  public void theMeasureBehindTheFixturesIsWhatTheTestsAssume() {
    assertEquals(80.0, InboxHistoryProximity.similarityPercent("zorbalu morquelia",
        "zorbalu morquelit"), 0.0);
    assertEquals(65.0, InboxHistoryProximity.similarityPercent("zorbalu morquelia",
        "morbalu morquelix"), 0.0);
    assertEquals(PaymentMethodResolver.SIMILARITY_MIN_PERCENT, 80);
    assertEquals(PaymentMethodResolver.SIMILARITY_MARGIN_POINTS, 15);
    assertEquals(PaymentMethodResolver.SUGGESTION_MIN_PERCENT, 40);
  }

  @Test
  public void aScoreOfExactly80PicksWithTheMeasuredPercent() {
    try (PaymentMethodPoolFake fake = new PaymentMethodPoolFake().method("M1", EXACT_80_NAME)
        .method("M2", "Efectivo")) {
      Resolution resolution = resolve(fake, EXACT_80_TEXT);

      assertEquals("M1", resolution.method().id());
      assertEquals("similar", resolution.source());
      assertEquals(Integer.valueOf(80), resolution.similarity());
      assertEquals(EXACT_80_TEXT, resolution.raw());
      assertTrue(resolution.candidates().isEmpty());
      assertEquals("M1", resolution.suggestions().get(0).id());
    }
  }

  @Test
  public void aScoreBelow80DoesNotPickButStillSuggests() {
    // "zaorbalu morquelia" vs "zorbalu morquelia" scores 76.19.
    try (PaymentMethodPoolFake fake = new PaymentMethodPoolFake()
        .method("M1", "Zaorbalu Morquelia").method("M2", "Efectivo")) {
      Resolution resolution = resolve(fake, "Zorbalu Morquelia");

      assertNull(resolution.method());
      assertNull(resolution.source());
      assertNull(resolution.similarity());
      assertEquals(1, resolution.suggestions().size());
      assertEquals(76, resolution.suggestions().get(0).similarity());
    }
  }

  @Test
  public void aMarginOfExactly15PicksTheBest() {
    // best 80.00, second 65.00 ("morbalu morquelix" vs the text): margin exactly 15.
    try (PaymentMethodPoolFake fake = new PaymentMethodPoolFake().method("M1", EXACT_80_NAME)
        .method("M2", "Morbalu Morquelix")) {
      Resolution resolution = resolve(fake, EXACT_80_TEXT);

      assertEquals("M1", resolution.method().id());
      assertEquals("similar", resolution.source());
    }
  }

  @Test
  public void aMarginUnder15DoesNotPick() {
    // second 65.22 ("zaorbalu morqueliat"): margin 14.78.
    try (PaymentMethodPoolFake fake = new PaymentMethodPoolFake().method("M1", EXACT_80_NAME)
        .method("M2", "Zaorbalu Morqueliat")) {
      assertEquals(65.22, InboxHistoryProximity.similarityPercent("zorbalu morquelia",
          "zaorbalu morqueliat"), 0.01);

      Resolution resolution = resolve(fake, EXACT_80_TEXT);

      assertNull(resolution.method());
      assertEquals(2, resolution.suggestions().size());
    }
  }

  @Test
  public void twoMethodsWithTheSameNameNeverPick() {
    try (PaymentMethodPoolFake fake = new PaymentMethodPoolFake().method("M1", EXACT_80_NAME)
        .method("M2", EXACT_80_NAME)) {
      Resolution resolution = resolve(fake, EXACT_80_TEXT);

      assertNull(resolution.method());
      assertEquals(2, resolution.suggestions().size());
    }
  }

  @Test
  public void aTextNamingTwoOrMoreMethodsSkipsThePick() {
    try (PaymentMethodPoolFake fake = new PaymentMethodPoolFake().method("M1", "Transferencia Santander")
        .method("M2", "Transferencia BBVA").method("M3", "Efectivo")) {
      Resolution resolution = resolve(fake, "Transferencia Santander BBVA");

      assertNull(resolution.method());
      assertNull(resolution.similarity());
      assertFalse(resolution.candidates().isEmpty());
      assertFalse(resolution.suggestions().isEmpty());
    }
  }

  @Test
  public void aTypoOfAnExistingMethodIsPickedBySimilarity() {
    try (PaymentMethodPoolFake fake = new PaymentMethodPoolFake()
        .method("M1", "Transferencia Santander").method("M2", "Transferencia BBVA")
        .method("M3", "Efectivo")) {
      Resolution resolution = resolve(fake, "Transferencia Santanderr");

      assertEquals("M1", resolution.method().id());
      assertEquals("similar", resolution.source());
      assertTrue(resolution.similarity() >= 80);
    }
  }

  @Test
  public void labelWordsAreDroppedFromTheSimilarityText() {
    try (PaymentMethodPoolFake fake = new PaymentMethodPoolFake()
        .method("M1", "Transferencia Santander").method("M2", "Efectivo")) {
      Resolution withLabel = resolve(fake, "Metodo de pago: Transferencia Santanderr");
      Resolution plain = resolve(fake, "Transferencia Santanderr");

      assertEquals("M1", withLabel.method().id());
      assertEquals(plain.similarity(), withLabel.similarity());
    }
  }

  @Test
  public void trailingTermPhrasesAreDroppedFromTheSimilarityText() {
    try (PaymentMethodPoolFake fake = new PaymentMethodPoolFake()
        .method("M1", "Transferencia Santander")) {
      Resolution resolution = resolve(fake, "Transferencia Santanderr pago a 30 dias");

      assertEquals("M1", resolution.method().id());
    }
  }

  // ── Suggestions ─────────────────────────────────────────────────────────────────────────────

  @Test
  public void suggestionsKeepRuleCandidatesWithLowSimilarityAndOrderBySimilarity() {
    try (PaymentMethodPoolFake fake = new PaymentMethodPoolFake().method("M1", "Efectivo")
        .method("M2", "Transferencia bancaria").method("M3", "Transferencia BBVA")
        .method("M4", "Zumo")) {
      Resolution resolution = resolve(fake, "Efectivo o transferencia");

      assertNull(resolution.method());
      List<String> ids = resolution.suggestions().stream().map(Suggestion::id).toList();
      assertTrue(ids.containsAll(List.of("M1", "M2", "M3")));
      assertFalse(ids.contains("M4"));
      for (int i = 1; i < resolution.suggestions().size(); i++) {
        assertTrue(resolution.suggestions().get(i - 1).similarity()
            >= resolution.suggestions().get(i).similarity());
      }
      assertEquals(3, resolution.candidates().size());
    }
  }

  @Test
  public void equalSimilarityKeepsTheRuleOrder() {
    try (PaymentMethodPoolFake fake = new PaymentMethodPoolFake().method("M1", "Transferencia BBVA")
        .method("M2", "Transferencia Santander")) {
      Resolution resolution = resolve(fake, "Transferencia");

      assertEquals(List.of("M1", "M2"), resolution.suggestions().stream().map(Suggestion::id).toList());
    }
  }

  @Test
  public void suggestionsAndCandidatesAreCappedAtTen() {
    try (PaymentMethodPoolFake fake = new PaymentMethodPoolFake()) {
      for (int i = 1; i <= 14; i++) {
        fake.method("M" + i, "Transferencia " + (char) ('A' + i));
      }
      Resolution resolution = resolve(fake, "Transferencia");

      assertEquals(10, resolution.suggestions().size());
      assertEquals(10, resolution.candidates().size());
    }
  }

  @Test
  public void aTextOfAnotherMethodBelowTheSuggestionMinimumListsNothing() {
    try (PaymentMethodPoolFake fake = new PaymentMethodPoolFake().method("M1", "Efectivo")) {
      Resolution resolution = resolve(fake, "Quincalla");

      assertNull(resolution.method());
      assertTrue(resolution.suggestions().isEmpty());
      assertEquals("Quincalla", resolution.raw());
    }
  }

  // ── Chain: memory, card, default ────────────────────────────────────────────────────────────

  private static Resolution chain(PaymentMethodPoolFake fake, String vendor, String defaultId) {
    Objects.requireNonNull(fake);
    return PaymentMethodResolver.resolve(CLIENT, ORG, vendor, null, null,
        () -> Optional.ofNullable(defaultId));
  }

  @Test
  public void threeEqualMethodsAreTheMemory() {
    try (PaymentMethodPoolFake fake = new PaymentMethodPoolFake().method("M1", "Efectivo")
        .method("M2", "Tarjeta").history("M1", "M1", "M1").card("M2")) {
      Resolution resolution = chain(fake, "V", "M2");

      assertEquals("M1", resolution.method().id());
      assertEquals("history", resolution.source());
    }
  }

  @Test
  public void twoPlusOneFallsThroughToTheCard() {
    try (PaymentMethodPoolFake fake = new PaymentMethodPoolFake().method("M1", "Efectivo")
        .method("M2", "Tarjeta").history("M1", "M1", "M2").card("M2")) {
      Resolution resolution = chain(fake, "V", null);

      assertEquals("M2", resolution.method().id());
      assertEquals("vendor", resolution.source());
    }
  }

  @Test
  public void fewerThanThreeInvoicesDoNotApplyMemory() {
    try (PaymentMethodPoolFake fake = new PaymentMethodPoolFake().method("M1", "Efectivo")
        .history("M1", "M1")) {
      Resolution resolution = chain(fake, "V", "M1");

      assertEquals("default", resolution.source());
    }
  }

  @Test
  public void aNewVendorHasNoHistoryNorCard() {
    try (PaymentMethodPoolFake fake = new PaymentMethodPoolFake().method("M1", "Efectivo")
        .method("M2", "Tarjeta").history("M1", "M1", "M1").card("M2")) {
      Resolution resolution = chain(fake, null, "M1");

      assertEquals("default", resolution.source());
      assertTrue(fake.prepared.stream().noneMatch(sql -> sql.contains("from c_invoice")
          || sql.contains("from c_bpartner")));
    }
  }

  @Test
  public void aMemoryMethodThatIsNoLongerSelectableIsSkipped() {
    try (PaymentMethodPoolFake fake = new PaymentMethodPoolFake().method("M2", "Tarjeta")
        .history("GONE", "GONE", "GONE").card("M2")) {
      assertEquals("vendor", chain(fake, "V", null).source());
    }
  }

  @Test
  public void nothingAtAllIsEmpty() {
    try (PaymentMethodPoolFake fake = new PaymentMethodPoolFake().method("M1", "Efectivo")) {
      Resolution resolution = chain(fake, "V", null);

      assertNull(resolution.method());
      assertNull(resolution.source());
      assertNull(resolution.raw());
      assertTrue(resolution.suggestions().isEmpty());
    }
  }

  @Test
  public void aNullDefaultSupplierIsEmptyNotAnError() {
    try (PaymentMethodPoolFake fake = new PaymentMethodPoolFake().method("M1", "Efectivo")) {
      assertNull(PaymentMethodResolver.resolve(CLIENT, ORG, null, null, null, null).method());
    }
  }

  @Test
  public void sharedRequiresThreeNonNullEqualIds() {
    assertEquals("A", PaymentMethodResolver.shared(List.of("A", "A", "A")));
    assertNull(PaymentMethodResolver.shared(List.of("A", "A", "B")));
    assertNull(PaymentMethodResolver.shared(List.of("A", "A")));
    assertNull(PaymentMethodResolver.shared(java.util.Arrays.asList("A", null, "A")));
  }

  @Test
  public void aMissingClientOrOrganizationHasAnEmptyPool() {
    try (PaymentMethodPoolFake fake = new PaymentMethodPoolFake().method("M1", "Efectivo")) {
      assertNull(PaymentMethodResolver.resolve(null, ORG, null, "Efectivo", null, Optional::empty)
          .method());
      assertNull(PaymentMethodResolver.usable(CLIENT, ORG, null));
      assertEquals("M1", PaymentMethodResolver.usable(CLIENT, ORG, "M1").id());
      assertNull(PaymentMethodResolver.usable(CLIENT, ORG, "NOPE"));
    }
  }
}
