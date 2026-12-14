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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.codehaus.jettison.json.JSONObject;
import org.hibernate.criterion.Criterion;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBCriteria;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.common.currency.Currency;
import org.openbravo.model.common.invoice.Invoice;
import org.openbravo.model.financialmgmt.payment.FIN_Payment;
import org.openbravo.model.financialmgmt.payment.FIN_PaymentDetail;
import org.openbravo.model.financialmgmt.payment.FIN_PaymentSchedule;
import org.openbravo.model.financialmgmt.payment.FIN_PaymentScheduleDetail;
import org.openbravo.module.remittance.Remittance;
import org.openbravo.module.remittance.RemittanceLine;
import org.openbravo.module.remittance.utility.RemittanceStatusUtil;

import com.etendoerp.go.common.NeoCurrencyFormatConfig;

/**
 * Unit tests for {@link InvoiceRemittance}: what a confirmed remittance means on the invoice side —
 * the payable and remitted amounts of an installment, the remittance a payment came from, and the
 * three refusals (registration over the payable part, linking a taken detail, touching a remitted
 * payment).
 *
 * <p>A class of its own: {@code InvoiceRemittance} is a new shared util and no existing test class
 * is about it. The callers' tests ({@code PaymentRegistrationService*Test},
 * {@code PaymentAgentSupportTest}, {@code AddPaymentServiceTest}, …) guard how each flow uses it.
 *
 * <p>The DAL is a static mock: only {@code REM_RemittanceLine} is queried; the message text comes
 * from the {@code neo_hints} catalog because the mocked connection yields no {@code AD_MESSAGE}.
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceRemittance
 */
class InvoiceRemittanceTest {

  private static final String REM_SENT = InvoiceRemittance.STATUS_REMITTED;

  private MockedStatic<OBDal> dalStatic;
  private MockedStatic<OBContext> contextStatic;
  private OBDal dal;
  private OBCriteria<RemittanceLine> lineCriteria;

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setUp() {
    dal = mock(OBDal.class);
    lineCriteria = mock(OBCriteria.class);
    when(dal.createCriteria(RemittanceLine.class)).thenReturn(lineCriteria);
    when(lineCriteria.add(any(Criterion.class))).thenReturn(lineCriteria);
    dalStatic = mockStatic(OBDal.class);
    dalStatic.when(OBDal::getInstance).thenReturn(dal);
    contextStatic = mockStatic(OBContext.class);
  }

  @AfterEach
  void tearDown() {
    contextStatic.close();
    dalStatic.close();
  }

  // ─── fixtures ──────────────────────────────────────────────────────────────

  private static FIN_Payment payment(String id, String status) {
    FIN_Payment payment = mock(FIN_Payment.class);
    when(payment.getId()).thenReturn(id);
    when(payment.getStatus()).thenReturn(status);
    when(payment.getDocumentNo()).thenReturn("PAY-" + id);
    return payment;
  }

  /** A detail of {@code amount}, free when {@code linkedTo} is {@code null}. */
  private static FIN_PaymentScheduleDetail psd(String amount, FIN_Payment linkedTo) {
    FIN_PaymentScheduleDetail psd = mock(FIN_PaymentScheduleDetail.class);
    when(psd.getId()).thenReturn("PSD-" + amount);
    when(psd.getAmount()).thenReturn(amount == null ? null : new BigDecimal(amount));
    if (linkedTo != null) {
      FIN_PaymentDetail detail = mock(FIN_PaymentDetail.class);
      when(detail.getFinPayment()).thenReturn(linkedTo);
      when(psd.getPaymentDetails()).thenReturn(detail);
    }
    return psd;
  }

  private static FIN_PaymentSchedule schedule(Long precision, FIN_PaymentScheduleDetail... psds) {
    FIN_PaymentSchedule schedule = mock(FIN_PaymentSchedule.class);
    when(schedule.getFINPaymentScheduleDetailInvoicePaymentScheduleList())
        .thenReturn(new ArrayList<>(Arrays.asList(psds)));
    Invoice invoice = mock(Invoice.class);
    Currency currency = mock(Currency.class);
    when(currency.getStandardPrecision()).thenReturn(precision);
    when(currency.getISOCode()).thenReturn("EUR");
    when(invoice.getCurrency()).thenReturn(currency);
    when(schedule.getInvoice()).thenReturn(invoice);
    for (FIN_PaymentScheduleDetail psd : psds) {
      when(psd.getInvoicePaymentSchedule()).thenReturn(schedule);
    }
    return schedule;
  }

