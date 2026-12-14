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
 * All portions are Copyright (C) 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */

package com.etendoerp.go.schemaforge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBCriteria;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.datamodel.Column;
import org.openbravo.model.ad.datamodel.Table;
import org.openbravo.model.ad.ui.Tab;
import org.openbravo.model.common.currency.Currency;
import org.openbravo.model.common.enterprise.Organization;
import org.openbravo.model.common.invoice.Invoice;
import org.openbravo.model.common.invoice.InvoiceTax;
import org.openbravo.model.financialmgmt.tax.TaxRate;
import org.openbravo.module.sii.data.AEATSIIConfig;
import org.openbravo.module.sii.utils.SIIUtils;

import com.etendoerp.go.schemaforge.data.SFEntity;

/**
 * Unit tests for {@link PurchaseInvoiceTaxExtension}, the {@code purchase-invoice/tax}
 * customization: automatic tax rows ({@code Recalculate = 'Y'}) cannot be edited or deleted,
 * manual rows can, a create is always a manual row, and on a Múltiple DUA import (F5/LC) every
 * tax row must carry DUA and Fecha DUA. QA CP-21a: only import taxes are offered, and the tax
 * amount is base x rate (the compensatory "=0%" rows excepted). ETP-6284 MCP QA: the tax selector
 * offers the import taxes only, and the base is governed with the amount.
 *
 * @covers com.etendoerp.go.schemaforge.PurchaseInvoiceTaxExtension
 * @covers com.etendoerp.go.schemaforge.PurchaseInvoiceImportTaxSelector
 * @covers com.etendoerp.go.schemaforge.PurchaseInvoiceImportTaxes
 */
public class PurchaseInvoiceTaxExtensionTest {

  private static final String INVOICE_ID = "pinv-tax";
  private static final String TAX_ID = "itax-1";
  private static final String IMPORT_TAX_ID = "tax-import-21";
  private static final String COMPENSATORY_TAX_ID = "tax-import-21-0";
  private static final String LEASE_TAX_ID = "tax-lease";

  private MockedStatic<OBDal> obDal;
  private MockedStatic<OBContext> obContext;
  private MockedStatic<SiiImportDuaFlag> siiImportDua;
  private AEATSIIConfig siiConfig;
  private MockedStatic<SIIUtils> siiUtils;

  private Invoice invoice;
  private InvoiceTax taxRow;

  private final PurchaseInvoiceTaxExtension extension = new PurchaseInvoiceTaxExtension();

  @Before
  public void setUp() {
    // ETP-6284: the feature flag on, so the existing cases exercise the feature itself.
    siiImportDua = mockStatic(SiiImportDuaFlag.class, Mockito.CALLS_REAL_METHODS);
    siiImportDua.when(SiiImportDuaFlag::isEnabled).thenReturn(true);
    obDal = mockStatic(OBDal.class);
    obContext = mockStatic(OBContext.class);
    obContext.when(() -> OBContext.setAdminMode(anyBoolean())).thenAnswer(i -> null);
    obContext.when(OBContext::restorePreviousMode).thenAnswer(i -> null);
    OBDal dal = mock(OBDal.class);
    obDal.when(OBDal::getInstance).thenReturn(dal);

    // A draft, unsent purchase invoice without Múltiple DUA, with one manual tax row.
    invoice = mock(Invoice.class);
    when(invoice.getId()).thenReturn(INVOICE_ID);
    when(invoice.getDocumentStatus()).thenReturn("DR");
    when(invoice.isProcessed()).thenReturn(false);
    when(invoice.isAeatsiiIssent()).thenReturn(false);
    when(invoice.isAeatsiiMultiDua()).thenReturn(false);
    when(invoice.getAeatsiiClaveTipoFc()).thenReturn("F5");
    // ETP-6284: by default the organization files SII for the invoice (adopted before its date).
    Organization org = mock(Organization.class);
    when(org.getId()).thenReturn("org-sii");
    when(invoice.getOrganization()).thenReturn(org);
    when(invoice.getAccountingDate()).thenReturn(new Date());
    when(dal.get(Organization.class, "org-sii")).thenReturn(org);
    siiConfig = mock(AEATSIIConfig.class);
    when(siiConfig.isAcogidaAlSII()).thenReturn(true);
    when(siiConfig.getFechaAcogidaSII()).thenReturn(new Date(0L));
    siiUtils = mockStatic(SIIUtils.class);
    siiUtils.when(() -> SIIUtils.getSiiConfigFromOrg(any(Organization.class)))
        .thenReturn(siiConfig);
    taxRow = mock(InvoiceTax.class);
    when(taxRow.getInvoice()).thenReturn(invoice);
    when(taxRow.isRecalculate()).thenReturn(false);
    when(dal.get(Invoice.class, INVOICE_ID)).thenReturn(invoice);
    when(dal.get(InvoiceTax.class, TAX_ID)).thenReturn(taxRow);
    // QA CP-21a: the invoice currency (price precision 2) and the purchase taxes on offer.
    Currency currency = mock(Currency.class);
    when(currency.getPricePrecision()).thenReturn(2L);
    when(invoice.getCurrency()).thenReturn(currency);
    mockTax(dal, IMPORT_TAX_ID, "Importaciones 21%", "21");
    mockTax(dal, COMPENSATORY_TAX_ID, "Importaciones 21%=0%", "0");
    mockTax(dal, LEASE_TAX_ID, "Arrendamientos 21% -19%R", "21");
  }

  private static TaxRate mockTax(OBDal dal, String id, String name, String rate) {
    TaxRate tax = mock(TaxRate.class);
    when(tax.getName()).thenReturn(name);
    when(tax.getRate()).thenReturn(new BigDecimal(rate));
    when(dal.get(TaxRate.class, id)).thenReturn(tax);
    return tax;
  }

  @After
  public void tearDown() {
    siiUtils.close();
    siiImportDua.close();
    obContext.close();
    obDal.close();
  }

  private static NeoContext crud(String method, String recordId, JSONObject body) {
    return NeoContext.builder()
        .specName("purchase-invoice").entityName("tax")
        .httpMethod(method).endpointType(NeoEndpointType.CRUD)
        .recordId(recordId).requestBody(body).build();
  }

