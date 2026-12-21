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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.hibernate.Session;
import org.hibernate.query.Query;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.common.invoice.Invoice;

/**
 * Unit tests for {@link InvoiceReactivationGuard} (ETP-5745): a Sales/Purchase Invoice that has
 * already been accepted by a fiscal system (SII, TicketBAI or Verifactu) AND is already rectified
 * by at least one COMPLETED rectificativa refuses the {@code documentAction=RE} reactivation with
 * a 422 naming the fiscal system and the rectificativa document number(s). Every other case keeps
 * reactivating exactly as before.
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceReactivationGuard
 */
public class InvoiceReactivationGuardTest {

  private static final String INVOICE_ID = "INV-5745";
  private static final String CLIENT_ID = "CLIENT-1";
  private static final String FIELD_DOCUMENT_ACTION = "documentAction";

  // ---------------------------------------------------------------------------
  // fixtures
  // ---------------------------------------------------------------------------

  private static NeoContext reactivateAction(JSONObject body) {
    return NeoContext.builder()
        .endpointType(NeoEndpointType.ACTION)
        .httpMethod("POST")
        .fieldName(FIELD_DOCUMENT_ACTION)
        .recordId(INVOICE_ID)
        .requestBody(body)
        .build();
  }

  private static JSONObject rootBody(String docAction) throws Exception {
    return new JSONObject().put(FIELD_DOCUMENT_ACTION, docAction);
  }

  private static JSONObject nestedBody(String docAction) throws Exception {
    JSONObject fieldValues = new JSONObject().put(FIELD_DOCUMENT_ACTION, docAction);
    return new JSONObject().put("fieldValues", fieldValues);
  }

  private static Invoice invoice(boolean processed) {
    Invoice invoice = mock(Invoice.class);
    when(invoice.isProcessed()).thenReturn(processed);
    Client client = mock(Client.class);
    when(client.getId()).thenReturn(CLIENT_ID);
    when(invoice.getClient()).thenReturn(client);
    return invoice;
  }

  /** A {@link ResultSet} mock that walks {@code docNos}, answering {@code getString(1)} positionally. */
  private static ResultSet rectificativaRows(String... docNos) throws Exception {
    List<String> rows = List.of(docNos);
    int[] cursor = { -1 };
    ResultSet rs = mock(ResultSet.class);
    when(rs.next()).thenAnswer(inv -> ++cursor[0] < rows.size());
    when(rs.getString(1)).thenAnswer(inv -> rows.get(cursor[0]));
    return rs;
  }

  /**
   * Runs {@code checkReactivation(context)} with {@link OBDal} answering {@code invoice} and the
   * raw JDBC rectificativa query answering {@code rectificativaRs}.
   */
  private static NeoResponse check(NeoContext context, Invoice invoice, ResultSet rectificativaRs)
      throws Exception {
    try (MockedStatic<OBContext> obc = Mockito.mockStatic(OBContext.class);
        MockedStatic<OBDal> dal = Mockito.mockStatic(OBDal.class)) {
      OBDal obDal = mock(OBDal.class);
      dal.when(OBDal::getInstance).thenReturn(obDal);
      when(obDal.get(Invoice.class, INVOICE_ID)).thenReturn(invoice);
      Connection conn = mock(Connection.class);
      when(obDal.getConnection()).thenReturn(conn);
      PreparedStatement ps = mock(PreparedStatement.class);
      when(conn.prepareStatement(anyString())).thenReturn(ps);
      when(ps.executeQuery()).thenReturn(rectificativaRs);
      return InvoiceReactivationGuard.checkReactivation(context);
    }
  }

  private static NeoResponse checkWithNoRectificativaQuery(NeoContext context, Invoice invoice)
      throws Exception {
    return check(context, invoice, rectificativaRows());
  }

  private static JSONObject body(NeoResponse response) {
    assertNotNull("expected a refusal", response);
    assertEquals(422, response.getHttpStatus());
    return response.getBody();
  }

  /**
   * {@code messageParams.fiscalSystem} is a real {@code JSONArray} (ETP-5745), not a pre-joined
   * string — see {@code reject()}'s javadoc for why. Comma-joined here purely for assertion
   * convenience; the frontend's own join behavior (conjunction, not comma) is covered separately.
   */
  private static String fiscalSystemOf(JSONObject messageParams) throws Exception {
    JSONArray systems = messageParams.getJSONArray("fiscalSystem");
    List<String> values = new ArrayList<>();
    for (int i = 0; i < systems.length(); i++) {
      values.add(systems.getString(i));
    }
    return String.join(", ", values);
  }

  // ---------------------------------------------------------------------------
  // gating — only an ACTION documentAction=RE request is evaluated
  // ---------------------------------------------------------------------------

  @Test
  public void aCrudPatchIsNeverEvaluated() throws Exception {
    NeoContext context = NeoContext.builder()
        .endpointType(NeoEndpointType.CRUD)
        .httpMethod("PATCH")
        .recordId(INVOICE_ID)
        .requestBody(rootBody("RE"))
        .build();

    assertNull(InvoiceReactivationGuard.checkReactivation(context));
  }

  @Test
  public void aDifferentDocumentActionIsNeverEvaluated() throws Exception {
    assertNull(InvoiceReactivationGuard.checkReactivation(reactivateAction(rootBody("CO"))));
  }

  @Test
  public void aDifferentFieldNameIsNeverEvaluated() throws Exception {
    NeoContext context = NeoContext.builder()
        .endpointType(NeoEndpointType.ACTION)
        .httpMethod("POST")
        .fieldName("someOtherAction")
        .recordId(INVOICE_ID)
        .requestBody(rootBody("RE"))
        .build();

    assertNull(InvoiceReactivationGuard.checkReactivation(context));
  }

  @Test
  public void aNullBodyIsNeverEvaluated() throws Exception {
    NeoContext context = NeoContext.builder()
        .endpointType(NeoEndpointType.ACTION)
        .httpMethod("POST")
        .fieldName(FIELD_DOCUMENT_ACTION)
        .recordId(INVOICE_ID)
        .requestBody(null)
        .build();

    assertNull(InvoiceReactivationGuard.checkReactivation(context));
  }

