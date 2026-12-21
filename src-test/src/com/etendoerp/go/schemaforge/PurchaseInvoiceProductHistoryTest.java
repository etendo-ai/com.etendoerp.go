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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import org.hibernate.Session;
import org.hibernate.query.NativeQuery;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.openbravo.base.model.Property;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.system.Client;

import com.etendoerp.go.schemaforge.ocr.OcrLookups.HistoryProduct;

/**
 * The history by proximity of a vendor (ETP-6364): one vendor-scoped query for the most recent
 * distinct texts, matched in Java. The database edge is mocked: the test pins what is asked (vendor,
 * client, organizations, the cap of {@link PurchaseInvoiceProductHistory#MAX_PROXIMITY_TEXTS}, the
 * filters of the identical-text history) and how the rows it answers become products.
 *
 * @covers com.etendoerp.go.schemaforge.PurchaseInvoiceProductHistory
 */
class PurchaseInvoiceProductHistoryTest {

  private MockedStatic<OcrMemoryColumn> columnMock;
  private MockedStatic<OBDal> dalMock;
  private MockedStatic<OBContext> contextMock;
  private NativeQuery<Object[]> query;
  private ArgumentCaptor<String> sql;
  private OBContext context;

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setUp() {
    Property column = mock(Property.class);
    when(column.getColumnName()).thenReturn("em_etgo_ocr_text");
    columnMock = mockStatic(OcrMemoryColumn.class);
    columnMock.when(() -> OcrMemoryColumn.resolve(anyString(), anyString(), anyString()))
        .thenReturn(Optional.of(column));
    context = mock(OBContext.class);
    Client client = mock(Client.class);
    when(client.getId()).thenReturn("CLIENT1");
    when(context.getCurrentClient()).thenReturn(client);
    when(context.getReadableOrganizations()).thenReturn(new String[] { "ORG1", "ORG2" });
    contextMock = mockStatic(OBContext.class);
    contextMock.when(OBContext::getOBContext).thenReturn(context);
    Session session = mock(Session.class);
    OBDal dal = mock(OBDal.class);
    when(dal.getSession()).thenReturn(session);
    dalMock = mockStatic(OBDal.class);
    dalMock.when(OBDal::getInstance).thenReturn(dal);
    query = mock(NativeQuery.class);
    sql = ArgumentCaptor.forClass(String.class);
    doReturn(query).when(session).createNativeQuery(sql.capture());
    doReturn(query).when(query).setParameter(anyString(), any());
    doReturn(query).when(query).setParameterList(anyString(), any(java.util.Collection.class));
  }

  @AfterEach
  void tearDown() {
    columnMock.close();
    dalMock.close();
    contextMock.close();
  }

  private void rows(Object[]... rows) {
    doReturn(Arrays.asList(rows)).when(query).list();
  }

  private static Object[] row(String term, String product, String name, int count, String date) {
    return new Object[] { term, product, name, BigDecimal.valueOf(count), date };
  }

  private List<List<HistoryProduct>> similar(String vendor, String... lines) {
    return PurchaseInvoiceProductHistory.findSimilar(vendor, Arrays.asList(lines)).orElseThrow();
  }

  @Test
  @DisplayName("an entity with no memory column answers an empty optional and queries nothing")
  void noMemoryColumnMeansNoAnswer() {
    columnMock.when(() -> OcrMemoryColumn.resolve(anyString(), anyString(), anyString()))
        .thenReturn(Optional.empty());

    assertFalse(PurchaseInvoiceProductHistory.findSimilar("V1", List.of("Alquiler (30 d\u00edas)"))
        .isPresent());
    verify(query, never()).list();
  }

  @Test
  @DisplayName("one query for all the lines, scoped to the vendor, client and readable organizations, capped at 2000 most recent texts")
  void oneVendorScopedCappedQuery() {
    rows();

    similar("V1", "Alquiler (30 d\u00edas)", "Mantenimiento (2 meses)");

    verify(query, times(1)).list();
    String text = sql.getValue();
    assertTrue(text.contains("i.issotrx = 'N' AND i.c_bpartner_id = :vendorId"), text);
    assertTrue(text.contains("i.docstatus IN ('CO', 'CL')"), text);
    assertTrue(text.contains("i.ad_client_id = :clientId"), text);
    assertTrue(text.contains("i.ad_org_id IN (:orgs)"), text);
    assertTrue(text.contains("p.isactive = 'Y'"), text);
    assertTrue(text.contains("ORDER BY max(last_date) DESC"), "most recent texts first: " + text);
    assertTrue(text.contains("LIMIT :cap"), text);
    assertTrue(text.contains("il.em_etgo_ocr_text"), text);
    verify(query).setParameter("vendorId", "V1");
    verify(query).setParameter("clientId", "CLIENT1");
    verify(query).setParameter("cap", 2000);
    assertEquals(2000, PurchaseInvoiceProductHistory.MAX_PROXIMITY_TEXTS);
    verify(query).setParameter("accented", PurchaseInvoiceProductHistory.ACCENTED);
    verify(query).setParameter("unaccented", PurchaseInvoiceProductHistory.UNACCENTED);
    @SuppressWarnings("unchecked")
    ArgumentCaptor<java.util.Collection<String>> orgs = ArgumentCaptor.forClass(
        java.util.Collection.class);
    verify(query).setParameterList(org.mockito.ArgumentMatchers.eq("orgs"), orgs.capture());
    assertEquals(List.of("ORG1", "ORG2"), List.copyOf(orgs.getValue()));
  }

