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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.etendoerp.go.schemaforge.ocr.OcrLookups.Party;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.ScoredParty;

/**
 * How the inbox finds the vendor of a document with nobody to ask: by tax id (with or without its
 * VAT prefix) first, then by an exact name that no tax id contradicts, then (ETP-6361) by whole-name
 * similarity: the best candidate from 70 % is linked with up to three candidates, below that the
 * vendor is new. The similarity itself is the database's; the fake lookups script it.
 *
 * @covers com.etendoerp.go.schemaforge.ocr.InboxVendorMatcher
 */
class InboxVendorMatcherTest {

  private static final String STATE = "state";
  private static final String MATCHED_BY = "matchedBy";
  private static final String CANDIDATES = "candidates";
  private static final String TAX_ID = "B81639719";
  private static final Party ACME = new Party("V1", "Acme S.L.");
  private static final Party ACME_TWIN = new Party("V2", "Acme S.L.");

  private InboxFakeLookups lookups;
  private InboxVendorMatcher matcher;

  @BeforeEach
  void setUp() {
    lookups = new InboxFakeLookups();
    matcher = new InboxVendorMatcher(lookups);
  }

  // ---------------------------------------------------------------- by tax id

  @Test
  @DisplayName("one vendor with the tax id is the match, linked by tax id, without asking by name")
  void oneVendorByTaxIdIsLinked() throws Exception {
    lookups.byTaxId.put(TAX_ID, List.of(ACME));

    JSONObject vendor = matcher.match("Another Name", TAX_ID);

    assertEquals("linked", vendor.getString(STATE));
    assertEquals("taxId", vendor.getString(MATCHED_BY));
    assertEquals("V1", vendor.getString("id"));
    assertEquals("Acme S.L.", vendor.getString("name"));
    assertEquals(0, vendor.getJSONArray(CANDIDATES).length());
    assertTrue(lookups.nameSearches.isEmpty(), "the tax id settled it");
  }

  @Test
  @DisplayName("the id is searched cleaned (upper case, no separators), prefix included as read")
  void theTaxIdIsSearchedClean() throws Exception {
    lookups.byTaxId.put("ESB81639719", List.of(ACME));

    JSONObject vendor = matcher.match("Acme", " es-b.816 39719 ");

    assertEquals(List.of("ESB81639719"), lookups.taxIdSearches);
    assertEquals("V1", vendor.getString("id"));
  }

  @Test
  @DisplayName("two vendors with the same tax id are ambiguous, with both as candidates and their tax ids")
  void twoVendorsWithTheSameTaxIdAreAmbiguous() throws Exception {
    lookups.byTaxId.put(TAX_ID, List.of(ACME, new Party("V2", "Acme Logistics")));
    lookups.storedTaxIds.put("V1", TAX_ID);
    lookups.storedTaxIds.put("V2", "ES" + TAX_ID);

    JSONObject vendor = matcher.match("Acme", TAX_ID);

    assertEquals("ambiguous", vendor.getString(STATE));
    assertEquals("taxId", vendor.getString(MATCHED_BY));
    assertFalse(vendor.has("id"), "no vendor is chosen");
    JSONArray candidates = vendor.getJSONArray(CANDIDATES);
    assertEquals(2, candidates.length());
    assertEquals("V1", candidates.getJSONObject(0).getString("id"));
    assertEquals(TAX_ID, candidates.getJSONObject(0).getString("taxId"));
    assertEquals("ES" + TAX_ID, candidates.getJSONObject(1).getString("taxId"));
  }

  @Test
  @DisplayName("no more than ten candidates are kept")
  void candidatesAreCapped() throws Exception {
    List<Party> many = new ArrayList<>();
    for (int i = 0; i < 14; i++) {
      many.add(new Party("V" + i, "Vendor " + i));
    }
    lookups.byTaxId.put(TAX_ID, many);

    assertEquals(10, matcher.match("x", TAX_ID).getJSONArray(CANDIDATES).length());
  }

  @Test
  @DisplayName("a tax id shorter than five characters is not searched; the name decides")
  void aShortTaxIdIsNotSearched() throws Exception {
    lookups.byName = List.of(ACME);

    JSONObject vendor = matcher.match("Acme S.L.", "AB-1");

    assertTrue(lookups.taxIdSearches.isEmpty());
    assertEquals("linked", vendor.getString(STATE));
    assertEquals("name", vendor.getString(MATCHED_BY));
  }

  // ---------------------------------------------------------------- by name

