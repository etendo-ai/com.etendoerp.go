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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.etendoerp.go.schemaforge.ocr.OcrLookups.Candidate;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.Party;

/**
 * What a confirmation asks again, right before it creates a vendor or a product (ETP-6843): which
 * records exist already for what the document calls new, by exact rules only, and the keys that
 * serialize two confirmations of the same supplier.
 *
 * @covers com.etendoerp.go.schemaforge.ocr.InboxExistingRecords
 */
class InboxExistingRecordsTest {

  private static final String CIF = "B81639719";
  private static final Party ACME = new Party("V1", "Acme S.L.");

  private final InboxFakeLookups lookups = new InboxFakeLookups();

  // ── vendors by tax id ───────────────────────────────────────────────────────────────────────

  @Test
  @DisplayName("a tax id written with prefix, dashes, dots and spaces is looked up cleaned")
  void taxIdIsLookedUpCleaned() {
    lookups.byTaxId.put("ESB81639719", List.of(ACME));

    List<Party> found = InboxExistingRecords.vendors(lookups, "Whatever", " es-b.816 397-19 ");

    assertEquals(List.of(ACME), found);
    assertEquals(List.of("ESB81639719"), lookups.taxIdSearches);
    assertTrue(lookups.nameSearches.isEmpty(), "a usable tax id never falls back to the name");
  }

  @Test
  @DisplayName("several vendors with the tax id are all returned: nobody picks one for the person")
  void severalVendorsOfOneTaxIdAreAllReturned() {
    Party twin = new Party("V2", "Acme Twin S.L.");
    lookups.byTaxId.put(CIF, List.of(ACME, twin));

    assertEquals(List.of(ACME, twin), InboxExistingRecords.vendors(lookups, "Acme", CIF));
  }

  @Test
  @DisplayName("a tax id nobody holds finds nothing and does not search by name")
  void unknownTaxIdFindsNothing() {
    lookups.byName = List.of(ACME);

    assertTrue(InboxExistingRecords.vendors(lookups, "Acme S.L.", CIF).isEmpty());
    assertTrue(lookups.nameSearches.isEmpty());
  }

  // ── vendors by name, when the document has no usable tax id ─────────────────────────────────

  @Test
  @DisplayName("without a tax id a single vendor with the exact normalized name is the match")
  void uniqueExactNameLinks() {
    lookups.byName = List.of(new Party("V1", "  ACME s.l. "), new Party("V9", "Acme S.L. Madrid"));

    List<Party> found = InboxExistingRecords.vendors(lookups, "acme S.L.", "");

    assertEquals(1, found.size());
    assertEquals("V1", found.get(0).id());
  }

  @Test
  @DisplayName("two vendors of the same exact name answer none: nothing says which one is meant")
  void twoVendorsOfTheSameNameAnswerNone() {
    lookups.byName = List.of(new Party("V1", "Acme S.L."), new Party("V2", "ACME S.L."));

    assertTrue(InboxExistingRecords.vendors(lookups, "Acme S.L.", "").isEmpty());
  }

  @Test
  @DisplayName("a merely similar name is never a match")
  void similarNameIsNotAMatch() {
    lookups.byName = List.of(new Party("V9", "Acme S.L. Madrid"));

    assertTrue(InboxExistingRecords.vendors(lookups, "Acme S.L.", "").isEmpty());
  }

  @Test
  @DisplayName("a short, unusable tax id that conflicts with the stored one is not a match")
  void conflictingTaxIdPreventsTheNameMatch() {
    lookups.byName = List.of(ACME);
    lookups.storedTaxIds.put("V1", CIF);

    assertTrue(InboxExistingRecords.vendors(lookups, "Acme S.L.", "12").isEmpty());
  }

  @Test
  @DisplayName("a blank tax id never conflicts with a stored one")
  void blankTaxIdDoesNotConflict() {
    lookups.byName = List.of(ACME);
    lookups.storedTaxIds.put("V1", CIF);

    assertEquals(List.of(ACME), InboxExistingRecords.vendors(lookups, "Acme S.L.", ""));
  }

  @Test
  @DisplayName("a document with neither tax id nor name identifies nobody")
  void nothingToIdentifyFindsNothing() {
    lookups.byName = List.of(ACME);

    assertTrue(InboxExistingRecords.vendors(lookups, "  ", null).isEmpty());
    assertTrue(lookups.nameSearches.isEmpty());
  }

  // ── the key that serializes two confirmations ───────────────────────────────────────────────

  @Test
  @DisplayName("every spelling of the same tax id gives the same vendor key")
  void spellingsOfOneTaxIdShareTheKey() {
    String bare = InboxExistingRecords.vendorKey("Acme", CIF);

    assertEquals("tax:" + CIF, bare);
    assertEquals(bare, InboxExistingRecords.vendorKey("Other name", "ES-B-816.397 19"));
    assertEquals(bare, InboxExistingRecords.vendorKey("", "esb81639719"));
  }

  @Test
  @DisplayName("without a usable tax id the key is the normalized name, else empty")
  void keyFallsBackToTheNameThenToNothing() {
    assertEquals("name:acme s.l.", InboxExistingRecords.vendorKey("  ACME S.L. ", ""));
    assertEquals("name:acme s.l.", InboxExistingRecords.vendorKey("Acme S.L.", "12"));
    assertEquals("", InboxExistingRecords.vendorKey("", ""));
    assertEquals("", InboxExistingRecords.vendorKey(null, null));
  }

  @Test
  @DisplayName("different suppliers never share a key")
  void differentSuppliersHaveDifferentKeys() {
    assertNotEquals(InboxExistingRecords.vendorKey("A", CIF),
        InboxExistingRecords.vendorKey("A", "B81639720"));
  }

  @Test
  @DisplayName("the product key ignores case, accents and edge spaces, never the letters")
  void productKeyIsTheNormalForm() {
    assertEquals(InboxExistingRecords.productKey("Tornillo Métrico"),
        InboxExistingRecords.productKey("  TORNILLO METRICO "));
    assertNotEquals(InboxExistingRecords.productKey("Tornillo"),
        InboxExistingRecords.productKey("Tornillos"));
    assertEquals("", InboxExistingRecords.productKey("   "));
    assertEquals("", InboxExistingRecords.productKey(null));
  }

  // ── products by exact name ──────────────────────────────────────────────────────────────────

  @Test
  @DisplayName("only candidates whose normalized name equals the wanted one count, once each")
  void productsNamedKeepsOnlyExactNames() {
    lookups.products = List.of(List.of(
        new Candidate("P1", "Tornillo métrico", "0.99"),
        new Candidate("P1", "Tornillo métrico", "0.99"),
        new Candidate("P2", "TORNILLO METRICO ", "0.95"),
        new Candidate("P3", "Tornillo métrico M8", "0.80"),
        new Candidate(null, "Tornillo metrico", "0.70")));

    List<Party> found = InboxExistingRecords.productsNamed(lookups, "tornillo metrico");

    assertEquals(List.of("P1", "P2"), found.stream().map(Party::id).toList());
    assertEquals(List.of(InboxProductRanking.SEARCH_CANDIDATES), lookups.productLimits);
  }

  @Test
  @DisplayName("a blank name searches nothing; an empty answer finds nothing")
  void blankNameOrNoAnswerFindsNothing() {
    assertTrue(InboxExistingRecords.productsNamed(lookups, "  ").isEmpty());
    assertTrue(lookups.productAsks.isEmpty());

    lookups.products = List.of();
    assertTrue(InboxExistingRecords.productsNamed(lookups, "Tornillo").isEmpty());
  }
}
