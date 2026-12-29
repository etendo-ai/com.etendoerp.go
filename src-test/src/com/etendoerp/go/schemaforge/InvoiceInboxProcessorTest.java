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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.File;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.MockedStatic;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.dal.service.OBQuery;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.common.businesspartner.BusinessPartner;

import com.etendoerp.go.schemaforge.InvoiceInboxWorkStore.Claimed;
import com.etendoerp.go.schemaforge.data.IncomingDocument;
import com.etendoerp.go.schemaforge.ocr.OcrDocType;
import com.etendoerp.go.schemaforge.ocr.OcrLookups;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.Address;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.AddressState;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.Candidate;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.Duplicates;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.Party;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.Tax;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.TaxAnswer;
import com.etendoerp.go.schemaforge.ocr.OcrServiceClient;
import com.etendoerp.go.schemaforge.ocr.OcrTimeoutException;
import com.etendoerp.go.schemaforge.ocr.OcrUnavailableException;

/**
 * One inbox row through the worker, with a fake store, a fake extraction service and a fake sleeper:
 * which end state each outcome reaches, how many times the paid service is called and how long the
 * worker waits between tries, that the stored extraction is never paid for twice, that a row ended
 * meanwhile is not overwritten, that the whole unit (attachment read, matching and final write) runs in
 * admin mode under the row's own context, and that the context, the session and the temporary file are
 * always cleaned.
 * The SQL of the store is covered by {@code InvoiceInboxWorkStoreIntegrationTest}.
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxProcessor
 */
class InvoiceInboxProcessorTest {

  private static final String ID = "ROW1";
  private static final String USER = "U1";
  private static final String ROLE = "R1";
  private static final String CLIENT = "C1";
  private static final String ORG = "O1";
  private static final String ORG_TAX_ID = "A28000727";
  private static final String VENDOR_TAX_ID = "B81639719";
  private static final String UNREADABLE = "UNREADABLE";
  private static final String SERVICE_FAILURE = "SERVICE_FAILURE";
  private static final int MAX_ATTEMPTS = 3;

  private MockedStatic<OBContext> context;
  private com.etendoerp.go.schemaforge.ocr.PaymentMethodPoolFake methodPool;
  private MockedStatic<InvoiceInboxHeaderTermDefault> headerDefaults;
  private MockedStatic<OBDal> dalStatic;
  private MockedStatic<NeoAttachmentsHelper> attachments;
  private MockedStatic<OcrLookupsRegistry> registry;
  private MockedStatic<com.etendoerp.go.common.GoAccountResolver> accounts;
  private MockedStatic<com.etendoerp.go.featureflags.GoFeatureFlags> flags;
  private OBDal dal;
  private InvoiceInboxWorkStore store;
  private OcrServiceClient client;
  private OcrLookups lookups;
  private IncomingDocument row;
  private BusinessPartner vendor;
  private File tempFile;
  private InvoiceInboxProcessor processor;

  /** What the worker did to the context, in order. */
  private final List<String> contextCalls = new ArrayList<>();
  /** Seconds each delayed retry was scheduled after (the worker itself never waits). */
  private final List<Long> delays = new ArrayList<>();
  /** The admin-mode depth the fake context keeps, as OBContext's stack would. */
  private int adminDepth;
  private final List<Boolean> adminAtMatching = new ArrayList<>();
  /** The last context call seen each time admin mode was entered. */
  private final List<String> contextWhenAdminEntered = new ArrayList<>();
  private final List<Boolean> adminAtLock = new ArrayList<>();
  private final List<Boolean> adminAtSave = new ArrayList<>();
  private final List<Boolean> adminAtAttachment = new ArrayList<>();

  @BeforeEach
  void setUp() throws Exception {
    // The structured-address flag is pinned off: the real one is read from the local environment's
    // properties and, with it on, the worker would also reach the account and the countries.
    accounts = mockStatic(com.etendoerp.go.common.GoAccountResolver.class);
    accounts.when(com.etendoerp.go.common.GoAccountResolver::currentAccountEmail).thenReturn(null);
    flags = mockStatic(com.etendoerp.go.featureflags.GoFeatureFlags.class);
    flags.when(() -> com.etendoerp.go.featureflags.GoFeatureFlags.isEnabled(anyString(), any()))
        .thenReturn(false);
    context = mockStatic(OBContext.class);
    context.when(() -> OBContext.setOBContext(anyString(), anyString(), anyString(), anyString()))
        .thenAnswer(invocation -> contextCalls.add(describe(invocation.getArguments())));
    context.when(() -> OBContext.setOBContext(org.mockito.ArgumentMatchers.<OBContext>any()))
        .thenAnswer(invocation -> contextCalls.add("cleared"));
    context.when(() -> OBContext.setAdminMode(anyBoolean())).thenAnswer(invocation -> {
      contextWhenAdminEntered.add(contextCalls.get(contextCalls.size() - 1));
      adminDepth++;
      return null;
    });
    context.when(OBContext::restorePreviousMode).thenAnswer(invocation -> {
      adminDepth--;
      return null;
    });

    // The purchase invoice header default of the payment method reads the session context: no
    // default here, so a document that prints no method and has no history stays empty.
    headerDefaults = mockStatic(InvoiceInboxHeaderTermDefault.class,
        org.mockito.Mockito.CALLS_REAL_METHODS);
    headerDefaults.when(() -> InvoiceInboxHeaderTermDefault.methodId(any())).thenReturn(null);
    dal = mock(OBDal.class);
    dalStatic = mockStatic(OBDal.class);
    dalStatic.when(OBDal::getInstance).thenReturn(dal);
    row = mock(IncomingDocument.class);
    Client client1 = mock(Client.class);
    when(client1.getId()).thenReturn(CLIENT);
    when(row.getClient()).thenReturn(client1);
    org.openbravo.model.common.enterprise.Organization org1 =
        mock(org.openbravo.model.common.enterprise.Organization.class);
    when(org1.getId()).thenReturn("ORG1");
    when(row.getOrganization()).thenReturn(org1);
    // The linked vendor resolves a purchase payment term: first the vendor's term id,
    // then the term row (id, name, days, due) read by InvoiceInboxPaymentTerms.lookup.
    org.hibernate.Session session = mock(org.hibernate.Session.class);
    when(dal.getSession()).thenReturn(session);
    // The payment method lookups (pool, history, card) run on the same session: they are answered
    // from a scripted pool, the term lookups keep the sequence above.
    methodPool = com.etendoerp.go.schemaforge.ocr.PaymentMethodPoolFake.detached()
        .method("M1", "Efectivo").history("M1", "M1", "M1");
    Object[] termAnswers = { "TERM1", new InvoiceInboxPaymentTerms.Choice("TERM1", "30 Días", 30L,
        java.time.LocalDate.of(2026, 11, 29)) };
    int[] termCalls = { 0 };
    when(session.doReturningWork(any())).thenAnswer(invocation -> {
      org.hibernate.jdbc.ReturningWork<?> work = invocation.getArgument(0);
      if (com.etendoerp.go.schemaforge.ocr.PaymentMethodPoolFake.isResolverWork(work)) {
        return methodPool.run(work);
      }
      return termAnswers[Math.min(termCalls[0]++, termAnswers.length - 1)];
    });
    when(row.getId()).thenReturn(ID);
    when(row.getStatus()).thenReturn("PENDING_REVIEW");
    when(dal.get(IncomingDocument.class, ID)).thenReturn(row);
    vendor = mock(BusinessPartner.class);
    when(dal.get(BusinessPartner.class, "V1")).thenReturn(vendor);
    doAnswer(invocation -> {
      adminAtSave.add(adminDepth > 0);
      return null;
    }).when(dal).save(any());
    @SuppressWarnings("unchecked")
    OBQuery<IncomingDocument> query = mock(OBQuery.class);
    when(query.list()).thenReturn(List.of());
    when(dal.createQuery(eq(IncomingDocument.class), anyString())).thenReturn(query);

    store = mock(InvoiceInboxWorkStore.class);
    when(store.claim(ID, InvoiceInboxProcessor.LEASE_MINUTES, MAX_ATTEMPTS)).thenReturn(claimed(null));
    when(store.roleFor(USER, CLIENT)).thenReturn(ROLE);
    when(store.lockIfProcessing(ID)).thenAnswer(invocation -> {
      adminAtLock.add(adminDepth > 0);
      return true;
    });

    tempFile = new File(System.getProperty("java.io.tmpdir"), "inbox-processor-test/invoice.pdf");
    attachments = mockStatic(NeoAttachmentsHelper.class);
    attachments.when(() -> NeoAttachmentsHelper.copyMainAttachmentToTemp(anyString(), anyString()))
        .thenAnswer(invocation -> {
          adminAtAttachment.add(adminDepth > 0);
          return tempFile;
        });

    lookups = fakeLookups();
    registry = mockStatic(OcrLookupsRegistry.class);
    registry.when(() -> OcrLookupsRegistry.forResolver("purchase-invoice"))
        .thenReturn(Optional.of(lookups));

    client = mock(OcrServiceClient.class);
    when(client.extract(any(File.class), any(OcrDocType.class))).thenReturn(readable());
    processor = new InvoiceInboxProcessor(store, client, (task, seconds) -> delays.add(seconds));
  }