  @Test
  @DisplayName("a tax id nobody holds falls back to the name: one exact vendor, no stored tax id, is linked")
  void exactNameWithoutAStoredTaxIdIsLinked() throws Exception {
    lookups.byName = List.of(ACME);

    JSONObject vendor = matcher.match("  ACME s.l.  ", TAX_ID);

    assertEquals(List.of(TAX_ID), lookups.taxIdSearches);
    assertEquals("linked", vendor.getString(STATE));
    assertEquals("name", vendor.getString(MATCHED_BY));
    assertEquals("V1", vendor.getString("id"));
  }

  @Test
  @DisplayName("the document without a tax id links an exact name whatever the vendor stores")
  void exactNameWithNoDocumentTaxIdIsLinked() throws Exception {
    lookups.byName = List.of(ACME);
    lookups.storedTaxIds.put("V1", TAX_ID);

    JSONObject vendor = matcher.match("Acme S.L.", "");

    assertEquals("linked", vendor.getString(STATE));
    assertTrue(lookups.taxIdSearches.isEmpty());
  }

  @Test
  @DisplayName("an exact name whose stored tax id is the document's own, spelled differently, is linked")
  void exactNameWithTheSameTaxIdIsLinked() throws Exception {
    lookups.byName = List.of(ACME);
    lookups.storedTaxIds.put("V1", "ES-" + TAX_ID);

    assertEquals("linked", matcher.match("Acme S.L.", TAX_ID).getString(STATE));
  }

  @Test
  @DisplayName("an exact name with a different tax id on each side is another company: ambiguous")
  void exactNameWithAConflictingTaxIdIsAmbiguous() throws Exception {
    lookups.byName = List.of(ACME);
    lookups.storedTaxIds.put("V1", "A28000727");

    JSONObject vendor = matcher.match("Acme S.L.", TAX_ID);

    assertEquals("ambiguous", vendor.getString(STATE));
    assertEquals("name", vendor.getString(MATCHED_BY));
    assertFalse(vendor.has("id"));
    assertEquals(1, vendor.getJSONArray(CANDIDATES).length());
    assertEquals("A28000727", vendor.getJSONArray(CANDIDATES).getJSONObject(0).getString("taxId"));
    assertTrue(vendor.getJSONArray(CANDIDATES).getJSONObject(0).has("probable"));
    assertFalse(vendor.getJSONArray(CANDIDATES).getJSONObject(0).getBoolean("probable"));
  }

  @Test
  @DisplayName("an exact name among other hits is still the only exact one: linked")
  void oneExactAmongSeveralHitsIsLinked() throws Exception {
    lookups.byName = List.of(new Party("V3", "Acme S.L. Logistics"), ACME);

    JSONObject vendor = matcher.match("Acme S.L.", "");

    assertEquals("linked", vendor.getString(STATE));
    assertEquals("V1", vendor.getString("id"));
  }

  @Test
  @DisplayName("a named vendor nobody knows is new, with no candidates")
  void aNamedUnknownVendorIsNew() throws Exception {
    JSONObject vendor = matcher.match("Brand New Ltd", TAX_ID);

    assertEquals("new", vendor.getString(STATE));
    assertEquals(0, vendor.getJSONArray(CANDIDATES).length());
    assertFalse(vendor.has("id"));
  }

  @Test
  @DisplayName("neither a name nor a tax id read: none, and nothing is searched by name")
  void nothingReadIsNone() throws Exception {
    for (String blank : new String[] { null, "", "   " }) {
      JSONObject vendor = matcher.match(blank, "");

      assertEquals("none", vendor.getString(STATE));
    }
    assertTrue(lookups.nameSearches.isEmpty());
  }

  @Test
  @DisplayName("a tax id with no name that nobody holds is none: there is nothing to create a vendor from")
  void aTaxIdAloneThatMatchesNothingIsNone() throws Exception {
    assertEquals("none", matcher.match("", TAX_ID).getString(STATE));
  }

  // ---------------------------------------------------------------- tax id spellings

  @Test
  @DisplayName("the stored tax id with a VAT prefix, spaces or lower case is the printed one: exact name linked")
  void storedTaxIdSpellingsAreTheSameCompany() throws Exception {
    for (String stored : new String[] { "es b81639719", "ES B-816 39719", "b81639719", "  eS-B81639719 " }) {
      lookups.byName = List.of(ACME);
      lookups.storedTaxIds.put("V1", stored);

      JSONObject vendor = matcher.match("Acme S.L.", "B 81639719");

      assertEquals("linked", vendor.getString(STATE), stored);
    }
  }

  @Test
  @DisplayName("a printed tax id with prefix, lower case and spaces finds the vendor stored under the cleaned id")
  void printedTaxIdSpellingsAreCleaned() throws Exception {
    lookups.byTaxId.put("ESB81639719", List.of(ACME));

    JSONObject vendor = matcher.match("", "es b 816-39719");

    assertEquals("linked", vendor.getString(STATE));
    assertEquals("taxId", vendor.getString(MATCHED_BY));
  }

