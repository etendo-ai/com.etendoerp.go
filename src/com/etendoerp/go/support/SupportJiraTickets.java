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

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

/**
 * The Jira READS of the ticket follow-up (flag {@code support-ticket-followup}): one ticket, a search, and the public
 * replies of the support team. It knows nothing about who may see a ticket: that is
 * {@link SupportTicketOwnership}, and no answer of this class may reach a user without passing through it.
 *
 * <p>Every call goes through {@link SupportJiraEscalation#transport} and fails closed: anything Jira does not answer
 * clearly is {@link Unavailable}, never "no such ticket" and never "no replies". A negative answer (a 404, an empty
 * search) is only believed once the credential is verified to work, because Jira answers an anonymous caller that way.
 */
final class SupportJiraTickets {

  private static final Logger log = LogManager.getLogger(SupportJiraTickets.class);

  /** The only ticket keys a user can name: the support service desk's project. Checked before any URL or JQL. */
  private static final Pattern KEY = Pattern.compile("EGS-\\d+");

  static final String STATE_OPEN = "open";
  static final String STATE_IN_PROGRESS = "in_progress";
  static final String STATE_WAITING_FOR_USER = "waiting_for_user";
  static final String STATE_CLOSED = "closed";

  /** Most replies of the support team handed out with a ticket, and the longest text of each. */
  static final int MAX_REPLIES = 3;
  static final int MAX_REPLY_CHARS = 600;
  static final int MAX_SUMMARY_CHARS = 200;
  static final int MAX_SEARCH_RESULTS = 20;

  private static final String FIELDS = "summary,status,created,updated,reporter";
  private static final String ACCOUNT_ID = "accountId";
  private static final String EMAIL_ADDRESS = "emailAddress";
  private static final long READ_BUDGET_MS = SupportJiraEscalation.STEP_TIMEOUT_MS;

  /**
   * Status names of the service desk that mean the ball is in the user's court. A status named exactly
   * {@code Pending} is this desk's name for waiting for the customer's answer.
   */
  private static final List<Pattern> WAITING_FOR_USER = List.of(
      Pattern.compile("waiting for (customer|user|reporter)|(pending|awaiting) (customer|user)"),
      Pattern.compile("esperando (al |el |la respuesta del )?(cliente|usuario)|pendiente (del |de )(cliente|usuario)"),
      Pattern.compile("^\\s*pending\\s*$"));

  /** Public documentation hosts whose links may be repeated; every other link of a reply is removed. */
  private static final Pattern URL = Pattern.compile(
      "(?i)\\bhttps?://(?!(?:help\\.etendo\\.ai|docs\\.etendo\\.software)(?:[/?#\\s]|$))\\S+");
  /** Internal numbers (development tickets, pull requests), and keys of other support tickets. */
  private static final Pattern ISSUE_KEY = Pattern.compile("\\b(?:ETP|EGS)-\\d+\\b");
  private static final Pattern ISSUE_REF = Pattern.compile("(?<![\\w&])[\\w./-]*#\\d+\\b");

  /** The integration's accountId, once known, with the configured account it belongs to. */
  private static final AtomicReference<Identity> MYSELF = new AtomicReference<>();

  private SupportJiraTickets() {
  }

  private static final class Identity {
    private final String configured;
    private final String accountId;

    private Identity(String configured, String accountId) {
      this.configured = configured;
      this.accountId = accountId;
    }
  }

  /** Jira did not give a clear answer (not configured, refused, unreachable or unreadable). */
  static final class Unavailable extends Exception {
    private static final long serialVersionUID = 1L;

    Unavailable(String message) {
      super(message);
    }
  }

  /** The fields of a ticket this flow reads; the reporter's ones are only for the ownership check. */
  static final class Ticket {
    final String key;
    final String summary;
    final String statusName;
    final String statusCategory;
    final String created;
    final String updated;
    final String reporterAccountId;
    final String reporterEmail;

    private Ticket(JSONObject issue) throws JSONException {
      JSONObject fields = issue.getJSONObject("fields");
      JSONObject status = fields.getJSONObject("status");
      JSONObject category = status.optJSONObject("statusCategory");
      JSONObject reporter = fields.optJSONObject("reporter");
      key = issue.getString("key");
      summary = text(fields, "summary");
      statusName = text(status, "name");
      statusCategory = category == null ? "" : text(category, "key");
      created = text(fields, "created");
      updated = text(fields, "updated");
      reporterAccountId = reporter == null ? "" : text(reporter, ACCOUNT_ID);
      reporterEmail = reporter == null ? "" : text(reporter, EMAIL_ADDRESS);
    }

    boolean closed() {
      return "done".equalsIgnoreCase(statusCategory);
    }