  private static JSONObject newRow() throws Exception {
    return new JSONObject().put(PurchaseInvoiceTaxExtension.FIELD_PARENT_ID, INVOICE_ID)
        .put(PurchaseInvoiceTaxExtension.FIELD_RECALCULATE, true)
        .put(PurchaseInvoiceTaxExtension.FIELD_TAX, IMPORT_TAX_ID);
  }

  private static void assertRefused(NeoResponse response, int status, String key)
      throws Exception {
    assertEquals(status, response.getHttpStatus());
    assertEquals(key, response.getBody().getJSONObject("error")
        .getJSONArray(NeoProcessService.MESSAGE_KEYS).getString(0));
  }

  // ── automatic rows are protected ─────────────────────────────────────────────────────────

  @Test
  public void updatingAnAutomaticTaxRowIsRefused() throws Exception {
    when(taxRow.isRecalculate()).thenReturn(true);

    assertRefused(extension.handle(crud("PATCH", TAX_ID, new JSONObject().put("taxAmount", 5))),
        409, PurchaseInvoiceTaxExtension.MSG_AUTOMATIC);
  }

  @Test
  public void deletingAnAutomaticTaxRowIsRefused() throws Exception {
    when(taxRow.isRecalculate()).thenReturn(true);

    assertRefused(extension.handle(crud("DELETE", TAX_ID, null)), 409,
        PurchaseInvoiceTaxExtension.MSG_AUTOMATIC);
  }

  // ── rows the caller cannot see ───────────────────────────────────────────────────────────

  @Test
  public void aRowTheCallerCannotSeeIsLeftToCrudWithoutAdminMode() throws Exception {
    when(OBDal.getInstance().get(InvoiceTax.class, TAX_ID)).thenReturn(null);

    assertNull(extension.handle(crud("PATCH", TAX_ID, new JSONObject().put("taxAmount", 5))));
    obContext.verify(() -> OBContext.setAdminMode(anyBoolean()), Mockito.never());
  }

  // ── manual rows are allowed ──────────────────────────────────────────────────────────────

  @Test
  public void updatingAManualTaxRowContinuesToCrud() throws Exception {
    assertNull(extension.handle(crud("PATCH", TAX_ID, new JSONObject().put("taxAmount", 5))));
  }

  @Test
  public void deletingAManualTaxRowContinuesToCrud() {
    assertNull(extension.handle(crud("DELETE", TAX_ID, null)));
  }

  @Test
  public void aCreateIsAlwaysAManualRow() throws Exception {
    JSONObject body = newRow();

    assertNull(extension.handle(crud("POST", null, body)));
    assertFalse(body.getBoolean(PurchaseInvoiceTaxExtension.FIELD_RECALCULATE));
  }

  @Test
  public void anyWriteOnACompletedInvoiceIsRefused() throws Exception {
    when(invoice.getDocumentStatus()).thenReturn("CO");

    assertRefused(extension.handle(crud("POST", null, newRow())), 409,
        PurchaseInvoiceTaxExtension.MSG_LOCKED);
  }

  // ── Múltiple DUA: each row needs DUA and Fecha DUA ───────────────────────────────────────

  @Test
  public void aMultiDuaImportRowWithoutDuaIsRefused() throws Exception {
    when(invoice.isAeatsiiMultiDua()).thenReturn(true);
    JSONObject body = newRow().put(PurchaseInvoiceTaxExtension.FIELD_DUA_DATE, "2026-11-01");

    assertRefused(extension.handle(crud("POST", null, body)), 400,
        PurchaseInvoiceTaxExtension.MSG_DUA_REQUIRED);
  }

  @Test
  public void aMultiDuaLcRowClearingItsStoredDuaDateIsRefused() throws Exception {
    when(invoice.isAeatsiiMultiDua()).thenReturn(true);
    when(invoice.getAeatsiiClaveTipoFc()).thenReturn("LC");
    when(taxRow.getAeatsiiDua()).thenReturn("26ES00281234567890");
    when(taxRow.getAeatsiiFechaDua()).thenReturn(new Date());
    JSONObject body = new JSONObject()
        .put(PurchaseInvoiceTaxExtension.FIELD_DUA_DATE, JSONObject.NULL);

    assertRefused(extension.handle(crud("PATCH", TAX_ID, body)), 400,
        PurchaseInvoiceTaxExtension.MSG_DUA_REQUIRED);
  }

  @Test
  public void aMultiDuaImportRowWithDuaAndDateContinuesToCrud() throws Exception {
    when(invoice.isAeatsiiMultiDua()).thenReturn(true);
    JSONObject body = newRow().put(PurchaseInvoiceTaxExtension.FIELD_DUA, "26ES00281234567890")
        .put(PurchaseInvoiceTaxExtension.FIELD_DUA_DATE, "2026-11-01");

    assertNull(extension.handle(crud("POST", null, body)));
  }

  @Test
  public void aMultiDuaRowKeepingItsStoredDuaContinuesToCrud() throws Exception {
    when(invoice.isAeatsiiMultiDua()).thenReturn(true);
    when(taxRow.getAeatsiiDua()).thenReturn("26ES00281234567890");
    when(taxRow.getAeatsiiFechaDua()).thenReturn(new Date());

    assertNull(extension.handle(crud("PATCH", TAX_ID, new JSONObject().put("taxAmount", 5))));
  }

  @Test
  public void aMultiDuaImportRowWithoutDuaContinuesWhenTheOrgDoesNotFileSii() throws Exception {
    when(siiConfig.isAcogidaAlSII()).thenReturn(false);
    when(invoice.isAeatsiiMultiDua()).thenReturn(true);

    assertNull(extension.handle(crud("POST", null, newRow())));
  }

  @Test
  public void aMultiDuaImportRowWithoutDuaContinuesWhenDatedBeforeTheSiiAdoption()
      throws Exception {
    when(invoice.isAeatsiiMultiDua()).thenReturn(true);
    when(invoice.getAccountingDate()).thenReturn(new Date(-86_400_000L));

    assertNull(extension.handle(crud("POST", null, newRow())));
  }