  @AfterEach
  void tearDown() {
    registry.close();
    headerDefaults.close();
    flags.close();
    accounts.close();
    attachments.close();
    dalStatic.close();
    context.close();
    Thread.interrupted();
  }

  // ---------------------------------------------------------------- fixtures

  private static String describe(Object[] args) {
    return "ctx(" + String.join(",", java.util.Arrays.stream(args).map(String::valueOf)
        .toArray(String[]::new)) + ")";
  }

  private static Claimed claimed(String extractedData) {
    return new Claimed(USER, CLIENT, ORG, InvoiceInboxIntake.TARGET_PURCHASE_INVOICE, 1L,
        extractedData);
  }

  /** The tool's answer for a readable invoice from {@code B81639719} to the organization. */
  private static JSONObject readable() throws JSONException {
    return new JSONObject().put("answer", answerWith(ORG_TAX_ID));
  }

  private static JSONObject answerWith(String receiverTaxId) throws JSONException {
    return new JSONObject().put("vendor_name", "Acme S.L.").put("document_no", "F-1")
        .put("invoice_date", "2026-10-30").put("total_amount", 121.0)
        .put("issuer", new JSONObject().put("name", "Acme S.L.").put("tax_id_raw", VENDOR_TAX_ID))
        .put("receiver", new JSONObject().put("tax_id_raw", receiverTaxId))
        .put("line_items", new JSONArray().put(new JSONObject().put("description", "Widget")
            .put("quantity", 2).put("unit_price", 50).put("tax_rate", 21).put("tax_label", "IVA")));
  }

  /** Lookups that know the vendor, its address, the product and the tax; they note the admin mode. */
  private OcrLookups fakeLookups() {
    OcrLookups fake = mock(OcrLookups.class);
    when(fake.organizationTaxId()).thenReturn(ORG_TAX_ID);
    when(fake.vendorsByTaxId(anyString(), anyInt())).thenAnswer(invocation -> {
      adminAtMatching.add(adminDepth > 0);
      return List.of(new Party("V1", "Acme S.L."));
    });
    when(fake.vendorAddress("V1")).thenReturn(new Address(AddressState.PRESENT, "LOC1"));
    when(fake.duplicates(anyString(), anyString())).thenReturn(new Duplicates(true, List.of()));
    when(fake.productCandidates(any(), anyInt())).thenReturn(List.of(List.of(
        new Candidate("P1", "Widget", "99", "99", "fuzzy"))));
    when(fake.defaultTax(anyString(), any(), any())).thenReturn(new TaxAnswer(true,
        new Tax("T21", "IVA 21%", new BigDecimal("21")), List.of()));
    return fake;
  }

  private void assertCleanFinish() {
    assertEquals(0, adminDepth, "admin mode must be balanced");
    assertEquals("cleared", contextCalls.get(contextCalls.size() - 1), "the context is cleared last");
    verify(dal, org.mockito.Mockito.atLeastOnce()).rollbackAndClose();
  }

  private void assertTempFileRemoved() {
    attachments.verify(() -> NeoAttachmentsHelper.cleanupTempFile(tempFile), times(1));
  }

  // ---------------------------------------------------------------- the good path

  @Test
  @DisplayName("a readable invoice ends in PENDING_REVIEW: extraction stored first, then the document, the lease released")
  void aReadableInvoiceEndsPendingReview() throws Exception {
    processor.runOne(ID);

    InOrder order = inOrder(store, dal);
    ArgumentCaptor<String> extracted = ArgumentCaptor.forClass(String.class);
    order.verify(store).storeExtracted(eq(ID), extracted.capture());
    order.verify(store).lockIfProcessing(ID);
    order.verify(dal).save(row);
    order.verify(dal).commitAndClose();
    JSONObject stored = new JSONObject(extracted.getValue());
    assertEquals("purchase-invoice", stored.getJSONObject("_meta").getString("docType"));
    assertEquals("F-1", stored.getString("document_no"));

    ArgumentCaptor<String> status = ArgumentCaptor.forClass(String.class);
    verify(row, org.mockito.Mockito.atLeastOnce()).setStatus(status.capture());
    assertEquals("PENDING_REVIEW", status.getValue());
    ArgumentCaptor<String> current = ArgumentCaptor.forClass(String.class);
    verify(row).setCurrentData(current.capture());
    JSONObject document = new JSONObject(current.getValue());
    assertTrue(document.getJSONObject("validation").getBoolean("valid"));
    assertEquals("linked", document.getJSONObject("header").getJSONObject("vendor")
        .getString("state"));
    assertEquals("TERM1", document.getJSONObject("header").getJSONObject("paymentTerms")
        .getString("id"));
    verify(row).setBusinessPartner(vendor);
    verify(row).setProcessingLease(null);
    verify(row).setProcessedAt(any());
    verify(row, org.mockito.Mockito.atLeastOnce()).setErrorCode(null);
    verify(store, never()).fail(anyString(), anyString());
    verify(store, never()).failOrRelease(anyString(), anyInt());
    assertTrue(delays.isEmpty(), "one attempt, nothing scheduled");
    assertTempFileRemoved();
    assertCleanFinish();
  }

  // ---------------------------------------------------------------- the extraction clock (ETP-6615)

  @Test
  @DisplayName("a readable invoice stops the extraction clock after the DAL write is flushed and before it commits")
  void persistStopsTheClockBetweenTheFlushAndTheCommit() throws Exception {
    processor.runOne(ID);

    InOrder order = inOrder(dal, store);
    order.verify(dal).save(row);
    order.verify(dal).flush();
    order.verify(store).closeExtraction(ID);
    order.verify(dal).commitAndClose();
    verify(store, times(1)).closeExtraction(ID);
  }

