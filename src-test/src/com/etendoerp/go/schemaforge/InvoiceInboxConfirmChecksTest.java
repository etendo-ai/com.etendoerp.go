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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;

import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBCriteria;
import org.openbravo.dal.service.OBDal;
import org.openbravo.erpCommon.utility.OBCurrencyUtils;
import org.openbravo.erpCommon.utility.OBMessageUtils;
import org.openbravo.model.common.businesspartner.BusinessPartner;
import org.openbravo.model.common.currency.Currency;
import org.openbravo.model.common.enterprise.Organization;
import org.openbravo.model.pricing.pricelist.PriceList;

import com.etendoerp.go.schemaforge.data.IncomingDocument;
import com.etendoerp.go.schemaforge.ocr.OcrLookups;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.Address;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.AddressState;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.Duplicate;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.Duplicates;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.Party;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.Tax;

/**
 * What {@code confirm} judges before it writes anything: the verdict (an invalid document moves per
 * the status policy, a document whose only gaps are the live ones is refused with their own code and
 * the row left as it is), the references the document points at, the price list, the duplicate of
 * the same vendor and number, and the address of a linked vendor.
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxConfirmChecks
 */
class InvoiceInboxConfirmChecksTest {

  private MockedStatic<OBDal> dalStatic;
  private MockedStatic<OBMessageUtils> messages;
  private MockedStatic<InvoiceInboxLiveChecks> live;
  private MockedStatic<InvoiceInboxMarkReviewed> markReviewed;
  private MockedStatic<OBCurrencyUtils> currencyUtils;
  private MockedStatic<OBContext> context;
  private MockedStatic<InvoiceInboxApplyVendorAddress> address;
  private OBDal dal;
  private IncomingDocument row;
  private OcrLookups lookups;
  private NeoResponse notValid;

  @BeforeEach
  void setUp() throws Exception {
    dal = mock(OBDal.class);
    dalStatic = mockStatic(OBDal.class);
    dalStatic.when(OBDal::getInstance).thenReturn(dal);
    messages = mockStatic(OBMessageUtils.class);
    live = mockStatic(InvoiceInboxLiveChecks.class, org.mockito.Mockito.CALLS_REAL_METHODS);
    markReviewed = mockStatic(InvoiceInboxMarkReviewed.class);
    currencyUtils = mockStatic(OBCurrencyUtils.class);
    // the address asks run in admin mode; the context itself is not under test
    context = mockStatic(OBContext.class);
    // the structured-address flag is off unless a test turns it on
    address = mockStatic(InvoiceInboxApplyVendorAddress.class);
    structured(false);
    notValid = NeoResponse.error(422, "not valid");
    markReviewed.when(() -> InvoiceInboxMarkReviewed.notValid(any(), any())).thenReturn(notValid);
    row = mock(IncomingDocument.class);
    Organization org = mock(Organization.class);
    when(org.getId()).thenReturn("ORG-1");
    when(row.getOrganization()).thenReturn(org);
    lookups = mock(OcrLookups.class);
    when(lookups.vendorById(anyString())).thenReturn(Optional.of(new Party("V1", "Acme")));
    when(lookups.productById(anyString())).thenReturn(Optional.of(new Party("P1", "Prod")));
    when(lookups.productCategoryById(anyString())).thenReturn(Optional.of(new Party("C1", "Cat")));
    when(lookups.uomById(anyString())).thenReturn(Optional.of(new Party("U1", "Unit")));
    when(lookups.taxById(anyString(), any())).thenReturn(Optional.of(
        new Tax("T21", "21%", new java.math.BigDecimal("21"))));
    when(lookups.duplicates(anyString(), anyString())).thenReturn(new Duplicates(true, List.of()));
    when(lookups.vendorAddress(anyString())).thenReturn(new Address(AddressState.PRESENT, "LOC1"));
    stubDefaultCriteria();
    valid();
  }

  @AfterEach
  void tearDown() {
    address.close();
    context.close();
    currencyUtils.close();
    markReviewed.close();
    live.close();
    messages.close();
    dalStatic.close();
  }

  private void verdict(InvoiceInboxValidator.Result result) {
    live.when(() -> InvoiceInboxLiveChecks.verdict(any(), any())).thenReturn(result);
  }

