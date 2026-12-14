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
 * All portions are Copyright © 2021–2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */

package com.etendoerp.go.schemaforge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.hibernate.Session;
import org.hibernate.query.Query;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.MockedStatic;
import org.openbravo.base.model.Entity;
import org.openbravo.base.model.ModelProvider;
import org.openbravo.base.model.Property;
import org.openbravo.base.session.OBPropertiesProvider;
import org.openbravo.base.weld.WeldUtils;
import org.openbravo.client.application.attachment.AttachImplementation;
import org.openbravo.client.application.attachment.AttachImplementationManager;
import org.openbravo.client.application.attachment.CoreAttachImplementation;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBCriteria;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.datamodel.Column;
import org.openbravo.model.ad.datamodel.Table;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.ad.utility.Attachment;
import org.openbravo.model.common.enterprise.Organization;
import org.openbravo.scheduling.ProcessLogger;
import org.openbravo.utility.cleanup.log.LogCleanUpConfig;

/**
 * The purge of discarded inbox documents (ETP-6361): the attachments of the rows the Log Clean Up
 * row selects are deleted through the attachment manager before the default cleaner deletes the
 * rows, with the very same conditions. The DAL, the model and the manager are mocked.
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxCleanEntity
 */
class InvoiceInboxCleanEntityTest {

  private static final String ENTITY = "ETGO_Incoming_Document";
  private static final String PARAMS_HQL =
      "delete from OBUIAPP_ParameterValue where file.id in (:ids)";
  private static final String ATTACHMENTS_HQL = "delete from ADAttachment where id in (:ids)";

  /**
   * Every bulk delete the session is asked for, by its HQL, each as its own query that answers
   * itself to {@code setParameterList} and reports two rows.
   */
  @SuppressWarnings("unchecked")
  private static Map<String, Query<Object>> stubDeletes(Session session) {
    Map<String, Query<Object>> deletes = new LinkedHashMap<>();
    when(session.createQuery(org.mockito.ArgumentMatchers.startsWith("delete from")))
        .thenAnswer(invocation -> {
          Query<Object> query = mock(Query.class, org.mockito.Mockito.RETURNS_SELF);
          when(query.executeUpdate()).thenReturn(2);
          deletes.put(invocation.getArgument(0), query);
          return query;
        });
    return deletes;
  }

  private static Query<Object> defaultDelete(Map<String, Query<Object>> deletes) {
    return deletes.entrySet().stream().filter(e -> e.getKey().startsWith("delete from " + ENTITY))
        .map(Map.Entry::getValue).findFirst().orElseThrow();
  }