  @Test
  @DisplayName("a reprocess stops the clock the same way: save, flush, closeExtraction, commit")
  void persistReprocessedStopsTheClockBetweenTheFlushAndTheCommit() throws Exception {
    readableOrganizations();
    Claimed claim = reprocessClaim();
    when(store.claim(ID, InvoiceInboxProcessor.LEASE_MINUTES, MAX_ATTEMPTS)).thenReturn(claim);

    processor.runOne(ID);

    InOrder order = inOrder(dal, store);
    order.verify(dal).save(row);
    order.verify(dal).flush();
    order.verify(store).closeExtraction(ID);
    order.verify(dal).commitAndClose();
    verify(store, times(1)).closeExtraction(ID);
  }

  @Test
  @DisplayName("a row ended meanwhile (lockIfProcessing false) does not stop the clock: first write or reprocess")
  void aRowEndedMeanwhileDoesNotStopTheClock() throws Exception {
    when(store.lockIfProcessing(ID)).thenReturn(false);

    processor.runOne(ID);

    readableOrganizations();
    Claimed claim = reprocessClaim();
    when(store.claim(ID, InvoiceInboxProcessor.LEASE_MINUTES, MAX_ATTEMPTS)).thenReturn(claim);
    processor.runOne(ID);

    verify(store, never()).closeExtraction(anyString());
    verify(dal, never()).flush();
    verify(dal, never()).save(any());
  }

  @Test
  @DisplayName("an exit through the store (UNREADABLE) is the store's: the worker never calls closeExtraction")
  void theStoreEndsTheClockItselfOnItsOwnExits() throws Exception {
    when(client.extract(any(File.class), any(OcrDocType.class)))
        .thenReturn(new JSONObject().put("error", "could not read the file"));

    processor.runOne(ID);

    verify(store).fail(ID, UNREADABLE);
    verify(store, never()).closeExtraction(anyString());
  }

  @Test
  @DisplayName("a document that ends in ERROR through the final write (foreign receiver) stops the clock there too")
  void aFinalWriteThatEndsInErrorStopsTheClock() throws Exception {
    when(client.extract(any(File.class), any(OcrDocType.class))).thenReturn(
        new JSONObject().put("answer", answerWith("X9999999A")));

    processor.runOne(ID);

    InOrder order = inOrder(dal, store);
    order.verify(dal).flush();
    order.verify(store).closeExtraction(ID);
    order.verify(dal).commitAndClose();
    verify(store, never()).fail(anyString(), anyString());
  }

  // ---------------------------------------------------------------- reprocess (ETP-6361)

  /** A reprocess claim: the previous reading, and the stored document with the user's edit of the number. */
  private Claimed reprocessClaim() throws Exception {
    JSONObject previous = answerWith(ORG_TAX_ID).put("document_no", "F-0");
    JSONObject baseline = new com.etendoerp.go.schemaforge.ocr.InboxMatcher(lookups, ORG)
        .build(previous);
    JSONObject edited = new JSONObject(baseline.toString());
    edited.getJSONObject("header").put("documentNo", "MINE-1");
    return Claimed.reprocessing(USER, CLIENT, ORG, InvoiceInboxIntake.TARGET_PURCHASE_INVOICE, 1L,
        previous.toString(), edited.toString());
  }

  private void readableOrganizations() {
    OBContext obContext = mock(OBContext.class);
    when(obContext.getReadableOrganizations()).thenReturn(new String[] { ORG });
    context.when(OBContext::getOBContext).thenReturn(obContext);
  }

  @Test
  @DisplayName("a reprocess makes one new OCR call, replaces the reading, keeps the user's edit and clears the review")
  void aReprocessKeepsTheEditsOnTheNewReading() throws Exception {
    readableOrganizations();
    Claimed claim = reprocessClaim();
    when(store.claim(ID, InvoiceInboxProcessor.LEASE_MINUTES, MAX_ATTEMPTS)).thenReturn(claim);

    processor.runOne(ID);

    verify(client, times(1)).extract(any(File.class), any(OcrDocType.class));
    verify(store, never()).storeExtracted(anyString(), anyString());
    ArgumentCaptor<String> extracted = ArgumentCaptor.forClass(String.class);
    verify(row).setExtractedData(extracted.capture());
    assertEquals("F-1", new JSONObject(extracted.getValue()).getString("document_no"),
        "the new reading replaces the previous one");
    ArgumentCaptor<String> current = ArgumentCaptor.forClass(String.class);
    verify(row).setCurrentData(current.capture());
    JSONObject document = new JSONObject(current.getValue());
    assertEquals("MINE-1", document.getJSONObject("header").getString("documentNo"),
        "the typed number survives");
    assertTrue(document.getJSONObject("validation").getBoolean("valid"));
    verify(row).setReviewed(false);
    verify(row).setErrorDetail(null);
    verify(row).setProcessingLease(null);
    verify(row, never()).setAdjusted(any());
    verify(dal).commitAndClose();
    assertTempFileRemoved();
    assertCleanFinish();
  }

  @Test
  @DisplayName("a reprocess of an unedited document is the new reading as it is")
  void anUneditedReprocessIsTheNewReading() throws Exception {
    JSONObject previous = answerWith(ORG_TAX_ID);
    JSONObject baseline = new com.etendoerp.go.schemaforge.ocr.InboxMatcher(lookups, ORG)
        .build(previous);
    Claimed claim = Claimed.reprocessing(USER, CLIENT, ORG,
        InvoiceInboxIntake.TARGET_PURCHASE_INVOICE, 1L, previous.toString(), baseline.toString());
    when(store.claim(ID, InvoiceInboxProcessor.LEASE_MINUTES, MAX_ATTEMPTS)).thenReturn(claim);

    processor.runOne(ID);

    ArgumentCaptor<String> current = ArgumentCaptor.forClass(String.class);
    verify(row).setCurrentData(current.capture());
    assertEquals("F-1", new JSONObject(current.getValue()).getJSONObject("header")
        .getString("documentNo"));
  }

  @Test
  @DisplayName("an ERROR / SERVICE_FAILURE row with hand-typed data and no earlier reading keeps it when reprocessed")
  void aRowThatNeverHadAReadingKeepsItsHandTypedData() throws Exception {
    readableOrganizations();
    JSONObject typed = InvoiceInboxReview.skeleton();
    typed.getJSONObject("header").put("documentNo", "HAND-7").put("discount", 5);
    Claimed claim = Claimed.reprocessing(USER, CLIENT, ORG,
        InvoiceInboxIntake.TARGET_PURCHASE_INVOICE, 1L, null, typed.toString());
    when(store.claim(ID, InvoiceInboxProcessor.LEASE_MINUTES, MAX_ATTEMPTS)).thenReturn(claim);

    processor.runOne(ID);

    ArgumentCaptor<String> current = ArgumentCaptor.forClass(String.class);
    verify(row).setCurrentData(current.capture());
    JSONObject header = new JSONObject(current.getValue()).getJSONObject("header");
    assertEquals("HAND-7", header.getString("documentNo"), "the typed number survives");
    assertEquals(5, header.getDouble("discount"), 0.0001, "the typed discount survives");
    verify(row).setExtractedData(anyString());
    verify(row).setReviewed(false);
  }