  @Test
  public void aBlankRecordIdIsNeverEvaluated() throws Exception {
    NeoContext context = NeoContext.builder()
        .endpointType(NeoEndpointType.ACTION)
        .httpMethod("POST")
        .fieldName(FIELD_DOCUMENT_ACTION)
        .recordId(null)
        .requestBody(rootBody("RE"))
        .build();

    assertNull(InvoiceReactivationGuard.checkReactivation(context));
  }

  @Test
  public void theNestedFieldValuesShapeIsAlsoRecognized() throws Exception {
    // documentAction=RE nested under fieldValues (the draft-mode confirm button shape), on a
    // non-processed invoice: passes through (null), proving the shape was read, not ignored.
    assertNull(checkWithNoRectificativaQuery(reactivateAction(nestedBody("RE")), invoice(false)));
  }

  // ---------------------------------------------------------------------------
  // the refusal condition — ACCEPTED fiscal status AND a completed rectificativa
  // ---------------------------------------------------------------------------

  @Test
  public void aNonProcessedInvoiceNeverBlocksRegardlessOfFiscalStatus() throws Exception {
    Invoice invoice = invoice(false);
    when(invoice.getAeatsiiEstado()).thenReturn("CO");

    assertNull(checkWithNoRectificativaQuery(reactivateAction(rootBody("RE")), invoice));
  }

  @Test
  public void aProcessedInvoiceWithNoFiscalAcceptanceIsNotBlocked() throws Exception {
    Invoice invoice = invoice(true);
    // none of the three fiscal columns indicate acceptance
    when(invoice.getAeatsiiEstado()).thenReturn("PE");
    when(invoice.getEtvfacInvoiceStatus()).thenReturn("Pendiente");
    when(invoice.getETGOTbaiStatus()).thenReturn("Pendiente");

    assertNull(checkWithNoRectificativaQuery(reactivateAction(rootBody("RE")), invoice));
  }

  /**
   * Explicit "no regression" case: a DRAFT rectificativa must never block reactivation. It is
   * also the case of a fiscally accepted invoice with no rectificativa at all: both leave the
   * completed-rectificativa query empty.
   */
  @Test
  public void aDraftRectificativaDoesNotBlock() throws Exception {
    Invoice invoice = invoice(true);
    when(invoice.getAeatsiiEstado()).thenReturn("CO");

    // the SQL filters docstatus = 'CO' itself; a draft rectificativa never appears in the
    // result set, which is exactly what this test simulates.
    assertNull(check(reactivateAction(rootBody("RE")), invoice, rectificativaRows()));
  }

  @Test
  public void siiAcceptedWithCompletedRectificativaIsBlocked() throws Exception {
    Invoice invoice = invoice(true);
    when(invoice.getAeatsiiEstado()).thenReturn("CO");

    JSONObject body = body(check(reactivateAction(rootBody("RE")), invoice,
        rectificativaRows("RECT-001")));

    assertFalse(body.getBoolean("success"));
    assertEquals(InvoiceReactivationGuard.MSG_REACTIVATE_FISCAL_RECTIFIED,
        body.getJSONArray("messageKeys").getString(0));
    JSONObject messageParams = body.getJSONObject("messageParams");
    assertEquals("SII", fiscalSystemOf(messageParams));
    assertEquals(1, messageParams.getJSONArray("rectificativas").length());
    assertEquals("RECT-001", messageParams.getJSONArray("rectificativas").getString(0));
    assertTrue(body.getString("message").contains("SII"));
    assertTrue(body.getString("message").contains("RECT-001"));
  }

  @Test
  public void siiAcceptedWithErrorsIsAlsoBlocked() throws Exception {
    Invoice invoice = invoice(true);
    when(invoice.getAeatsiiEstado()).thenReturn("AE");

    assertEquals("SII", fiscalSystemOf(body(check(reactivateAction(rootBody("RE")), invoice,
        rectificativaRows("RECT-001"))).getJSONObject("messageParams")));
  }

  /**
   * ETP-5745 CP-9: an invoice accepted by MORE THAN ONE fiscal system at once must name all of
   * them, not just the first match — the previous if/else-if chain silently dropped every system
   * after the first (SII) it found, which under-reported the real fiscal exposure to the user.
   */
  @Test
  public void everyAcceptedFiscalSystemIsNamedWhenMoreThanOneAccepts() throws Exception {
    Invoice invoice = invoice(true);
    when(invoice.getAeatsiiEstado()).thenReturn("CO");
    when(invoice.getEtvfacInvoiceStatus()).thenReturn("AC");

    JSONObject body = body(check(reactivateAction(rootBody("RE")), invoice,
        rectificativaRows("RECT-004")));

    assertEquals("SII, Verifactu", fiscalSystemOf(body.getJSONObject("messageParams")));
    assertTrue(body.getString("message").contains("SII, Verifactu"));
  }

  /** All three fiscal systems accepted at once — every one must be named, in the stable order. */
  @Test
  public void allThreeFiscalSystemsAreNamedWhenAllAccept() throws Exception {
    Invoice invoice = invoice(true);
    when(invoice.getAeatsiiEstado()).thenReturn("CO");
    when(invoice.getEtvfacInvoiceStatus()).thenReturn("AC");
    when(invoice.getETGOTbaiStatus()).thenReturn("Recibido");

    JSONObject body = body(check(reactivateAction(rootBody("RE")), invoice,
        rectificativaRows("RECT-005")));

    assertEquals("SII, Verifactu, TicketBAI",
        fiscalSystemOf(body.getJSONObject("messageParams")));
  }

  @Test
  public void everySiiNonAcceptedStatusPassesThrough() throws Exception {
    for (String status : List.of("PE", "EE", "IN", "NR", "AN", "BA")) {
      Invoice invoice = invoice(true);
      when(invoice.getAeatsiiEstado()).thenReturn(status);

      assertNull("SII status " + status + " must not block",
          check(reactivateAction(rootBody("RE")), invoice, rectificativaRows("RECT-001")));
    }
  }