  @Test
  @DisplayName("it selects the discarded rows older than the days, deletes their attachments, then the rows")
  @SuppressWarnings("unchecked")
  void attachmentsGoBeforeTheRows() {
    OBDal dal = mock(OBDal.class);
    Session session = mock(Session.class);
    when(dal.getSession()).thenReturn(session);
    Query<String> idQuery = mock(Query.class);
    when(idQuery.list()).thenReturn(List.of("D1", "D2"));
    when(session.createQuery(anyString(), eq(String.class))).thenReturn(idQuery);
    Map<String, Query<Object>> deletes = stubDeletes(session);

    Attachment first = mock(Attachment.class);
    when(first.getId()).thenReturn("A1");
    Attachment second = mock(Attachment.class);
    when(second.getId()).thenReturn("A2");
    OBCriteria<Attachment> criteria = mock(OBCriteria.class);
    when(criteria.list()).thenReturn(List.of(first, second));
    when(dal.createCriteria(Attachment.class)).thenReturn(criteria);
    AttachImplementationManager manager = mock(AttachImplementationManager.class);
    AttachImplementation handler = mock(AttachImplementation.class);
    when(manager.getHandler("Default")).thenReturn(handler);

    Entity entity = mock(Entity.class);
    when(entity.getName()).thenReturn(ENTITY);
    when(entity.getTableId()).thenReturn("TBL");
    Property discardedAt = mock(Property.class);
    when(discardedAt.getName()).thenReturn("discardedAt");
    Property created = mock(Property.class);
    when(created.getName()).thenReturn("creationDate");
    when(entity.getPropertyByColumnName("Discarded_At")).thenReturn(discardedAt);
    when(entity.getPropertyByColumnName("created")).thenReturn(created);
    ModelProvider provider = mock(ModelProvider.class);
    when(provider.getEntityByTableId("TBL")).thenReturn(entity);

    LogCleanUpConfig config = mock(LogCleanUpConfig.class);
    Table table = mock(Table.class);
    when(table.getId()).thenReturn("TBL");
    Column column = mock(Column.class);
    when(column.getDBColumnName()).thenReturn("Discarded_At");
    when(config.getTable()).thenReturn(table);
    when(config.getColumn()).thenReturn(column);
    when(config.getOlderThan()).thenReturn(90L);
    when(config.getHQLWhereClause()).thenReturn("status = 'DISCARDED'");
    Client client = mock(Client.class);
    when(client.getId()).thenReturn("0");
    Organization org = mock(Organization.class);
    ProcessLogger logger = mock(ProcessLogger.class);

    try (MockedStatic<OBDal> dalStatic = mockStatic(OBDal.class);
        MockedStatic<ModelProvider> modelStatic = mockStatic(ModelProvider.class);
        MockedStatic<WeldUtils> weld = mockStatic(WeldUtils.class);
        MockedStatic<OBContext> context = mockStatic(OBContext.class)) {
      dalStatic.when(OBDal::getInstance).thenReturn(dal);
      modelStatic.when(ModelProvider::getInstance).thenReturn(provider);
      weld.when(() -> WeldUtils.getInstanceFromStaticBeanManager(AttachImplementationManager.class))
          .thenReturn(manager);

      int deleted = new InvoiceInboxCleanEntity().clean(config, client, org, logger);

      assertEquals(2, deleted);
      // The attachments are listed and removed in admin mode, restored afterwards.
      context.verify(() -> OBContext.setAdminMode(false));
      context.verify(OBContext::restorePreviousMode);
    }
    verify(criteria).setFilterOnReadableClients(false);
    verify(criteria).setFilterOnReadableOrganization(false);

    ArgumentCaptor<String> hql = ArgumentCaptor.forClass(String.class);
    verify(session).createQuery(hql.capture(), eq(String.class));
    assertEquals("select id from ETGO_Incoming_Document where discardedAt < now() - 90"
        + " and (status = 'DISCARDED')", hql.getValue());
    // The files go first, then the metadata and attachment rows in bulk, then the default cleaner.
    InOrder order = inOrder(handler, deletes.get(PARAMS_HQL), deletes.get(ATTACHMENTS_HQL));
    order.verify(handler).deleteFile(first);
    order.verify(handler).deleteFile(second);
    order.verify(deletes.get(PARAMS_HQL)).executeUpdate();
    order.verify(deletes.get(ATTACHMENTS_HQL)).executeUpdate();
    verify(deletes.get(ATTACHMENTS_HQL)).setParameterList("ids", List.of("A1", "A2"));
    assertEquals(3, deletes.size(), "metadata, attachments and the rows");
    verify(dal, never()).remove(any(Attachment.class));
    verify(dal, never()).flush();
  }

