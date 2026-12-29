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

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.etendoerp.go.schemaforge.ocr.OcrLookups.Address;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.AddressState;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.Candidate;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.Duplicates;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.HistoryProduct;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.Party;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.RegionRef;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.ScoredParty;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.TaxAnswer;

/**
 * A scripted {@link OcrLookups} for the inbox matcher tests: answers what a test configures and
 * records what it was asked, so a test can assert both the rule applied and the lookups it did not
 * need to make. Test support, not a test.
 */
final class InboxFakeLookups implements OcrLookups {

  /** Vendors by the cleaned tax id they are asked with. */
  final Map<String, List<Party>> byTaxId = new HashMap<>();
  /** Vendors the name search returns, whatever the text. */
  List<Party> byName = new ArrayList<>();
  /** The tax id stored for each vendor id. */
  final Map<String, String> storedTaxIds = new HashMap<>();
  Address address = new Address(AddressState.PRESENT, "LOC1");
  /** Whether the vendor has any active location, whatever its flags (ETP-6843 CP-01); the lookups' own default. */
  boolean hasActiveLocation = true;
  Duplicates duplicates = new Duplicates(true, List.of());
  /** One list of candidates per line description, in line order. */
  List<List<Candidate>> products = new ArrayList<>();
  Optional<List<List<HistoryProduct>>> history = Optional.empty();
  String historyVendor;
  /** The history by proximity (ETP-6364), one list per asked description; empty means no memory. */
  Optional<List<List<HistoryProduct>>> near = Optional.empty();
  /** The (vendor, descriptions) of each proximity ask, one entry per ask. */
  final List<String> nearAsks = new ArrayList<>();
  /** Vendors the whole-name similarity search returns, whatever the text (ETP-6361). */
  List<ScoredParty> similar = new ArrayList<>();
  /** The (name, floor, limit) of each similarity search. */
  final List<String> similarAsks = new ArrayList<>();
  /** The limit each product search was asked with, one entry per search. */
  final List<Integer> productLimits = new ArrayList<>();
  /** Regions by id (ETP-6361). */
  final Map<String, RegionRef> regions = new HashMap<>();
  /** The country id each printed country resolves to; a text not in the map resolves to none. */
  final Map<String, String> countriesByPrinted = new HashMap<>();
  /** The ISO code and EU flag each printed country resolves to; a text not in the map resolves to none. */
  final Map<String, CountryFacts> countryFacts = new HashMap<>();

  @Override
  public Optional<List<List<HistoryProduct>>> productHistory(String vendorId,
      List<String> descriptions) {
    historyVendor = vendorId;
    return history;
  }

  @Override
  public Optional<List<List<HistoryProduct>>> productHistoryNear(String vendorId,
      List<String> descriptions) {
    nearAsks.add(vendorId + "|" + descriptions);
    return near;
  }
  /** The tax answer for each requested rate (key: plain string of the rate, "" for no rate). */
  final Map<String, TaxAnswer> taxByRate = new HashMap<>();
  TaxAnswer defaultTaxAnswer = new TaxAnswer(true, null, List.of());
  String orgTaxId = "A28000727";

  final List<String> taxIdSearches = new ArrayList<>();
  final List<String> nameSearches = new ArrayList<>();
  /** The row limit each name search was made with, one entry per search. */
  final List<Integer> nameSearchLimits = new ArrayList<>();
  final List<String> addressAsks = new ArrayList<>();
  final List<String> duplicateAsks = new ArrayList<>();
  final List<List<String>> productAsks = new ArrayList<>();
  final List<String> taxAsks = new ArrayList<>();
  final List<String> taxDates = new ArrayList<>();
  int orgTaxIdAsks;
  /** The rounding mode of each tax id (ETP-6050); an id not in the map is unknown. */
  final Map<String, String> taxModes = new HashMap<>();
  /** The ids the rounding modes were asked for, one entry per ask. */
  final List<java.util.Collection<String>> taxModeAsks = new ArrayList<>();
  /** The currency of the document (ETP-6050); empty means it cannot be established. */
  Optional<DocCurrency> currency = Optional.empty();
  /** The vendor ids the document currency was asked with, one entry per ask ({@code null} too). */
  final List<String> currencyAsks = new ArrayList<>();
  /** Every (vendorId, organizationId) the two-argument default currency was asked with. */
  final List<List<String>> currencyOrgAsks = new ArrayList<>();
  /** The unit each printed text resolves to (ETP-6051); a text not in the map resolves to none. */
  final Map<String, Party> unitsByPrinted = new HashMap<>();
  /** The tenant default unit, empty when none. */
  Optional<Party> defaultUom = Optional.empty();
  /** The tenant default product category, empty when none. */
  Optional<Party> defaultCategory = Optional.empty();
  /** The active currency each printed ISO code resolves to (ETP-6051); a code not in the map is unknown. */
  final Map<String, DocCurrency> currenciesByCode = new HashMap<>();
  /** The currencies each printed symbol resolves to (ETP-6051); a symbol not in the map has none. */
  final Map<String, List<DocCurrency>> currenciesBySymbolMap = new HashMap<>();
  final List<String> codeAsks = new ArrayList<>();
  final List<String> symbolAsks = new ArrayList<>();
  final List<String> symbolOrganizations = new ArrayList<>();
  final List<String> printedUnitAsks = new ArrayList<>();
  final List<String> categoryOrganizations = new ArrayList<>();
  int defaultUomAsks;