  private void structured(boolean on) {
    address.when(InvoiceInboxApplyVendorAddress::structuredEnabled).thenReturn(on);
  }

  private void valid() {
    verdict(new InvoiceInboxValidator.Result(List.of(), null));
  }

  private static InvoiceInboxValidator.Result invalid(String code, String... missing) {
    return new InvoiceInboxValidator.Result(List.of(missing), code);
  }

  private static JSONObject document(String vendorJson, String linesJson) throws Exception {
    return new JSONObject("{header:{vendor:" + vendorJson + ",documentNo:'F-1',"
        + "invoiceDate:'2026-11-02'},lines:" + linesJson + "}");
  }

  private static final String LINKED = "{state:'linked',id:'V1'}";
  private static final String NEW_VENDOR = "{state:'new',extracted:{name:'Acme'}}";
  private static final String PLAIN_LINE = "[{index:0,product:{state:'linked',id:'P1'},"
      + "tax:{id:'T21'}}]";

  private NeoResponse preflight(JSONObject document) throws Exception {
    return InvoiceInboxConfirmChecks.preflight(row, document, Optional.of(lookups));
  }

  private static void assertRefusal(NeoResponse response, int status, String code)
      throws Exception {
    assertEquals(status, response.getHttpStatus());
    assertEquals(code, response.getBody().getJSONObject("error").getString("code"));
  }

  /** The purchase price list the linked vendor carries, tax included or not. */
  private PriceList vendorPriceList(boolean includesTax) {
    BusinessPartner partner = mock(BusinessPartner.class);
    PriceList list = mock(PriceList.class);
    when(list.isPriceIncludesTax()).thenReturn(includesTax);
    when(partner.getPurchasePricelist()).thenReturn(list);
    when(dal.get(BusinessPartner.class, "V1")).thenReturn(partner);
    return list;
  }

  /** The default purchase lists the criteria returns (the first visible one wins), vendor "V1" has none. */
  @SuppressWarnings("unchecked")
  private void defaultPurchaseLists(PriceList... lists) {
    BusinessPartner partner = mock(BusinessPartner.class);
    when(dal.get(BusinessPartner.class, "V1")).thenReturn(partner);
    stubDefaultCriteria(lists);
  }

  @SuppressWarnings("unchecked")
  private void stubDefaultCriteria(PriceList... lists) {
    OBCriteria<PriceList> criteria = mock(OBCriteria.class);
    when(dal.createCriteria(PriceList.class)).thenReturn(criteria);
    when(criteria.list()).thenReturn(List.of(lists));
  }

  private void defaultPurchaseList(PriceList list) {
    if (list == null) {
      defaultPurchaseLists();
    } else {
      defaultPurchaseLists(list);
    }
  }

  // ------------------------------------------------------------------ the verdict

  @Test
  @DisplayName("an invalid document is 422 not_valid through the status policy, before anything else")
  void anInvalidDocumentMovesTheRow() throws Exception {
    InvoiceInboxValidator.Result verdict = invalid("MISSING_FIELDS", "header.documentNo");
    verdict(verdict);

    assertSame(notValid, preflight(document(LINKED, PLAIN_LINE)));

    markReviewed.verify(() -> InvoiceInboxMarkReviewed.notValid(row, verdict));
    verify(dal, never()).get(eq(BusinessPartner.class), anyString());
    verify(lookups, never()).duplicates(anyString(), anyString());
  }

  @Test
  @DisplayName("an invalid document gets not_valid BEFORE price_list_tax_included, even on a tax-included list")
  void notValidBeatsThePriceList() throws Exception {
    vendorPriceList(true);
    verdict(invalid("MISSING_FIELDS", "line[0].product"));

    assertSame(notValid, preflight(document(LINKED, PLAIN_LINE)));
  }

  @Test
  @DisplayName("only the vendor address missing: vendor_address_missing, the row is left as it is")
  void onlyTheVendorAddressMissing() throws Exception {
    verdict(invalid("MISSING_FIELDS", "vendorAddress"));

    assertRefusal(preflight(document(NEW_VENDOR, "[]")), 422, "vendor_address_missing");

    markReviewed.verifyNoInteractions();
  }

