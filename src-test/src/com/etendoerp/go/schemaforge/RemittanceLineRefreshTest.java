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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.common.invoice.Invoice;
import org.openbravo.model.financialmgmt.payment.FIN_PaymentSchedule;
import org.openbravo.model.financialmgmt.payment.FIN_PaymentScheduleDetail;
import org.openbravo.module.remittance.Remittance;
import org.openbravo.module.remittance.RemittanceLine;

import com.etendoerp.go.schemaforge.RemittanceDueItems.Criteria;
import com.etendoerp.go.schemaforge.RemittanceDueItems.IncludedDue;
import com.etendoerp.go.schemaforge.util.NeoActionContract;
import com.etendoerp.go.schemaforge.util.NeoLanguage;

/**
 * Unit tests for {@link RemittanceLineRefresh}, «Actualizar línea» (ETP-6516): a payment registered
 * on the invoice after its line was added splits the due's detail, so the line points to a paid
 * detail while part of the due is free. The action replaces the due's lines by one selection of the
 * free part, with the amount they had capped at it. The DAL, the candidate query and Classic's
 * selection handler are mocked; what is pinned is the decision (what is deleted, which amount and
 * outstanding are sent to Classic, which refusal answers) and that a failure rolls back.
 *
 * <p>A class of its own: {@code RemittanceLineRefresh} is a new production class;
 * {@code RemittanceHeaderHandlerTest} pins only how the header routes the action to it.
 *
 * @covers com.etendoerp.go.schemaforge.RemittanceLineRefresh
 */
class RemittanceLineRefreshTest {

  private static final String REM_ID = "REM-1";
  private static final String LINE_ID = "LINE-1";
  private static final String DUE_ID = "DUE-1";

  private MockedStatic<OBDal> dalStatic;
  private MockedStatic<NeoLanguage> language;
  private MockedStatic<Criteria> criteriaStatic;
  private MockedStatic<RemittanceDueItems> dueItems;
  private MockedStatic<RemittanceDueSelection> selection;
  private MockedStatic<RemittanceTakenDetailsGuard> guard;
  private OBDal dal;

  private Remittance remittance;
  private RemittanceLine line;
  private FIN_PaymentSchedule due;
  private final Map<String, BigDecimal> outstanding = new HashMap<>();
  private IncludedDue included;
  private NeoResponse classicAnswer = NeoResponse.ok(new JSONObject());
  private JSONObject classicParams;

  @BeforeEach
  void setUp() {
    language = mockStatic(NeoLanguage.class);
    language.when(NeoLanguage::requestCode).thenReturn("en_US");
    dal = mock(OBDal.class);
    dalStatic = mockStatic(OBDal.class);
    dalStatic.when(OBDal::getInstance).thenReturn(dal);

    remittance = mock(Remittance.class);
    when(remittance.getId()).thenReturn(REM_ID);
    Invoice invoice = mock(Invoice.class);
    when(invoice.getDocumentNo()).thenReturn("FV1000103");
    due = mock(FIN_PaymentSchedule.class);
    when(due.getId()).thenReturn(DUE_ID);
    when(due.getInvoice()).thenReturn(invoice);
    FIN_PaymentScheduleDetail paid = mock(FIN_PaymentScheduleDetail.class);
    when(paid.getInvoicePaymentSchedule()).thenReturn(due);
    line = mock(RemittanceLine.class);
    when(line.getId()).thenReturn(LINE_ID);
    when(line.getRemittance()).thenReturn(remittance);
    when(line.getPaymentScheduleDetail()).thenReturn(paid);
    when(line.getAmount()).thenReturn(new BigDecimal("14.52"));
    when(dal.get(RemittanceLine.class, LINE_ID)).thenReturn(line);

    outstanding.put(DUE_ID, new BigDecimal("9.52"));
    included = new IncludedDue();
    included.lineIds.add(LINE_ID);
    included.amount = new BigDecimal("14.52");

    criteriaStatic = mockStatic(Criteria.class);
    criteriaStatic.when(() -> Criteria.of(remittance)).thenReturn(mock(Criteria.class));
    dueItems = mockStatic(RemittanceDueItems.class);
    dueItems.when(() -> RemittanceDueItems.outstandingOf(any(), anySet()))
        .thenAnswer(inv -> outstanding);
    dueItems.when(() -> RemittanceDueItems.includedDues(remittance))
        .thenAnswer(inv -> Map.of(DUE_ID, included));
    selection = mockStatic(RemittanceDueSelection.class, Mockito.CALLS_REAL_METHODS);
    selection.when(() -> RemittanceDueSelection.run(any())).thenAnswer(inv -> {
      classicParams = inv.getArgument(0);
      return classicAnswer;
    });
    guard = mockStatic(RemittanceTakenDetailsGuard.class);
  }