  @Test
  @DisplayName("the rows become products by proximity; accents and case of the line are folded; the answer lines up with the descriptions")
  void rowsAreMatchedInJava() {
    rows(row("alquiler equipo de medida (13 dias)", "P1", "Alquiler", 3, "20260301"),
        row("mantenimiento cava (3 meses)", "P2", "Mantenimiento", 1, "20260201"));

    List<List<HistoryProduct>> out = similar("V1", "ALQUILER EQUIPO DE MEDIDA (30 D\u00cdAS)",
        "Tornillo M8", "Mantenimiento cava (2 meses)");

    assertEquals(3, out.size());
    assertEquals(1, out.get(0).size());
    assertEquals("P1", out.get(0).get(0).id());
    assertEquals(3, out.get(0).get(0).count());
    assertTrue(out.get(1).isEmpty());
    assertEquals("P2", out.get(2).get(0).id());
  }

  @Test
  @DisplayName("a booked text identical to the line is not proximity: the identical history owns it")
  void theIdenticalTextIsLeftToTheIdenticalHistory() {
    rows(row("alquiler (30 dias)", "P1", "Alquiler", 3, "20260301"));
    assertTrue(similar("V1", "Alquiler (30 d\u00edas)").get(0).isEmpty());
  }

  @Test
  @DisplayName("the codes guard holds through the query: P1 booked, P2 asked, nothing near")
  void theCodeGuardHolds() {
    rows(row("termino de potencia p1 (30 dias)", "P1", "Potencia", 2, "20260301"));
    assertTrue(similar("V1", "T\u00e9rmino de potencia P2 (30 d\u00edas)").get(0).isEmpty());
  }

  @Test
  @DisplayName("without a vendor, without readable organizations or with blank lines no query is made")
  void noQueryWithoutScope() {
    assertTrue(similar(null, "Alquiler (30 d\u00edas)").get(0).isEmpty());
    assertTrue(similar("  ", "Alquiler (30 d\u00edas)").get(0).isEmpty());
    assertTrue(similar("V1", "", "   ").stream().allMatch(List::isEmpty));
    when(context.getReadableOrganizations()).thenReturn(new String[0]);
    assertTrue(similar("V1", "Alquiler (30 d\u00edas)").get(0).isEmpty());
    verify(query, never()).list();
  }

  @Test
  @DisplayName("the vendor asked is the vendor queried: a second vendor is a second, separate query")
  void eachVendorIsItsOwnQuery() {
    rows();
    similar("V1", "Alquiler (30 d\u00edas)");
    similar("V2", "Alquiler (30 d\u00edas)");
    verify(query).setParameter("vendorId", "V1");
    verify(query).setParameter("vendorId", "V2");
    verify(query, times(2)).list();
  }

  @Test
  @DisplayName("several lines build the prepared corpus once, over one query; blank lines never prepare it")
  void theCorpusIsPreparedOnceForAllTheLines() {
    rows(row("alquiler equipo (13 dias)", "P1", "Alquiler", 3, "20260301"));
    try (MockedStatic<com.etendoerp.go.schemaforge.ocr.InboxHistoryProximity> proximity =
        mockStatic(com.etendoerp.go.schemaforge.ocr.InboxHistoryProximity.class,
            org.mockito.Mockito.CALLS_REAL_METHODS)) {
      List<List<HistoryProduct>> out = similar("V1", "Alquiler equipo (30 d\u00edas)", "",
          "Alquiler equipo (45 d\u00edas)", "Otra cosa", "Alquiler equipo (60 d\u00edas)");

      assertEquals(5, out.size());
      assertEquals("P1", out.get(0).get(0).id());
      assertTrue(out.get(1).isEmpty());
      assertEquals("P1", out.get(2).get(0).id());
      assertTrue(out.get(3).isEmpty());
      assertEquals("P1", out.get(4).get(0).id());
      proximity.verify(() -> com.etendoerp.go.schemaforge.ocr.InboxHistoryProximity.prepare(any()),
          times(1));
      verify(query, times(1)).list();
    }
  }

  @Test
  @DisplayName("blank descriptions or an empty history prepare nothing and a blank list asks the database nothing")
  void blankTermsOrAnEmptyHistoryPrepareNothing() {
    try (MockedStatic<com.etendoerp.go.schemaforge.ocr.InboxHistoryProximity> proximity =
        mockStatic(com.etendoerp.go.schemaforge.ocr.InboxHistoryProximity.class,
            org.mockito.Mockito.CALLS_REAL_METHODS)) {
      assertTrue(similar("V1", "", "   ").stream().allMatch(List::isEmpty));
      verify(query, never()).list();
      rows();
      assertTrue(similar("V1", "Alquiler (30 d\u00edas)").get(0).isEmpty());
      proximity.verify(() -> com.etendoerp.go.schemaforge.ocr.InboxHistoryProximity.prepare(any()),
          never());
    }
  }

  @Test
  @DisplayName("the identical-text history and the proximity query read the very same population (shared filter)")
  void bothQueriesShareTheSourceFilter() {
    rows();
    similar("V1", "Alquiler (30 d\u00edas)");
    String proximity = sql.getValue();
    PurchaseInvoiceProductHistory.find("V1", List.of("Alquiler"));
    String identical = sql.getValue();
    String from = " FROM c_invoiceline il";
    String to = "p.ad_org_id IN (:orgs)";
    String shared = proximity.substring(proximity.indexOf(from),
        proximity.indexOf(to) + to.length());
    assertTrue(identical.contains(shared), identical);
    assertTrue(shared.contains("i.docstatus IN ('CO', 'CL')") && shared.contains("p.isactive = 'Y'"));
  }
}