  // ---------------------------------------------------------------- whole-name similarity (ETP-6361)

  private static ScoredParty scored(String id, String name, String similarity) {
    return new ScoredParty(new Party(id, name), new BigDecimal(similarity));
  }

  @Test
  @DisplayName("the best candidate from 70 % is linked by similarity, carrying its similarity and the candidates")
  void aBestCandidateFromSeventyIsLinkedBySimilarity() throws Exception {
    lookups.similar = List.of(scored("V1", "Acme Logistica", "85.71"),
        scored("V2", "Acme Logistics", "70"), scored("V3", "Acme Group", "55.5"));
    lookups.storedTaxIds.put("V1", "A28000727");

    JSONObject vendor = matcher.match("ACME Logistica S.L.", "");

    assertEquals("linked", vendor.getString(STATE));
    assertEquals("similarity", vendor.getString(MATCHED_BY));
    assertEquals("V1", vendor.getString("id"));
    assertEquals("Acme Logistica", vendor.getString("name"));
    assertEquals(85.71, vendor.getDouble("similarity"), 0.0);
    JSONArray candidates = vendor.getJSONArray(CANDIDATES);
    assertEquals(List.of("V1", "V2", "V3"), ids(candidates));
    assertTrue(candidates.getJSONObject(0).getBoolean("probable"));
    assertFalse(candidates.getJSONObject(1).getBoolean("probable"));
    assertEquals(85.71, candidates.getJSONObject(0).getDouble("similarity"), 0.0);
    assertEquals("A28000727", candidates.getJSONObject(0).getString("taxId"));
    assertEquals(List.of("ACME Logistica S.L.|50|10"), lookups.similarAsks);
  }

  @Test
  @DisplayName("band edges: 69.99 is new with no candidates; 70, 80 and 80.01 are linked by similarity")
  void theBandEdgesAreInclusiveAtSeventy() throws Exception {
    lookups.similar = List.of(scored("V1", "Acme Logistica", "69.99"));
    JSONObject below = matcher.match("Acme Logistics", "");
    assertEquals("new", below.getString(STATE));
    assertEquals(0, below.getJSONArray(CANDIDATES).length());
    assertFalse(below.has("id"));

    for (String edge : new String[] { "70", "70.00", "80", "80.01", "100" }) {
      lookups.similar = List.of(scored("V1", "Acme Logistica", edge));
      JSONObject vendor = matcher.match("Acme Logistics", "");
      assertEquals("linked", vendor.getString(STATE), edge);
      assertEquals("similarity", vendor.getString(MATCHED_BY), edge);
      assertEquals(new BigDecimal(edge).doubleValue(), vendor.getDouble("similarity"), 0.0, edge);
    }
  }

  @Test
  @DisplayName("a similarity of 69.996 rounds to 70.00 (float noise) and links; the value is two decimals")
  void similarityIsRoundedToTwoDecimals() throws Exception {
    lookups.similar = List.of(scored("V1", "Acme Logistica", "69.996"));

    JSONObject vendor = matcher.match("Acme Logistics", "");

    assertEquals("linked", vendor.getString(STATE));
    assertEquals(70.0, vendor.getDouble("similarity"), 0.0);
  }

  @Test
  @DisplayName("without a name nothing is searched by similarity: none; a name with no candidate is new")
  void similarityNeedsAName() throws Exception {
    assertEquals("none", matcher.match("", "").getString(STATE));
    assertTrue(lookups.similarAsks.isEmpty());

    assertEquals("new", matcher.match("Brand New Ltd", "").getString(STATE));
    assertEquals(1, lookups.similarAsks.size());
  }

  @Test
  @DisplayName("a candidate whose tax id is present on both sides and different is dropped, never linked")
  void aTaxIdConflictNeverLinks() throws Exception {
    lookups.similar = List.of(scored("W1", "Acme Logistica", "95"), scored("S1", "Acme Logistics", "72"));
    lookups.storedTaxIds.put("W1", "A28000727");

    JSONObject vendor = matcher.match("Acme Logistica", TAX_ID);

    assertEquals("S1", vendor.getString("id"));
    assertEquals(List.of("S1"), ids(vendor.getJSONArray(CANDIDATES)));
  }

  @Test
  @DisplayName("every candidate contradicting the tax id: new with no candidates, as when only weak names matched")
  void onlyConflictingCandidatesAreNew() throws Exception {
    lookups.similar = List.of(scored("W1", "Acme Logistica", "95"));
    lookups.storedTaxIds.put("W1", "A28000727");

    JSONObject vendor = matcher.match("Acme Logistica", TAX_ID);

    assertEquals("new", vendor.getString(STATE));
    assertEquals(0, vendor.getJSONArray(CANDIDATES).length());
  }