  /**
   * Múltiple DUA on an invoice that is not an import: the line DUA rule does not apply — the row
   * is refused as not an import instead (422), never as a missing line DUA (400).
   */
  @Test
  public void multiDuaOnANonImportInvoiceIsRefusedAsNotAnImportNotForLineDua() throws Exception {
    when(invoice.isAeatsiiMultiDua()).thenReturn(true);
    when(invoice.getAeatsiiClaveTipoFc()).thenReturn("F1");

    assertNotAnImport(extension.handle(crud("POST", null, newRow())));
  }

  @Test
  public void multiDuaWithTheImportCheckRequiresLineDuaWithoutAnSiiType() throws Exception {
    when(invoice.isAeatsiiMultiDua()).thenReturn(true);
    when(invoice.getAeatsiiClaveTipoFc()).thenReturn(null);
    when(invoice.get(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA)).thenReturn(true);

    assertRefused(extension.handle(crud("POST", null, newRow())), 400,
        PurchaseInvoiceTaxExtension.MSG_DUA_REQUIRED);
  }

  // ── a sent or processed draft is locked too ──────────────────────────────────────────────

  @Test
  public void aDraftAlreadySentToSiiIsLocked() throws Exception {
    when(invoice.isAeatsiiIssent()).thenReturn(true);

    assertRefused(extension.handle(crud("PATCH", TAX_ID, new JSONObject().put("taxAmount", 5))),
        409, PurchaseInvoiceTaxExtension.MSG_LOCKED);
  }

  @Test
  public void aSentDraftNotFlaggedWithRegistralErrorIsLocked() throws Exception {
    when(invoice.isAeatsiiIssent()).thenReturn(true);
    when(invoice.isAeatsiiErrorRegistral()).thenReturn(false);

    assertRefused(extension.handle(crud("PATCH", TAX_ID,
        new JSONObject().put("taxableAmount", 100))), 409, PurchaseInvoiceTaxExtension.MSG_LOCKED);
  }

  /** QA CP-27: a reactivated F5 flagged "Modificada error registral" is corrected, then resent. */
  @Test
  public void aSentDraftFlaggedWithRegistralErrorIsEditable() throws Exception {
    when(invoice.isAeatsiiIssent()).thenReturn(true);
    when(invoice.isAeatsiiErrorRegistral()).thenReturn(true);

    assertNull(extension.handle(crud("PATCH", TAX_ID,
        new JSONObject().put("taxableAmount", 100))));
    assertNull(extension.handle(crud("POST", null, newRow())));
    assertNull(extension.handle(crud("DELETE", TAX_ID, null)));
  }

  @Test
  public void aCompletedInvoiceFlaggedWithRegistralErrorStaysLocked() throws Exception {
    when(invoice.getDocumentStatus()).thenReturn("CO");
    when(invoice.isProcessed()).thenReturn(true);
    when(invoice.isAeatsiiIssent()).thenReturn(true);
    when(invoice.isAeatsiiErrorRegistral()).thenReturn(true);

    assertRefused(extension.handle(crud("DELETE", TAX_ID, null)), 409,
        PurchaseInvoiceTaxExtension.MSG_LOCKED);
  }

  @Test
  public void aProcessedDraftIsLocked() throws Exception {
    when(invoice.isProcessed()).thenReturn(true);

    assertRefused(extension.handle(crud("DELETE", TAX_ID, null)), 409,
        PurchaseInvoiceTaxExtension.MSG_LOCKED);
  }

  // ── where a create finds its parent invoice ──────────────────────────────────────────────

  @Test
  public void aCreateResolvesTheParentFromAnInvoiceObject() throws Exception {
    when(invoice.getDocumentStatus()).thenReturn("CO");
    JSONObject body = new JSONObject()
        .put(PurchaseInvoiceTaxExtension.FIELD_INVOICE, new JSONObject().put("id", INVOICE_ID));

    assertRefused(extension.handle(crud("POST", null, body)), 409,
        PurchaseInvoiceTaxExtension.MSG_LOCKED);
  }

  @Test
  public void aCreateResolvesTheParentFromAnInvoiceId() throws Exception {
    when(invoice.getDocumentStatus()).thenReturn("CO");
    JSONObject body = new JSONObject().put(PurchaseInvoiceTaxExtension.FIELD_INVOICE, INVOICE_ID);

    assertRefused(extension.handle(crud("POST", null, body)), 409,
        PurchaseInvoiceTaxExtension.MSG_LOCKED);
  }

  @Test
  public void aCreateWrappedInDataResolvesItsParentAndIsAManualRow() throws Exception {
    JSONObject row = newRow();
    JSONObject body = new JSONObject().put("data", row);

    assertNull(extension.handle(crud("POST", null, body)));
    assertFalse(row.getBoolean(PurchaseInvoiceTaxExtension.FIELD_RECALCULATE));
    Mockito.verify(OBDal.getInstance()).get(Invoice.class, INVOICE_ID);
  }

  // ── requests that are not tax-row writes pass through ────────────────────────────────────

  @Test
  public void aGetPassesThroughWithoutReading() {
    assertNull(extension.handle(crud("GET", TAX_ID, null)));
    Mockito.verify(OBDal.getInstance(), Mockito.never()).get(InvoiceTax.class, TAX_ID);
  }

  @Test
  public void aNonCrudEndpointPassesThroughWithoutReading() throws Exception {
    NeoContext action = NeoContext.builder()
        .specName("purchase-invoice").entityName("tax")
        .httpMethod("POST").endpointType(NeoEndpointType.ACTION).fieldName("anything")
        .recordId(TAX_ID).requestBody(newRow()).build();

    assertNull(extension.handle(action));
    Mockito.verifyNoInteractions(OBDal.getInstance());
  }

  // ── QA CP-21a: import taxes only ─────────────────────────────────────────────────────────

  @Test
  public void aNonImportTaxIsNotOffered() {
    assertEquals(Optional.of(Boolean.FALSE), extension.offersReference(
        PurchaseInvoiceTaxExtension.FIELD_TAX, LEASE_TAX_ID, Collections.emptyMap()));
  }

  @Test
  public void anImportTaxIsLeftToTheGenericSelector() {
    assertEquals(Optional.empty(), extension.offersReference(
        PurchaseInvoiceTaxExtension.FIELD_TAX, IMPORT_TAX_ID, Collections.emptyMap()));
  }

