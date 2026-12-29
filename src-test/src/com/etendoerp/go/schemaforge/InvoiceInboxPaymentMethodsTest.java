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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.fail;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.common.enterprise.Organization;
import org.openbravo.model.common.invoice.Invoice;
import org.openbravo.model.financialmgmt.payment.FIN_PaymentMethod;

import com.etendoerp.go.schemaforge.data.IncomingDocument;
import com.etendoerp.go.schemaforge.ocr.OcrLookups;
import com.etendoerp.go.schemaforge.ocr.PaymentMethodPoolFake;

/**
 * The payment METHOD of an inbox document: initialization from the reading and the chain, the
 * manual edit (adjusted policy, clear marker, suggestions), what a vendor change keeps, the stored
 * shape, the live check and what the confirmation saves on a new vendor. The scripted database is
 * the pool of selectable methods; the SQL filters themselves are covered by the integration test.
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxPaymentMethods
 */
public class InvoiceInboxPaymentMethodsTest {

  private PaymentMethodPoolFake fake;
  private MockedStatic<InvoiceInboxHeaderTermDefault> termDefault;
  private IncomingDocument row;
  private String defaultMethod;

  @Before
  public void setUp() {
    fake = new PaymentMethodPoolFake().method("M1", "Efectivo").method("M2", "Tarjeta")
        .method("M3", "Transferencia Santander").method("M4", "Transferencia BBVA");
    defaultMethod = null;
    termDefault = Mockito.mockStatic(InvoiceInboxHeaderTermDefault.class);
    termDefault.when(() -> InvoiceInboxHeaderTermDefault.methodId(Mockito.any()))
        .thenAnswer(invocation -> defaultMethod);
    row = row(null);
  }

  @After
  public void tearDown() {
    termDefault.close();
    fake.close();
  }

  private static IncomingDocument row(String extracted) {
    IncomingDocument row = mock(IncomingDocument.class);
    Client client = mock(Client.class);
    Organization org = mock(Organization.class);
    when(client.getId()).thenReturn("C");
    when(org.getId()).thenReturn("O");
    when(row.getClient()).thenReturn(client);
    when(row.getOrganization()).thenReturn(org);
    when(row.getExtractedData()).thenReturn(extracted);
    return row;
  }

  private static String extraction(String method) throws JSONException {
    return new JSONObject().put("payment_method_raw", method).toString();
  }

  private static JSONObject document(JSONObject vendor) throws JSONException {
    return new JSONObject().put("header", new JSONObject().put("vendor", vendor));
  }

  private static JSONObject newVendor() throws JSONException {
    return new JSONObject().put("state", "new");
  }

  private static JSONObject linkedVendor() throws JSONException {
    return new JSONObject().put("state", "linked").put("id", "V1");
  }

  private JSONObject initialized(String printed, JSONObject vendor) throws JSONException {
    row = row(printed == null ? null : extraction(printed));
    JSONObject doc = document(vendor);
    InvoiceInboxPaymentMethods.initialize(doc, row);
    return doc.getJSONObject("header");
  }

  private InvoiceInboxApply.Edit edit(JSONObject header) throws JSONException {
    return new InvoiceInboxApply.Edit(new JSONObject().put("header", header),
        mock(OcrLookups.class), row);
  }

  private static JSONObject op(Object id) throws JSONException {
    return new JSONObject().put("op", "setHeader").put("paymentMethodId", id);
  }

  /** JUnit 4 here has no assertThrows: runs the action and returns what it threw. */
  private static <T extends RuntimeException> T thrown(Class<T> type, Runnable action) {
    try {
      action.run();
    } catch (RuntimeException e) {
      if (type.isInstance(e)) {
        return type.cast(e);
      }
      throw e;
    }
    fail("expected " + type.getSimpleName());
    return null;
  }

  private static String sourceOf(JSONObject header) {
    return header.isNull("paymentMethodSource") ? null : header.optString("paymentMethodSource");
  }