  private Remittance remittanceLine(String id, String documentNo) {
    Remittance remittance = mock(Remittance.class);
    when(remittance.getId()).thenReturn(id);
    when(remittance.getDocumentNo()).thenReturn(documentNo);
    RemittanceLine line = mock(RemittanceLine.class);
    when(line.getRemittance()).thenReturn(remittance);
    when(lineCriteria.uniqueResult()).thenReturn(line);
    return remittance;
  }

  /** Like {@link #remittanceLine(String, String)}, the remittance also carrying {@code status}. */
  private Remittance remittanceLine(String id, String documentNo, String status) {
    Remittance remittance = remittanceLine(id, documentNo);
    when(remittance.get(RemittanceStatusUtil.PROPERTY_REMITTANCE_STATUS)).thenReturn(status);
    return remittance;
  }

  private static JSONObject error(NeoResponse response) throws Exception {
    return response.getBody().getJSONObject("error");
  }

  private static void assertAmount(String expected, Object actual) {
    assertEquals(0, new BigDecimal(expected).compareTo(new BigDecimal(String.valueOf(actual))),
        "expected " + expected + " but was " + actual);
  }

  // ─── payableAmount ─────────────────────────────────────────────────────────

  @Test
  void payableAmountSumsOnlyTheFreeDetails() {
    FIN_PaymentSchedule schedule = schedule(2L,
        psd("40.00", null),
        psd("15.50", null),
        psd("60.00", payment("R1", REM_SENT)),
        psd("10.00", payment("P1", "RPR")));

    assertAmount("55.50", InvoiceRemittance.payableAmount(schedule));
  }

  @Test
  void payableAmountIsZeroForANullInstallmentOrANullDetailList() {
    FIN_PaymentSchedule noList = mock(FIN_PaymentSchedule.class);
    when(noList.getFINPaymentScheduleDetailInvoicePaymentScheduleList()).thenReturn(null);

    assertEquals(BigDecimal.ZERO, InvoiceRemittance.payableAmount(null));
    assertEquals(BigDecimal.ZERO, InvoiceRemittance.payableAmount(noList));
  }

  @Test
  void payableAmountSkipsADetailWithoutAmount() {
    FIN_PaymentSchedule schedule = schedule(2L, psd(null, null), psd("12.34", null));

    assertAmount("12.34", InvoiceRemittance.payableAmount(schedule));
  }

  @Test
  void payableAmountCountsTheDraftOwnLinkButNotOtherPayments() {
    FIN_PaymentSchedule schedule = schedule(2L,
        psd("30.00", null),
        psd("20.00", payment("DRAFT-1", "RPAP")),
        psd("50.00", payment("R1", REM_SENT)));

    assertAmount("50.00", InvoiceRemittance.payableAmount(schedule, "DRAFT-1"));
    assertAmount("30.00", InvoiceRemittance.payableAmount(schedule, "OTHER"));
    assertAmount("30.00", InvoiceRemittance.payableAmount(schedule, " "));
  }

  @Test
  void payableAmountKeepsFullPrecisionAndSignOfNegativeAmounts() {
    FIN_PaymentSchedule schedule = schedule(2L, psd("-10.125", null), psd("-0.0005", null));

    BigDecimal payable = InvoiceRemittance.payableAmount(schedule);

    assertEquals(new BigDecimal("-10.1255"), payable);
  }

  // ─── remittedAmount ────────────────────────────────────────────────────────

  @Test
  void remittedAmountOfAnInstallmentCountsOnlyRemSentPayments() {
    FIN_PaymentSchedule schedule = schedule(2L,
        psd("60.00", payment("R1", REM_SENT)),
        psd("5.25", payment("R2", REM_SENT)),
        psd("10.00", payment("P1", "RPR")),
        psd("11.00", payment("P2", "PPM")),
        psd("12.00", payment("P3", "RDNC")),
        psd("13.00", payment("P4", "REM_CANCEL")),
        psd("40.00", null));

    assertAmount("65.25", InvoiceRemittance.remittedAmount(schedule));
  }

  @Test
  void remittedAmountOfAnInstallmentIsZeroWhenNothingIsRemitted() {
    assertEquals(BigDecimal.ZERO, InvoiceRemittance.remittedAmount((FIN_PaymentSchedule) null));
    assertEquals(BigDecimal.ZERO,
        InvoiceRemittance.remittedAmount(schedule(2L, psd("40.00", null))));
  }