  @Test
  @DisplayName("a failing attachment delete does not stop the purge: the others and the rows still go")
  @SuppressWarnings("unchecked")
  void aFailingAttachmentDoesNotStopThePurge() {
    OBDal dal = mock(OBDal.class);
    Session session = mock(Session.class);
    when(dal.getSession()).thenReturn(session);
    Query<String> idQuery = mock(Query.class);
    when(idQuery.list()).thenReturn(List.of("D1"));
    when(session.createQuery(anyString(), eq(String.class))).thenReturn(idQuery);
    Map<String, Query<Object>> deletes = stubDeletes(session);
    Attachment bad = mock(Attachment.class);
    when(bad.getId()).thenReturn("BAD");
    Attachment good = mock(Attachment.class);
    when(good.getId()).thenReturn("GOOD");
    OBCriteria<Attachment> criteria = mock(OBCriteria.class);
    when(criteria.list()).thenReturn(List.of(bad, good));
    when(dal.createCriteria(Attachment.class)).thenReturn(criteria);
    AttachImplementationManager manager = mock(AttachImplementationManager.class);
    AttachImplementation handler = mock(AttachImplementation.class);
    when(manager.getHandler("Default")).thenReturn(handler);
    doThrow(new IllegalStateException("disk")).when(handler).deleteFile(bad);

    Entity entity = mock(Entity.class);
    when(entity.getName()).thenReturn(ENTITY);
    when(entity.getTableId()).thenReturn("TBL");
    ModelProvider provider = mock(ModelProvider.class);
    when(provider.getEntityByTableId("TBL")).thenReturn(entity);
    LogCleanUpConfig config = mock(LogCleanUpConfig.class);
    Table table = mock(Table.class);
    when(table.getId()).thenReturn("TBL");
    when(config.getTable()).thenReturn(table);
    when(config.getOlderThan()).thenReturn(0L);
    Client client = mock(Client.class);
    when(client.getId()).thenReturn("0");

    try (MockedStatic<OBDal> dalStatic = mockStatic(OBDal.class);
        MockedStatic<ModelProvider> modelStatic = mockStatic(ModelProvider.class);
        MockedStatic<WeldUtils> weld = mockStatic(WeldUtils.class);
        MockedStatic<OBContext> context = mockStatic(OBContext.class)) {
      dalStatic.when(OBDal::getInstance).thenReturn(dal);
      modelStatic.when(ModelProvider::getInstance).thenReturn(provider);
      weld.when(() -> WeldUtils.getInstanceFromStaticBeanManager(AttachImplementationManager.class))
          .thenReturn(manager);

      assertEquals(2, new InvoiceInboxCleanEntity().clean(config, client,
          mock(Organization.class), mock(ProcessLogger.class)));
    }

    verify(handler).deleteFile(good);
    verify(deletes.get(ATTACHMENTS_HQL)).setParameterList("ids", List.of("GOOD"));
    verify(dal, never()).remove(any(Attachment.class));
    verify(defaultDelete(deletes)).executeUpdate();
  }

  @Test
  @DisplayName("nothing selected means no attachment manager and no attachment query")
  @SuppressWarnings("unchecked")
  void nothingSelectedTouchesNoAttachment() {
    OBDal dal = mock(OBDal.class);
    Session session = mock(Session.class);
    when(dal.getSession()).thenReturn(session);
    Query<String> idQuery = mock(Query.class);
    when(idQuery.list()).thenReturn(List.of());
    when(session.createQuery(anyString(), eq(String.class))).thenReturn(idQuery);
    Map<String, Query<Object>> deletes = stubDeletes(session);
    Entity entity = mock(Entity.class);
    when(entity.getName()).thenReturn(ENTITY);
    ModelProvider provider = mock(ModelProvider.class);
    when(provider.getEntityByTableId("TBL")).thenReturn(entity);
    LogCleanUpConfig config = mock(LogCleanUpConfig.class);
    Table table = mock(Table.class);
    when(table.getId()).thenReturn("TBL");
    when(config.getTable()).thenReturn(table);
    Client client = mock(Client.class);
    when(client.getId()).thenReturn("0");

    try (MockedStatic<OBDal> dalStatic = mockStatic(OBDal.class);
        MockedStatic<ModelProvider> modelStatic = mockStatic(ModelProvider.class);
        MockedStatic<WeldUtils> weld = mockStatic(WeldUtils.class);
        MockedStatic<OBContext> context = mockStatic(OBContext.class)) {
      dalStatic.when(OBDal::getInstance).thenReturn(dal);
      modelStatic.when(ModelProvider::getInstance).thenReturn(provider);

      assertEquals(2, new InvoiceInboxCleanEntity().clean(config, client,
          mock(Organization.class), mock(ProcessLogger.class)));

      weld.verifyNoInteractions();
    }

    verify(dal, never()).createCriteria(Attachment.class);
    assertEquals(1, deletes.size(), "only the default cleaner's delete");
  }

