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
}