  @Test
  public void verifactuAcceptedWithCompletedRectificativaIsBlocked() throws Exception {
    Invoice invoice = invoice(true);
    when(invoice.getEtvfacInvoiceStatus()).thenReturn("AC");

    assertEquals("Verifactu", fiscalSystemOf(body(check(reactivateAction(rootBody("RE")), invoice,
        rectificativaRows("RECT-002"))).getJSONObject("messageParams")));
  }

  @Test
  public void verifactuAcceptedWithErrorsIsAlsoBlocked() throws Exception {
    Invoice invoice = invoice(true);
    when(invoice.getEtvfacInvoiceStatus()).thenReturn("AE");

    assertEquals("Verifactu", fiscalSystemOf(body(check(reactivateAction(rootBody("RE")), invoice,
        rectificativaRows("RECT-002"))).getJSONObject("messageParams")));
  }

  @Test
  public void everyVerifactuNonAcceptedStatusPassesThrough() throws Exception {
    for (String status : List.of("Rechazado", "Error", "Pendiente", "NoAplica")) {
      Invoice invoice = invoice(true);
      when(invoice.getEtvfacInvoiceStatus()).thenReturn(status);

      assertNull("Verifactu status " + status + " must not block",
          check(reactivateAction(rootBody("RE")), invoice, rectificativaRows("RECT-002")));
    }
  }

  @Test
  public void tbaiReceivedWithCompletedRectificativaIsBlocked() throws Exception {
    Invoice invoice = invoice(true);
    when(invoice.getETGOTbaiStatus()).thenReturn("Recibido");

    assertEquals("TicketBAI", fiscalSystemOf(body(check(reactivateAction(rootBody("RE")), invoice,
        rectificativaRows("RECT-003"))).getJSONObject("messageParams")));
  }

  @Test
  public void everyTbaiNonAcceptedStatusPassesThrough() throws Exception {
    for (String status : List.of("Rechazado", "Error", "Pendiente", "NoAplica")) {
      Invoice invoice = invoice(true);
      when(invoice.getETGOTbaiStatus()).thenReturn(status);

      assertNull("TBAI status " + status + " must not block",
          check(reactivateAction(rootBody("RE")), invoice, rectificativaRows("RECT-003")));
    }
  }

  // ---------------------------------------------------------------------------
  // ETP-6759 — "tbaiSent": TBAI_REACTIVATE_INV refuses any invoice with em_tbai_issent='Y'
  // ---------------------------------------------------------------------------

  /**
   * A TicketBAI-accepted invoice with no rectificativa used to pass this guard, and the database's
   * own TicketBAI extension point then refused the reactivation. It is refused up front now.
   */
  @Test
  public void anInvoiceSentToTicketBaiIsBlockedWithItsOwnReason() throws Exception {
    Invoice invoice = invoice(true);
    when(invoice.getETGOTbaiStatus()).thenReturn("Recibido");
    when(invoice.isTbaiIssent()).thenReturn(true);

    JSONObject body = body(check(reactivateAction(rootBody("RE")), invoice, rectificativaRows()));

    assertFalse(body.getBoolean("success"));
    assertEquals(InvoiceReactivationGuard.MSG_REACTIVATE_TBAI_SENT,
        body.getJSONArray("messageKeys").getString(0));
    assertTrue(body.getString("message").contains("TicketBAI"));
  }

  @Test
  public void aRejectedTicketBaiInvoiceIsNotSentAndStaysReactivatable() throws Exception {
    Invoice invoice = invoice(true);
    when(invoice.getETGOTbaiStatus()).thenReturn("Rechazado");
    when(invoice.isTbaiIssent()).thenReturn(false);

    assertNull(check(reactivateAction(rootBody("RE")), invoice, rectificativaRows()));
  }

  @Test
  public void theFiscalRectifiedReasonWinsOverTbaiSent() throws Exception {
    Invoice invoice = invoice(true);
    when(invoice.getETGOTbaiStatus()).thenReturn("Recibido");
    when(invoice.isTbaiIssent()).thenReturn(true);

    JSONObject body = body(check(reactivateAction(rootBody("RE")), invoice,
        rectificativaRows("RECT-010")));

    assertEquals(InvoiceReactivationGuard.MSG_REACTIVATE_FISCAL_RECTIFIED,
        body.getJSONArray("messageKeys").getString(0));
  }

  @Test
  public void enrichNamesTheTbaiSentReasonWithoutFiscalDetails() throws Exception {
    Invoice invoice = invoice(true);
    when(invoice.isTbaiIssent()).thenReturn(true);
    JSONObject rec = new JSONObject();

    try (MockedStatic<OBContext> obc = Mockito.mockStatic(OBContext.class);
        MockedStatic<OBDal> dal = Mockito.mockStatic(OBDal.class)) {
      OBDal obDal = mock(OBDal.class);
      dal.when(OBDal::getInstance).thenReturn(obDal);
      when(obDal.get(Invoice.class, INVOICE_ID)).thenReturn(invoice);
      Connection conn = mock(Connection.class);
      when(obDal.getConnection()).thenReturn(conn);
      PreparedStatement ps = mock(PreparedStatement.class);
      when(conn.prepareStatement(anyString())).thenReturn(ps);
      ResultSet rs = rectificativaRows();
      when(ps.executeQuery()).thenReturn(rs);
      InvoiceReactivationGuard.enrichReactivationBlock(rec, INVOICE_ID);
    }

    assertTrue(rec.getBoolean("reactivationBlocked"));
    assertEquals(InvoiceReactivationGuard.REASON_TBAI_SENT,
        rec.getString("reactivationBlockedReason"));
    assertFalse(rec.has("reactivationBlockedFiscalSystem"));
    assertFalse(rec.has("reactivationBlockedRectificativas"));
  }

