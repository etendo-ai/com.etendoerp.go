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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * ETP-6361: what a new vendor still lacks to get an address on confirm, judged with the rule the
 * confirm enforces, and the localizable failure the confirm records for it.
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxAddressGap
 */
class InvoiceInboxAddressGapTest {

  private static final List<InvoiceInboxConfirmSeeds.CountryRow> COUNTRIES = List.of(
      new InvoiceInboxConfirmSeeds.CountryRow("C_ES", "ES", "Spain"),
      new InvoiceInboxConfirmSeeds.CountryRow("C_FR", "FR", "France"));

  private static InvoiceInboxAddressGap gap(String extracted, boolean structured)
      throws Exception {
    return InvoiceInboxAddressGap.of(new JSONObject(extracted), structured, () -> COUNTRIES);
  }

  @Test
  @DisplayName("structured: street, city and country are all required; the building number is not")
  void structuredRule() throws Exception {
    assertNull(gap("{address:'Calle 1',city:'Madrid'}", true));
    assertNull(gap("{address:'Calle 1',city:'Paris',country:'France'}", true));
    assertEquals(List.of("address", "city"), gap("{buildingNumber:'4'}", true).fields());
    assertEquals(List.of("city"), gap("{address:'Calle 1',postalCode:'28001'}", true).fields());
    assertEquals(List.of("address"), gap("{city:'Madrid',postalCode:'28001'}", true).fields());
    assertEquals(List.of("countryName"),
        gap("{address:'Calle 1',city:'Oslo',countryName:'Norway'}", true).fields());
    assertTrue(gap("{city:'Madrid'}", true).requireAll());
  }

  @Test
  @DisplayName("structured: with no Spain in the list the blank country cannot be resolved, as the confirm")
  void structuredBlankCountryWithoutSpain() throws Exception {
    InvoiceInboxAddressGap gap = InvoiceInboxAddressGap.of(
        new JSONObject("{address:'Calle 1',city:'Madrid'}"), true,
        () -> List.of(new InvoiceInboxConfirmSeeds.CountryRow("C_FR", "FR", "France")));

    assertEquals(List.of("countryName"), gap.fields());
  }

  @Test
  @DisplayName("flag off: any of address, postal code, city or country is enough, as before")
  void flatRule() throws Exception {
    assertNull(gap("{postalCode:'28001',city:'Madrid'}", false));
    assertNull(gap("{address:'Calle 1'}", false));
    InvoiceInboxAddressGap none = gap("{name:'Acme'}", false);
    assertEquals(List.of("address", "postalCode", "city", "countryName"), none.fields());
    assertEquals(false, none.requireAll());
    assertEquals(List.of("countryName"), gap("{city:'Oslo',country:'Norway'}", false).fields());
  }

  @Test
  @DisplayName("ETP-6361: a country given as id:<valid id> counts as resolved; an unknown marker or a bare id stays missing (both rules)")
  void aCountryGivenAsIdMarkerIsResolved() throws Exception {
    assertNull(gap("{address:'Calle 1',city:'Paris',countryName:'id:C_FR'}", true));
    assertNull(gap("{city:'Paris',countryName:'id:C_FR'}", false));
    assertEquals(List.of("countryName"),
        gap("{address:'Calle 1',city:'Paris',countryName:'id:C_XX'}", true).fields());
    assertEquals(List.of("countryName"),
        gap("{city:'Paris',countryName:'id:C_XX'}", false).fields());
    assertEquals(List.of("countryName"),
        gap("{address:'Calle 1',city:'Paris',countryName:'C_FR'}", true).fields());
    assertEquals(List.of("countryName"),
        gap("{city:'Paris',countryName:'C_FR'}", false).fields());
  }

  @Test
  @DisplayName("the detail is {structured, require, fields}")
  void detailShape() throws Exception {
    JSONObject json = gap("{city:'Madrid'}", true).toJson();

    assertEquals(true, json.getBoolean("structured"));
    assertEquals("all", json.getString("require"));
    assertEquals("[\"address\"]", json.getJSONArray("fields").toString());
    assertEquals("any", gap("{}", false).toJson().getString("require"));
  }