  @Test
  @DisplayName("a reprocess re-matches a vendor the matcher left as new before the vendor existed")
  void aReprocessRelinksAStaleNewVendor() throws Exception {
    readableOrganizations();
    JSONObject previous = answerWith(ORG_TAX_ID).put("document_no", "F-0");
    JSONObject baseline = new com.etendoerp.go.schemaforge.ocr.InboxMatcher(lookups, ORG)
        .build(previous);
    JSONObject stored = new JSONObject(baseline.toString());
    JSONObject stale = new JSONObject().put("state", "new").put("candidates", new JSONArray())
        .put("extracted", baseline.getJSONObject("header").getJSONObject("vendor")
            .getJSONObject("extracted"));
    stored.getJSONObject("header").put("vendor", stale);
    Claimed claim = Claimed.reprocessing(USER, CLIENT, ORG,
        InvoiceInboxIntake.TARGET_PURCHASE_INVOICE, 1L, previous.toString(), stored.toString());
    when(store.claim(ID, InvoiceInboxProcessor.LEASE_MINUTES, MAX_ATTEMPTS)).thenReturn(claim);

    processor.runOne(ID);

    ArgumentCaptor<String> current = ArgumentCaptor.forClass(String.class);
    verify(row).setCurrentData(current.capture());
    JSONObject storedVendor = new JSONObject(current.getValue()).getJSONObject("header")
        .getJSONObject("vendor");
    assertEquals("linked", storedVendor.getString("state"));
    assertEquals("V1", storedVendor.getString("id"));
  }

  @Test
  @DisplayName("a reprocess keeps a vendor the user chose by hand and a new vendor the user asked for")
  void aReprocessKeepsTheUsersVendorChoices() throws Exception {
    readableOrganizations();
    JSONObject previous = answerWith(ORG_TAX_ID).put("document_no", "F-0");
    JSONObject baseline = new com.etendoerp.go.schemaforge.ocr.InboxMatcher(lookups, ORG)
        .build(previous);
    JSONObject asked = new JSONObject(baseline.toString());
    asked.getJSONObject("header").put("vendor", new JSONObject().put("state", "new")
        .put("candidates", new JSONArray()).put("userCreated", true)
        .put("extracted", baseline.getJSONObject("header").getJSONObject("vendor")
            .getJSONObject("extracted")));
    Claimed claim = Claimed.reprocessing(USER, CLIENT, ORG,
        InvoiceInboxIntake.TARGET_PURCHASE_INVOICE, 1L, previous.toString(), asked.toString());
    when(store.claim(ID, InvoiceInboxProcessor.LEASE_MINUTES, MAX_ATTEMPTS)).thenReturn(claim);

    processor.runOne(ID);

    ArgumentCaptor<String> current = ArgumentCaptor.forClass(String.class);
    verify(row).setCurrentData(current.capture());
    assertEquals("new", new JSONObject(current.getValue()).getJSONObject("header")
        .getJSONObject("vendor").getString("state"));
  }

  @Test
  @DisplayName("a reprocess whose OCR fails ends the row in ERROR and never touches its document")
  void aFailedReprocessKeepsTheStoredDocument() throws Exception {
    Claimed claim = reprocessClaim();
    when(store.claim(ID, InvoiceInboxProcessor.LEASE_MINUTES, MAX_ATTEMPTS)).thenReturn(claim);
    when(client.extract(any(File.class), any(OcrDocType.class)))
        .thenThrow(new OcrUnavailableException("bad request", null, false));

    processor.runOne(ID);

    verify(store).fail(ID, SERVICE_FAILURE);
    verify(row, never()).setCurrentData(any());
    verify(row, never()).setExtractedData(any());
    verify(store, never()).lockIfProcessing(anyString());
    assertTempFileRemoved();
    assertCleanFinish();
  }

  @Test
  @DisplayName("a reprocess row that left PROCESSING meanwhile is not written")
  void aReprocessOfARowThatMovedIsNotWritten() throws Exception {
    readableOrganizations();
    Claimed claim = reprocessClaim();
    when(store.claim(ID, InvoiceInboxProcessor.LEASE_MINUTES, MAX_ATTEMPTS)).thenReturn(claim);
    when(store.lockIfProcessing(ID)).thenReturn(false);

    processor.runOne(ID);

    verify(row, never()).setCurrentData(any());
    verify(dal, never()).save(any());
  }

  @Test
  @DisplayName("the worker never writes ADJUSTED or REVIEWED: automatic links are not a user adjustment")
  void theWorkerNeverMarksTheRowAdjusted() throws Exception {
    processor.runOne(ID);

    verify(row, never()).setAdjusted(any());
    verify(row, never()).setReviewed(any());
  }

  @Test
  @DisplayName("the worker acts as the row's user, client and organization with the user's role")
  void theContextIsTheRows() throws Exception {
    processor.runOne(ID);

    assertTrue(contextCalls.contains("ctx(" + USER + "," + ROLE + "," + CLIENT + "," + ORG + ")"),
        contextCalls.toString());
    assertEquals("ctx(100,0,0,0)", contextCalls.get(0), "it starts as the system user to claim");
  }

  @Test
  @DisplayName("the attachment read, the matching and the final write all run in admin mode under the row's context")
  void theWholeUnitRunsInAdminMode() throws Exception {
    processor.runOne(ID);

    assertEquals(List.of(true), adminAtAttachment, "the attachment is read in admin mode");
    assertEquals(List.of(true), adminAtMatching, "the matching lookups run in admin mode");
    assertEquals(List.of(true), adminAtLock, "the row is locked in admin mode");
    assertEquals(List.of(true), adminAtSave, "the row is saved in admin mode");
    assertEquals(List.of("ctx(" + USER + "," + ROLE + "," + CLIENT + "," + ORG + ")"),
        contextWhenAdminEntered, "admin mode is entered once, after the row's own context is set");
  }

  @Test
  @DisplayName("admin mode is balanced and the context cleared after a normal pass")
  void adminModeDoesNotLeakAfterAPass() throws Exception {
    processor.runOne(ID);

    assertEquals(0, adminDepth, "no admin mode left on the pool thread");
    assertEquals("cleared", contextCalls.get(contextCalls.size() - 1), "the context is cleared last");
  }

  @Test
  @DisplayName("admin mode is balanced and the context cleared when the matching throws")
  void adminModeDoesNotLeakWhenTheMatchingFails() throws Exception {
    when(lookups.vendorAddress("V1")).thenThrow(new IllegalStateException("db"));

    processor.runOne(ID);

    assertEquals(List.of(true), adminAtMatching, "the matching ran in admin mode");
    assertEquals(0, adminDepth, "admin mode restored even though the unit failed");
    assertEquals("cleared", contextCalls.get(contextCalls.size() - 1), "the context is cleared last");
  }

  @Test
  @DisplayName("a stored extraction skips the attachment but the matching still runs in admin mode")
  void aStoredExtractionStillMatchesInAdminMode() throws Exception {
    String stored = new JSONObject().put("vendor_name", "Acme S.L.").put("document_no", "F-1")
        .put("invoice_date", "2026-10-30").put("total_amount", 121.0)
        .put("issuer", new JSONObject().put("tax_id_raw", VENDOR_TAX_ID))
        .put("receiver", new JSONObject().put("tax_id_raw", ORG_TAX_ID))
        .put("line_items", new JSONArray().put(new JSONObject().put("description", "Widget")
            .put("quantity", 2).put("unit_price", 50).put("tax_rate", 21)))
        .put("_meta", new JSONObject().put("docType", "purchase-invoice")).toString();
    when(store.claim(ID, InvoiceInboxProcessor.LEASE_MINUTES, MAX_ATTEMPTS))
        .thenReturn(claimed(stored));

    processor.runOne(ID);

    assertTrue(adminAtAttachment.isEmpty(), "no attachment read");
    assertEquals(List.of(true), adminAtMatching);
    assertEquals(0, adminDepth);
  }