  @Test
  @DisplayName("only the exchange rate missing: missing_exchange_rate with the two currencies, row untouched")
  void onlyTheExchangeRateMissing() throws Exception {
    verdict(invalid("MISSING_FIELDS", "exchangeRate"));
    currencyUtils.when(() -> OBCurrencyUtils.getOrgCurrency("ORG-1")).thenReturn("EUR-ID");
    live.when(() -> InvoiceInboxLiveChecks.documentCurrencyId(any(), any(), eq("ORG-1")))
        .thenReturn("USD-ID");
    Currency eur = mock(Currency.class);
    when(eur.getISOCode()).thenReturn("EUR");
    Currency usd = mock(Currency.class);
    when(usd.getISOCode()).thenReturn("USD");
    when(dal.get(Currency.class, "EUR-ID")).thenReturn(eur);
    when(dal.get(Currency.class, "USD-ID")).thenReturn(usd);

    NeoResponse response = preflight(document(LINKED, PLAIN_LINE));

    assertRefusal(response, 422, "missing_exchange_rate");
    assertTrue(response.getBody().getJSONObject("error").getString("message")
        .contains("from USD to EUR"), response.getBody().toString());
    markReviewed.verifyNoInteractions();
  }

  @Test
  @DisplayName("both live codes: the vendor address is told first")
  void theVendorAddressWinsOverTheRate() throws Exception {
    verdict(invalid("MISSING_FIELDS", "vendorAddress", "exchangeRate"));

    assertRefusal(preflight(document(NEW_VENDOR, "[]")), 422, "vendor_address_missing");
  }

  @Test
  @DisplayName("a live code next to another gap, or under another error code, moves the row as not_valid")
  void aLiveCodeWithAnotherGapIsNotValid() throws Exception {
    verdict(invalid("MISSING_FIELDS", "vendorAddress", "header.documentNo"));
    assertSame(notValid, preflight(document(NEW_VENDOR, "[]")));

    verdict(invalid("REFERENCE_TOO_LONG", "vendorAddress"));
    assertSame(notValid, preflight(document(NEW_VENDOR, "[]")));

    verdict(invalid("FOREIGN_RECEIVER", "receiver"));
    assertSame(notValid, preflight(document(NEW_VENDOR, "[]")));
  }

  @Test
  @DisplayName("a valid document of a type without lookups is confirmed as valid, nothing else is judged")
  void withoutLookupsThereIsNothingElseToJudge() throws Exception {
    assertNull(InvoiceInboxConfirmChecks.preflight(row, document(LINKED, PLAIN_LINE),
        Optional.empty()));
  }

  @Test
  @DisplayName("a valid, clean document passes")
  void aCleanDocumentPasses() throws Exception {
    vendorPriceList(false);

    assertNull(preflight(document(LINKED, PLAIN_LINE)));
  }

  // ------------------------------------------------------------------ the references

  @Test
  @DisplayName("ETP-6361: a new vendor's address gap is vendor_address_incomplete with the fields to fill")
  void incompleteNewVendorAddress() throws Exception {
    JSONObject gap = new JSONObject(
        "{structured:true,require:'all',fields:['address','city']}");
    verdict(new InvoiceInboxValidator.Result(List.of("vendorAddress"), "MISSING_FIELDS",
        new JSONObject().put("vendorAddress", gap)));

    NeoResponse response = preflight(document(NEW_VENDOR, "[]"));

    assertRefusal(response, 422, "vendor_address_incomplete");
    JSONObject error = response.getBody().getJSONObject("error");
    assertEquals("[\"address\",\"city\"]", error.getJSONArray("fields").toString());
    assertEquals("all", error.getString("require"));
  }

  @Test
  @DisplayName("a linked vendor that no longer resolves for the tenant is vendor_address_missing")
  void aStaleVendor() throws Exception {
    when(lookups.vendorById("V1")).thenReturn(Optional.empty());

    assertRefusal(preflight(document(LINKED, PLAIN_LINE)), 422, "vendor_address_missing");

    markReviewed.verifyNoInteractions();
  }

