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

package com.etendoerp.go.schemaforge.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The split of a printed address line into street, number and floor/door detail (ETP-6361). Pure
 * strings: no database.
 *
 * @covers com.etendoerp.go.schemaforge.util.AddressLineSplitter
 */
class AddressLineSplitterTest {

  private static void assertParts(String street, String number, String detail,
      AddressLineSplitter.Parts actual) {
    assertEquals(new AddressLineSplitter.Parts(street, number, detail), actual);
  }

  @Test
  @DisplayName("street then number")
  void streetThenNumber() {
    assertParts("C/ Ercilla", "18", "", AddressLineSplitter.split("C/ Ercilla 18"));
    assertParts("Calle Mayor", "45", "", AddressLineSplitter.split("Calle Mayor 45"));
    assertParts("Paseo de la Castellana", "200",
        "", AddressLineSplitter.split("Paseo de la Castellana, 200"));
    assertParts("Calle Mayor", "45B", "", AddressLineSplitter.split("Calle Mayor 45B"));
  }

  @Test
  @DisplayName("a floor or door fragment after the number goes to the detail")
  void floorFragment() {
    assertParts("Calle Mayor", "10", "2ºB", AddressLineSplitter.split("Calle Mayor 10, 2ºB"));
    assertParts("Calle Mayor", "10", "piso 2", AddressLineSplitter.split("Calle Mayor 10 piso 2"));
    assertParts("Calle Mayor", "10", "3ª izq", AddressLineSplitter.split("Calle Mayor 10, 3ª izq"));
  }

  @Test
  @DisplayName("a number inside the street name is not taken for the building number")
  void numberInsideTheName() {
    assertParts("Avenida 9 de Julio", "1234", "", AddressLineSplitter.split("Avenida 9 de Julio 1234"));
    assertParts("Calle 5 de Mayo", "10", "", AddressLineSplitter.split("Calle 5 de Mayo 10"));
    assertParts("Calle 5 de Mayo", "", "", AddressLineSplitter.split("Calle 5 de Mayo"));
  }

  @Test
  @DisplayName("a number range stays whole")
  void numberRange() {
    assertParts("Carrer de Balmes", "12-14", "", AddressLineSplitter.split("Carrer de Balmes 12-14"));
    assertParts("Calle Sol", "12/14", "", AddressLineSplitter.split("Calle Sol 12/14"));
  }

  @Test
  @DisplayName("postal code and city read separately are stripped from the end of the line")
  void localityStrip() {
    assertParts("Calle Alcalá", "120", "",
        AddressLineSplitter.split("Calle Alcalá 120, 28009 Madrid", "28009", "Madrid"));
    // A street named after the city is kept: no delimiter and no postal code before it.
    assertParts("Calle Madrid", "", "", AddressLineSplitter.split("Calle Madrid", "28009", "Madrid"));
    // Locality that is not in the line changes nothing.
    assertParts("Calle Mayor", "45", "",
        AddressLineSplitter.split("Calle Mayor 45", "28009", "Madrid"));
  }

  @Test
  @DisplayName("s/n drops the marker and leaves the number blank")
  void withoutNumberMarker() {
    assertParts("Calle Mayor", "", "", AddressLineSplitter.split("Calle Mayor s/n"));
    assertParts("Calle Mayor", "", "", AddressLineSplitter.split("Calle Mayor, S/N"));
  }

  @Test
  @DisplayName("number first, except when the street name starts with a connector")
  void numberFirst() {
    assertParts("Main Street", "45", "", AddressLineSplitter.split("45 Main Street"));
    assertParts("25 de Mayo", "", "", AddressLineSplitter.split("25 de Mayo"));
    assertParts("5 del Pilar", "", "", AddressLineSplitter.split("5 del Pilar"));
  }

  @Test
  @DisplayName("a line that does not fit any shape is left whole in the street")
  void unsplittable() {
    assertParts("Calle Mayor 10 B", "", "", AddressLineSplitter.split("Calle Mayor 10 B"));
    assertParts("Polígono Industrial Norte", "", "",
        AddressLineSplitter.split("Polígono Industrial Norte"));
  }

  @Test
  @DisplayName("blank, null and number-only inputs")
  void edgeCases() {
    assertParts("", "", "", AddressLineSplitter.split(null));
    assertParts("", "", "", AddressLineSplitter.split("   "));
    assertParts("", "", "", AddressLineSplitter.split(null, "28001", "Madrid"));
    assertParts("123", "", "", AddressLineSplitter.split("123"));
    assertParts("s/n", "", "", AddressLineSplitter.split("s/n"));
    assertParts("Calle Mayor", "45", "", AddressLineSplitter.split("  Calle Mayor   45  "));
  }