  @Test
  public void aCompensatoryImportTaxIsLeftToTheGenericSelector() {
    assertEquals(Optional.empty(), extension.offersReference(
        PurchaseInvoiceTaxExtension.FIELD_TAX, COMPENSATORY_TAX_ID, Collections.emptyMap()));
  }

  @Test
  public void anotherReferenceIsLeftToTheGenericSelector() {
    assertEquals(Optional.empty(), extension.offersReference(
        PurchaseInvoiceTaxExtension.FIELD_INVOICE, INVOICE_ID, Collections.emptyMap()));
  }

  @Test
  public void importTaxNamesAreRecognisedWithoutCaseOrAccents() {
    assertTrue(PurchaseInvoiceImportTaxes.isImportTaxName("Compras IGIC IMPORTACIÓN 7%"));
    assertFalse(PurchaseInvoiceImportTaxes.isImportTaxName("Arrendamientos 21% -19%R"));
    assertTrue(PurchaseInvoiceImportTaxes.isCompensatoryTaxName("Importaciones 21% = 0% ISP"));
    assertFalse(PurchaseInvoiceImportTaxes.isCompensatoryTaxName("Importaciones 21%"));
  }

  // ── QA CP-21a: the tax amount is base x rate ─────────────────────────────────────────────

  @Test
  public void aCreateWithAMismatchingTaxAmountSavesBaseTimesRate() throws Exception {
    JSONObject body = newRow().put(PurchaseInvoiceTaxExtension.FIELD_TAX, IMPORT_TAX_ID)
        .put(PurchaseInvoiceTaxExtension.FIELD_TAXABLE_AMOUNT, 1000)
        .put(PurchaseInvoiceTaxExtension.FIELD_TAX_AMOUNT, 999);

    assertNull(extension.handle(crud("POST", null, body)));
    assertEquals(new BigDecimal("210.00"),
        body.get(PurchaseInvoiceTaxExtension.FIELD_TAX_AMOUNT));
  }

  @Test
  public void aCreateWithoutTaxAmountGetsBaseTimesRateRounded() throws Exception {
    JSONObject body = newRow()
        .put(PurchaseInvoiceTaxExtension.FIELD_TAX, new JSONObject().put("id", IMPORT_TAX_ID))
        .put(PurchaseInvoiceTaxExtension.FIELD_TAXABLE_AMOUNT, "333.33");

    assertNull(extension.handle(crud("POST", null, body)));
    assertEquals(new BigDecimal("70.00"),
        body.get(PurchaseInvoiceTaxExtension.FIELD_TAX_AMOUNT));
  }

  @Test
  public void aCompensatoryRowKeepsTheAmountItWasSent() throws Exception {
    JSONObject body = newRow().put(PurchaseInvoiceTaxExtension.FIELD_TAX, COMPENSATORY_TAX_ID)
        .put(PurchaseInvoiceTaxExtension.FIELD_TAXABLE_AMOUNT, -1000)
        .put(PurchaseInvoiceTaxExtension.FIELD_TAX_AMOUNT, 0);

    assertNull(extension.handle(crud("POST", null, body)));
    assertEquals(0, body.get(PurchaseInvoiceTaxExtension.FIELD_TAX_AMOUNT));
  }

  @Test
  public void anUpdateOfTheBaseRecomputesTheStoredRowAmount() throws Exception {
    TaxRate importTax = OBDal.getInstance().get(TaxRate.class, IMPORT_TAX_ID);
    when(taxRow.getTax()).thenReturn(importTax);
    JSONObject body = new JSONObject().put(PurchaseInvoiceTaxExtension.FIELD_TAXABLE_AMOUNT, 500);

    assertNull(extension.handle(crud("PATCH", TAX_ID, body)));
    assertEquals(new BigDecimal("105.00"),
        body.get(PurchaseInvoiceTaxExtension.FIELD_TAX_AMOUNT));
  }

  @Test
  public void anUpdateOfTheAmountAloneIsBroughtBackToBaseTimesRate() throws Exception {
    TaxRate importTax = OBDal.getInstance().get(TaxRate.class, IMPORT_TAX_ID);
    when(taxRow.getTax()).thenReturn(importTax);
    when(taxRow.getTaxableAmount()).thenReturn(new BigDecimal("1000"));
    JSONObject body = new JSONObject().put(PurchaseInvoiceTaxExtension.FIELD_TAX_AMOUNT, 999);

    assertNull(extension.handle(crud("PATCH", TAX_ID, body)));
    assertEquals(new BigDecimal("210.00"),
        body.get(PurchaseInvoiceTaxExtension.FIELD_TAX_AMOUNT));
  }

  @Test
  public void theTaxAmountIsGovernedOnACreateThatNamesTaxAndBase() throws Exception {
    JSONObject body = newRow().put(PurchaseInvoiceTaxExtension.FIELD_TAX, IMPORT_TAX_ID)
        .put(PurchaseInvoiceTaxExtension.FIELD_TAXABLE_AMOUNT, 1000)
        .put(PurchaseInvoiceTaxExtension.FIELD_TAX_AMOUNT, 210);

    assertTrue(extension.governedCreateFields(crud("POST", null, body))
        .contains(PurchaseInvoiceTaxExtension.FIELD_TAX_AMOUNT));
    assertTrue(extension.governedCreateFields(crud("POST", null, newRow())).isEmpty());
  }

  /**
   * ETP-6284 (QA MCP, bug 2): base 1000 with amount 999 made {@code SL_InvoiceTax_Amt}
   * back-compute a base of 4757.14, reported as a superseded {@code taxableAmount} the agent was
   * told to send. The base stands as sent and the amount derives from it, so the base is governed
   * too.
   */
  @Test
  public void theBaseIsGovernedWithTheAmountSoTheBackComputedBaseIsNotSuperseded()
      throws Exception {
    JSONObject body = newRow().put(PurchaseInvoiceTaxExtension.FIELD_TAX, IMPORT_TAX_ID)
        .put(PurchaseInvoiceTaxExtension.FIELD_TAXABLE_AMOUNT, 1000)
        .put(PurchaseInvoiceTaxExtension.FIELD_TAX_AMOUNT, 999);

    assertTrue(extension.governedCreateFields(crud("POST", null, body))
        .contains(PurchaseInvoiceTaxExtension.FIELD_TAXABLE_AMOUNT));
  }