  @Test
  @DisplayName("a document of the same vendor and number already in the inbox is a warning inside the document")
  void aDuplicateInTheInboxIsAWarning() throws Exception {
    IncomingDocument other = mock(IncomingDocument.class);
    when(other.getId()).thenReturn("ROW0");
    when(other.getFileName()).thenReturn("earlier.pdf");
    @SuppressWarnings("unchecked")
    OBQuery<IncomingDocument> query = mock(OBQuery.class);
    when(query.list()).thenReturn(List.of(other));
    when(dal.createQuery(eq(IncomingDocument.class), anyString())).thenReturn(query);

    processor.runOne(ID);

    ArgumentCaptor<String> current = ArgumentCaptor.forClass(String.class);
    verify(row).setCurrentData(current.capture());
    JSONObject document = new JSONObject(current.getValue());
    JSONObject inbox = document.getJSONObject("header").getJSONObject("duplicate");
    assertEquals("ROW0", inbox.getJSONArray("inbox").getJSONObject(0).getString("id"));
    assertEquals("earlier.pdf", inbox.getJSONArray("inbox").getJSONObject(0).getString("fileName"));
    assertEquals("duplicate_in_inbox", document.getJSONArray("notices").getString(0));
    verify(query).setNamedParameter("vendor", "V1");
    verify(query).setNamedParameter("reference", "F-1");
    verify(query).setNamedParameter("self", ID);
    ArgumentCaptor<String> status = ArgumentCaptor.forClass(String.class);
    verify(row, org.mockito.Mockito.atLeastOnce()).setStatus(status.capture());
    assertEquals("PENDING_REVIEW", status.getValue(), "a duplicate is a warning, not an error");
  }

  // ---------------------------------------------------------------- not read

  @Test
  @DisplayName("an answer with nothing readable ends the row as ERROR / UNREADABLE, after one attempt")
  void nothingReadableIsUnreadable() throws Exception {
    when(client.extract(any(File.class), any(OcrDocType.class)))
        .thenReturn(new JSONObject().put("error", "could not read the file"));

    processor.runOne(ID);

    verify(store).fail(ID, UNREADABLE);
    verify(client, times(1)).extract(any(File.class), any(OcrDocType.class));
    verify(store, never()).storeExtracted(anyString(), anyString());
    verify(dal, never()).save(any());
    assertTrue(delays.isEmpty());
    assertTempFileRemoved();
    assertCleanFinish();
  }

  @Test
  @DisplayName("a blank document (valid JSON, every field empty) is UNREADABLE too")
  void aBlankDocumentIsUnreadable() throws Exception {
    when(client.extract(any(File.class), any(OcrDocType.class))).thenReturn(
        new JSONObject().put("answer", new JSONObject().put("vendor_name", "")
            .put("line_items", new JSONArray())));

    processor.runOne(ID);

    verify(store).fail(ID, UNREADABLE);
    verify(store, never()).storeExtracted(anyString(), anyString());
  }

  @Test
  @DisplayName("a row with no main attachment is ERROR / UNREADABLE and the service is never called")
  void noAttachmentIsUnreadable() throws Exception {
    attachments.when(() -> NeoAttachmentsHelper.copyMainAttachmentToTemp(anyString(), anyString()))
        .thenReturn(null);

    processor.runOne(ID);

    verify(store).fail(ID, UNREADABLE);
    verify(client, never()).extract(any(File.class), any(OcrDocType.class));
    assertCleanFinish();
  }

  // ---------------------------------------------------------------- service failures and retries

  private static Claimed claimedPass(long attempts) {
    return new Claimed(USER, CLIENT, ORG, InvoiceInboxIntake.TARGET_PURCHASE_INVOICE, attempts, null);
  }

  private void claims(Claimed... passes) {
    when(store.claim(ID, InvoiceInboxProcessor.LEASE_MINUTES, MAX_ATTEMPTS)).thenReturn(passes[0],
        java.util.Arrays.copyOfRange(passes, 1, passes.length));
  }

  @Test
  @DisplayName("a service that keeps answering 5xx: one call per pass, released with a 15 then 45 s delay, SERVICE_FAILURE on the 3rd")
  void aFailingServiceIsRetriedThreeTimesAcrossPasses() throws Exception {
    when(client.extract(any(File.class), any(OcrDocType.class)))
        .thenThrow(new OcrUnavailableException("down", null, true));
    claims(claimedPass(1), claimedPass(2), claimedPass(3));

    processor.runOne(ID);
    processor.runOne(ID);
    processor.runOne(ID);

    verify(client, times(3)).extract(any(File.class), any(OcrDocType.class));
    assertEquals(List.of(15L, 45L), delays, "the backoff is scheduled, never slept");
    verify(store, times(2)).releaseForRetry(ID);
    verify(store, times(1)).fail(ID, SERVICE_FAILURE);
    verify(store, never()).storeExtracted(anyString(), anyString());
    assertTempFileRemoved3Times();
    assertCleanFinish();
  }

  private void assertTempFileRemoved3Times() {
    attachments.verify(() -> NeoAttachmentsHelper.cleanupTempFile(tempFile), times(3));
  }

  @Test
  @DisplayName("a hung call (timeout) is retried at once on the same thread: no delay, no sleep, 3 calls bound the document")
  void aTimeoutIsRetriedImmediately() throws Exception {
    when(client.extract(any(File.class), any(OcrDocType.class)))
        .thenThrow(new OcrTimeoutException("hung", null));
    claims(claimedPass(1), claimedPass(2), claimedPass(3));

    processor.runOne(ID);

    verify(client, times(3)).extract(any(File.class), any(OcrDocType.class));
    assertTrue(delays.isEmpty(), "a timeout is never scheduled");
    verify(store, times(2)).releaseForRetry(ID);
    verify(store, times(3)).claim(ID, InvoiceInboxProcessor.LEASE_MINUTES, MAX_ATTEMPTS);
    verify(store).fail(ID, SERVICE_FAILURE);
  }

  @Test
  @DisplayName("a hung call whose retry succeeds is read in the same runOne: released once, then stored and persisted")
  void aTimeoutThenSuccess() throws Exception {
    when(client.extract(any(File.class), any(OcrDocType.class)))
        .thenThrow(new OcrTimeoutException("hung", null)).thenReturn(readable());
    claims(claimedPass(1), claimedPass(2));

    processor.runOne(ID);

    verify(client, times(2)).extract(any(File.class), any(OcrDocType.class));
    verify(store).releaseForRetry(ID);
    verify(store).storeExtracted(eq(ID), anyString());
    verify(store, never()).fail(anyString(), anyString());
    verify(dal).save(row);
    assertTrue(delays.isEmpty());
  }

  @Test
  @DisplayName("a client error (400) is not retried: one call, SERVICE_FAILURE, nothing released or scheduled")
  void aClientErrorIsNotRetried() throws Exception {
    when(client.extract(any(File.class), any(OcrDocType.class)))
        .thenThrow(new OcrUnavailableException("bad request", null, false));

    processor.runOne(ID);

    verify(client, times(1)).extract(any(File.class), any(OcrDocType.class));
    assertTrue(delays.isEmpty());
    verify(store, never()).releaseForRetry(anyString());
    verify(store).fail(ID, SERVICE_FAILURE);
    assertTempFileRemoved();
  }

  @Test
  @DisplayName("a failure that passes on the second pass is read: one released pass with a 15 s delay, then the row goes on")
  void aTransientFailureThenSuccess() throws Exception {
    when(client.extract(any(File.class), any(OcrDocType.class)))
        .thenThrow(new OcrUnavailableException("down", null, true)).thenReturn(readable());
    claims(claimedPass(1), claimedPass(2));

    processor.runOne(ID);
    processor.runOne(ID);

    verify(client, times(2)).extract(any(File.class), any(OcrDocType.class));
    assertEquals(List.of(15L), delays);
    verify(store).releaseForRetry(ID);
    verify(store).storeExtracted(eq(ID), anyString());
    verify(store, never()).fail(anyString(), anyString());
    verify(dal).save(row);
  }