  @Test
  @DisplayName("ETP-6843: ordinary addresses keep splitting as before")
  void ordinaryAddressesRegression() {
    assertParts("Calle Mayor", "12", "", AddressLineSplitter.split("Calle Mayor, 12"));
    assertParts("Calle Mayor", "12", "", AddressLineSplitter.split("Calle Mayor 12"));
    assertParts("Calle Industria", "12", "",
        AddressLineSplitter.split("Calle Industria 12, 39600 Malia\u00f1o", "39600", "Malia\u00f1o"));
    assertParts("Avda. de la Constituci\u00f3n", "", "",
        AddressLineSplitter.split("Avda. de la Constituci\u00f3n s/n"));
    assertParts("Calle Mayor", "10", "2\u00baB", AddressLineSplitter.split("Calle Mayor 10, 2\u00baB"));
    assertParts("Paseo", "3", "1\u00baA", AddressLineSplitter.split("Paseo 3 1\u00baA"));
    assertParts("Pol\u00edgono La Cerrada, parcela", "9", "",
        AddressLineSplitter.split("Pol\u00edgono La Cerrada, parcela, 9"));
  }

  @Test
  @DisplayName("ETP-6843 CP-19: a kilometre marker at the end of the line splits nothing: the whole line is the street")
  void aKilometreMarkerSplitsNothing() {
    for (String line : new String[] { "Ruta Provincial 15 km 29,5", "Ruta 8 km 50", "Ruta 8 - km 50",
        "Ruta 8 KM. 50.5", "Ruta 8 km50", "Ruta 8 km. 50", "Ruta 8, Km 50", "Ruta 8 Km. 12,75" }) {
      assertParts(line, "", "", AddressLineSplitter.split(line));
    }
  }

  @Test
  @DisplayName("ETP-6843 CP-19: the postal code and city are stripped before the kilometre marker is looked for")
  void aKilometreLineWithPostalCodeAndCity() {
    assertParts("Ruta Provincial 15 km 29,5", "", "", AddressLineSplitter.split(
        "Ruta Provincial 15 km 29,5, 5507 Agrelo", "5507", "Agrelo"));
    assertParts("Ruta 8 km 50", "", "", AddressLineSplitter.split("Ruta 8 km 50 5507 Agrelo", "5507", "Agrelo"));
  }

  @Test
  @DisplayName("ETP-6843 CP-19: what looks like a km marker but is not one keeps its ordinary split")
  void notAKilometreMarker() {
    // "km" must be a whole word, and the number must come after it
    assertParts("Pokm", "3", "", AddressLineSplitter.split("Pokm 3"));
    AddressLineSplitter.Parts notMarker = AddressLineSplitter.split("Ruta 8 5 km");
    assertEquals("", notMarker.number(), "no number is taken from a line that ends in km");
  }

  @Test
  @DisplayName("a line that is only a kilometre marker is whole too: street \"km 5\", number empty")
  void aLoneKilometreMarkerIsTheWholeStreet() {
    assertParts("km 5", "", "", AddressLineSplitter.split("km 5"));
    assertParts("Km. 12,5", "", "", AddressLineSplitter.split("Km. 12,5"));
  }

  @Test
  @DisplayName("ETP-6843: a lone comma between two digits is a decimal mark, the line is not split")
  void decimalCommaIsNotASeparator() {
    assertParts("Calle Mayor 12,5", "", "", AddressLineSplitter.split("Calle Mayor 12,5"));
    // a comma followed by a space is still a separator
    assertParts("Calle Mayor", "12", "", AddressLineSplitter.split("Calle Mayor, 12"));
  }

  // ------------------------------------------------------------------ ETP-6843 CP-30b

  @Test
  @DisplayName("ETP-6843 CP-30b: the QA line splits at the explicit number marker, the building goes to the detail")
  void theQaLineSplitsAtTheMarker() {
    AddressLineSplitter.Parts parts = AddressLineSplitter.split("Avenida de los Castros, número 41, "
        + "Edificio Interfacultativo, planta 3, 39005 Santander", "39005", "Santander");

    assertParts("Avenida de los Castros", "41", "Edificio Interfacultativo, planta 3", parts);
    assertEquals(35, parts.detail().length(), "the detail fills the Building Name column exactly");
  }