  @Test
  void remittedAmountOfAnInvoiceSumsItsInstallments() {
    FIN_PaymentSchedule first = schedule(2L, psd("60.00", payment("R1", REM_SENT)),
        psd("40.00", null));
    FIN_PaymentSchedule second = schedule(2L, psd("-0.333", payment("R2", REM_SENT)),
        psd("100.00", payment("P1", "RPR")));
    Invoice invoice = mock(Invoice.class);
    when(invoice.getFINPaymentScheduleList()).thenReturn(List.of(first, second));

    assertEquals(new BigDecimal("59.667"), InvoiceRemittance.remittedAmount(invoice));
  }

  @Test
  void remittedAmountOfAnInvoiceIsZeroForANullInvoiceOrNoInstallments() {
    Invoice noSchedules = mock(Invoice.class);
    when(noSchedules.getFINPaymentScheduleList()).thenReturn(null);

    assertEquals(BigDecimal.ZERO, InvoiceRemittance.remittedAmount((Invoice) null));
    assertEquals(BigDecimal.ZERO, InvoiceRemittance.remittedAmount(noSchedules));
  }

  // ─── isRemitted / remittanceOf ─────────────────────────────────────────────

  @Test
  void isRemittedOnlyForRemSent() {
    assertTrue(InvoiceRemittance.isRemitted(payment("R1", REM_SENT)));
    assertFalse(InvoiceRemittance.isRemitted(payment("P1", "RPR")));
    assertFalse(InvoiceRemittance.isRemitted(payment("P2", "REM_CANCEL")));
    assertFalse(InvoiceRemittance.isRemitted(null));
  }

  @Test
  void remittanceOfIsNullSafeAndDoesNotQuery() {
    FIN_Payment noId = mock(FIN_Payment.class);

    assertNull(InvoiceRemittance.remittanceOf(null));
    assertNull(InvoiceRemittance.remittanceOf(noId));
    verify(dal, never()).createCriteria(RemittanceLine.class);
  }

  @Test
  void remittanceOfReturnsTheLineRemittanceWhateverThePaymentStatus() {
    Remittance remittance = remittanceLine("REM-1", "REM-0042");

    assertSame(remittance, InvoiceRemittance.remittanceOf(payment("P1", "RPR")));
    verify(lineCriteria).setMaxResults(1);
    contextStatic.verify(() -> OBContext.setAdminMode(true));
    contextStatic.verify(OBContext::restorePreviousMode);
  }

  @Test
  void remittanceOfIsNullWhenNoLinePointsAtThePayment() {
    when(lineCriteria.uniqueResult()).thenReturn(null);

    assertNull(InvoiceRemittance.remittanceOf(payment("P1", "RPR")));
    contextStatic.verify(OBContext::restorePreviousMode);
  }

  // ─── installmentRefusal ────────────────────────────────────────────────────

  @Test
  void installmentRefusalLetsAnythingThroughWhenNothingIsRemitted() {
    FIN_PaymentSchedule schedule = schedule(2L, psd("40.00", null),
        psd("60.00", payment("P1", "RPR")));

    assertNull(InvoiceRemittance.installmentRefusal(null, new BigDecimal("999"), null));
    // A genuine overpayment keeps its credit handling: not refused here.
    assertNull(InvoiceRemittance.installmentRefusal(schedule, new BigDecimal("500.00"), null));
  }

  @Test
  void installmentRefusalAcceptsFundsUpToThePayablePart() {
    FIN_PaymentSchedule schedule = schedule(2L, psd("60.00", payment("R1", REM_SENT)),
        psd("40.00", null));

    assertNull(InvoiceRemittance.installmentRefusal(schedule, new BigDecimal("40.00"), null));
    assertNull(InvoiceRemittance.installmentRefusal(schedule, new BigDecimal("39.99"), null));
    assertNull(InvoiceRemittance.installmentRefusal(schedule, null, null));
  }