  /**
   * ETP-6284 (QA MCP, bug 3): {@code taxAmount} is derived from the base, so
   * {@code etendo_schema(view:"create")} must not list it as required.
   */
  @Test
  public void theTaxAmountIsServerResolvedOnCreate() {
    assertEquals(Collections.singleton(PurchaseInvoiceTaxExtension.FIELD_TAX_AMOUNT),
        extension.serverResolvedCreateFields());
  }

  // ── ETP-6284 (QA MCP, bug 1): the tax selector offers what the write accepts ────────────

  /**
   * The generic selector answers every purchase tax; the extension serves the same list narrowed
   * to the import taxes ({@code isImportTaxName}, the write check's predicate), the compensatory
   * "=0%" ones included, counted and paged after the filter.
   */
  @Test
  public void theTaxSelectorOffersImportTaxesOnly() throws Exception {
    Column taxColumn = mockTaxColumn();
    JSONArray generic = new JSONArray().put(item(LEASE_TAX_ID, "Arrendamientos 21% -19%R"))
        .put(item(IMPORT_TAX_ID, "Importaciones 21%"))
        .put(item(COMPENSATORY_TAX_ID, "Importaciones 21%=0%"));
    mockTaxCriteria(LEASE_TAX_ID, IMPORT_TAX_ID, COMPENSATORY_TAX_ID);
    try (MockedStatic<NeoSelectorService> selector = mockStatic(NeoSelectorService.class)) {
      selector.when(() -> NeoSelectorService.querySelectorByColumn(any(), eq(taxColumn),
          anyString(), any(), anyInt(), eq(0), any())).thenReturn(NeoResponse.ok(new JSONObject()
              .put("items", generic).put("columns", new JSONArray()).put("totalCount", 3)
              .put("hasMore", false)));

      NeoResponse response = extension.handle(selector(PurchaseInvoiceTaxExtension.FIELD_TAX,
          Map.of("limit", "1", "C_Invoice_ID", INVOICE_ID)));

      JSONObject body = response.getBody();
      assertEquals(200, response.getHttpStatus());
      assertEquals(2, body.getInt("totalCount"));
      assertTrue(body.getBoolean("hasMore"));
      assertEquals(1, body.getJSONArray("items").length());
      assertEquals(IMPORT_TAX_ID, body.getJSONArray("items").getJSONObject(0).getString("id"));
      selector.verify(() -> NeoSelectorService.querySelectorByColumn(any(), eq(taxColumn),
          anyString(), any(), eq(PurchaseInvoiceImportTaxSelector.PAGE_SIZE), eq(0),
          eq(Map.of("C_Invoice_ID", INVOICE_ID))));
    }
  }

  /** A generic selector error is answered as it came; another field's selector is not served. */
  @Test
  public void theTaxSelectorPassesGenericErrorsAndOtherFieldsThrough() throws Exception {
    Column taxColumn = mockTaxColumn();
    try (MockedStatic<NeoSelectorService> selector = mockStatic(NeoSelectorService.class)) {
      selector.when(() -> NeoSelectorService.querySelectorByColumn(any(), eq(taxColumn),
          anyString(), any(), anyInt(), anyInt(), any()))
          .thenReturn(NeoResponse.error(500, "boom"));

      assertEquals(500, extension.handle(selector("C_Tax_ID", Map.of())).getHttpStatus());
      assertNull(extension.handle(selector(PurchaseInvoiceTaxExtension.FIELD_INVOICE, Map.of())));
    }
  }

  private Column mockTaxColumn() {
    Column other = mock(Column.class);
    when(other.getDBColumnName()).thenReturn("C_Invoice_ID");
    Column taxColumn = mock(Column.class);
    when(taxColumn.getDBColumnName()).thenReturn("C_Tax_ID");
    Table table = mock(Table.class);
    when(table.getADColumnList()).thenReturn(List.of(other, taxColumn));
    adTab = mock(Tab.class);
    when(adTab.getTable()).thenReturn(table);
    return taxColumn;
  }

  @SuppressWarnings("unchecked")
  private static void mockTaxCriteria(String... ids) {
    OBDal dal = OBDal.getInstance();
    List<TaxRate> taxes = new java.util.ArrayList<>();
    for (String id : ids) {
      TaxRate tax = dal.get(TaxRate.class, id);
      when(tax.getId()).thenReturn(id);
      taxes.add(tax);
    }
    OBCriteria<TaxRate> criteria = mock(OBCriteria.class);
    when(criteria.add(any())).thenReturn(criteria);
    when(criteria.list()).thenReturn(taxes);
    when(dal.createCriteria(TaxRate.class)).thenReturn(criteria);
  }

  private static JSONObject item(String id, String label) throws Exception {
    return new JSONObject().put("id", id).put("label", label);
  }

  private Tab adTab;

  private NeoContext selector(String field, Map<String, String> params) {
    return NeoContext.builder()
        .specName("purchase-invoice").entityName("tax")
        .httpMethod("GET").endpointType(NeoEndpointType.SELECTOR).fieldName(field)
        .adTab(adTab).sfEntity(mock(SFEntity.class)).queryParams(new HashMap<>(params)).build();
  }
  // ── ETP-6284 (live re-verification, HIGH): the tax is the caller's choice ───────────────