  private static String idOf(JSONObject header) {
    return header.isNull("paymentMethod") ? null : header.optJSONObject("paymentMethod").optString("id");
  }

  // ── initialize ──────────────────────────────────────────────────────────────────────────────

  @Test
  public void aPrintedMethodIsInitializedWithItsRawText() throws JSONException {
    JSONObject header = initialized("Efectivo", newVendor());

    assertEquals("M1", idOf(header));
    assertEquals("printed", sourceOf(header));
    assertEquals("Efectivo", header.getString("paymentMethodRaw"));
    assertEquals(0, header.getJSONArray("paymentMethodSuggestions").length());
    assertTrue(header.isNull("paymentMethodSimilarity"));
  }

  @Test
  public void aSimilarityPickIsInitializedWithPercentAndSuggestions() throws JSONException {
    JSONObject header = initialized("Transferencia Santanderr", newVendor());

    assertEquals("M3", idOf(header));
    assertEquals("similar", sourceOf(header));
    assertTrue(header.getInt("paymentMethodSimilarity") >= 80);
    assertEquals("M3",
        header.getJSONArray("paymentMethodSuggestions").getJSONObject(0).getString("id"));
    assertEquals(0, header.getJSONArray("paymentMethodCandidates").length());
  }

  @Test
  public void aBelowThresholdTextLeavesTheMethodEmptyWithSuggestions() throws JSONException {
    JSONObject header = initialized("Efectivoo", newVendor());

    assertNull(idOf(header));
    assertNull(sourceOf(header));
    assertEquals("Efectivoo", header.getString("paymentMethodRaw"));
    assertTrue(header.getJSONArray("paymentMethodSuggestions").length() >= 1);
    assertTrue(InvoiceInboxPaymentMethods.isMissing(header));
  }

  @Test
  public void noPrintedMethodUsesTheSystemDefaultForANewVendor() throws JSONException {
    defaultMethod = "M2";

    JSONObject header = initialized(null, newVendor());

    assertEquals("M2", idOf(header));
    assertEquals("default", sourceOf(header));
    assertTrue(header.isNull("paymentMethodRaw"));
  }

  @Test
  public void aLinkedVendorUsesItsHistoryBeforeItsCard() throws JSONException {
    fake.history("M1", "M1", "M1").card("M2");

    JSONObject header = initialized(null, linkedVendor());

    assertEquals("history", sourceOf(header));
    assertEquals("M1", idOf(header));
  }

  @Test
  public void aDocumentAlreadyInitializedIsNotWorkedOutAgain() throws JSONException {
    JSONObject doc = document(newVendor());
    doc.getJSONObject("header").put("paymentMethod", new JSONObject().put("id", "M2").put("name", "Tarjeta"))
        .put("paymentMethodRaw", "x");
    row = row(extraction("Efectivo"));

    InvoiceInboxPaymentMethods.initialize(doc, row);

    assertEquals("M2", idOf(doc.getJSONObject("header")));
  }

  @Test
  public void aCarriedMethodReadsItsRawTextAgainFromTheNewReading() throws JSONException {
    JSONObject doc = document(newVendor());
    doc.getJSONObject("header").put("paymentMethod", new JSONObject().put("id", "M2").put("name", "Tarjeta"))
        .put("paymentMethodSource", "manual");
    row = row(extraction("Pago con tarjeta VISA"));

    InvoiceInboxPaymentMethods.initialize(doc, row);

    assertEquals("Pago con tarjeta VISA", doc.getJSONObject("header").getString("paymentMethodRaw"));
  }

  @Test
  public void aLegacyDocumentWithoutTheNewKeysIsReadWithoutFailing() throws JSONException {
    JSONObject doc = document(newVendor());
    doc.getJSONObject("header").put("paymentMethod", new JSONObject().put("id", "M1").put("name", "Efectivo"))
        .put("paymentMethodSource", "printed").put("paymentMethodRaw", "Efectivo")
        .put("paymentMethodCandidates", new JSONArray());
    row = row(null);

    InvoiceInboxPaymentMethods.initialize(doc, row);

    JSONObject header = doc.getJSONObject("header");
    assertEquals("M1", idOf(header));
    assertFalse(header.has("paymentMethodSimilarity"));
    assertFalse(header.has("paymentMethodSuggestions"));
  }

