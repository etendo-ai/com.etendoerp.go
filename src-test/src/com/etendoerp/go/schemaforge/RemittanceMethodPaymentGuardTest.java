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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.util.Set;

import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.openbravo.base.exception.OBException;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.financialmgmt.payment.FIN_Payment;
import org.openbravo.model.financialmgmt.payment.FIN_PaymentMethod;

/**
 * The refusal of a receipt/payment registered or confirmed by hand with a remittance payment
 * method (ETP-6247, CP-54). The call sites (invoice dialog, payment window "add payment", payment
 * confirm) are covered in their own suites; this pins the predicate and the answer.
 *
 * @covers com.etendoerp.go.schemaforge.RemittanceMethodPaymentGuard
 */
class RemittanceMethodPaymentGuardTest {

  private MockedStatic<OBDal> obDalMock;
  private OBDal dal;

  @BeforeEach
  void setUp() {
    dal = mock(OBDal.class);
    obDalMock = mockStatic(OBDal.class);
    obDalMock.when(OBDal::getInstance).thenReturn(dal);
    RemittanceMethodTestSupport.stub(dal, Set.of("pm-sepa"));
  }

  @AfterEach
  void tearDown() {
    obDalMock.close();
  }

  private static FIN_PaymentMethod method(String id, boolean returnMethod) {
    FIN_PaymentMethod method = mock(FIN_PaymentMethod.class);
    when(method.getId()).thenReturn(id);
    when(method.isEtarIsreturn()).thenReturn(returnMethod);
    return method;
  }

  private static String key(NeoResponse response) throws Exception {
    JSONObject error = response.getBody().getJSONObject("error");
    return error.getJSONArray("messageKeys").getString(0);
  }

  @Test
  @DisplayName("checkResolved throws when no payment method was resolved")
  void checkResolvedThrowsOnNullMethod() {
    OBException ex = assertThrows(OBException.class,
        () -> RemittanceMethodPaymentGuard.checkResolved(null, true));

    assertEquals("No payment method configured for this financial account.", ex.getMessage());
  }

  @Test
  @DisplayName("checkResolved delegates to check and lets a non-remittance method through")
  void checkResolvedDelegatesForNonRemittanceMethod() {
    assertNull(RemittanceMethodPaymentGuard.checkResolved(method("pm-other", false), true));
  }

  @Test
  @DisplayName("A remittance method on a receipt is refused with 422 and the receipt key")
  void remittanceMethodReceiptIsRefused() throws Exception {
    NeoResponse response = RemittanceMethodPaymentGuard.check(method("pm-sepa", false), true);

    assertEquals(422, response.getHttpStatus());
    assertEquals("ETGO_ReceiptRemittanceMethodManual", key(response));
  }

  @Test
  @DisplayName("A remittance method on a payment is refused with 422 and the payment key")
  void remittanceMethodPaymentIsRefused() throws Exception {
    NeoResponse response = RemittanceMethodPaymentGuard.check(method("pm-sepa", false), false);

    assertEquals(422, response.getHttpStatus());
    assertEquals("ETGO_PaymentRemittanceMethodManual", key(response));
  }

  @Test
  @DisplayName("The remittance return method is refused whatever the remittance lookup says")
  void returnMethodIsRefused() throws Exception {
    NeoResponse response = RemittanceMethodPaymentGuard.check(method("pm-return", true), true);

    assertEquals(422, response.getHttpStatus());
    assertEquals("ETGO_ReceiptRemittanceMethodManual", key(response));
  }

  @Test
  @DisplayName("A plain method, or no method at all, proceeds")
  void plainOrMissingMethodProceeds() {
    assertNull(RemittanceMethodPaymentGuard.check(method("pm-cash", false), true));
    assertNull(RemittanceMethodPaymentGuard.check((FIN_PaymentMethod) null, true));
    assertNull(RemittanceMethodPaymentGuard.check((FIN_Payment) null));
  }

  @Test
  @DisplayName("For an existing payment the direction comes from the payment itself")
  void paymentOverloadReadsMethodAndDirection() throws Exception {
    FIN_Payment payment = mock(FIN_Payment.class);
    FIN_PaymentMethod sepa = method("pm-sepa", false);
    FIN_PaymentMethod cash = method("pm-cash", false);
    when(payment.getPaymentMethod()).thenReturn(sepa);
    when(payment.isReceipt()).thenReturn(false);

    assertEquals("ETGO_PaymentRemittanceMethodManual",
        key(RemittanceMethodPaymentGuard.check(payment)));

    when(payment.getPaymentMethod()).thenReturn(cash);
    assertNull(RemittanceMethodPaymentGuard.check(payment));
  }
}