  @Test
  void installmentRefusalRefusesFundsOverThePayablePartWithTheRemittanceDetails()
      throws Exception {
    FIN_PaymentSchedule schedule = schedule(2L, psd("60.00", payment("R1", REM_SENT)),
        psd("40.00", null));
    remittanceLine("REM-1", "REM-0042");

    NeoResponse response =
        InvoiceRemittance.installmentRefusal(schedule, new BigDecimal("40.01"), null);

    assertNotNull(response);
    assertEquals(422, response.getHttpStatus());
    JSONObject error = error(response);
    assertEquals(InvoiceRemittance.MSG_INVOICE_IN_REMITTANCE,
        error.getJSONArray("messageKeys").getString(0));
    assertEquals("REM-1", error.getString(InvoiceRemittance.KEY_REMITTANCE_ID));
    assertEquals("REM-0042", error.getString(InvoiceRemittance.KEY_REMITTANCE_DOCUMENT_NO));
    assertAmount("40.00", error.get(InvoiceRemittance.KEY_PAYABLE_AMOUNT));
    assertEquals("EUR", error.getString(InvoiceRemittance.KEY_CURRENCY));
    assertAmount("60.00", error.get(InvoiceRemittance.KEY_REMITTED_AMOUNT));
    String message = error.getString("message");
    assertTrue(message.contains("REM-0042") && message.contains(money("40", "00")), message);
    assertFalse(error.getBoolean(InvoiceRemittance.KEY_FULLY_REMITTED));
  }

  @Test
  void installmentRefusalRefusesAFullyRemittedInstallmentWhateverTheAmount() throws Exception {
    FIN_PaymentSchedule schedule = schedule(2L, psd("100.00", payment("R1", REM_SENT)));
    remittanceLine("REM-1", "REM-0042");

    NeoResponse zero = InvoiceRemittance.installmentRefusal(schedule, BigDecimal.ZERO, null);
    NeoResponse small = InvoiceRemittance.installmentRefusal(schedule, new BigDecimal("0.01"), null);

    for (NeoResponse response : List.of(zero, small)) {
      assertEquals(422, response.getHttpStatus());
      JSONObject error = error(response);
      assertAmount("0", error.get(InvoiceRemittance.KEY_PAYABLE_AMOUNT));
      assertAmount("100.00", error.get(InvoiceRemittance.KEY_REMITTED_AMOUNT));
      // BUG-2: the fully-remitted wording, which names no "you can only register 0.00".
      assertTrue(error.getBoolean(InvoiceRemittance.KEY_FULLY_REMITTED));
      assertEquals(InvoiceRemittance.MSG_INVOICE_IN_REMITTANCE,
          error.getJSONArray("messageKeys").getString(0));
      assertEquals(InvoiceRemittance.MSG_INVOICE_FULLY_IN_REMITTANCE,
          error.getJSONArray("messageKeys").getString(1));
      String message = error.getString("message");
      assertTrue(message.contains("REM-0042"), message);
      assertFalse(message.contains("register"), message);
      // Neutral for sales and purchases alike (no "collected" / "paid").
      assertTrue(message.contains("settled"), message);
    }
  }

  // ─── formatMoney / remittanceStatusLabel ───────────────────────────────────

  @Test
  void formatMoneyGroupsWithTheInstanceSeparatorsAndPlacesTheSymbol() {
    Currency euro = mock(Currency.class);
    when(euro.getStandardPrecision()).thenReturn(2L);
    when(euro.getSymbol()).thenReturn("€");
    when(euro.isCurrencySymbolAtTheRight()).thenReturn(true);
    Currency dollar = mock(Currency.class);
    when(dollar.getStandardPrecision()).thenReturn(2L);
    when(dollar.getSymbol()).thenReturn("$");
    when(dollar.isCurrencySymbolAtTheRight()).thenReturn(false);
    Currency noSymbol = mock(Currency.class);
    when(noSymbol.getStandardPrecision()).thenReturn(0L);
    when(noSymbol.getISOCode()).thenReturn("JPY");
    String group = NeoCurrencyFormatConfig.fromRuntime().getThousandsSeparator();

    assertEquals("1" + group + money("234", "50") + "\u00A0€",
        InvoiceRemittance.formatMoney(new BigDecimal("1234.5"), euro));
    assertEquals("$1" + group + money("234", "50"),
        InvoiceRemittance.formatMoney(new BigDecimal("1234.5"), dollar));
    assertEquals("1" + group + "235\u00A0JPY",
        InvoiceRemittance.formatMoney(new BigDecimal("1234.5"), noSymbol));
    assertEquals(money("0", "00"), InvoiceRemittance.formatMoney(null, null));
  }