  @AfterEach
  void tearDown() {
    guard.close();
    selection.close();
    dueItems.close();
    criteriaStatic.close();
    dalStatic.close();
    language.close();
    Mockito.framework().clearInlineMocks();
  }

  // ---------------------------------------------------------------- contract

  @Test
  void theActionIsDeclaredAsAWriteWithARequiredLineId() {
    Map<String, NeoActionContract> contracts = new HashMap<>();
    RemittanceLineRefresh.addContract(contracts);

    NeoActionContract contract = contracts.get("refreshLine");
    assertTrue(contract.isMutating());
    assertEquals(List.of("lineId"),
        contract.getParams().stream().map(NeoActionContract.Param::getName).toList());
    assertTrue(RemittanceLineRefresh.serves("refreshLine"));
    assertFalse(RemittanceLineRefresh.serves("syncDueItems"));
    assertFalse(RemittanceLineRefresh.serves(null));
  }

  // ---------------------------------------------------------------- the re-link

  /** The reproduced bug: 14.52 on the line, 5.00 paid, 9.52 free: the line takes the 9.52. */
  @Test
  void theLineIsReplacedByTheFreePartOfTheDueWhenItsAmountIsMoreThanFree() throws Exception {
    NeoResponse response = RemittanceLineRefresh.refresh(remittance, params(LINE_ID));

    assertEquals(200, response.getHttpStatus());
    assertTrue(response.getBody().getBoolean("refreshed"));
    assertEquals(0, new BigDecimal("9.52").compareTo(
        new BigDecimal(response.getBody().get("amount").toString())));
    dueItems.verify(() -> RemittanceDueItems.deleteLines(remittance, List.of(LINE_ID)));
    JSONObject row = selectionRow();
    assertEquals(DUE_ID, row.getString("paymentScheduleID"));
    assertEquals("9.52", row.getString("realpayment"));
    assertEquals("9.52", row.getString("outstandingamount"));
    assertEquals(REM_ID, classicParams.getString("inpRecordId"));
  }

  /** A part already smaller than the free amount is kept as it was. */
  @Test
  void aSmallerAmountIsKeptAndTheOutstandingSentIsTheFreePart() throws Exception {
    included.amount = new BigDecimal("5.00");

    NeoResponse response = RemittanceLineRefresh.refresh(remittance, params(LINE_ID));

    assertEquals(200, response.getHttpStatus());
    assertEquals("5.00", selectionRow().getString("realpayment"));
    assertEquals("9.52", selectionRow().getString("outstandingamount"));
  }

  /** Every line the due has in the remittance goes, and their sum is what is capped. */
  @Test
  void everyLineOfTheDueIsReplacedAndTheirSumIsCapped() throws Exception {
    included.lineIds.add("LINE-2");
    included.amount = new BigDecimal("7.00");

    RemittanceLineRefresh.refresh(remittance, params(LINE_ID));

    dueItems.verify(() -> RemittanceDueItems.deleteLines(remittance, List.of(LINE_ID, "LINE-2")));
    assertEquals("7.00", selectionRow().getString("realpayment"));
  }

  @Test
  void cappedAmountKeepsTheSignAndFallsBackToTheFreePartForAnUnusableAmount() {
    BigDecimal free = new BigDecimal("9.52");
    assertEquals(new BigDecimal("5"), RemittanceLineRefresh.cappedAmount(new BigDecimal("5"), free));
    assertEquals(free, RemittanceLineRefresh.cappedAmount(new BigDecimal("14.52"), free));
    assertEquals(free, RemittanceLineRefresh.cappedAmount(null, free));
    assertEquals(free, RemittanceLineRefresh.cappedAmount(BigDecimal.ZERO, free));
    assertEquals(free, RemittanceLineRefresh.cappedAmount(new BigDecimal("-5"), free));
    BigDecimal credit = new BigDecimal("-9.52");
    assertEquals(new BigDecimal("-5"), RemittanceLineRefresh.cappedAmount(new BigDecimal("-5"), credit));
    assertEquals(credit, RemittanceLineRefresh.cappedAmount(new BigDecimal("-14.52"), credit));
  }