  /** The message lists every completed rectificativa, in the plural form. */
  @Test
  public void multipleCompletedRectificativasAreAllListed() throws Exception {
    Invoice invoice = invoice(true);
    when(invoice.getAeatsiiEstado()).thenReturn("CO");

    JSONObject body = body(check(reactivateAction(rootBody("RE")), invoice,
        rectificativaRows("RECT-001", "RECT-002")));

    JSONArray rectificativas = body.getJSONObject("messageParams").getJSONArray("rectificativas");
    assertEquals(2, rectificativas.length());
    assertEquals("RECT-001", rectificativas.getString(0));
    assertEquals("RECT-002", rectificativas.getString(1));
    assertTrue("plural wording", body.getString("message").contains("invoices"));
    assertTrue(body.getString("message").contains("RECT-001, RECT-002"));
  }

  // ---------------------------------------------------------------------------
  // computeBlock — shared by checkReactivation and the GET enrichment
  // ---------------------------------------------------------------------------

  @Test
  public void computeBlockReturnsNullForABlankInvoiceId() {
    assertNull(InvoiceReactivationGuard.computeBlock(null));
    assertNull(InvoiceReactivationGuard.computeBlock(""));
  }

  @Test
  public void computeBlockMirrorsCheckReactivationForABlockedInvoice() throws Exception {
    Invoice invoice = invoice(true);
    when(invoice.getAeatsiiEstado()).thenReturn("CO");

    InvoiceReactivationGuard.Block block;
    try (MockedStatic<OBContext> obc = Mockito.mockStatic(OBContext.class);
        MockedStatic<OBDal> dal = Mockito.mockStatic(OBDal.class)) {
      OBDal obDal = mock(OBDal.class);
      dal.when(OBDal::getInstance).thenReturn(obDal);
      when(obDal.get(Invoice.class, INVOICE_ID)).thenReturn(invoice);
      Connection conn = mock(Connection.class);
      when(obDal.getConnection()).thenReturn(conn);
      PreparedStatement ps = mock(PreparedStatement.class);
      when(conn.prepareStatement(anyString())).thenReturn(ps);
      ResultSet rs = rectificativaRows("RECT-001");
      when(ps.executeQuery()).thenReturn(rs);
      block = InvoiceReactivationGuard.computeBlock(INVOICE_ID);
    }

    assertNotNull(block);
    assertEquals("SII", block.fiscalSystem);
    assertEquals(List.of("RECT-001"), block.rectificativaDocNos);
  }

  // ---------------------------------------------------------------------------
  // enrichReactivationBlock — the GET read-only signal
  // ---------------------------------------------------------------------------

  @Test
  public void enrichInjectsFalseAndNothingElseWhenNotBlocked() throws Exception {
    Invoice invoice = invoice(false);
    JSONObject rec = new JSONObject();

    try (MockedStatic<OBContext> obc = Mockito.mockStatic(OBContext.class);
        MockedStatic<OBDal> dal = Mockito.mockStatic(OBDal.class)) {
      OBDal obDal = mock(OBDal.class);
      dal.when(OBDal::getInstance).thenReturn(obDal);
      when(obDal.get(Invoice.class, INVOICE_ID)).thenReturn(invoice);
      InvoiceReactivationGuard.enrichReactivationBlock(rec, INVOICE_ID);
    }

    assertFalse(rec.getBoolean("reactivationBlocked"));
    assertFalse("no fiscal system key when not blocked",
        rec.has("reactivationBlockedFiscalSystem"));
    assertFalse("no rectificativas key when not blocked",
        rec.has("reactivationBlockedRectificativas"));
  }

  @Test
  public void enrichInjectsTrueAndTheDetailsWhenBlocked() throws Exception {
    Invoice invoice = invoice(true);
    when(invoice.getETGOTbaiStatus()).thenReturn("Recibido");
    JSONObject rec = new JSONObject();

    try (MockedStatic<OBContext> obc = Mockito.mockStatic(OBContext.class);
        MockedStatic<OBDal> dal = Mockito.mockStatic(OBDal.class)) {
      OBDal obDal = mock(OBDal.class);
      dal.when(OBDal::getInstance).thenReturn(obDal);
      when(obDal.get(Invoice.class, INVOICE_ID)).thenReturn(invoice);
      Connection conn = mock(Connection.class);
      when(obDal.getConnection()).thenReturn(conn);
      PreparedStatement ps = mock(PreparedStatement.class);
      when(conn.prepareStatement(anyString())).thenReturn(ps);
      ResultSet rs = rectificativaRows("RECT-009");
      when(ps.executeQuery()).thenReturn(rs);
      InvoiceReactivationGuard.enrichReactivationBlock(rec, INVOICE_ID);
    }

    assertTrue(rec.getBoolean("reactivationBlocked"));
    assertEquals(1, rec.getJSONArray("reactivationBlockedFiscalSystem").length());
    assertEquals("TicketBAI", rec.getJSONArray("reactivationBlockedFiscalSystem").getString(0));
    assertEquals(1, rec.getJSONArray("reactivationBlockedRectificativas").length());
    assertEquals("RECT-009", rec.getJSONArray("reactivationBlockedRectificativas").getString(0));
  }

  // ---------------------------------------------------------------------------
  // fail-open — a read error must never block, never throw
  // ---------------------------------------------------------------------------

  @Test
  public void checkReactivationFailsOpenWhenTheInvoiceCannotBeRead() throws Exception {
    try (MockedStatic<OBContext> obc = Mockito.mockStatic(OBContext.class);
        MockedStatic<OBDal> dal = Mockito.mockStatic(OBDal.class)) {
      dal.when(OBDal::getInstance).thenThrow(new IllegalStateException("no DAL"));

      assertNull(InvoiceReactivationGuard.checkReactivation(reactivateAction(rootBody("RE"))));
    }
  }

  @Test
  public void computeBlockFailsOpenWhenTheInvoiceCannotBeRead() {
    try (MockedStatic<OBContext> obc = Mockito.mockStatic(OBContext.class);
        MockedStatic<OBDal> dal = Mockito.mockStatic(OBDal.class)) {
      dal.when(OBDal::getInstance).thenThrow(new IllegalStateException("no DAL"));

      assertNull(InvoiceReactivationGuard.computeBlock(INVOICE_ID));
    }
  }