  /**
   * {@code etendo_create} with only {@code taxableAmount} stored the server-defaulted non-import
   * tax "Adquisición Bienes Inversión 10%": the defaults pass put it in the body before the
   * pre-hook, and only a value the caller sends was checked. The caller's key set decides.
   */
  @Test
  public void anMcpCreateWhoseTaxIsOnlyAServerDefaultIsRefusedWithTheImportTaxes()
      throws Exception {
    JSONObject body = newRow().put(PurchaseInvoiceTaxExtension.FIELD_TAX, LEASE_TAX_ID)
        .put(PurchaseInvoiceTaxExtension.FIELD_TAXABLE_AMOUNT, 100);
    NeoContext create = crud("POST", null, body);
    create.setAttribute(NeoContext.ATTR_CLIENT_PROVIDED_FIELDS,
        java.util.Set.of(PurchaseInvoiceTaxExtension.FIELD_PARENT_ID,
            PurchaseInvoiceTaxExtension.FIELD_TAXABLE_AMOUNT));
    JSONArray options = new JSONArray()
        .put(new JSONObject().put("id", IMPORT_TAX_ID).put("label", "Importaciones 21%"));
    try (MockedStatic<NeoReferenceSelectorValidation> validation = mockStatic(
        NeoReferenceSelectorValidation.class, Mockito.CALLS_REAL_METHODS)) {
      validation.when(() -> NeoReferenceSelectorValidation.customizedOptions(any(),
          eq(PurchaseInvoiceTaxExtension.FIELD_TAX), any())).thenReturn(options);

      NeoResponse response = extension.handle(create);

      assertEquals(422, response.getHttpStatus());
      JSONObject error = response.getBody();
      assertEquals(PurchaseInvoiceTaxExtension.ERROR_VALIDATION, error.getString("error"));
      assertEquals(PurchaseInvoiceTaxExtension.FIELD_TAX, error.getString("field"));
      assertEquals(IMPORT_TAX_ID, error.getJSONArray(NeoInvalidReferenceResponse.KEY_OPTIONS)
          .getJSONObject(0).getString("id"));
      assertTrue(error.getString("hint").contains("'options'"));
      assertEquals("Send tax with one of the import taxes the selector of 'tax' returns "
          + "(etendo_selectors on this entity). 'options' lists the first values the selector of "
          + "'tax' offers.", error.getString("hint"));
      assertTrue(error.getString("detail").startsWith("Field 'tax' is required on a tax line"));
    }
  }

  /** REST: the pre-hook runs before any default, so a body without tax is refused as is. */
  @Test
  public void aCreateWithoutTaxOrWithAnEmptyOneIsRefused() throws Exception {
    JSONObject noTax = newRow();
    noTax.remove(PurchaseInvoiceTaxExtension.FIELD_TAX);
    JSONObject emptyTax = newRow().put(PurchaseInvoiceTaxExtension.FIELD_TAX,
        new JSONObject().put("id", ""));

    assertEquals(422, extension.handle(crud("POST", null, noTax)).getHttpStatus());
    assertEquals(422, extension.handle(crud("POST", null, emptyTax)).getHttpStatus());
    assertFalse(extension.handle(crud("POST", null, emptyTax)).getBody()
        .has(NeoInvalidReferenceResponse.KEY_OPTIONS));
  }

  /** An MCP create whose agent sent the tax itself goes on to CRUD. */
  @Test
  public void anMcpCreateWithACallerTaxContinuesToCrud() throws Exception {
    NeoContext create = crud("POST", null, newRow());
    create.setAttribute(NeoContext.ATTR_CLIENT_PROVIDED_FIELDS,
        java.util.Set.of(PurchaseInvoiceTaxExtension.FIELD_TAX));

    assertNull(extension.handle(create));
  }

  @Test
  public void anUpdateClearingTheTaxIsRefused() throws Exception {
    JSONObject body = new JSONObject().put(PurchaseInvoiceTaxExtension.FIELD_TAX, JSONObject.NULL);

    assertEquals(422, extension.handle(crud("PATCH", TAX_ID, body)).getHttpStatus());
  }

  @Test
  public void theTaxIsCallerRequiredAndNeverADefaultOnCreate() {
    assertEquals(Collections.singleton(PurchaseInvoiceTaxExtension.FIELD_TAX),
        extension.callerRequiredCreateFields());
    assertEquals(Collections.singleton(PurchaseInvoiceTaxExtension.FIELD_TAX),
        extension.createUnsetFields());
  }
  // ── ETP-6284 (follow-up): parent in the query string, missing parent, REST defaults ─────

  /**
   * {@code POST /sws/neo/purchase-invoice/tax?parentId=…} with {@code {"taxableAmount":100}}
   * answered 500 (the invoice resolved to null and the default create died in a callout): the
   * query parent is adopted, so the guards run — here the lock of a completed invoice.
   */
  @Test
  public void aRestCreateTakesItsParentFromTheQueryStringAndIsGuarded() throws Exception {
    when(invoice.getDocumentStatus()).thenReturn("CO");
    JSONObject body = new JSONObject().put(PurchaseInvoiceTaxExtension.FIELD_TAXABLE_AMOUNT, 100);
    NeoContext create = NeoContext.builder()
        .specName("purchase-invoice").entityName("tax")
        .httpMethod("POST").endpointType(NeoEndpointType.CRUD).requestBody(body)
        .queryParams(Map.of(PurchaseInvoiceTaxExtension.FIELD_PARENT_ID, INVOICE_ID)).build();

    assertRefused(extension.handle(create), 409, PurchaseInvoiceTaxExtension.MSG_LOCKED);
    assertEquals(INVOICE_ID, body.getString(PurchaseInvoiceTaxExtension.FIELD_PARENT_ID));
  }

  @Test
  public void aParentInTheBodyWinsOverTheQueryString() throws Exception {
    JSONObject body = newRow();
    NeoContext create = NeoContext.builder()
        .specName("purchase-invoice").entityName("tax")
        .httpMethod("POST").endpointType(NeoEndpointType.CRUD).requestBody(body)
        .queryParams(Map.of(PurchaseInvoiceTaxExtension.FIELD_PARENT_ID, "other")).build();

    assertNull(extension.handle(create));
    assertEquals(INVOICE_ID, body.getString(PurchaseInvoiceTaxExtension.FIELD_PARENT_ID));
  }

  /**
   * A create without a readable invoice is 400 on both branches. An unknown or foreign parent is
   * refused before this pre-hook by the write preflight (400 {@code unknown_reference},
   * {@code NeoReferenceOwnershipTest#testRefusesAnUnknownParent}); the extension's own answer for
   * it is the defensive fallback and uses the same status — never the 404 it used to claim.
   */
  @Test
  public void aCreateWithoutAReadableParentIs400() throws Exception {
    JSONObject noParent = new JSONObject().put(PurchaseInvoiceTaxExtension.FIELD_TAX,
        IMPORT_TAX_ID);
    JSONObject unknown = new JSONObject().put(PurchaseInvoiceTaxExtension.FIELD_PARENT_ID, "nope");

    NeoResponse none = extension.handle(crud("POST", null, noParent));
    NeoResponse missing = extension.handle(crud("POST", null, unknown));

    assertEquals(400, none.getHttpStatus());
    assertTrue(none.getBody().toString().contains("needs its invoice"));
    assertEquals(400, missing.getHttpStatus());
    assertTrue(missing.getBody().toString().contains("Unknown purchase invoice: nope."));
  }