  @Test
  void remittanceStatusLabelWordsTheStatusAsTheRemittanceWindow() {
    // No request language in a unit test: the English catalog.
    assertEquals("Pending to send", InvoiceRemittance.remittanceStatusLabel("PR"));
    assertEquals("Sent to bank", InvoiceRemittance.remittanceStatusLabel("SB"));
    assertEquals("ZZ", InvoiceRemittance.remittanceStatusLabel("ZZ"));
    assertNull(InvoiceRemittance.remittanceStatusLabel(null));
  }

  /** {@code integer + decimal separator + fraction}, as {@code formatMoney} writes it here. */
  private static String money(String integer, String fraction) {
    return integer + NeoCurrencyFormatConfig.fromRuntime().getDecimalSeparator() + fraction;
  }

  @Test
  void installmentRefusalCountsTheDraftOwnLinkAsPayable() {
    FIN_PaymentSchedule schedule = schedule(2L,
        psd("60.00", payment("R1", REM_SENT)),
        psd("40.00", payment("DRAFT-1", "RPAP")));

    assertNull(InvoiceRemittance.installmentRefusal(schedule, new BigDecimal("40.00"), "DRAFT-1"));
    assertNotNull(InvoiceRemittance.installmentRefusal(schedule, new BigDecimal("40.00"), null));
  }

  @Test
  void installmentRefusalComparesAbsoluteValuesForNegativeInstallments() throws Exception {
    // A credit memo installment: amounts are negative, the funds may come either way.
    FIN_PaymentSchedule schedule = schedule(2L, psd("-60.00", payment("R1", REM_SENT)),
        psd("-40.00", null));
    remittanceLine("REM-1", "REM-0042");

    assertNull(InvoiceRemittance.installmentRefusal(schedule, new BigDecimal("-40.00"), null));
    assertNull(InvoiceRemittance.installmentRefusal(schedule, new BigDecimal("40.00"), null));
    NeoResponse refused =
        InvoiceRemittance.installmentRefusal(schedule, new BigDecimal("-40.01"), null);
    assertAmount("40.00", error(refused).get(InvoiceRemittance.KEY_PAYABLE_AMOUNT));
    assertAmount("60.00", error(refused).get(InvoiceRemittance.KEY_REMITTED_AMOUNT));
  }

  @Test
  void installmentRefusalFormatsThePayableAmountAtTheInvoiceCurrencyPrecision()
      throws Exception {
    FIN_PaymentSchedule jpy = schedule(0L, psd("600", payment("R1", REM_SENT)),
        psd("399.6", null));
    FIN_PaymentSchedule noPrecision = schedule(null, psd("60", payment("R1", REM_SENT)),
        psd("12.345", null));
    remittanceLine("REM-1", "REM-0042");

    String jpyMessage = error(InvoiceRemittance.installmentRefusal(jpy, new BigDecimal("1000"),
        null)).getString("message");
    String defaultMessage = error(InvoiceRemittance.installmentRefusal(noPrecision,
        new BigDecimal("100"), null)).getString("message");

    // 399.6 at precision 0 rounds HALF_UP to 400; no precision falls back to 2 decimals.
    assertTrue(jpyMessage.contains(" 400"), jpyMessage);
    assertFalse(jpyMessage.contains("399"), jpyMessage);
    assertTrue(defaultMessage.contains(money("12", "35")), defaultMessage);
  }

  @Test
  void installmentRefusalNamesThePaymentWhenNoRemittanceLinePointsAtIt() throws Exception {
    FIN_PaymentSchedule schedule = schedule(2L, psd("100.00", payment("R1", REM_SENT)));
    when(lineCriteria.uniqueResult()).thenReturn(null);

    JSONObject error = error(InvoiceRemittance.installmentRefusal(schedule, BigDecimal.ONE, null));

    assertTrue(error.isNull(InvoiceRemittance.KEY_REMITTANCE_ID));
    assertEquals("PAY-R1", error.getString(InvoiceRemittance.KEY_REMITTANCE_DOCUMENT_NO));
  }

  // ─── assertDetailPayable ───────────────────────────────────────────────────

  @Test
  void assertDetailPayableAcceptsAFreeOrNullDetail() {
    FIN_PaymentScheduleDetail free = psd("40.00", null);

    assertDoesNotThrow(() -> InvoiceRemittance.assertDetailPayable(null));
    assertDoesNotThrow(() -> InvoiceRemittance.assertDetailPayable(free));
  }

