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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Date;
import java.util.Map;

import org.codehaus.jettison.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.openbravo.base.model.Entity;
import org.openbravo.base.model.Property;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.datamodel.Table;
import org.openbravo.model.ad.ui.Tab;
import org.openbravo.model.common.enterprise.Organization;
import org.openbravo.model.common.invoice.Invoice;
import org.openbravo.module.sii.data.AEATSIIConfig;
import org.openbravo.module.sii.utils.SIIUtils;

/**
 * Unit tests for {@link PurchaseInvoiceImportDua}: the header rule of the "Importación con DUA"
 * check — DUA and DUA date required unless Multiple DUA, only for an organization that files SII
 * for the invoice (independent of the SII invoice type) — and the flag gate on turning the check
 * on. By default the organization files SII (adopted before the invoice's accounting date).
 * Also the SII invoice type F5 an import with the check on gets on the MCP / API paths (QA
 * CP-21b): on a header write, before completion, and its governed-field declaration; and the
 * refusal to complete an import that has no import tax line.
 *
 * @covers com.etendoerp.go.schemaforge.PurchaseInvoiceImportDua
 */
public class PurchaseInvoiceImportDuaTest {

  private static final String INVOICE_ID = "pinv-import";
  private static final String ORG_ID = "org-sii";

  private MockedStatic<OBDal> obDal;
  private MockedStatic<SiiImportDuaFlag> flag;
  private MockedStatic<OBContext> obContext;
  private MockedStatic<SIIUtils> siiUtils;
  private OBDal dal;
  private Invoice stored;
  private AEATSIIConfig siiConfig;
  private Organization org;

  @Before
  public void setUp() {
    flag = mockStatic(SiiImportDuaFlag.class, Mockito.CALLS_REAL_METHODS);
    flag.when(SiiImportDuaFlag::isEnabled).thenReturn(true);
    obDal = mockStatic(OBDal.class);
    dal = mock(OBDal.class);
    obDal.when(OBDal::getInstance).thenReturn(dal);
    stored = mock(Invoice.class);
    when(dal.get(Invoice.class, INVOICE_ID)).thenReturn(stored);
    when(stored.isAeatsiiMultiDua()).thenReturn(false);

    org = mock(Organization.class);
    when(org.getId()).thenReturn(ORG_ID);
    when(stored.getOrganization()).thenReturn(org);
    when(stored.getAccountingDate()).thenReturn(new Date());
    when(dal.get(Organization.class, ORG_ID)).thenReturn(org);
    obContext = mockStatic(OBContext.class);
    obContext.when(() -> OBContext.setAdminMode(anyBoolean())).thenAnswer(i -> null);
    obContext.when(OBContext::restorePreviousMode).thenAnswer(i -> null);
    OBContext ctx = mock(OBContext.class);
    when(ctx.getCurrentOrganization()).thenReturn(org);
    obContext.when(OBContext::getOBContext).thenReturn(ctx);
    siiConfig = mock(AEATSIIConfig.class);
    when(siiConfig.isAcogidaAlSII()).thenReturn(true);
    when(siiConfig.getFechaAcogidaSII()).thenReturn(new Date(0L));
    siiUtils = mockStatic(SIIUtils.class);
    siiUtils.when(() -> SIIUtils.getSiiConfigFromOrg(any(Organization.class)))
        .thenReturn(siiConfig);
  }

  @After
  public void tearDown() {
    siiUtils.close();
    obContext.close();
    obDal.close();
    flag.close();
  }

  private static NeoContext crud(String method, String recordId, JSONObject body) {
    return NeoContext.builder().specName("purchase-invoice").entityName("header")
        .httpMethod(method).endpointType(NeoEndpointType.CRUD).recordId(recordId)
        .requestBody(body).build();
  }

  private static void assertRefused(NeoResponse response, int status) throws Exception {
    assertEquals(status, response.getHttpStatus());
  }

  @Test
  public void turningTheCheckOnWithoutDuaIsRefused() throws Exception {
    JSONObject body = new JSONObject().put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, true);

