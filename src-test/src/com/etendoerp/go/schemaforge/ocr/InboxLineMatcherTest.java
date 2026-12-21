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

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.etendoerp.go.schemaforge.ocr.OcrLookups.Candidate;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.HistoryProduct;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.Tax;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.TaxAnswer;

/**
 * The product and the tax of every line of an inbox document. The product follows the application's
 * review: linked as exact on a unique same name, chosen (suggested) from 70 % of whole-string
 * similarity, ambiguous from 50 % to under 70 %, new below (ETP-6361); never linked by similarity
 * alone. The tax waits for the vendor's address and is asked once per rate.
 *
 * @covers com.etendoerp.go.schemaforge.ocr.InboxLineMatcher
 * @covers com.etendoerp.go.schemaforge.ocr.InboxProductDecision
 * @covers com.etendoerp.go.schemaforge.ocr.InboxProductTypo
 */
class InboxLineMatcherTest {

  private static final String STATE = "state";
  private static final String PRODUCT = "product";
  private static final String TAX = "tax";
  private static final String DESCRIPTION = "description";
  private static final String LOCATION = "LOC1";
  private static final String DATE = "2026-10-30";
  private static final String HARNESS = "Arnés escalada QA5289 talla M";

  private InboxFakeLookups lookups;
  private InboxLineMatcher matcher;

  @BeforeEach
  void setUp() {
    lookups = new InboxFakeLookups();
    matcher = new InboxLineMatcher(lookups);
  }

  private static JSONArray items(String... descriptions) throws JSONException {
    JSONArray items = new JSONArray();
    for (String description : descriptions) {
      items.put(new JSONObject().put(DESCRIPTION, description).put("quantity", 2)
          .put("unit_price", 50).put("tax_rate", 21).put("tax_label", "IVA 21%"));
    }
    return items;
  }

  private JSONObject product(String description, Candidate... candidates) throws Exception {
    lookups.products = List.<List<Candidate>>of(List.of(candidates));
    return matcher.review(items(description), LOCATION, DATE).getJSONObject(0)
        .getJSONObject(PRODUCT);
  }

  private static Tax tax(String id, String name, String rate) {
    return new Tax(id, name, new BigDecimal(rate));
  }

  // ---------------------------------------------------------------- the line itself

  @Test
  @DisplayName("a line carries what was read: index, description, quantity, price, printed rate and label")
  void theLineKeepsWhatWasRead() throws Exception {
    JSONArray items = items("Widget");
    items.put(new JSONObject().put(DESCRIPTION, "Bare"));
    lookups.products = List.of(List.of(), List.of());

    JSONArray lines = matcher.review(items, LOCATION, DATE);

    JSONObject first = lines.getJSONObject(0);
    assertEquals(0, first.getInt("index"));
    assertEquals("Widget", first.getString(DESCRIPTION));
    assertEquals(2.0, first.getDouble("quantity"), 0.0);
    assertEquals(50.0, first.getDouble("unitPrice"), 0.0);
    assertEquals(21.0, first.getDouble("taxRate"), 0.0);
    assertEquals("IVA 21%", first.getString("taxLabel"));
    JSONObject second = lines.getJSONObject(1);
    assertEquals(1, second.getInt("index"));
    assertTrue(second.isNull("quantity"), "absent numbers are null, not zero");
    assertTrue(second.isNull("unitPrice"));
    assertTrue(second.isNull("taxRate"));
  }

  @Test
  @DisplayName("no items, or none at all, give no lines and ask nothing")
  void noItemsGiveNoLines() throws Exception {
    assertEquals(0, matcher.review(null, LOCATION, DATE).length());
    assertEquals(0, matcher.review(new JSONArray(), LOCATION, DATE).length());
    assertTrue(lookups.productAsks.isEmpty());
  }

  @Test
  @DisplayName("products are looked up once, for all the descriptions in line order")
  void productsAreAskedInOneCall() throws Exception {
    lookups.products = List.of(List.of(), List.of());

    matcher.review(items("First", "Second"), LOCATION, DATE);

    assertEquals(1, lookups.productAsks.size());
    assertEquals(List.of("First", "Second"), lookups.productAsks.get(0));
  }

  @Test
  @DisplayName("a lookup that answers fewer lists than lines leaves the rest as new products")
  void missingCandidateListsAreNone() throws Exception {
    lookups.products = List.of(List.of());

    JSONArray lines = matcher.review(items("First", "Second"), LOCATION, DATE);

    assertEquals("new", lines.getJSONObject(1).getJSONObject(PRODUCT).getString(STATE));
  }

  /**
   * A candidate as the search reports it: the score ({@code similarity_percent}, here always 100 to show
   * it is NOT what the inbox reads) and the whole-string similarity ({@code text_similarity_percent}).
   */
  private static Candidate cand(String id, String name, String textSimilarity) {
    return new Candidate(id, name, "100", textSimilarity, "fuzzy");
  }

  @Test
  void aUniqueSupplierMemoryWinsOverTheCatalog() throws Exception {
    lookups.history = Optional.of(List.of(List.of(new HistoryProduct("P-MEM", "Catalog A", 1))));
    lookups.products = List.of(List.of(cand("P-CAT", "Vendor description", "100")));

    JSONObject product = matcher.review(items("Vendor description"), "SUPPLIER", LOCATION, DATE)
        .getJSONObject(0).getJSONObject(PRODUCT);

    assertEquals("SUPPLIER", lookups.historyVendor);
    assertEquals("linked", product.getString(STATE));
    assertEquals("P-MEM", product.getString("id"));
    assertEquals("history", product.getString("matchedBy"));
  }

  @Test
  void conflictingHistoryWithNoCertainCatalogResultRequiresAChoice() throws Exception {
    lookups.history = Optional.of(List.of(List.of(
        new HistoryProduct("P1", "Catalog A", 2), new HistoryProduct("P2", "Catalog B", 1))));

    JSONObject product = matcher.review(items("Vendor description"), "SUPPLIER", LOCATION, DATE)
        .getJSONObject(0).getJSONObject(PRODUCT);

    assertEquals("ambiguous", product.getString(STATE));
    assertTrue(product.isNull("id"));
    assertEquals(2, product.getJSONArray("candidates").length());
  }

  @Test
  @DisplayName("ETP-6361: with the supplier memory on, a 60 % catalog candidate is ambiguous too: listed, nothing chosen")
  void aDoubtfulCandidateWithMemoryOnIsAmbiguous() throws Exception {
    lookups.history = Optional.of(List.of(List.of()));

    JSONObject product = product("Meter", cand("P1", "Cubic Meter", "60"));

    assertEquals("ambiguous", product.getString(STATE));
    assertTrue(product.isNull("id"));
    assertEquals(1, product.getJSONArray("candidates").length());
  }