  @Test
  void assertDetailPayableRefusesADetailTakenByAnOrdinaryPayment() {
    FIN_Payment taker = payment("P1", "RPR");
    when(taker.getDocumentNo()).thenReturn("PAY-0007");
    FIN_PaymentScheduleDetail paid = psd("40.00", taker);
    schedule(2L, paid);

    MessageKeyedException thrown = assertThrows(MessageKeyedException.class,
        () -> InvoiceRemittance.assertDetailPayable(paid));

    assertFalse(thrown instanceof NeoRefusalException);
    assertEquals(InvoiceRemittance.MSG_INSTALLMENT_ALREADY_PAID, thrown.getMessageKey());
    assertTrue(thrown.getMessage().contains("PAY-0007"), thrown.getMessage());
  }

  @Test
  void assertDetailPayableRefusesARemittedDetailWithAKeyedMessage() throws Exception {
    FIN_PaymentScheduleDetail remitted = psd("60.00", payment("R1", REM_SENT));
    schedule(2L, remitted, psd("40.00", null));
    remittanceLine("REM-1", "REM-0042");

    NeoRefusalException thrown = assertThrows(NeoRefusalException.class,
        () -> InvoiceRemittance.assertDetailPayable(remitted));

    assertEquals(InvoiceRemittance.MSG_INVOICE_IN_REMITTANCE, thrown.getMessageKey());
    assertTrue(thrown.getMessage().contains("REM-0042"), thrown.getMessage());
    assertTrue(thrown.getMessage().contains(money("40", "00")), thrown.getMessage());
    // The same 422 answer as registerPayment, extra keys included.
    assertEquals(422, thrown.getResponse().getHttpStatus());
    assertEquals("REM-0042", thrown.getResponse().getBody().getJSONObject("error")
        .getString(InvoiceRemittance.KEY_REMITTANCE_DOCUMENT_NO));
  }

  // ─── paymentRefusal ────────────────────────────────────────────────────────

  /** A payment registered by hand has no remittance line: never refused, whatever its status. */
  @Test
  void paymentRefusalLetsAManualPaymentThrough() {
    when(lineCriteria.uniqueResult()).thenReturn(null);

    assertNull(InvoiceRemittance.paymentRefusal(null));
    for (String status : List.of("RPAP", "RPR", "PPM", "RDNC", "PWNC", "RPVOID", "REM_CANCEL")) {
      assertNull(InvoiceRemittance.paymentRefusal(payment("P1", status)), status);
    }
  }

  /** ETP-6247 CP-61: Classic refuses a payment with a remittance line at ANY status. */
  @Test
  void paymentRefusalRefusesACollectedOrReturnedPaymentOfARemittance() throws Exception {
    for (String[] c : new String[][] { { "RDNC", "CT" }, { "RDNC", "CP" }, { "RPR", "PT" },
        { "PWNC", "PP" }, { "RPVOID", "CP" }, { "REM_SENT", "SB" } }) {
      remittanceLine("REM-1", "1000056", c[1]);

      NeoResponse response = InvoiceRemittance.paymentRefusal(payment("P1", c[0]));

      assertNotNull(response, c[0]);
      assertEquals(422, response.getHttpStatus());
      JSONObject error = error(response);
      assertEquals(InvoiceRemittance.MSG_PAYMENT_IN_REMITTANCE,
          error.getJSONArray("messageKeys").getString(0));
      assertEquals("REM-1", error.getString(InvoiceRemittance.KEY_REMITTANCE_ID));
      assertEquals("1000056", error.getString(InvoiceRemittance.KEY_REMITTANCE_DOCUMENT_NO));
      assertEquals(c[1], error.getString(InvoiceRemittance.KEY_REMITTANCE_STATUS));
      String label = InvoiceRemittance.remittanceStatusLabel(c[1]);
      assertEquals(label, error.getString(InvoiceRemittance.KEY_REMITTANCE_STATUS_LABEL));
      assertTrue(error.getString("message").contains("1000056"), error.getString("message"));
      assertTrue(error.getString("message").contains(label), error.getString("message"));
    }
  }