  @Test
  @DisplayName("a stale product, category, unit or tax is 422 not_valid naming each line, the row untouched")
  void staleReferencesAreNamedByLine() throws Exception {
    when(lookups.productById("P-OLD")).thenReturn(Optional.empty());
    when(lookups.productCategoryById("C-OLD")).thenReturn(Optional.empty());
    when(lookups.taxById(eq("T-OLD"), any())).thenReturn(Optional.empty());
    String lines = "[{index:0,product:{state:'linked',id:'P-OLD'},tax:{id:'T21'}},"
        + "{index:1,product:{state:'new',new:{categoryId:'C-OLD',uomId:'U1'}},tax:{id:'T21'}},"
        + "{index:2,product:{state:'linked',id:'P1'},tax:{id:'T-OLD'}}]";

    NeoResponse response = preflight(document(NEW_VENDOR, lines));

    assertRefusal(response, 422, "not_valid");
    assertEquals("[\"line[0].product\",\"line[1].product\",\"line[2].tax\"]",
        response.getBody().getJSONObject("error").getJSONArray("missing").toString());
    markReviewed.verifyNoInteractions();
    verify(dal, never()).save(any());
  }

  @Test
  @DisplayName("ETP-6364: the confirm preflight reads only state, id and new: a product with historyMatch is judged exactly like one without")
  void historyMatchChangesNoConfirmOutcome() throws Exception {
    when(lookups.productById("P-OLD")).thenReturn(Optional.empty());
    String plain = "[{index:0,product:{state:'linked',id:'P-OLD'},tax:{id:'T21'}},"
        + "{index:1,product:{state:'linked',id:'P1'},tax:{id:'T21'}}]";
    String similar = "[{index:0,product:{state:'linked',id:'P-OLD',matchedBy:'history',"
        + "historyMatch:'similar'},tax:{id:'T21'}},{index:1,product:{state:'linked',id:'P1',"
        + "matchedBy:'history',historyMatch:'similar'},tax:{id:'T21'}}]";

    NeoResponse without = preflight(document(NEW_VENDOR, plain));
    NeoResponse with = preflight(document(NEW_VENDOR, similar));

    assertRefusal(with, 422, "not_valid");
    assertEquals(without.getHttpStatus(), with.getHttpStatus());
    assertEquals(without.getBody().getJSONObject("error").getJSONArray("missing").toString(),
        with.getBody().getJSONObject("error").getJSONArray("missing").toString());
    assertEquals("[\"line[0].product\"]",
        with.getBody().getJSONObject("error").getJSONArray("missing").toString());
  }

  @Test
  @DisplayName("a new product with a stale unit is stale; a line with no tax id asks nothing about the tax")
  void aStaleUnitAndNoTax() throws Exception {
    when(lookups.uomById("U-OLD")).thenReturn(Optional.empty());
    String lines = "[{index:3,product:{state:'new',new:{categoryId:'C1',uomId:'U-OLD'}}}]";

    NeoResponse response = preflight(document(NEW_VENDOR, lines));

    assertRefusal(response, 422, "not_valid");
    assertEquals("[\"line[3].product\"]", response.getBody().getJSONObject("error")
        .getJSONArray("missing").toString());
    verify(lookups, never()).taxById(anyString(), any());
  }

  // ------------------------------------------------------------------ the price list

  @Test
  @DisplayName("a linked vendor whose purchase price list includes tax is refused, nothing created, row untouched")
  void aTaxIncludedVendorList() throws Exception {
    vendorPriceList(true);

    assertRefusal(preflight(document(LINKED, PLAIN_LINE)), 422, "price_list_tax_included");

    markReviewed.verifyNoInteractions();
  }

  @Test
  @DisplayName("a vendor without a purchase list uses the default purchase list, both ways")
  void theDefaultPurchaseList() throws Exception {
    PriceList taxIncluded = mock(PriceList.class);
    when(taxIncluded.isPriceIncludesTax()).thenReturn(true);
    defaultPurchaseList(taxIncluded);
    assertRefusal(preflight(document(LINKED, PLAIN_LINE)), 422, "price_list_tax_included");

    PriceList net = mock(PriceList.class);
    when(net.isPriceIncludesTax()).thenReturn(false);
    defaultPurchaseList(net);
    assertNull(preflight(document(LINKED, PLAIN_LINE)));

    defaultPurchaseList(null);
    assertNull(preflight(document(LINKED, PLAIN_LINE)));
  }

