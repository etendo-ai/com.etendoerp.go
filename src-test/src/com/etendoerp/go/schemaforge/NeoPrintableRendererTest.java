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
 * All portions are Copyright (C) 2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */
package com.etendoerp.go.schemaforge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Set;

import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.openbravo.base.model.Entity;
import org.openbravo.base.model.ModelProvider;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.access.Role;
import org.openbravo.model.ad.access.User;
import org.openbravo.model.ad.datamodel.Table;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.ad.ui.Tab;
import org.openbravo.model.common.enterprise.Organization;
import org.openbravo.model.common.invoice.Invoice;

import com.etendoerp.go.schemaforge.data.SFEntity;
import com.etendoerp.go.schemaforge.data.SFSpec;
import com.etendoerp.go.schemaforge.util.NeoAccessHelper;

/**
 * ETP-6013 — the server-side render and store of a printable, and the file name it stores under.
 * Collaborators (template source, jsreport, builders) are injected; the attachment store and the
 * role checks are static and mocked.
 *
 * @covers com.etendoerp.go.schemaforge.NeoPrintableRenderer
 */
@DisplayName("ETP-6013 — NeoPrintableRenderer")
class NeoPrintableRendererTest {

  private static final String RECORD = "BF1D5905BBF344B1BC7CB8FEB0DF9CB4";
  private static final String PRINTED = "{\"pdf\":{\"source\":\"rendered\","
      + "\"print\":{\"document\":\"sales-invoice\"},\"reason\":\"server-side render\"}}";

  private MockedStatic<NeoPrintableReads> reads;
  private MockedStatic<NeoAccessHelper> access;
  private MockedStatic<NeoAttachmentAuthorizer> authorizer;
  private MockedStatic<OBContext> contexts;
  private MockedStatic<OBDal> databases;
  private MockedStatic<ModelProvider> models;
  private OBContext caller;
  private NeoPrintableTemplates templates;
  private NeoJsreportClient jsreport;
  private NeoPrintableDataBuilder builder;
  private SFSpec spec;
  private SFEntity entity;

  @BeforeEach
  void setUp() throws Exception {
    System.setProperty(NeoJsreportClient.URL_PROPERTY, "http://localhost:5488");
    System.setProperty(NeoJsreportClient.USER_PROPERTY, "renderer");
    System.setProperty(NeoJsreportClient.PASSWORD_PROPERTY, "fixture");
    System.setProperty(NeoPrintableTemplates.URL_PROPERTY, "http://localhost:3100/printables");
    templates = mock(NeoPrintableTemplates.class);
    jsreport = mock(NeoJsreportClient.class);
    builder = mock(NeoPrintableDataBuilder.class);
    when(builder.document()).thenReturn("sales-invoice");
    when(builder.headerEntity()).thenReturn("header");
    reads = mockStatic(NeoPrintableReads.class);
    reads.when(() -> NeoPrintableReads.visibleInTab("sales-invoice", "header", RECORD))
        .thenReturn(true);
    when(builder.storesFor("CO")).thenReturn(true);
    when(builder.documentNo(any())).thenReturn("FV/2026 001");
    spec = mock(SFSpec.class);
    when(spec.getName()).thenReturn("sales-invoice");
    Table table = mock(Table.class);
    when(table.getId()).thenReturn("318");
    when(table.getDBTableName()).thenReturn("C_Invoice");
    Tab tab = mock(Tab.class);
    when(tab.getTable()).thenReturn(table);
    when(tab.getId()).thenReturn("263");
    entity = mock(SFEntity.class);
    when(entity.getMCPConfig()).thenReturn(PRINTED);
    when(entity.getName()).thenReturn("header");
    when(entity.getADTab()).thenReturn(tab);
    when(entity.getId()).thenReturn("ENTITY1");
    when(entity.getETGOSFSpec()).thenReturn(spec);
    when(entity.isActive()).thenReturn(true);
    when(entity.isIncluded()).thenReturn(true);
    when(spec.isActive()).thenReturn(true);
    when(entity.isGet()).thenReturn(true);
    when(entity.isGetByID()).thenReturn(true);
    mockInvoiceOwnership();
  }

