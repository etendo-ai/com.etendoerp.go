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

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import javax.enterprise.context.ApplicationScoped;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hibernate.Session;
import org.hibernate.criterion.Restrictions;
import org.openbravo.base.model.Entity;
import org.openbravo.base.exception.OBException;
import org.openbravo.base.session.OBPropertiesProvider;
import org.openbravo.base.model.ModelProvider;
import org.openbravo.base.weld.WeldUtils;
import org.openbravo.client.application.ParameterValue;
import org.openbravo.client.application.attachment.AttachImplementation;
import org.openbravo.client.application.attachment.AttachImplementationManager;
import org.openbravo.client.application.attachment.CoreAttachImplementation;
import org.openbravo.client.kernel.ComponentProvider.Qualifier;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBCriteria;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.ad.utility.Attachment;
import org.openbravo.model.common.enterprise.Organization;
import org.openbravo.scheduling.ProcessLogger;
import org.openbravo.utility.cleanup.log.CleanEntity;
import org.openbravo.utility.cleanup.log.LogCleanUpConfig;

import com.etendoerp.go.schemaforge.data.IncomingDocument;

/**
 * ETP-6361 — the purge of discarded invoice inbox documents, as the Log Clean Up utility's cleaner
 * of {@code ETGO_Incoming_Document}. The configuration row (table {@code ETGO_INCOMING_DOCUMENT},
 * column {@code DISCARDED_AT}, 90 days, {@code status = 'DISCARDED'}, id
 * {@code BF500BA6669D4054A6CA0474E86D0F23}) is shipped as reference data of this module (dataset
 * "Invoice Inbox Discarded Documents Purge",
 * {@code referencedata/standard/Invoice_Inbox_Discarded_Documents_Purge.xml}); the
 * work is the default cleaner's, plus one thing it cannot do: the default cleaner is a
 * bulk {@code delete} in HQL, which never reaches the attachment manager, so the files of the
 * document would stay on disk and in {@code C_File} for ever. This cleaner first deletes the
 * attachments (row and file) of the rows the configuration selects, then lets the default cleaner
 * delete the rows.
 *
 * <p>The WHOLE row is deleted, including {@code CURRENT_DATA} and {@code EXTRACTED_DATA}; no audit
 * of it is kept (decision 19 of the inbox plan). A row that is not {@code DISCARDED}, or whose
 * {@code DISCARDED_AT} is not older than the configured days, is never selected. Selecting the ids
 * uses the very same conditions as the default cleaner (age on the configured column, the
 * configured extra clause, and the client and organization of the run).</p>
 *
 * <p>A failure deleting one attachment is logged and does not stop the purge: its row is deleted
 * with the others and the file is orphaned, which costs space and nothing else.</p>
 */
@ApplicationScoped
@Qualifier(IncomingDocument.ENTITY_NAME)
public class InvoiceInboxCleanEntity extends CleanEntity {

  private static final Logger log = LogManager.getLogger(InvoiceInboxCleanEntity.class);
  private static final int CHUNK = 500;
  private static final String DEFAULT_METHOD = "Default";
  private static final String ATTACH_PATH = "attach.path";

  @Override
  public int clean(LogCleanUpConfig config, Client client, Organization org,
      ProcessLogger bgLogger) {
    try {
      int removed = deleteAttachmentsAsAdmin(config, client, org);
      String message = "Deleted " + removed + " attachments of discarded inbox documents";
      log.debug(message);
      bgLogger.log(message + "\n");
    } catch (RuntimeException e) {
      // The rows are still purged: an orphaned file costs space, a kept row costs the retention.
      log.error("Invoice inbox purge: the attachments could not be listed", e);
      bgLogger.log("Could not delete the attachments of the inbox documents: " + e.getMessage()
          + "\n");
    }
    return super.clean(config, client, org, bgLogger);
  }