  @Test
  @DisplayName("a new vendor is judged by the default purchase list: tax included is refused, net or none is not")
  void aNewVendorUsesTheDefaultList() throws Exception {
    PriceList taxIncluded = mock(PriceList.class);
    when(taxIncluded.isPriceIncludesTax()).thenReturn(true);
    stubDefaultCriteria(taxIncluded);
    assertRefusal(preflight(document(NEW_VENDOR, "[]")), 422, "price_list_tax_included");

    PriceList net = mock(PriceList.class);
    when(net.isPriceIncludesTax()).thenReturn(false);
    stubDefaultCriteria(net);
    assertNull(preflight(document(NEW_VENDOR, "[]")));

    stubDefaultCriteria();
    assertNull(preflight(document(NEW_VENDOR, "[]")));

    verify(dal, never()).get(eq(BusinessPartner.class), anyString());
  }

  @Test
  @DisplayName("the vendor's own list wins over a tax-included default, and a tax-included vendor list over a net default")
  void theVendorListBeatsTheDefault() throws Exception {
    PriceList taxIncludedDefault = mock(PriceList.class);
    when(taxIncludedDefault.isPriceIncludesTax()).thenReturn(true);
    vendorPriceList(false);
    stubDefaultCriteria(taxIncludedDefault);
    assertNull(preflight(document(LINKED, PLAIN_LINE)));

    PriceList netDefault = mock(PriceList.class);
    when(netDefault.isPriceIncludesTax()).thenReturn(false);
    vendorPriceList(true);
    stubDefaultCriteria(netDefault);
    assertRefusal(preflight(document(LINKED, PLAIN_LINE)), 422, "price_list_tax_included");
  }

  // ------------------------------------------------------------------ duplicates and address

  @Test
  @DisplayName("an existing invoice of the same vendor and number is 422 duplicate_invoice with that invoice")
  void aDuplicate() throws Exception {
    vendorPriceList(false);
    when(lookups.duplicates("V1", "F-1")).thenReturn(new Duplicates(true,
        List.of(new Duplicate("INV-9", "F-1"), new Duplicate("INV-10", "F-1"))));

    NeoResponse response = preflight(document(LINKED, PLAIN_LINE));

    assertRefusal(response, 422, "duplicate_invoice");
    JSONObject invoice = response.getBody().getJSONObject("error").getJSONObject("invoice");
    assertEquals("INV-9", invoice.getString("id"));
    assertEquals("F-1", invoice.getString("documentNo"));
  }

  @Test
  @DisplayName("an unknown duplicate check, or a new vendor, or a blank number, never blocks")
  void theDuplicateCheckOnlyBlocksWhenKnown() throws Exception {
    vendorPriceList(false);
    when(lookups.duplicates(anyString(), anyString())).thenReturn(new Duplicates(false,
        List.of(new Duplicate("INV-9", "F-1"))));
    assertNull(preflight(document(LINKED, PLAIN_LINE)));

    org.mockito.Mockito.clearInvocations(lookups);
    assertNull(preflight(document(NEW_VENDOR, "[]")));
    verify(lookups, never()).duplicates(anyString(), anyString());

    JSONObject blankNumber = document(LINKED, PLAIN_LINE);
    blankNumber.getJSONObject("header").put("documentNo", "  ");
    when(lookups.duplicates(anyString(), anyString())).thenReturn(new Duplicates(true,
        List.of(new Duplicate("INV-9", "F-1"))));
    assertNull(preflight(blankNumber));
  }

  @Test
  @DisplayName("a linked vendor with no location at all and no address printed on the document is vendor_address_missing")
  void theAddressOfALinkedVendorIsAskedAgain() throws Exception {
    vendorPriceList(false);
    when(lookups.vendorAddress("V1")).thenReturn(new Address(AddressState.MISSING, null));
    when(lookups.vendorHasActiveLocation("V1")).thenReturn(false);

    assertRefusal(preflight(document(LINKED, PLAIN_LINE)), 422, "vendor_address_missing");

    when(lookups.vendorAddress("V1")).thenReturn(new Address(AddressState.UNKNOWN, null));
    assertNull(preflight(document(LINKED, PLAIN_LINE)));
  }

