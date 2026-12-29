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

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The normal form of a company name the inbox compares vendors by (ETP-6361): lower case, no accents,
 * no punctuation, single spaces, no legal-form suffix.
 *
 * @covers com.etendoerp.go.schemaforge.ocr.VendorNameNormalizer
 */
class VendorNameNormalizerTest {

  @Test
  @DisplayName("legal suffixes are removed, dotted or not, in any case, one or several")
  void legalSuffixesAreRemoved() {
    for (String name : new String[] { "Acme S.L.", "ACME SL", "acme, s.l.u.", "Acme S.A.", "Acme SAU",
        "Acme Lda", "Acme Ltd.", "Acme Inc", "Acme GmbH", "Acme S.R.L.", "Acme SPA", "Acme B.V.",
        "Acme LLC", "Acme S.L. S.A." }) {
      assertEquals("acme", VendorNameNormalizer.normalize(name), name);
    }
  }

  @Test
  @DisplayName("accents and the n-tilde are folded, punctuation and repeated spaces collapse")
  void accentsAndPunctuationAreFolded() {
    assertEquals("penalver hermanos", VendorNameNormalizer.normalize("  PEÑALVER  Hermanos, S.A. "));
    assertEquals("logistica iberica", VendorNameNormalizer.normalize("Logística-Ibérica"));
    assertEquals("muller sohne", VendorNameNormalizer.normalize("Müller & Söhne GmbH"));
    assertEquals("foo bar baz", VendorNameNormalizer.normalize("Foo_Bar-Baz Ltd."));
  }

  @Test
  @DisplayName("a suffix is only removed as a whole word and never from the first position")
  void aSuffixIsAWholeWordAndNeverTheFirst() {
    assertEquals("spa resort norte", VendorNameNormalizer.normalize("Spa Resort Norte S.L."));
    assertEquals("salinas", VendorNameNormalizer.normalize("Salinas"));
    assertEquals("ingenieria", VendorNameNormalizer.normalize("Ingeniería Inc"));
    assertEquals("sl", VendorNameNormalizer.normalize("S.L."));
  }

  @Test
  @DisplayName("blank, null and punctuation-only names normalize to the empty text")
  void blankIsEmpty() {
    assertEquals("", VendorNameNormalizer.normalize(null));
    assertEquals("", VendorNameNormalizer.normalize("   "));
    assertEquals("", VendorNameNormalizer.normalize("-.,;"));
  }

  @Test
  @DisplayName("a name inside a longer one stays a different normal form: contained is not equal")
  void containedIsNotEqual() {
    assertFalse(VendorNameNormalizer.normalize("Acme").equals(VendorNameNormalizer.normalize(
        "Acme Logistics S.L.")));
  }

  @Test
  @DisplayName("the accent lists are paired one to one")
  void theAccentListsArePaired() {
    assertEquals(VendorNameNormalizer.ACCENTED.length(), VendorNameNormalizer.FOLDED.length());
  }

  @Test
  @DisplayName("the SQL twin names every suffix, binds nothing and has no colon (Hibernate would read it as a parameter)")
  void theSqlTwinIsSafeForANativeQuery() {
    String sql = VendorNameNormalizer.sqlExpression("bp.name");

    for (String suffix : VendorNameNormalizer.LEGAL_SUFFIXES) {
      assertTrue(sql.contains(suffix), suffix);
    }
    assertTrue(sql.contains("bp.name"));
    assertFalse(sql.contains(":"));
  }
}