  @Test
  public void aDocumentLinkedToAnInvoiceShowsTheInvoiceMethodWithoutSource() throws JSONException {
    row = row(null);
    Invoice invoice = mock(Invoice.class);
    FIN_PaymentMethod method = mock(FIN_PaymentMethod.class);
    when(method.getId()).thenReturn("MX");
    when(method.getName()).thenReturn("Cheque");
    when(invoice.getPaymentMethod()).thenReturn(method);
    when(row.getInvoice()).thenReturn(invoice);
    JSONObject doc = document(newVendor());

    InvoiceInboxPaymentMethods.initialize(doc, row);

    assertEquals("MX", idOf(doc.getJSONObject("header")));
    assertNull(sourceOf(doc.getJSONObject("header")));
  }

  // ── edit: adjusted policy ───────────────────────────────────────────────────────────────────

  @Test
  public void replacingASimilarPickMarksAdjusted() throws JSONException {
    JSONObject header = initialized("Transferencia Santanderr", newVendor());
    InvoiceInboxApply.Edit edit = edit(header);

    InvoiceInboxPaymentMethods.edit(edit, op("M4"));

    assertEquals("M4", idOf(header));
    assertEquals("manual", sourceOf(header));
    assertTrue(edit.marked);
    assertTrue(edit.dirty);
  }

  @Test
  public void clearingASimilarOrPrintedMethodMarksAdjusted() throws JSONException {
    for (String printed : new String[] { "Transferencia Santanderr", "Efectivo" }) {
      JSONObject header = initialized(printed, newVendor());
      InvoiceInboxApply.Edit edit = edit(header);

      InvoiceInboxPaymentMethods.edit(edit, op(JSONObject.NULL));

      assertNull(idOf(header));
      assertNull(sourceOf(header));
      assertTrue(header.getBoolean("paymentMethodCleared"));
      assertTrue(printed, edit.marked);
    }
  }

  @Test
  public void fillingFromEmptyOrFromSuggestionsDoesNotMark() throws JSONException {
    JSONObject header = initialized("Efectivoo", newVendor());
    InvoiceInboxApply.Edit edit = edit(header);

    InvoiceInboxPaymentMethods.edit(edit, op("M1"));

    assertEquals("M1", idOf(header));
    assertEquals("manual", sourceOf(header));
    assertTrue(edit.dirty);
    assertFalse(edit.marked);
    assertEquals(0, header.getJSONArray("paymentMethodCandidates").length());
  }

  @Test
  public void fillingAfterAManualClearDoesNotMarkAndDropsTheClearedMarker() throws JSONException {
    JSONObject header = initialized(null, newVendor());
    InvoiceInboxPaymentMethods.edit(edit(header), op(JSONObject.NULL));
    InvoiceInboxApply.Edit edit = edit(header);

    InvoiceInboxPaymentMethods.edit(edit, op("M2"));

    assertFalse(edit.marked);
    assertFalse(header.has("paymentMethodCleared"));
  }

  @Test
  public void choosingTheShownValueOfASimilarMethodBecomesManualWithoutMarking()
      throws JSONException {
    JSONObject header = initialized("Transferencia Santanderr", newVendor());
    InvoiceInboxApply.Edit edit = edit(header);

    InvoiceInboxPaymentMethods.edit(edit, op("M3"));

    assertEquals("manual", sourceOf(header));
    assertTrue(edit.dirty);
    assertFalse(edit.marked);
    assertTrue(header.isNull("paymentMethodSimilarity"));
  }

  @Test
  public void choosingTheShownManualValueAgainChangesNothing() throws JSONException {
    JSONObject header = initialized("Efectivoo", newVendor());
    InvoiceInboxPaymentMethods.edit(edit(header), op("M1"));
    InvoiceInboxApply.Edit edit = edit(header);

    InvoiceInboxPaymentMethods.edit(edit, op("M1"));

    assertFalse(edit.dirty);
    assertFalse(edit.marked);
  }