    /** {@code open}, {@code in_progress}, {@code waiting_for_user} or {@code closed}. */
    String state() {
      if (closed()) {
        return STATE_CLOSED;
      }
      String name = statusName.toLowerCase(Locale.ROOT);
      if (WAITING_FOR_USER.stream().anyMatch(p -> p.matcher(name).find())) {
        return STATE_WAITING_FOR_USER;
      }
      return "indeterminate".equalsIgnoreCase(statusCategory) ? STATE_IN_PROGRESS : STATE_OPEN;
    }
  }

  /** One public reply of the support team: when and what, never who. */
  static final class TeamReply {
    final String date;
    final String text;

    private TeamReply(String date, String text) {
      this.date = date;
      this.text = text;
    }
  }

  static boolean isValidKey(String key) {
    return key != null && KEY.matcher(key).matches();
  }

  /** A string field; empty for a missing one or a JSON null. */
  private static String text(JSONObject obj, String name) {
    return obj.isNull(name) ? "" : obj.optString(name, "");
  }

  /**
   * The accountId of the integration's own Jira account, or null when it cannot be determined. Remembered once it is
   * known, per configured account.
   */
  static String myAccountId() {
    JiraConfig config = SupportJiraEscalation.configSource.get();
    Identity known = MYSELF.get();
    if (known != null && known.configured.equals(identityOf(config))) {
      return known.accountId;
    }
    return askMyself(config);
  }

  private static String identityOf(JiraConfig config) {
    return config.getUrl() + "|" + config.getUsername();
  }

  /** Asks Jira who the credential is; null when it cannot say, which includes a credential that does not work. */
  private static String askMyself(JiraConfig config) {
    if (!config.isConfigured()) {
      return null;
    }
    SupportJiraEscalation.Reply r = get(base(config) + "/rest/api/3/myself");
    if (!r.ok()) {
      log.warn("Jira myself FAILED ← {}", r.status);
      return null;
    }
    try {
      String id = text(new JSONObject(r.body), ACCOUNT_ID);
      if (id.isEmpty()) {
        return null;
      }
      MYSELF.set(new Identity(identityOf(config), id));
      return id;
    } catch (JSONException e) {
      log.warn("Jira myself: unusable answer: {}", e.getMessage());
      return null;
    }
  }

  /** For tests. */
  static void reset() {
    MYSELF.set(null);
  }

  private static String base(JiraConfig config) {
    return SupportJiraEscalation.stripTrailingSlash(config.getUrl());
  }

  private static SupportJiraEscalation.Reply get(String url) {
    long deadline = SupportJiraEscalation.nanoClock.getAsLong() + READ_BUDGET_MS * 1_000_000L;
    return SupportJiraEscalation.transport.exec("GET", url, null, false,
        SupportJiraEscalation.timeout(READ_BUDGET_MS, deadline));
  }

  private static JiraConfig configured() throws Unavailable {
    JiraConfig config = SupportJiraEscalation.configSource.get();
    if (!config.isConfigured()) {
      throw new Unavailable("Jira is not configured");
    }
    return config;
  }

  /**
   * Reads one ticket.
   *
   * @param key a key that {@link #isValidKey} accepts
   * @return the ticket, or null when Jira says, with a working credential, that there is no such ticket
   * @throws Unavailable when Jira gives no clear answer
   */
  static Ticket fetch(String key) throws Unavailable {
    if (!isValidKey(key)) {
      return null;
    }
    JiraConfig config = configured();
    SupportJiraEscalation.Reply r = get(base(config) + SupportJiraEscalation.JIRA_ISSUE_PATH + key + "?fields=" + FIELDS);
    if (r.status == 404) {
      requireWorkingCredential(config);
      return null;
    }
    if (!r.ok()) {
      throw new Unavailable("Jira get " + key + " answered " + r.status);
    }
    try {
      Ticket ticket = new Ticket(new JSONObject(r.body));
      // A ticket moved to another project answers with its new key: not one of ours any more.
      return key.equals(ticket.key) ? ticket : null;
    } catch (JSONException e) {
      throw new Unavailable("Jira get " + key + ": unusable answer");
    }
  }

  private static void requireWorkingCredential(JiraConfig config) throws Unavailable {
    if (askMyself(config) == null) {
      throw new Unavailable("Jira credential cannot be verified");
    }
  }