  /** Use the real attachment and tenant policies with a readable, initially writable invoice. */
  private void mockInvoiceOwnership() {
    contexts = mockStatic(OBContext.class);
    caller = mock(OBContext.class);
    contexts.when(OBContext::getOBContext).thenReturn(caller);
    Client client = mock(Client.class);
    when(client.getId()).thenReturn("CLIENT");
    Organization org = mock(Organization.class);
    when(org.getId()).thenReturn("ORG");
    when(caller.getUser()).thenReturn(mock(User.class));
    when(caller.getRole()).thenReturn(mock(Role.class));
    when(caller.getCurrentClient()).thenReturn(client);
    when(caller.getCurrentOrganization()).thenReturn(org);
    when(caller.getReadableClients()).thenReturn(new String[] { "CLIENT" });
    when(caller.getReadableOrganizations()).thenReturn(new String[] { "ORG" });
    when(caller.getWritableOrganizations()).thenReturn(Set.of("ORG"));
    models = mockStatic(ModelProvider.class);
    ModelProvider model = mock(ModelProvider.class);
    models.when(ModelProvider::getInstance).thenReturn(model);
    Entity invoiceEntity = mock(Entity.class);
    when(invoiceEntity.getName()).thenReturn(Invoice.ENTITY_NAME);
    when(model.getEntityByTableId("318")).thenReturn(invoiceEntity);
    databases = mockStatic(OBDal.class);
    OBDal dal = mock(OBDal.class);
    databases.when(OBDal::getInstance).thenReturn(dal);
    when(dal.get(SFEntity.class, "ENTITY1")).thenReturn(entity);
    Invoice invoice = mock(Invoice.class);
    when(invoice.isActive()).thenReturn(true);
    when(invoice.getClient()).thenReturn(client);
    when(invoice.getOrganization()).thenReturn(org);
    when(dal.get(Invoice.ENTITY_NAME, RECORD)).thenReturn(invoice);
    access = mockStatic(NeoAccessHelper.class);
    access.when(() -> NeoAccessHelper.hasWindowAccessForSpec(spec, "GET")).thenReturn(true);
    access.when(() -> NeoAccessHelper.hasWindowAccessForSpec(spec, "POST")).thenReturn(true);
    authorizer = mockStatic(NeoAttachmentAuthorizer.class);
    authorizer.when(() -> NeoAttachmentAuthorizer.hasEntityAccess(caller, invoiceEntity,
        NeoAttachmentAuthorizer.Access.WRITE)).thenReturn(true);
    authorizer.when(() -> NeoAttachmentAuthorizer.canAccessParent("318", RECORD,
        NeoAttachmentAuthorizer.Access.WRITE)).thenCallRealMethod();
  }

  @AfterEach
  void tearDown() {
    authorizer.close();
    access.close();
    databases.close();
    models.close();
    contexts.close();
    reads.close();
    System.clearProperty(NeoJsreportClient.URL_PROPERTY);
    System.clearProperty(NeoJsreportClient.USER_PROPERTY);
    System.clearProperty(NeoJsreportClient.PASSWORD_PROPERTY);
    System.clearProperty(NeoPrintableTemplates.URL_PROPERTY);
  }

  private NeoPrintableRenderer renderer() {
    return renderer(null);
  }

  /** A renderer that sees {@code mainName} as the record's current main attachment (null: none). */
  private NeoPrintableRenderer renderer(String mainName) {
    return new NeoPrintableRenderer(templates, jsreport, () -> List.of(builder),
        (tableId, recordId) -> mainName);
  }

  private static NeoPrintableTemplates.Template template() throws Exception {
    JSONObject m = new JSONObject().put("manifestVersion", 1).put("document", "sales-invoice")
        .put("template", new JSONObject().put("content", "<html/>").put("recipe", "chrome-pdf"))
        .put("helpers", "function f() {}")
        .put("helperPlaceholders", new JSONObject().put("thousandsSeparator", "@@T@@")
            .put("decimalSeparator", "@@D@@").put("rateDecimals", "@@R@@"))
        .put("labels", new JSONObject().put("es_ES", new JSONObject().put("title", "Factura")));
    return NeoPrintableTemplates.Template.parse("sales-invoice", m.toString());
  }