  @Test
  public void aSecondClearChangesNothing() throws JSONException {
    JSONObject header = initialized(null, newVendor());
    InvoiceInboxPaymentMethods.edit(edit(header), op(JSONObject.NULL));
    InvoiceInboxApply.Edit edit = edit(header);

    InvoiceInboxPaymentMethods.edit(edit, op(JSONObject.NULL));

    assertFalse(edit.dirty);
  }

  @Test
  public void aManualClearKeepsTheSuggestionsForTheSelector() throws JSONException {
    JSONObject header = initialized("Transferencia", newVendor());
    int before = header.getJSONArray("paymentMethodSuggestions").length();
    assertTrue(before > 0);

    InvoiceInboxPaymentMethods.edit(edit(header), op(JSONObject.NULL));

    assertEquals(before, header.getJSONArray("paymentMethodSuggestions").length());
  }

  @Test
  public void aManualPickEmptiesTheSuggestions() throws JSONException {
    JSONObject header = initialized("Transferencia", newVendor());

    InvoiceInboxPaymentMethods.edit(edit(header), op("M4"));

    assertEquals(0, header.getJSONArray("paymentMethodSuggestions").length());
    assertEquals(0, header.getJSONArray("paymentMethodCandidates").length());
  }

  @Test
  public void anUnusableIdIsRefusedAndNothingChanges() throws JSONException {
    JSONObject header = initialized("Efectivo", newVendor());
    InvoiceInboxApply.Edit edit = edit(header);

    JSONObject refused = op("NOT-A-METHOD");
    thrown(InvoiceInboxApply.Refusal.class, () -> {
      try {
        InvoiceInboxPaymentMethods.edit(edit, refused);
      } catch (JSONException e) {
        throw new IllegalStateException(e);
      }
    });

    assertEquals("M1", idOf(header));
    assertFalse(edit.dirty);
  }

  @Test
  public void anOpWithoutTheKeyIsIgnored() throws JSONException {
    JSONObject header = initialized("Efectivo", newVendor());
    InvoiceInboxApply.Edit edit = edit(header);

    InvoiceInboxPaymentMethods.edit(edit, new JSONObject().put("op", "setHeader"));

    assertFalse(edit.dirty);
  }

  // ── vendor change ───────────────────────────────────────────────────────────────────────────

  @Test
  public void aManualMethodSurvivesAVendorChange() throws JSONException {
    JSONObject header = initialized(null, newVendor());
    InvoiceInboxPaymentMethods.edit(edit(header), op("M2"));
    header.put("vendor", linkedVendor());
    fake.history("M1", "M1", "M1");
    InvoiceInboxApply.Edit edit = edit(header);

    InvoiceInboxPaymentMethods.onVendorChange(edit, true);

    assertEquals("M2", idOf(header));
    assertFalse(edit.dirty);
  }

  @Test
  public void aManualClearSurvivesAVendorChange() throws JSONException {
    JSONObject header = initialized(null, newVendor());
    InvoiceInboxPaymentMethods.edit(edit(header), op(JSONObject.NULL));
    header.put("vendor", linkedVendor());
    fake.history("M1", "M1", "M1");

    InvoiceInboxPaymentMethods.onVendorChange(edit(header), true);

    assertNull(idOf(header));
    assertTrue(header.getBoolean("paymentMethodCleared"));
  }

  @Test
  public void aPrintedOrSimilarOrUnresolvedPrintedMethodSurvivesAVendorChange() throws JSONException {
    for (String printed : new String[] { "Efectivo", "Transferencia Santanderr", "Bizum" }) {
      JSONObject header = initialized(printed, newVendor());
      String before = idOf(header) + "|" + sourceOf(header);
      header.put("vendor", linkedVendor());
      fake.history("M2", "M2", "M2");

      InvoiceInboxPaymentMethods.onVendorChange(edit(header), true);

      assertEquals(printed, before, idOf(header) + "|" + sourceOf(header));
    }
  }

