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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.openbravo.model.common.enterprise.DocumentType;
import org.openbravo.model.common.invoice.Invoice;

/**
 * When the purchase auto-matching runs: only on the complete action of a draft purchase invoice
 * with a standard document type of base type {@code API} (not a credit memo or any other base
 * type), and what the hook does with the result of the matching (nothing, it never refuses) or
 * with an unexpected failure (it propagates, so the completion is rolled back).
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceCompletionMatchingHook
 */
public class InvoiceCompletionMatchingHookTest {

  private MockedStatic<PurchaseInvoiceMatchingService> matching;
  private MockedStatic<PurchaseInvoiceAutoMatchingFlag> flag;

  @Before
  public void setUp() {
    // The type flag column of the optional SIF module is not queried in these tests.
    RectificativeSupport.setColumnPresentForTests(true);
    matching = Mockito.mockStatic(PurchaseInvoiceMatchingService.class);
    // The flag is ON unless a test turns it off: the gating cases below are about the structure.
    flag = Mockito.mockStatic(PurchaseInvoiceAutoMatchingFlag.class);
    flag.when(PurchaseInvoiceAutoMatchingFlag::isEnabled).thenReturn(true);
  }

  @After
  public void tearDown() {
    flag.close();
    matching.close();
    RectificativeSupport.setColumnPresentForTests(null);
  }

  /** The action of {@link #assertThrows}: may throw anything. */
  @FunctionalInterface
  private interface Action {
    void run() throws Exception;
  }

  /** Runs {@code action} and returns the {@code type} it throws; fails when it throws none. */
  private static <T extends Throwable> T assertThrows(Class<T> type, Action action) {
    try {
      action.run();
    } catch (Throwable t) {
      if (type.isInstance(t)) {
        return type.cast(t);
      }
      throw new AssertionError("expected " + type.getSimpleName() + " but got " + t, t);
    }
    throw new AssertionError("expected " + type.getSimpleName() + " but nothing was thrown");
  }

  /** A document type of base type {@code API} (the purchase invoice), the shared fixture. */
  private static DocumentType docType(boolean isReturn, boolean rectificative) {
    return docType(isReturn, rectificative, "API");
  }

  private static DocumentType docType(boolean isReturn, boolean rectificative, String category) {
    DocumentType type = mock(DocumentType.class);
    when(type.isReturn()).thenReturn(isReturn);
    when(type.isEtsgIsRectificative()).thenReturn(rectificative);
    when(type.getDocumentCategory()).thenReturn(category);
    return type;
  }

  private static Invoice invoice(boolean sales, String status, DocumentType type) {
    Invoice invoice = mock(Invoice.class);
    when(invoice.isSalesTransaction()).thenReturn(sales);
    when(invoice.getDocumentStatus()).thenReturn(status);
    when(invoice.getTransactionDocument()).thenReturn(type);
    return invoice;
  }

  private static Invoice standardPurchaseDraft() {
    return invoice(false, "DR", docType(false, false));
  }

  // ── applies ────────────────────────────────────────────────────────────────────────────────

  @Test
  public void appliesToTheCompleteActionOfADraftPurchaseInvoiceOfAStandardType() {
    assertTrue(InvoiceCompletionMatchingHook.applies(standardPurchaseDraft(), "CO"));
  }

  @Test
  public void doesNotApplyToAnyOtherAction() {
    Invoice invoice = standardPurchaseDraft();

    for (String action : new String[] {"RC", "VO", "RE", "CL", "PR", "", "co", null}) {
      assertFalse("action " + action, InvoiceCompletionMatchingHook.applies(invoice, action));
    }
  }

  @Test
  public void doesNotApplyToASalesInvoice() {
    assertFalse(InvoiceCompletionMatchingHook.applies(
        invoice(true, "DR", docType(false, false)), "CO"));
  }

  @Test
  public void doesNotApplyToAReturnDocumentType() {
    assertFalse(InvoiceCompletionMatchingHook.applies(
        invoice(false, "DR", docType(true, false)), "CO"));
  }

  @Test
  public void doesNotApplyToARectificativeDocumentType() {
    assertFalse(InvoiceCompletionMatchingHook.applies(
        invoice(false, "DR", docType(false, true)), "CO"));
  }

  @Test
  public void aRectificativeFlagIsIgnoredWhenTheSifColumnIsNotInstalled() {
    RectificativeSupport.setColumnPresentForTests(false);

    assertTrue("the flag cannot be read: the type counts as standard",
        InvoiceCompletionMatchingHook.applies(invoice(false, "DR", docType(false, true)), "CO"));
  }

  /** A purchase credit memo (APC), or any base type other than API, is never matched. */
  @Test
  public void doesNotApplyToADocumentTypeThatIsNotAPurchaseInvoiceBaseType() {
    for (String category : new String[] {"APC", "APP", "ARI", "ARC", "api", ""}) {
      assertFalse("base type " + category, InvoiceCompletionMatchingHook.applies(
          invoice(false, "DR", docType(false, false, category)), "CO"));
    }
  }

  @Test
  public void doesNotApplyToADocumentTypeWithoutABaseType() {
    assertFalse(InvoiceCompletionMatchingHook.applies(
        invoice(false, "DR", docType(false, false, null)), "CO"));
  }