  // ---------------------------------------------------------------- refusals

  @Test
  void aMissingOrForeignLineIsRefused422AndNothingIsWritten() throws Exception {
    for (String lineId : new String[] { null, "", "  ", "UNKNOWN" }) {
      assertRefused(RemittanceLineRefresh.refresh(remittance, params(lineId)),
          RemittanceLineRefresh.MSG_NOT_FOUND);
    }
    Remittance other = mock(Remittance.class);
    when(other.getId()).thenReturn("REM-OTHER");
    when(line.getRemittance()).thenReturn(other);
    assertRefused(RemittanceLineRefresh.refresh(remittance, params(LINE_ID)),
        RemittanceLineRefresh.MSG_NOT_FOUND);
    dueItems.verify(() -> RemittanceDueItems.deleteLines(any(), anyList()), Mockito.never());
    selection.verify(() -> RemittanceDueSelection.run(any()), Mockito.never());
  }

  @Test
  void aLineWithoutAnInvoiceDueIsRefused422() throws Exception {
    when(line.getPaymentScheduleDetail()).thenReturn(null);

    assertRefused(RemittanceLineRefresh.refresh(remittance, params(LINE_ID)),
        RemittanceLineRefresh.MSG_NO_DUE);
  }

  @Test
  void nothingFreeInTheDueIsRefused422WithTheInvoiceAndNothingIsDeleted() throws Exception {
    for (BigDecimal free : new BigDecimal[] { null, BigDecimal.ZERO }) {
      outstanding.clear();
      if (free != null) {
        outstanding.put(DUE_ID, free);
      }

      NeoResponse response = RemittanceLineRefresh.refresh(remittance, params(LINE_ID));

      assertRefused(response, RemittanceLineRefresh.MSG_NOTHING_FREE);
      assertTrue(response.getBody().getJSONObject("error").getString("message")
          .contains("FV1000103"));
    }
    dueItems.verify(() -> RemittanceDueItems.deleteLines(any(), anyList()), Mockito.never());
  }

  @Test
  void aRemittanceWithoutTypeAccountOrDateIsRefused422() throws Exception {
    criteriaStatic.when(() -> Criteria.of(remittance)).thenReturn(null);

    assertRefused(RemittanceLineRefresh.refresh(remittance, params(LINE_ID)),
        RemittanceDueItems.MSG_TYPE_OR_ACCOUNT_MISSING);
  }

  @Test
  void aRefusalByRemRollsBackAndAnswers422WithItsText() throws Exception {
    classicAnswer = NeoResponse.ok(new JSONObject().put("responseActions", new JSONArray()
        .put(new JSONObject().put("showMsgInView",
            new JSONObject().put("msgType", "error").put("msgText", "Out of range")))));

    NeoResponse response = RemittanceLineRefresh.refresh(remittance, params(LINE_ID));

    assertRefused(response, RemittanceDueItems.MSG_SELECTION_FAILED);
    dueItems.verify(RemittanceDueItems::rollback);
    guard.verify(() -> RemittanceTakenDetailsGuard.refuse(any()), Mockito.never());
  }

  @Test
  void aLineThatStillPointsToATakenDetailAnswersTheGuardsRefusal() throws Exception {
    NeoResponse taken = NeoMessageText.error(422, RemittanceTakenDetailsGuard.MSG_DETAIL_TAKEN,
        "FV1000103");
    guard.when(() -> RemittanceTakenDetailsGuard.refuse(remittance)).thenReturn(taken);

    assertSame(taken, RemittanceLineRefresh.refresh(remittance, params(LINE_ID)));
  }

  // ---------------------------------------------------------------- helpers

  private JSONObject selectionRow() throws Exception {
    return classicParams.getJSONObject("pending payments").getJSONArray("_selection")
        .getJSONObject(0);
  }

  private static JSONObject params(String lineId) throws Exception {
    JSONObject params = new JSONObject();
    if (lineId != null) {
      params.put("lineId", lineId);
    }
    return params;
  }

  private static void assertRefused(NeoResponse response, String messageKey) throws Exception {
    assertEquals(422, response.getHttpStatus());
    assertEquals(messageKey, response.getBody().getJSONObject("error")
        .getJSONArray("messageKeys").getString(0));
  }
}
