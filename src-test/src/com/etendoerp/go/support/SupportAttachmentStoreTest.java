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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.openbravo.client.application.attachment.AttachImplementationManager;

/**
 * Tests for {@link SupportAttachmentStore}: the chat's files kept in Etendo as standard attachments of
 * the conversation's record in the internal support panel. The core's attachment manager is mocked.
 *
 * @covers com.etendoerp.go.support.SupportAttachmentStore
 */
class SupportAttachmentStoreTest {

  private static final String CHAT_ID = "0123456789ABCDEF0123456789ABCDEF";
  private static final String PANEL_RECORD = "FEDCBA9876543210FEDCBA9876543210";
  private static final String ORG_ID = "ORG1";

  private AttachImplementationManager manager;
  /** What each upload saw: name and content of the file handed to the core, read while it still exists. */
  private final List<String[]> uploaded = new ArrayList<>();
  private final List<File> tempFiles = new ArrayList<>();
  private final List<String[]> orphans = new ArrayList<>();
  private Set<String> existingNames = new HashSet<>();

  private java.util.function.Supplier<AttachImplementationManager> originalManager;
  private java.util.function.Function<String, String> originalResolver;
  private java.util.function.Function<String, Set<String>> originalNames;
  private java.util.function.BiConsumer<String, String> originalOrphans;
  private SupportAttachmentStore.Storer originalStorer;