  @Override
  public List<Party> searchVendors(String name, int limit) {
    nameSearches.add(name);
    nameSearchLimits.add(limit);
    return byName;
  }

  @Override
  public List<ScoredParty> similarVendors(String name, int minPercent, int limit) {
    similarAsks.add(name + "|" + minPercent + "|" + limit);
    return similar;
  }

  @Override
  public Optional<RegionRef> regionById(String id) {
    return Optional.ofNullable(regions.get(id));
  }

  @Override
  public Optional<String> countryIdByPrinted(String printed) {
    return Optional.ofNullable(countriesByPrinted.get(printed));
  }

  @Override
  public List<Party> vendorsByTaxId(String cleanTaxId, int limit) {
    taxIdSearches.add(cleanTaxId);
    return byTaxId.getOrDefault(cleanTaxId, List.of());
  }

  @Override
  public String vendorTaxId(String vendorId) {
    return storedTaxIds.getOrDefault(vendorId, "");
  }

  @Override
  public Optional<Party> vendorById(String id) {
    return Optional.empty();
  }

  @Override
  public Optional<CountryFacts> countryFactsByPrinted(String printed) {
    return Optional.ofNullable(countryFacts.get(printed));
  }

  /** What {@link #vendorOrganizationWritable} answers: whether the user may write in the vendor's organization. */
  boolean organizationWritable = true;

  @Override
  public boolean vendorOrganizationWritable(String vendorId) {
    return organizationWritable;
  }

  @Override
  public boolean vendorHasActiveLocation(String vendorId) {
    return hasActiveLocation;
  }

  @Override
  public Address vendorAddress(String vendorId) {
    addressAsks.add(vendorId);
    return address;
  }

  @Override
  public Duplicates duplicates(String vendorId, String documentNo) {
    duplicateAsks.add(vendorId + "|" + documentNo);
    return duplicates;
  }

  @Override
  public List<List<Candidate>> productCandidates(List<String> descriptions) {
    productAsks.add(descriptions);
    return products;
  }

  @Override
  public List<List<Candidate>> productCandidates(List<String> descriptions, int limit) {
    productLimits.add(limit);
    return productCandidates(descriptions);
  }

  @Override
  public TaxAnswer defaultTax(String locationId, String invoiceDate, BigDecimal rate) {
    String key = rate == null ? "" : rate.stripTrailingZeros().toPlainString();
    taxAsks.add(locationId + "|" + key);
    taxDates.add(invoiceDate);
    return taxByRate.getOrDefault(key, defaultTaxAnswer);
  }

  @Override
  public String organizationTaxId() {
    orgTaxIdAsks++;
    return orgTaxId;
  }

  @Override
  public Map<String, String> taxDocAmountModes(java.util.Collection<String> taxIds) {
    taxModeAsks.add(List.copyOf(taxIds));
    return taxModes;
  }

  @Override
  public Optional<DocCurrency> documentCurrency(String vendorId) {
    currencyAsks.add(vendorId);
    return currency;
  }

  @Override
  public Optional<DocCurrency> documentCurrency(String vendorId, String organizationId) {
    currencyOrgAsks.add(java.util.Arrays.asList(vendorId, organizationId));
    return documentCurrency(vendorId);
  }

  @Override
  public Optional<DocCurrency> currencyByCode(String isoCode) {
    codeAsks.add(isoCode);
    return Optional.ofNullable(currenciesByCode.get(isoCode));
  }

  @Override
  public List<DocCurrency> currenciesBySymbol(String symbol, String organizationId) {
    symbolAsks.add(symbol);
    symbolOrganizations.add(organizationId);
    return currenciesBySymbolMap.getOrDefault(symbol, List.of());
  }

  @Override
  public Optional<Party> uomByPrintedUnit(String printed) {
    printedUnitAsks.add(printed);
    return Optional.ofNullable(unitsByPrinted.get(printed));
  }

  @Override
  public Optional<Party> defaultUom() {
    defaultUomAsks++;
    return defaultUom;
  }

  @Override
  public Optional<Party> defaultProductCategory(String organizationId) {
    categoryOrganizations.add(organizationId);
    return defaultCategory;
  }
}