  @Test
  @DisplayName("an entity without pdf.print, or a declared key no builder fills, is not printable")
  void notPrintable() {
    SFEntity undeclared = mock(SFEntity.class);
    assertEquals(NeoPrintableRenderer.Outcome.NOT_PRINTABLE,
        renderer().renderAndStore(spec, undeclared, RECORD, "CO", "es_ES"));
    when(builder.document()).thenReturn("sales-order");
    assertEquals(NeoPrintableRenderer.Outcome.NOT_PRINTABLE,
        renderer().renderAndStore(spec, entity, RECORD, "CO", "es_ES"));
  }

  @Test
  @DisplayName("a status the builder stores nothing for (a draft) renders nothing")
  void notForStatus() throws Exception {
    assertEquals(NeoPrintableRenderer.Outcome.NOT_FOR_STATUS,
        renderer().renderAndStore(spec, entity, RECORD, "DR", "es_ES"));
    verify(templates, never()).get(anyString());
  }

  @Test
  @DisplayName("D23: a role that cannot write the document's attachments never stores")
  void readOnlyTierNeverStores() throws Exception {
    access.when(() -> NeoAccessHelper.hasWindowAccessForSpec(spec, "POST")).thenReturn(false);

    assertEquals(NeoPrintableRenderer.Outcome.NOT_ALLOWED,
        renderer().renderAndStore(spec, entity, RECORD, "CO", "es_ES"));
    verify(templates, never()).get(anyString());
  }

  @Test
  void readOnlyOrganizationAllowsCachedReadsButNeverPreparesAReplacement() throws Exception {
    when(caller.getWritableOrganizations()).thenReturn(Set.of());
    try (MockedStatic<NeoAttachmentStore> store = mockStatic(NeoAttachmentStore.class)) {
      NeoAttachmentTarget readable = NeoAttachmentTarget.resolve(spec, entity, RECORD, false);
      assertNotNull(readable);
      assertEquals(NeoPrintableRenderer.Outcome.NOT_ALLOWED,
          renderer().prepare(spec, entity, RECORD, "CO", readable).getOutcome());
      assertEquals(NeoPrintableRenderer.Outcome.NOT_ALLOWED,
          renderer().renderAndStore(spec, entity, RECORD, "CO", "es_ES"));
      verify(builder, never()).build(anyString());
      verify(jsreport, never()).render(any());
      store.verifyNoInteractions();
    }
  }

  @Test
  void organizationWriteRevokedDuringRenderBlocksWorkerAndDirectStore() throws Exception {
    when(builder.build(RECORD)).thenReturn(new JSONObject());
    when(templates.get("sales-invoice")).thenReturn(template());
    when(jsreport.render(any())).thenReturn("%PDF-1.7".getBytes());
    try (MockedStatic<NeoAttachmentStore> store = mockStatic(NeoAttachmentStore.class)) {
      NeoAttachmentTarget readable = NeoAttachmentTarget.resolve(spec, entity, RECORD, false);
      NeoPrintableRenderer.Prepared prepared = renderer().prepare(spec, entity, RECORD, "CO", readable);
      assertNull(prepared.getOutcome());
      byte[] pdf = renderer().renderPdf(prepared, "es_ES");
      when(caller.getWritableOrganizations()).thenReturn(Set.of());
      NeoAttachmentTarget freshRead = NeoAttachmentTarget.resolve(spec, entity, RECORD, false);
      assertEquals(NeoPrintableRenderer.Outcome.NOT_ALLOWED,
          renderer().store(prepared, pdf, freshRead));
      assertEquals(NeoPrintableRenderer.Outcome.NOT_ALLOWED, renderer().store(prepared, pdf));
      store.verifyNoInteractions();
    }
  }