  @Test
  @DisplayName("ETP-6361: with the memory on there is no auto link by similarity or typo: 88 % is only suggested")
  void memoryOnHasNoSimilarityOrTypoLink() throws Exception {
    lookups.history = Optional.of(List.of(List.of()));

    JSONObject similarity = product("Bolsa de pellets",
        new Candidate("P1", "Bolsa especial de pellets", "96", "88", "fuzzy"),
        new Candidate("P2", "Pellets industriales", "95", "73", "fuzzy"));
    assertEquals("suggested", similarity.getString("matchedBy"));

    JSONObject typo = product("Tornilo M8", cand("P3", "Tornillo M8", "62"),
        cand("P4", "Tornillo M9", "62"));
    assertEquals("ambiguous", typo.getString(STATE), "62 % is a doubtful candidate, not a typo link");
    assertTrue(typo.isNull("id"));
  }

  @Test
  @DisplayName("ETP-6361: with the memory on, the one candidate the search marks equal is linked as exact")
  void memoryOnLinksTheOneCandidateTheSearchMarksEqual() throws Exception {
    lookups.history = Optional.of(List.of(List.of()));

    JSONObject product = product("IVA 18% (+4%)",
        new Candidate("P1", "IVA 18%", "100", "80", "exact"), cand("P2", "IVA 18% otro", "75"));

    assertEquals("exact", product.getString("matchedBy"));
    assertEquals("P1", product.getString("id"));
  }

  // ---------------------------------------------------------------- typo fallback (ETP-6364)

  /** A candidate the search reports with a score and a whole-string similarity, both as given. */
  private static Candidate scored(String id, String name, String score, String text) {
    return new Candidate(id, name, score, text, "fuzzy");
  }

  @Test
  @DisplayName("ETP-6364: nothing reaches 50 % and exactly one candidate is one edit away: linked as suggested, no similarity, the candidate listed")
  void aTypoIsPreselectedWithoutSimilarity() throws Exception {
    // "Cervzea" is a transposition of "Cerveza", a search score of exactly 40.0 (the strict gate would
    // have dropped it at 50)
    JSONObject product = product("Cervzea", scored("P1", "Cerveza", "40.0", "40.0"),
        scored("P2", "Jabón", "41", "20"));

    assertEquals("linked", product.getString(STATE));
    assertEquals("P1", product.getString("id"));
    assertEquals("suggested", product.getString("matchedBy"));
    assertFalse(product.has("similarity"), "no percentage for a typo");
    JSONArray candidates = product.getJSONArray("candidates");
    assertEquals(1, candidates.length());
    assertEquals("P1", candidates.getJSONObject(0).getString("id"));
    assertEquals("Cerveza", candidates.getJSONObject(0).getString("name"));
    assertFalse(candidates.getJSONObject(0).has("similarity"));
  }

  @Test
  @DisplayName("ETP-6364: the typo is compared on the accent- and case-normalized name")
  void theTypoIgnoresAccentsAndCase() throws Exception {
    JSONObject product = product("cervzea", scored("P1", "Cerveza", "45", "45"));
    assertEquals("P1", product.getString("id"));
    assertEquals("P1", product("CÉRVEZ", scored("P1", "Cerveza", "45", "45")).getString("id"));
  }

  @Test
  @DisplayName("ETP-6364: two candidates within one edit are no proposal: a new product")
  void twoTyposAreNoProposal() throws Exception {
    JSONObject product = product("Cervexa", scored("P1", "Cerveza", "45", "45"),
        scored("P2", "Cervera", "45", "45"));
    assertEquals("new", product.getString(STATE));
    assertEquals(0, product.getJSONArray("candidates").length());
  }

  @Test
  @DisplayName("ETP-6364: other numbers, another single-letter token or a different n-tilde are not a typo")
  void theGuardsRejectTheTypo() throws Exception {
    assertEquals("new", product("Discount 15%", scored("P1", "Discount 16%", "45", "45"))
        .getString(STATE));
    assertEquals("new", product("Discount 5%", scored("P1", "Discount 10%", "45", "45"))
        .getString(STATE));
    assertEquals("new", product("Service A", scored("P1", "Service B", "45", "45")).getString(STATE));
    assertEquals("new", product("Mañana", scored("P1", "Manana", "45", "45")).getString(STATE));
  }

  @Test
  @DisplayName("ETP-6364: two edits are not a typo (long names are the ranking's business); at 63.6 % it stays ambiguous")
  void twoEditsAreNotATypo() throws Exception {
    JSONObject under = product("Zumo de Pera 0,5L", scored("P1", "Zumo de Piña 0,5L", "45", "45"));
    assertEquals("new", under.getString(STATE));
    // two plain substitutions (b/v and s/z), no n-tilde to reject it for another reason
    assertEquals("new", product("Cerbesa", scored("P1", "Cerveza", "45", "45")).getString(STATE));
    JSONObject doubtful = product("Zumo de Pera 0,5L",
        scored("P1", "Zumo de Piña 0,5L", "64", "63.6"));
    assertEquals("ambiguous", doubtful.getString(STATE));
    assertTrue(doubtful.isNull("id"));
  }

  @Test
  @DisplayName("ETP-6364: four characters are a typo only when the one edit is a transposition (Agau / AGAU for Agua)")
  void aFourLetterTranspositionIsATypo() throws Exception {
    JSONObject agau = product("Agau", scored("P1", "Agua", "40.0", "40.0"));
    assertEquals("linked", agau.getString(STATE));
    assertEquals("P1", agau.getString("id"));
    assertEquals("suggested", agau.getString("matchedBy"));
    assertFalse(agau.has("similarity"));
    assertEquals("P1", product("AGAU", scored("P1", "Agua", "40.0", "40.0")).getString("id"));
    assertEquals("P1", product("Auga", scored("P1", "Agua", "40.0", "40.0")).getString("id"));
  }

  @Test
  @DisplayName("ETP-6364: a four-character description that is not a transposition, or under four, is never a typo")
  void aShortNonTranspositionIsNeverATypo() throws Exception {
    // a substitution or a deletion on four characters is often ANOTHER word: Agus, Aqua, Agu
    assertEquals("new", product("Agus", scored("P1", "Agua", "45", "45")).getString(STATE));
    assertEquals("new", product("Aqua", scored("P1", "Agua", "45", "45")).getString(STATE));
    assertEquals("new", product("Agu", scored("P1", "Agua", "45", "45")).getString(STATE));
    assertEquals("new", product("Cerv", scored("P1", "Cerva", "45", "45")).getString(STATE));
    assertEquals("new", product("Ag", scored("P1", "Aga", "45", "45")).getString(STATE));
    // even a transposition is not trusted under four characters ("gau" for "gua")
    assertEquals("new", product("Gau", scored("P1", "Gua", "45", "45")).getString(STATE));
    // from five characters any single edit qualifies
    assertEquals("P1", product("Aguaa", scored("P1", "Agua", "45", "45")).getString("id"));
  }

  @Test
  @DisplayName("ETP-6364: the usual typos of a product name are linked as suggested: Cervzea, Fernte, Cervesa, in any case or accent")
  void commonTyposAreSuggested() throws Exception {
    assertEquals("P1", product("Cérvzea", scored("P1", "Cerveza", "45", "45")).getString("id"));
    assertEquals("P1", product("CERVZEA", scored("P1", "Cerveza", "45", "45")).getString("id"));
    assertEquals("P2", product("Fernte", scored("P2", "Fernet", "40.0", "40.0")).getString("id"));
    assertEquals("P1", product("Cervesa", scored("P1", "Cerveza", "45", "45")).getString("id"));
  }