  @BeforeEach
  void wire() throws Exception {
    originalManager = SupportAttachmentStore.managerSource;
    originalResolver = SupportAttachmentStore.recordResolver;
    originalNames = SupportAttachmentStore.takenNames;
    originalOrphans = SupportAttachmentStore.orphanRemover;
    originalStorer = SupportAttachmentStore.storer;
    manager = mock(AttachImplementationManager.class);
    doAnswer(inv -> {
      File f = inv.getArgument(4);
      tempFiles.add(f);
      uploaded.add(new String[] { f.getName(), new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8),
          inv.getArgument(1), inv.getArgument(2), inv.getArgument(3) });
      return null;
    }).when(manager).upload(any(Map.class), anyString(), anyString(), anyString(), any(File.class));
    SupportAttachmentStore.managerSource = () -> manager;
    SupportAttachmentStore.recordResolver = chat -> CHAT_ID.equals(chat) ? PANEL_RECORD : chat;
    SupportAttachmentStore.takenNames = recordId -> existingNames;
    SupportAttachmentStore.orphanRemover = (recordId, name) -> orphans.add(new String[] { recordId, name });
  }

  @AfterEach
  void unwire() {
    SupportAttachmentStore.managerSource = originalManager;
    SupportAttachmentStore.recordResolver = originalResolver;
    SupportAttachmentStore.takenNames = originalNames;
    SupportAttachmentStore.orphanRemover = originalOrphans;
    SupportAttachmentStore.storer = originalStorer;
  }

  private static SupportJiraAttachments.FileToUpload file(String name, String content) {
    return new SupportJiraAttachments.FileToUpload(name, "text/plain", content.getBytes(StandardCharsets.UTF_8));
  }

  @Test
  @DisplayName("Each file is stored once through the core's upload, linked to the panel's tab and record "
      + "(the row the panel shows, not the support case id), with the conversation's org")
  void storesEachFileOnThePanelRecord() {
    int stored = SupportAttachmentStore.store(CHAT_ID, ORG_ID,
        List.of(file("a.txt", "uno"), file("b.txt", "dos")));

    assertEquals(2, stored);
    assertEquals(2, uploaded.size());
    assertEquals("a.txt", uploaded.get(0)[0]);
    assertEquals("uno", uploaded.get(0)[1]);
    assertEquals("b.txt", uploaded.get(1)[0]);
    assertEquals("dos", uploaded.get(1)[1]);
    for (String[] u : uploaded) {
      assertEquals(SupportAttachmentStore.PANEL_TAB_ID, u[2]);
      assertEquals(PANEL_RECORD, u[3]);
      assertEquals(ORG_ID, u[4]);
    }
  }

  @Test
  @DisplayName("The temporary copy handed to the core is removed afterwards, also when the upload fails")
  void temporaryCopiesAreRemoved() throws Exception {
    doAnswer(inv -> {
      tempFiles.add(inv.getArgument(4));
      throw new IllegalStateException("S3 down");
    }).when(manager).upload(any(Map.class), anyString(), anyString(), anyString(), any(File.class));
    SupportAttachmentStore.store(CHAT_ID, ORG_ID, List.of(file("a.txt", "uno")));

    assertEquals(1, tempFiles.size());
    assertFalse(tempFiles.get(0).exists());
    assertFalse(tempFiles.get(0).getParentFile().exists());
  }

  @Test
  @DisplayName("A file whose upload fails is skipped (and its leftovers cleaned up); the next ones are still stored")
  void failedUploadDoesNotStopTheRest() throws Exception {
    doAnswer(inv -> {
      File f = inv.getArgument(4);
      if ("bad.txt".equals(f.getName())) {
        throw new IllegalStateException("S3 down");
      }
      uploaded.add(new String[] { f.getName() });
      return null;
    }).when(manager).upload(any(Map.class), anyString(), anyString(), anyString(), any(File.class));

    int stored = SupportAttachmentStore.store(CHAT_ID, ORG_ID,
        List.of(file("bad.txt", "x"), file("good.txt", "y")));

    assertEquals(1, stored);
    assertEquals("good.txt", uploaded.get(0)[0]);
    assertEquals(1, orphans.size());
    assertEquals(PANEL_RECORD, orphans.get(0)[0]);
    assertEquals("bad.txt", orphans.get(0)[1]);
  }

  @Test
  @DisplayName("Never throws: a failure resolving the record or the manager reads as 0 files stored")
  void neverThrows() {
    SupportAttachmentStore.recordResolver = chat -> {
      throw new IllegalStateException("db down");
    };

    assertEquals(0, SupportAttachmentStore.store(CHAT_ID, ORG_ID, List.of(file("a.txt", "x"))));
    verify(manager, never()).upload(any(Map.class), anyString(), anyString(), anyString(), any(File.class));
  }

  @Test
  @DisplayName("No files, no chat or no org: nothing to store, the core is not even asked")
  void nothingToStore() {
    assertEquals(0, SupportAttachmentStore.store(CHAT_ID, ORG_ID, List.of()));
    assertEquals(0, SupportAttachmentStore.store(CHAT_ID, ORG_ID, null));
    assertEquals(0, SupportAttachmentStore.store(null, ORG_ID, List.of(file("a.txt", "x"))));
    assertEquals(0, SupportAttachmentStore.store(CHAT_ID, null, List.of(file("a.txt", "x"))));
    assertTrue(uploaded.isEmpty());
  }

  @Test
  @DisplayName("Two different files with the same name keep both: the core would overwrite, so the second is renamed")
  void sameNameIsNotOverwritten() {
    existingNames = new HashSet<>(Set.of("image.png"));

    SupportAttachmentStore.store(CHAT_ID, ORG_ID,
        List.of(file("image.png", "uno"), file("image.png", "dos"), file("notes", "tres"), file("notes", "cuatro")));

    assertEquals("image (2).png", uploaded.get(0)[0]);
    assertEquals("image (3).png", uploaded.get(1)[0]);
    assertEquals("notes", uploaded.get(2)[0]);
    assertEquals("notes (2)", uploaded.get(3)[0]);
  }

  @Test
  @DisplayName("uniqueName: free names stay, dots-only or blank names get a safe one, comparison ignores case")
  void uniqueNameRules() {
    assertEquals("a.txt", SupportAttachmentStore.uniqueName("a.txt", 0, Set.of()));
    assertEquals("a (2).txt", SupportAttachmentStore.uniqueName("a.txt", 0, Set.of("a.txt")));
    assertEquals("A (2).TXT", SupportAttachmentStore.uniqueName("A.TXT", 0, Set.of("a.txt")));
    assertEquals("archivo_3", SupportAttachmentStore.uniqueName("..", 2, Set.of()));
    assertEquals("archivo_1", SupportAttachmentStore.uniqueName("  ", 0, Set.of()));
    assertEquals("archivo_2", SupportAttachmentStore.uniqueName(null, 1, Set.of()));
    assertEquals(".env (2)", SupportAttachmentStore.uniqueName(".env", 0, Set.of(".env")));
  }
}