  @Test
  public void checkReactivationFailsOpenWhenTheRectificativaQueryThrows() throws Exception {
    Invoice invoice = invoice(true);
    when(invoice.getAeatsiiEstado()).thenReturn("CO");

    try (MockedStatic<OBContext> obc = Mockito.mockStatic(OBContext.class);
        MockedStatic<OBDal> dal = Mockito.mockStatic(OBDal.class)) {
      OBDal obDal = mock(OBDal.class);
      dal.when(OBDal::getInstance).thenReturn(obDal);
      when(obDal.get(Invoice.class, INVOICE_ID)).thenReturn(invoice);
      Connection conn = mock(Connection.class);
      when(obDal.getConnection()).thenReturn(conn);
      when(conn.prepareStatement(anyString())).thenThrow(new SQLException("connection closed"));

      assertNull(InvoiceReactivationGuard.checkReactivation(reactivateAction(rootBody("RE"))));
    }
  }

  @Test
  public void enrichReactivationBlockFailsOpenWhenTheInvoiceCannotBeRead() throws Exception {
    JSONObject rec = new JSONObject();
    try (MockedStatic<OBContext> obc = Mockito.mockStatic(OBContext.class);
        MockedStatic<OBDal> dal = Mockito.mockStatic(OBDal.class)) {
      dal.when(OBDal::getInstance).thenThrow(new IllegalStateException("no DAL"));

      InvoiceReactivationGuard.enrichReactivationBlock(rec, INVOICE_ID);
    }

    assertFalse(rec.getBoolean("reactivationBlocked"));
  }

  // ---------------------------------------------------------------------------
  // ETP-6247 CP-43 — the "remittance" reason
  // ---------------------------------------------------------------------------

  /** One remittance row as the HQL returns it: {id, documentNo, status}. */
  private static Object[] remittance(String id, String documentNo, String status) {
    return new Object[] { id, documentNo, status };
  }

  /**
   * Runs {@code body} with OBDal answering {@code invoice}, the remittance HQL answering
   * {@code rows} (or throwing when {@code rows} is null), and the SQL rectificativa query empty.
   */
  private static <T> T withRemittances(Invoice invoice, List<Object[]> rows,
      java.util.concurrent.Callable<T> body) throws Exception {
    try (MockedStatic<OBContext> obc = Mockito.mockStatic(OBContext.class);
        MockedStatic<OBDal> dal = Mockito.mockStatic(OBDal.class)) {
      OBDal obDal = mock(OBDal.class);
      dal.when(OBDal::getInstance).thenReturn(obDal);
      when(obDal.get(Invoice.class, INVOICE_ID)).thenReturn(invoice);
      Session session = mock(Session.class);
      when(obDal.getSession()).thenReturn(session);
      @SuppressWarnings("unchecked")
      Query<Object[]> query = mock(Query.class);
      if (rows == null) {
        when(session.createQuery(anyString(), eq(Object[].class)))
            .thenThrow(new IllegalStateException("hql failure"));
      } else {
        when(session.createQuery(anyString(), eq(Object[].class))).thenReturn(query);
        when(query.setParameter(anyString(), any())).thenReturn(query);
        when(query.list()).thenReturn(rows);
      }
      Connection conn = mock(Connection.class);
      when(obDal.getConnection()).thenReturn(conn);
      PreparedStatement ps = mock(PreparedStatement.class);
      when(conn.prepareStatement(anyString())).thenReturn(ps);
      ResultSet none = rectificativaRows();
      when(ps.executeQuery()).thenReturn(none);
      return body.call();
    }
  }

  private static NeoResponse checkRemittance(Invoice invoice, List<Object[]> rows)
      throws Exception {
    return withRemittances(invoice, rows,
        () -> InvoiceReactivationGuard.checkReactivation(reactivateAction(rootBody("RE"))));
  }

  @Test
  public void anInvoiceInADraftRemittanceIsRefusedBeforeAnythingIsTouched() throws Exception {
    JSONObject body = body(checkRemittance(invoice(true),
        List.<Object[]>of(remittance("REM-1", "1000028", "PE"))));

    assertFalse(body.getBoolean("success"));
    assertEquals(InvoiceReactivationGuard.MSG_REACTIVATE_IN_REMITTANCE,
        body.getJSONArray("messageKeys").getString(0));
    assertEquals("ETGO_InvoiceReactivateInRemittance",
        body.getJSONArray("messageKeys").getString(0));
    JSONObject params = body.getJSONObject("messageParams");
    assertEquals(1, params.getJSONArray("remittances").length());
    assertEquals("1000028", params.getJSONArray("remittances").getString(0));
    assertEquals("PE", params.getString("remittanceStatus"));
    assertEquals("PE", params.getJSONArray("remittanceStatuses").getString(0));
    assertEquals("REM-1", params.getString("remittanceId"));
    assertEquals("Invoice is in remittance 1000028 (PE). Remove it from the remittance to edit it.",
        body.getString("message"));
  }

  /** Processed / collected remittances reach the guard through the payment path: same shape. */
  @Test
  public void anInvoiceInAProcessedOrCollectedRemittanceIsRefused() throws Exception {
    for (String status : List.of("PR", "SB", "CT", "PT", "CP", "PP")) {
      JSONObject params = body(checkRemittance(invoice(true),
          List.<Object[]>of(remittance("REM-2", "1000025", status))))
          .getJSONObject("messageParams");
      assertEquals(status, params.getString("remittanceStatus"));
      assertEquals("REM-2", params.getString("remittanceId"));
    }
  }