  @Test
  void missingCallerCannotAcquireAnImplicitAdminContext() throws Exception {
    when(builder.build(RECORD)).thenReturn(new JSONObject());
    NeoPrintableRenderer.Prepared prepared = renderer().prepare(spec, entity, RECORD, "CO");
    assertNull(prepared.getOutcome());
    contexts.when(OBContext::getOBContext).thenReturn(null);
    contexts.clearInvocations();
    try (MockedStatic<NeoAttachmentStore> store = mockStatic(NeoAttachmentStore.class)) {
      assertEquals(NeoPrintableRenderer.Outcome.NOT_ALLOWED,
          renderer().prepare(spec, entity, RECORD, "CO").getOutcome());
      assertEquals(NeoPrintableRenderer.Outcome.NOT_ALLOWED,
          renderer().store(prepared, "%PDF-1.7".getBytes()));
      contexts.verify(() -> OBContext.setAdminMode(true), never());
      store.verifyNoInteractions();
    }
  }

  @Test
  void aFreshReadDoesNotBypassRevokedWindowOrTableWrites() throws Exception {
    when(builder.build(RECORD)).thenReturn(new JSONObject());
    try (MockedStatic<NeoAttachmentStore> store = mockStatic(NeoAttachmentStore.class)) {
      NeoPrintableRenderer.Prepared prepared = renderer().prepare(spec, entity, RECORD, "CO");
      assertNull(prepared.getOutcome());
      NeoAttachmentTarget freshRead = NeoAttachmentTarget.resolve(spec, entity, RECORD, false);
      byte[] pdf = "%PDF-1.7".getBytes();
      access.when(() -> NeoAccessHelper.hasWindowAccessForSpec(spec, "POST")).thenReturn(false);
      assertEquals(NeoPrintableRenderer.Outcome.NOT_ALLOWED,
          renderer().store(prepared, pdf, freshRead));
      access.when(() -> NeoAccessHelper.hasWindowAccessForSpec(spec, "POST")).thenReturn(true);
      authorizer.when(() -> NeoAttachmentAuthorizer.checkWrite("318"))
          .thenReturn(NeoResponse.error(403, "denied"));
      assertEquals(NeoPrintableRenderer.Outcome.NOT_ALLOWED,
          renderer().store(prepared, pdf, freshRead));
      store.verifyNoInteractions();
    }
  }

  @Test
  void changedTabCannotReceiveAnAlreadyRenderedAttachment() throws Exception {
    when(builder.build(RECORD)).thenReturn(new JSONObject());
    try (MockedStatic<NeoAttachmentStore> store = mockStatic(NeoAttachmentStore.class)) {
      NeoPrintableRenderer.Prepared prepared = renderer().prepare(spec, entity, RECORD, "CO");
      assertNull(prepared.getOutcome());
      when(entity.getADTab().getId()).thenReturn("OTHER");
      NeoAttachmentTarget freshRead = NeoAttachmentTarget.resolve(spec, entity, RECORD, false);
      assertEquals(NeoPrintableRenderer.Outcome.NOT_ALLOWED,
          renderer().store(prepared, "%PDF-1.7".getBytes(), freshRead));
      store.verifyNoInteractions();
    }
  }

  @Test
  void inaccessibleWindowBlocksDataAndAChangeDuringRenderBlocksStorage() throws Exception {
    reads.when(() -> NeoPrintableReads.visibleInTab("sales-invoice", "header", RECORD))
        .thenReturn(false, true, false);
    when(builder.build(RECORD)).thenReturn(new JSONObject().put("documentNo", "FV-001"));
    try (MockedStatic<NeoAttachmentStore> store = mockStatic(NeoAttachmentStore.class)) {
      assertEquals(NeoPrintableRenderer.Outcome.NOT_ALLOWED,
          renderer().renderAndStore(spec, entity, RECORD, "CO", "es_ES"));
      verify(builder, never()).build(anyString());
      verify(jsreport, never()).render(any());
      NeoPrintableRenderer.Prepared prepared = renderer().prepare(spec, entity, RECORD, "CO");
      assertNull(prepared.getOutcome());
      assertEquals(NeoPrintableRenderer.Outcome.NOT_ALLOWED,
          renderer().store(prepared, "%PDF-example".getBytes()));
      store.verifyNoInteractions();
    }
  }