  @Test
  @DisplayName("ETP-6364: Cervza scores 50.0 as a whole string: it stays ambiguous, the typo rule does not take it")
  void aWholeStringFiftyStaysAmbiguous() throws Exception {
    JSONObject product = product("Cervza", scored("P1", "Cerveza", "50", "50.0"));
    assertEquals("ambiguous", product.getString(STATE));
    assertTrue(product.isNull("id"));
    assertFalse(product.has("matchedBy"));
  }

  @Test
  @DisplayName("ETP-6364: the typo rule never runs when the ranking decided: exact, 70 %, 50-70 % and history stay as they were")
  void theTypoNeverReplacesAnotherOutcome() throws Exception {
    // 50-70 %: ambiguous, even with a unique one-edit candidate
    JSONObject doubtful = product("Cerveza", scored("P1", "Cervezas", "70", "60"));
    assertEquals("ambiguous", doubtful.getString(STATE));
    // from 70 %: suggested WITH its similarity
    JSONObject suggested = product("Cerveza", scored("P1", "Cervezas", "90", "75"));
    assertEquals("linked", suggested.getString(STATE));
    assertEquals(75.0, suggested.getDouble("similarity"), 0.0);
    // a unique same name is exact
    JSONObject exact = product("Cerveza", scored("P1", "Cerveza", "100", "100"),
        scored("P2", "Cervezs", "50", "45"));
    assertEquals("exact", exact.getString("matchedBy"));
    // several booked products beat the typo
    lookups.history = Optional.of(List.of(List.of(new HistoryProduct("H1", "A", 2),
        new HistoryProduct("H2", "B", 1))));
    JSONObject history = product("Cervexa", scored("P1", "Cerveza", "45", "45"));
    assertEquals("ambiguous", history.getString(STATE));
    assertEquals(2, history.getJSONArray("candidates").length());
  }

  // ---------------------------------------------------------------- history by proximity (ETP-6364)

  private static final String SUPPLIER = "SUPPLIER";

  /** A line of a chosen vendor, with the identical-text history (none) and the near-text history. */
  private JSONObject productWithNear(String description, List<HistoryProduct> near,
      Candidate... candidates) throws Exception {
    lookups.products = List.<List<Candidate>>of(List.of(candidates));
    lookups.history = Optional.of(List.of(List.of()));
    lookups.near = Optional.of(List.of(near));
    return matcher.review(items(description), SUPPLIER, LOCATION, DATE).getJSONObject(0)
        .getJSONObject(PRODUCT);
  }

  @Test
  @DisplayName("ETP-6364: one product booked for a near text links as history, with the JSON of an identical history plus historyMatch similar")
  void aNearHistoryLinksLikeAnIdenticalOne() throws Exception {
    JSONObject near = productWithNear("Alquiler equipo (30 días)",
        List.of(new HistoryProduct("P9", "Alquiler", 3)));
    assertEquals("linked", near.getString(STATE));
    assertEquals("P9", near.getString("id"));
    assertEquals("Alquiler", near.getString("name"));
    assertEquals("history", near.getString("matchedBy"));
    assertEquals("similar", near.getString("historyMatch"));
    assertFalse(near.has("similarity"));

    lookups.near = Optional.empty();
    lookups.history = Optional.of(List.of(List.of(new HistoryProduct("P9", "Alquiler", 3))));
    JSONObject identical = matcher.review(items("Alquiler equipo (30 días)"), SUPPLIER, LOCATION,
        DATE).getJSONObject(0).getJSONObject(PRODUCT);
    assertFalse(identical.has("historyMatch"), "an identical history carries no historyMatch");
    near.remove("historyMatch");
    assertEquals(identical.toString(), near.toString());
  }

  @Test
  @DisplayName("ETP-6364: several products booked for near texts are a choice: ambiguous, the booked ones listed in order")
  void severalNearProductsAreAChoice() throws Exception {
    JSONObject product = productWithNear("Servicio reparto (30 días)",
        List.of(new HistoryProduct("P1", "Fernet", 2), new HistoryProduct("P2", "Cerveza", 1)));
    assertEquals("ambiguous", product.getString(STATE));
    assertTrue(product.isNull("id"));
    JSONArray candidates = product.getJSONArray("candidates");
    assertEquals(2, candidates.length());
    assertEquals("P1", candidates.getJSONObject(0).getString("id"));
    assertEquals("Fernet", candidates.getJSONObject(0).getString("name"));
    assertEquals("P2", candidates.getJSONObject(1).getString("id"));
    assertFalse(candidates.getJSONObject(0).has("similarity"));
  }

  @Test
  @DisplayName("ETP-6364: the identical history wins over proximity and the near history is not even asked")
  void theIdenticalHistoryWinsOverProximity() throws Exception {
    lookups.products = List.<List<Candidate>>of(List.of());
    lookups.history = Optional.of(List.of(List.of(new HistoryProduct("EXACT", "Potencia P1", 4))));
    lookups.near = Optional.of(List.of(List.of(new HistoryProduct("NEAR", "Otro", 9))));
    JSONObject product = matcher.review(items("Término de potencia P1 (30 días)"), SUPPLIER,
        LOCATION, DATE).getJSONObject(0).getJSONObject(PRODUCT);
    assertEquals("EXACT", product.getString("id"));
    assertEquals("history", product.getString("matchedBy"));
    assertTrue(lookups.nearAsks.isEmpty());
  }

  @Test
  @DisplayName("ETP-6364: a unique catalog name beats proximity; proximity beats a catalog suggestion and a doubtful candidate")
  void proximityRanksBetweenExactAndSuggested() throws Exception {
    List<HistoryProduct> near = List.of(new HistoryProduct("NEAR", "Booked", 2));
    JSONObject exact = productWithNear("Cerveza", near,
        scored("C1", "Cerveza", "100", "100"));
    assertEquals("C1", exact.getString("id"));
    assertEquals("exact", exact.getString("matchedBy"));

    JSONObject over70 = productWithNear("Cerveza rubia 33", near,
        scored("C1", "Cerveza rubia", "100", "72.5"));
    assertEquals("NEAR", over70.getString("id"));
    assertEquals("history", over70.getString("matchedBy"));
    assertFalse(over70.has("similarity"));

    JSONObject doubtful = productWithNear("Cerveza rubia 33 cl", near,
        scored("C1", "Cerveza", "100", "60"));
    assertEquals("NEAR", doubtful.getString("id"));
    assertEquals("history", doubtful.getString("matchedBy"));
  }

  @Test
  @DisplayName("ETP-6364: identical history with several products keeps the old flow: proximity is skipped")
  void severalIdenticalProductsSkipProximity() throws Exception {
    lookups.products = List.<List<Candidate>>of(List.of());
    lookups.history = Optional.of(List.of(List.of(new HistoryProduct("H1", "A", 2),
        new HistoryProduct("H2", "B", 1))));
    lookups.near = Optional.of(List.of(List.of(new HistoryProduct("NEAR", "Otro", 9))));
    JSONObject product = matcher.review(items("Bebida"), SUPPLIER, LOCATION, DATE).getJSONObject(0)
        .getJSONObject(PRODUCT);
    assertEquals("ambiguous", product.getString(STATE));
    assertEquals(2, product.getJSONArray("candidates").length());
    assertEquals("H1", product.getJSONArray("candidates").getJSONObject(0).getString("id"));
    assertTrue(lookups.nearAsks.isEmpty(), "proximity is only asked when the identical history is empty");
  }