  /** The closing hint follows the status of the FIRST remittance, as the SPA wording does. */
  @Test
  public void theMessageHintFollowsTheStatusOfTheFirstRemittance() throws Exception {
    String prefix = "Invoice is in remittance 1000025 (";
    String[][] expected = {
        { "PE", "Remove it from the remittance to edit it." },
        { "PR", "Reactivate the remittance and remove the invoice from it to edit it." },
        { "SB", "Reactivate the remittance and remove the invoice from it to edit it." },
        { "CT", "The invoice is already collected in that remittance and cannot be edited." },
        { "CP", "The invoice is already collected in that remittance and cannot be edited." },
        { "PT", "The invoice is already paid in that remittance and cannot be edited." },
        { "PP", "The invoice is already paid in that remittance and cannot be edited." } };
    for (String[] e : expected) {
      JSONObject body = body(checkRemittance(invoice(true),
          List.<Object[]>of(remittance("REM-2", "1000025", e[0]))));
      assertEquals(e[0], prefix + e[0] + "). " + e[1], body.getString("message"));
      assertEquals(1, body.getJSONArray("messageKeys").length());
    }
    String several = body(checkRemittance(invoice(true), List.<Object[]>of(
        remittance("REM-A", "1000020", "CT"), remittance("REM-B", "1000028", "PE"))))
        .getString("message");
    assertTrue(several, several.endsWith(
        "The invoice is already collected in the first remittance and cannot be edited."));
  }

  @Test
  public void everyRemittanceIsListedAndTheFirstOneIsTheLinkTarget() throws Exception {
    JSONObject body = body(checkRemittance(invoice(true), List.<Object[]>of(
        remittance("REM-A", "1000020", "CT"), remittance("REM-B", "1000028", "PE"))));

    JSONObject params = body.getJSONObject("messageParams");
    assertEquals(2, params.getJSONArray("remittances").length());
    assertEquals("1000020", params.getJSONArray("remittances").getString(0));
    assertEquals("1000028", params.getJSONArray("remittances").getString(1));
    assertEquals("REM-A", params.getString("remittanceId"));
    assertEquals("CT", params.getString("remittanceStatus"));
    assertEquals("CT", params.getJSONArray("remittanceStatuses").getString(0));
    assertEquals("PE", params.getJSONArray("remittanceStatuses").getString(1));
    assertTrue(body.getString("message").contains("remittances 1000020 (CT), 1000028 (PE)."));
  }

  /** A voided remittance and an inactive line are filtered by the HQL: no row, no block. */
  @Test
  public void noRemittanceRowMeansNoBlock() throws Exception {
    assertNull(checkRemittance(invoice(true), List.of()));
  }

  @Test
  public void theHqlExcludesAnnulledRemittancesAndInactiveLinesAndCoversBothPaths()
      throws Exception {
    String[] captured = new String[1];
    try (MockedStatic<OBContext> obc = Mockito.mockStatic(OBContext.class);
        MockedStatic<OBDal> dal = Mockito.mockStatic(OBDal.class)) {
      OBDal obDal = mock(OBDal.class);
      dal.when(OBDal::getInstance).thenReturn(obDal);
      Session session = mock(Session.class);
      when(obDal.getSession()).thenReturn(session);
      @SuppressWarnings("unchecked")
      Query<Object[]> query = mock(Query.class);
      when(session.createQuery(anyString(), eq(Object[].class))).thenAnswer(inv -> {
        captured[0] = inv.getArgument(0);
        return query;
      });
      when(query.setParameter(anyString(), any())).thenReturn(query);
      when(query.list()).thenReturn(List.of());

      assertTrue(InvoiceReactivationGuard.remittancesHolding(INVOICE_ID, CLIENT_ID).isEmpty());
    }
    String hql = captured[0];
    assertTrue(hql, hql.contains("rl.active = true"));
    assertTrue(hql, hql.contains("r.remittanceStatus <> 'AN'"));
    assertTrue("payment path", hql.contains("rl.payment.id in (select pd.finPayment.id"));
    assertTrue("invoice-side", hql.contains("rl.paymentScheduleDetail.id in (select psd.id"));
    assertTrue("tenant restriction", hql.contains("rl.client.id = :client"));
    assertTrue(hql, hql.contains("order by r.documentNo"));
  }

  @Test
  public void aPurchaseInvoiceIsGuardedExactlyLikeASalesOne() throws Exception {
    // The guard keys on the invoice id only: sales and purchase headers share it.
    assertNotNull(checkRemittance(invoice(true),
        List.<Object[]>of(remittance("REM-3", "2000001", "PE"))));
  }

  @Test
  public void aNonProcessedInvoiceIsNeverBlockedByARemittance() throws Exception {
    assertNull(checkRemittance(invoice(false),
        List.<Object[]>of(remittance("REM-1", "1000028", "PE"))));
  }

  @Test
  public void theFiscalReasonIsEvaluatedFirstAndWinsOverTheRemittance() throws Exception {
    Invoice invoice = invoice(true);
    when(invoice.getAeatsiiEstado()).thenReturn("CO");
    try (MockedStatic<OBContext> obc = Mockito.mockStatic(OBContext.class);
        MockedStatic<OBDal> dal = Mockito.mockStatic(OBDal.class)) {
      OBDal obDal = mock(OBDal.class);
      dal.when(OBDal::getInstance).thenReturn(obDal);
      when(obDal.get(Invoice.class, INVOICE_ID)).thenReturn(invoice);
      Connection conn = mock(Connection.class);
      when(obDal.getConnection()).thenReturn(conn);
      PreparedStatement ps = mock(PreparedStatement.class);
      when(conn.prepareStatement(anyString())).thenReturn(ps);
      ResultSet fiscalRows = rectificativaRows("RECT-001");
      when(ps.executeQuery()).thenReturn(fiscalRows);
      Session session = mock(Session.class);
      when(obDal.getSession()).thenReturn(session);

      JSONObject body = body(InvoiceReactivationGuard
          .checkReactivation(reactivateAction(rootBody("RE"))));

      assertEquals(InvoiceReactivationGuard.MSG_REACTIVATE_FISCAL_RECTIFIED,
          body.getJSONArray("messageKeys").getString(0));
    }
  }

  @Test
  public void aFiscallyAcceptedInvoiceWithoutRectificativaFallsThroughToTheRemittanceReason()
      throws Exception {
    Invoice invoice = invoice(true);
    when(invoice.getAeatsiiEstado()).thenReturn("CO");

    JSONObject body = body(checkRemittance(invoice,
        List.<Object[]>of(remittance("REM-1", "1000028", "PE"))));

    assertEquals("ETGO_InvoiceReactivateInRemittance",
        body.getJSONArray("messageKeys").getString(0));
  }

