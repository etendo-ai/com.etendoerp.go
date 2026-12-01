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

package com.etendoerp.go.support;

import java.io.File;
import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;

import org.apache.commons.io.FileUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hibernate.criterion.Restrictions;
import org.openbravo.base.weld.WeldUtils;
import org.openbravo.client.application.attachment.AttachImplementationManager;
import org.openbravo.dal.service.OBCriteria;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.utility.Attachment;

/**
 * Keeps in Etendo the files a user attaches in the support chat, as standard attachments
 * ({@code C_FILE}) of the conversation, so they show in the Attachments section of the internal support
 * panel (window "Soporte · Conversaciones del agente"). Only used with {@code copilot-native-support}
 * on (the servlet decides); with it off nothing here runs.
 *
 * <p><b>What the attachment is linked to.</b> The panel's header tab is the view
 * {@code ETGO_AGENT_CONV_V}, so the attachment is linked to <i>that</i> table and to the row id the panel
 * shows: the Copilot chat's {@code ETCOP_CONVERSATION_ID} when the chat exists, else the support case id
 * ({@link SupportCopilotTranscript#panelRecordId}). That is exactly what the panel's attachment toolbar
 * queries ({@code AD_TABLE_ID} of its tab's table + {@code AD_RECORD_ID}), so no change to the window is
 * needed.
 *
 * <p>The files go through the core's {@link AttachImplementationManager#upload} so the client's configured
 * storage applies (S3 in production); nothing is written to the attachments area by hand. The only file
 * on disk is a private temporary copy the core's API takes as input, removed afterwards. The attachment
 * belongs to the request's client and organization (the user's) and is created by the user, because the
 * servlet runs in the user's context.
 *
 * <p>Independent of Jira: the caller stores the files whether or not the ticket upload works. Fail-soft:
 * a file that cannot be stored is logged and skipped, never an error for the caller.
 */
final class SupportAttachmentStore {

  private static final Logger log = LogManager.getLogger(SupportAttachmentStore.class);

  /** The panel's header tab ("Conversaciones", table {@code ETGO_AGENT_CONV_V}). */
  static final String PANEL_TAB_ID = "B4D2C79AA03E4786A964E3E88BEF5A16";
  /** {@code AD_TABLE_ID} of {@code ETGO_AGENT_CONV_V}, the table of {@link #PANEL_TAB_ID}. */
  static final String PANEL_TABLE_ID = "310EE9683BFC4B7B81C4254D0F9EC93F";

  /** The storing step; a field so the servlet's tests can swap it. */
  interface Storer {
    /**
     * Stores the files as attachments of the conversation's panel record.
     *
     * @param chatId the support case id (the Copilot chat id)
     * @param orgId  the conversation's organization
     * @param files  the validated files
     * @return how many files were stored
     */
    int store(String chatId, String orgId, List<SupportJiraAttachments.FileToUpload> files);
  }

  static Storer storer = SupportAttachmentStore::storeInEtendo;
  /** The core's attachment manager; a field so tests can swap it. */
  static Supplier<AttachImplementationManager> managerSource =
      () -> WeldUtils.getInstanceFromStaticBeanManager(AttachImplementationManager.class);
  /** Chat id (support case id) to the panel row id. */
  static Function<String, String> recordResolver = SupportCopilotTranscript::panelRecordId;
  /** The names the panel row already has attachments for. */
  static Function<String, Set<String>> takenNames = SupportAttachmentStore::namesOnRecord;
  /** Removes what a failed upload may have left behind: ({@code recordId}, {@code name}). */
  static BiConsumer<String, String> orphanRemover = SupportAttachmentStore::removeOrphan;

  private SupportAttachmentStore() {
  }

  /**
   * Stores the files as attachments of the conversation's panel record. Never throws. Must run in the
   * request's tenant context (the servlet's {@code enterTenantAdminMode}); the caller commits.
   *
   * @param chatId the support case id (the Copilot chat id): 32 hex characters, upper case
   * @param orgId  the conversation's organization
   * @param files  the validated files ({@link SupportJiraAttachments#select})
   * @return how many files were stored
   */
  static int store(String chatId, String orgId, List<SupportJiraAttachments.FileToUpload> files) {
    if (files == null || files.isEmpty() || chatId == null || orgId == null) {
      return 0;
    }
    try {
      return storer.store(chatId, orgId, files);
    } catch (RuntimeException e) {
      log.warn("Attachments of case {} NOT stored in Etendo: {}", chatId, e.toString());
      return 0;
    }
  }