  @Test
  void paymentRefusalRefusesARemittedPaymentNamingTheRemittance() throws Exception {
    remittanceLine("REM-1", "REM-0042");

    NeoResponse response = InvoiceRemittance.paymentRefusal(payment("R1", REM_SENT));

    assertEquals(422, response.getHttpStatus());
    JSONObject error = error(response);
    assertEquals(InvoiceRemittance.MSG_PAYMENT_IN_REMITTANCE,
        error.getJSONArray("messageKeys").getString(0));
    assertEquals("REM-1", error.getString(InvoiceRemittance.KEY_REMITTANCE_ID));
    assertEquals("REM-0042", error.getString(InvoiceRemittance.KEY_REMITTANCE_DOCUMENT_NO));
    assertFalse(error.has(InvoiceRemittance.KEY_PAYABLE_AMOUNT));
    assertFalse(error.has(InvoiceRemittance.KEY_REMITTED_AMOUNT));
    assertTrue(error.getString("message").contains("REM-0042"), error.getString("message"));
  }

  @Test
  void paymentRefusalFallsBackToThePaymentDocumentNo() throws Exception {
    when(lineCriteria.uniqueResult()).thenReturn(null);

    JSONObject error = error(InvoiceRemittance.paymentRefusal(payment("R1", REM_SENT)));

    assertTrue(error.isNull(InvoiceRemittance.KEY_REMITTANCE_ID));
    assertEquals("PAY-R1", error.getString(InvoiceRemittance.KEY_REMITTANCE_DOCUMENT_NO));
  }

  /** A REM_SENT payment with no line has no remittance status: no empty brackets, no label key. */
  @Test
  void paymentRefusalWithoutARemittanceStatusShowsThePaymentStatusAndNoLabel() throws Exception {
    when(lineCriteria.uniqueResult()).thenReturn(null);

    JSONObject error = error(InvoiceRemittance.paymentRefusal(payment("R1", REM_SENT)));

    assertFalse(error.getString("message").contains("()"), error.getString("message"));
    assertTrue(error.getString("message").contains(REM_SENT), error.getString("message"));
    assertFalse(error.has(InvoiceRemittance.KEY_REMITTANCE_STATUS));
    assertFalse(error.has(InvoiceRemittance.KEY_REMITTANCE_STATUS_LABEL));
  }

  /**
   * The remittance fields are read in admin mode, so a role with only derived read access on
   * REM_Remittance gets the 422, not an OBSecurityException turned into a 500 (restored on exit).
   */
  @Test
  void paymentRefusalReadsTheRemittanceInAdminModeAndRestoresIt() {
    remittanceLine("REM-1", "1000056", "CP");

    assertNotNull(InvoiceRemittance.paymentRefusal(payment("P1", "RDNC")));

    contextStatic.verify(() -> OBContext.setAdminMode(true), org.mockito.Mockito.atLeastOnce());
    contextStatic.verify(OBContext::restorePreviousMode, org.mockito.Mockito.atLeastOnce());
  }

  /** Admin mode is restored on the pass-through path too. */
  @Test
  void paymentRefusalRestoresAdminModeWhenItLetsThePaymentThrough() {
    when(lineCriteria.uniqueResult()).thenReturn(null);

    assertNull(InvoiceRemittance.paymentRefusal(payment("P1", "RPR")));

    contextStatic.verify(() -> OBContext.setAdminMode(true), org.mockito.Mockito.atLeastOnce());
    contextStatic.verify(OBContext::restorePreviousMode, org.mockito.Mockito.atLeastOnce());
  }

  // ─── paymentRemovalRefusal ─────────────────────────────────────────────────

  /** A lookup criteria of its own, so a test can tell which of the two lookups did what. */
  @SuppressWarnings("unchecked")
  private static OBCriteria<RemittanceLine> lookup(RemittanceLine result) {
    OBCriteria<RemittanceLine> criteria = mock(OBCriteria.class);
    when(criteria.add(any(Criterion.class))).thenReturn(criteria);
    when(criteria.createAlias(anyString(), anyString())).thenReturn(criteria);
    when(criteria.uniqueResult()).thenReturn(result);
    return criteria;
  }

  private static RemittanceLine lineOf(String remittanceId, String documentNo) {
    Remittance remittance = mock(Remittance.class);
    when(remittance.getId()).thenReturn(remittanceId);
    when(remittance.getDocumentNo()).thenReturn(documentNo);
    RemittanceLine line = mock(RemittanceLine.class);
    when(line.getRemittance()).thenReturn(remittance);
    return line;
  }

  /** The first createCriteria is the by-payment lookup, the second the by-detail one. */
  private void lookups(OBCriteria<RemittanceLine> byPayment, OBCriteria<RemittanceLine> byDetail) {
    when(dal.createCriteria(RemittanceLine.class)).thenReturn(byPayment, byDetail);
  }