  @Test
  @DisplayName("a missing tax id on either side is no conflict: the candidate links")
  void aMissingTaxIdIsNoConflict() throws Exception {
    lookups.similar = List.of(scored("V1", "Acme Logistica", "90"));
    assertEquals("linked", matcher.match("Acme Logistica", TAX_ID).getString(STATE));

    lookups.storedTaxIds.put("V1", "A28000727");
    assertEquals("linked", matcher.match("Acme Logistica", "").getString(STATE));
  }

  @Test
  @DisplayName("a tie is deterministic: similarity descending, then name, then id; the first is linked and probable")
  void tiesAreDeterministic() throws Exception {
    lookups.similar = List.of(scored("V9", "Zeta Logistica", "80"), scored("V2", "acme logistica", "80"),
        scored("V1", "Acme Logistica", "80"), scored("V3", "Beta Logistica", "81"));

    JSONObject vendor = matcher.match("Logistica", "");

    assertEquals("V3", vendor.getString("id"));
    assertEquals(List.of("V3", "V1", "V2"), ids(vendor.getJSONArray(CANDIDATES)));

    lookups.similar = List.of(scored("V2", "Acme", "80"), scored("V1", "Acme", "80"));
    assertEquals(List.of("V1", "V2"), ids(matcher.match("Acme x", "").getJSONArray(CANDIDATES)));
  }

  @Test
  @DisplayName("at most three candidates are kept")
  void threeCandidatesAreKept() throws Exception {
    List<ScoredParty> rows = new ArrayList<>();
    for (int i = 0; i < 6; i++) {
      rows.add(scored("V" + i, "Acme " + i, String.valueOf(90 - i)));
    }
    lookups.similar = rows;

    assertEquals(List.of("V0", "V1", "V2"), ids(matcher.match("Acme", "").getJSONArray(CANDIDATES)));
  }

  @Test
  @DisplayName("two vendors with the exact name are not ambiguous: linked by similarity, the first by name is chosen")
  void twoExactNamesLinkTheFirst() throws Exception {
    lookups.byName = List.of(ACME_TWIN, ACME);
    lookups.similar = List.of(scored("V2", "Acme S.L.", "100"), scored("V1", "Acme S.L.", "100"));

    JSONObject vendor = matcher.match("Acme S.L.", "");

    assertEquals("linked", vendor.getString(STATE));
    assertEquals("similarity", vendor.getString(MATCHED_BY));
    assertEquals("V1", vendor.getString("id"));
    assertEquals(List.of("V1", "V2"), ids(vendor.getJSONArray(CANDIDATES)));
  }

  @Test
  @DisplayName("a name that merely contains the text never links by name: with no similar candidate it is new")
  void aContainsHitWithoutSimilarityIsNew() throws Exception {
    lookups.byName = List.of(new Party("V3", "Acme S.L. Logistics"));

    JSONObject vendor = matcher.match("Acme", "");

    assertEquals("new", vendor.getString(STATE));
    assertFalse(vendor.has("id"));
  }

  @Test
  @DisplayName("the tax id decides before any similarity: one hit links by tax id, several stay ambiguous")
  void theTaxIdRuleKeepsPrecedence() throws Exception {
    lookups.similar = List.of(scored("V9", "Other Name", "99"));
    lookups.byTaxId.put(TAX_ID, List.of(ACME));
    assertEquals("taxId", matcher.match("Other Name", TAX_ID).getString(MATCHED_BY));

    lookups.byTaxId.put(TAX_ID, List.of(ACME, ACME_TWIN));
    assertEquals("ambiguous", matcher.match("Other Name", TAX_ID).getString(STATE));
    assertTrue(lookups.similarAsks.isEmpty());
  }

  @Test
  @DisplayName("the unique exact name keeps linking by name, without a similarity")
  void theUniqueExactNameStillLinksByName() throws Exception {
    lookups.byName = List.of(ACME);
    lookups.similar = List.of(scored("V9", "Acme S.L. Logistics", "95"));

    JSONObject vendor = matcher.match("Acme S.L.", "");

    assertEquals("name", vendor.getString(MATCHED_BY));
    assertFalse(vendor.has("similarity"));
    assertTrue(lookups.similarAsks.isEmpty());
  }

  private static List<String> ids(JSONArray candidates) throws Exception {
    List<String> out = new ArrayList<>();
    for (int i = 0; i < candidates.length(); i++) {
      out.add(candidates.getJSONObject(i).getString("id"));
    }
    return out;
  }
}