  @Test
  @DisplayName("a transient failure that turns into a client error stops retrying at once")
  void aClientErrorAfterATransientOneStops() throws Exception {
    when(client.extract(any(File.class), any(OcrDocType.class)))
        .thenThrow(new OcrUnavailableException("down", null, true))
        .thenThrow(new OcrUnavailableException("bad request", null, false));
    claims(claimedPass(1), claimedPass(2));

    processor.runOne(ID);
    processor.runOne(ID);

    verify(client, times(2)).extract(any(File.class), any(OcrDocType.class));
    assertEquals(List.of(15L), delays);
    verify(store).fail(ID, SERVICE_FAILURE);
  }

  @Test
  @DisplayName("the backoff follows the pass number, not the kind of failure before it: a timeout then a 5xx waits 45 s")
  void theBackoffFollowsThePassNumber() throws Exception {
    when(client.extract(any(File.class), any(OcrDocType.class)))
        .thenThrow(new OcrTimeoutException("hung", null))
        .thenThrow(new OcrUnavailableException("down", null, true));
    claims(claimedPass(1), claimedPass(2));

    processor.runOne(ID);

    verify(client, times(2)).extract(any(File.class), any(OcrDocType.class));
    assertEquals(List.of(45L), delays);
    verify(store, times(2)).releaseForRetry(ID);
    verify(store, never()).fail(anyString(), anyString());
  }

  @Test
  @DisplayName("a retry that has to run at once stops when the thread is interrupted: one call, no second claim")
  void theImmediateRetryLoopEndsOnInterrupt() throws Exception {
    when(client.extract(any(File.class), any(OcrDocType.class)))
        .thenThrow(new OcrTimeoutException("hung", null));
    org.mockito.Mockito.doAnswer(invocation -> {
      Thread.currentThread().interrupt();
      return null;
    }).when(store).releaseForRetry(ID);
    claims(claimedPass(1), claimedPass(2), claimedPass(3));

    processor.runOne(ID);

    assertTrue(Thread.interrupted(), "the interrupt is kept for the owner of the thread");
    verify(client, times(1)).extract(any(File.class), any(OcrDocType.class));
    verify(store, times(1)).claim(ID, InvoiceInboxProcessor.LEASE_MINUTES, MAX_ATTEMPTS);
    verify(store, never()).fail(anyString(), anyString());
    assertTrue(delays.isEmpty());
  }

  @Test
  @DisplayName("the sweep leaves alone a row whose retry is waiting for its delay in the scheduler")
  void theSweepSkipsARowPendingItsRetry() throws Exception {
    when(client.extract(any(File.class), any(OcrDocType.class)))
        .thenThrow(new OcrUnavailableException("down", null, true));
    claims(claimedPass(1));
    processor.runOne(ID);
    assertEquals(List.of(15L), delays);
    org.mockito.Mockito.clearInvocations(store);
    when(store.stalledIds(MAX_ATTEMPTS, InvoiceInboxProcessor.SWEEP_BATCH)).thenReturn(List.of(ID));

    processor.sweepNow();

    verify(store).stalledIds(MAX_ATTEMPTS, InvoiceInboxProcessor.SWEEP_BATCH);
    // a row handed to the pool would be claimed by a worker thread within moments
    verify(store, org.mockito.Mockito.after(300).never()).claim(anyString(), anyInt(), anyInt());
  }