  /** REST {@code /tax/defaults} proposed a non-import tax; both channels now drop it. */
  @Test
  public void theDefaultsDropTheTax() throws Exception {
    JSONObject defaults = new JSONObject().put(PurchaseInvoiceTaxExtension.FIELD_TAX, LEASE_TAX_ID)
        .put("tax$_identifier", "Adquisición Bienes Inversión 10%")
        .put(PurchaseInvoiceTaxExtension.FIELD_TAXABLE_AMOUNT, 0);
    NeoContext context = NeoContext.builder()
        .specName("purchase-invoice").entityName("tax")
        .httpMethod("GET").endpointType(NeoEndpointType.DEFAULTS)
        .previousResult(NeoResponse.ok(new JSONObject().put("defaults", defaults))).build();

    NeoResponse response = extension.afterHandle(context);

    JSONObject answered = response.getBody().getJSONObject("defaults");
    assertFalse(answered.has(PurchaseInvoiceTaxExtension.FIELD_TAX));
    assertFalse(answered.has("tax$_identifier"));
    assertTrue(answered.has(PurchaseInvoiceTaxExtension.FIELD_TAXABLE_AMOUNT));
    assertNull(extension.afterHandle(crud("POST", null, newRow())));
  }
  /**
   * QA: on an invoice with tax lines 10 and 20 the defaults proposed line 10. They now propose
   * max(line) + 10, keeping the type the generic default came with.
   */
  @Test
  @SuppressWarnings("unchecked")
  public void theDefaultsProposeTheNextTaxLineNumber() throws Exception {
    org.openbravo.dal.service.OBQuery<InvoiceTax> query =
        mock(org.openbravo.dal.service.OBQuery.class);
    InvoiceTax last = mock(InvoiceTax.class);
    when(last.getLineNo()).thenReturn(20L);
    when(query.uniqueResult()).thenReturn(last);
    when(OBDal.getInstance().createQuery(eq(InvoiceTax.class), anyString())).thenReturn(query);
    JSONObject defaults = new JSONObject().put(PurchaseInvoiceTaxExtension.FIELD_LINE_NO, "10");
    NeoContext context = NeoContext.builder()
        .specName("purchase-invoice").entityName("tax")
        .httpMethod("GET").endpointType(NeoEndpointType.DEFAULTS)
        .queryParams(Map.of(PurchaseInvoiceTaxExtension.FIELD_PARENT_ID, INVOICE_ID))
        .previousResult(NeoResponse.ok(new JSONObject().put("defaults", defaults))).build();

    extension.afterHandle(context);

    assertEquals("30", defaults.get(PurchaseInvoiceTaxExtension.FIELD_LINE_NO));
    Mockito.verify(query).setNamedParameter("invoiceId", INVOICE_ID);
  }

  @Test
  @SuppressWarnings("unchecked")
  public void theFirstTaxLineIsTenAndANumericDefaultStaysNumeric() throws Exception {
    org.openbravo.dal.service.OBQuery<InvoiceTax> query =
        mock(org.openbravo.dal.service.OBQuery.class);
    when(OBDal.getInstance().createQuery(eq(InvoiceTax.class), anyString())).thenReturn(query);
    JSONObject numeric = new JSONObject().put(PurchaseInvoiceTaxExtension.FIELD_LINE_NO, 10);
    JSONObject noParent = new JSONObject().put(PurchaseInvoiceTaxExtension.FIELD_LINE_NO, "10");

    PurchaseInvoiceTaxExtension.proposeNextLineNo(numeric, INVOICE_ID);
    PurchaseInvoiceTaxExtension.proposeNextLineNo(noParent, null);

    assertEquals(10L, numeric.get(PurchaseInvoiceTaxExtension.FIELD_LINE_NO));
    assertEquals("10", noParent.get(PurchaseInvoiceTaxExtension.FIELD_LINE_NO));
  }

  // ── a create without lineNo gets max(line) + 10 (live: /batch created a second line 10) ──

  /** A tax line numbered {@code lineNo}, or {@code null} when there is none. */
  private static InvoiceTax mockTaxLine(Long lineNo) {
    if (lineNo == null) {
      return null;
    }
    InvoiceTax row = mock(InvoiceTax.class);
    when(row.getLineNo()).thenReturn(lineNo);
    return row;
  }

  /** The invoice's last tax line is {@code lineNos[i]} on the i-th read ({@code null}: none). */
  @SuppressWarnings("unchecked")
  private static org.openbravo.dal.service.OBQuery<InvoiceTax> mockLastTaxLine(Long... lineNos) {
    org.openbravo.dal.service.OBQuery<InvoiceTax> query =
        mock(org.openbravo.dal.service.OBQuery.class);
    // doAnswer, not when(...).thenAnswer: the tax-line mocks are stubbed while the argument is
    // built, which must finish before this stubbing starts. returnsElementsOf repeats the last.
    org.mockito.Mockito.doAnswer(org.mockito.AdditionalAnswers.returnsElementsOf(
        java.util.Arrays.stream(lineNos)
            .map(PurchaseInvoiceTaxExtensionTest::mockTaxLine)
            .collect(java.util.stream.Collectors.toList())))
        .when(query).uniqueResult();
    when(OBDal.getInstance().createQuery(eq(InvoiceTax.class), anyString())).thenReturn(query);
    return query;
  }

  @Test
  public void aCreateWithoutLineNoGetsTheNextTaxLineNumber() throws Exception {
    org.openbravo.dal.service.OBQuery<InvoiceTax> query = mockLastTaxLine(10L);
    JSONObject body = newRow().put(PurchaseInvoiceTaxExtension.FIELD_TAXABLE_AMOUNT, 100);

    assertNull(extension.handle(crud("POST", null, body)));

    assertEquals(20L, body.get(PurchaseInvoiceTaxExtension.FIELD_LINE_NO));
    Mockito.verify(query).setNamedParameter("invoiceId", INVOICE_ID);
  }