  @Test
  void paymentRemovalRefusalKeepsTheRemittedRefusal() throws Exception {
    remittanceLine("REM-1", "REM-0042");

    NeoResponse response = InvoiceRemittance.paymentRemovalRefusal(payment("R1", REM_SENT));

    assertEquals(422, response.getHttpStatus());
    JSONObject error = error(response);
    assertEquals(InvoiceRemittance.MSG_PAYMENT_IN_REMITTANCE,
        error.getJSONArray("messageKeys").getString(0));
    assertEquals("REM-0042", error.getString(InvoiceRemittance.KEY_REMITTANCE_DOCUMENT_NO));
  }

  @Test
  void paymentRemovalRefusalRefusesAPaymentCreatedByARemittance() throws Exception {
    OBCriteria<RemittanceLine> byPayment = lookup(lineOf("REM-1", "REM-0042"));
    OBCriteria<RemittanceLine> byDetail = lookup(null);
    lookups(byPayment, byDetail);

    NeoResponse response = InvoiceRemittance.paymentRemovalRefusal(payment("P1", "RPR"));

    assertEquals(422, response.getHttpStatus());
    JSONObject error = error(response);
    assertEquals("REM-1", error.getString(InvoiceRemittance.KEY_REMITTANCE_ID));
    assertEquals("REM-0042", error.getString(InvoiceRemittance.KEY_REMITTANCE_DOCUMENT_NO));
    verify(byPayment, never()).createAlias(anyString(), anyString());
    verify(byDetail, never()).uniqueResult();
  }

  @Test
  void paymentRemovalRefusalRefusesAPaymentWhoseDetailIsInARemittanceLine() throws Exception {
    OBCriteria<RemittanceLine> byPayment = lookup(null);
    OBCriteria<RemittanceLine> byDetail = lookup(lineOf("REM-2", "REM-0043"));
    lookups(byPayment, byDetail);

    NeoResponse response = InvoiceRemittance.paymentRemovalRefusal(payment("P1", "RPAP"));

    assertEquals(422, response.getHttpStatus());
    JSONObject error = error(response);
    assertEquals(InvoiceRemittance.MSG_PAYMENT_IN_REMITTANCE,
        error.getJSONArray("messageKeys").getString(0));
    assertEquals("REM-2", error.getString(InvoiceRemittance.KEY_REMITTANCE_ID));
    assertEquals("REM-0043", error.getString(InvoiceRemittance.KEY_REMITTANCE_DOCUMENT_NO));
    verify(byDetail).createAlias(RemittanceLine.PROPERTY_PAYMENTSCHEDULEDETAIL, "psd");
    verify(byDetail).createAlias("psd." + FIN_PaymentScheduleDetail.PROPERTY_PAYMENTDETAILS, "pd");
    verify(byPayment, never()).createAlias(anyString(), anyString());
  }

  @Test
  void paymentRemovalRefusalLetsAnUnreferencedPaymentThrough() {
    lookups(lookup(null), lookup(null));

    assertNull(InvoiceRemittance.paymentRemovalRefusal(payment("P1", "RPAP")));
  }

  @Test
  void paymentRemovalRefusalTreatsALineWithoutRemittanceAsUnreferenced() {
    RemittanceLine orphan = mock(RemittanceLine.class);
    lookups(lookup(orphan), lookup(orphan));

    assertNull(InvoiceRemittance.paymentRemovalRefusal(payment("P1", "RPAP")));
  }

  @Test
  void paymentRemovalRefusalIsNullSafeAndDoesNotQuery() {
    assertNull(InvoiceRemittance.paymentRemovalRefusal(null));
    assertNull(InvoiceRemittance.paymentRemovalRefusal(payment(null, "RPAP")));
    assertNull(InvoiceRemittance.remittanceReferencingDetailsOf(null));
    assertNull(InvoiceRemittance.remittanceReferencingDetailsOf(payment(null, "RPAP")));
    verify(dal, never()).createCriteria(RemittanceLine.class);
  }

  @Test
  void remittanceReferencingDetailsOfReturnsTheLineRemittance() {
    OBCriteria<RemittanceLine> byDetail = lookup(lineOf("REM-2", "REM-0043"));
    when(dal.createCriteria(RemittanceLine.class)).thenReturn(byDetail);

    Remittance remittance = InvoiceRemittance.remittanceReferencingDetailsOf(payment("P1", "RPAP"));

    assertEquals("REM-2", remittance.getId());
    verify(byDetail).setMaxResults(1);
  }
}