  @Test
  public void aCreditMemoBaseTypeNeverReachesTheMatchingEvenWithTheFlagOn() {
    InvoiceCompletionMatchingHook hook = new InvoiceCompletionMatchingHook();

    assertNull(hook.preProcess(invoice(false, "DR", docType(false, false, "APC")), "CO"));
    assertNull(hook.preProcess(invoice(false, "DR", docType(false, false, null)), "CO"));

    matching.verifyNoInteractions();
    flag.verifyNoInteractions();
  }

  @Test
  public void doesNotApplyToAnInvoiceThatIsNotADraft() {
    for (String status : new String[] {"CO", "VO", "CL", null}) {
      assertFalse("status " + status, InvoiceCompletionMatchingHook.applies(
          invoice(false, status, docType(false, false)), "CO"));
    }
  }

  @Test
  public void doesNotApplyWithoutAnInvoiceOrWithoutADocumentType() {
    assertFalse(InvoiceCompletionMatchingHook.applies(null, "CO"));
    assertFalse(InvoiceCompletionMatchingHook.applies(invoice(false, "DR", null), "CO"));
  }

  // ── preProcess / postProcess ───────────────────────────────────────────────────────────────

  @Test
  public void preProcessRunsTheMatchingAndNeverRefuses() {
    Invoice invoice = standardPurchaseDraft();

    assertNull(new InvoiceCompletionMatchingHook().preProcess(invoice, "CO"));

    matching.verify(() -> PurchaseInvoiceMatchingService.match(invoice));
  }

  @Test
  public void preProcessDoesNotTouchTheInvoiceWhenItDoesNotApply() {
    InvoiceCompletionMatchingHook hook = new InvoiceCompletionMatchingHook();

    assertNull(hook.preProcess(standardPurchaseDraft(), "RC"));
    assertNull(hook.preProcess(invoice(true, "DR", docType(false, false)), "CO"));
    assertNull(hook.preProcess(invoice(false, "DR", docType(true, false)), "CO"));

    matching.verifyNoInteractions();
  }

  @Test
  public void anUnexpectedFailureOfTheMatchingPropagatesInsteadOfBecomingARefusal() {
    Invoice invoice = standardPurchaseDraft();
    IllegalStateException failure = new IllegalStateException("Purchase invoice matching failed");
    matching.when(() -> PurchaseInvoiceMatchingService.match(any())).thenThrow(failure);

    IllegalStateException thrown = assertThrows(IllegalStateException.class,
        () -> new InvoiceCompletionMatchingHook().preProcess(invoice, "CO"));

    assertEquals(failure, thrown);
  }

  // ── the per-account flag ───────────────────────────────────────────────────────────────────

  @Test
  public void withTheFlagOffThePreProcessDoesNothingAndReturnsNull() {
    flag.when(PurchaseInvoiceAutoMatchingFlag::isEnabled).thenReturn(false);

    assertNull(new InvoiceCompletionMatchingHook().preProcess(standardPurchaseDraft(), "CO"));

    matching.verifyNoInteractions();
  }

  @Test
  public void withTheFlagOnAnApplicableCompletionRunsTheMatchingExactlyOnce() {
    Invoice invoice = standardPurchaseDraft();

    assertNull(new InvoiceCompletionMatchingHook().preProcess(invoice, "CO"));

    matching.verify(() -> PurchaseInvoiceMatchingService.match(invoice), Mockito.times(1));
    flag.verify(PurchaseInvoiceAutoMatchingFlag::isEnabled, Mockito.times(1));
  }

  @Test
  public void theFlagIsNotEvaluatedWhenTheStructureAlreadyRulesTheCompletionOut() {
    // Structure first: no account lookup is paid for a sales invoice, another action or a return.
    InvoiceCompletionMatchingHook hook = new InvoiceCompletionMatchingHook();

    hook.preProcess(standardPurchaseDraft(), "RC");
    hook.preProcess(invoice(true, "DR", docType(false, false)), "CO");
    hook.preProcess(invoice(false, "DR", docType(true, false)), "CO");
    hook.preProcess(invoice(false, "CO", docType(false, false)), "CO");

    flag.verifyNoInteractions();
    matching.verifyNoInteractions();
  }

  @Test
  public void withTheFlagOffAFailingMatchingIsNeverReachedSoNothingPropagates() {
    flag.when(PurchaseInvoiceAutoMatchingFlag::isEnabled).thenReturn(false);
    matching.when(() -> PurchaseInvoiceMatchingService.match(any()))
        .thenThrow(new IllegalStateException("must not run"));

    assertNull(new InvoiceCompletionMatchingHook().preProcess(standardPurchaseDraft(), "CO"));
  }

  @Test
  public void appliesStaysStructuralAndDoesNotReadTheFlag() {
    flag.when(PurchaseInvoiceAutoMatchingFlag::isEnabled).thenReturn(false);

    assertTrue(InvoiceCompletionMatchingHook.applies(standardPurchaseDraft(), "CO"));

    flag.verifyNoInteractions();
  }

  @Test
  public void postProcessDoesNothing() {
    assertNull(new InvoiceCompletionMatchingHook().postProcess(standardPurchaseDraft(), "CO"));

    matching.verifyNoInteractions();
  }
}