  @Test
  @DisplayName("ETP-6843 CP-30b: a floor fragment after a real number is still the detail")
  void aFloorAfterTheRealNumber() {
    assertParts("Calle Mayor", "10", "2ºB", AddressLineSplitter.split("Calle Mayor 10, 2ºB"));
    assertParts("Calle Mayor", "10", "planta 3", AddressLineSplitter.split("Calle Mayor 10, planta 3"));
    assertParts("Calle Mayor", "7", "2ºA", AddressLineSplitter.split("Calle Mayor No. 7, 2ºA"));
    assertParts("Calle X", "10", "2ºB", AddressLineSplitter.split("Calle X nº 10, 2ºB"));
  }

  @Test
  @DisplayName("ETP-6843 CP-30b: a number right after a floor or door word is never the house number")
  void aNumberAfterAFloorWordIsNotTheHouseNumber() {
    assertParts("Calle Mayor planta 3", "", "", AddressLineSplitter.split("Calle Mayor planta 3"));
    assertParts("Calle Mayor, planta 3", "", "", AddressLineSplitter.split("Calle Mayor, planta 3"));
    assertParts("Calle Mayor piso 2", "", "", AddressLineSplitter.split("Calle Mayor piso 2"));
    assertParts("Calle Mayor puerta 4", "", "", AddressLineSplitter.split("Calle Mayor puerta 4"));
    assertParts("Calle Mayor, esc. 2", "", "", AddressLineSplitter.split("Calle Mayor, esc. 2"));
  }

  @Test
  @DisplayName("ETP-6843 CP-30b: a kilometre line is still whole, and the km rule is tried before the marker rule")
  void theKilometreRuleStillComesFirst() {
    assertParts("Ruta Provincial 15 km 29,5", "", "", AddressLineSplitter.split("Ruta Provincial 15 km 29,5"));
    assertParts("Ruta 8 nº 5 km 50", "", "", AddressLineSplitter.split("Ruta 8 nº 5 km 50"));
  }

  @Test
  @DisplayName("ETP-6843 CP-30b: the marker rule keeps a floor of the detail with the building")
  void theMarkerKeepsTheWholeDetail() {
    assertParts("Avda. Principe de Asturias", "5", "Edificio Norte, 3ª planta", AddressLineSplitter.split(
        "Avda. Principe de Asturias nº 5, Edificio Norte, 3ª planta"));
  }

  @Test
  @DisplayName("ETP-6843 CP-30b: every marker spelling, any case, with or without the dot and the accent")
  void everyMarkerSpelling() {
    for (String marker : new String[] { "número", "numero", "num", "núm", "nº", "n.º", "n°", "NÚMERO",
        "Numero", "NUM", "Núm", "Nº", "N.º", "N°", "num.", "núm.", "No." }) {
      String line = "Calle Mayor " + marker + " 7";
      assertParts("Calle Mayor", "7", "", AddressLineSplitter.split(line));
      assertParts("Calle Mayor", "7", "Bajo", AddressLineSplitter.split(line + ", Bajo"));
    }
  }

  @Test
  @DisplayName("ETP-6843 CP-30b: a comma before the marker is dropped with it")
  void aCommaBeforeTheMarker() {
    assertParts("Calle Mayor", "7", "", AddressLineSplitter.split("Calle Mayor, nº 7"));
    assertParts("Calle Mayor", "7", "", AddressLineSplitter.split("Calle Mayor , número 7"));
  }

  @Test
  @DisplayName("ETP-6843 CP-30b: a bare \"no\" is a word, not a number marker")
  void aBareNoIsNotAMarker() {
    AddressLineSplitter.Parts parts = AddressLineSplitter.split("Calle no 3");

    assertEquals("Calle no", parts.street(), "the word stays in the street");
    assertEquals("3", parts.number());
    assertEquals("", parts.detail());
    assertParts("Calle no Mayor", "", "", AddressLineSplitter.split("Calle no Mayor"));
  }

  @Test
  @DisplayName("ETP-6843 CP-30b: a marker without a number after it, or with nothing before it, is not a marker")
  void aMarkerNeedsANumberAndAStreet() {
    assertParts("Calle Mayor nº", "", "", AddressLineSplitter.split("Calle Mayor nº"));
    assertParts("Calle Mayor número Uno", "", "", AddressLineSplitter.split("Calle Mayor número Uno"));
    // nothing before the marker: the marker rule gives up and the trailing-number rule decides, as before
    assertParts("nº", "7", "", AddressLineSplitter.split("nº 7"));
  }