  @Test
  public void aHistoryOrDefaultMethodIsWorkedOutAgainForTheNewVendorWithoutMarking()
      throws JSONException {
    defaultMethod = "M2";
    JSONObject header = initialized(null, newVendor());
    assertEquals("default", sourceOf(header));
    header.put("vendor", linkedVendor());
    fake.history("M1", "M1", "M1");
    InvoiceInboxApply.Edit edit = edit(header);

    InvoiceInboxPaymentMethods.onVendorChange(edit, true);

    assertEquals("M1", idOf(header));
    assertEquals("history", sourceOf(header));
    assertTrue(edit.dirty);
    assertFalse(edit.marked);
  }

  @Test
  public void withoutAVendorChangeNothingIsRecomputed() throws JSONException {
    defaultMethod = "M2";
    JSONObject header = initialized(null, newVendor());
    fake.history("M1", "M1", "M1");
    header.put("vendor", linkedVendor());

    InvoiceInboxPaymentMethods.onVendorChange(edit(header), false);

    assertEquals("default", sourceOf(header));
  }

  // ── live check and confirmation ─────────────────────────────────────────────────────────────

  @Test
  public void needsChoiceWhenEmptyOrWhenTheStoredMethodIsNoLongerUsable() throws JSONException {
    JSONObject empty = initialized("Bizum", newVendor());
    assertTrue(InvoiceInboxPaymentMethods.needsChoice(empty, row));

    JSONObject usable = initialized("Efectivo", newVendor());
    assertFalse(InvoiceInboxPaymentMethods.needsChoice(usable, row));

    JSONObject stale = new JSONObject().put("paymentMethod",
        new JSONObject().put("id", "DEACTIVATED").put("name", "Old"));
    assertTrue(InvoiceInboxPaymentMethods.needsChoice(stale, row));
  }

  @Test
  public void needsChoiceSaysUsableWhenTheLookupCannotBeMade() throws JSONException {
    JSONObject header = initialized("Efectivo", newVendor());
    Mockito.when(fake.dal().getSession()).thenThrow(new IllegalStateException("db down"));

    assertFalse(InvoiceInboxPaymentMethods.needsChoice(header, row));
  }

  @Test
  public void aDocumentOfAnInvoiceNeverNeedsAChoiceOnceItHasAMethod() throws JSONException {
    JSONObject header = new JSONObject().put("paymentMethod",
        new JSONObject().put("id", "GONE").put("name", "x"));
    when(row.getInvoice()).thenReturn(mock(Invoice.class));

    assertFalse(InvoiceInboxPaymentMethods.needsChoice(header, row));
  }

  @Test
  public void confirmationRefusesAnEmptyOrUnusableMethodWithTheUnusableCode() throws JSONException {
    for (JSONObject header : new JSONObject[] { new JSONObject(),
        new JSONObject().put("paymentMethod", new JSONObject().put("id", "GONE")) }) {
      InvoiceInboxConfirmWork.Stop stop = thrown(InvoiceInboxConfirmWork.Stop.class,
          () -> InvoiceInboxPaymentMethods.resolveForConfirmation(header, row));
      assertEquals("payment_method_unusable", stop.detail().code());
    }
  }

  @Test
  public void confirmationReturnsTheEntityOfAUsableMethod() throws JSONException {
    FIN_PaymentMethod entity = mock(FIN_PaymentMethod.class);
    when(fake.dal().get(FIN_PaymentMethod.class, "M1")).thenReturn(entity);
    JSONObject header = new JSONObject().put("paymentMethod", new JSONObject().put("id", "M1"));

    assertEquals(entity, InvoiceInboxPaymentMethods.resolveForConfirmation(header, row));
  }