  @Test
  public void theFirstTaxRowCreatedWithoutLineNoIsLineTen() throws Exception {
    mockLastTaxLine((Long) null);
    JSONObject body = newRow().put(PurchaseInvoiceTaxExtension.FIELD_TAXABLE_AMOUNT, 100);

    assertNull(extension.handle(crud("POST", null, body)));

    assertEquals(10L, body.get(PurchaseInvoiceTaxExtension.FIELD_LINE_NO));
  }

  @Test
  public void aLineNoTheCallerSentIsKept() throws Exception {
    mockLastTaxLine(10L);
    JSONObject body = newRow().put(PurchaseInvoiceTaxExtension.FIELD_TAXABLE_AMOUNT, 100)
        .put(PurchaseInvoiceTaxExtension.FIELD_LINE_NO, 50);

    assertNull(extension.handle(crud("POST", null, body)));

    assertEquals(50, body.get(PurchaseInvoiceTaxExtension.FIELD_LINE_NO));
  }

  /**
   * MCP {@code etendo_create} and MCP {@code /batch}: the defaults pass may already have put a
   * generic {@code lineNo} in the body. Not a key the caller sent, so it is replaced.
   */
  @Test
  public void aServerDefaultLineNoIsReplacedButACallerOneOnMcpIsKept() throws Exception {
    mockLastTaxLine(10L);
    JSONObject defaulted = newRow().put(PurchaseInvoiceTaxExtension.FIELD_LINE_NO, 10);
    NeoContext create = crud("POST", null, defaulted);
    create.setAttribute(NeoContext.ATTR_CLIENT_PROVIDED_FIELDS,
        java.util.Set.of(PurchaseInvoiceTaxExtension.FIELD_TAX));
    JSONObject sent = newRow().put(PurchaseInvoiceTaxExtension.FIELD_LINE_NO, 10);
    NeoContext createSent = crud("POST", null, sent);
    createSent.setAttribute(NeoContext.ATTR_CLIENT_PROVIDED_FIELDS, java.util.Set.of(
        PurchaseInvoiceTaxExtension.FIELD_TAX, PurchaseInvoiceTaxExtension.FIELD_LINE_NO));

    assertNull(extension.handle(create));
    assertNull(extension.handle(createSent));

    assertEquals(20L, defaulted.get(PurchaseInvoiceTaxExtension.FIELD_LINE_NO));
    assertEquals(10, sent.get(PurchaseInvoiceTaxExtension.FIELD_LINE_NO));
  }

  /**
   * Two tax creates in one {@code /batch}: the first row is flushed by its create, so the second
   * create's in-session read sees it (modelled as the second read returning line 10).
   */
  @Test
  public void twoCreatesInOneBatchGetTenAndTwenty() throws Exception {
    mockLastTaxLine(null, 10L);
    JSONObject first = newRow();
    JSONObject second = newRow();

    assertNull(extension.handle(crud("POST", null, first)));
    assertNull(extension.handle(crud("POST", null, second)));

    assertEquals(10L, first.get(PurchaseInvoiceTaxExtension.FIELD_LINE_NO));
    assertEquals(20L, second.get(PurchaseInvoiceTaxExtension.FIELD_LINE_NO));
  }

  /** An update never renumbers the row. */
  @Test
  public void anUpdateWithoutLineNoLeavesItAlone() throws Exception {
    mockLastTaxLine(10L);
    JSONObject body = new JSONObject().put(PurchaseInvoiceTaxExtension.FIELD_TAXABLE_AMOUNT, 5);

    assertNull(extension.handle(crud("PATCH", TAX_ID, body)));

    assertFalse(body.has(PurchaseInvoiceTaxExtension.FIELD_LINE_NO));
  }

  // ── import invoices only (FC1000070: a row saved while the check was on in the unsaved form) ─

  /** An invoice that is not an import: the check not stored on and an SII type other than F5/LC. */
  private void notAnImport() {
    when(invoice.getAeatsiiClaveTipoFc()).thenReturn("F1");
    when(invoice.get(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA)).thenReturn(false);
  }

  private static void assertNotAnImport(NeoResponse response) throws Exception {
    assertEquals(422, response.getHttpStatus());
    JSONObject error = response.getBody();
    assertEquals(PurchaseInvoiceTaxExtension.ERROR_VALIDATION, error.getString("error"));
    assertEquals(PurchaseInvoiceTaxExtension.FIELD_TAX, error.getString("field"));
    assertTrue(error.getString("detail").startsWith("Import taxes can only be added"));
    assertTrue(error.has("hint"));
  }

  @Test
  public void creatingARowOnAnInvoiceThatIsNotAnImportIsRefused() throws Exception {
    notAnImport();
    JSONObject body = newRow().put(PurchaseInvoiceTaxExtension.FIELD_TAXABLE_AMOUNT, 100);

    assertNotAnImport(extension.handle(crud("POST", null, body)));
  }

  @Test
  public void updatingARowOfAnInvoiceUncheckedLaterIsRefused() throws Exception {
    notAnImport();

    assertNotAnImport(extension.handle(crud("PATCH", TAX_ID,
        new JSONObject().put(PurchaseInvoiceTaxExtension.FIELD_TAXABLE_AMOUNT, 200))));
  }

  @Test
  public void deletingARowOfAnInvoiceUncheckedLaterIsAllowed() throws Exception {
    notAnImport();

    assertNull(extension.handle(crud("DELETE", TAX_ID, null)));
  }

  @Test
  public void creatingARowOnAnInvoiceWithTheStoredCheckOnIsAllowed() throws Exception {
    when(invoice.getAeatsiiClaveTipoFc()).thenReturn("F1");
    when(invoice.get(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA)).thenReturn(true);
    JSONObject body = newRow().put(PurchaseInvoiceTaxExtension.FIELD_TAXABLE_AMOUNT, 100);

    assertNull(extension.handle(crud("POST", null, body)));
  }

  @Test
  public void creatingARowOnALegacyLcImportIsAllowed() throws Exception {
    when(invoice.getAeatsiiClaveTipoFc()).thenReturn("LC");
    JSONObject body = newRow().put(PurchaseInvoiceTaxExtension.FIELD_TAXABLE_AMOUNT, 100);

    assertNull(extension.handle(crud("POST", null, body)));
  }
}
