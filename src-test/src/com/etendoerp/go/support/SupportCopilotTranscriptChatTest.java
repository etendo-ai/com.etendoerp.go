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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.openbravo.dal.service.OBCriteria;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.access.User;

import com.etendoerp.copilot.data.Conversation;

/**
 * Tests for {@link SupportCopilotTranscript#chatBelongsToUser}: a support case may only take the id of
 * the user's own Copilot chat.
 *
 * @covers com.etendoerp.go.support.SupportCopilotTranscript
 */
class SupportCopilotTranscriptChatTest {

  private static final String CHAT = "0123456789ABCDEF0123456789ABCDEF";

  @SuppressWarnings("unchecked")
  private static boolean ask(Conversation found, String chatId, String userId, boolean dalFails) {
    try (MockedStatic<OBDal> dalMock = mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      if (dalFails) {
        when(dal.createCriteria(Conversation.class)).thenThrow(new IllegalStateException("db down"));
      } else {
        OBCriteria<Conversation> crit = mock(OBCriteria.class);
        when(dal.createCriteria(Conversation.class)).thenReturn(crit);
        when(crit.add(any())).thenReturn(crit);
        when(crit.uniqueResult()).thenReturn(found);
      }
      return SupportCopilotTranscript.chatBelongsToUser(chatId, userId);
    }
  }

  private static Conversation chatOf(String userId) {
    Conversation chat = mock(Conversation.class);
    User owner = mock(User.class);
    when(owner.getId()).thenReturn(userId);
    when(chat.getUserContact()).thenReturn(owner);
    return chat;
  }

  @Test
  @DisplayName("The user's own chat: true. Somebody else's, a missing one, a chat without owner: false")
  void ownership() {
    assertTrue(ask(chatOf("100"), CHAT, "100", false));
    assertFalse(ask(chatOf("200"), CHAT, "100", false), "somebody else's chat");
    assertFalse(ask(null, CHAT, "100", false), "no such chat: a made-up id is not claimable");
    Conversation orphan = mock(Conversation.class);
    assertFalse(ask(orphan, CHAT, "100", false), "no owner");
  }

  @Test
  @DisplayName("Not an id of the right shape, no user, or the database failing: false, never an exception")
  void badInputAndFailures() {
    assertFalse(ask(chatOf("100"), "not-hex", "100", false));
    assertFalse(ask(chatOf("100"), null, "100", false));
    assertFalse(ask(chatOf("100"), CHAT, null, false));
    assertFalse(ask(chatOf("100"), CHAT, "100", true), "a failure reads as not the owner");
  }

  @SuppressWarnings("unchecked")
  private static String panelRecord(Conversation found, String chatId, boolean dalFails) {
    try (MockedStatic<OBDal> dalMock = mockStatic(OBDal.class)) {
      OBDal dal = mock(OBDal.class);
      dalMock.when(OBDal::getInstance).thenReturn(dal);
      if (dalFails) {
        when(dal.createCriteria(Conversation.class)).thenThrow(new IllegalStateException("db down"));
      } else {
        OBCriteria<Conversation> crit = mock(OBCriteria.class);
        when(dal.createCriteria(Conversation.class)).thenReturn(crit);
        when(crit.add(any())).thenReturn(crit);
        when(crit.uniqueResult()).thenReturn(found);
      }
      return SupportCopilotTranscript.panelRecordId(chatId);
    }
  }

  @Test
  @DisplayName("Panel record: the Copilot chat's own id when the chat exists (the panel view is keyed by it), "
      + "else the support case id; a bad id or a failing database also read as the case id")
  void panelRecord() {
    Conversation chat = chatOf("100");
    when(chat.getId()).thenReturn("CHATROWID");
    assertEquals("CHATROWID", panelRecord(chat, CHAT, false));
    assertEquals(CHAT, panelRecord(null, CHAT, false), "no Copilot chat: the support case id");
    assertEquals("not-hex", panelRecord(chat, "not-hex", false));
    assertEquals(CHAT, panelRecord(chat, CHAT, true), "a failure never throws");
  }
}
