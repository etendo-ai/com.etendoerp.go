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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The number guard of the catalog preselection: two similar product texts with different numbers or
 * codes are not the same product.
 *
 * @covers com.etendoerp.go.schemaforge.ocr.InboxNumberGuard
 */
class InboxNumberGuardTest {

  private static void incompatible(String description, String name) {
    assertFalse(InboxNumberGuard.compatible(description, name), description + " / " + name);
    assertFalse(InboxNumberGuard.compatible(name, description), name + " / " + description);
  }

  private static void compatible(String description, String name) {
    assertTrue(InboxNumberGuard.compatible(description, name), description + " / " + name);
    assertTrue(InboxNumberGuard.compatible(name, description), name + " / " + description);
  }

  @Test
  @DisplayName("different codes (letters and digits mixed) are incompatible: A7 / A4, 500ml / 330ml")
  void differentCodes() {
    incompatible("Archivadores A7", "Archivadores A4");
    incompatible("Etiquetas 330ml", "Etiquetas 500ml");
    incompatible("Lote RELEASE J629", "Lote RELEASE J630");
  }

  @Test
  @DisplayName("a code on one side only is a difference: 500ml against nothing")
  void codeOnOneSideOnly() {
    incompatible("Etiquetas 500ml", "Etiquetas");
    incompatible("Archivadores A4", "Archivadores");
  }

  @Test
  @DisplayName("digit-only tokens that differ on both sides are incompatible: 0,5 / 0,7 and 74x76 / 76x76")
  void differentPlainNumbers() {
    incompatible("Portaminas 0,5 mm", "Portaminas 0,7 mm");
    incompatible("Notas 74 x 76", "Notas 76 x 76");
    incompatible("Tornillo 8", "Tornillo 9");
  }

  @Test
  @DisplayName("single letters that differ on both sides are incompatible: talla M / talla L, Widget A / Widget B")
  void differentSingleLetters() {
    incompatible("Camiseta talla M", "Camiseta talla L");
    incompatible("Widget A", "Widget B");
  }

  @Test
  @DisplayName("a plain number or single letter on one side only does not block: Cerveza pack 12 / Cerveza")
  void plainNumberOnOneSideOnly() {
    compatible("Cerveza pack 12", "Cerveza");
    compatible("Camiseta talla M", "Camiseta");
    compatible("Notas 76 x 76", "Notas adhesivas");
  }

  @Test
  @DisplayName("the same numbers and codes are compatible, whatever the other words")
  void sameNumbers() {
    compatible("Archivadores A4", "Archivadores A4 lomo ancho");
    compatible("Notas 76 x 76", "Notas adhesivas 76 x 76");
    compatible("Etiquetas 500ml", "Etiquetas autoadhesivas 500ML");
    compatible("Cerveza", "Cerveza");
  }

  @Test
  @DisplayName("case and accents do not matter")
  void caseAndAccentsAreIgnored() {
    compatible("ARCHIVADORES a4", "archivadores A4");
    compatible("Camión talla M", "CAMION TALLA m");
    incompatible("ÁRBOL A7", "arbol a4");
  }

  @Test
  @DisplayName("documented false positive: 0,5 and 0,50 read as different digit tokens")
  void trailingZeroIsAKnownFalsePositive() {
    assertFalse(InboxNumberGuard.compatible("Portaminas 0,5 mm", "Portaminas 0,50 mm"));
  }

  @Test
  @DisplayName("documented false positive: a unit spaced from its number (500 ml) is not the code 500ml")
  void spacedUnitIsAKnownFalsePositive() {
    assertFalse(InboxNumberGuard.compatible("Etiquetas 500ml", "Etiquetas 500 ml"));
  }

  @Test
  @DisplayName("blank or null texts have no numbers: compatible")
  void blankTexts() {
    compatible("", "Cerveza");
    assertTrue(InboxNumberGuard.compatible(null, null));
  }
}