  @Test
  @DisplayName("ETP-6843 CP-01: a linked vendor with no location at all but an address draft goes on: the confirmation creates it")
  void aDraftLetsALocationlessVendorThrough() throws Exception {
    vendorPriceList(false);
    when(lookups.vendorAddress("V1")).thenReturn(new Address(AddressState.MISSING, null));
    when(lookups.vendorHasActiveLocation("V1")).thenReturn(false);

    assertNull(preflight(document("{state:'linked',id:'V1',addressDraft:{address:'Calle 1'}}",
        PLAIN_LINE)));
  }

  @Test
  @DisplayName("ETP-6843 CP-01: a linked vendor with locations but none bill-to is vendor_address_not_bill_to, draft or not")
  void aVendorWithLocationsButNoBillToIsRefused() throws Exception {
    vendorPriceList(false);
    when(lookups.vendorAddress("V1")).thenReturn(new Address(AddressState.MISSING, null));
    when(lookups.vendorHasActiveLocation("V1")).thenReturn(true);

    assertRefusal(preflight(document(LINKED, PLAIN_LINE)), 422, "vendor_address_not_bill_to");
    assertRefusal(preflight(document("{state:'linked',id:'V1',addressDraft:{address:'Calle 1'}}",
        PLAIN_LINE)), 422, "vendor_address_not_bill_to");
  }

  @Test
  @DisplayName("ETP-6843 CP-01: a vendor whose bill-to address exists passes whatever its stored stamp says")
  void aPresentAddressPasses() throws Exception {
    vendorPriceList(false);
    when(lookups.vendorAddress("V1")).thenReturn(new Address(AddressState.PRESENT, "LOC1"));

    assertNull(preflight(document("{state:'linked',id:'V1',addressState:'MISSING'}", PLAIN_LINE)));
  }

  @Test
  @DisplayName("the duplicate is told before the vendor address")
  void duplicateBeforeAddress() throws Exception {
    vendorPriceList(false);
    when(lookups.vendorAddress("V1")).thenReturn(new Address(AddressState.MISSING, null));
    when(lookups.duplicates("V1", "F-1")).thenReturn(new Duplicates(true,
        List.of(new Duplicate("INV-9", "F-1"))));

    assertRefusal(preflight(document(LINKED, PLAIN_LINE)), 422, "duplicate_invoice");
  }

  // ------------------------------------------------------------------ ETP-6843 CP-30b: address too long

  private static String newVendorWith(String extracted) {
    return "{state:'new',extracted:" + extracted + "}";
  }

  private static JSONObject refusalFields(NeoResponse response) throws Exception {
    return response.getBody().getJSONObject("error");
  }

  private static void assertFields(NeoResponse response, String... fieldAndMax) throws Exception {
    org.codehaus.jettison.json.JSONArray fields = refusalFields(response).getJSONArray("fields");
    assertEquals(fieldAndMax.length / 2, fields.length(), fields.toString());
    for (int i = 0; i < fields.length(); i++) {
      assertEquals(fieldAndMax[2 * i], fields.getJSONObject(i).getString("field"), fields.toString());
      assertEquals(Integer.parseInt(fieldAndMax[2 * i + 1]), fields.getJSONObject(i).getInt("max"),
          fields.toString());
    }
  }

  @Test
  @DisplayName("ETP-6843 CP-30b: a new vendor whose street is 68 characters is 422 vendor_address_too_long, before anything is created")
  void aNewVendorStreetTooLong() throws Exception {
    structured(true);

    NeoResponse response = preflight(document(
        newVendorWith("{name:'Acme',address:'" + "A".repeat(68) + "'}"), "[]"));

    assertRefusal(response, 422, "vendor_address_too_long");
    assertFields(response, "address", "60");
    JSONObject error = refusalFields(response);
    assertEquals("[\"ETGO_InvoiceInboxVendorAddressTooLong\"]", error.getJSONArray("messageKeys").toString());
    assertTrue(error.getString("message").toLowerCase().contains("too long"), error.toString());
    markReviewed.verifyNoInteractions();
    verify(dal, never()).save(any());
  }

