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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The address a linked vendor with no location would be created with at confirm (ETP-6843 CP-01),
 * built from what the document prints with the rules of a new vendor's address.
 *
 * @covers com.etendoerp.go.schemaforge.ocr.InboxAddressDraft
 */
class InboxAddressDraftTest {

  private static JSONObject printed() throws Exception {
    return new JSONObject().put("name", "Acme").put("taxId", "B81639719")
        .put("address", " Calle Mayor 45 ").put("postalCode", "28001").put("city", "Madrid")
        .put("country", "ES").put("email", "a@acme.es").put("phone", "600");
  }

  @Test
  @DisplayName("a document is worth a draft when it prints any of the address, postal code, city or country")
  void usableWhenAnyPartIsPrinted() throws Exception {
    assertTrue(InboxAddressDraft.usable(new JSONObject().put("address", "Calle 1")));
    assertTrue(InboxAddressDraft.usable(new JSONObject().put("postalCode", "28001")));
    assertTrue(InboxAddressDraft.usable(new JSONObject().put("city", "Madrid")));
    assertTrue(InboxAddressDraft.usable(new JSONObject().put("country", "ES")));
    assertTrue(InboxAddressDraft.usable(new JSONObject().put("countryName", "Espa\u00f1a")));
    assertFalse(InboxAddressDraft.usable(new JSONObject().put("address", "  ").put("city", "")));
    assertFalse(InboxAddressDraft.usable(new JSONObject().put("name", "Acme").put("email", "a@b.c")));
    assertFalse(InboxAddressDraft.usable(new JSONObject()));
    assertFalse(InboxAddressDraft.usable(null));
  }

  @Test
  @DisplayName("flag off: the printed address keys, trimmed, the line whole; nothing else of the vendor")
  void flagOffKeepsTheLineWhole() throws Exception {
    JSONObject draft = InboxAddressDraft.from(printed(), false);

    assertEquals("Calle Mayor 45", draft.getString("address"));
    assertEquals("28001", draft.getString("postalCode"));
    assertEquals("Madrid", draft.getString("city"));
    assertEquals("ES", draft.getString("country"));
    assertFalse(draft.has("buildingNumber"));
    assertFalse(draft.has("buildingName"));
    for (String foreign : new String[] { "name", "taxId", "email", "phone" }) {
      assertFalse(draft.has(foreign), foreign + " is not part of the address");
    }
  }

  @Test
  @DisplayName("blank values are left out, so the draft only holds what is printed")
  void blankValuesAreLeftOut() throws Exception {
    JSONObject draft = InboxAddressDraft.from(new JSONObject().put("address", "Calle 1")
        .put("postalCode", "  ").put("city", "").put("region", " "), false);

    assertEquals(1, draft.length(), draft.toString());
    assertEquals("Calle 1", draft.getString("address"));
  }

  @Test
  @DisplayName("flag on: the line is split into street and building number, as for a new vendor")
  void flagOnSplitsTheLine() throws Exception {
    JSONObject draft = InboxAddressDraft.from(printed(), true);

    assertEquals("Calle Mayor", draft.getString("address"));
    assertEquals("45", draft.getString("buildingNumber"));
    assertFalse(draft.has("buildingName"));
  }

  @Test
  @DisplayName("flag on: a floor fragment goes to the building name, the locality at the end of the line is stripped")
  void flagOnSendsTheFloorToTheBuildingName() throws Exception {
    JSONObject floor = InboxAddressDraft.from(new JSONObject()
        .put("address", "Calle Mayor 10, 2\u00baB").put("city", "Madrid"), true);
    JSONObject locality = InboxAddressDraft.from(new JSONObject()
        .put("address", "Calle Alcal\u00e1 120, 28009 Madrid").put("postalCode", "28009")
        .put("city", "Madrid"), true);

    assertEquals("Calle Mayor", floor.getString("address"));
    assertEquals("10", floor.getString("buildingNumber"));
    assertEquals("2\u00baB", floor.getString("buildingName"));
    assertEquals("Calle Alcal\u00e1", locality.getString("address"));
    assertEquals("120", locality.getString("buildingNumber"));
  }

  @Test
  @DisplayName("flag on: a line with no number stays the whole street, no number is invented")
  void flagOnWithoutANumber() throws Exception {
    JSONObject draft = InboxAddressDraft.from(new JSONObject().put("address", "Calle Mayor"), true);

    assertEquals("Calle Mayor", draft.getString("address"));
    assertFalse(draft.has("buildingNumber"));
  }

  @Test
  @DisplayName("flag on: a number or a building name already read is never split again")
  void anExplicitNumberOrNameIsNotSplit() throws Exception {
    JSONObject withNumber = InboxAddressDraft.from(new JSONObject()
        .put("address", "Calle Mayor 45").put("buildingNumber", "7B"), true);
    JSONObject withName = InboxAddressDraft.from(new JSONObject()
        .put("address", "Calle Mayor 45").put("buildingName", "Torre Norte"), true);

    assertEquals("Calle Mayor 45", withNumber.getString("address"));
    assertEquals("7B", withNumber.getString("buildingNumber"));
    assertEquals("Calle Mayor 45", withName.getString("address"));
    assertEquals("Torre Norte", withName.getString("buildingName"));
    assertFalse(withName.has("buildingNumber"));
  }

  @Test
  @DisplayName("an ordinary street and number keeps resolving the same way with the flag on (regression)")
  void ordinaryAddressesAreUnchanged() throws Exception {
    JSONObject draft = InboxAddressDraft.from(new JSONObject().put("address", "C/ Ercilla 18"), true);

    assertEquals("C/ Ercilla", draft.getString("address"));
    assertEquals("18", draft.getString("buildingNumber"));
  }

  @Test
  @DisplayName("ETP-6843 CP-19: flag on, a line ending in a kilometre marker is not split (no number is invented)")
  void aKilometreLineIsNotSplit() throws Exception {
    JSONObject draft = InboxAddressDraft.from(new JSONObject()
        .put("address", "Ruta Provincial 15 km 29,5").put("city", "Agrelo").put("postalCode", "5507"), true);

    assertEquals("Ruta Provincial 15 km 29,5", draft.getString("address"));
    assertFalse(draft.has("buildingNumber"));
    assertFalse(draft.has("buildingName"));
  }

  @Test
  @DisplayName("flag on and no address line: nothing to split, only the other printed parts")
  void noLineNoSplit() throws Exception {
    JSONObject draft = InboxAddressDraft.from(new JSONObject().put("city", "Oslo")
        .put("country", "NO"), true);

    assertEquals(2, draft.length());
    assertFalse(draft.has("address"));
    assertFalse(draft.has("buildingNumber"));
  }

  @Test
  @DisplayName("region and country names travel in the draft, so the region the reader found is kept")
  void regionAndCountryNamesAreKept() throws Exception {
    JSONObject draft = InboxAddressDraft.from(new JSONObject().put("address", "Calle 1")
        .put("countryName", "Argentina").put("region", "R1").put("regionName", "Mendoza")
        .put("address2", "Piso 3"), false);

    assertEquals("Argentina", draft.getString("countryName"));
    assertEquals("R1", draft.getString("region"));
    assertEquals("Mendoza", draft.getString("regionName"));
    assertEquals("Piso 3", draft.getString("address2"));
  }
}