  @Test
  @DisplayName("ETP-6364: without a vendor, or for an entity with no memory, proximity is not consulted")
  void proximityNeedsAVendorAndMemory() throws Exception {
    lookups.products = List.<List<Candidate>>of(List.of());
    lookups.history = Optional.of(List.of(List.of()));
    lookups.near = Optional.of(List.of(List.of(new HistoryProduct("NEAR", "Otro", 9))));
    JSONObject noVendor = matcher.review(items("Alquiler (30 días)"), null, LOCATION, DATE)
        .getJSONObject(0).getJSONObject(PRODUCT);
    assertEquals("new", noVendor.getString(STATE));
    JSONObject blankVendor = matcher.review(items("Alquiler (30 días)"), "  ", LOCATION, DATE)
        .getJSONObject(0).getJSONObject(PRODUCT);
    assertEquals("new", blankVendor.getString(STATE));

    lookups.history = Optional.empty();
    JSONObject noMemory = matcher.review(items("Alquiler (30 días)"), SUPPLIER, LOCATION, DATE)
        .getJSONObject(0).getJSONObject(PRODUCT);
    assertEquals("new", noMemory.getString(STATE));
    assertTrue(lookups.nearAsks.isEmpty());
  }

  @Test
  @DisplayName("ETP-6364: proximity is asked once, only for the lines with no identical history, and answers land on their line")
  void proximityIsAskedForTheOpenLinesOnly() throws Exception {
    lookups.products = List.of(List.of(), List.of(), List.of());
    lookups.history = Optional.of(List.of(List.of(new HistoryProduct("H0", "Identical", 1)),
        List.of(), List.of()));
    lookups.near = Optional.of(List.of(List.of(new HistoryProduct("N1", "Near", 1)), List.of()));
    JSONArray lines = matcher.review(items("A (1 día)", "B (2 días)", "C (3 días)"), SUPPLIER,
        LOCATION, DATE);
    assertEquals(List.of(SUPPLIER + "|[B (2 días), C (3 días)]"), lookups.nearAsks);
    assertEquals("H0", lines.getJSONObject(0).getJSONObject(PRODUCT).getString("id"));
    assertEquals("N1", lines.getJSONObject(1).getJSONObject(PRODUCT).getString("id"));
    assertEquals("new", lines.getJSONObject(2).getJSONObject(PRODUCT).getString(STATE));
  }

  @Test
  @DisplayName("ETP-6364: the typo rule never replaces a proximity link: a near history is linked first")
  void proximityBeatsTheTypo() throws Exception {
    JSONObject product = productWithNear("Cervzea",
        List.of(new HistoryProduct("NEAR", "Booked", 1)), scored("P1", "Cerveza", "40.0", "40.0"));
    assertEquals("NEAR", product.getString("id"));
    assertEquals("history", product.getString("matchedBy"));
  }

  @Test
  @DisplayName("ETP-6364: the Bandeja JSON of the pre-existing outcomes keeps its exact shape")
  void thePreexistingJsonShapeIsUnchanged() throws Exception {
    JSONObject history = new JSONObject().put(STATE, "linked").put("id", "H1").put("name", "Hist")
        .put("matchedBy", "history").put("candidates", new JSONArray());
    lookups.history = Optional.of(List.of(List.of(new HistoryProduct("H1", "Hist", 2))));
    assertEquals(history.toString(), product("Cerveza").toString());

    lookups.history = Optional.empty();
    JSONObject exact = new JSONObject().put(STATE, "linked").put("id", "P1").put("name", "Cerveza")
        .put("matchedBy", "exact").put("candidates", new JSONArray().put(new JSONObject()
            .put("id", "P1").put("name", "Cerveza").put("similarity", 100.0)));
    assertEquals(exact.toString(),
        product("Cerveza", scored("P1", "Cerveza", "100", "100")).toString());

    JSONObject suggested = new JSONObject().put(STATE, "linked").put("id", "P1")
        .put("name", "Cervezas").put("matchedBy", "suggested").put("similarity", 75.0)
        .put("candidates", new JSONArray().put(new JSONObject().put("id", "P1")
            .put("name", "Cervezas").put("similarity", 75.0)));
    assertEquals(suggested.toString(),
        product("Cerveza", scored("P1", "Cervezas", "90", "75")).toString());

    JSONObject doubtful = new JSONObject().put(STATE, "ambiguous").put("id", JSONObject.NULL)
        .put("similarity", 60.0).put("candidates", new JSONArray().put(new JSONObject()
            .put("id", "P1").put("name", "Cervezas").put("similarity", 60.0)));
    assertEquals(doubtful.toString(),
        product("Cerveza", scored("P1", "Cervezas", "70", "60")).toString());

    JSONObject fresh = new JSONObject().put(STATE, "new").put("id", JSONObject.NULL)
        .put("candidates", new JSONArray());
    assertEquals(fresh.toString(), product("Cerveza").toString());
  }

  // ---------------------------------------------------------------- products (ETP-6361)

  @Test
  @DisplayName("the products are asked for ten candidates per line, more than the three that are kept")
  void tenCandidatesAreAsked() throws Exception {
    product("Servicio web");

    assertEquals(List.of(10), lookups.productLimits);
  }

  @Test
  @DisplayName("the similarity read is the whole-string one: a contained text scoring 100 in the search is only as good as its text similarity")
  void theWholeStringSimilarityIsRead() throws Exception {
    JSONObject product = product("Mesa de Oficina",
        new Candidate("P1", "Mesa de Oficina Grande Roble", "100", "48.5", "fuzzy"));

    assertEquals("new", product.getString(STATE), "48.5 % is under the floor even though the score is 100");
    assertEquals(0, product.getJSONArray("candidates").length());
  }

  @Test
  @DisplayName("the candidates are re-ranked by whole-string similarity, not in the order the search gave, and three are kept")
  void candidatesAreReRankedAndCapped() throws Exception {
    JSONObject product = product("Mesa",
        cand("P1", "Mesa grande", "52"), cand("P2", "Mesa pequena", "71"), cand("P3", "Mesa alta", "90"),
        cand("P4", "Mesa baja", "65"), cand("P5", "Mesa", "49.99"));

    JSONArray candidates = product.getJSONArray("candidates");
    assertEquals(3, candidates.length());
    assertEquals("P3", candidates.getJSONObject(0).getString("id"));
    assertEquals("P2", candidates.getJSONObject(1).getString("id"));
    assertEquals("P4", candidates.getJSONObject(2).getString("id"));
    assertEquals(90.0, candidates.getJSONObject(0).getDouble("similarity"), 0.0);
  }