  @Test
  @DisplayName("ETP-6843 CP-30b: the building number over 16 or the building name over 35 are told with their own cap")
  void numberAndNameTooLong() throws Exception {
    structured(true);

    NeoResponse number = preflight(document(newVendorWith(
        "{address:'Calle Mayor',buildingNumber:'" + "1".repeat(17) + "'}"), "[]"));
    NeoResponse name = preflight(document(newVendorWith(
        "{address:'Calle Mayor',buildingNumber:'5',buildingName:'" + "B".repeat(36) + "'}"), "[]"));

    assertRefusal(number, 422, "vendor_address_too_long");
    assertFields(number, "buildingNumber", "16");
    assertRefusal(name, 422, "vendor_address_too_long");
    assertFields(name, "buildingName", "35");
  }

  @Test
  @DisplayName("ETP-6843 CP-30b: several overflowing fields are listed in the order address, buildingNumber, buildingName; the fitting ones are not")
  void severalFieldsTooLongInOrder() throws Exception {
    structured(true);

    NeoResponse all = preflight(document(newVendorWith("{address:'" + "A".repeat(68)
        + "',buildingNumber:'" + "1".repeat(17) + "',buildingName:'" + "B".repeat(36) + "'}"), "[]"));
    NeoResponse numberAndName = preflight(document(newVendorWith("{address:'Calle Mayor',"
        + "buildingNumber:'" + "1".repeat(17) + "',buildingName:'" + "B".repeat(36) + "'}"), "[]"));

    assertFields(all, "address", "60", "buildingNumber", "16", "buildingName", "35");
    assertFields(numberAndName, "buildingNumber", "16", "buildingName", "35");
  }

  @Test
  @DisplayName("ETP-6843 CP-30b: fields exactly at their caps are accepted")
  void fieldsAtTheirCapsPass() throws Exception {
    structured(true);

    assertNull(preflight(document(newVendorWith("{address:'" + "A".repeat(60) + "',buildingNumber:'"
        + "1".repeat(16) + "',buildingName:'" + "B".repeat(35) + "'}"), "[]")));
  }

  @Test
  @DisplayName("ETP-6843 CP-30b: the QA address now fits (street, number 41, building name of 35) and is not refused")
  void theQaAddressFits() throws Exception {
    structured(true);

    assertNull(preflight(document(newVendorWith("{name:'Acme',address:'Avenida de los Castros, "
        + "número 41, Edificio Interfacultativo, planta 3',postalCode:'39005',city:'Santander'}"), "[]")));
  }

  @Test
  @DisplayName("ETP-6843 CP-30b: a long line the overflow rule can cut fits, one that cannot is refused")
  void theOverflowRuleDecidesWhatFits() throws Exception {
    structured(true);
    String cuttable = "Calle " + "x".repeat(47) + " Interfacultativo planta tres uno";
    String uncuttable = "x".repeat(70);

    assertNull(preflight(document(newVendorWith("{address:'" + cuttable + "'}"), "[]")));
    assertFields(preflight(document(newVendorWith("{address:'" + uncuttable + "'}"), "[]")),
        "address", "60");
  }

  @Test
  @DisplayName("ETP-6843 CP-30b: with the structured flag off the address is never refused for its length")
  void flagOffNeverRefuses() throws Exception {
    structured(false);

    assertNull(preflight(document(newVendorWith("{address:'" + "A".repeat(200)
        + "',buildingNumber:'" + "1".repeat(40) + "',buildingName:'" + "B".repeat(90) + "'}"), "[]")));
    org.mockito.Mockito.clearInvocations(lookups);
    vendorPriceList(false);
    when(lookups.vendorAddress("V1")).thenReturn(new Address(AddressState.MISSING, null));
    when(lookups.vendorHasActiveLocation("V1")).thenReturn(false);
    assertNull(preflight(document("{state:'linked',id:'V1',addressDraft:{address:'" + "A".repeat(200)
        + "'}}", PLAIN_LINE)));
  }

  @Test
  @DisplayName("ETP-6843 CP-30b: a new vendor without an extracted block, or a linked vendor, is not judged on its extracted address")
  void onlyANewVendorsExtractedBlockIsJudged() throws Exception {
    structured(true);
    vendorPriceList(false);

    assertNull(preflight(document("{state:'new'}", "[]")));
    assertNull(preflight(document("{state:'linked',id:'V1',extracted:{address:'" + "A".repeat(80)
        + "'}}", PLAIN_LINE)));
  }