  @Test
  @DisplayName("the core handler's file is deleted from the folder the attachment recorded, not through the handler")
  @SuppressWarnings("unchecked")
  void theCoreHandlersFileIsDeletedByItsRecordedPath() throws Exception {
    java.nio.file.Path root = java.nio.file.Files.createTempDirectory("attach-purge");
    java.nio.file.Path folder = java.nio.file.Files.createDirectories(root.resolve("T1/ABC/DEF"));
    java.nio.file.Path stored = java.nio.file.Files.writeString(folder.resolve("invoice.pdf"), "x");
    java.nio.file.Path other = java.nio.file.Files.writeString(folder.resolve("other.pdf"), "y");
    OBDal dal = mock(OBDal.class);
    Session session = mock(Session.class);
    when(dal.getSession()).thenReturn(session);
    Query<String> idQuery = mock(Query.class);
    when(idQuery.list()).thenReturn(List.of("D1"));
    when(session.createQuery(anyString(), eq(String.class))).thenReturn(idQuery);
    Map<String, Query<Object>> deletes = stubDeletes(session);
    Attachment attachment = mock(Attachment.class);
    when(attachment.getId()).thenReturn("A1");
    when(attachment.getPath()).thenReturn("T1/ABC/DEF");
    when(attachment.getName()).thenReturn("invoice.pdf");
    OBCriteria<Attachment> criteria = mock(OBCriteria.class);
    when(criteria.list()).thenReturn(List.of(attachment));
    when(dal.createCriteria(Attachment.class)).thenReturn(criteria);
    AttachImplementationManager manager = mock(AttachImplementationManager.class);
    CoreAttachImplementation core = mock(CoreAttachImplementation.class);
    when(manager.getHandler("Default")).thenReturn(core);
    Entity entity = mock(Entity.class);
    when(entity.getName()).thenReturn(ENTITY);
    ModelProvider provider = mock(ModelProvider.class);
    when(provider.getEntityByTableId("TBL")).thenReturn(entity);
    LogCleanUpConfig config = mock(LogCleanUpConfig.class);
    Table table = mock(Table.class);
    when(table.getId()).thenReturn("TBL");
    when(config.getTable()).thenReturn(table);
    Client client = mock(Client.class);
    when(client.getId()).thenReturn("0");
    java.util.Properties properties = new java.util.Properties();
    properties.setProperty("attach.path", root.toString());
    OBPropertiesProvider propertiesProvider = mock(OBPropertiesProvider.class);
    when(propertiesProvider.getOpenbravoProperties()).thenReturn(properties);

    try (MockedStatic<OBDal> dalStatic = mockStatic(OBDal.class);
        MockedStatic<ModelProvider> modelStatic = mockStatic(ModelProvider.class);
        MockedStatic<WeldUtils> weld = mockStatic(WeldUtils.class);
        MockedStatic<OBContext> context = mockStatic(OBContext.class);
        MockedStatic<OBPropertiesProvider> props = mockStatic(OBPropertiesProvider.class)) {
      dalStatic.when(OBDal::getInstance).thenReturn(dal);
      modelStatic.when(ModelProvider::getInstance).thenReturn(provider);
      props.when(OBPropertiesProvider::getInstance).thenReturn(propertiesProvider);
      weld.when(() -> WeldUtils.getInstanceFromStaticBeanManager(AttachImplementationManager.class))
          .thenReturn(manager);

      new InvoiceInboxCleanEntity().clean(config, client, mock(Organization.class),
          mock(ProcessLogger.class));
    }

    assertFalse(java.nio.file.Files.exists(stored), "the attachment's file is deleted");
    assertTrue(java.nio.file.Files.exists(other), "a sibling file is left alone");
    verify(core, never()).deleteFile(attachment);
    verify(deletes.get(ATTACHMENTS_HQL)).executeUpdate();
  }