  @Test
  @DisplayName("a render is stored as the main attachment, named like the SPA's send names it")
  void storedAsMainAttachment() throws Exception {
    NeoPrintableTemplates.Template template = template();
    when(templates.get("sales-invoice")).thenReturn(template);
    when(builder.build(RECORD)).thenReturn(new JSONObject().put("documentNo", "FV/2026 001"));
    when(jsreport.render(any())).thenReturn("%PDF-1.7".getBytes());
    NeoResponse created = NeoResponse.created(new JSONObject());
    try (MockedStatic<NeoAttachmentStore> store = mockStatic(NeoAttachmentStore.class)) {
      store.when(() -> NeoAttachmentStore.store(any())).thenReturn(created);

      assertEquals(NeoPrintableRenderer.Outcome.STORED,
          renderer().renderAndStore(spec, entity, RECORD, "CO", "es_ES"));

      store.verify(() -> NeoAttachmentStore.store(org.mockito.ArgumentMatchers.argThat(
          upload -> "C_Invoice".equals(upload.getTableName()) && RECORD.equals(upload.getRecordId())
              && "sales-invoice-FV-2026-001.pdf".equals(upload.getFileName())
              && upload.isMarkAsMain())));
    }
  }

  @Test
  @DisplayName("the current main attachment: none or an Etendo-named PDF is replaced, a person's own file never")
  void neverReplacesAForeignMainAttachment() throws Exception {
    when(templates.get("sales-invoice")).thenReturn(template());
    when(builder.build(RECORD)).thenReturn(new JSONObject().put("documentNo", "FV/2026 001"));
    when(jsreport.render(any())).thenReturn("%PDF-1.7".getBytes());
    NeoResponse created = NeoResponse.created(new JSONObject());
    Object[][] cases = {
        // current main file name                    expected outcome                          stores?
        {null,                                       NeoPrintableRenderer.Outcome.STORED,       true},
        {"sales-invoice-FV-2026-001.pdf",            NeoPrintableRenderer.Outcome.STORED,       true},
        {"sales-invoice-" + RECORD + ".pdf",         NeoPrintableRenderer.Outcome.STORED,       true},
        {RECORD + ".pdf",                            NeoPrintableRenderer.Outcome.STORED,       true},
        {"devolucion_firmada_cliente.pdf",           NeoPrintableRenderer.Outcome.FOREIGN_MAIN, false},
        {"sales-invoice-FV-2026-002.pdf",            NeoPrintableRenderer.Outcome.FOREIGN_MAIN, false},
    };
    for (Object[] row : cases) {
      String mainName = (String) row[0];
      try (MockedStatic<NeoAttachmentStore> store = mockStatic(NeoAttachmentStore.class)) {
        store.when(() -> NeoAttachmentStore.store(any())).thenReturn(created);

        assertEquals(row[1], renderer(mainName).renderAndStore(spec, entity, RECORD, "CO", "es_ES"),
            String.valueOf(mainName));

        store.verify(() -> NeoAttachmentStore.store(any()),
            Boolean.TRUE.equals(row[2]) ? org.mockito.Mockito.times(1) : never());
      }
    }
    // a skipped document is not even rendered: jsreport ran once per stored case only
    verify(jsreport, org.mockito.Mockito.times(4)).render(any());
  }

