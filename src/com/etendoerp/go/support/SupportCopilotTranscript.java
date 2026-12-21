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

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hibernate.criterion.Restrictions;
import org.openbravo.dal.service.OBCriteria;
import org.openbravo.dal.service.OBDal;

import com.etendoerp.copilot.data.Conversation;
import com.etendoerp.copilot.data.Message;

/**
 * Reads a Copilot chat's persisted turns ({@code ETCOP_CONVERSATION} / {@code ETCOP_MESSAGE}) for the
 * transcript posted to the support ticket when the chat is escalated. The support case and the
 * Copilot chat share an id (the chat's UUID, with dashes in {@code ETCOP_CONVERSATION.EXTERNAL_ID}
 * and without in the support case), see {@link SupportConversationsServlet#requestedConversationId}.
 * Only the requesting user's own chat is read; anything else reads as an empty transcript.
 */
final class SupportCopilotTranscript {

  private static final Logger log = LogManager.getLogger(SupportCopilotTranscript.class);

  /** Cap of the whole transcript, in characters. The oldest turns are dropped first. */
  static final int MAX_CHARS = 20_000;
  /** Cap of one turn, in characters. */
  static final int MAX_TURN_CHARS = 3_000;
  static final String CUSTOMER = "Cliente";
  static final String ASSISTANT = "Asistente";
  static final String TRIM_NOTICE = "[… la conversación se recortó: faltan los primeros mensajes …]";

  private SupportCopilotTranscript() {
  }

  /**
   * The chat's turns as {@code "Cliente: …"} / {@code "Asistente: …"} lines, oldest first, within
   * {@link #MAX_CHARS}. Never throws: any failure reads as no transcript (the escalation goes on).
   * Must run in admin mode on the request's tenant context (the servlet's {@code enterTenantAdminMode}).
   *
   * @param chatId the Copilot chat id as the support case id: 32 hex characters, upper case
   * @param userId the requesting user; a chat of somebody else is never read
   */
  static List<String> read(String chatId, String userId) {
    try {
      String dashed = toDashedUuid(chatId);
      if (dashed == null) {
        return Collections.emptyList();
      }
      Conversation chat = findChat(chatId, dashed);
      if (chat == null || chat.getUserContact() == null || !userId.equals(chat.getUserContact().getId())) {
        log.info("Escalation transcript: no Copilot chat of this user for {}", chatId);
        return Collections.emptyList();
      }
      OBCriteria<Message> msgCrit = OBDal.getInstance().createCriteria(Message.class);
      msgCrit.add(Restrictions.eq(Message.PROPERTY_CONVERSATION, chat));
      msgCrit.addOrderBy(Message.PROPERTY_TIME, true);
      msgCrit.addOrderBy(Message.PROPERTY_LINENO, true);
      List<String[]> turns = new ArrayList<>();
      for (Message m : msgCrit.list()) {
        turns.add(new String[] { m.getRole(), m.getMessage() });
      }
      return format(turns);
    } catch (RuntimeException e) {
      log.warn("Escalation transcript of {} could not be read: {}", chatId, e.getMessage());
      return Collections.emptyList();
    }
  }

  /**
   * When the chat's newest assistant reply was saved ({@code ETCOP_MESSAGE.TIME}), or null when the chat or
   * a reply is not there. Never throws. Used to place the system's notice AFTER the reply of the turn that
   * asked for it (flag support-jira-create-verify). Admin mode on the request's tenant context.
   *
   * @param chatId the Copilot chat id as the support case id: 32 hex characters, upper case
   */
  static java.util.Date lastAssistantTime(String chatId) {
    try {
      String dashed = toDashedUuid(chatId);
      Conversation chat = dashed == null ? null : findChat(chatId, dashed);
      if (chat == null) {
        return null;
      }
      OBCriteria<Message> msgCrit = OBDal.getInstance().createCriteria(Message.class);
      msgCrit.add(Restrictions.eq(Message.PROPERTY_CONVERSATION, chat));
      msgCrit.add(Restrictions.eq(Message.PROPERTY_ROLE, "ASSISTANT"));
      msgCrit.addOrderBy(Message.PROPERTY_TIME, false);
      msgCrit.setMaxResults(1);
      Message last = (Message) msgCrit.uniqueResult();
      return last == null ? null : last.getTime();
    } catch (RuntimeException e) {
      log.warn("Last reply of chat {} could not be read: {}", chatId, e.getMessage());
      return null;
    }
  }

