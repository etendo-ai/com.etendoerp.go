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

package com.etendoerp.go.schemaforge;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mockStatic;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import com.etendoerp.go.common.GoAccountResolver;
import com.etendoerp.go.featureflags.GoFeatureFlags;
import com.etendoerp.go.schemaforge.InvoiceInboxConfirmSeeds.CountryRow;

/**
 * What a NEW vendor is created with when an inbox document is confirmed: the vendor body (flag off
 * and on), whether there is a usable address, the country (blank is Spain, aliases, ISO, translated
 * names, never a guess) and the address body. The mapping is pinned by the backend-only fixture
 * {@code invoice-inbox-vendor-seed.json}.
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxConfirmSeeds
 */
class InvoiceInboxConfirmSeedsTest {

  private static final String FIXTURE = "/com/etendoerp/go/schemaforge/invoice-inbox-vendor-seed.json";

  private static JSONObject fixture() throws Exception {
    try (InputStream in = InvoiceInboxConfirmSeedsTest.class.getResourceAsStream(FIXTURE)) {
      assertNotNull(in, "the fixture " + FIXTURE + " is on the test classpath");
      return new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  /** Same keys and values, whatever the key order. */
  private static void assertSameJson(JSONObject expected, JSONObject actual, String message)
      throws Exception {
    assertEquals(expected.length(), actual.length(), message + " keys: " + actual);
    java.util.Iterator<?> keys = expected.keys();
    while (keys.hasNext()) {
      String key = (String) keys.next();
      assertTrue(actual.has(key), message + " has " + key);
      assertEquals(expected.get(key), actual.get(key), message + " " + key);
    }
  }

  private static List<CountryRow> countries(JSONArray array) throws Exception {
    List<CountryRow> rows = new ArrayList<>();
    for (int i = 0; i < array.length(); i++) {
      JSONObject c = array.getJSONObject(i);
      rows.add(new CountryRow(c.getString("id"), c.getString("iso"), c.getString("name")));
    }
    return rows;
  }

  private static List<CountryRow> spainAndFrance() {
    return List.of(new CountryRow("C_ES", "ES", "Spain"), new CountryRow("C_ES", "ES", "Espa\u00f1a"),
        new CountryRow("C_FR", "FR", "France"), new CountryRow("C_FR", "FR", "Francia"));
  }

  @Test
  @DisplayName("every case of the shared fixture gives the same vendor, address and country "
      + "(fixture predates ETP-5806's structured-address-for-sepa: pinned with the flag off)")
  void everyCaseOfTheFixture() throws Exception {
    JSONObject fixture = fixture();
    List<CountryRow> countries = countries(fixture.getJSONArray("countries"));
    JSONArray cases = fixture.getJSONArray("cases");
    assertTrue(cases.length() >= 5);

    try (MockedStatic<GoAccountResolver> accounts = mockStatic(GoAccountResolver.class);
        MockedStatic<GoFeatureFlags> flags = stubStructuredAddressFlag(false)) {
      accounts.when(GoAccountResolver::currentAccountEmail).thenReturn("acme@example.com");

      for (int i = 0; i < cases.length(); i++) {
        JSONObject c = cases.getJSONObject(i);
        String name = c.getString("name");
        JSONObject extracted = c.getJSONObject("extracted");
        String categoryId = c.isNull("categoryId") ? null : c.getString("categoryId");

        assertSameJson(c.getJSONObject("vendor"),
            InvoiceInboxConfirmSeeds.vendorBody(extracted, c.getBoolean("categoryType"),
                categoryId), name + " vendor");
        assertEquals(c.getBoolean("usableAddress"),
            InvoiceInboxConfirmSeeds.hasUsableAddress(extracted), name + " usable");
        if (!c.has("countryId")) {
          continue;
        }
        String countryId = InvoiceInboxConfirmSeeds.countryId(extracted.optString("country", ""),
            countries);
        assertEquals(c.isNull("countryId") ? null : c.getString("countryId"), countryId,
            name + " country");
        if (c.has("address")) {
          assertSameJson(c.getJSONObject("address"),
              InvoiceInboxConfirmSeeds.addressBody(extracted, countryId), name + " address");
        }
      }
    }
  }

  @Test
  @DisplayName("flag off sends vendor=true and the category, flag on only the category; never customer")
  void theVendorFlag() throws Exception {
    JSONObject extracted = new JSONObject().put("name", "  Acme  ");

    JSONObject off = InvoiceInboxConfirmSeeds.vendorBody(extracted, false, "CAT");
    JSONObject on = InvoiceInboxConfirmSeeds.vendorBody(extracted, true, "CAT");

    assertEquals("Acme", off.getString("name"));
    assertTrue(off.getBoolean("vendor"));
    assertEquals("CAT", off.getString("businessPartnerCategory"));
    assertFalse(on.has("vendor"));
    assertEquals("CAT", on.getString("businessPartnerCategory"));
    assertFalse(off.has("customer"));
    assertFalse(on.has("customer"));
  }

  @Test
  @DisplayName("only the data the document prints is sent; a non-string value is read as nothing")
  void onlyPresentValuesAreSent() throws Exception {
    JSONObject extracted = new JSONObject().put("name", "Acme").put("taxId", " ")
        .put("email", "a@b.c").put("phone", 12345);

    JSONObject body = InvoiceInboxConfirmSeeds.vendorBody(extracted, true, null);

    assertEquals("a@b.c", body.getString("etgoEmail"));
    assertFalse(body.has("taxID"));
    assertFalse(body.has("etgoPhone"));
    assertFalse(body.has("businessPartnerCategory"));
    assertEquals("", InvoiceInboxConfirmSeeds.vendorBody(null, true, null).getString("name"));
  }

  @Test
  @DisplayName("an address is usable when the document prints any of its parts")
  void usableAddress() throws Exception {
    assertTrue(InvoiceInboxConfirmSeeds.hasUsableAddress(new JSONObject().put("address", "Calle 1")));
    assertTrue(InvoiceInboxConfirmSeeds.hasUsableAddress(new JSONObject().put("postalCode", "28001")));
    assertTrue(InvoiceInboxConfirmSeeds.hasUsableAddress(new JSONObject().put("city", "Madrid")));
    assertTrue(InvoiceInboxConfirmSeeds.hasUsableAddress(new JSONObject().put("country", "ES")));
    assertFalse(InvoiceInboxConfirmSeeds.hasUsableAddress(new JSONObject().put("city", "  ")));
    assertFalse(InvoiceInboxConfirmSeeds.hasUsableAddress(new JSONObject()));
    assertFalse(InvoiceInboxConfirmSeeds.hasUsableAddress(null));
  }

  @Test
  @DisplayName("a blank printed country is Spain; Spain and Espana are Spain whatever the list translates")
  void blankAndTheSpainAliasesAreSpain() {
    assertEquals("C_ES", InvoiceInboxConfirmSeeds.countryId("", spainAndFrance()));
    assertEquals("C_ES", InvoiceInboxConfirmSeeds.countryId(null, spainAndFrance()));
    assertEquals("C_ES", InvoiceInboxConfirmSeeds.countryId("  ", spainAndFrance()));
    assertEquals("C_ES", InvoiceInboxConfirmSeeds.countryId("Espa\u00f1a", spainAndFrance()));
    assertEquals("C_ES", InvoiceInboxConfirmSeeds.countryId("SPAIN", spainAndFrance()));
    // a list that only knows Spain by its Spanish name, an es_ES tenant, and the other way round
    List<CountryRow> onlyEspana = List.of(new CountryRow("C_ES", "ES", "Espa\u00f1a"));
    List<CountryRow> onlySpain = List.of(new CountryRow("C_ES", "ES", "Spain"));
    assertEquals("C_ES", InvoiceInboxConfirmSeeds.countryId("Spain", onlyEspana));
    assertEquals("C_ES", InvoiceInboxConfirmSeeds.countryId("Espa\u00f1a", onlySpain));
  }

  @Test
  @DisplayName("a printed country is matched by ISO code, name or translated name, accents and case ignored")
  void aPrintedCountryIsMatched() {
    assertEquals("C_FR", InvoiceInboxConfirmSeeds.countryId("fr", spainAndFrance()));
    assertEquals("C_FR", InvoiceInboxConfirmSeeds.countryId("FRANCE", spainAndFrance()));
    assertEquals("C_FR", InvoiceInboxConfirmSeeds.countryId("  francia ", spainAndFrance()));
  }

  @Test
  @DisplayName("ETP-6361: the explicit id:<c_country_id> marker of a listed (active) country is a printed country")
  void aCountryIdMarkerIsMatchedExactly() {
    List<CountryRow> list = List.of(new CountryRow("106", "ES", "Spain"),
        new CountryRow("105", "NL", "Netherlands"), new CountryRow("100", "US", "United States"));

    assertEquals("100", InvoiceInboxConfirmSeeds.countryId("id:100", list));
    assertEquals("105", InvoiceInboxConfirmSeeds.countryId("id:105", list));
    assertEquals("106", InvoiceInboxConfirmSeeds.countryId("id:106", list));
    assertEquals("105", InvoiceInboxConfirmSeeds.countryId("  id:105  ", list));
  }

  @Test
  @DisplayName("ETP-6361: a bare id, an unknown or inactive id marker, and malformed markers resolve to nothing")
  void aBareIdOrABadMarkerIsNeverACountry() {
    // the active list: 100 (US) is NOT in it, as an inactive country would not be
    List<CountryRow> list = List.of(new CountryRow("106", "ES", "Spain"),
        new CountryRow("105", "NL", "Netherlands"));

    assertNull(InvoiceInboxConfirmSeeds.countryId("106", list), "a bare number is not an id");
    assertNull(InvoiceInboxConfirmSeeds.countryId("100", list));
    assertNull(InvoiceInboxConfirmSeeds.countryId("28001", list));
    assertNull(InvoiceInboxConfirmSeeds.countryId("id:999", list));
    assertNull(InvoiceInboxConfirmSeeds.countryId("id:100", list), "inactive/absent country");
    assertNull(InvoiceInboxConfirmSeeds.countryId("id:", list));
    assertNull(InvoiceInboxConfirmSeeds.countryId("ID:106", list), "the marker is case-sensitive");
    assertNull(InvoiceInboxConfirmSeeds.countryId("id: 106", list));
    assertNull(InvoiceInboxConfirmSeeds.countryId("id:106 x", list));
    assertNull(InvoiceInboxConfirmSeeds.countryId("id:10", list), "no prefix matching");
    assertNull(InvoiceInboxConfirmSeeds.countryId("id:1060", list));
  }

  @Test
  @DisplayName("a printed country that matches nothing is never guessed, and no Spain means none")
  void anUnmatchedCountryIsNeverGuessed() {
    assertNull(InvoiceInboxConfirmSeeds.countryId("Norway", spainAndFrance()));
    assertNull(InvoiceInboxConfirmSeeds.countryId("", List.of(new CountryRow("C_FR", "FR", "France"))));
    assertNull(InvoiceInboxConfirmSeeds.countryId("Spain", List.of()));
  }


  // ---- ETP-6843 (CP-30): the name of the address

  @Test
  @DisplayName("ETP-6843 CP-30: the name is `city, address line 1`, each part only when printed, never starting with a dot")
  void theLocationNameIsTheCityAndTheLine() {
    assertEquals("Madrid, Calle Mayor 1", InvoiceInboxConfirmSeeds.locationName("Madrid", "Calle Mayor 1"));
    assertEquals("Madrid", InvoiceInboxConfirmSeeds.locationName("Madrid", ""));
    assertEquals("Madrid", InvoiceInboxConfirmSeeds.locationName(" Madrid ", null));
    assertEquals("Calle Mayor 1", InvoiceInboxConfirmSeeds.locationName("", "Calle Mayor 1"));
    assertEquals("Calle Mayor 1", InvoiceInboxConfirmSeeds.locationName(null, " Calle Mayor 1 "));
    assertEquals("", InvoiceInboxConfirmSeeds.locationName("", ""));
    assertEquals("", InvoiceInboxConfirmSeeds.locationName("  ", null));
    assertEquals("Madrid, Calle 1", InvoiceInboxConfirmSeeds.locationName(".Madrid", "Calle 1"),
        "a leading dot never reaches the name (the core trigger would double it)");
    assertEquals("Santa Cruz de Tenerife, Av. Anaga 3",
        InvoiceInboxConfirmSeeds.locationName("Santa Cruz de Tenerife", "Av. Anaga 3"),
        "a dot inside the name is kept");
  }

  @Test
  @DisplayName("ETP-6843 CP-30: the QA case keeps the whole printed line in the name (flag off)")
  void theQaCaseNameKeepsTheWholeLine() throws Exception {
    try (MockedStatic<GoAccountResolver> accounts = mockStatic(GoAccountResolver.class);
        MockedStatic<GoFeatureFlags> flags = stubStructuredAddressFlag(false)) {
      accounts.when(GoAccountResolver::currentAccountEmail).thenReturn("acme@example.com");

      JSONObject body = InvoiceInboxConfirmSeeds.addressBody(new JSONObject()
          .put("address", "Pol\u00edgono La Cerrada, parcela, 9").put("city", "Malia\u00f1o")
          .put("postalCode", "39600"), "C_ES");

      assertEquals("Malia\u00f1o, Pol\u00edgono La Cerrada, parcela, 9", body.getString("name"));
      assertEquals("Pol\u00edgono La Cerrada, parcela, 9", body.getString("addressLine1"));
    }
  }

  @Test
  @DisplayName("ETP-6843 CP-30: flag ON, the name is built from the line as it is saved (street, number, building name)")
  void theNameFollowsTheStructuredLine() throws Exception {
    try (MockedStatic<GoAccountResolver> accounts = mockStatic(GoAccountResolver.class);
        MockedStatic<GoFeatureFlags> flags = stubStructuredAddressFlag(true)) {
      accounts.when(GoAccountResolver::currentAccountEmail).thenReturn("acme@example.com");

      JSONObject split = InvoiceInboxConfirmSeeds.addressBody(new JSONObject()
          .put("address", "Calle Mayor 45").put("city", "Madrid"), "C_ES");
      JSONObject explicit = InvoiceInboxConfirmSeeds.addressBody(new JSONObject()
          .put("address", "Calle Mayor").put("buildingNumber", "7B").put("city", "Madrid"), "C_ES");
      JSONObject noCity = InvoiceInboxConfirmSeeds.addressBody(
          new JSONObject().put("address", "Calle Mayor 45"), "C_ES");
      JSONObject noLine = InvoiceInboxConfirmSeeds.addressBody(
          new JSONObject().put("city", "Oslo"), "C_NO");

      // the line as it is saved with the flag on: street and number composed by the address composer
      assertEquals("Madrid, Calle Mayor, 45", split.getString("name"));
      assertEquals("Madrid, Calle Mayor, 7B", explicit.getString("name"));
      assertEquals("Calle Mayor, 45", noCity.getString("name"));
      assertEquals("Oslo", noLine.getString("name"));
    }
  }

  @Test
  @DisplayName("ETP-6843 CP-30: nothing printed to name the address by, no name is sent (and never a dot)")
  void noNameWithoutCityAndLine() throws Exception {
    try (MockedStatic<GoAccountResolver> accounts = mockStatic(GoAccountResolver.class);
        MockedStatic<GoFeatureFlags> flags = stubStructuredAddressFlag(false)) {
      accounts.when(GoAccountResolver::currentAccountEmail).thenReturn("acme@example.com");

      JSONObject body = InvoiceInboxConfirmSeeds.addressBody(
          new JSONObject().put("postalCode", "28001"), "C_ES");

      assertFalse(body.has("name"));
    }
  }

  // ---- one-line values and the vendor-name fallback of the address name

  private static void assertNoControlCharacters(JSONObject body) throws Exception {
    java.util.Iterator<?> keys = body.keys();
    while (keys.hasNext()) {
      String key = (String) keys.next();
      String value = body.get(key).toString();
      assertTrue(value.codePoints().noneMatch(Character::isISOControl),
          key + " is one line: " + value.replace("\r", "\\r").replace("\n", "\\n").replace("\t", "\\t"));
    }
  }

  @Test
  @DisplayName("singleLine turns each run of control characters and the blanks around it into one space; plain blanks stay")
  void singleLineNormalizesControlRunsOnly() {
    assertEquals("a b", InvoiceInboxConfirmSeeds.singleLine("a\r\nb"));
    assertEquals("a b", InvoiceInboxConfirmSeeds.singleLine("a\nb"));
    assertEquals("a b", InvoiceInboxConfirmSeeds.singleLine("a\tb"));
    assertEquals("a b", InvoiceInboxConfirmSeeds.singleLine("a  \r\n \t\n  b"),
        "the blanks around a run go with it");
    assertEquals("a b c", InvoiceInboxConfirmSeeds.singleLine("\n a\r\nb\tc \r\n"));
    assertEquals("a   b", InvoiceInboxConfirmSeeds.singleLine("a   b"),
        "plain spaces without a control character are untouched");
    assertEquals("a  b", InvoiceInboxConfirmSeeds.singleLine("  a  b  "), "only trimmed");
    assertEquals("", InvoiceInboxConfirmSeeds.singleLine("\r\n\t"));
    assertEquals("", InvoiceInboxConfirmSeeds.singleLine(null));
  }

  @Test
  @DisplayName("flag OFF: line breaks and tabs in the address, city, postal code and address 2 never reach the body or the name")
  void controlCharactersAreNormalizedInTheFlatAddress() throws Exception {
    try (MockedStatic<GoAccountResolver> accounts = mockStatic(GoAccountResolver.class);
        MockedStatic<GoFeatureFlags> flags = stubStructuredAddressFlag(false)) {
      accounts.when(GoAccountResolver::currentAccountEmail).thenReturn("acme@example.com");

      JSONObject body = InvoiceInboxConfirmSeeds.addressBody(new JSONObject()
          .put("address", "Calle Mayor\r\n 12").put("address2", "Piso\n\n2\t").put("city", "San\r\nSebasti\u00e1n\n")
          .put("postalCode", "20\t001"), "C_ES");

      assertEquals("Calle Mayor 12", body.getString("addressLine1"));
      assertEquals("Piso 2", body.getString("addressLine2"));
      assertEquals("San Sebasti\u00e1n", body.getString("cityName"));
      assertEquals("20 001", body.getString("postalCode"));
      assertEquals("San Sebasti\u00e1n, Calle Mayor 12", body.getString("name"));
      assertNoControlCharacters(body);
    }
  }

  @Test
  @DisplayName("flag ON: the same one-line values feed the split and the composer, so street, number, building name and name are one line")
  void controlCharactersAreNormalizedInTheStructuredAddress() throws Exception {
    try (MockedStatic<GoAccountResolver> accounts = mockStatic(GoAccountResolver.class);
        MockedStatic<GoFeatureFlags> flags = stubStructuredAddressFlag(true)) {
      accounts.when(GoAccountResolver::currentAccountEmail).thenReturn("acme@example.com");

      JSONObject split = InvoiceInboxConfirmSeeds.addressBody(new JSONObject()
          .put("address", "Calle Mayor\r\n45").put("city", "Ma\r\ndrid\n").put("postalCode", "280\t01"), "C_ES");
      JSONObject explicit = InvoiceInboxConfirmSeeds.addressBody(new JSONObject()
          .put("address", "Calle\nMayor").put("buildingNumber", "7\t\r\nB").put("buildingName", "Piso\r\n 2")
          .put("city", "Madrid"), "C_ES");

      assertEquals("Calle Mayor", split.getString("streetName"));
      assertEquals("45", split.getString("buildingNumber"));
      assertEquals("Ma drid", split.getString("cityName"));
      assertEquals("280 01", split.getString("postalCode"));
      assertEquals("Ma drid, Calle Mayor, 45", split.getString("name"));
      assertEquals("Calle Mayor", explicit.getString("streetName"));
      assertEquals("7 B", explicit.getString("buildingNumber"));
      assertEquals("Piso 2", explicit.getString("buildingName"));
      assertTrue(explicit.getString("name").startsWith("Madrid, Calle Mayor"), explicit.getString("name"));
      assertNoControlCharacters(split);
      assertNoControlCharacters(explicit);
    }
  }

  @Test
  @DisplayName("the 60-character cap applies AFTER the normalization: breaks that make a line look long do not cut it, a really long one still does")
  void theCapIsAppliedToTheNormalizedName() {
    // raw "Madrid, " + 45 + 7 control/blank characters + 5 is 65; normalized it is 59
    String breaksOnly = "x".repeat(45) + "\r\n\r\n   \t" + "y".repeat(5);
    assertEquals("Madrid, " + "x".repeat(45) + " " + "y".repeat(5),
        InvoiceInboxConfirmSeeds.locationName("Madrid", breaksOnly));
    assertEquals(59, InvoiceInboxConfirmSeeds.locationName("Madrid", breaksOnly).length());

    // normalized it is 71 characters: the city stays, the line is cut to the 52 that are left
    String reallyLong = "x".repeat(40) + "\r\n" + "y".repeat(30);
    String name = InvoiceInboxConfirmSeeds.locationName("Madrid", reallyLong);
    assertEquals("Madrid, " + "x".repeat(40) + " " + "y".repeat(11), name);
    assertEquals(60, name.length());

    // breaks inside the city count the same way
    assertEquals("San Sebasti\u00e1n, Calle 1",
        InvoiceInboxConfirmSeeds.locationName("San\r\nSebasti\u00e1n", "Calle\t1"));
  }

  @Test
  @DisplayName("a new vendor with no usable address and city is named by the vendor's name, flag off and on")
  void theVendorNameNamesAnAddressWithNothingToNameItBy() throws Exception {
    try (MockedStatic<GoAccountResolver> accounts = mockStatic(GoAccountResolver.class)) {
      accounts.when(GoAccountResolver::currentAccountEmail).thenReturn("acme@example.com");
      for (boolean enabled : new boolean[] {false, true}) {
        try (MockedStatic<GoFeatureFlags> flags = stubStructuredAddressFlag(enabled)) {
          for (String[] blank : new String[][] {{"", ""}, {".,", ""}, {",", ""}, {"", "."}, {" ", ",."},
              {"\r\n", "\t"}, {"..", ",,"}}) {
            JSONObject body = InvoiceInboxConfirmSeeds.addressBody(new JSONObject()
                .put("address", blank[0]).put("city", blank[1]).put("postalCode", "28001")
                .put("name", "Acme S.L."), "C_ES");
            assertEquals("Acme S.L.", body.getString("name"),
                "flag " + enabled + ", address '" + blank[0] + "', city '" + blank[1] + "'");
          }
          JSONObject noKeys = InvoiceInboxConfirmSeeds.addressBody(
              new JSONObject().put("postalCode", "28001").put("name", "Acme S.L."), "C_ES");
          assertEquals("Acme S.L.", noKeys.getString("name"), "no address and no city at all, flag " + enabled);
        }
      }
    }
  }

  @Test
  @DisplayName("the vendor name fallback is capped to 60, never starts with a dot and is one line")
  void theVendorNameFallbackIsCappedAndClean() throws Exception {
    try (MockedStatic<GoAccountResolver> accounts = mockStatic(GoAccountResolver.class);
        MockedStatic<GoFeatureFlags> flags = stubStructuredAddressFlag(false)) {
      accounts.when(GoAccountResolver::currentAccountEmail).thenReturn("acme@example.com");

      JSONObject longName = InvoiceInboxConfirmSeeds.addressBody(
          new JSONObject().put("name", "V".repeat(70)).put("address", ","), "C_ES");
      JSONObject dotted = InvoiceInboxConfirmSeeds.addressBody(
          new JSONObject().put("name", ".Acme Foods").put("address", "."), "C_ES");
      JSONObject multiLine = InvoiceInboxConfirmSeeds.addressBody(
          new JSONObject().put("name", "Acme\r\nFoods S.L.").put("address", ""), "C_ES");

      assertEquals("V".repeat(60), longName.getString("name"));
      assertEquals("Acme Foods", dotted.getString("name"));
      assertEquals("Acme Foods S.L.", multiLine.getString("name"));
    }
  }

  @Test
  @DisplayName("no name is sent when neither the address, the city nor the vendor's name give a letter or a digit")
  void noNameWhenTheVendorNameIsEmptyToo() throws Exception {
    try (MockedStatic<GoAccountResolver> accounts = mockStatic(GoAccountResolver.class);
        MockedStatic<GoFeatureFlags> flags = stubStructuredAddressFlag(false)) {
      accounts.when(GoAccountResolver::currentAccountEmail).thenReturn("acme@example.com");

      for (String vendorName : new String[] {"", "  ", "...", ",.", "\r\n"}) {
        JSONObject body = InvoiceInboxConfirmSeeds.addressBody(new JSONObject()
            .put("name", vendorName).put("address", ".,").put("city", ","), "C_ES");
        assertFalse(body.has("name"), "vendor name '" + vendorName + "' leaves no name to send");
      }
      assertFalse(InvoiceInboxConfirmSeeds.addressBody(new JSONObject().put("postalCode", "28001"), "C_ES")
          .has("name"), "no vendor name at all");
    }
  }

  @Test
  @DisplayName("an address or a city with a letter or digit wins over the vendor name")
  void thePrintedAddressWinsOverTheVendorName() throws Exception {
    try (MockedStatic<GoAccountResolver> accounts = mockStatic(GoAccountResolver.class);
        MockedStatic<GoFeatureFlags> flags = stubStructuredAddressFlag(false)) {
      accounts.when(GoAccountResolver::currentAccountEmail).thenReturn("acme@example.com");

      JSONObject cityOnly = InvoiceInboxConfirmSeeds.addressBody(
          new JSONObject().put("name", "Acme").put("city", "Oslo").put("address", ""), "C_NO");
      JSONObject lineOnly = InvoiceInboxConfirmSeeds.addressBody(
          new JSONObject().put("name", "Acme").put("address", "Calle 1"), "C_ES");

      JSONObject cityAndPunctuationLine = InvoiceInboxConfirmSeeds.addressBody(
          new JSONObject().put("name", "Acme").put("city", "Oslo").put("address", ","), "C_NO");

      assertEquals("Oslo", cityOnly.getString("name"));
      assertEquals("Calle 1", lineOnly.getString("name"));
      assertEquals("Oslo", cityAndPunctuationLine.getString("name"),
          "a punctuation-only line is no part of the name");
    }
  }

  @Test
  @DisplayName("a name part with no letter or digit is dropped, so a lone separator never reaches the name")
  void aPartWithNoLetterOrDigitIsDropped() {
    assertEquals("Oslo", InvoiceInboxConfirmSeeds.locationName("Oslo", ","));
    assertEquals("Calle 1", InvoiceInboxConfirmSeeds.locationName(",", "Calle 1"));
    assertEquals("", InvoiceInboxConfirmSeeds.locationName(".,", ","));
    assertEquals("Oslo", InvoiceInboxConfirmSeeds.locationName("Oslo", "\r\n.,\t"));
  }

  // ---- ETP-6843: a printed country with the words that dress it

  private static List<CountryRow> americas() {
    return List.of(new CountryRow("106", "ES", "Spain"), new CountryRow("106", "ES", "Espa\u00f1a"),
        new CountryRow("119", "AR", "Argentina"), new CountryRow("119", "AR", "Argentina"),
        new CountryRow("DO", "DO", "Rep\u00fablica Dominicana"),
        new CountryRow("DO", "DO", "Dominican Republic"),
        new CountryRow("CZ", "CZ", "Rep\u00fablica Checa"), new CountryRow("CZ", "CZ", "Czech Republic"),
        new CountryRow("CD", "CD", "Rep\u00fablica Democr\u00e1tica del Congo"),
        new CountryRow("CD", "CD", "Congo, The Democratic Republic of the"),
        new CountryRow("CG", "CG", "Congo"), new CountryRow("PE", "PE", "Per\u00fa"),
        new CountryRow("MX", "MX", "M\u00e9xico"), new CountryRow("UY", "UY", "Uruguay"));
  }

  @Test
  @DisplayName("ETP-6843: Rep\u00fablica / Rep. / Republic of / Reino de dressing a country name resolves to it")
  void aDressedCountryNameResolves() {
    List<CountryRow> list = americas();

    assertEquals("119", InvoiceInboxConfirmSeeds.countryId("Rep\u00fablica Argentina", list));
    assertEquals("119", InvoiceInboxConfirmSeeds.countryId("REP\u00daBLICA ARGENTINA", list));
    assertEquals("119", InvoiceInboxConfirmSeeds.countryId("Republica Argentina", list));
    assertEquals("119", InvoiceInboxConfirmSeeds.countryId("Rep. Argentina", list));
    assertEquals("119", InvoiceInboxConfirmSeeds.countryId("Rep Argentina", list));
    assertEquals("119", InvoiceInboxConfirmSeeds.countryId("Republic of Argentina", list));
    assertEquals("119", InvoiceInboxConfirmSeeds.countryId("Rep\u00fablica de Argentina", list));
    assertEquals("119", InvoiceInboxConfirmSeeds.countryId("Rep\u00fablica Federal de Argentina", list));
    assertEquals("PE", InvoiceInboxConfirmSeeds.countryId("Rep\u00fablica del Per\u00fa", list));
    assertEquals("MX", InvoiceInboxConfirmSeeds.countryId("Rep\u00fablica de M\u00e9xico", list));
    assertEquals("UY", InvoiceInboxConfirmSeeds.countryId("Rep\u00fablica Oriental del Uruguay", list));
    assertEquals("106", InvoiceInboxConfirmSeeds.countryId("Reino de Espa\u00f1a", list));
  }

  @Test
  @DisplayName("ETP-6843: a country that comes after a city on the printed line is read from its last segment")
  void theLastSegmentOfALineIsTheCountry() {
    List<CountryRow> list = americas();

    assertEquals("119", InvoiceInboxConfirmSeeds.countryId(
        "Luj\u00e1n de Cuyo (Mendoza) \u00b7 Rep\u00fablica Argentina", list));
    assertEquals("119", InvoiceInboxConfirmSeeds.countryId("Mendoza, Rep\u00fablica Argentina", list));
    assertEquals("119", InvoiceInboxConfirmSeeds.countryId("Buenos Aires, Argentina", list));
    assertEquals("119", InvoiceInboxConfirmSeeds.countryId("Buenos Aires \u00b7 Argentina", list));
    assertNull(InvoiceInboxConfirmSeeds.countryId("Mendoza, Narnia", list), "a last segment that is nobody");
  }

  @Test
  @DisplayName("ETP-6843: real names that start with Rep\u00fablica keep resolving exactly, never through the prefix")
  void realRepublicNamesResolveExactly() {
    List<CountryRow> list = americas();

    assertEquals("DO", InvoiceInboxConfirmSeeds.countryId("Rep\u00fablica Dominicana", list));
    assertEquals("CZ", InvoiceInboxConfirmSeeds.countryId("Rep\u00fablica Checa", list));
    assertEquals("CD", InvoiceInboxConfirmSeeds.countryId("Rep\u00fablica Democr\u00e1tica del Congo", list));
    assertEquals("DO", InvoiceInboxConfirmSeeds.countryId("republica dominicana", list));
    assertEquals("DO", InvoiceInboxConfirmSeeds.countryId("Dominican Republic", list));
  }

  @Test
  @DisplayName("ETP-6843: the relaxed reading needs exactly one country: an ambiguous or unknown name is nothing")
  void anAmbiguousOrUnknownDressedNameIsNothing() {
    List<CountryRow> twoGuineas = List.of(new CountryRow("G1", "GN", "Guinea"),
        new CountryRow("G2", "GQ", "Guinea"), new CountryRow("106", "ES", "Spain"));

    assertNull(InvoiceInboxConfirmSeeds.countryId("Rep\u00fablica Guinea", twoGuineas));
    assertNull(InvoiceInboxConfirmSeeds.countryId("Rep\u00fablica Narnia", americas()));
    assertNull(InvoiceInboxConfirmSeeds.countryId("Rep\u00fablica", americas()), "the dressing alone is no name");
    assertNull(InvoiceInboxConfirmSeeds.countryId("Rep.", americas()));
    assertNull(InvoiceInboxConfirmSeeds.countryId("Rep\u00fablica Argentina", List.of()));
    assertNull(InvoiceInboxConfirmSeeds.countryId("Rep\u00fablica Argentina",
        List.of(new CountryRow("106", "ES", "Spain"))));
  }

  @Test
  @DisplayName("ETP-6843: the same country listed under several translations is one match; blank and id: markers are unchanged")
  void blankAndMarkersAreUnchangedByTheRelaxedReading() {
    List<CountryRow> list = americas();

    assertEquals("106", InvoiceInboxConfirmSeeds.countryId("", list), "blank is Spain");
    assertEquals("106", InvoiceInboxConfirmSeeds.countryId("   ", list));
    assertEquals("119", InvoiceInboxConfirmSeeds.countryId("id:119", list));
    assertNull(InvoiceInboxConfirmSeeds.countryId("id:999", list));
    assertNull(InvoiceInboxConfirmSeeds.countryId("id:Rep\u00fablica Argentina", list),
        "a marker is exact: nothing is read tolerantly out of it");
    assertEquals("119", InvoiceInboxConfirmSeeds.countryId("Argentina", list), "the exact name is still first");
    assertEquals("119", InvoiceInboxConfirmSeeds.countryId("ar", list));
  }

  @Test
  @DisplayName("a name that fits the 60 characters of the column is never touched, exactly 60 included")
  void aLocationNameThatFitsIsUnchanged() {
    String line52 = "a".repeat(52);
    assertEquals("Madrid, Calle 1", InvoiceInboxConfirmSeeds.locationName("Madrid", "Calle 1"));
    String exactly60 = InvoiceInboxConfirmSeeds.locationName("Madrid", line52);
    assertEquals(60, exactly60.length());
    assertEquals("Madrid, " + line52, exactly60);
  }

  @Test
  @DisplayName("a name over 60 keeps the city and cuts the line to what is left, without a dangling separator")
  void aLongLocationNameCutsTheLineWithoutDanglingSeparators() {
    // room = 60 - 6 - 2 = 52 characters of line
    String endsInComma = "a".repeat(51) + ",bbbb";
    String endsInSpaceComma = "a".repeat(50) + " ,zz";
    String endsInSpace = "a".repeat(51) + " bbbb";

    String comma = InvoiceInboxConfirmSeeds.locationName("Madrid", endsInComma);
    String spaceComma = InvoiceInboxConfirmSeeds.locationName("Madrid", endsInSpaceComma);
    String space = InvoiceInboxConfirmSeeds.locationName("Madrid", endsInSpace);

    assertEquals("Madrid, " + "a".repeat(51), comma);
    assertEquals("Madrid, " + "a".repeat(50), spaceComma);
    assertEquals("Madrid, " + "a".repeat(51), space);
    assertTrue(("Madrid, " + endsInComma).length() > 60, "the input really was over the column");
    assertEquals(60, InvoiceInboxConfirmSeeds.locationName("Madrid", "a".repeat(80)).length());
  }

  @Test
  @DisplayName("a city that alone fills the column is cut to 60 and the line is dropped")
  void aCityThatFillsTheColumnDropsTheLine() {
    String city70 = "c".repeat(70);
    String city58 = "c".repeat(58);
    String city59SpaceAt60 = "c".repeat(59) + " d";

    assertEquals("c".repeat(60), InvoiceInboxConfirmSeeds.locationName(city70, "Calle 1"));
    assertEquals(city58, InvoiceInboxConfirmSeeds.locationName(city58, "Calle 1"),
        "no room is left for \", \" plus a character");
    assertEquals("c".repeat(59), InvoiceInboxConfirmSeeds.locationName(city59SpaceAt60, "Calle 1"),
        "the space the cut leaves at the end goes");
  }

  @Test
  @DisplayName("a line that the cut leaves empty is dropped with its separator; no city cuts the line to 60; never a leading dot")
  void aLineThatCutsToNothingAndTheBlankCityCases() {
    String city52 = "c".repeat(52);

    assertEquals(city52, InvoiceInboxConfirmSeeds.locationName(city52, ",".repeat(11)),
        "6 characters of room hold only commas: the line and its \", \" are gone");
    assertEquals("a".repeat(58),
        InvoiceInboxConfirmSeeds.locationName("", "a".repeat(58) + "  " + "b".repeat(10)));
    assertEquals(60, InvoiceInboxConfirmSeeds.locationName(null, "a".repeat(90)).length());
    assertEquals("Calle", InvoiceInboxConfirmSeeds.locationName("", "..Calle"));
    assertEquals("", InvoiceInboxConfirmSeeds.locationName("...", ""));
  }

  @Test
  @DisplayName("a country is a NAME: a bare ISO code, a short name or a China-like name is never read out of dressing")
  void theRelaxedCountryReadingIsNamesOnly() {
    List<CountryRow> list = new ArrayList<>(americas());
    list.add(new CountryRow("CN", "CN", "China"));
    list.add(new CountryRow("TW", "TW", "Taiwan"));
    list.add(new CountryRow("AB", "AB", "Ab"));

    assertNull(InvoiceInboxConfirmSeeds.countryId("Buenos Aires, BA", list), "a bare code is not a country");
    assertNull(InvoiceInboxConfirmSeeds.countryId("Rep. ES", list));
    assertNull(InvoiceInboxConfirmSeeds.countryId("Rep. Ab", list), "a name of 2 characters is below the minimum");
    assertNull(InvoiceInboxConfirmSeeds.countryId("Rep\u00fablica de China", list),
        "stripped it would read China, but that name belongs to another country");
    assertNull(InvoiceInboxConfirmSeeds.countryId("Rep de China", list));
    assertNull(InvoiceInboxConfirmSeeds.countryId("Republic of China", list));
    assertNull(InvoiceInboxConfirmSeeds.countryId("Narnia", list));
    assertEquals("119", InvoiceInboxConfirmSeeds.countryId("Rep\u00fablica Argentina", list));
    assertEquals("119", InvoiceInboxConfirmSeeds.countryId("Rep. Argentina.", list),
        "the trailing dot is dropped");
    assertEquals("106", InvoiceInboxConfirmSeeds.countryId("Kingdom of Spain", list));
    assertEquals("DO", InvoiceInboxConfirmSeeds.countryId("Rep\u00fablica Dominicana", list));
    assertEquals("119", InvoiceInboxConfirmSeeds.countryId(
        "Luj\u00e1n de Cuyo (Mendoza) \u00b7 Rep\u00fablica Argentina", list));
  }

  @Test
  @DisplayName("the vendor body sends the tax id key only when it is a valid one")
  void theVendorBodyCarriesAValidTaxIdKey() throws Exception {
    JSONObject withKey = InvoiceInboxConfirmSeeds.vendorBody(
        new JSONObject().put("name", "Acme").put("taxIdKey", "4"), false, "CAT");
    JSONObject invalid = InvoiceInboxConfirmSeeds.vendorBody(
        new JSONObject().put("name", "Acme").put("taxIdKey", "9"), false, "CAT");
    JSONObject legacy = InvoiceInboxConfirmSeeds.vendorBody(new JSONObject().put("name", "Acme"), false, "CAT");

    assertEquals("4", withKey.getString("oBTIKTaxIDKey"));
    assertFalse(invalid.has("oBTIKTaxIDKey"));
    assertFalse(legacy.has("oBTIKTaxIDKey"), "the confirmation adds the suggestion for a legacy block");
  }

  /** Stubs {@code StructuredAddressComposer.isEnabled} (via its {@code GoFeatureFlags} backend) to
   * the given value, regardless of account — mirrors the pattern used by
   * {@code StructuredAddressComposerTest}. */
  private static MockedStatic<GoFeatureFlags> stubStructuredAddressFlag(boolean enabled) {
    MockedStatic<GoFeatureFlags> flags = mockStatic(GoFeatureFlags.class);
    flags.when(() -> GoFeatureFlags.isEnabled(
        eq(GoFeatureFlags.FLAG_STRUCTURED_ADDRESS_FOR_SEPA), any())).thenReturn(enabled);
    return flags;
  }

  @Test
  @DisplayName("the address body carries the country and only the parts that were printed "
      + "(structured-address-for-sepa off: pre-ETP-5806 behavior, no streetName/buildingNumber)")
  void theAddressBody() throws Exception {
    try (MockedStatic<GoAccountResolver> accounts = mockStatic(GoAccountResolver.class);
        MockedStatic<GoFeatureFlags> flags = stubStructuredAddressFlag(false)) {
      accounts.when(GoAccountResolver::currentAccountEmail).thenReturn("acme@example.com");

      JSONObject full = InvoiceInboxConfirmSeeds.addressBody(new JSONObject()
          .put("address", " Calle 1 ").put("postalCode", "28001").put("city", "Madrid"), "C_ES");
      JSONObject onlyCity = InvoiceInboxConfirmSeeds.addressBody(
          new JSONObject().put("city", "Oslo"), "C_NO");

      assertEquals("C_ES", full.getString("country"));
      assertEquals("Calle 1", full.getString("addressLine1"));
      assertEquals("28001", full.getString("postalCode"));
      assertEquals("Madrid", full.getString("cityName"));
      assertFalse(full.has("streetName"), "the flag is off: no structured fields are sent");
      assertFalse(full.has("buildingNumber"), "the flag is off: no structured fields are sent");
      assertEquals(3, onlyCity.length(), "country, city and the name made of the city");
      assertEquals("Oslo", onlyCity.getString("name"));
      assertFalse(onlyCity.has("addressLine1"));
      assertEquals("Madrid, Calle 1", full.getString("name"),
          "ETP-6843 CP-30: the name is the city and the line, as the app's address editor builds it");
      assertFalse(full.has("region"), "no region is seeded unless the caller passes a checked one");
    }
  }

  @Test
  @DisplayName("ETP-5806 repro (structured-address-for-sepa ON): a new-vendor address built from a "
      + "single OCR 'Street Number' line now carries streetName + buildingNumber, satisfying "
      + "ContactsLocationAddressHandler's mandatory check instead of failing "
      + "'Missing required field(s): streetName, buildingNumber'")
  void addressBodyParsesStreetAndNumberWhenStructuredAddressIsEnabled() throws Exception {
    try (MockedStatic<GoAccountResolver> accounts = mockStatic(GoAccountResolver.class);
        MockedStatic<GoFeatureFlags> flags = stubStructuredAddressFlag(true)) {
      accounts.when(GoAccountResolver::currentAccountEmail).thenReturn("acme@example.com");

      JSONObject body = InvoiceInboxConfirmSeeds.addressBody(new JSONObject()
          .put("address", "Calle Mayor 45").put("city", "Madrid"), "C_ES");

      assertEquals("Calle Mayor", body.getString("streetName"));
      assertEquals("45", body.getString("buildingNumber"));
      assertEquals("Madrid", body.getString("cityName"));
      // addressLine1 is still sent (harmless: ContactsLocationAddressHandler ignores it and
      // recomposes Address1/Address2 from the structured fields once streetName is present).
      assertEquals("Calle Mayor 45", body.getString("addressLine1"));
    }
  }

  @Test
  @DisplayName("ETP-5806 repro: a number-first OCR line is parsed in reverse order too")
  void addressBodyParsesNumberFirstLineWhenStructuredAddressIsEnabled() throws Exception {
    try (MockedStatic<GoAccountResolver> accounts = mockStatic(GoAccountResolver.class);
        MockedStatic<GoFeatureFlags> flags = stubStructuredAddressFlag(true)) {
      accounts.when(GoAccountResolver::currentAccountEmail).thenReturn("acme@example.com");

      JSONObject body = InvoiceInboxConfirmSeeds.addressBody(
          new JSONObject().put("address", "45 Main Street"), "C_ES");

      assertEquals("Main Street", body.getString("streetName"));
      assertEquals("45", body.getString("buildingNumber"));
    }
  }

  @Test
  @DisplayName("ETP-5806 repro: a line with no number falls back to the whole line as streetName, "
      + "no buildingNumber sent (the mandatory check's own 's/n' fallback applies downstream)")
  void addressBodyFallsBackToWholeLineWhenNoNumberIsFoundAndStructuredAddressIsEnabled()
      throws Exception {
    try (MockedStatic<GoAccountResolver> accounts = mockStatic(GoAccountResolver.class);
        MockedStatic<GoFeatureFlags> flags = stubStructuredAddressFlag(true)) {
      accounts.when(GoAccountResolver::currentAccountEmail).thenReturn("acme@example.com");

      JSONObject body = InvoiceInboxConfirmSeeds.addressBody(
          new JSONObject().put("address", "Calle Mayor"), "C_ES");

      assertEquals("Calle Mayor", body.getString("streetName"));
      assertFalse(body.has("buildingNumber"));
    }
  }

  @Test
  @DisplayName("ETP-6843 CP-19: flag ON, a kilometre line is the whole streetName, no buildingNumber, and the name is "
      + "the city and the whole line")
  void aKilometreLineIsTheWholeStreetWhenStructuredAddressIsEnabled() throws Exception {
    try (MockedStatic<GoAccountResolver> accounts = mockStatic(GoAccountResolver.class);
        MockedStatic<GoFeatureFlags> flags = stubStructuredAddressFlag(true)) {
      accounts.when(GoAccountResolver::currentAccountEmail).thenReturn("acme@example.com");

      JSONObject body = InvoiceInboxConfirmSeeds.addressBody(new JSONObject()
          .put("address", "Ruta Provincial 15 km 29,5").put("city", "Agrelo, Luj\u00e1n de Cuyo (Mendoza)"),
          "C_AR");

      assertEquals("Ruta Provincial 15 km 29,5", body.getString("streetName"));
      assertFalse(body.has("buildingNumber"), "the empty number turns into s/n downstream");
      assertFalse(body.has("buildingName"));
      assertEquals("Agrelo, Luj\u00e1n de Cuyo (Mendoza), Ruta Provincial 15 km 29,5", body.getString("name"));
    }
  }

  @Test
  @DisplayName("ETP-6843 CP-19: flag OFF, a kilometre line is sent as it is (unchanged)")
  void aKilometreLineIsUnchangedWhenStructuredAddressIsDisabled() throws Exception {
    try (MockedStatic<GoAccountResolver> accounts = mockStatic(GoAccountResolver.class);
        MockedStatic<GoFeatureFlags> flags = stubStructuredAddressFlag(false)) {
      accounts.when(GoAccountResolver::currentAccountEmail).thenReturn("acme@example.com");

      JSONObject body = InvoiceInboxConfirmSeeds.addressBody(new JSONObject()
          .put("address", "Ruta Provincial 15 km 29,5").put("city", "Agrelo"), "C_AR");

      assertEquals("Ruta Provincial 15 km 29,5", body.getString("addressLine1"));
      assertFalse(body.has("streetName"));
      assertFalse(body.has("buildingNumber"));
      assertEquals("Agrelo, Ruta Provincial 15 km 29,5", body.getString("name"));
    }
  }

  @Test
  @DisplayName("ETP-5806 repro: no address line at all, flag on — nothing to parse, no structured "
      + "fields sent")
  void addressBodyWithNoAddressLineSendsNoStructuredFieldsEvenWhenEnabled() throws Exception {
    try (MockedStatic<GoAccountResolver> accounts = mockStatic(GoAccountResolver.class);
        MockedStatic<GoFeatureFlags> flags = stubStructuredAddressFlag(true)) {
      accounts.when(GoAccountResolver::currentAccountEmail).thenReturn("acme@example.com");

      JSONObject body = InvoiceInboxConfirmSeeds.addressBody(
          new JSONObject().put("city", "Oslo"), "C_NO");

      assertFalse(body.has("streetName"));
      assertFalse(body.has("buildingNumber"));
    }
  }

  @Test
  @DisplayName("ETP-6361: flag ON and an explicit buildingNumber: the address line is the street as it is "
      + "(no split) and the number and the building name are used directly")
  void explicitBuildingFieldsReplaceTheSplitWhenStructuredAddressIsEnabled() throws Exception {
    try (MockedStatic<GoAccountResolver> accounts = mockStatic(GoAccountResolver.class);
        MockedStatic<GoFeatureFlags> flags = stubStructuredAddressFlag(true)) {
      accounts.when(GoAccountResolver::currentAccountEmail).thenReturn("acme@example.com");

      JSONObject body = InvoiceInboxConfirmSeeds.addressBody(new JSONObject()
          .put("address", "Calle Mayor 45").put("buildingNumber", "7B")
          .put("buildingName", "Torre Norte").put("city", "Madrid"), "C_ES");

      assertEquals("Calle Mayor 45", body.getString("streetName"));
      assertEquals("7B", body.getString("buildingNumber"));
      assertEquals("Torre Norte", body.getString("buildingName"));
    }
  }

  @Test
  @DisplayName("ETP-6361: flag ON and only a buildingName: the street line is still split, the name is sent as typed")
  void aBuildingNameAloneKeepsTheSplit() throws Exception {
    try (MockedStatic<GoAccountResolver> accounts = mockStatic(GoAccountResolver.class);
        MockedStatic<GoFeatureFlags> flags = stubStructuredAddressFlag(true)) {
      accounts.when(GoAccountResolver::currentAccountEmail).thenReturn("acme@example.com");

      JSONObject body = InvoiceInboxConfirmSeeds.addressBody(new JSONObject()
          .put("address", "Calle Mayor 45").put("buildingName", "Torre Norte"), "C_ES");

      assertEquals("Calle Mayor", body.getString("streetName"));
      assertEquals("45", body.getString("buildingNumber"));
      assertEquals("Torre Norte", body.getString("buildingName"));
    }
  }

  @Test
  @DisplayName("ETP-6361: flag ON and no explicit building fields: the legacy split is the fallback")
  void withoutExplicitBuildingFieldsTheSplitStillApplies() throws Exception {
    try (MockedStatic<GoAccountResolver> accounts = mockStatic(GoAccountResolver.class);
        MockedStatic<GoFeatureFlags> flags = stubStructuredAddressFlag(true)) {
      accounts.when(GoAccountResolver::currentAccountEmail).thenReturn("acme@example.com");

      JSONObject body = InvoiceInboxConfirmSeeds.addressBody(new JSONObject()
          .put("address", "Calle Mayor 45").put("buildingNumber", " ").put("buildingName", ""), "C_ES");

      assertEquals("Calle Mayor", body.getString("streetName"));
      assertEquals("45", body.getString("buildingNumber"));
      assertFalse(body.has("buildingName"));
    }
  }

  @Test
  @DisplayName("ETP-6361: flag OFF: explicit building fields are never sent")
  void explicitBuildingFieldsAreNotSentWhenTheFlagIsOff() throws Exception {
    try (MockedStatic<GoAccountResolver> accounts = mockStatic(GoAccountResolver.class);
        MockedStatic<GoFeatureFlags> flags = stubStructuredAddressFlag(false)) {
      accounts.when(GoAccountResolver::currentAccountEmail).thenReturn("acme@example.com");

      JSONObject body = InvoiceInboxConfirmSeeds.addressBody(new JSONObject()
          .put("address", "Calle Mayor 45").put("buildingNumber", "7B")
          .put("buildingName", "Torre Norte"), "C_ES", null);

      assertEquals("Calle Mayor 45", body.getString("addressLine1"));
      assertFalse(body.has("streetName"));
      assertFalse(body.has("buildingNumber"));
      assertFalse(body.has("buildingName"));
    }
  }

  @Test
  @DisplayName("ETP-6361: the checked region is seeded with and without the flag; none, no key")
  void theCheckedRegionIsSeededWithAndWithoutTheFlag() throws Exception {
    for (boolean enabled : new boolean[] { false, true }) {
      try (MockedStatic<GoAccountResolver> accounts = mockStatic(GoAccountResolver.class);
          MockedStatic<GoFeatureFlags> flags = stubStructuredAddressFlag(enabled)) {
        accounts.when(GoAccountResolver::currentAccountEmail).thenReturn("acme@example.com");
        JSONObject extracted = new JSONObject().put("address", "Calle 1").put("city", "Madrid");

        assertEquals("R_MD", InvoiceInboxConfirmSeeds.addressBody(extracted, "C_ES", "R_MD")
            .getString("region"), "flag " + enabled);
        assertFalse(InvoiceInboxConfirmSeeds.addressBody(extracted, "C_ES", null).has("region"));
        assertFalse(InvoiceInboxConfirmSeeds.addressBody(extracted, "C_ES", " ").has("region"));
      }
    }
  }

  @Test
  @DisplayName("ETP-6361: the printed country is the typed countryName, else the read country")
  void thePrintedCountryPrefersTheTypedName() throws Exception {
    assertEquals("France", InvoiceInboxConfirmSeeds.printedCountry(
        new JSONObject().put("country", "ES").put("countryName", " France ")));
    assertEquals("ES", InvoiceInboxConfirmSeeds.printedCountry(new JSONObject().put("country", "ES")));
    assertEquals("", InvoiceInboxConfirmSeeds.printedCountry(null));
    assertTrue(InvoiceInboxConfirmSeeds.hasUsableAddress(new JSONObject().put("countryName", "Norway")));
  }

  @Test
  @DisplayName("splitStreetAndNumber: street-then-number, number-then-street, no number, and blank")
  void splitStreetAndNumberCases() {
    assertArrayEquals(new String[] {"Calle Mayor", "45"},
        InvoiceInboxConfirmSeeds.splitStreetAndNumber("Calle Mayor 45"));
    assertArrayEquals(new String[] {"Av. Libertador", "1234"},
        InvoiceInboxConfirmSeeds.splitStreetAndNumber("Av. Libertador 1234"));
    assertArrayEquals(new String[] {"Calle Mayor", "45"},
        InvoiceInboxConfirmSeeds.splitStreetAndNumber("Calle Mayor, 45"));
    assertArrayEquals(new String[] {"Main Street", "45"},
        InvoiceInboxConfirmSeeds.splitStreetAndNumber("45 Main Street"));
    assertArrayEquals(new String[] {"Just A Street Name", ""},
        InvoiceInboxConfirmSeeds.splitStreetAndNumber("Just A Street Name"));
    assertArrayEquals(new String[] {"", ""}, InvoiceInboxConfirmSeeds.splitStreetAndNumber("  "));
    assertArrayEquals(new String[] {"", ""}, InvoiceInboxConfirmSeeds.splitStreetAndNumber(null));
  }

  @Test
  @DisplayName("ETP-6361: flag OFF sends address2 as addressLine2 and omits it when blank or absent")
  void addressLine2IsSentWhenTheFlagIsOff() throws Exception {
    try (MockedStatic<GoAccountResolver> accounts = mockStatic(GoAccountResolver.class);
        MockedStatic<GoFeatureFlags> flags = stubStructuredAddressFlag(false)) {
      accounts.when(GoAccountResolver::currentAccountEmail).thenReturn("acme@example.com");

      JSONObject with = InvoiceInboxConfirmSeeds.addressBody(new JSONObject()
          .put("address", "Calle 1").put("address2", " Piso 2 "), "C_ES");
      JSONObject blank = InvoiceInboxConfirmSeeds.addressBody(new JSONObject()
          .put("address", "Calle 1").put("address2", "  "), "C_ES");
      JSONObject absent = InvoiceInboxConfirmSeeds.addressBody(
          new JSONObject().put("address", "Calle 1"), "C_ES");

      assertEquals("Calle 1", with.getString("addressLine1"));
      assertEquals("Piso 2", with.getString("addressLine2"));
      assertFalse(blank.has("addressLine2"));
      assertFalse(absent.has("addressLine2"));
    }
  }

  @Test
  @DisplayName("ETP-6361: flag ON ignores address2 silently")
  void addressLine2IsIgnoredWhenTheFlagIsOn() throws Exception {
    try (MockedStatic<GoAccountResolver> accounts = mockStatic(GoAccountResolver.class);
        MockedStatic<GoFeatureFlags> flags = stubStructuredAddressFlag(true)) {
      accounts.when(GoAccountResolver::currentAccountEmail).thenReturn("acme@example.com");

      JSONObject body = InvoiceInboxConfirmSeeds.addressBody(new JSONObject()
          .put("address", "Calle Mayor 45").put("address2", "Piso 2"), "C_ES");

      assertFalse(body.has("addressLine2"));
      assertEquals("Calle Mayor", body.getString("streetName"));
      assertEquals("45", body.getString("buildingNumber"));
    }
  }

  @Test
  @DisplayName("ETP-6361: flag ON, blank number: the confirm-time split sends the floor fragment as buildingName")
  void theFallbackSplitSendsTheFloorFragmentAsBuildingName() throws Exception {
    try (MockedStatic<GoAccountResolver> accounts = mockStatic(GoAccountResolver.class);
        MockedStatic<GoFeatureFlags> flags = stubStructuredAddressFlag(true)) {
      accounts.when(GoAccountResolver::currentAccountEmail).thenReturn("acme@example.com");

      JSONObject body = InvoiceInboxConfirmSeeds.addressBody(new JSONObject()
          .put("address", "Calle Mayor 10, 2ºB"), "C_ES");

      assertEquals("Calle Mayor", body.getString("streetName"));
      assertEquals("10", body.getString("buildingNumber"));
      assertEquals("2ºB", body.getString("buildingName"));
    }
  }

  @Test
  @DisplayName("ETP-6361: flag ON, blank number and a typed buildingName: the typed name wins over the split detail")
  void aTypedBuildingNameWinsOverTheSplitDetail() throws Exception {
    try (MockedStatic<GoAccountResolver> accounts = mockStatic(GoAccountResolver.class);
        MockedStatic<GoFeatureFlags> flags = stubStructuredAddressFlag(true)) {
      accounts.when(GoAccountResolver::currentAccountEmail).thenReturn("acme@example.com");

      JSONObject body = InvoiceInboxConfirmSeeds.addressBody(new JSONObject()
          .put("address", "Calle Mayor 10, 2ºB").put("buildingName", "Torre Norte"), "C_ES");

      assertEquals("10", body.getString("buildingNumber"));
      assertEquals("Torre Norte", body.getString("buildingName"));
    }
  }

  @Test
  @DisplayName("ETP-6361: flag ON, blank number: the postal code and city are stripped from the line before the split")
  void theFallbackSplitStripsTheLocality() throws Exception {
    try (MockedStatic<GoAccountResolver> accounts = mockStatic(GoAccountResolver.class);
        MockedStatic<GoFeatureFlags> flags = stubStructuredAddressFlag(true)) {
      accounts.when(GoAccountResolver::currentAccountEmail).thenReturn("acme@example.com");

      JSONObject body = InvoiceInboxConfirmSeeds.addressBody(new JSONObject()
          .put("address", "Calle Alcalá 120, 28009 Madrid").put("postalCode", "28009")
          .put("city", "Madrid"), "C_ES");

      assertEquals("Calle Alcalá", body.getString("streetName"));
      assertEquals("120", body.getString("buildingNumber"));
    }
  }

  // ------------------------------------------------------------------ ETP-6843 CP-30b

  @Test
  @DisplayName("ETP-6843 CP-30b: overflowingAddressFields judges the structured lines the creation would send, in review key order")
  void overflowingAddressFieldsNamesOnlyTheOverflowingOnes() throws Exception {
    assertEquals(List.of(), InvoiceInboxConfirmSeeds.overflowingAddressFields(new JSONObject()
        .put("address", "Calle Mayor 45")));
    assertEquals(List.of(), InvoiceInboxConfirmSeeds.overflowingAddressFields(new JSONObject()));
    assertEquals(List.of("address"), InvoiceInboxConfirmSeeds.overflowingAddressFields(
        new JSONObject().put("address", "A".repeat(68))));
    assertEquals(List.of("buildingNumber"), InvoiceInboxConfirmSeeds.overflowingAddressFields(
        new JSONObject().put("address", "Calle Mayor").put("buildingNumber", "1".repeat(17))));
    assertEquals(List.of("buildingName"), InvoiceInboxConfirmSeeds.overflowingAddressFields(
        new JSONObject().put("address", "Calle Mayor").put("buildingNumber", "5")
            .put("buildingName", "B".repeat(36))));
    assertEquals(List.of("address", "buildingNumber", "buildingName"),
        InvoiceInboxConfirmSeeds.overflowingAddressFields(new JSONObject().put("address", "A".repeat(68))
            .put("buildingNumber", "1".repeat(17)).put("buildingName", "B".repeat(36))));
  }

  @Test
  @DisplayName("ETP-6843 CP-30b: an address that exactly fills its columns does not overflow")
  void anAddressAtItsCapsDoesNotOverflow() throws Exception {
    assertEquals(List.of(), InvoiceInboxConfirmSeeds.overflowingAddressFields(new JSONObject()
        .put("address", "A".repeat(60)).put("buildingNumber", "1".repeat(16))
        .put("buildingName", "B".repeat(35))));
  }

  @Test
  @DisplayName("ETP-6843 CP-30b: overflowingAddressFields uses the same split as the address body: the QA line fits, a cuttable one fits")
  void overflowFollowsTheSameSplit() throws Exception {
    JSONObject qa = new JSONObject().put("address", "Avenida de los Castros, número 41, Edificio "
        + "Interfacultativo, planta 3, 39005 Santander").put("postalCode", "39005").put("city", "Santander");
    assertEquals(List.of(), InvoiceInboxConfirmSeeds.overflowingAddressFields(qa));

    // the raw line is 87 characters; only the split brings it within the columns
    JSONObject cuttable = new JSONObject().put("address",
        "Calle " + "x".repeat(47) + " Interfacultativo planta tres uno");
    assertEquals(List.of(), InvoiceInboxConfirmSeeds.overflowingAddressFields(cuttable));

    // an explicit number is never split again: the whole line is the street
    JSONObject explicit = new JSONObject().put("address",
        "Calle " + "x".repeat(47) + " Interfacultativo planta tres uno").put("buildingNumber", "7");
    assertEquals(List.of("address"), InvoiceInboxConfirmSeeds.overflowingAddressFields(explicit));
  }

  @Test
  @DisplayName("ETP-6843 CP-30b: a typed building name wins over the split detail also for the overflow judgement")
  void aTypedBuildingNameIsJudgedAsIs() throws Exception {
    JSONObject typed = new JSONObject().put("address", "Calle Mayor 10, 2ºB")
        .put("buildingName", "B".repeat(36));

    assertEquals(List.of("buildingName"), InvoiceInboxConfirmSeeds.overflowingAddressFields(typed));
  }

  @Test
  @DisplayName("ETP-6843 CP-30b: addressFieldMaxLength gives the cap of each review key, street for anything else")
  void addressFieldMaxLengthPerKey() {
    assertEquals(60, InvoiceInboxConfirmSeeds.addressFieldMaxLength("address"));
    assertEquals(16, InvoiceInboxConfirmSeeds.addressFieldMaxLength("buildingNumber"));
    assertEquals(35, InvoiceInboxConfirmSeeds.addressFieldMaxLength("buildingName"));
    assertEquals(60, InvoiceInboxConfirmSeeds.addressFieldMaxLength("streetName"));
  }

  @Test
  @DisplayName("ETP-6843 CP-30b: flag ON, the QA address is created with street, number 41 and a 35-character building name")
  void theQaAddressBody() throws Exception {
    try (MockedStatic<GoAccountResolver> accounts = mockStatic(GoAccountResolver.class);
        MockedStatic<GoFeatureFlags> flags = stubStructuredAddressFlag(true)) {
      accounts.when(GoAccountResolver::currentAccountEmail).thenReturn("acme@example.com");

      JSONObject body = InvoiceInboxConfirmSeeds.addressBody(new JSONObject()
          .put("address", "Avenida de los Castros, número 41, Edificio Interfacultativo, planta 3, "
              + "39005 Santander").put("postalCode", "39005").put("city", "Santander"), "C_ES");

      assertEquals("Avenida de los Castros", body.getString("streetName"));
      assertEquals("41", body.getString("buildingNumber"));
      assertEquals("Edificio Interfacultativo, planta 3", body.getString("buildingName"));
      assertEquals("Santander", body.getString("cityName"));
    }
  }

  @Test
  @DisplayName("ETP-6843 CP-30b: flag ON, the address body of ordinary inputs is unchanged by the shared helper")
  void ordinaryAddressBodiesAreUnchanged() throws Exception {
    try (MockedStatic<GoAccountResolver> accounts = mockStatic(GoAccountResolver.class);
        MockedStatic<GoFeatureFlags> flags = stubStructuredAddressFlag(true)) {
      accounts.when(GoAccountResolver::currentAccountEmail).thenReturn("acme@example.com");

      JSONObject split = InvoiceInboxConfirmSeeds.addressBody(new JSONObject()
          .put("address", "Calle Mayor 10, 2ºB").put("city", "Madrid"), "C_ES");
      JSONObject explicit = InvoiceInboxConfirmSeeds.addressBody(new JSONObject()
          .put("address", "Calle Mayor 10, 2ºB").put("buildingNumber", "7B").put("city", "Madrid"), "C_ES");
      JSONObject typedName = InvoiceInboxConfirmSeeds.addressBody(new JSONObject()
          .put("address", "Calle Mayor 10, 2ºB").put("buildingName", "Torre Norte"), "C_ES");

      assertEquals("Calle Mayor", split.getString("streetName"));
      assertEquals("10", split.getString("buildingNumber"));
      assertEquals("2ºB", split.getString("buildingName"));
      assertEquals("Calle Mayor 10, 2ºB", explicit.getString("streetName"));
      assertEquals("7B", explicit.getString("buildingNumber"));
      assertEquals(false, explicit.has("buildingName"));
      assertEquals("Torre Norte", typedName.getString("buildingName"));
    }
  }

  // ------------------------------------------------------------------ ETP-6843: UK / EL aliases

  private static List<CountryRow> withUkAndGreece() {
    return List.of(new CountryRow("C_ES", "ES", "Spain"), new CountryRow("C_GB", "GB", "United Kingdom"),
        new CountryRow("C_GB", "GB", "Reino Unido"), new CountryRow("C_GR", "GR", "Greece"),
        new CountryRow("C_GR", "GR", "Grecia"), new CountryRow("C_FR", "FR", "France"));
  }

  @Test
  @DisplayName("ETP-6843: the printed alias UK is Great Britain, in any case, with blanks or dots")
  void ukIsGreatBritain() {
    for (String printed : new String[] { "UK", "uk", "Uk", " UK ", "U.K.", "u.k.", "U.K", "UK." }) {
      assertEquals("C_GB", InvoiceInboxConfirmSeeds.countryId(printed, withUkAndGreece()), printed);
    }
  }

  @Test
  @DisplayName("ETP-6843: the printed alias EL is Greece")
  void elIsGreece() {
    for (String printed : new String[] { "EL", "el", " El ", "E.L." }) {
      assertEquals("C_GR", InvoiceInboxConfirmSeeds.countryId(printed, withUkAndGreece()), printed);
    }
  }

  @Test
  @DisplayName("ETP-6843: the names and codes that already resolved keep resolving the same")
  void theOrdinaryMatchesAreUnchanged() {
    assertEquals("C_GB", InvoiceInboxConfirmSeeds.countryId("Reino Unido", withUkAndGreece()));
    assertEquals("C_GB", InvoiceInboxConfirmSeeds.countryId("United Kingdom", withUkAndGreece()));
    assertEquals("C_GB", InvoiceInboxConfirmSeeds.countryId("GB", withUkAndGreece()));
    assertEquals("C_GB", InvoiceInboxConfirmSeeds.countryId("gb", withUkAndGreece()));
    assertEquals("C_GR", InvoiceInboxConfirmSeeds.countryId("GR", withUkAndGreece()));
    assertEquals("C_GR", InvoiceInboxConfirmSeeds.countryId("Grecia", withUkAndGreece()));
    assertEquals("C_ES", InvoiceInboxConfirmSeeds.countryId("", withUkAndGreece()), "blank is Spain");
    assertEquals("C_ES", InvoiceInboxConfirmSeeds.countryId("  ", withUkAndGreece()));
  }

  @Test
  @DisplayName("ETP-6843: an alias is the whole text: the end of a longer text, a longer code or an unknown code resolve nothing")
  void anAliasIsTheWholeText() {
    for (String printed : new String[] { "Buenos Aires, UK", "Madrid, EL", "UKR", "xx", "UK London",
        "UKK", "U K", "id:UK" }) {
      assertNull(InvoiceInboxConfirmSeeds.countryId(printed, withUkAndGreece()), printed);
    }
  }

  @Test
  @DisplayName("ETP-6843: an alias needs the target country in the tenant's list, else it is unresolved")
  void anAliasNeedsItsCountry() {
    assertNull(InvoiceInboxConfirmSeeds.countryId("UK", spainAndFrance()));
    assertNull(InvoiceInboxConfirmSeeds.countryId("EL", spainAndFrance()));
    List<CountryRow> onlyGb = List.of(new CountryRow("C_GB", "GB", "United Kingdom"));
    assertEquals("C_GB", InvoiceInboxConfirmSeeds.countryId("UK", onlyGb));
    assertNull(InvoiceInboxConfirmSeeds.countryId("EL", onlyGb));
  }

  @Test
  @DisplayName("ETP-6843: the target country is found whatever the case of its ISO code in the list")
  void theTargetIsoIsCaseInsensitive() {
    List<CountryRow> lower = List.of(new CountryRow("C_GB", "gb", "United Kingdom"));
    assertEquals("C_GB", InvoiceInboxConfirmSeeds.countryId("UK", lower));
  }

  @Test
  @DisplayName("ETP-6843: an exact ISO code or name \"UK\"/\"EL\" in the list wins over the alias")
  void anExactMatchWinsOverTheAlias() {
    List<CountryRow> byIso = List.of(new CountryRow("C_GB", "GB", "United Kingdom"),
        new CountryRow("C_OTHER", "UK", "Ukraine test"));
    List<CountryRow> byName = List.of(new CountryRow("C_GB", "GB", "United Kingdom"),
        new CountryRow("C_NAMED", "XX", "UK"));
    List<CountryRow> elByIso = List.of(new CountryRow("C_GR", "GR", "Greece"),
        new CountryRow("C_EL", "EL", "El test"));

    assertEquals("C_OTHER", InvoiceInboxConfirmSeeds.countryId("UK", byIso));
    assertEquals("C_NAMED", InvoiceInboxConfirmSeeds.countryId("UK", byName));
    assertEquals("C_EL", InvoiceInboxConfirmSeeds.countryId("EL", elByIso));
  }

  @Test
  @DisplayName("ETP-6843: the address of a vendor printing UK is created in Great Britain, and the name still joins city and line")
  void theAddressBodyCarriesTheAliasCountry() throws Exception {
    try (MockedStatic<GoAccountResolver> accounts = mockStatic(GoAccountResolver.class);
        MockedStatic<GoFeatureFlags> flags = stubStructuredAddressFlag(false)) {
      accounts.when(GoAccountResolver::currentAccountEmail).thenReturn("acme@example.com");
      String countryId = InvoiceInboxConfirmSeeds.countryId("UK", withUkAndGreece());

      JSONObject body = InvoiceInboxConfirmSeeds.addressBody(new JSONObject()
          .put("address", "10 Downing Street").put("city", "London").put("country", "UK"), countryId);

      assertEquals("C_GB", body.getString("country"));
      assertEquals("London, 10 Downing Street", body.getString("name"));
    }
  }

  // ------------------------------------------------------------------ ETP-6843: location name separators

  /** The separators a cut must never leave at the end of a name (the TRAILING_SEPARATORS set). */
  private static final String NAME_SEPARATORS = " ,;:.-\u2013\u2014\t\r\n\f";

  @Test
  @DisplayName("ETP-6843: a cut that leaves \" - \" at the end drops it: the Las Rozas case")
  void aCutDropsTheDashItLeavesBehind() {
    String name = InvoiceInboxConfirmSeeds.locationName("Las Rozas (Madrid)",
        "Pol\u00edgono Industrial Las Rozas, Nave 4 - Calle Mayor");

    assertEquals("Las Rozas (Madrid), Pol\u00edgono Industrial Las Rozas, Nave 4", name);
    assertEquals(57, name.length());
  }

  @Test
  @DisplayName("ETP-6843: a city of 57 characters followed by \"- Calle\" leaves the city alone")
  void aCityThatLeavesOnlyADash() {
    String city = "c".repeat(57);

    assertEquals(city, InvoiceInboxConfirmSeeds.locationName(city, "- Calle"));
  }

  @Test
  @DisplayName("ETP-6843: a name that fits exactly 60 characters is never touched")
  void aNameOfExactly60IsKept() {
    String line52 = "a".repeat(52);

    String name = InvoiceInboxConfirmSeeds.locationName("Madrid", line52);

    assertEquals("Madrid, " + line52, name);
    assertEquals(60, name.length());
  }

  @Test
  @DisplayName("ETP-6843: a name that fits keeps its trailing period, dash and the like (only a cut strips them)")
  void aNameThatFitsIsNeverStripped() {
    assertEquals("Calle Mayor 5.", InvoiceInboxConfirmSeeds.locationName("", "Calle Mayor 5."));
    assertEquals("Madrid, Calle 5 -", InvoiceInboxConfirmSeeds.locationName("Madrid", "Calle 5 -"));
    assertEquals("Calle 5 \u2013", InvoiceInboxConfirmSeeds.locationName("", "Calle 5 \u2013"));
    assertEquals("Calle 5;", InvoiceInboxConfirmSeeds.locationName("", "Calle 5;"));
  }

  @Test
  @DisplayName("ETP-6843: whatever separator the cut leaves at the end (period, colon, semicolon, hyphen, en and em dash) is dropped")
  void everySeparatorIsDroppedAfterACut() {
    for (String separator : new String[] { " - ", " \u2013 ", " \u2014 ", "; ", ": ", ". ", ", ", "-",
        "\u2013", "\u2014", ";", ":", "." }) {
      // the 60-character cut ends exactly with the separator
      String head = "a".repeat(60 - separator.length());
      String line = head + separator + "bbbbbbbb";

      String name = InvoiceInboxConfirmSeeds.locationName("", line);

      assertEquals(head, name, "separator [" + separator + "]");
    }
  }

  @Test
  @DisplayName("ETP-6843: the name is never over 60 and never ends in a separator once cut, wherever the cut falls")
  void theCutNeverEndsInASeparatorNorExceeds60() {
    for (String separator : new String[] { " - ", " \u2013 ", " \u2014 ", ", ", "; ", ": ", ". ", " . - " }) {
      for (int prefix = 40; prefix <= 62; prefix++) {
        String line = "a".repeat(prefix) + separator + "b".repeat(20);
        for (String city : new String[] { "", "Madrid", "Las Rozas (Madrid)", "c".repeat(55) }) {
          String name = InvoiceInboxConfirmSeeds.locationName(city, line);

          assertTrue(name.length() <= 60, name.length() + " [" + city + "] " + prefix + separator);
          assertTrue(!name.isEmpty(), "never empty: there is a city or a line");
          assertTrue(NAME_SEPARATORS.indexOf(name.charAt(name.length() - 1)) < 0,
              "ends in a separator: [" + name + "] " + prefix + separator);
        }
      }
    }
  }

  @Test
  @DisplayName("ETP-6843: a line of only separators with no city names nothing, and the address falls back to the vendor name")
  void aLineOfSeparatorsFallsBackToTheVendorName() throws Exception {
    assertEquals("", InvoiceInboxConfirmSeeds.locationName("", "- - -"));
    assertEquals("", InvoiceInboxConfirmSeeds.locationName("", "\u2013 \u2014 ;"));
    assertEquals("Madrid", InvoiceInboxConfirmSeeds.locationName("Madrid", "- - -"));
    try (MockedStatic<GoAccountResolver> accounts = mockStatic(GoAccountResolver.class);
        MockedStatic<GoFeatureFlags> flags = stubStructuredAddressFlag(false)) {
      accounts.when(GoAccountResolver::currentAccountEmail).thenReturn("acme@example.com");

      JSONObject body = InvoiceInboxConfirmSeeds.addressBody(new JSONObject()
          .put("name", "Acme S.L.").put("address", "- - -").put("postalCode", "28001"), "C_ES");

      assertEquals("Acme S.L.", body.getString("name"));
    }
  }
}
