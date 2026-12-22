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

package com.etendoerp.go.schemaforge.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The suggested tax id key of a vendor the invoice inbox creates: Spanish and unknown countries get
 * the NIF key unless the tax id carries another EU VAT prefix, other EU countries the community key,
 * the rest of the world the foreign one. Considered for reuse: {@code AddressLineSplitterTest} and the
 * other util tests are about other classes; nothing covered this one.
 *
 * @covers com.etendoerp.go.schemaforge.util.TaxIdKeySuggester
 */
class TaxIdKeySuggesterTest {

  @Test
  @DisplayName("no country, or Spain, with a Spanish tax id is the NIF key")
  void aSpanishOrUnknownCountryIsTheNifKey() {
    assertEquals("1", TaxIdKeySuggester.suggest(null, false, "B81639719"));
    assertEquals("1", TaxIdKeySuggester.suggest("", false, "B81639719"));
    assertEquals("1", TaxIdKeySuggester.suggest("  ", true, "B81639719"), "a blank country ignores the EU flag");
    assertEquals("1", TaxIdKeySuggester.suggest("ES", true, "B81639719"));
    assertEquals("1", TaxIdKeySuggester.suggest("es", true, null), "case is ignored, no tax id");
    assertEquals("1", TaxIdKeySuggester.suggest("ES", true, ""));
  }

  @Test
  @DisplayName("Spain or no country with another EU VAT prefix on the tax id is the community key")
  void anEuVatPrefixUnderSpainIsTheCommunityKey() {
    assertEquals("2", TaxIdKeySuggester.suggest("ES", true, "DE 811128135"));
    assertEquals("2", TaxIdKeySuggester.suggest("", false, "FR64443061841"));
    assertEquals("2", TaxIdKeySuggester.suggest(null, false, "fr 64 443.061.841"), "case and separators are cleaned");
    assertEquals("2", TaxIdKeySuggester.suggest("ES", true, "EL123"), "Greece's VAT prefix is EL");
    assertEquals("2", TaxIdKeySuggester.suggest("ES", true, "GR123"), "GR is accepted too");
    assertEquals("2", TaxIdKeySuggester.suggest("ES", true, "PT501964843"));
  }

  @Test
  @DisplayName("a prefix of two characters or fewer, or a Spanish prefix, is not a foreign VAT id")
  void aShortOrSpanishPrefixIsNotAVatId() {
    assertEquals("1", TaxIdKeySuggester.suggest("ES", true, "DE"));
    assertEquals("1", TaxIdKeySuggester.suggest("ES", true, "D"));
    assertEquals("1", TaxIdKeySuggester.suggest("ES", true, "ESB81639719"));
    assertEquals("1", TaxIdKeySuggester.suggest("ES", true, "XX123456"), "a prefix that is no EU country");
    assertEquals("1", TaxIdKeySuggester.suggest("ES", true, "US123456"));
  }

  @Test
  @DisplayName("another EU country is the community key, any other country the foreign one")
  void theCountryDecidesOutsideSpain() {
    assertEquals("2", TaxIdKeySuggester.suggest("FR", true, "whatever"));
    assertEquals("2", TaxIdKeySuggester.suggest("GR", true, null), "the Greece flag");
    assertEquals("2", TaxIdKeySuggester.suggest("DE", true, "B81639719"), "the country wins over a Spanish-looking id");
    assertEquals("4", TaxIdKeySuggester.suggest("AR", false, "30-71564823-3"));
    assertEquals("4", TaxIdKeySuggester.suggest("US", false, "DE811128135"), "a prefix only matters without a country");
  }

  @Test
  @DisplayName("only the keys 1 to 7 are valid")
  void onlyOneToSevenAreValid() {
    for (String key : new String[] { "1", "2", "3", "4", "5", "6", "7" }) {
      assertTrue(TaxIdKeySuggester.isValid(key), key);
    }
    for (String key : new String[] { null, "", "0", "8", "9", "12", "x", " 1", "1 " }) {
      assertFalse(TaxIdKeySuggester.isValid(key), String.valueOf(key));
    }
  }
}