  @Test
  @DisplayName("the phases: prepare reads only, renderPdf needs no database, store re-checks the main file")
  void phasesRunSeparately() throws Exception {
    when(templates.get("sales-invoice")).thenReturn(template());
    when(builder.build(RECORD)).thenReturn(new JSONObject().put("documentNo", "FV/2026 001"));
    when(jsreport.render(any())).thenReturn("%PDF-1.7".getBytes());
    NeoResponse created = NeoResponse.created(new JSONObject());
    try (MockedStatic<NeoAttachmentStore> store = mockStatic(NeoAttachmentStore.class)) {
      store.when(() -> NeoAttachmentStore.store(any())).thenReturn(created);

      NeoPrintableRenderer.Prepared prepared =
          renderer().prepare(spec, entity, RECORD, "CO");
      assertNull(prepared.getOutcome());
      verify(jsreport, never()).render(any());
      verify(templates, never()).get(anyString());

      byte[] pdf = renderer().renderPdf(prepared, "es_ES");
      assertNotNull(pdf);
      store.verify(() -> NeoAttachmentStore.store(any()), never());

      assertEquals(NeoPrintableRenderer.Outcome.STORED, renderer().store(prepared, pdf));
      // the main attachment became a person's file while rendering
      assertEquals(NeoPrintableRenderer.Outcome.FOREIGN_MAIN,
          renderer("devolucion_firmada_cliente.pdf").store(prepared, pdf));
      store.verify(() -> NeoAttachmentStore.store(any()), org.mockito.Mockito.times(1));
    }
  }

  @Test
  @DisplayName("the phases fail apart: a store over HTTP 300, a jsreport error or a manifest error")
  void phaseFailures() throws Exception {
    when(templates.get("sales-invoice")).thenReturn(template());
    when(builder.build(RECORD)).thenReturn(new JSONObject().put("documentNo", "FV/2026 001"));
    when(jsreport.render(any())).thenReturn("%PDF-1.7".getBytes());
    try (MockedStatic<NeoAttachmentStore> store = mockStatic(NeoAttachmentStore.class)) {
      NeoPrintableRenderer.Prepared prepared = renderer().prepare(spec, entity, RECORD, "CO");
      assertNull(prepared.getOutcome());

      store.when(() -> NeoAttachmentStore.store(any())).thenReturn(NeoResponse.error(500, "boom"));
      assertEquals(NeoPrintableRenderer.Outcome.FAILED,
          renderer().store(prepared, "%PDF".getBytes()));

      when(jsreport.render(any())).thenThrow(new NeoJsreportClient.RenderException("502"));
      assertEquals(0, renderer().renderPdf(prepared, "es_ES").length);
      when(templates.get("sales-invoice")).thenThrow(
          new NeoPrintableTemplates.ManifestException("manifest"));
      assertEquals(0, renderer().renderPdf(prepared, "es_ES").length);
    }
  }

  @Test
  @DisplayName("a failed render stores nothing and says FAILED, never throws")
  void failedRenderStoresNothing() throws Exception {
    when(templates.get("sales-invoice")).thenReturn(template());
    when(builder.build(RECORD)).thenReturn(new JSONObject());
    when(jsreport.render(any())).thenThrow(new NeoJsreportClient.RenderException("jsreport answered 502"));
    try (MockedStatic<NeoAttachmentStore> store = mockStatic(NeoAttachmentStore.class)) {

      assertEquals(NeoPrintableRenderer.Outcome.FAILED,
          renderer().renderAndStore(spec, entity, RECORD, "CO", "es_ES"));
      store.verify(() -> NeoAttachmentStore.store(any()), never());
    }
  }

  @Test
  @DisplayName("previewFileName mirrors buildPreviewFileName: safe characters, collapsed dashes, fallbacks")
  void previewFileName() {
    assertEquals("sales-invoice-FV-2026-001.pdf",
        NeoPrintableRenderer.previewFileName("sales-invoice", "FV/2026 001", RECORD));
    assertEquals("sales-invoice-" + RECORD + ".pdf",
        NeoPrintableRenderer.previewFileName("sales-invoice", null, RECORD));
    assertEquals("sales-invoice-" + RECORD + ".pdf",
        NeoPrintableRenderer.previewFileName("sales-invoice", "///", RECORD));
    assertEquals("document-A.B_1.pdf", NeoPrintableRenderer.previewFileName("  ", "A.B_1", RECORD));
  }

  @Test
  @DisplayName("the builder whose declared key matches is chosen; none matches is null")
  void builderFor() {
    assertEquals(builder, renderer().builderFor("sales-invoice"));
    assertNull(renderer().builderFor("goods-shipment"));
  }
}