  private static int storeInEtendo(String chatId, String orgId,
      List<SupportJiraAttachments.FileToUpload> files) {
    String recordId = recordResolver.apply(chatId);
    AttachImplementationManager manager = managerSource.get();
    Set<String> taken = new HashSet<>(takenNames.apply(recordId));
    int stored = 0;
    for (int i = 0; i < files.size(); i++) {
      SupportJiraAttachments.FileToUpload file = files.get(i);
      String name = uniqueName(file.name, i, taken);
      Path dir = null;
      try {
        dir = privateTempDirectory();
        File temp = new File(dir.toFile(), name);
        Files.write(temp.toPath(), file.bytes);
        manager.upload(new HashMap<>(), PANEL_TAB_ID, recordId, orgId, temp);
        taken.add(name.toLowerCase(Locale.ROOT));
        stored++;
      } catch (IOException | RuntimeException e) {
        log.warn("Attachment '{}' of case {} NOT stored in Etendo: {}", name, chatId, e.toString());
        try {
          orphanRemover.accept(recordId, name);
        } catch (RuntimeException cleanup) {
          log.warn("Could not clean up the failed attachment '{}' of case {}: {}", name, chatId,
              cleanup.toString());
        }
      } finally {
        if (dir != null) {
          FileUtils.deleteQuietly(dir.toFile());
        }
      }
    }
    return stored;
  }

  /**
   * A new temporary directory only its owner can read, write or enter, so another local user cannot
   * read the customer's file while it waits to be uploaded. Where the file system has no POSIX
   * permissions the platform default applies.
   */
  private static Path privateTempDirectory() throws IOException {
    FileAttribute<?>[] attrs = FileSystems.getDefault().supportedFileAttributeViews().contains("posix")
        ? new FileAttribute<?>[] { PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")) }
        : new FileAttribute<?>[0];
    return Files.createTempDirectory("support-attachment", attrs);
  }
    return Files.createTempDirectory("support-attachment");
  }

  /**
   * A name for the file that no attachment of the record has yet. The core overwrites an attachment of
   * the same name, so two different screenshots both called {@code image.png} would lose the first one;
   * the second becomes {@code image (2).png}. {@code taken} holds lower-case names and is not changed.
   */
  static String uniqueName(String raw, int position, Set<String> taken) {
    String name = raw == null || raw.isBlank() || raw.chars().allMatch(c -> c == '.')
        ? "archivo_" + (position + 1) : raw;
    if (!taken.contains(name.toLowerCase(Locale.ROOT))) {
      return name;
    }
    int dot = name.lastIndexOf('.');
    String base = dot > 0 ? name.substring(0, dot) : name;
    String ext = dot > 0 ? name.substring(dot) : "";
    for (int n = 2;; n++) {
      String candidate = base + " (" + n + ")" + ext;
      if (!taken.contains(candidate.toLowerCase(Locale.ROOT))) {
        return candidate;
      }
    }
  }

  private static Set<String> namesOnRecord(String recordId) {
    Set<String> names = new HashSet<>();
    for (Attachment att : attachmentsOf(recordId, null)) {
      names.add(att.getName().toLowerCase(Locale.ROOT));
    }
    return names;
  }

  /** A failed upload may have left its {@code C_FILE} row in the session: drop it, no stored file backs it. */
  private static void removeOrphan(String recordId, String name) {
    for (Attachment att : attachmentsOf(recordId, name)) {
      OBDal.getInstance().remove(att);
    }
    OBDal.getInstance().flush();
  }

  private static List<Attachment> attachmentsOf(String recordId, String name) {
    OBCriteria<Attachment> crit = OBDal.getInstance().createCriteria(Attachment.class);
    crit.add(Restrictions.eq(Attachment.PROPERTY_TABLE + ".id", PANEL_TABLE_ID));
    crit.add(Restrictions.eq(Attachment.PROPERTY_RECORD, recordId));
    if (name != null) {
      crit.add(Restrictions.eq(Attachment.PROPERTY_NAME, name));
    }
    crit.setFilterOnReadableOrganization(false);
    return crit.list();
  }
}