  @Test
  @DisplayName("the best from 70 % is linked as suggested with its similarity on the line and on every candidate")
  void fromSeventyTheBestIsSuggested() throws Exception {
    JSONObject product = product("Servicio web", cand("P1", "Servicios web", "93.75"),
        cand("P2", "Servicio webs pro", "70"));

    assertEquals("linked", product.getString(STATE));
    assertEquals("suggested", product.getString("matchedBy"));
    assertEquals("P1", product.getString("id"));
    assertEquals("Servicios web", product.getString("name"));
    assertEquals(93.75, product.getDouble("similarity"), 0.0);
    assertEquals(2, product.getJSONArray("candidates").length());
    assertEquals(70.0, product.getJSONArray("candidates").getJSONObject(1).getDouble("similarity"), 0.0);
  }

  @Test
  @DisplayName("there is no link by similarity any more: even a single 99 % candidate is only suggested")
  void noAutoLinkBySimilarity() throws Exception {
    JSONObject product = product("Servicio web", cand("P1", "Servicios web", "99"));

    assertEquals("suggested", product.getString("matchedBy"));
  }

  @Test
  @DisplayName("band edges: 70 is suggested, 69.99 is ambiguous; 50 is ambiguous, 49.99 is new")
  void theBandEdges() throws Exception {
    assertEquals("linked", product("Servicio web", cand("P1", "Servicios", "70")).getString(STATE));
    JSONObject ambiguous = product("Servicio web", cand("P1", "Servicios", "69.99"));
    assertEquals("ambiguous", ambiguous.getString(STATE));
    assertEquals("ambiguous", product("Servicio web", cand("P1", "Servicios", "50")).getString(STATE));
    assertEquals("new", product("Servicio web", cand("P1", "Servicios", "49.99")).getString(STATE));
  }

  @Test
  @DisplayName("an ambiguous product lists the candidates, chooses none and carries the best similarity")
  void ambiguousListsAndChoosesNone() throws Exception {
    JSONObject product = product("Servicio web", cand("P1", "Servicios web", "63"),
        cand("P2", "Servicio webs pro", "55"));

    assertEquals("ambiguous", product.getString(STATE));
    assertTrue(product.isNull("id"));
    assertFalse(product.has("matchedBy"));
    assertEquals(63.0, product.getDouble("similarity"), 0.0);
    assertEquals(2, product.getJSONArray("candidates").length());
    assertFalse(product.has("new"), "an ambiguous product gets no new block");
  }

  @Test
  @DisplayName("a lookalike that shares only a code is suggested only when its whole-string similarity reaches 70 %")
  void aLookalikeIsOnlySuggested() throws Exception {
    JSONObject product = product("Mosquetón HMS QA5289", cand("P9", HARNESS, "72"));

    assertEquals("linked", product.getString(STATE));
    assertEquals("suggested", product.getString("matchedBy"), "chosen for the user, not matched");
    assertEquals("P9", product.getJSONArray("candidates").getJSONObject(0).getString("id"));
  }

  @Test
  @DisplayName("ties are deterministic: the same similarity is ordered by name (case-insensitive) then id")
  void aTieIsOrderedByName() throws Exception {
    JSONObject product = product("Servicio web", cand("P1", "Servicios web", "93"),
        cand("P2", "servicio webs", "93"), cand("P0", "Servicio web pro", "93"));

    assertEquals("suggested", product.getString("matchedBy"));
    assertEquals("P0", product.getString("id"));
    assertEquals("P2", product.getJSONArray("candidates").getJSONObject(1).getString("id"));
    assertEquals("P1", product.getJSONArray("candidates").getJSONObject(2).getString("id"));
  }

  @Test
  @DisplayName("an exact name, accents and case aside, is linked as exact whatever its similarity")
  void anExactNameIsLinkedAsExact() throws Exception {
    JSONObject product = product("ARNES escalada QA5289 talla M", cand("P9", HARNESS, "60"));

    assertEquals("linked", product.getString(STATE));
    assertEquals("exact", product.getString("matchedBy"));
    assertEquals("P9", product.getString("id"));
  }

  @Test
  @DisplayName("two exact names are only suggested: the first by name is chosen, the other stays a candidate")
  void twoExactNamesAreOnlySuggested() throws Exception {
    JSONObject product = product(HARNESS, cand("P8", "Arnes escalada QA5289 talla M", "99"),
        cand("P9", HARNESS, "99"));

    assertEquals("linked", product.getString(STATE));
    assertEquals("suggested", product.getString("matchedBy"));
    assertEquals("P8", product.getString("id"));
    assertEquals("P9", product.getJSONArray("candidates").getJSONObject(1).getString("id"));
  }

  @Test
  @DisplayName("a candidate without a whole-string similarity, or without an id, is never listed")
  void candidatesWithoutSimilarityOrIdAreDropped() throws Exception {
    JSONObject product = product("Servicio web", new Candidate("P1", "Servicios web", "100"),
        new Candidate("P2", "Servicios web", "100", "not a number", "fuzzy"),
        cand(null, "Sin id", "99"));

    assertEquals("new", product.getString(STATE));
    assertEquals(0, product.getJSONArray("candidates").length());
  }

  @Test
  @DisplayName("no candidates, or candidates without an id, is a new product with none chosen")
  void noCandidatesIsNew() throws Exception {
    JSONObject none = product("Brand new thing");
    assertEquals("new", none.getString(STATE));
    assertTrue(none.isNull("id"));
    assertEquals(0, none.getJSONArray("candidates").length());

    assertEquals("new", product("Brand new thing", cand(null, "ghost", "99")).getString(STATE));
  }

  // ---------------------------------------------------------------- the unit and the new-product defaults (ETP-6051)

  private static JSONArray itemsWithUnit(String description, Object unit) throws JSONException {
    return new JSONArray().put(new JSONObject().put(DESCRIPTION, description).put("quantity", 1)
        .put("unit_price", 5).put("unit", unit));
  }

  private JSONObject lineWithUnit(Object unit) throws Exception {
    lookups.products = List.of(List.of());
    return matcher.review(itemsWithUnit("Brand new thing", unit), LOCATION, DATE).getJSONObject(0);
  }

  @Test
  @DisplayName("the printed unit is kept on the line only when it is not blank")
  void theUnitPrintedIsKeptOnlyWhenFilled() throws Exception {
    assertEquals("kg", lineWithUnit("kg").getString("unitPrinted"));
    assertFalse(lineWithUnit("  ").has("unitPrinted"));
    assertFalse(lineWithUnit(JSONObject.NULL).has("unitPrinted"));
    assertFalse(matcher.review(items("Widget"), LOCATION, DATE).getJSONObject(0)
        .has("unitPrinted"));
  }

  @Test
  @DisplayName("a new product takes the unit it printed (ocr) and the default category (default)")
  void aNewProductIsPreFilledFromThePrintedUnitAndTheDefaultCategory() throws Exception {
    lookups.unitsByPrinted.put("kg", new OcrLookups.Party("U-KG", "Kilogramo"));
    lookups.defaultUom = java.util.Optional.of(new OcrLookups.Party("U-DEF", "Unit"));
    lookups.defaultCategory = java.util.Optional.of(new OcrLookups.Party("C-DEF", "General"));

    JSONObject draft = lineWithUnit("kg").getJSONObject(PRODUCT).getJSONObject("new");

    assertEquals("U-KG", draft.getString("uomId"));
    assertEquals("ocr", draft.getString("uomSource"));
    assertEquals("C-DEF", draft.getString("categoryId"));
    assertEquals("default", draft.getString("categorySource"));
    assertFalse(draft.has("uom"), "display names are never stored");
  }