  /**
   * The cleaner runs in the system context, which neither reads nor writes the tenants' attachments
   * through the DAL (the default cleaner's bulk HQL delete is not subject to that): the attachments
   * are listed and removed in admin mode, scoped by the ids the configuration selected.
   */
  private int deleteAttachmentsAsAdmin(LogCleanUpConfig config, Client client, Organization org) {
    OBContext.setAdminMode(false);
    try {
      return deleteAttachments(config, client, org);
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /**
   * The attachments of the rows the configuration selects: the stored file goes through the
   * attachment method's handler and the {@code C_File} rows by bulk statements after the file
   * loop. {@link AttachImplementationManager#delete} does the same through the DAL after one check
   * this cleaner cannot pass: it refuses an attachment whose record's organization the context
   * cannot read, and the system role the cleanup runs as reads only organization 0.
   */
  private int deleteAttachments(LogCleanUpConfig config, Client client, Organization org) {
    Entity entity = ModelProvider.getInstance().getEntityByTableId(config.getTable().getId());
    List<String> ids = selectedIds(config, entity, client, org);
    AttachImplementationManager manager = ids.isEmpty() ? null
        : WeldUtils.getInstanceFromStaticBeanManager(AttachImplementationManager.class);
    int removed = 0;
    for (int from = 0; from < ids.size(); from += CHUNK) {
      List<String> chunk = ids.subList(from, Math.min(ids.size(), from + CHUNK));
      OBCriteria<Attachment> criteria = OBDal.getInstance().createCriteria(Attachment.class);
      criteria.setFilterOnReadableClients(false);
      criteria.setFilterOnReadableOrganization(false);
      criteria.add(Restrictions.eq(Attachment.PROPERTY_TABLE + ".id", entity.getTableId()));
      criteria.add(Restrictions.in(Attachment.PROPERTY_RECORD, chunk));
      List<String> deletedFiles = new ArrayList<>();
      for (Attachment attachment : new ArrayList<>(criteria.list())) {
        try {
          deleteStoredFile(handlerOf(manager, attachment), attachment);
          deletedFiles.add(attachment.getId());
        } catch (RuntimeException e) {
          log.warn("Invoice inbox purge: attachment {} could not be deleted: {}",
              attachment.getId(), e.getMessage());
        }
      }
      removed += deleteAttachmentRows(deletedFiles);
    }
    return removed;
  }

  /**
   * The rows of the attachments whose file is gone, in two bulk statements after the file loop (the
   * attachment's metadata first): a failing statement per attachment must not abort the run after
   * files were already removed from disk, and the default cleaner it precedes is a bulk delete too.
   */
  private static int deleteAttachmentRows(List<String> attachmentIds) {
    if (attachmentIds.isEmpty()) {
      return 0;
    }
    Session session = OBDal.getInstance().getSession();
    session.createQuery("delete from " + ParameterValue.ENTITY_NAME + " where "
        + ParameterValue.PROPERTY_FILE + ".id in (:ids)").setParameterList("ids", attachmentIds)
        .executeUpdate();
    return session.createQuery("delete from " + Attachment.ENTITY_NAME + " where id in (:ids)")
        .setParameterList("ids", attachmentIds).executeUpdate();
  }

  /** The handler of the attachment's method (the default one when it has no configuration). */
  private static AttachImplementation handlerOf(AttachImplementationManager manager,
      Attachment attachment) {
    String method = attachment.getAttachmentConf() == null ? DEFAULT_METHOD
        : attachment.getAttachmentConf().getAttachmentMethod().getValue();
    AttachImplementation handler = manager.getHandler(method);
    if (handler == null) {
      throw new OBException("No attachment handler for the method " + method);
    }
    return handler;
  }

  /**
   * The stored file. The core handler finds the folder of an attachment through a query filtered on
   * the readable clients, which finds nothing for the system client the cleanup runs as and falls
   * back to the old folder naming, so the file would stay on disk: for it, the folder recorded in
   * the attachment's own {@code path} is used. Any other method deletes through its handler.
   */
  private static void deleteStoredFile(AttachImplementation handler, Attachment attachment) {
    if (!(handler instanceof CoreAttachImplementation) || StringUtils.isBlank(attachment.getPath())
        || StringUtils.isBlank(attachment.getName())) {
      handler.deleteFile(attachment);
      return;
    }
    File root = new File(OBPropertiesProvider.getInstance().getOpenbravoProperties()
        .getProperty(ATTACH_PATH));
    File file = new File(new File(root, attachment.getPath()), attachment.getName());
    String rootPath = root.toPath().toAbsolutePath().normalize().toString();
    if (!file.toPath().toAbsolutePath().normalize().toString().startsWith(rootPath)) {
      throw new OBException("The attachment path leaves the attachments folder");
    }
    try {
      Files.deleteIfExists(file.toPath());
    } catch (IOException e) {
      log.warn("Invoice inbox purge: the file of attachment {} could not be deleted",
          attachment.getId(), e);
    }
  }

  /** The ids of the rows {@link CleanEntity#clean} is about to delete. */
  private List<String> selectedIds(LogCleanUpConfig config, Entity entity, Client client,
      Organization org) {
    StringBuilder hql = new StringBuilder("select id from ").append(entity.getName());
    if (config.getEntityAlias() != null && StringUtils.isAlphanumeric(config.getEntityAlias())) {
      hql.append(' ').append(config.getEntityAlias());
    }
    List<String> conditions = new ArrayList<>();
    if (config.getOlderThan() != 0L) {
      String column = config.getColumn() == null ? "created"
          : config.getColumn().getDBColumnName();
      conditions.add(entity.getPropertyByColumnName(column).getName() + " < now() - "
          + config.getOlderThan());
    }
    if (!StringUtils.isEmpty(config.getHQLWhereClause())) {
      conditions.add("(" + config.getHQLWhereClause() + ")");
    }
    String clientOrg = getClientOrgFilter(client, org);
    if (!StringUtils.isEmpty(clientOrg)) {
      conditions.add(clientOrg);
    }
    if (!conditions.isEmpty()) {
      hql.append(" where ").append(String.join(" and ", conditions));
    }
    return OBDal.getInstance().getSession().createQuery(hql.toString(), String.class).list();
  }
}