  @Test
  @DisplayName("ETP-6843 CP-30b: after the number, a postal-code-like token that was not stripped keeps the line whole")
  void anUnstrippedPostalCodeAfterTheMarker() {
    assertParts("Calle Mayor nº 7, 28009 Madrid", "", "", AddressLineSplitter.split("Calle Mayor nº 7, 28009 Madrid"));
    // the same line with the locality given is split normally
    assertParts("Calle Mayor", "7", "", AddressLineSplitter.split("Calle Mayor nº 7, 28009 Madrid", "28009", "Madrid"));
  }

  @Test
  @DisplayName("ETP-6843 CP-30b: a detail longer than the Building Name column leaves the line whole")
  void aTooLongDetailLeavesTheLineWhole() {
    String line = "Calle Mayor nº 7, Edificio con un nombre larguisimo de verdad";
    assertTrue(line.length() > 60 - 1 && line.length() < 70, "fixture length " + line.length());

    assertParts(line, "", "", AddressLineSplitter.split(line));
    assertParts("Calle Mayor", "7", "Edificio con un nombre largo", AddressLineSplitter.split(
        "Calle Mayor nº 7, Edificio con un nombre largo"));
  }

  @Test
  @DisplayName("ETP-6843 CP-30b: a street over 60 characters is cut at the last blank and the rest becomes the detail")
  void anOverflowingStreetIsCutAtTheLastBlank() {
    String street = "Calle " + "x".repeat(47);
    String rest = "Interfacultativo planta tres uno";
    String line = street + " " + rest;
    assertEquals(53, street.length());
    assertEquals(32, rest.length());
    assertEquals(86, line.length());

    assertParts(street, "", rest, AddressLineSplitter.split(line));
  }

  @Test
  @DisplayName("ETP-6843 CP-30b: the overflow cut prefers the last comma to a blank, and appends to an existing detail")
  void anOverflowingStreetIsCutAtTheLastComma() {
    String street = "Calle " + "x".repeat(40);
    String line = street + ", Edificio Sur " + "y".repeat(10);

    assertParts(street, "", "Edificio Sur " + "y".repeat(10), AddressLineSplitter.split(line));

    // a number and detail already found: the cut remainder goes in front of the detail
    assertParts("Calle " + "x".repeat(50), "5", "Parque Norte, planta 3", AddressLineSplitter.split(
        "Calle " + "x".repeat(50) + " Parque Norte nº 5, planta 3"));
  }

  @Test
  @DisplayName("ETP-6843 CP-30b: when the remainder does not fit the Building Name the line is left whole")
  void anOverflowThatDoesNotFitIsLeftWhole() {
    String line = "Calle " + "a".repeat(35) + "," + "b".repeat(38);
    assertEquals(80, line.length());

    assertParts(line, "", "", AddressLineSplitter.split(line));
  }

  @Test
  @DisplayName("ETP-6843 CP-30b: the overflow cut never goes inside a word")
  void theOverflowNeverCutsInsideAWord() {
    String oneWord = "x".repeat(70);
    assertParts(oneWord, "", "", AddressLineSplitter.split(oneWord));

    String line = "Calle " + "x".repeat(40) + " " + "y".repeat(30);
    AddressLineSplitter.Parts parts = AddressLineSplitter.split(line);
    assertEquals("Calle " + "x".repeat(40), parts.street());
    assertEquals("y".repeat(30), parts.detail());
  }

  @Test
  @DisplayName("ETP-6843 CP-30b: a street that fits is never touched by the overflow rule")
  void aFittingStreetIsNotTouched() {
    String exactly = "Calle " + "x".repeat(54);
    assertEquals(60, exactly.length());
    assertParts(exactly, "", "", AddressLineSplitter.split(exactly));
  }

  @Test
  @DisplayName("ETP-6843 CP-30b: a hostile line is split in linear time (300k commas, long digit and blank runs)")
  void hostileInputIsLinear() {
    String commas = "Calle Mayor" + ",".repeat(300_000) + " 5";
    String digits = "1 ".repeat(150_000) + "nº 3";
    String markers = "nº 1 ".repeat(60_000);
    String blanks = "Calle" + " ".repeat(300_000) + "nº" + " ".repeat(300_000) + "5";
    String noBlank = "9".repeat(300_000);

    assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
      for (String input : new String[] { commas, digits, markers, blanks, noBlank }) {
        AddressLineSplitter.split(input);
        AddressLineSplitter.split(input, "28009", "Madrid");
      }
    });
  }
}