  @Test
  @DisplayName("a printed unit that matches none, or no printed unit, gives the default unit")
  void anUnmatchedOrAbsentUnitFallsBackToTheDefaultUnit() throws Exception {
    lookups.defaultUom = java.util.Optional.of(new OcrLookups.Party("U-DEF", "Unit"));

    JSONObject unmatched = lineWithUnit("zzz").getJSONObject(PRODUCT).getJSONObject("new");
    JSONObject absent = lineWithUnit(JSONObject.NULL).getJSONObject(PRODUCT).getJSONObject("new");

    assertEquals("U-DEF", unmatched.getString("uomId"));
    assertEquals("default", unmatched.getString("uomSource"));
    assertEquals("U-DEF", absent.getString("uomId"));
    assertEquals("default", absent.getString("uomSource"));
    assertEquals(List.of("zzz"), lookups.printedUnitAsks, "a blank unit is never asked");
  }

  @Test
  @DisplayName("without a default unit or category the new block carries none of them, and is omitted when empty")
  void nothingFoundOmitsTheNewBlock() throws Exception {
    assertFalse(lineWithUnit(JSONObject.NULL).getJSONObject(PRODUCT).has("new"));

    lookups.defaultCategory = java.util.Optional.of(new OcrLookups.Party("C-DEF", "General"));
    // the defaults are asked once per matcher: a new matcher sees the category
    matcher = new InboxLineMatcher(lookups);
    JSONObject onlyCategory = lineWithUnit(JSONObject.NULL).getJSONObject(PRODUCT)
        .getJSONObject("new");
    assertEquals("C-DEF", onlyCategory.getString("categoryId"));
    assertFalse(onlyCategory.has("uomId"));
    assertFalse(onlyCategory.has("uomSource"));
  }

  @Test
  @DisplayName("a linked product ignores the unit: no new block, the printed unit is kept")
  void aLinkedProductHasNoNewBlock() throws Exception {
    lookups.unitsByPrinted.put("kg", new OcrLookups.Party("U-KG", "Kilogramo"));
    lookups.defaultCategory = java.util.Optional.of(new OcrLookups.Party("C-DEF", "General"));
    lookups.products = List.of(List.of(cand("P1", "Widget", "99")));

    JSONObject line = matcher.review(itemsWithUnit("Widget", "kg"), LOCATION, DATE)
        .getJSONObject(0);

    assertEquals("linked", line.getJSONObject(PRODUCT).getString(STATE));
    assertFalse(line.getJSONObject(PRODUCT).has("new"));
    assertEquals("kg", line.getString("unitPrinted"));
    assertTrue(lookups.printedUnitAsks.isEmpty());
  }

  @Test
  @DisplayName("a suggested product never gets a new block")
  void aSuggestedProductHasNoNewBlock() throws Exception {
    lookups.defaultCategory = java.util.Optional.of(new OcrLookups.Party("C-DEF", "General"));
    lookups.products = List.of(List.of(cand("P1", "Widget", "99"),
        cand("P2", "Widget", "99")));

    JSONObject product = matcher.review(itemsWithUnit("Widget", "kg"), LOCATION, DATE)
        .getJSONObject(0).getJSONObject(PRODUCT);

    assertEquals("linked", product.getString(STATE));
    assertEquals("suggested", product.getString("matchedBy"));
    assertFalse(product.has("new"));
  }

  @Test
  @DisplayName("the default category is asked with the organization the matcher was given")
  void theDefaultCategoryUsesTheGivenOrganization() throws Exception {
    InboxLineMatcher forOrg = new InboxLineMatcher(lookups, "ROW-ORG");
    lookups.products = List.of(List.of());

    forOrg.review(itemsWithUnit("Brand new thing", "kg"), LOCATION, DATE);

    assertEquals(List.of("ROW-ORG"), lookups.categoryOrganizations);
  }

  // ---------------------------------------------------------------- taxes

  @Test
  @DisplayName("without an address (new vendor, none on file) every line is pending_vendor and no tax is asked")
  void withoutAnAddressTheTaxIsPending() throws Exception {
    lookups.products = List.of(List.of());

    JSONObject line = matcher.review(items("Widget"), null, DATE).getJSONObject(0);

    assertEquals("pending_vendor", line.getJSONObject(TAX).getString(STATE));
    assertTrue(lookups.taxAsks.isEmpty());
  }

  @Test
  @DisplayName("a tax of the printed rate for the address is resolved, with its candidates")
  void aTaxAtTheRateIsResolved() throws Exception {
    lookups.products = List.of(List.of());
    lookups.taxByRate.put("21", new TaxAnswer(true, tax("T21", "IVA 21%", "21"),
        List.of(tax("T21", "IVA 21%", "21"), tax("T21R", "IVA 21% rec", "21"))));

    JSONObject taxJson = matcher.review(items("Widget"), LOCATION, DATE).getJSONObject(0)
        .getJSONObject(TAX);

    assertEquals("resolved", taxJson.getString(STATE));
    assertEquals("T21", taxJson.getString("id"));
    assertEquals("IVA 21%", taxJson.getString("name"));
    assertEquals(21.0, taxJson.getDouble("rate"), 0.0);
    assertEquals(2, taxJson.getJSONArray("candidates").length());
    assertEquals(List.of(LOCATION + "|21"), lookups.taxAsks);
    assertEquals(List.of(DATE), lookups.taxDates);
  }

  @Test
  @DisplayName("a known address with no tax at that rate is no_tax_at_rate, keeping the options")
  void noTaxAtTheRate() throws Exception {
    lookups.products = List.of(List.of());
    lookups.taxByRate.put("21", new TaxAnswer(true, null, List.of(tax("T10", "IVA 10%", "10"))));

    JSONObject taxJson = matcher.review(items("Widget"), LOCATION, DATE).getJSONObject(0)
        .getJSONObject(TAX);

    assertEquals("no_tax_at_rate", taxJson.getString(STATE));
    assertEquals("T10", taxJson.getJSONArray("candidates").getJSONObject(0).getString("id"));
    assertFalse(taxJson.has("id"));
  }

  @Test
  @DisplayName("a tax lookup that could not be made is unknown")
  void anUnansweredTaxIsUnknown() throws Exception {
    lookups.products = List.of(List.of());
    lookups.taxByRate.put("21", new TaxAnswer(false, null, List.of()));

    assertEquals("unknown", matcher.review(items("Widget"), LOCATION, DATE).getJSONObject(0)
        .getJSONObject(TAX).getString(STATE));
  }

  @Test
  @DisplayName("the tax is asked once per rate: 21 and 21.0 are the same rate, no rate is its own")
  void taxesAreCachedPerRate() throws Exception {
    lookups.products = List.of(List.of(), List.of(), List.of(), List.of(), List.of());
    JSONArray items = new JSONArray();
    items.put(new JSONObject().put(DESCRIPTION, "a").put("tax_rate", 21));
    items.put(new JSONObject().put(DESCRIPTION, "b").put("tax_rate", 21.0));
    items.put(new JSONObject().put(DESCRIPTION, "c").put("tax_rate", 10));
    items.put(new JSONObject().put(DESCRIPTION, "d"));
    items.put(new JSONObject().put(DESCRIPTION, "e").put("tax_rate", JSONObject.NULL));

    matcher.review(items, LOCATION, DATE);

    assertEquals(List.of(LOCATION + "|21", LOCATION + "|10", LOCATION + "|"), lookups.taxAsks);
  }