  /**
   * Searches tickets.
   *
   * @param jql the query; its values must already be validated by the caller
   * @return the tickets (possibly none), or empty when Jira refused the query itself (HTTP 400, e.g. a key that no
   *     longer exists)
   * @throws Unavailable when Jira gives no clear answer
   */
  static Optional<List<Ticket>> search(String jql) throws Unavailable {
    JiraConfig config = configured();
    SupportJiraEscalation.Reply r = get(base(config) + "/rest/api/3/search/jql?fields=" + FIELDS + "&maxResults="
        + MAX_SEARCH_RESULTS + "&jql=" + URLEncoder.encode(jql, StandardCharsets.UTF_8));
    if (r.status == 400) {
      log.warn("Jira ticket search refused ← 400");
      return Optional.empty();
    }
    if (!r.ok()) {
      throw new Unavailable("Jira search answered " + r.status);
    }
    try {
      JSONArray issues = new JSONObject(r.body).getJSONArray("issues");
      List<Ticket> tickets = new ArrayList<>();
      for (int i = 0; i < issues.length(); i++) {
        Ticket ticket = new Ticket(issues.getJSONObject(i));
        if (isValidKey(ticket.key)) {
          tickets.add(ticket);
        }
      }
      if (tickets.isEmpty()) {
        requireWorkingCredential(config);
      }
      return Optional.of(tickets);
    } catch (JSONException e) {
      throw new Unavailable("Jira search: unusable answer");
    }
  }

  /**
   * The last public replies the support team wrote on a ticket, oldest first. A comment counts only when
   * {@code jsdPublic} is exactly true and its author is a person of the team: not the reporter, not a customer, not an
   * app and not the integration's own account (which posts the chat transcript and the user's own messages).
   *
   * @param ticket a ticket the caller has already checked the user owns
   * @param integrationAccountId the integration's account ({@link #myAccountId}), never null here
   * @return at most {@link #MAX_REPLIES} replies, cleaned of addresses, links and internal numbers
   * @throws Unavailable when Jira gives no clear answer
   */
  static List<TeamReply> teamReplies(Ticket ticket, String integrationAccountId) throws Unavailable {
    JiraConfig config = configured();
    SupportJiraEscalation.Reply r = get(base(config) + SupportJiraEscalation.JIRA_ISSUE_PATH + ticket.key
        + "/comment?orderBy=-created&maxResults=50");
    if (!r.ok()) {
      throw new Unavailable("Jira comments of " + ticket.key + " answered " + r.status);
    }
    try {
      JSONArray comments = new JSONObject(r.body).getJSONArray("comments");
      List<TeamReply> replies = new ArrayList<>();
      for (int i = 0; i < comments.length() && replies.size() < MAX_REPLIES; i++) {
        JSONObject comment = comments.getJSONObject(i);
        if (isFromTheTeam(comment, ticket, integrationAccountId, config)) {
          String body = clean(SupportJiraWebhookHandler.extractAdfText(comment.opt("body")), MAX_REPLY_CHARS);
          if (!body.isEmpty()) {
            replies.add(new TeamReply(text(comment, "created"), body));
          }
        }
      }
      Collections.reverse(replies);
      return replies;
    } catch (JSONException e) {
      throw new Unavailable("Jira comments of " + ticket.key + ": unusable answer");
    }
  }

  private static boolean isFromTheTeam(JSONObject comment, Ticket ticket, String integrationAccountId,
      JiraConfig config) {
    // An internal comment, or one that does not say it is public, is never shown.
    if (!Boolean.TRUE.equals(comment.opt("jsdPublic"))) {
      return false;
    }
    JSONObject author = comment.optJSONObject("author");
    String id = author == null ? "" : text(author, ACCOUNT_ID);
    if (id.isEmpty() || id.equals(integrationAccountId) || id.equals(ticket.reporterAccountId)) {
      return false;
    }
    String type = text(author, "accountType");
    if ("customer".equals(type) || "app".equals(type)) {
      return false;
    }
    String email = text(author, EMAIL_ADDRESS);
    return !config.getBotName().equalsIgnoreCase(text(author, "displayName"))
        && (config.getBotEmail().isEmpty() || !config.getBotEmail().equalsIgnoreCase(email));
  }

  /** Text of a ticket as it may leave the server: no links, addresses, secrets or internal numbers; cut. */
  static String clean(String text, int limit) {
    return clean(text, limit, null);
  }

  /** Same, keeping {@code ownKey} (the ticket being shown) if the text names it. */
  static String clean(String text, int limit, String ownKey) {
    if (text == null) {
      return "";
    }
    String t = URL.matcher(text).replaceAll("<enlace>");
    t = ISSUE_REF.matcher(t).replaceAll("");
    Matcher m = ISSUE_KEY.matcher(t);
    StringBuffer kept = new StringBuffer();
    while (m.find()) {
      m.appendReplacement(kept, m.group().equals(ownKey) ? m.group() : "");
    }
    m.appendTail(kept);
    String out = SupportAppContext.cleanStr(kept.toString(), limit, true);
    return out == null ? "" : out;
  }
}