  @Test
  @DisplayName("a failing bulk delete of the attachment rows is reported and the rows are still purged")
  @SuppressWarnings("unchecked")
  void aFailingAttachmentRowDeleteDoesNotAbortThePurge() {
    OBDal dal = mock(OBDal.class);
    Session session = mock(Session.class);
    when(dal.getSession()).thenReturn(session);
    Query<String> idQuery = mock(Query.class);
    when(idQuery.list()).thenReturn(List.of("D1"));
    when(session.createQuery(anyString(), eq(String.class))).thenReturn(idQuery);
    Map<String, Query<Object>> deletes = new LinkedHashMap<>();
    when(session.createQuery(org.mockito.ArgumentMatchers.startsWith("delete from")))
        .thenAnswer(invocation -> {
          String hql = invocation.getArgument(0);
          Query<Object> query = mock(Query.class, org.mockito.Mockito.RETURNS_SELF);
          if (hql.contains("ADAttachment")) {
            when(query.executeUpdate()).thenThrow(new IllegalStateException("fk"));
          } else {
            when(query.executeUpdate()).thenReturn(1);
          }
          deletes.put(hql, query);
          return query;
        });
    Attachment attachment = mock(Attachment.class);
    when(attachment.getId()).thenReturn("A1");
    OBCriteria<Attachment> criteria = mock(OBCriteria.class);
    when(criteria.list()).thenReturn(List.of(attachment));
    when(dal.createCriteria(Attachment.class)).thenReturn(criteria);
    AttachImplementationManager manager = mock(AttachImplementationManager.class);
    AttachImplementation handler = mock(AttachImplementation.class);
    when(manager.getHandler("Default")).thenReturn(handler);
    Entity entity = mock(Entity.class);
    when(entity.getName()).thenReturn(ENTITY);
    when(entity.getTableId()).thenReturn("TBL");
    ModelProvider provider = mock(ModelProvider.class);
    when(provider.getEntityByTableId("TBL")).thenReturn(entity);
    LogCleanUpConfig config = mock(LogCleanUpConfig.class);
    Table table = mock(Table.class);
    when(table.getId()).thenReturn("TBL");
    when(config.getTable()).thenReturn(table);
    Client client = mock(Client.class);
    when(client.getId()).thenReturn("0");
    ProcessLogger logger = mock(ProcessLogger.class);

    try (MockedStatic<OBDal> dalStatic = mockStatic(OBDal.class);
        MockedStatic<ModelProvider> modelStatic = mockStatic(ModelProvider.class);
        MockedStatic<WeldUtils> weld = mockStatic(WeldUtils.class);
        MockedStatic<OBContext> context = mockStatic(OBContext.class)) {
      dalStatic.when(OBDal::getInstance).thenReturn(dal);
      modelStatic.when(ModelProvider::getInstance).thenReturn(provider);
      weld.when(() -> WeldUtils.getInstanceFromStaticBeanManager(AttachImplementationManager.class))
          .thenReturn(manager);

      assertEquals(1, new InvoiceInboxCleanEntity().clean(config, client,
          mock(Organization.class), logger));
    }

    verify(handler).deleteFile(attachment);
    verify(defaultDelete(deletes)).executeUpdate();
    verify(logger).log(org.mockito.ArgumentMatchers.contains("Could not delete the attachments"));
    verify(dal, never()).flush();
  }
}