  @Test
  @DisplayName("a line without a printed rate still asks, so the category's default tax can answer")
  void aMissingRateStillAsks() throws Exception {
    lookups.products = List.of(List.of());
    lookups.taxByRate.put("", new TaxAnswer(true, tax("TDEF", "IVA default", "21"), List.of()));
    JSONArray items = new JSONArray().put(new JSONObject().put(DESCRIPTION, "a"));

    JSONObject taxJson = matcher.review(items, LOCATION, null).getJSONObject(0).getJSONObject(TAX);

    assertEquals("resolved", taxJson.getString(STATE));
    assertEquals("TDEF", taxJson.getString("id"));
    assertEquals(1, lookups.taxDates.size());
    assertNull(lookups.taxDates.get(0), "no date read: the lookup falls back to today");
  }

  // ---------------------------------------------------------------- the line discount (ETP-6050)

  private static BigDecimal d(String value) {
    return new BigDecimal(value);
  }

  private JSONObject reviewedLine(Object quantity, Object price, Object percent, Object amount)
      throws Exception {
    lookups.products = List.of(List.of());
    JSONArray items = new JSONArray().put(new JSONObject().put(DESCRIPTION, "Widget")
        .put("quantity", quantity).put("unit_price", price).put("tax_rate", 21)
        .put("discount_percent", percent).put("discount_amount", amount));
    return matcher.review(items, LOCATION, DATE).getJSONObject(0);
  }

  @Test
  @DisplayName("a printed percent becomes the line's discount, at four decimals")
  void aPrintedPercentIsTheDiscount() throws Exception {
    JSONObject line = reviewedLine(2, 50, 10, JSONObject.NULL);

    assertEquals(10.0, line.getDouble("discount"), 0.0);
    assertEquals(50.0, line.getDouble("unitPrice"), 0.0, "the price stays the one before the discount");
    assertEquals(12.3457, reviewedLine(2, 50, 12.34567, JSONObject.NULL).getDouble("discount"), 0.0);
  }

  @Test
  @DisplayName("a printed amount is converted to a percent of the gross, scale 4 HALF_UP")
  void aPrintedAmountIsConverted() throws Exception {
    // 5 of a gross of 100 = 5 %
    assertEquals(5.0, reviewedLine(2, 50, JSONObject.NULL, 5).getDouble("discount"), 0.0);
    // 1 of a gross of 3 = 33.3333...
    assertEquals(33.3333, reviewedLine(3, 1, JSONObject.NULL, 1).getDouble("discount"), 0.0);
    // 2 of a gross of 3 = 66.6666...7 -> HALF_UP 66.6667
    assertEquals(66.6667, reviewedLine(3, 1, JSONObject.NULL, 2).getDouble("discount"), 0.0);
  }

  @Test
  @DisplayName("both printed: the percent wins")
  void thePercentWinsOverTheAmount() throws Exception {
    assertEquals(10.0, reviewedLine(2, 50, 10, 30).getDouble("discount"), 0.0);
  }

  @Test
  @DisplayName("nothing printed, or anything that cannot be a discount, leaves the key out")
  void noDiscountIsNoKey() throws Exception {
    assertFalse(reviewedLine(2, 50, JSONObject.NULL, JSONObject.NULL).has("discount"));
    assertFalse(reviewedLine(2, 50, 0, JSONObject.NULL).has("discount"));
    assertFalse(reviewedLine(2, 50, -5, JSONObject.NULL).has("discount"));
    assertFalse(reviewedLine(2, 50, 101, JSONObject.NULL).has("discount"));
    assertFalse(reviewedLine(2, 50, JSONObject.NULL, 0).has("discount"));
    assertFalse(reviewedLine(2, 50, JSONObject.NULL, -1).has("discount"));
    assertFalse(reviewedLine(2, 50, JSONObject.NULL, 100.01).has("discount"), "over the gross");
    assertFalse(reviewedLine(JSONObject.NULL, 50, JSONObject.NULL, 5).has("discount"));
    assertFalse(reviewedLine(2, JSONObject.NULL, JSONObject.NULL, 5).has("discount"));
  }

  @Test
  @DisplayName("a line that does not carry the keys at all (an old extraction) has no discount")
  void aLineWithoutTheKeysHasNoDiscount() throws Exception {
    lookups.products = List.of(List.of());

    JSONObject line = matcher.review(items("Widget"), LOCATION, DATE).getJSONObject(0);

    assertFalse(line.has("discount"));
  }

  @Test
  @DisplayName("discountPercent: the percent is used when in (0, 100], the amount when it is in (0, gross]")
  void discountPercentRules() {
    assertEquals(d("10.0000"), InboxLineMatcher.discountPercent(d("10"), null, d("2"), d("50")));
    assertEquals(d("100.0000"), InboxLineMatcher.discountPercent(d("100"), null, null, null));
    assertEquals(d("100.0000"), InboxLineMatcher.discountPercent(null, d("100"), d("2"), d("50")),
        "an amount equal to the gross is a full discount");
    assertEquals(d("0.0001"), InboxLineMatcher.discountPercent(d("0.00005"), null, null, null),
        "rounded up to the scale");
    assertNull(InboxLineMatcher.discountPercent(d("0.00004"), null, null, null),
        "a percent that rounds to zero is no discount");
  }

  @Test
  @DisplayName("discountPercent: an out-of-range percent falls through to the amount")
  void anOutOfRangePercentFallsToTheAmount() {
    assertEquals(d("5.0000"), InboxLineMatcher.discountPercent(d("0"), d("5"), d("2"), d("50")));
    assertEquals(d("5.0000"), InboxLineMatcher.discountPercent(d("-1"), d("5"), d("2"), d("50")));
    assertEquals(d("5.0000"), InboxLineMatcher.discountPercent(d("150"), d("5"), d("2"), d("50")));
    assertNull(InboxLineMatcher.discountPercent(d("150"), null, d("2"), d("50")));
  }

  @Test
  @DisplayName("discountPercent: no quantity, no price, zero gross or negative gross is ignored")
  void discountPercentNeedsAGross() {
    assertNull(InboxLineMatcher.discountPercent(null, d("5"), null, d("50")));
    assertNull(InboxLineMatcher.discountPercent(null, d("5"), d("2"), null));
    assertNull(InboxLineMatcher.discountPercent(null, d("5"), d("0"), d("50")));
    assertNull(InboxLineMatcher.discountPercent(null, d("5"), d("2"), d("0")));
    assertNull(InboxLineMatcher.discountPercent(null, d("5"), d("-2"), d("50")));
    assertNull(InboxLineMatcher.discountPercent(null, d("0"), d("2"), d("50")));
    assertNull(InboxLineMatcher.discountPercent(null, d("-5"), d("2"), d("50")));
    assertNull(InboxLineMatcher.discountPercent(null, null, d("2"), d("50")));
    assertNull(InboxLineMatcher.discountPercent(null, d("100.0001"), d("2"), d("50")));
  }