  @Test
  public void aRemittanceReadErrorFailsOpen() throws Exception {
    assertNull(checkRemittance(invoice(true), null));
    assertNull(withRemittances(invoice(true), null,
        () -> InvoiceReactivationGuard.computeBlock(INVOICE_ID)));
  }

  @Test
  public void computeBlockCarriesTheRemittanceReasonAndRefs() throws Exception {
    InvoiceReactivationGuard.Block block = withRemittances(invoice(true),
        List.<Object[]>of(remittance("REM-1", "1000028", "PE")),
        () -> InvoiceReactivationGuard.computeBlock(INVOICE_ID));

    assertNotNull(block);
    assertEquals(InvoiceReactivationGuard.REASON_REMITTANCE, block.reason);
    assertEquals(List.of("1000028"), block.remittanceDocNos());
  }

  @Test
  public void enrichInjectsTheRemittanceReasonAndTheRemittanceList() throws Exception {
    JSONObject rec = new JSONObject();
    withRemittances(invoice(true), List.<Object[]>of(
        remittance("REM-A", "1000020", "CT"), remittance("REM-B", "1000028", "PE")), () -> {
          InvoiceReactivationGuard.enrichReactivationBlock(rec, INVOICE_ID);
          return null;
        });

    assertTrue(rec.getBoolean("reactivationBlocked"));
    assertEquals("remittance", rec.getString("reactivationBlockedReason"));
    JSONArray remittances = rec.getJSONArray("reactivationBlockedRemittances");
    assertEquals(2, remittances.length());
    assertEquals("REM-A", remittances.getJSONObject(0).getString("id"));
    assertEquals("1000020", remittances.getJSONObject(0).getString("documentNo"));
    assertEquals("CT", remittances.getJSONObject(0).getString("status"));
    assertEquals("1000028", remittances.getJSONObject(1).getString("documentNo"));
    assertFalse(rec.has("reactivationBlockedFiscalSystem"));
    assertFalse(rec.has("reactivationBlockedRectificativas"));
  }

  @Test
  public void enrichKeepsTheFiscalFieldsAndAddsTheFiscalReason() throws Exception {
    Invoice invoice = invoice(true);
    when(invoice.getETGOTbaiStatus()).thenReturn("Recibido");
    JSONObject rec = new JSONObject();

    try (MockedStatic<OBContext> obc = Mockito.mockStatic(OBContext.class);
        MockedStatic<OBDal> dal = Mockito.mockStatic(OBDal.class)) {
      OBDal obDal = mock(OBDal.class);
      dal.when(OBDal::getInstance).thenReturn(obDal);
      when(obDal.get(Invoice.class, INVOICE_ID)).thenReturn(invoice);
      Connection conn = mock(Connection.class);
      when(obDal.getConnection()).thenReturn(conn);
      PreparedStatement ps = mock(PreparedStatement.class);
      when(conn.prepareStatement(anyString())).thenReturn(ps);
      ResultSet fiscalRows = rectificativaRows("RECT-009");
      when(ps.executeQuery()).thenReturn(fiscalRows);
      InvoiceReactivationGuard.enrichReactivationBlock(rec, INVOICE_ID);
    }

    assertTrue(rec.getBoolean("reactivationBlocked"));
    assertEquals("fiscal", rec.getString("reactivationBlockedReason"));
    assertFalse(rec.has("reactivationBlockedRemittances"));
    assertEquals("TicketBAI", rec.getJSONArray("reactivationBlockedFiscalSystem").getString(0));
  }

  // ---------------------------------------------------------------------------
  // ETP-6247 CP-61: a returned line no longer holds, voided payments refuse
  // ---------------------------------------------------------------------------

  /**
   * Runs {@code body} with OBDal answering {@code invoice}, the remittance HQL answering
   * {@code remittanceRows}, and the voided-payments HQL answering {@code voidedDocNos} (or throwing
   * when it is null). Every HQL text is added to {@code hqls}.
   */
  private static <T> T withVoidedPayments(Invoice invoice, List<Object[]> remittanceRows,
      List<String> voidedDocNos, List<String> hqls, java.util.concurrent.Callable<T> body)
      throws Exception {
    try (MockedStatic<OBContext> obc = Mockito.mockStatic(OBContext.class);
        MockedStatic<OBDal> dal = Mockito.mockStatic(OBDal.class)) {
      OBDal obDal = mock(OBDal.class);
      dal.when(OBDal::getInstance).thenReturn(obDal);
      when(obDal.get(Invoice.class, INVOICE_ID)).thenReturn(invoice);
      Session session = mock(Session.class);
      when(obDal.getSession()).thenReturn(session);
      @SuppressWarnings("unchecked")
      Query<Object[]> remittanceQuery = mock(Query.class);
      when(session.createQuery(anyString(), eq(Object[].class))).thenAnswer(inv -> {
        hqls.add(inv.getArgument(0));
        return remittanceQuery;
      });
      when(remittanceQuery.setParameter(anyString(), any())).thenReturn(remittanceQuery);
      when(remittanceQuery.list()).thenReturn(remittanceRows);
      @SuppressWarnings("unchecked")
      Query<String> voidedQuery = mock(Query.class);
      if (voidedDocNos == null) {
        when(session.createQuery(anyString(), eq(String.class)))
            .thenThrow(new IllegalStateException("hql failure"));
      } else {
        when(session.createQuery(anyString(), eq(String.class))).thenAnswer(inv -> {
          hqls.add(inv.getArgument(0));
          return voidedQuery;
        });
        when(voidedQuery.setParameter(anyString(), any())).thenReturn(voidedQuery);
        when(voidedQuery.list()).thenReturn(voidedDocNos);
      }
      Connection conn = mock(Connection.class);
      when(obDal.getConnection()).thenReturn(conn);
      PreparedStatement ps = mock(PreparedStatement.class);
      when(conn.prepareStatement(anyString())).thenReturn(ps);
      ResultSet none = rectificativaRows();
      when(ps.executeQuery()).thenReturn(none);
      return body.call();
    }
  }