    assertRefused(PurchaseInvoiceImportDua.checkHeaderWrite(crud("PATCH", INVOICE_ID, body)), 400);
  }

  @Test
  public void turningTheCheckOnWithDuaAndDateContinues() throws Exception {
    JSONObject body = new JSONObject().put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, "Y")
        .put(PurchaseInvoiceImportDua.FIELD_DUA, "26ES00281234567890")
        .put(PurchaseInvoiceImportDua.FIELD_DUA_DATE, "2026-11-01");

    assertNull(PurchaseInvoiceImportDua.checkHeaderWrite(crud("PATCH", INVOICE_ID, body)));
  }

  @Test
  public void multipleDuaWaivesTheHeaderDua() throws Exception {
    JSONObject body = new JSONObject().put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, true)
        .put(PurchaseInvoiceImportDua.FIELD_MULTI_DUA, true);

    assertNull(PurchaseInvoiceImportDua.checkHeaderWrite(crud("POST", null, body)));
  }

  @Test
  public void anUnrelatedWriteOnAStoredImportWithoutDuaIsRefused() throws Exception {
    when(stored.get(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA)).thenReturn(true);

    assertRefused(PurchaseInvoiceImportDua.checkHeaderWrite(
        crud("PATCH", INVOICE_ID, new JSONObject().put("description", "x"))), 400);
  }

  @Test
  public void aStoredImportWithItsDuaContinues() throws Exception {
    when(stored.get(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA)).thenReturn("Y");
    when(stored.getAeatsiiDua()).thenReturn("26ES00281234567890");
    when(stored.getAeatsiiFechaDua()).thenReturn(new Date());

    assertNull(PurchaseInvoiceImportDua.checkHeaderWrite(
        crud("PATCH", INVOICE_ID, new JSONObject().put("description", "x"))));
  }

  @Test
  public void withoutTheCheckNothingIsRequired() throws Exception {
    assertNull(PurchaseInvoiceImportDua.checkHeaderWrite(
        crud("PATCH", INVOICE_ID, new JSONObject().put("description", "x"))));
  }

  @Test
  public void aLegacyF5WithoutTheCheckNeedsItsDua() throws Exception {
    when(stored.getAeatsiiClaveTipoFc()).thenReturn("F5");

    NeoResponse response = PurchaseInvoiceImportDua.checkHeaderWrite(
        crud("PATCH", INVOICE_ID, new JSONObject().put("description", "x")));

    // check off (stored N), no DUA, SII active: refused with the import-DUA key
    assertRefused(response, 400);
    assertEquals(PurchaseInvoiceImportDua.MSG_DUA_REQUIRED, response.getBody()
        .getJSONObject("error").getJSONArray(NeoProcessService.MESSAGE_KEYS).getString(0));
  }

  @Test
  public void settingTypeLcWithoutDuaIsRefused() throws Exception {
    JSONObject body = new JSONObject().put(PurchaseInvoiceImportDua.FIELD_SII_TYPE, "LC");

    assertRefused(PurchaseInvoiceImportDua.checkHeaderWrite(crud("PATCH", INVOICE_ID, body)), 400);
  }

  @Test
  public void uncheckingAndMovingTheTypeAwayFromF5InOneSaveNeedsNoDua() throws Exception {
    when(stored.get(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA)).thenReturn("Y");
    when(stored.getAeatsiiClaveTipoFc()).thenReturn("F5");
    JSONObject body = new JSONObject().put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, "N")
        .put(PurchaseInvoiceImportDua.FIELD_SII_TYPE, "F1");

    assertNull(PurchaseInvoiceImportDua.checkHeaderWrite(crud("PATCH", INVOICE_ID, body)));
  }

  @Test
  public void uncheckingAStoredImportWithNoTypeNeedsNoDua() throws Exception {
    when(stored.get(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA)).thenReturn(true);
    JSONObject body = new JSONObject().put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, false);

    assertNull(PurchaseInvoiceImportDua.checkHeaderWrite(crud("PATCH", INVOICE_ID, body)));
  }

  @Test
  public void uncheckingWhileTheStoredTypeStaysF5StillNeedsTheDua() throws Exception {
    when(stored.get(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA)).thenReturn("Y");
    when(stored.getAeatsiiClaveTipoFc()).thenReturn("F5");
    JSONObject body = new JSONObject().put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, "N");

    assertRefused(PurchaseInvoiceImportDua.checkHeaderWrite(crud("PATCH", INVOICE_ID, body)), 400);
  }

  @Test
  public void turningTheCheckOnWhileTheFlagIsOffIs403() throws Exception {
    flag.when(SiiImportDuaFlag::isEnabled).thenReturn(false);
    JSONObject body = new JSONObject().put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, true)
        .put(PurchaseInvoiceImportDua.FIELD_MULTI_DUA, true);

    assertRefused(PurchaseInvoiceImportDua.checkHeaderWrite(crud("POST", null, body)), 403);
  }

  @Test
  public void turningTheCheckOnOverAStoredUncheckedInvoiceWhileTheFlagIsOffIs403()
      throws Exception {
    flag.when(SiiImportDuaFlag::isEnabled).thenReturn(false);
    when(stored.get(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA)).thenReturn("N");
    JSONObject body = new JSONObject().put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, true)
        .put(PurchaseInvoiceImportDua.FIELD_MULTI_DUA, true);

    assertRefused(PurchaseInvoiceImportDua.checkHeaderWrite(crud("PATCH", INVOICE_ID, body)), 403);
  }

  @Test
  public void resendingTheCheckOnAnAlreadyCheckedInvoiceWhileTheFlagIsOffIsNotRefused()
      throws Exception {
    flag.when(SiiImportDuaFlag::isEnabled).thenReturn(false);
    when(stored.get(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA)).thenReturn("Y");
    when(stored.getAeatsiiDua()).thenReturn("26ES00281234567890");
    when(stored.getAeatsiiFechaDua()).thenReturn(new Date());
    JSONObject body = new JSONObject().put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, true)
        .put("description", "x");

    assertNull(PurchaseInvoiceImportDua.checkHeaderWrite(crud("PATCH", INVOICE_ID, body)));
  }

  // ── the requirement holds only where the organization files SII ─────────────────────────

  @Test
  public void aNonSiiOrgWithTheCheckOnAndNoDuaIsAccepted() throws Exception {
    when(siiConfig.isAcogidaAlSII()).thenReturn(false);
    JSONObject body = new JSONObject().put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, true);

    assertNull(PurchaseInvoiceImportDua.checkHeaderWrite(crud("PATCH", INVOICE_ID, body)));
  }

  @Test
  public void anSiiOrgWithTheCheckOnAndNoDuaIs400() throws Exception {
    JSONObject body = new JSONObject().put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, true)
        .put(PurchaseInvoiceImportDua.FIELD_ORG, ORG_ID)
        .put(PurchaseInvoiceImportDua.FIELD_DUA, "");

    NeoResponse response = PurchaseInvoiceImportDua.checkHeaderWrite(
        crud("PATCH", INVOICE_ID, body));

    assertRefused(response, 400);
    assertEquals(PurchaseInvoiceImportDua.MSG_DUA_REQUIRED, response.getBody()
        .getJSONObject("error").getJSONArray(NeoProcessService.MESSAGE_KEYS).getString(0));
  }

  @Test
  public void anInvoiceDatedBeforeTheSiiAdoptionNeedsNoDua() throws Exception {
    when(siiConfig.getFechaAcogidaSII()).thenReturn(new Date());
    JSONObject body = new JSONObject().put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, true)
        .put(PurchaseInvoiceImportDua.FIELD_ACCOUNTING_DATE, "2020-01-15");

    assertNull(PurchaseInvoiceImportDua.checkHeaderWrite(crud("PATCH", INVOICE_ID, body)));
  }

  @Test
  public void aNonSiiOrgCreatingAnImportWithoutDuaIsAccepted() throws Exception {
    when(siiConfig.isAcogidaAlSII()).thenReturn(false);
    JSONObject body = new JSONObject().put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, true);

    assertNull(PurchaseInvoiceImportDua.checkHeaderWrite(crud("POST", null, body)));
  }

  @Test
  public void aReadIsNotChecked() {
    assertNull(PurchaseInvoiceImportDua.checkHeaderWrite(crud("GET", INVOICE_ID, null)));
  }
  // ── orgFilesSii(String, Date): Classic's "files SII for this date" criterion ─────────────

  private static final String PLAIN_ORG_ID = "org-plain";
  private static final long DAY = 86_400_000L;

  @Test
  public void aBlankOrgDoesNotFileSii() {
    assertFalse(PurchaseInvoiceImportDua.orgFilesSii((String) null, new Date()));
    assertFalse(PurchaseInvoiceImportDua.orgFilesSii("  ", new Date()));
    siiUtils.verifyNoInteractions();
  }

  @Test
  public void anOrgWithoutAnActiveSiiConfigDoesNotFileSii() {
    when(siiConfig.isAcogidaAlSII()).thenReturn(false);

    assertFalse(PurchaseInvoiceImportDua.orgFilesSii(ORG_ID, new Date()));
    // one lookup: the adoption date is never read off a config that is not "Acogida al SII"
    siiUtils.verify(() -> SIIUtils.getSiiConfigFromOrg(org));
    Mockito.verify(siiConfig, Mockito.never()).getFechaAcogidaSII();
  }

  @Test
  public void anOrgWhoseSiiConfigIsMissingDoesNotFileSii() {
    siiUtils.when(() -> SIIUtils.getSiiConfigFromOrg(any(Organization.class))).thenReturn(null);

    assertFalse(PurchaseInvoiceImportDua.orgFilesSii(ORG_ID, new Date()));
  }

  @Test
  public void anUnknownOrgDoesNotFileSii() {
    when(dal.get(Organization.class, ORG_ID)).thenReturn(null);

    assertFalse(PurchaseInvoiceImportDua.orgFilesSii(ORG_ID, new Date()));
    siiUtils.verifyNoInteractions();
  }

  @Test
  public void aConfigWithoutAdoptionDateDoesNotFileSii() {
    when(siiConfig.getFechaAcogidaSII()).thenReturn(null);

    assertFalse(PurchaseInvoiceImportDua.orgFilesSii(ORG_ID, new Date()));
  }

  @Test
  public void anAccountingDateOnTheAdoptionDateFilesSii() {
    assertTrue(PurchaseInvoiceImportDua.orgFilesSii(ORG_ID, new Date(0L)));
  }

  @Test
  public void anAccountingDateTheDayBeforeTheAdoptionDoesNotFileSii() {
    assertFalse(PurchaseInvoiceImportDua.orgFilesSii(ORG_ID, new Date(-DAY)));
  }

  @Test
  public void anUnknownAccountingDateReadsAsAdopted() {
    assertTrue(PurchaseInvoiceImportDua.orgFilesSii(ORG_ID, null));
  }

  @Test
  public void aFailingLookupReadsAsNotFilingSiiAndRestoresTheMode() {
    siiUtils.when(() -> SIIUtils.getSiiConfigFromOrg(any(Organization.class)))
        .thenThrow(new IllegalStateException("boom"));

    assertFalse(PurchaseInvoiceImportDua.orgFilesSii(ORG_ID, new Date()));
    obContext.verify(() -> OBContext.setAdminMode(true));
    obContext.verify(OBContext::restorePreviousMode);
  }

  // ── orgFilesSii(Invoice): accounting date, else invoice date ─────────────────────────────

  @Test
  public void aStoredInvoiceIsJudgedByItsAccountingDate() {
    when(stored.getAccountingDate()).thenReturn(new Date(-DAY));
    when(stored.getInvoiceDate()).thenReturn(new Date());

    assertFalse(PurchaseInvoiceImportDua.orgFilesSii(stored));
  }

  @Test
  public void aStoredInvoiceWithoutAccountingDateFallsBackToItsInvoiceDate() {
    when(stored.getAccountingDate()).thenReturn(null);
    when(stored.getInvoiceDate()).thenReturn(new Date(-DAY));

    assertFalse(PurchaseInvoiceImportDua.orgFilesSii(stored));
    when(stored.getInvoiceDate()).thenReturn(new Date(DAY));
    assertTrue(PurchaseInvoiceImportDua.orgFilesSii(stored));
  }

  @Test
  public void aStoredInvoiceWithoutOrgDoesNotFileSii() {
    when(stored.getOrganization()).thenReturn(null);

    assertFalse(PurchaseInvoiceImportDua.orgFilesSii(stored));
    assertFalse(PurchaseInvoiceImportDua.orgFilesSii((Invoice) null));
    siiUtils.verifyNoInteractions();
  }

  // ── the request merged over the stored invoice: organization and dates ───────────────────

  /** Only {@link #ORG_ID} files SII; {@link #PLAIN_ORG_ID} does not. */
  private Organization onlyTheSiiOrgFilesSii() {
    Organization plain = mock(Organization.class);
    when(plain.getId()).thenReturn(PLAIN_ORG_ID);
    when(dal.get(Organization.class, PLAIN_ORG_ID)).thenReturn(plain);
    AEATSIIConfig plainConfig = mock(AEATSIIConfig.class);
    when(plainConfig.isAcogidaAlSII()).thenReturn(false);
    siiUtils.when(() -> SIIUtils.getSiiConfigFromOrg(plain)).thenReturn(plainConfig);
    return plain;
  }

  @Test
  public void aBodyOrgSentAsAnObjectOverridesTheStoredOne() throws Exception {
    Organization plain = onlyTheSiiOrgFilesSii();
    JSONObject body = new JSONObject().put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, true)
        .put(PurchaseInvoiceImportDua.FIELD_ORG, new JSONObject().put("id", PLAIN_ORG_ID));

    assertNull(PurchaseInvoiceImportDua.checkHeaderWrite(crud("PATCH", INVOICE_ID, body)));
    siiUtils.verify(() -> SIIUtils.getSiiConfigFromOrg(plain));
  }

  @Test
  public void aBodyOrgSentAsAStringOverridesTheStoredOne() throws Exception {
    Organization plain = onlyTheSiiOrgFilesSii();
    when(stored.getOrganization()).thenReturn(plain);
    JSONObject body = new JSONObject().put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, true)
        .put(PurchaseInvoiceImportDua.FIELD_ORG, ORG_ID);

    assertRefused(PurchaseInvoiceImportDua.checkHeaderWrite(crud("PATCH", INVOICE_ID, body)), 400);
  }

  @Test
  public void aBodyWithoutOrgUsesTheStoredOne() throws Exception {
    Organization plain = onlyTheSiiOrgFilesSii();
    when(stored.getOrganization()).thenReturn(plain);
    JSONObject body = new JSONObject().put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, true);

    assertNull(PurchaseInvoiceImportDua.checkHeaderWrite(crud("PATCH", INVOICE_ID, body)));
    siiUtils.verify(() -> SIIUtils.getSiiConfigFromOrg(plain));
    siiUtils.verify(() -> SIIUtils.getSiiConfigFromOrg(org), Mockito.never());
  }

  @Test
  public void aBodyWithoutDatesUsesTheStoredAccountingDate() throws Exception {
    when(stored.getAccountingDate()).thenReturn(new Date(-DAY));
    JSONObject body = new JSONObject().put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, true);

    assertNull(PurchaseInvoiceImportDua.checkHeaderWrite(crud("PATCH", INVOICE_ID, body)));
  }

  @Test
  public void withoutAnyAccountingDateTheBodyInvoiceDateDecides() throws Exception {
    when(stored.getAccountingDate()).thenReturn(null);
    when(stored.getInvoiceDate()).thenReturn(new Date());
    JSONObject body = new JSONObject().put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, true)
        .put(PurchaseInvoiceImportDua.FIELD_INVOICE_DATE, "1969-12-01");

    assertNull(PurchaseInvoiceImportDua.checkHeaderWrite(crud("PATCH", INVOICE_ID, body)));
  }

  @Test
  public void turningTheCheckOffWhileTheFlagIsOffIsNotGated() throws Exception {
    flag.when(SiiImportDuaFlag::isEnabled).thenReturn(false);
    JSONObject body = new JSONObject().put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, false);

    assertNull(PurchaseInvoiceImportDua.checkHeaderWrite(crud("PATCH", INVOICE_ID, body)));
  }

  // ── QA CP-21b: an import of an SII organization is written as F5 ─────────────────────────

  private void storedImportDraft(String type) {
    when(stored.get(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA)).thenReturn(true);
    when(stored.getAeatsiiClaveTipoFc()).thenReturn(type);
    when(stored.getDocumentStatus()).thenReturn("DR");
    when(stored.isProcessed()).thenReturn(false);
    when(stored.isAeatsiiIssent()).thenReturn(false);
  }

  private static NeoContext complete(String recordId) throws Exception {
    return NeoContext.builder().specName("purchase-invoice").entityName("header")
        .httpMethod("POST").endpointType(NeoEndpointType.ACTION)
        .fieldName("documentAction").recordId(recordId)
        .requestBody(new JSONObject().put("docAction", "CO")).build();
  }

  @Test
  public void aCreateWithTheCheckOnAndNoTypeGetsF5() throws Exception {
    JSONObject body = new JSONObject().put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, true)
        .put(PurchaseInvoiceImportDua.FIELD_DUA, "26ES00281234567890")
        .put(PurchaseInvoiceImportDua.FIELD_DUA_DATE, "2026-11-01");

    PurchaseInvoiceImportDua.applyImportInvoiceType(crud("POST", null, body));

    assertEquals("F5", body.getString(PurchaseInvoiceImportDua.FIELD_SII_TYPE));
  }

  @Test
  public void aCreateWithTheCheckOnAndTheCalloutF1GetsF5() throws Exception {
    JSONObject body = new JSONObject().put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, true)
        .put(PurchaseInvoiceImportDua.FIELD_SII_TYPE, "F1");

    PurchaseInvoiceImportDua.applyImportInvoiceType(crud("POST", null, body));

    assertEquals("F5", body.getString(PurchaseInvoiceImportDua.FIELD_SII_TYPE));
  }

  @Test
  public void anExplicitLcIsKept() throws Exception {
    JSONObject body = new JSONObject().put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, true)
        .put(PurchaseInvoiceImportDua.FIELD_SII_TYPE, "LC");

    PurchaseInvoiceImportDua.applyImportInvoiceType(crud("POST", null, body));

    assertEquals("LC", body.getString(PurchaseInvoiceImportDua.FIELD_SII_TYPE));
  }

  @Test
  public void aNonSiiOrgKeepsItsType() throws Exception {
    when(siiConfig.isAcogidaAlSII()).thenReturn(false);
    JSONObject body = new JSONObject().put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, true);

    PurchaseInvoiceImportDua.applyImportInvoiceType(crud("POST", null, body));

    assertFalse(body.has(PurchaseInvoiceImportDua.FIELD_SII_TYPE));
  }

  @Test
  public void uncheckingWithF1IsNotTurnedBackIntoF5() throws Exception {
    storedImportDraft("F5");
    JSONObject body = new JSONObject().put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, false)
        .put(PurchaseInvoiceImportDua.FIELD_SII_TYPE, "F1");

    PurchaseInvoiceImportDua.applyImportInvoiceType(crud("PATCH", INVOICE_ID, body));

    assertEquals("F1", body.getString(PurchaseInvoiceImportDua.FIELD_SII_TYPE));
  }

  @Test
  public void uncheckingAnF5DraftAloneWritesF1AndDeclaresIt() throws Exception {
    storedImportDraft("F5");
    JSONObject body = new JSONObject().put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, false);
    NeoContext context = crud("PATCH", INVOICE_ID, body);

    PurchaseInvoiceImportDua.applyImportInvoiceType(context);

    assertEquals("F1", body.getString(PurchaseInvoiceImportDua.FIELD_SII_TYPE));
    Map<?, ?> written = (Map<?, ?>) context.getAttribute(NeoContext.ATTR_SERVER_WRITTEN_FIELDS);
    assertEquals("F5", written.get(PurchaseInvoiceImportDua.FIELD_SII_TYPE));
  }

  @Test
  public void uncheckingAnLcDraftWritesF1() throws Exception {
    storedImportDraft("LC");
    JSONObject body = new JSONObject().put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, "N");

    PurchaseInvoiceImportDua.applyImportInvoiceType(crud("PUT", INVOICE_ID, body));

    assertEquals("F1", body.getString(PurchaseInvoiceImportDua.FIELD_SII_TYPE));
  }

  @Test
  public void uncheckingWithTheFlagOffStillWritesF1() throws Exception {
    flag.when(SiiImportDuaFlag::isEnabled).thenReturn(false);
    storedImportDraft("F5");
    JSONObject body = new JSONObject().put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, false);

    PurchaseInvoiceImportDua.applyImportInvoiceType(crud("PATCH", INVOICE_ID, body));

    assertEquals("F1", body.getString(PurchaseInvoiceImportDua.FIELD_SII_TYPE));
  }

  @Test
  public void uncheckingWithAnExplicitTypeKeepsTheCallersType() throws Exception {
    storedImportDraft("F5");
    JSONObject body = new JSONObject().put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, false)
        .put(PurchaseInvoiceImportDua.FIELD_SII_TYPE, "LC");
    NeoContext context = crud("PATCH", INVOICE_ID, body);

    PurchaseInvoiceImportDua.applyImportInvoiceType(context);

    assertEquals("LC", body.getString(PurchaseInvoiceImportDua.FIELD_SII_TYPE));
    assertNull(context.getAttribute(NeoContext.ATTR_SERVER_WRITTEN_FIELDS));
  }

  @Test
  public void uncheckingOnMcpLooksAtTheCallersOwnKeys() throws Exception {
    storedImportDraft("F5");
    // The callout re-fire may have put a type in the body; the caller sent only the check.
    JSONObject body = new JSONObject().put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, false)
        .put(PurchaseInvoiceImportDua.FIELD_SII_TYPE, "F5");
    NeoContext context = crud("PUT", INVOICE_ID, body);
    context.setAttribute(NeoContext.ATTR_CLIENT_SENT_VALUES,
        new JSONObject().put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, false));

    PurchaseInvoiceImportDua.applyImportInvoiceType(context);

    assertEquals("F1", body.getString(PurchaseInvoiceImportDua.FIELD_SII_TYPE));
  }

  @Test
  public void uncheckingKeepsTheTypeOutsideSiiLockedOrNotStoredOn() throws Exception {
    // Organization that does not file SII.
    storedImportDraft("F5");
    when(siiConfig.isAcogidaAlSII()).thenReturn(false);
    JSONObject noSii = new JSONObject().put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, false);
    PurchaseInvoiceImportDua.applyImportInvoiceType(crud("PATCH", INVOICE_ID, noSii));
    assertFalse(noSii.has(PurchaseInvoiceImportDua.FIELD_SII_TYPE));

    // Invoice date before the SII adoption date.
    when(siiConfig.isAcogidaAlSII()).thenReturn(true);
    when(siiConfig.getFechaAcogidaSII()).thenReturn(new Date(Long.MAX_VALUE / 2));
    JSONObject beforeAdoption = new JSONObject()
        .put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, false);
    PurchaseInvoiceImportDua.applyImportInvoiceType(crud("PATCH", INVOICE_ID, beforeAdoption));
    assertFalse(beforeAdoption.has(PurchaseInvoiceImportDua.FIELD_SII_TYPE));
    when(siiConfig.getFechaAcogidaSII()).thenReturn(new Date(0L));

    // Already sent to SII.
    when(stored.isAeatsiiIssent()).thenReturn(true);
    JSONObject sent = new JSONObject().put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, false);
    PurchaseInvoiceImportDua.applyImportInvoiceType(crud("PATCH", INVOICE_ID, sent));
    assertFalse(sent.has(PurchaseInvoiceImportDua.FIELD_SII_TYPE));
    when(stored.isAeatsiiIssent()).thenReturn(false);

    // A legacy F5 whose stored check is off: sending false is not turning it off.
    when(stored.get(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA)).thenReturn(false);
    JSONObject legacy = new JSONObject().put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, false);
    PurchaseInvoiceImportDua.applyImportInvoiceType(crud("PATCH", INVOICE_ID, legacy));
    assertFalse(legacy.has(PurchaseInvoiceImportDua.FIELD_SII_TYPE));
  }

  @Test
  public void uncheckingAnF1DraftLeavesTheType() throws Exception {
    storedImportDraft("F1");
    JSONObject body = new JSONObject().put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, false);

    PurchaseInvoiceImportDua.applyImportInvoiceType(crud("PATCH", INVOICE_ID, body));

    assertFalse(body.has(PurchaseInvoiceImportDua.FIELD_SII_TYPE));
  }

  @Test
  public void anUpdateOfAStoredImportDraftOnF1GetsF5() throws Exception {
    storedImportDraft("F1");
    JSONObject body = new JSONObject().put("description", "x");

    PurchaseInvoiceImportDua.applyImportInvoiceType(crud("PATCH", INVOICE_ID, body));

    assertEquals("F5", body.getString(PurchaseInvoiceImportDua.FIELD_SII_TYPE));
  }

  @Test
  public void anUpdateOfACompletedInvoiceIsLeftAlone() throws Exception {
    storedImportDraft("F1");
    when(stored.getDocumentStatus()).thenReturn("CO");
    JSONObject body = new JSONObject().put("description", "x");

    PurchaseInvoiceImportDua.applyImportInvoiceType(crud("PATCH", INVOICE_ID, body));

    assertFalse(body.has(PurchaseInvoiceImportDua.FIELD_SII_TYPE));
  }

  @Test
  public void withTheFlagOffTheTypeIsLeftAlone() throws Exception {
    flag.when(SiiImportDuaFlag::isEnabled).thenReturn(false);
    JSONObject body = new JSONObject().put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, true);

    PurchaseInvoiceImportDua.applyImportInvoiceType(crud("POST", null, body));

    assertFalse(body.has(PurchaseInvoiceImportDua.FIELD_SII_TYPE));
  }

  @Test
  public void completingAStoredImportDraftOnF1WritesF5First() throws Exception {
    storedImportDraft("F1");

    PurchaseInvoiceImportDua.alignInvoiceTypeBeforeCompletion(complete(INVOICE_ID));

    verify(stored).setAeatsiiClaveTipoFc("F5");
    verify(dal).flush();
  }

  @Test
  public void completingAStoredLcImportKeepsLc() throws Exception {
    storedImportDraft("LC");

    PurchaseInvoiceImportDua.alignInvoiceTypeBeforeCompletion(complete(INVOICE_ID));

    verify(stored, never()).setAeatsiiClaveTipoFc(any());
  }

  @Test
  public void completingAnInvoiceWithoutTheCheckKeepsItsType() throws Exception {
    storedImportDraft("F1");
    when(stored.get(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA)).thenReturn(false);

    PurchaseInvoiceImportDua.alignInvoiceTypeBeforeCompletion(complete(INVOICE_ID));

    verify(stored, never()).setAeatsiiClaveTipoFc(any());
  }

  @Test
  public void anImportTypeSentWithTheCheckOnIsGovernedOnCreate() throws Exception {
    JSONObject body = new JSONObject().put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, true)
        .put(PurchaseInvoiceImportDua.FIELD_SII_TYPE, "F5");

    assertTrue(PurchaseInvoiceImportDua.governedCreateFields(crud("POST", null, body))
        .contains(PurchaseInvoiceImportDua.FIELD_SII_TYPE));
    assertTrue(PurchaseInvoiceImportDua.governedCreateFields(crud("POST", null,
        new JSONObject().put(PurchaseInvoiceImportDua.FIELD_SII_TYPE, "F5"))).isEmpty());
  }

  // ── completing an import needs at least one import tax line ──────────────────────────────

  /** Runs the completion rule with {@code taxLines} telling whether a manual tax row exists. */
  private NeoResponse completionOf(NeoContext context, boolean taxLines) throws Exception {
    Connection conn = mock(Connection.class);
    PreparedStatement ps = mock(PreparedStatement.class);
    ResultSet rs = mock(ResultSet.class);
    when(dal.getConnection()).thenReturn(conn);
    when(conn.prepareStatement(anyString())).thenReturn(ps);
    when(ps.executeQuery()).thenReturn(rs);
    when(rs.next()).thenReturn(taxLines);
    return PurchaseInvoiceImportDua.checkCompletion(context);
  }

  private static void assertNoImportTax(NeoResponse response) throws Exception {
    assertRefused(response, 422);
    JSONObject error = response.getBody().getJSONObject("error");
    assertEquals(PurchaseInvoiceImportDua.MSG_NO_IMPORT_TAX,
        error.getJSONArray(NeoProcessService.MESSAGE_KEYS).getString(0));
    // the catalog text, not the bare key, plus the hint an agent acts on
    assertTrue(error.getString("message").contains("DUA"));
    assertTrue(error.getString("hint").contains("taxableAmount"));
  }

  @Test
  public void completingAnImportWithoutTaxLinesIsRefusedWithOrWithoutSii() throws Exception {
    storedImportDraft("F1");
    assertNoImportTax(completionOf(complete(INVOICE_ID), false));

    when(siiConfig.isAcogidaAlSII()).thenReturn(false);
    assertNoImportTax(completionOf(complete(INVOICE_ID), false));
  }

  @Test
  public void completingAMultipleDuaImportWithoutTaxLinesIsRefused() throws Exception {
    storedImportDraft("F5");
    when(stored.isAeatsiiMultiDua()).thenReturn(true);

    assertNoImportTax(completionOf(complete(INVOICE_ID), false));
  }

  @Test
  public void completingAnF5OrLcWithoutTheCheckNorTaxLinesIsRefused() throws Exception {
    for (String type : new String[] { "F5", "LC" }) {
      when(stored.getAeatsiiClaveTipoFc()).thenReturn(type);
      assertNoImportTax(completionOf(complete(INVOICE_ID), false));
    }
  }

  @Test
  public void completingAnImportWithATaxLineContinues() throws Exception {
    storedImportDraft("F5");

    assertNull(completionOf(complete(INVOICE_ID), true));
  }

  @Test
  public void savingOrReactivatingAnImportWithoutTaxLinesContinues() throws Exception {
    storedImportDraft("F5");

    assertNull(completionOf(
        crud("PATCH", INVOICE_ID, new JSONObject().put("description", "x")), false));
    assertNull(completionOf(crud("PATCH", INVOICE_ID,
        new JSONObject().put("documentAction", "RE")), false));
  }

  @Test
  public void completingAnInvoiceThatIsNotAnImportContinues() throws Exception {
    when(stored.getAeatsiiClaveTipoFc()).thenReturn("F1");

    assertNull(completionOf(complete(INVOICE_ID), false));
  }

  @Test
  public void withTheFlagOffCompletingWithoutTaxLinesIsNotRefused() throws Exception {
    flag.when(SiiImportDuaFlag::isEnabled).thenReturn(false);
    storedImportDraft("F5");

    assertNull(completionOf(complete(INVOICE_ID), false));
  }

  @Test
  public void anAlreadyCompletedImportIsLeftToTheCore() throws Exception {
    storedImportDraft("F5");
    when(stored.isProcessed()).thenReturn(true);

    assertNull(completionOf(complete(INVOICE_ID), false));
  }

  /** The completion never saves the fields sent next to documentAction: the stored state decides. */
  @Test
  public void uncheckingInTheCompletionRequestItselfIsStillRefused() throws Exception {
    storedImportDraft("F5");
    JSONObject body = new JSONObject().put("documentAction", "CO")
        .put(PurchaseInvoiceImportDua.FIELD_IMPORT_DUA, false)
        .put(PurchaseInvoiceImportDua.FIELD_SII_TYPE, "F1");

    assertNoImportTax(completionOf(crud("PATCH", INVOICE_ID, body), false));
  }

  @Test
  public void aFailedTaxLineReadDoesNotRefuseTheCompletion() throws Exception {
    storedImportDraft("F5");
    when(dal.getConnection()).thenThrow(new IllegalStateException("no connection"));

    assertNull(PurchaseInvoiceImportDua.checkCompletion(complete(INVOICE_ID)));
  }

  /** A DocAction button call whose record stores {@code storedAction}, as the process reads it. */
  private NeoContext button(String name, JSONObject body, String storedAction) {
    Tab tab = mock(Tab.class);
    Table table = mock(Table.class);
    when(tab.getId()).thenReturn("tab-pinv");
    when(tab.getTable()).thenReturn(table);
    when(table.getName()).thenReturn(Invoice.ENTITY_NAME);
    when(dal.get(Tab.class, "tab-pinv")).thenReturn(tab);
    when(dal.get(Invoice.ENTITY_NAME, INVOICE_ID)).thenReturn(stored);
    Entity entity = mock(Entity.class);
    when(stored.getEntity()).thenReturn(entity);
    when(entity.hasProperty(DocActionResolution.PROPERTY_DOCUMENT_ACTION)).thenReturn(true);
    when(entity.getProperty(DocActionResolution.PROPERTY_DOCUMENT_ACTION))
        .thenReturn(mock(Property.class));
    when(stored.get(DocActionResolution.PROPERTY_DOCUMENT_ACTION)).thenReturn(storedAction);
    return NeoContext.builder().specName("purchase-invoice").entityName("header")
        .httpMethod("POST").endpointType(NeoEndpointType.ACTION).fieldName(name)
        .recordId(INVOICE_ID).adTab(tab).requestBody(body).build();
  }

  @Test
  public void aButtonCallWithoutDocActionRunsTheStoredCompletionAndIsRefused() throws Exception {
    storedImportDraft("F5");

    assertNoImportTax(completionOf(button("documentAction", new JSONObject(), "CO"), false));
    assertNoImportTax(completionOf(button("documentAction", null, "CO"), false));
    assertNull(completionOf(button("documentAction", new JSONObject(), "CO"), true));
  }

  @Test
  public void theButtonNamedByItsColumnIsRefusedToo() throws Exception {
    storedImportDraft("F5");

    assertNoImportTax(completionOf(
        button("DocAction", new JSONObject().put("docAction", "CO"), "RE"), false));
    assertNoImportTax(completionOf(button("DocAction", new JSONObject(), "CO"), false));
  }

  /** C_Invoice_Post completes a draft with AP (Approve) exactly as with CO. */
  @Test
  public void approvingAnImportWithoutTaxLinesIsRefused() throws Exception {
    storedImportDraft("F5");
    JSONObject approve = new JSONObject().put("docAction", "AP");

    assertNoImportTax(completionOf(button("documentAction", approve, "CO"), false));
    assertNoImportTax(completionOf(button("DocAction", approve, "CO"), false));
    assertNoImportTax(completionOf(button("documentAction", new JSONObject(), "AP"), false));
  }

  @Test
  public void approvingAnImportWithATaxLineContinues() throws Exception {
    storedImportDraft("F5");

    assertNull(completionOf(
        button("DocAction", new JSONObject().put("docAction", "AP"), "CO"), true));
  }

  /** A PUT/PATCH with AP saves the value and runs no process. */
  @Test
  public void savingApproveAsAFieldIsNotACompletion() throws Exception {
    storedImportDraft("F5");

    assertNull(completionOf(crud("PATCH", INVOICE_ID,
        new JSONObject().put("documentAction", "AP")), false));
  }

  @Test
  public void anotherRequestedActionWinsOverAStoredCompletion() throws Exception {
    storedImportDraft("F5");

    assertNull(completionOf(
        button("documentAction", new JSONObject().put("docAction", "XL"), "CO"), false));
  }

  @Test
  public void aButtonCallThatReactivatesIsNotRefused() throws Exception {
    storedImportDraft("F5");

    assertNull(completionOf(button("documentAction", new JSONObject(), "RE"), false));
    assertNull(completionOf(
        button("DocAction", new JSONObject().put("docAction", "RE"), "CO"), false));
  }

  @Test
  public void theDetailConfirmFormIsRefused() throws Exception {
    storedImportDraft("F5");
    JSONObject body = new JSONObject().put("fieldValues",
        new JSONObject().put("documentAction", "CO"));

    assertNoImportTax(completionOf(button("documentAction", body, "CO"), false));
  }

  /** Same as the exchange-rate guard: an action that cannot be resolved is not a completion. */
  @Test
  public void aButtonCallWhoseActionCannotBeResolvedIsNotRefused() throws Exception {
    storedImportDraft("F5");
    NeoContext context = button("documentAction", new JSONObject(), "CO");
    when(dal.get(Tab.class, "tab-pinv")).thenReturn(null);

    assertNull(completionOf(context, false));
  }
}