  @Test
  @DisplayName("ETP-6843 CP-30b: a linked vendor with no location and an overflowing draft is refused the same way")
  void aLinkedVendorDraftTooLong() throws Exception {
    structured(true);
    vendorPriceList(false);
    when(lookups.vendorAddress("V1")).thenReturn(new Address(AddressState.MISSING, null));
    when(lookups.vendorHasActiveLocation("V1")).thenReturn(false);

    NeoResponse response = preflight(document("{state:'linked',id:'V1',addressDraft:{address:'"
        + "A".repeat(68) + "',buildingNumber:'" + "1".repeat(17) + "'}}", PLAIN_LINE));

    assertRefusal(response, 422, "vendor_address_too_long");
    assertFields(response, "address", "60", "buildingNumber", "16");
    markReviewed.verifyNoInteractions();
  }

  @Test
  @DisplayName("ETP-6843 CP-30b: a linked vendor draft that fits goes on; one that already has a location is not judged")
  void aLinkedVendorDraftThatFitsOrIsNotUsed() throws Exception {
    structured(true);
    vendorPriceList(false);
    String tooLong = "{state:'linked',id:'V1',addressDraft:{address:'" + "A".repeat(68) + "'}}";

    when(lookups.vendorAddress("V1")).thenReturn(new Address(AddressState.MISSING, null));
    when(lookups.vendorHasActiveLocation("V1")).thenReturn(false);
    assertNull(preflight(document("{state:'linked',id:'V1',addressDraft:{address:'Calle 1'}}",
        PLAIN_LINE)));

    when(lookups.vendorAddress("V1")).thenReturn(new Address(AddressState.PRESENT, "LOC1"));
    assertNull(preflight(document(tooLong, PLAIN_LINE)));
    when(lookups.vendorAddress("V1")).thenReturn(new Address(AddressState.UNKNOWN, null));
    assertNull(preflight(document(tooLong, PLAIN_LINE)));
  }

  @Test
  @DisplayName("ETP-6843 CP-30b: a vendor with locations but none bill-to keeps its own refusal over an overflowing draft")
  void notBillToBeatsTooLong() throws Exception {
    structured(true);
    vendorPriceList(false);
    when(lookups.vendorAddress("V1")).thenReturn(new Address(AddressState.MISSING, null));
    when(lookups.vendorHasActiveLocation("V1")).thenReturn(true);

    assertRefusal(preflight(document("{state:'linked',id:'V1',addressDraft:{address:'"
        + "A".repeat(68) + "'}}", PLAIN_LINE)), 422, "vendor_address_not_bill_to");
  }

  @Test
  @DisplayName("ETP-6843 CP-30b: an earlier refusal (tax-included list, duplicate, not valid) comes before the address length")
  void earlierRefusalsComeFirst() throws Exception {
    structured(true);
    String tooLong = newVendorWith("{address:'" + "A".repeat(68) + "'}");
    PriceList taxIncluded = mock(PriceList.class);
    when(taxIncluded.isPriceIncludesTax()).thenReturn(true);
    stubDefaultCriteria(taxIncluded);

    assertRefusal(preflight(document(tooLong, "[]")), 422, "price_list_tax_included");

    stubDefaultCriteria();
    verdict(invalid("MISSING_FIELDS", "header.documentNo"));
    assertSame(notValid, preflight(document(tooLong, "[]")));
  }

  @Test
  @DisplayName("ETP-6843 CP-30b: the refusal message is in the default table and the Spanish hint file")
  void theMessageKeyAndHint() throws Exception {
    assertEquals("ETGO_InvoiceInboxVendorAddressTooLong", InvoiceInboxMessages.VENDOR_ADDRESS_TOO_LONG);
    assertEquals("vendor_address_too_long", InvoiceInboxConfirm.CODE_VENDOR_ADDRESS_TOO_LONG);
    structured(true);

    NeoResponse response = preflight(document(
        newVendorWith("{address:'" + "A".repeat(68) + "'}"), "[]"));

    String message = refusalFields(response).getString("message");
    assertTrue(message.contains("too long for the address fields"), message);
    assertTrue(!message.contains("@"), message);
  }
}