  // ---------------------------------------------------------------- taxState (shared with the review edits)

  @Test
  @DisplayName("taxState: without a location the tax is pending the vendor and nothing is asked")
  void taxStateWithoutLocationIsPending() throws Exception {
    JSONObject state = InboxLineMatcher.taxState(lookups, new java.util.HashMap<>(), d("21"),
        null, DATE);

    assertEquals("pending_vendor", state.getString(STATE));
    assertTrue(lookups.taxAsks.isEmpty());
  }

  @Test
  @DisplayName("taxState: resolved with the chosen tax and its candidates; asked once per rate")
  void taxStateResolvesAndCaches() throws Exception {
    Tax t21 = tax("T21", "IVA 21%", "21");
    lookups.taxByRate.put("21", new TaxAnswer(true, t21, List.of(t21)));
    java.util.Map<String, TaxAnswer> cache = new java.util.HashMap<>();

    JSONObject first = InboxLineMatcher.taxState(lookups, cache, d("21.00"), LOCATION, DATE);
    InboxLineMatcher.taxState(lookups, cache, d("21"), LOCATION, DATE);

    assertEquals("resolved", first.getString(STATE));
    assertEquals("T21", first.getString("id"));
    assertEquals(21.0, first.getDouble("rate"), 0.0);
    assertEquals(1, first.getJSONArray("candidates").length());
    assertEquals(List.of(LOCATION + "|21"), lookups.taxAsks, "21.00 and 21 are the same rate");
  }

  @Test
  @DisplayName("taxState: no chosen tax is no_tax_at_rate with its candidates; an unanswered one is unknown")
  void taxStateOtherStates() throws Exception {
    lookups.taxByRate.put("33", new TaxAnswer(true, null, List.of(tax("T4", "IVA 4%", "4"))));
    lookups.taxByRate.put("44", new TaxAnswer(false, null, List.of()));
    java.util.Map<String, TaxAnswer> cache = new java.util.HashMap<>();

    JSONObject none = InboxLineMatcher.taxState(lookups, cache, d("33"), LOCATION, DATE);
    JSONObject unknown = InboxLineMatcher.taxState(lookups, cache, d("44"), LOCATION, DATE);

    assertEquals("no_tax_at_rate", none.getString(STATE));
    assertEquals("T4", none.getJSONArray("candidates").getJSONObject(0).getString("id"));
    assertEquals("unknown", unknown.getString(STATE));
  }

  @Test
  @DisplayName("taxState: a null rate is asked as no rate and the date is passed through")
  void taxStateWithoutARate() throws Exception {
    InboxLineMatcher.taxState(lookups, new java.util.HashMap<>(), null, LOCATION, null);

    assertEquals(List.of(LOCATION + "|"), lookups.taxAsks);
    assertNull(lookups.taxDates.get(0));
  }

  // ---------------------------------------------------------------- historyMatch and number guard (ETP-6364)

  @Test
  @DisplayName("ETP-6364: only a history link through a near text says historyMatch; exact, suggested, doubtful and typo links do not")
  void historyMatchIsOnlyForNearHistory() throws Exception {
    assertFalse(productWithNear("Cerveza", List.of(), scored("C1", "Cerveza", "100", "100"))
        .has("historyMatch"));
    JSONObject suggested = productWithNear("Cerveza rubia 33", List.of(),
        scored("C2", "Cerveza rubia", "100", "72.5"));
    assertEquals("linked", suggested.getString(STATE));
    assertFalse(suggested.has("historyMatch"));
    JSONObject doubtful = productWithNear("Cerveza rubia 33 cl", List.of(),
        scored("C3", "Cerveza", "100", "60"));
    assertEquals("ambiguous", doubtful.getString(STATE));
    assertFalse(doubtful.has("historyMatch"));
    JSONObject typo = productWithNear("Cervzea", List.of(), scored("C4", "Cerveza", "40.0", "40.0"));
    assertFalse(typo.has("historyMatch"));
    // several near products are a choice, not a link: no historyMatch there either
    JSONObject choice = productWithNear("Servicio (30 días)",
        List.of(new HistoryProduct("P1", "Uno", 1), new HistoryProduct("P2", "Dos", 1)));
    assertEquals("ambiguous", choice.getString(STATE));
    assertFalse(choice.has("historyMatch"));
  }

  @Test
  @DisplayName("ETP-6364 CP-9/CP-10: a 70 % candidate with other numbers is not preselected: ambiguous, listed, no id")
  void anIncompatibleSuggestionIsNotPreselected() throws Exception {
    String[][] pairs = { { "Archivadores A7", "Archivadores A4" },
        { "Portaminas 0,5 mm", "Portaminas 0,7 mm" }, { "Notas 74 x 76", "Notas 76 x 76" } };
    for (String[] pair : pairs) {
      JSONObject product = productWithNear(pair[0], List.of(), scored("P1", pair[1], "100", "85"));
      assertEquals("ambiguous", product.getString(STATE), pair[0]);
      assertTrue(product.isNull("id"), pair[0]);
      assertFalse(product.has("matchedBy"), pair[0]);
      JSONArray candidates = product.getJSONArray("candidates");
      assertEquals(1, candidates.length(), pair[0]);
      assertEquals("P1", candidates.getJSONObject(0).getString("id"));
      assertEquals(pair[1], candidates.getJSONObject(0).getString("name"));
    }
  }

  @Test
  @DisplayName("ETP-6364 CP-9/CP-10: compatible numbers keep the preselection (same numbers, a number on one side only)")
  void aCompatibleSuggestionIsStillPreselected() throws Exception {
    String[][] pairs = { { "Archivadores A4", "Archivadores A4 lomo ancho" },
        { "Cerveza pack 12", "Cerveza" }, { "Notas 76 x 76", "Notas adhesivas 76 x 76" } };
    for (String[] pair : pairs) {
      JSONObject product = productWithNear(pair[0], List.of(), scored("P1", pair[1], "100", "85"));
      assertEquals("linked", product.getString(STATE), pair[0]);
      assertEquals("P1", product.getString("id"), pair[0]);
    }
  }

  @Test
  @DisplayName("ETP-6364 CP-9/CP-10: the guard does not touch an exact name or an identical history")
  void theGuardLeavesExactAndHistoryAlone() throws Exception {
    JSONObject exact = productWithNear("Archivadores A7", List.of(),
        scored("P1", "Archivadores A7", "100", "100"), scored("P2", "Archivadores A4", "90", "90"));
    assertEquals("exact", exact.getString("matchedBy"));
    assertEquals("P1", exact.getString("id"));
    lookups.products = List.<List<Candidate>>of(List.of(scored("P2", "Archivadores A4", "90", "90")));
    lookups.history = Optional.of(List.of(List.of(new HistoryProduct("H1", "Archivadores A4", 3))));
    JSONObject history = matcher.review(items("Archivadores A7"), SUPPLIER, LOCATION, DATE)
        .getJSONObject(0).getJSONObject(PRODUCT);
    assertEquals("history", history.getString("matchedBy"));
    assertEquals("H1", history.getString("id"));
  }
}