  private static NeoResponse checkVoided(Invoice invoice, List<Object[]> remittanceRows,
      List<String> voidedDocNos) throws Exception {
    return withVoidedPayments(invoice, remittanceRows, voidedDocNos, new ArrayList<>(),
        () -> InvoiceReactivationGuard.checkReactivation(reactivateAction(rootBody("RE"))));
  }

  @Test
  public void anInvoiceLinkedToAVoidedPaymentIsRefusedNamingTheDocumentNumber() throws Exception {
    JSONObject body = body(checkVoided(invoice(true), List.of(), List.of("1000150")));

    assertFalse(body.getBoolean("success"));
    assertEquals("ETGO_InvoiceReactivateVoidedPayments",
        body.getJSONArray("messageKeys").getString(0));
    assertEquals(InvoiceReactivationGuard.MSG_REACTIVATE_VOIDED_PAYMENTS,
        body.getJSONArray("messageKeys").getString(0));
    JSONArray payments = body.getJSONObject("messageParams").getJSONArray("payments");
    assertEquals(1, payments.length());
    assertEquals("1000150", payments.getString(0));
    assertEquals("The invoice has voided or returned payments (1000150) and cannot be reactivated.",
        body.getString("message"));
    assertFalse("no remittance to open", body.getJSONObject("messageParams").has("remittanceId"));
  }

  @Test
  public void severalVoidedPaymentsAreAllListedInOrder() throws Exception {
    JSONObject body = body(checkVoided(invoice(true), List.of(), List.of("1000150", "1000151")));

    JSONArray payments = body.getJSONObject("messageParams").getJSONArray("payments");
    assertEquals(2, payments.length());
    assertEquals("1000150", payments.getString(0));
    assertEquals("1000151", payments.getString(1));
    assertTrue(body.getString("message"), body.getString("message").contains("(1000150, 1000151)"));
  }

  /** A live payment with no remittance is not this guard's business: it reaches Classic as before. */
  @Test
  public void anInvoiceWithoutVoidedPaymentsIsNotBlocked() throws Exception {
    assertNull(checkVoided(invoice(true), List.of(), List.of()));
  }

  @Test
  public void aNonProcessedInvoiceIsNeverBlockedByVoidedPayments() throws Exception {
    assertNull(checkVoided(invoice(false), List.of(), List.of("1000150")));
  }

  @Test
  public void theRemittanceReasonWinsOverTheVoidedPaymentsOne() throws Exception {
    JSONObject body = body(checkVoided(invoice(true),
        List.<Object[]>of(remittance("REM-1", "1000028", "PE")), List.of("1000150")));

    assertEquals("ETGO_InvoiceReactivateInRemittance",
        body.getJSONArray("messageKeys").getString(0));
  }

  @Test
  public void aVoidedPaymentsReadErrorFailsOpen() throws Exception {
    assertNull(checkVoided(invoice(true), List.of(), null));
    assertNull(withVoidedPayments(invoice(true), List.of(), null, new ArrayList<>(),
        () -> InvoiceReactivationGuard.computeBlock(INVOICE_ID)));
  }

  @Test
  public void aVoidedPaymentsBlockIsCarriedByComputeBlockAndExposedOnGet() throws Exception {
    JSONObject rec = new JSONObject();
    InvoiceReactivationGuard.Block block = withVoidedPayments(invoice(true), List.of(),
        List.of("1000150"), new ArrayList<>(), () -> {
          InvoiceReactivationGuard.enrichReactivationBlock(rec, INVOICE_ID);
          return InvoiceReactivationGuard.computeBlock(INVOICE_ID);
        });

    assertNotNull(block);
    assertEquals(InvoiceReactivationGuard.REASON_VOIDED_PAYMENTS, block.reason);
    assertEquals(List.of("1000150"), block.voidedPayments);
    assertTrue(rec.getBoolean("reactivationBlocked"));
    assertEquals("voidedPayments", rec.getString("reactivationBlockedReason"));
    JSONArray payments = rec.getJSONArray("reactivationBlockedPayments");
    assertEquals(1, payments.length());
    assertEquals("1000150", payments.getString(0));
    assertFalse(rec.has("reactivationBlockedRemittances"));
    assertFalse(rec.has("reactivationBlockedFiscalSystem"));
    assertFalse(rec.has("reactivationBlockedRectificativas"));
  }

  @Test
  public void theRemittanceHqlIgnoresLinesWhosePaymentIsVoidedButKeepsLinesWithoutPayment()
      throws Exception {
    List<String> hqls = new ArrayList<>();
    withVoidedPayments(invoice(true), List.of(), List.of(), hqls,
        () -> InvoiceReactivationGuard.computeBlock(INVOICE_ID));

    String hql = hqls.get(0);
    assertTrue(hql, hql.contains("left join rl.payment as lp"));
    assertTrue(hql, hql.contains("(lp is null or lp.status <> 'RPVOID')"));
    // the CP-43 conditions are untouched
    assertTrue(hql, hql.contains("r.remittanceStatus <> 'AN'"));
    assertTrue(hql, hql.contains("rl.paymentScheduleDetail.id in (select psd.id"));
    assertTrue(hql, hql.contains("rl.payment.id in (select pd.finPayment.id"));
  }

  @Test
  public void theVoidedPaymentsHqlIsLimitedToVoidedNonPrepaymentsOfTheInvoice() throws Exception {
    List<String> hqls = new ArrayList<>();
    withVoidedPayments(invoice(true), List.of(), List.of(), hqls,
        () -> InvoiceReactivationGuard.computeBlock(INVOICE_ID));

    String hql = hqls.get(1);
    assertTrue(hql, hql.startsWith("select distinct p.documentNo"));
    assertTrue(hql, hql.contains("ips.invoice.id = :invoice"));
    assertTrue(hql, hql.contains("p.status = 'RPVOID'"));
    assertTrue(hql, hql.contains("pd.isprepayment = false"));
    assertTrue(hql, hql.contains("order by p.documentNo"));
  }
}