  private static Conversation findChat(String chatId, String dashed) {
    OBCriteria<Conversation> convCrit = OBDal.getInstance().createCriteria(Conversation.class);
    convCrit.add(Restrictions.or(
        Restrictions.eq(Conversation.PROPERTY_EXTERNALID, dashed),
        Restrictions.eq(Conversation.PROPERTY_EXTERNALID, dashed.toUpperCase(Locale.ROOT)),
        Restrictions.eq(Conversation.PROPERTY_EXTERNALID, chatId)));
    convCrit.setMaxResults(1);
    return (Conversation) convCrit.uniqueResult();
  }

  /**
   * Whether the Copilot chat with this id ({@code ETCOP_CONVERSATION.EXTERNAL_ID}) exists and is the
   * user's own. Used before a support case takes the chat's id: a made-up id, or one of somebody
   * else's chat, must not be claimed. Never throws: any failure reads {@code false}.
   *
   * @param chatId the chat id as the support case id: 32 hex characters
   * @param userId the requesting user
   */
  static boolean chatBelongsToUser(String chatId, String userId) {
    try {
      String dashed = toDashedUuid(chatId);
      if (dashed == null || userId == null) {
        return false;
      }
      Conversation chat = findChat(chatId, dashed);
      return chat != null && chat.getUserContact() != null && userId.equals(chat.getUserContact().getId());
    } catch (RuntimeException e) {
      log.warn("Copilot chat {} ownership could not be checked: {}", chatId, e.getMessage());
      return false;
    }
  }

  /**
   * The id of the row the internal support panel shows for this chat ({@code ETGO_AGENT_CONV_V}): the
   * Copilot chat's own {@code ETCOP_CONVERSATION_ID} when the chat exists (the view's Copilot branch is
   * keyed by it), else the support case id (the view's support-only branch). Never throws: any failure
   * reads as the support case id.
   *
   * @param chatId the Copilot chat id as the support case id: 32 hex characters, upper case
   */
  static String panelRecordId(String chatId) {
    try {
      String dashed = toDashedUuid(chatId);
      if (dashed == null) {
        return chatId;
      }
      Conversation chat = findChat(chatId, dashed);
      return chat != null && chat.getId() != null ? chat.getId() : chatId;
    } catch (RuntimeException e) {
      log.warn("Panel record of chat {} could not be resolved: {}", chatId, e.getMessage());
      return chatId;
    }
  }

  /**
   * Labels, trims and caps turns ({@code {role, text}}). Only USER and ASSISTANT turns with text
   * count. Past {@link #MAX_CHARS} the oldest turns are dropped and a notice leads the list.
   */
  static List<String> format(List<String[]> turns) {
    List<String> lines = new ArrayList<>();
    for (String[] t : turns) {
      String line = formatTurn(t);
      if (line != null) {
        lines.add(line);
      }
    }
    int total = 0;
    int from = lines.size();
    while (from > 0 && total + lines.get(from - 1).length() <= MAX_CHARS) {
      from--;
      total += lines.get(from).length();
    }
    if (from == 0) {
      return lines;
    }
    List<String> kept = new ArrayList<>();
    kept.add(TRIM_NOTICE);
    kept.addAll(lines.subList(from, lines.size()));
    return kept;
  }

  /** One labelled and capped turn, or null when it is not a USER/ASSISTANT turn with text. */
  private static String formatTurn(String[] t) {
    String role = t[0] == null ? "" : t[0].trim().toUpperCase(Locale.ROOT);
    String text = t[1] == null ? "" : t[1].trim();
    if (text.isEmpty() || !("USER".equals(role) || "ASSISTANT".equals(role))) {
      return null;
    }
    if (text.length() > MAX_TURN_CHARS) {
      text = text.substring(0, MAX_TURN_CHARS - 1) + "…";
    }
    return ("USER".equals(role) ? CUSTOMER : ASSISTANT) + ": " + text;
  }

  /** 32 hex characters to the canonical 8-4-4-4-12 UUID, lower case; null when it is not 32 hex. */
  static String toDashedUuid(String id32) {
    if (id32 == null || !id32.matches("[0-9A-Fa-f]{32}")) {
      return null;
    }
    String s = id32.toLowerCase(Locale.ROOT);
    return s.substring(0, 8) + "-" + s.substring(8, 12) + "-" + s.substring(12, 16) + "-"
        + s.substring(16, 20) + "-" + s.substring(20);
  }
}