  @Test
  public void onlyAMethodReadFromTheDocumentOrChosenIsSavedOnANewVendor() throws JSONException {
    for (String source : new String[] { "printed", "similar", "manual" }) {
      assertTrue(source, InvoiceInboxPaymentMethods.savesOnNewVendor(
          new JSONObject().put("paymentMethodSource", source)));
    }
    for (String source : new String[] { "default", "history", "vendor" }) {
      assertFalse(source, InvoiceInboxPaymentMethods.savesOnNewVendor(
          new JSONObject().put("paymentMethodSource", source)));
    }
    assertFalse(InvoiceInboxPaymentMethods.savesOnNewVendor(new JSONObject()));
    assertFalse(InvoiceInboxPaymentMethods.savesOnNewVendor(
        new JSONObject().put("paymentMethodSource", JSONObject.NULL)));
  }

  // ── sanitizeStored ──────────────────────────────────────────────────────────────────────────

  @Test
  public void aMalformedStoredSimilarityBecomesNull() throws JSONException {
    for (Object bad : new Object[] { "abc", 150, -1, 80.5, new JSONArray() }) {
      JSONObject header = new JSONObject().put("paymentMethodSimilarity", bad);
      InvoiceInboxPaymentMethods.sanitizeStored(header);
      assertTrue(String.valueOf(bad), header.isNull("paymentMethodSimilarity"));
    }
    JSONObject good = new JSONObject().put("paymentMethodSimilarity", 88);
    InvoiceInboxPaymentMethods.sanitizeStored(good);
    assertEquals(88, good.getInt("paymentMethodSimilarity"));
  }

  @Test
  public void junkListEntriesAreDroppedAndTheListsCappedAtTen() throws JSONException {
    JSONArray suggestions = new JSONArray().put("junk").put(new JSONObject().put("id", "A"))
        .put(new JSONObject().put("id", "B").put("name", "b").put("similarity", "x"))
        .put(new JSONObject().put("id", "").put("name", "n").put("similarity", 5))
        .put(new JSONObject().put("id", "OK").put("name", "Ok").put("similarity", 55)
            .put("extra", "gone"));
    for (int i = 0; i < 20; i++) {
      suggestions.put(new JSONObject().put("id", "S" + i).put("name", "s").put("similarity", i));
    }
    JSONArray candidates = new JSONArray().put(new JSONObject().put("id", "C").put("name", "c"))
        .put(new JSONObject().put("name", "no id")).put(5);
    JSONObject header = new JSONObject().put("paymentMethodSuggestions", suggestions)
        .put("paymentMethodCandidates", candidates);

    InvoiceInboxPaymentMethods.sanitizeStored(header);

    JSONArray cleanSuggestions = header.getJSONArray("paymentMethodSuggestions");
    assertEquals(10, cleanSuggestions.length());
    assertEquals("OK", cleanSuggestions.getJSONObject(0).getString("id"));
    assertFalse(cleanSuggestions.getJSONObject(0).has("extra"));
    assertEquals(1, header.getJSONArray("paymentMethodCandidates").length());
  }

  @Test
  public void aNonListStoredValueBecomesAnEmptyListAndNothingThrows() throws JSONException {
    JSONObject header = new JSONObject().put("paymentMethodSuggestions", "oops")
        .put("paymentMethodCandidates", new JSONObject());

    InvoiceInboxPaymentMethods.sanitizeStored(header);

    assertEquals(0, header.getJSONArray("paymentMethodSuggestions").length());
    assertEquals(0, header.getJSONArray("paymentMethodCandidates").length());
    InvoiceInboxPaymentMethods.sanitizeStored(new JSONObject());
  }

  @Test
  public void aLinkedVendorIdIsOnlyTakenFromALinkedState() throws JSONException {
    assertEquals("V1", InvoiceInboxPaymentMethods.linkedVendorId(
        new JSONObject().put("vendor", linkedVendor())));
    assertNull(InvoiceInboxPaymentMethods.linkedVendorId(new JSONObject().put("vendor", newVendor())));
    assertNull(InvoiceInboxPaymentMethods.linkedVendorId(new JSONObject()));
  }
}
