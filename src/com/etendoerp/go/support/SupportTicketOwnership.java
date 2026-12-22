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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import org.openbravo.model.ad.access.User;

import com.etendoerp.go.schemaforge.data.SupportConversation;

/**
 * Which support tickets are the caller's (flag {@code support-ticket-followup}). Every read and every write of a ticket
 * on a user's behalf goes through here; a ticket that is not theirs is answered exactly like one that does not exist.
 *
 * <p>A ticket is the user's when
 * <ul>
 * <li>it is on one of their own conversations (their user, this client; current or previous ticket), or</li>
 * <li>its Jira reporter is an account stored on their own conversations of this client.</li>
 * </ul>
 * and, when Jira tells the reporter's email, it is the user's. Two accounts never count as the user's: the
 * integration's own one (it is the reporter of every ticket created without {@code raiseOnBehalfOf}, other customers'
 * and the infrastructure alarms among them), and one also stored for a user with another email (a shared account). A
 * ticket of the integration's account is the user's only through their conversations. When the integration's account
 * cannot be determined, only the conversations count.
 *
 * <p>The caller must be inside the store's tenant context.
 */
final class SupportTicketOwnership {

  /** Jira accountIds as they may be put into JQL. */
  private static final Pattern ACCOUNT_ID = Pattern.compile("[A-Za-z0-9:_-]{1,128}");

  private final SupportConversationStore store;
  private final SupportConversationsServlet.AuthContext ctx;
  private final String email;
  /** The user's own conversations of this client, most recently active first. */
  private final List<SupportConversation> conversations = new ArrayList<>();
  private final Set<String> caseKeys = new LinkedHashSet<>();
  /** The integration's Jira account; null when it cannot be determined. */
  private String integrationAccountId;
  private final Set<String> reporterIds = new LinkedHashSet<>();

  private SupportTicketOwnership(SupportConversationStore store, SupportConversationsServlet.AuthContext ctx) {
    this.store = store;
    this.ctx = ctx;
    this.email = SupportIntegrationClient.getUserEmail(store, ctx.userId);
  }

  /** Reads what the caller's own conversations say about their tickets. */
  static SupportTicketOwnership load(SupportConversationStore store, SupportConversationsServlet.AuthContext ctx) {
    SupportTicketOwnership ownership = new SupportTicketOwnership(store, ctx);
    ownership.readConversations();
    return ownership;
  }

  private void readConversations() {
    User user = store.findUser(ctx.userId);
    if (user == null) {
      return;
    }
    Set<String> stored = new LinkedHashSet<>();
    for (SupportConversation conv : store.listConversationsOfUser(user)) {
      if (!isOwn(conv)) {
        continue;
      }
      conversations.add(conv);
      addKey(caseKeys, conv.getJiraTicketKey());
      addKey(caseKeys, conv.getPreviousJiraTicketKey());
      String reporter = conv.getJiraReporterAccountId();
      if (reporter != null && ACCOUNT_ID.matcher(reporter).matches()) {
        stored.add(reporter);
      }
    }
    if (stored.isEmpty()) {
      return;
    }
    integrationAccountId = SupportJiraTickets.myAccountId();
    if (integrationAccountId == null) {
      return;
    }
    for (String reporter : stored) {
      if (!reporter.equals(integrationAccountId) && !isShared(reporter)) {
        reporterIds.add(reporter);
      }
    }
  }

  private static void addKey(Set<String> keys, String key) {
    if (SupportJiraTickets.isValidKey(key)) {
      keys.add(key);
    }
  }

  /** The conversation is the caller's, in the caller's client. */
  boolean isOwn(SupportConversation conv) {
    return SupportConversationsServlet.belongsToUser(conv, ctx.userId) && conv.getClient() != null
        && ctx.clientId.equals(conv.getClient().getId());
  }

  private boolean isShared(String reporter) {
    for (SupportConversation conv : store.listConversationsByJiraReporter(reporter)) {
      User other = conv.getUser();
      if (other != null && !ctx.userId.equals(other.getId()) && !isUserEmail(emailOf(other))) {
        return true;
      }
    }
    return false;
  }

  private static String emailOf(User user) {
    String address = user.getEmail();
    return address != null && !address.isEmpty() ? address : user.getUsername();
  }

  private boolean isUserEmail(String address) {
    return email != null && email.equalsIgnoreCase(address);
  }

  /** The keys on the user's conversations, most recently active first. */
  Set<String> caseKeys() {
    return caseKeys;
  }

  /** The reporter accounts that are the user's own; empty when they cannot be trusted. */
  Set<String> reporterIds() {
    return reporterIds;
  }

  /** The keys on the conversation {@code chatId}, when it is the caller's. */
  Set<String> keysOfChat(String chatId) {
    Set<String> keys = new LinkedHashSet<>();
    for (SupportConversation conv : conversations) {
      if (chatId != null && chatId.equals(conv.getId())) {
        addKey(keys, conv.getJiraTicketKey());
        addKey(keys, conv.getPreviousJiraTicketKey());
      }
    }
    return keys;
  }

  /** Whether a ticket that Jira answered is the caller's. */
  boolean owns(SupportJiraTickets.Ticket ticket) {
    boolean onCase = caseKeys.contains(ticket.key);
    if (integrationAccountId == null) {
      integrationAccountId = SupportJiraTickets.myAccountId();
    }
    if (integrationAccountId == null || integrationAccountId.equals(ticket.reporterAccountId)) {
      return onCase;
    }
    if (!ticket.reporterEmail.isEmpty() && !isUserEmail(ticket.reporterEmail)) {
      return false;
    }
    return onCase || reporterIds.contains(ticket.reporterAccountId);
  }

  /** The reporter of a ticket the user owns, when it may be remembered as theirs; else null. */
  String reporterToRemember(SupportJiraTickets.Ticket ticket) {
    String reporter = ticket.reporterAccountId;
    if (integrationAccountId == null || reporter.isEmpty() || reporter.equals(integrationAccountId)) {
      return null;
    }
    return reporterIds.contains(reporter) || isUserEmail(ticket.reporterEmail) ? reporter : null;
  }

  /**
   * The ticket {@code key} if it is the caller's.
   *
   * @return the ticket; null when the key is malformed, there is no such ticket or it is not the caller's
   * @throws SupportJiraTickets.Unavailable when Jira gives no clear answer
   */
  SupportJiraTickets.Ticket find(String key) throws SupportJiraTickets.Unavailable {
    if (!SupportJiraTickets.isValidKey(key) || (!caseKeys.contains(key) && reporterIds.isEmpty())) {
      return null;
    }
    SupportJiraTickets.Ticket ticket = SupportJiraTickets.fetch(key);
    return ticket != null && owns(ticket) ? ticket : null;
  }
}