  @Test
  @DisplayName("a null extracted block is a vendor with nothing printed")
  void nullExtracted() {
    assertNotNull(InvoiceInboxAddressGap.of(null, true, () -> COUNTRIES));
    assertNotNull(InvoiceInboxAddressGap.of(null, false, () -> COUNTRIES));
  }

  @Test
  @DisplayName("the confirm failure is a code with the fields, no raw English field names")
  void failure() throws Exception {
    InvoiceInboxFailureDetail.Detail detail = gap("{buildingNumber:'4'}", true).failure();

    assertEquals("vendor_address_incomplete", detail.code());
    assertEquals(List.of("address", "city"), detail.params().get("fields"));
    assertEquals("all", detail.params().get("require"));
    assertEquals(InvoiceInboxMessages.text(InvoiceInboxMessages.VENDOR_ADDRESS_INCOMPLETE),
        detail.text());
  }

  @Test
  @DisplayName("the address handler's payload keys and its text map to the review's keys")
  void handlerRefusalMapping() {
    assertEquals(List.of("streetName", "cityName", "country"),
        InvoiceInboxAddressGap.requiredIn("Missing required field(s): streetName, cityName, country"));
    assertTrue(InvoiceInboxAddressGap.requiredIn("Field(s) exceed maximum length: streetName")
        .isEmpty());
    assertTrue(InvoiceInboxAddressGap.requiredIn(null).isEmpty());

    InvoiceInboxFailureDetail.Detail detail = InvoiceInboxAddressGap.incomplete(
        List.of("streetName", "cityName", "country", "other"));

    assertEquals("vendor_address_incomplete", detail.code());
    assertEquals(List.of("address", "city", "countryName", "other"), detail.params().get("fields"));
  }

  // ------------------------------------------------------------------ ETP-6843: UK / EL aliases

  private static final List<InvoiceInboxConfirmSeeds.CountryRow> WITH_UK = List.of(
      new InvoiceInboxConfirmSeeds.CountryRow("C_ES", "ES", "Spain"),
      new InvoiceInboxConfirmSeeds.CountryRow("C_GB", "GB", "United Kingdom"),
      new InvoiceInboxConfirmSeeds.CountryRow("C_GR", "GR", "Greece"));

  private static InvoiceInboxAddressGap gapWith(List<InvoiceInboxConfirmSeeds.CountryRow> countries,
      String extracted, boolean structured) throws Exception {
    return InvoiceInboxAddressGap.of(new JSONObject(extracted), structured, () -> countries);
  }

  @Test
  @DisplayName("ETP-6843: a printed or typed UK / EL is no longer reported as a missing countryName (both rules)")
  void aliasCountriesAreResolved() throws Exception {
    for (String printed : new String[] { "UK", "uk", "U.K.", " UK ", "EL" }) {
      assertNull(gapWith(WITH_UK, "{address:'Calle 1',city:'London',country:'" + printed + "'}", true),
          printed);
      assertNull(gapWith(WITH_UK, "{address:'Calle 1',city:'London',countryName:'" + printed + "'}", true),
          printed);
      assertNull(gapWith(WITH_UK, "{city:'London',country:'" + printed + "'}", false), printed);
      assertNull(gapWith(WITH_UK, "{city:'London',countryName:'" + printed + "'}", false), printed);
    }
  }

  @Test
  @DisplayName("ETP-6843: UK stays missing when the tenant has no Great Britain, and a longer text ending in UK stays missing")
  void aliasStillMissingWhenUnresolvable() throws Exception {
    assertEquals(List.of("countryName"),
        gap("{address:'Calle 1',city:'London',country:'UK'}", true).fields());
    assertEquals(List.of("countryName"), gap("{city:'London',country:'UK'}", false).fields());
    assertEquals(List.of("countryName"),
        gapWith(WITH_UK, "{address:'Calle 1',city:'London',country:'Buenos Aires, UK'}", true).fields());
    assertEquals(List.of("countryName"),
        gapWith(WITH_UK, "{address:'Calle 1',city:'London',country:'UKR'}", true).fields());
  }
}