  @Test
  @DisplayName("a delayed retry hands the id back only through the scheduler: nothing runs before the delay elapses")
  void aDelayedRetryRunsNothingUntilTheSchedulerFiresIt() throws Exception {
    when(client.extract(any(File.class), any(OcrDocType.class)))
        .thenThrow(new OcrUnavailableException("down", null, true));
    claims(claimedPass(1));
    List<Runnable> tasks = new ArrayList<>();
    InvoiceInboxProcessor capturing = new InvoiceInboxProcessor(store, client,
        (task, seconds) -> {
          tasks.add(task);
          delays.add(seconds);
        });

    capturing.runOne(ID);
    long started = System.nanoTime();

    assertEquals(1, tasks.size(), "exactly one retry is scheduled");
    assertEquals(List.of(15L), delays);
    verify(client, times(1)).extract(any(File.class), any(OcrDocType.class));
    verify(store, times(1)).claim(ID, InvoiceInboxProcessor.LEASE_MINUTES, MAX_ATTEMPTS);
    assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started) < 5,
        "the worker returned without waiting for the backoff");
  }

  // ---------------------------------------------------------------- never paying twice

  @Test
  @DisplayName("a pass that finds the extraction already stored does not call the service or read the file")
  void aStoredExtractionIsNotReadAgain() throws Exception {
    String stored = new JSONObject().put("vendor_name", "Acme S.L.").put("document_no", "F-1")
        .put("invoice_date", "2026-10-30").put("total_amount", 121.0)
        .put("issuer", new JSONObject().put("tax_id_raw", VENDOR_TAX_ID))
        .put("receiver", new JSONObject().put("tax_id_raw", ORG_TAX_ID))
        .put("line_items", new JSONArray().put(new JSONObject().put("description", "Widget")
            .put("quantity", 2).put("unit_price", 50).put("tax_rate", 21)))
        .put("_meta", new JSONObject().put("docType", "purchase-invoice")).toString();
    when(store.claim(ID, InvoiceInboxProcessor.LEASE_MINUTES, MAX_ATTEMPTS))
        .thenReturn(claimed(stored));

    processor.runOne(ID);

    verify(client, never()).extract(any(File.class), any(OcrDocType.class));
    attachments.verify(() -> NeoAttachmentsHelper.copyMainAttachmentToTemp(anyString(), anyString()),
        never());
    verify(store, never()).storeExtracted(anyString(), anyString());
    assertTrue(delays.isEmpty());
    verify(dal).save(row);
    ArgumentCaptor<String> status = ArgumentCaptor.forClass(String.class);
    verify(row, org.mockito.Mockito.atLeastOnce()).setStatus(status.capture());
    assertEquals("PENDING_REVIEW", status.getValue());
    assertCleanFinish();
  }

  // ---------------------------------------------------------------- rows decided elsewhere

  @Test
  @DisplayName("a row discarded or confirmed meanwhile is not overwritten: nothing is saved")
  void aRowEndedMeanwhileIsNotOverwritten() throws Exception {
    when(store.lockIfProcessing(ID)).thenReturn(false);

    processor.runOne(ID);

    verify(dal, never()).save(any());
    verify(row, never()).setStatus(any());
    verify(row, never()).setCurrentData(any());
    verify(dal, never()).commitAndClose();
    verify(store, never()).fail(anyString(), anyString());
    assertCleanFinish();
  }

  @Test
  @DisplayName("a row another node took (nothing claimed) is left alone: no role, no service, no write")
  void aRowTakenByAnotherNodeIsSkipped() throws Exception {
    when(store.claim(ID, InvoiceInboxProcessor.LEASE_MINUTES, MAX_ATTEMPTS)).thenReturn(null);

    processor.runOne(ID);

    verify(store, never()).roleFor(anyString(), anyString());
    verify(client, never()).extract(any(File.class), any(OcrDocType.class));
    verify(store, never()).fail(anyString(), anyString());
    verify(dal, never()).save(any());
    assertCleanFinish();
  }

  @Test
  @DisplayName("a document addressed to another company ends ERROR / FOREIGN_RECEIVER, keeps the extraction and is not matched")
  void aForeignReceiverEndsTheRowWithoutMatching() throws Exception {
    when(client.extract(any(File.class), any(OcrDocType.class))).thenReturn(
        new JSONObject().put("answer", answerWith("X9999999A")));

    processor.runOne(ID);

    verify(store).storeExtracted(eq(ID), anyString());
    ArgumentCaptor<String> status = ArgumentCaptor.forClass(String.class);
    verify(row, org.mockito.Mockito.atLeastOnce()).setStatus(status.capture());
    assertEquals("ERROR", status.getValue());
    ArgumentCaptor<String> code = ArgumentCaptor.forClass(String.class);
    verify(row, org.mockito.Mockito.atLeastOnce()).setErrorCode(code.capture());
    assertEquals("FOREIGN_RECEIVER", code.getValue());
    verify(lookups, never()).vendorsByTaxId(anyString(), anyInt());
    verify(lookups, never()).productCandidates(any(), anyInt());
    verify(store, never()).fail(anyString(), anyString());
    verify(row).setProcessingLease(null);
  }

  @Test
  @DisplayName("missing mandatory data ends ERROR / MISSING_FIELDS, with the data kept for the review")
  void missingDataEndsAsMissingFields() throws Exception {
    JSONObject answer = answerWith(ORG_TAX_ID);
    answer.put("invoice_date", "not a date");
    when(client.extract(any(File.class), any(OcrDocType.class)))
        .thenReturn(new JSONObject().put("answer", answer));

    processor.runOne(ID);

    ArgumentCaptor<String> code = ArgumentCaptor.forClass(String.class);
    verify(row, org.mockito.Mockito.atLeastOnce()).setErrorCode(code.capture());
    assertEquals("MISSING_FIELDS", code.getValue());
    ArgumentCaptor<String> current = ArgumentCaptor.forClass(String.class);
    verify(row).setCurrentData(current.capture());
    assertEquals("invoiceDate", new JSONObject(current.getValue()).getJSONObject("validation")
        .getJSONArray("missing").getString(0));
  }

  // ---------------------------------------------------------------- cannot be processed

  @Test
  @DisplayName("a user with no usable role, or a target type the worker does not know, ends SERVICE_FAILURE without the service")
  void aRowThatCannotBeProcessedEnds() throws Exception {
    when(store.roleFor(USER, CLIENT)).thenReturn(null);

    processor.runOne(ID);

    verify(store).fail(ID, SERVICE_FAILURE);
    verify(client, never()).extract(any(File.class), any(OcrDocType.class));

    when(store.roleFor(USER, CLIENT)).thenReturn(ROLE);
    when(store.claim(ID, InvoiceInboxProcessor.LEASE_MINUTES, MAX_ATTEMPTS))
        .thenReturn(new Claimed(USER, CLIENT, ORG, "SALES_INVOICE", 1L, null));

    processor.runOne(ID);

    verify(store, times(2)).fail(ID, SERVICE_FAILURE);
    verify(client, never()).extract(any(File.class), any(OcrDocType.class));
  }

  @Test
  @DisplayName("lookups that are not bound to the document type end SERVICE_FAILURE, keeping the stored extraction")
  void noLookupsEndsTheRow() throws Exception {
    registry.when(() -> OcrLookupsRegistry.forResolver("purchase-invoice"))
        .thenReturn(Optional.empty());

    processor.runOne(ID);

    verify(store).storeExtracted(eq(ID), anyString());
    verify(store).fail(ID, SERVICE_FAILURE);
    verify(dal, never()).save(any());
  }

  // ---------------------------------------------------------------- unexpected failures

  @Test
  @DisplayName("an unexpected exception leaves the row PROCESSING for the sweeper: the lease is released, nothing is ended here")
  void anUnexpectedFailureReleasesTheLease() throws Exception {
    when(client.extract(any(File.class), any(OcrDocType.class)))
        .thenThrow(new IllegalStateException("boom"));

    processor.runOne(ID);

    verify(store).failOrRelease(ID, MAX_ATTEMPTS);
    verify(store, never()).fail(anyString(), anyString());
    verify(dal, never()).save(any());
    assertTempFileRemoved();
    assertCleanFinish();
  }

  @Test
  @DisplayName("a failure in the matching leaves the stored extraction for the next pass and releases the lease")
  void aMatchingFailureKeepsTheExtraction() throws Exception {
    when(lookups.vendorAddress("V1")).thenThrow(new IllegalStateException("db"));

    processor.runOne(ID);

    verify(store).storeExtracted(eq(ID), anyString());
    verify(store).failOrRelease(ID, MAX_ATTEMPTS);
    verify(dal, never()).save(any());
    assertCleanFinish();
  }

  @Test
  @DisplayName("every pass asks the store to count against the cap of three passes")
  void theClaimCarriesTheCaps() throws Exception {
    processor.runOne(ID);

    verify(store).claim(ID, 10, 3);
  }

  @Test
  @DisplayName("an interrupted OCR call (shutdown) stops the worker without ending or retrying the row, and keeps the interrupt")
  void anInterruptedCallStopsTheWorker() throws Exception {
    when(client.extract(any(File.class), any(OcrDocType.class))).thenAnswer(invocation -> {
      Thread.currentThread().interrupt();
      throw new OcrUnavailableException("interrupted", null);
    });

    processor.runOne(ID);

    assertTrue(Thread.currentThread().isInterrupted(), "the interrupt is restored");
    Thread.interrupted();
    verify(store, never()).fail(anyString(), anyString());
    verify(store, never()).failOrRelease(anyString(), anyInt());
    verify(store, never()).releaseForRetry(anyString());
    assertTrue(delays.isEmpty());
    assertTempFileRemoved();
    assertEquals(0, adminDepth);
  }

  // ---------------------------------------------------------------- the sweep

  @Test
  @DisplayName("the sweep ends the rows that ran out of passes and asks for the stalled ones, as the system user")
  void theSweepEndsExhaustedRowsAndListsStalledOnes() {
    when(store.failExhausted(MAX_ATTEMPTS)).thenReturn(2);
    when(store.stalledIds(MAX_ATTEMPTS, InvoiceInboxProcessor.SWEEP_BATCH)).thenReturn(List.of());

    processor.sweepNow();

    InOrder order = inOrder(store);
    order.verify(store).failExhausted(MAX_ATTEMPTS);
    order.verify(store).stalledIds(MAX_ATTEMPTS, InvoiceInboxProcessor.SWEEP_BATCH);
    assertEquals("ctx(100,0,0,0)", contextCalls.get(0));
    assertCleanFinish();
  }

  @Test
  @DisplayName("a sweep whose store fails rolls back, clears the context and throws nothing")
  void aFailingSweepIsContained() {
    when(store.failExhausted(MAX_ATTEMPTS)).thenThrow(new IllegalStateException("db down"));

    processor.sweepNow();

    verify(store, never()).stalledIds(anyInt(), anyInt());
    assertCleanFinish();
  }

  @Test
  @DisplayName("enqueueing nothing (a null id) is a no-op")
  void aNullIdIsIgnored() {
    processor.enqueue(null);

    verify(store, never()).claim(anyString(), anyInt(), anyInt());
    assertFalse(Thread.currentThread().isInterrupted());
  }

  // ---------------------------------------------------------------- in-inbox duplicates of an unlinked vendor

  @Test
  @DisplayName("an unlinked vendor is looked up in the inbox by its extracted tax id in every spelling, not by vendor")
  void anUnlinkedVendorIsFoundByTaxId() throws Exception {
    when(lookups.vendorsByTaxId(anyString(), anyInt())).thenReturn(List.of());
    when(lookups.searchVendors(anyString(), anyInt())).thenReturn(List.of());
    IncomingDocument other = mock(IncomingDocument.class);
    when(other.getId()).thenReturn("ROW0");
    when(other.getFileName()).thenReturn("earlier.pdf");
    @SuppressWarnings("unchecked")
    OBQuery<IncomingDocument> query = mock(OBQuery.class);
    when(query.list()).thenReturn(List.of(other));
    ArgumentCaptor<String> hql = ArgumentCaptor.forClass(String.class);
    when(dal.createQuery(eq(IncomingDocument.class), hql.capture())).thenReturn(query);

    processor.runOne(ID);

    assertTrue(hql.getValue().contains("d.extractedTaxID"), hql.getValue());
    assertFalse(hql.getValue().contains("businessPartner"));
    @SuppressWarnings("unchecked")
    ArgumentCaptor<java.util.Set<String>> spellings = ArgumentCaptor.forClass(java.util.Set.class);
    verify(query).setNamedParameter(eq("spellings"), spellings.capture());
    assertTrue(spellings.getValue().contains(VENDOR_TAX_ID));
    assertTrue(spellings.getValue().contains("ES" + VENDOR_TAX_ID));
    verify(query).setNamedParameter("client", CLIENT);
    verify(query).setNamedParameter("reference", "F-1");
    verify(query).setNamedParameter("self", ID);
    ArgumentCaptor<String> current = ArgumentCaptor.forClass(String.class);
    verify(row).setCurrentData(current.capture());
    JSONObject document = new JSONObject(current.getValue());
    assertEquals("ROW0", document.getJSONObject("header").getJSONObject("duplicate")
        .getJSONArray("inbox").getJSONObject(0).getString("id"));
    assertTrue(document.getJSONArray("notices").toString().contains("duplicate_in_inbox"));
  }

  @Test
  @DisplayName("no query is made for an unlinked vendor with a tax id under five characters, or a number that is blank or too long")
  void noInboxQueryWithoutAnIdentity() throws Exception {
    when(lookups.vendorsByTaxId(anyString(), anyInt())).thenReturn(List.of());
    when(lookups.searchVendors(anyString(), anyInt())).thenReturn(List.of());
    JSONObject shortId = answerWith(ORG_TAX_ID);
    shortId.getJSONObject("issuer").put("tax_id_raw", "AB-1");
    when(client.extract(any(File.class), any(OcrDocType.class)))
        .thenReturn(new JSONObject().put("answer", shortId));
    processor.runOne(ID);

    JSONObject blankNo = answerWith(ORG_TAX_ID).put("document_no", "  ");
    when(client.extract(any(File.class), any(OcrDocType.class)))
        .thenReturn(new JSONObject().put("answer", blankNo));
    processor.runOne(ID);

    JSONObject longNo = answerWith(ORG_TAX_ID).put("document_no", "A".repeat(21));
    when(client.extract(any(File.class), any(OcrDocType.class)))
        .thenReturn(new JSONObject().put("answer", longNo));
    processor.runOne(ID);

    verify(dal, never()).createQuery(eq(IncomingDocument.class), anyString());
  }

  // ---------------------------------------------------------------- ETP-6051: the unit, the defaults, the live gaps

  private JSONObject storedDocument() throws Exception {
    ArgumentCaptor<String> current = ArgumentCaptor.forClass(String.class);
    verify(row).setCurrentData(current.capture());
    return new JSONObject(current.getValue());
  }

  @Test
  @DisplayName("a new product is pre-filled with the printed unit and the default category of the ROW's organization")
  void aNewProductIsPreFilledWithTheRowsOrganization() throws Exception {
    JSONObject answer = answerWith(ORG_TAX_ID);
    answer.getJSONArray("line_items").getJSONObject(0).put("unit", "kg");
    when(client.extract(any(File.class), any(OcrDocType.class)))
        .thenReturn(new JSONObject().put("answer", answer));
    when(lookups.productCandidates(any(), anyInt())).thenReturn(List.of(List.of()));
    when(lookups.uomByPrintedUnit("kg")).thenReturn(Optional.of(new Party("U-KG", "Kilogramo")));
    when(lookups.defaultProductCategory(ORG)).thenReturn(Optional.of(new Party("C-DEF", "General")));

    processor.runOne(ID);

    JSONObject line = storedDocument().getJSONArray("lines").getJSONObject(0);
    assertEquals("kg", line.getString("unitPrinted"));
    JSONObject draft = line.getJSONObject("product").getJSONObject("new");
    assertEquals("U-KG", draft.getString("uomId"));
    assertEquals("ocr", draft.getString("uomSource"));
    assertEquals("C-DEF", draft.getString("categoryId"));
    assertEquals("default", draft.getString("categorySource"));
    verify(lookups).defaultProductCategory(ORG);
  }

  @Test
  @DisplayName("a new vendor whose document prints no address ends MISSING_FIELDS with vendorAddress in the verdict")
  void aNewVendorWithoutAnAddressIsMissingFields() throws Exception {
    when(lookups.vendorsByTaxId(anyString(), anyInt())).thenReturn(List.of());
    when(lookups.searchVendors(anyString(), anyInt())).thenReturn(List.of());

    processor.runOne(ID);

    JSONObject validation = storedDocument().getJSONObject("validation");
    assertFalse(validation.getBoolean("valid"));
    assertTrue(validation.getJSONArray("missing").toString().contains("vendorAddress"),
        validation.toString());
    ArgumentCaptor<String> code = ArgumentCaptor.forClass(String.class);
    verify(row, org.mockito.Mockito.atLeastOnce()).setErrorCode(code.capture());
    assertEquals("MISSING_FIELDS", code.getValue());
  }

  @Test
  @DisplayName("the summary columns the confirm needs are written with the document: new products and the total warning")
  void theSummaryColumnsAreSyncedWithTheDocument() throws Exception {
    when(lookups.productCandidates(any(), anyInt())).thenReturn(List.of(List.of()));
    JSONObject answer = answerWith(ORG_TAX_ID).put("total_amount", 500.0);
    when(client.extract(any(File.class), any(OcrDocType.class)))
        .thenReturn(new JSONObject().put("answer", answer));

    processor.runOne(ID);

    verify(row).setNewProducts(1L);
    verify(row).setTotalMismatch(true);
  }

  @Test
  @DisplayName("the method printed by the NEW reading is already in the stored document: the extraction is saved before the payment initialization reads it")
  void thePrintedPaymentMethodOfTheNewReadingIsStoredWithTheDocument() throws Exception {
    readableOrganizations();
    when(store.claim(ID, InvoiceInboxProcessor.LEASE_MINUTES, MAX_ATTEMPTS))
        .thenReturn(reprocessClaim());
    String[] stored = { null };
    doAnswer(invocation -> {
      stored[0] = invocation.getArgument(0);
      return null;
    }).when(row).setExtractedData(anyString());
    when(row.getExtractedData()).thenAnswer(invocation -> stored[0]);
    JSONObject answer = answerWith(ORG_TAX_ID).put("payment_method_raw", "Pago en efectivo");
    when(client.extract(any(File.class), any(OcrDocType.class)))
        .thenReturn(new JSONObject().put("answer", answer));

    processor.runOne(ID);

    JSONObject header = storedDocument().getJSONObject("header");
    assertEquals("M1", header.getJSONObject("paymentMethod").getString("id"));
    assertEquals("printed", header.getString("paymentMethodSource"));
    assertEquals("Pago en efectivo", header.getString("paymentMethodRaw"));
  }
}
