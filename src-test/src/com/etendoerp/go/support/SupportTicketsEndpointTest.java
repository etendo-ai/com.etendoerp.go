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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.BufferedReader;
import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.access.User;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.common.enterprise.Organization;

import com.etendoerp.go.common.GoAccountResolver;
import com.etendoerp.go.schemaforge.data.SupportConversation;
import com.etendoerp.go.schemaforge.data.SupportMessage;

/**
 * The ticket follow-up of the Copilot's native support: who may read or add to a support ticket, what of it leaves the
 * server, what is added to it, and the follow-up of a closed one through the escalation. Persistence is a mocked
 * {@link SupportConversationStore} and Jira a fake transport: nothing touches the DAL or the network.
 *
 * @covers com.etendoerp.go.support.SupportTicketsEndpoint
 * @covers com.etendoerp.go.support.SupportTicketOwnership
 * @covers com.etendoerp.go.support.SupportJiraTickets
 */
class SupportTicketsEndpointTest {

  private static final String USER_ID = "100";
  private static final String CLIENT_ID = "CLIENT1";
  private static final String EMAIL = "ana@cliente.test";
  private static final String CHAT_ID = "0123456789ABCDEF0123456789ABCDEF";
  private static final String OTHER_CHAT_ID = "FEDCBA9876543210FEDCBA9876543210";
  private static final String ANA = "acc-ana";
  private static final String BOT = "acc-bot";
  private static final String BASE = "https://jira.example.test";

  private final SupportConversationStore store = mock(SupportConversationStore.class);
  private final User user = user(USER_ID, EMAIL);
  private final List<SupportConversation> mine = new ArrayList<>();
  private final Jira jira = new Jira();
  private SupportJiraEscalationTest.FakeFiles files;
  private final List<Object[]> storedInEtendo = new ArrayList<>();

  private SupportJiraEscalation.Transport previousTransport;
  private java.util.function.Supplier<JiraConfig> previousConfig;
  private SupportJiraEscalation.ConfigReader previousReader;
  private java.util.function.Supplier<SupportDiagnosticsConfig> previousBff;
  private SupportAttachmentStore.Storer previousStorer;

  private boolean flagOn = true;

  @BeforeEach
  void installFakes() {
    previousTransport = SupportJiraEscalation.transport;
    previousConfig = SupportJiraEscalation.configSource;
    previousReader = SupportJiraEscalation.configReader;
    previousBff = SupportDiagnostics.configSource;
    previousStorer = SupportAttachmentStore.storer;
    SupportJiraEscalation.transport = jira;
    SupportJiraEscalation.configSource = () -> JiraConfig.of(BASE, "bot@example.test", "secret-token");
    SupportJiraEscalation.configReader = (prop, env, def) -> def;
    SupportDiagnostics.configSource = () -> SupportDiagnosticsTest.ALL_ON;
    SupportAttachmentStore.storer = (chatId, orgId, f) -> {
      storedInEtendo.add(new Object[] { chatId, orgId, f });
      return f.size();
    };
    files = new SupportJiraEscalationTest.FakeFiles().install();
    SupportDiagnostics.resetRateLimit();
    SupportJiraTickets.reset();
    SupportTicketsEndpoint.reset();
    when(store.findUser(USER_ID)).thenReturn(user);
    when(store.listConversationsOfUser(user)).thenReturn(mine);
  }

  @AfterEach
  void removeFakes() {
    files.uninstall();
    SupportJiraEscalation.transport = previousTransport;
    SupportJiraEscalation.configSource = previousConfig;
    SupportJiraEscalation.configReader = previousReader;
    SupportDiagnostics.configSource = previousBff;
    SupportAttachmentStore.storer = previousStorer;
    SupportTicketsEndpoint.clock = System::currentTimeMillis;
    SupportDiagnostics.resetRateLimit();
    SupportJiraTickets.reset();
    SupportTicketsEndpoint.reset();
  }

  // --- fixtures ---

  /** A Jira double: tickets by key, their comments, the integration account and what was written. */
  private static final class Jira implements SupportJiraEscalation.Transport {
    final Map<String, JSONObject> tickets = new LinkedHashMap<>();
    final Map<String, JSONArray> comments = new LinkedHashMap<>();
    final List<String[]> calls = new ArrayList<>();
    int myselfStatus = 200;
    int issueStatus = 200;
    int searchStatus = 200;
    int commentsStatus = 200;
    int postCommentStatus = 201;

    @Override
    public SupportJiraEscalation.Reply exec(String method, String url, String body, boolean experimental,
        Duration timeout) {
      calls.add(new String[] { method, url, body == null ? "" : body });
      try {
        if (url.endsWith("/rest/api/3/myself")) {
          return new SupportJiraEscalation.Reply(myselfStatus, "{\"accountId\":\"" + BOT + "\"}");
        }
        if (url.contains("/rest/api/3/search/jql")) {
          return search(java.net.URLDecoder.decode(url, java.nio.charset.StandardCharsets.UTF_8));
        }
        if (url.endsWith("/rest/servicedeskapi/request")) {
          return new SupportJiraEscalation.Reply(201, "{\"issueKey\":\"EGS-800\"}");
        }
        if ("POST".equals(method) && url.endsWith("/comment")) {
          return new SupportJiraEscalation.Reply(postCommentStatus, "{}");
        }
        int at = url.indexOf("/rest/api/3/issue/");
        if ("GET".equals(method) && at >= 0) {
          String rest = url.substring(at + "/rest/api/3/issue/".length());
          if (rest.contains("/comment")) {
            JSONArray list = comments.get(rest.substring(0, rest.indexOf('/')));
            return new SupportJiraEscalation.Reply(commentsStatus,
                new JSONObject().put("comments", list == null ? new JSONArray() : list).toString());
          }
          String key = rest.substring(0, rest.indexOf('?'));
          if (issueStatus != 200) {
            return new SupportJiraEscalation.Reply(issueStatus, "");
          }
          JSONObject ticket = tickets.get(key);
          return ticket == null ? new SupportJiraEscalation.Reply(404, "")
              : new SupportJiraEscalation.Reply(200, ticket.toString());
        }
        return new SupportJiraEscalation.Reply(201, "{}");
      } catch (JSONException e) {
        throw new IllegalStateException(e);
      }
    }

    /** {@code key in (...)} and {@code reporter in (...)}, enough for what the endpoint asks. */
    private SupportJiraEscalation.Reply search(String url) throws JSONException {
      if (searchStatus != 200) {
        return new SupportJiraEscalation.Reply(searchStatus, "");
      }
      JSONArray issues = new JSONArray();
      for (JSONObject ticket : tickets.values()) {
        JSONObject reporter = ticket.getJSONObject("fields").getJSONObject("reporter");
        boolean byKey = url.contains("key in (") && url.contains("\"" + ticket.getString("key") + "\"");
        boolean byReporter = url.contains("reporter in (")
            && url.contains("\"" + reporter.getString("accountId") + "\"");
        if (byKey || byReporter) {
          issues.put(ticket);
        }
      }
      return new SupportJiraEscalation.Reply(200, new JSONObject().put("issues", issues).toString());
    }

    List<String[]> to(String method, String urlPart) {
      List<String[]> out = new ArrayList<>();
      for (String[] call : calls) {
        if (call[0].equals(method) && call[1].contains(urlPart)) {
          out.add(call);
        }
      }
      return out;
    }

    void ticket(String key, String reporterId, String reporterEmail, String statusName, String category,
        String updated) {
      try {
        JSONObject reporter = new JSONObject().put("accountId", reporterId).put("displayName", "Some Person");
        if (reporterEmail != null) {
          reporter.put("emailAddress", reporterEmail);
        }
        JSONObject fields = new JSONObject()
            .put("summary", "[Sugerencia de producto] Summary of " + key)
            .put("status", new JSONObject().put("name", statusName)
                .put("statusCategory", new JSONObject().put("key", category)))
            .put("created", "2026-12-20T10:00:00.000+0100")
            .put("updated", updated)
            .put("reporter", reporter)
            .put("assignee", new JSONObject().put("displayName", "Sofia Support").put("emailAddress", "sofia@team.test"));
        tickets.put(key, new JSONObject().put("key", key).put("fields", fields));
      } catch (JSONException e) {
        throw new IllegalStateException(e);
      }
    }

    void comment(String key, Object jsdPublic, String accountId, String accountType, String text, String created) {
      try {
        JSONObject author = new JSONObject().put("accountId", accountId).put("accountType", accountType)
            .put("displayName", "Sofia Support").put("emailAddress", "sofia@team.test");
        JSONObject body = new JSONObject().put("type", "doc").put("content", new JSONArray().put(
            new JSONObject().put("type", "paragraph").put("content",
                new JSONArray().put(new JSONObject().put("type", "text").put("text", text)))));
        JSONObject comment = new JSONObject().put("author", author).put("body", body).put("created", created);
        if (jsdPublic != null) {
          comment.put("jsdPublic", jsdPublic);
        }
        // Newest first, as asked with orderBy=-created.
        JSONArray before = comments.getOrDefault(key, new JSONArray());
        JSONArray all = new JSONArray().put(comment);
        for (int i = 0; i < before.length(); i++) {
          all.put(before.get(i));
        }
        comments.put(key, all);
      } catch (JSONException e) {
        throw new IllegalStateException(e);
      }
    }
  }

  private static User user(String id, String email) {
    User u = mock(User.class);
    when(u.getId()).thenReturn(id);
    when(u.getEmail()).thenReturn(email);
    return u;
  }

  private static Client client(String id) {
    Client c = mock(Client.class);
    when(c.getId()).thenReturn(id);
    return c;
  }

  /** A case whose ticket fields follow their setters, as the real entity does. */
  private static SupportConversation conversation(String id, User owner, String clientId, String key, String previous,
      String reporter) {
    SupportConversation conv = mock(SupportConversation.class);
    Client client = client(clientId);
    when(conv.getId()).thenReturn(id);
    when(conv.getUser()).thenReturn(owner);
    when(conv.getClient()).thenReturn(client);
    when(conv.getOrganization()).thenReturn(mock(Organization.class));
    String[] state = { key, previous, reporter, "open" };
    when(conv.getJiraTicketKey()).thenAnswer(i -> state[0]);
    when(conv.getPreviousJiraTicketKey()).thenAnswer(i -> state[1]);
    when(conv.getJiraReporterAccountId()).thenAnswer(i -> state[2]);
    when(conv.getStatus()).thenAnswer(i -> state[3]);
    org.mockito.Mockito.doAnswer(i -> state[0] = i.getArgument(0)).when(conv).setJiraTicketKey(any());
    org.mockito.Mockito.doAnswer(i -> state[1] = i.getArgument(0)).when(conv).setPreviousJiraTicketKey(any());
    org.mockito.Mockito.doAnswer(i -> state[2] = i.getArgument(0)).when(conv).setJiraReporterAccountId(any());
    org.mockito.Mockito.doAnswer(i -> state[3] = i.getArgument(0)).when(conv).setStatus(any());
    return conv;
  }

  /** The user's case of {@link #CHAT_ID}, on EGS-714, with the user's Jira account stored. */
  private SupportConversation caseOn714() {
    SupportConversation conv = conversation(CHAT_ID, user, CLIENT_ID, "EGS-714", null, ANA);
    mine.add(conv);
    when(store.findConversation(CHAT_ID)).thenReturn(conv);
    when(store.listConversationsByJiraKey("EGS-714")).thenReturn(List.of(conv));
    jira.ticket("EGS-714", ANA, EMAIL, "In Progress", "indeterminate", "2026-12-21T09:00:00.000+0100");
    return conv;
  }

  /** One request to the endpoints and its answer. */
  private final class Call {
    final StringWriter capture = new StringWriter();
    final HttpServletResponse response = mock(HttpServletResponse.class);
    final Map<String, String> query = new LinkedHashMap<>();
    String secret = "bff-secret";

    Call() throws Exception {
      when(response.getWriter()).thenReturn(new PrintWriter(capture));
    }

    Call param(String name, String value) {
      query.put(name, value);
      return this;
    }

    private void run(String body, Invocation invocation) throws Exception {
      HttpServletRequest request = mock(HttpServletRequest.class);
      when(request.getHeader(SupportBffAuth.HEADER)).thenReturn(secret);
      when(request.getReader()).thenReturn(new BufferedReader(new StringReader(body == null ? "" : body)));
      when(request.getParameter(anyString())).thenAnswer(i -> query.get(i.<String> getArgument(0)));
      try (MockedStatic<OBContext> context = mockStatic(OBContext.class);
           MockedStatic<OBDal> dal = mockStatic(OBDal.class);
           MockedStatic<GoAccountResolver> account = mockStatic(GoAccountResolver.class);
           MockedStatic<SupportCopilotTranscript> transcript = mockStatic(SupportCopilotTranscript.class);
           MockedStatic<SupportFeatureFlags> flags = mockStatic(SupportFeatureFlags.class)) {
        dal.when(OBDal::getInstance).thenReturn(mock(OBDal.class));
        flags.when(() -> SupportFeatureFlags.copilotNativeSupport(any(), any())).thenReturn(true);
        flags.when(() -> SupportFeatureFlags.supportRoadmapTool(any(), any())).thenReturn(true);
        flags.when(() -> SupportFeatureFlags.supportTicketFollowup(any(), any())).thenReturn(flagOn);
        transcript.when(() -> SupportCopilotTranscript.read(anyString(), anyString())).thenReturn(List.of());
        invocation.run(request, new SupportConversationsServlet.AuthContext(USER_ID, "ROLE1", CLIENT_ID, "ORG1"));
      }
    }

    Call list() throws Exception {
      run(null, (request, ctx) -> SupportTicketsEndpoint.handleList(store, request, response, ctx));
      return this;
    }

    Call read(String key) throws Exception {
      return param("key", key).list();
    }

    Call add(String key, String body) throws Exception {
      run(body, (request, ctx) -> SupportTicketsEndpoint.handleComment(store, request, response, ctx, key));
      return this;
    }

    Call escalate(String body) throws Exception {
      run(body, (request, ctx) -> new SupportEscalationEndpoint(store, request, response, ctx).handle(CHAT_ID));
      return this;
    }

    Call status(int expected) {
      verify(response).setStatus(expected);
      return this;
    }

    JSONObject json() throws JSONException {
      return new JSONObject(capture.toString());
    }
  }

  private interface Invocation {
    void run(HttpServletRequest request, SupportConversationsServlet.AuthContext ctx) throws Exception;
  }

  private static String addition(String chatId, String text) {
    return "{\"chatId\":\"" + chatId + "\",\"text\":\"" + text + "\"}";
  }

  private static List<String> keys(JSONObject list) throws JSONException {
    JSONArray tickets = list.getJSONArray("tickets");
    List<String> out = new ArrayList<>();
    for (int i = 0; i < tickets.length(); i++) {
      out.add(tickets.getJSONObject(i).getString("key"));
    }
    return out;
  }

  private void assertNotFound(String key) throws Exception {
    Call call = new Call().read(key);
    call.status(404);
    assertEquals("{\"error\":\"ticket_not_found\"}", call.capture.toString());
  }

  private void assertNothingWritten() {
    assertTrue(jira.to("POST", "/rest/").isEmpty());
    assertTrue(files.uploads.isEmpty());
  }

  // --- gates ---

  @Nested
  @DisplayName("Gates")
  class Gates {

    @Test
    @DisplayName("Flag off: both routes answer 404, Jira is not asked and nothing is written")
    void flagOff() throws Exception {
      caseOn714();
      flagOn = false;

      new Call().list().status(404);
      new Call().read("EGS-714").status(404);
      new Call().add("EGS-714", addition(CHAT_ID, "más")).status(404);

      assertTrue(jira.calls.isEmpty());
    }

    @Test
    @DisplayName("Only the AI BFF: a wrong secret is a 403 and Jira is not asked")
    void wrongSecret() throws Exception {
      caseOn714();
      Call call = new Call();
      call.secret = "nope";

      call.add("EGS-714", addition(CHAT_ID, "más")).status(403);

      assertTrue(jira.calls.isEmpty());
    }

    @Test
    @DisplayName("20 calls a minute per user; the 21st is a 429 with Retry-After")
    void rateLimit() throws Exception {
      for (int i = 0; i < 20; i++) {
        new Call().list().status(200);
      }
      Call refused = new Call().list();
      refused.status(429);
      verify(refused.response).setHeader("Retry-After", "60");
    }

    @Test
    @DisplayName("An exhausted shared budget does not block the tickets")
    void sharedBudgetExhausted() throws Exception {
      for (int i = 0; i < SupportDiagnostics.RATE_LIMIT; i++) {
        assertTrue(SupportDiagnostics.allowCall(USER_ID));
      }
      assertFalse(SupportDiagnostics.allowCall(USER_ID));

      new Call().list().status(200);
    }

    @Test
    @DisplayName("Ticket calls do not consume the shared budget")
    void sharedBudgetUntouched() throws Exception {
      for (int i = 0; i < SupportTicketsEndpoint.RATE_LIMIT; i++) {
        new Call().list().status(200);
      }

      for (int i = 0; i < SupportDiagnostics.RATE_LIMIT; i++) {
        assertTrue(SupportDiagnostics.allowCall(USER_ID));
      }
    }
  }

  // --- ownership ---

  @Nested
  @DisplayName("Who may see a ticket")
  class Ownership {

    @Test
    @DisplayName("A ticket on one of the user's conversations is readable, with its state and no people's data")
    void onTheUsersCase() throws Exception {
      caseOn714();

      Call call = new Call().param("chatId", CHAT_ID).read("EGS-714");

      call.status(200);
      JSONObject ticket = call.json().getJSONObject("ticket");
      assertEquals("EGS-714", ticket.getString("key"));
      assertEquals("in_progress", ticket.getString("state"));
      assertTrue(ticket.getBoolean("thisChat"));
      assertTrue(ticket.getBoolean("repliesAvailable"));
      assertFalse(call.capture.toString().contains("Sofia"));
      assertFalse(call.capture.toString().contains("@"));
      assertFalse(call.capture.toString().contains(ANA));
    }

    @Test
    @DisplayName("From another chat: a ticket reported by the user's stored Jira account is theirs")
    void byReporterAccount() throws Exception {
      caseOn714();
      jira.ticket("EGS-700", ANA, EMAIL.toUpperCase(java.util.Locale.ROOT), "Open", "new",
          "2026-12-19T09:00:00.000+0100");

      Call call = new Call().param("chatId", OTHER_CHAT_ID).read("EGS-700");

      call.status(200);
      assertEquals("open", call.json().getJSONObject("ticket").getString("state"));
      assertFalse(call.json().getJSONObject("ticket").has("thisChat"));
    }

    @Test
    @DisplayName("Someone else's ticket and one that does not exist answer exactly the same 404")
    void notOwnedAndNotExisting() throws Exception {
      caseOn714();
      jira.ticket("EGS-900", "acc-other", "other@client.test", "Open", "new", "2026-12-19T09:00:00.000+0100");

      assertNotFound("EGS-900");
      assertNotFound("EGS-999");
      new Call().add("EGS-900", addition(CHAT_ID, "más")).status(404);
      assertNothingWritten();
    }

    @Test
    @DisplayName("The integration's account is never the user's reporter, even when stored on their case: its other "
        + "tickets (other customers', alarms) stay closed")
    void integrationAccountIsNobody() throws Exception {
      mine.add(conversation(CHAT_ID, user, CLIENT_ID, "EGS-714", null, BOT));
      jira.ticket("EGS-714", BOT, "bot@example.test", "Open", "new", "2026-12-21T09:00:00.000+0100");
      jira.ticket("EGS-901", BOT, "bot@example.test", "Open", "new", "2026-12-21T10:00:00.000+0100");

      // Theirs through the conversation, although the reporter's email is the integration's.
      new Call().read("EGS-714").status(200);
      assertNotFound("EGS-901");
      Call list = new Call().list();
      assertEquals(List.of("EGS-714"), keys(list.json()));
      assertTrue(jira.to("GET", "reporter+in").isEmpty());
    }

    @Test
    @DisplayName("Without the integration's account only the conversations count, and replies are reported unavailable")
    void integrationAccountUnknown() throws Exception {
      caseOn714();
      jira.ticket("EGS-700", ANA, EMAIL, "Open", "new", "2026-12-19T09:00:00.000+0100");
      jira.comment("EGS-714", true, "acc-sofia", "atlassian", "Lo vemos", "2026-12-21T09:00:00.000+0100");
      jira.myselfStatus = 500;

      Call own = new Call().read("EGS-714");
      own.status(200);
      assertFalse(own.json().getJSONObject("ticket").getBoolean("repliesAvailable"));
      assertEquals(0, own.json().getJSONObject("ticket").getJSONArray("replies").length());
      assertNotFound("EGS-700");
    }

    @Test
    @DisplayName("An account stored for a user with another email is shared: not a reporter identity")
    void sharedAccount() throws Exception {
      caseOn714();
      jira.ticket("EGS-700", ANA, null, "Open", "new", "2026-12-19T09:00:00.000+0100");
      SupportConversation foreign = conversation(OTHER_CHAT_ID, user("200", "bob@other.test"), "CLIENT2", "EGS-700",
          null, ANA);
      when(store.listConversationsByJiraReporter(ANA)).thenReturn(List.of(foreign));

      assertNotFound("EGS-700");
    }

    @Test
    @DisplayName("Another client's conversation does not count, for its ticket or for its reporter account")
    void anotherClient() throws Exception {
      mine.add(conversation(OTHER_CHAT_ID, user, "CLIENT2", "EGS-902", null, "acc-client2"));
      jira.ticket("EGS-902", "acc-client2", EMAIL, "Open", "new", "2026-12-19T09:00:00.000+0100");
      jira.ticket("EGS-903", "acc-client2", null, "Open", "new", "2026-12-19T09:00:00.000+0100");

      assertNotFound("EGS-902");
      assertNotFound("EGS-903");
    }

    @Test
    @DisplayName("Another user's conversation does not count")
    void anotherUser() throws Exception {
      mine.add(conversation(OTHER_CHAT_ID, user("200", "bob@client.test"), CLIENT_ID, "EGS-902", null, "acc-bob"));
      jira.ticket("EGS-902", "acc-bob", null, "Open", "new", "2026-12-19T09:00:00.000+0100");

      assertNotFound("EGS-902");
    }

    @Test
    @DisplayName("Email mismatch: a reporter with another email is not the user, stored account or own case alike")
    void emailMismatch() throws Exception {
      caseOn714();
      jira.ticket("EGS-700", ANA, "bob@client.test", "Open", "new", "2026-12-19T09:00:00.000+0100");
      jira.ticket("EGS-714", "acc-bob", "bob@client.test", "Open", "new", "2026-12-19T09:00:00.000+0100");

      assertNotFound("EGS-700");
      assertNotFound("EGS-714");
      new Call().add("EGS-714", addition(CHAT_ID, "más")).status(404);
      assertNothingWritten();
    }

    @ParameterizedTest
    @DisplayName("A malformed key never reaches Jira")
    @ValueSource(strings = { "egs-714", "ETP-714", "EGS-714\n", "EGS-714/comment", "EGS-714\" OR key != \"", "EGS-",
        "714", "../myself" })
    void malformedKey(String key) throws Exception {
      caseOn714();

      assertNotFound(key);
      new Call().add(key, addition(CHAT_ID, "más")).status(404);

      assertTrue(jira.calls.isEmpty());
    }

    @Test
    @DisplayName("The list: only the user's tickets, this chat's first, then the most recently updated")
    void list() throws Exception {
      caseOn714();
      mine.add(conversation(OTHER_CHAT_ID, user, CLIENT_ID, "EGS-600", "EGS-500", ANA));
      jira.ticket("EGS-600", ANA, EMAIL, "Waiting for customer", "indeterminate", "2026-12-22T09:00:00.000+0100");
      jira.ticket("EGS-500", ANA, EMAIL, "Done", "done", "2026-12-01T09:00:00.000+0100");
      jira.ticket("EGS-700", ANA, EMAIL, "Open", "new", "2026-12-20T09:00:00.000+0100");
      jira.ticket("EGS-900", "acc-other", "other@client.test", "Open", "new", "2026-12-22T09:00:00.000+0100");

      Call call = new Call().param("chatId", CHAT_ID).list();

      call.status(200);
      assertEquals(List.of("EGS-714", "EGS-600", "EGS-700", "EGS-500"), keys(call.json()));
      JSONArray tickets = call.json().getJSONArray("tickets");
      assertEquals("waiting_for_user", tickets.getJSONObject(1).getString("state"));
      assertEquals("closed", tickets.getJSONObject(3).getString("state"));
      assertFalse(tickets.getJSONObject(0).has("replies"));
      assertFalse(call.capture.toString().contains("Sofia"));
    }

    @Test
    @DisplayName("At most ten tickets")
    void atMostTen() throws Exception {
      caseOn714();
      for (int i = 0; i < 15; i++) {
        jira.ticket("EGS-" + (100 + i), ANA, EMAIL, "Open", "new", "2026-12-1" + (i % 10) + "T09:00:00.000+0100");
      }

      assertEquals(SupportTicketsEndpoint.MAX_TICKETS, keys(new Call().list().json()).size());
    }

    @Test
    @DisplayName("A user with no tickets gets an empty list without asking Jira")
    void noTickets() throws Exception {
      Call call = new Call().list();

      call.status(200);
      assertTrue(keys(call.json()).isEmpty());
      assertTrue(jira.calls.isEmpty());
    }

    @Test
    @DisplayName("A deleted ticket makes Jira refuse the key search: each key is then read on its own")
    void deletedKeyInTheSearch() throws Exception {
      mine.add(conversation(CHAT_ID, user, CLIENT_ID, "EGS-714", "EGS-404", null));
      jira.ticket("EGS-714", ANA, EMAIL, "Open", "new", "2026-12-21T09:00:00.000+0100");
      jira.searchStatus = 400;

      Call call = new Call().list();

      call.status(200);
      assertEquals(List.of("EGS-714"), keys(call.json()));
    }
  }

  // --- what leaves the server ---

  @Nested
  @DisplayName("The team's replies")
  class Replies {

    @Test
    @DisplayName("Only public comments of the team, never internal ones, the integration's, the reporter's or a "
        + "customer's; the last three, oldest first")
    void onlyPublicTeamReplies() throws Exception {
      caseOn714();
      jira.comment("EGS-714", true, "acc-sofia", "atlassian", "uno", "2026-12-21T01:00:00.000+0100");
      jira.comment("EGS-714", true, "acc-sofia", "atlassian", "dos", "2026-12-21T02:00:00.000+0100");
      jira.comment("EGS-714", false, "acc-sofia", "atlassian", "SECRET-internal", "2026-12-21T03:00:00.000+0100");
      jira.comment("EGS-714", null, "acc-sofia", "atlassian", "SECRET-unknown", "2026-12-21T04:00:00.000+0100");
      jira.comment("EGS-714", "true", "acc-sofia", "atlassian", "SECRET-string", "2026-12-21T05:00:00.000+0100");
      jira.comment("EGS-714", true, BOT, "atlassian", "SECRET-transcript", "2026-12-21T06:00:00.000+0100");
      jira.comment("EGS-714", true, ANA, "customer", "SECRET-reporter", "2026-12-21T07:00:00.000+0100");
      jira.comment("EGS-714", true, "acc-guest", "customer", "SECRET-customer", "2026-12-21T08:00:00.000+0100");
      jira.comment("EGS-714", true, "acc-app", "app", "SECRET-app", "2026-12-21T09:00:00.000+0100");
      jira.comment("EGS-714", true, "acc-sofia", "atlassian", "tres", "2026-12-21T10:00:00.000+0100");
      jira.comment("EGS-714", true, "acc-javi", "atlassian", "cuatro", "2026-12-21T11:00:00.000+0100");

      Call call = new Call().read("EGS-714");

      JSONArray replies = call.json().getJSONObject("ticket").getJSONArray("replies");
      assertEquals(3, replies.length());
      assertEquals("dos", replies.getJSONObject(0).getString("text"));
      assertEquals("cuatro", replies.getJSONObject(2).getString("text"));
      assertEquals(2, replies.getJSONObject(2).length());
      assertFalse(call.capture.toString().contains("SECRET"));
      assertFalse(call.capture.toString().contains("Sofia"));
    }

    @Test
    @DisplayName("A reply's addresses, links and internal numbers are removed and a long one is cut")
    void cleaned() {
      String out = SupportJiraTickets.clean("Escribe a sofia@team.test, mira https://github.com/etendo-ai/x/pull/1 "
          + "y https://acme.atlassian.net/browse/ETP-9 (ETP-12, etendo-ai/etendo-ai#34, EGS-55, EGS-714). "
          + "Guía: https://help.etendo.ai/remesas", 600, "EGS-714");

      assertFalse(out.contains("@"), out);
      assertFalse(out.contains("github.com"), out);
      assertFalse(out.contains("atlassian"), out);
      assertFalse(out.contains("ETP-"), out);
      assertFalse(out.contains("#34"), out);
      assertFalse(out.contains("EGS-55"), out);
      assertTrue(out.contains("EGS-714"), out);
      assertTrue(out.contains("https://help.etendo.ai/remesas"), out);
      assertEquals(600, SupportJiraTickets.clean("a ".repeat(900), 600).length());
      assertFalse(SupportJiraTickets.clean("https://help.etendo.ai.evil.test/x", 600).contains("evil"));
    }

    @ParameterizedTest
    @DisplayName("State from Jira's status: the category says closed, the name says it waits for the user")
    @CsvSource({ "Canceled,done,closed", "Waiting for customer,indeterminate,waiting_for_user",
        "Esperando al cliente,new,waiting_for_user", "Waiting for support,new,open",
        "Work in progress,indeterminate,in_progress", "Pending,indeterminate,waiting_for_user",
        "Pending approval,indeterminate,in_progress", "Waiting for ET,new,open",
        "Awaiting implementation,indeterminate,in_progress" })
    void states(String name, String category, String expected) throws Exception {
      caseOn714();
      jira.ticket("EGS-714", ANA, EMAIL, name, category, "2026-12-21T09:00:00.000+0100");

      assertEquals(expected, new Call().read("EGS-714").json().getJSONObject("ticket").getString("state"));
    }
  }

  // --- Jira failing ---

  @Nested
  @DisplayName("Jira failing: 503, never 'not found' and never 'no replies'")
  class JiraDown {

    private void assertUnavailable(Call call) throws Exception {
      call.status(503);
      assertEquals("{\"error\":\"ticket_unavailable\"}", call.capture.toString());
    }

    @ParameterizedTest
    @DisplayName("Reading, listing or adding while the ticket cannot be read")
    @ValueSource(ints = { -1, 401, 403, 429, 500 })
    void ticketRead(int status) throws Exception {
      caseOn714();
      jira.issueStatus = status;
      jira.searchStatus = status;

      assertUnavailable(new Call().read("EGS-714"));
      assertUnavailable(new Call().list());
      assertUnavailable(new Call().add("EGS-714", addition(CHAT_ID, "más")));
      assertNothingWritten();
    }

    @Test
    @DisplayName("A 404 from a credential that does not work is not believed")
    void anonymousNotFound() throws Exception {
      caseOn714();
      jira.tickets.clear();
      jira.myselfStatus = 401;

      assertUnavailable(new Call().read("EGS-714"));
    }

    @Test
    @DisplayName("The comments cannot be read")
    void comments() throws Exception {
      caseOn714();
      jira.commentsStatus = 500;

      assertUnavailable(new Call().read("EGS-714"));
    }

    @Test
    @DisplayName("Jira is not configured")
    void notConfigured() throws Exception {
      caseOn714();
      SupportJiraEscalation.configSource = () -> JiraConfig.of(null, null, null);

      assertUnavailable(new Call().read("EGS-714"));
    }
  }

  // --- adding ---

  @Nested
  @DisplayName("Adding to a ticket")
  class Adding {

    @Test
    @DisplayName("A public comment with what the user says, an internal note with the context and the files")
    void adds() throws Exception {
      caseOn714();

      Call call = new Call().add("EGS-714", "{\"chatId\":\"" + CHAT_ID + "\",\"text\":\"También por cliente\","
          + "\"findings\":[\"Tiene 3 remesas\"],\"context\":{\"screen\":\"Remesas\"},"
          + "\"attachments\":[{\"name\":\"a.png\",\"mimeType\":\"image/png\",\"data\":\"UE5H\"}]}");

      call.status(200);
      assertTrue(call.json().getBoolean("ok"));
      assertEquals(1, call.json().getInt("attachments"));
      List<String[]> posted = jira.to("POST", "/rest/api/3/issue/EGS-714/comment");
      assertEquals(2, posted.size());
      assertTrue(posted.get(0)[2].contains("También por cliente"));
      assertTrue(posted.get(0)[2].contains("\"internal\":false"));
      assertTrue(posted.get(1)[2].contains("\"internal\":true"));
      assertTrue(posted.get(1)[2].contains("Remesas"));
      assertFalse(posted.get(0)[2].contains("Remesas"));
      assertEquals(1, files.uploads.size());
      assertEquals(1, storedInEtendo.size());
      assertTrue(jira.to("POST", "/rest/servicedeskapi/request").isEmpty());
      assertTrue(jira.to("PUT", "/assignee").isEmpty());
    }

    @Test
    @DisplayName("Closed: 409 and nothing is written")
    void closed() throws Exception {
      caseOn714();
      jira.ticket("EGS-714", ANA, EMAIL, "Done", "done", "2026-12-21T09:00:00.000+0100");

      Call call = new Call().add("EGS-714", addition(CHAT_ID, "más"));

      call.status(409);
      assertEquals("ticket_closed", call.json().getString("error"));
      assertNothingWritten();
    }

    @Test
    @DisplayName("Jira refuses the public comment: 503, no note, and a later try posts it")
    void publicCommentRefused() throws Exception {
      caseOn714();
      jira.postCommentStatus = 500;

      new Call().add("EGS-714", addition(CHAT_ID, "más")).status(503);
      assertEquals(1, jira.to("POST", "/comment").size());

      jira.postCommentStatus = 201;
      Call retry = new Call().add("EGS-714", addition(CHAT_ID, "más"));
      retry.status(200);
      assertFalse(retry.json().has("duplicate"));
    }

    @Test
    @DisplayName("The same chat, ticket and text within minutes is posted once; a file not sent before still goes")
    void repeat() throws Exception {
      caseOn714();
      long[] now = { 1_000L };
      SupportTicketsEndpoint.clock = () -> now[0];
      String file = ",\"attachments\":[{\"name\":\"a.png\",\"mimeType\":\"image/png\",\"data\":\"UE5H\"}]}";

      new Call().add("EGS-714", addition(CHAT_ID, "También por cliente")).status(200);
      Call again = new Call().add("EGS-714", "{\"chatId\":\"" + CHAT_ID + "\",\"text\":\"también  por cliente\""
          + file);
      Call third = new Call().add("EGS-714", "{\"chatId\":\"" + CHAT_ID + "\",\"text\":\"También por cliente\""
          + file);

      assertTrue(again.json().getBoolean("duplicate"));
      assertEquals(1, again.json().getInt("attachments"));
      assertEquals(0, third.json().getInt("attachments"));
      assertEquals(2, jira.to("POST", "/comment").size());
      assertEquals(1, files.uploads.size());

      now[0] += SupportTicketsEndpoint.REPEAT_WINDOW_MS + 1;
      new Call().add("EGS-714", addition(CHAT_ID, "También por cliente")).status(200);
      assertEquals(4, jira.to("POST", "/comment").size());
    }

    @Test
    @DisplayName("A chat id of someone else's case: 404 and nothing is written")
    void foreignChat() throws Exception {
      caseOn714();
      SupportConversation foreign = conversation(OTHER_CHAT_ID, user("200", "bob@client.test"), CLIENT_ID, null,
          null, null);
      when(store.findConversation(OTHER_CHAT_ID)).thenReturn(foreign);

      new Call().add("EGS-714", addition(OTHER_CHAT_ID, "más")).status(404);
      assertNothingWritten();
    }

    @Test
    @DisplayName("No chat id or no text: 400")
    void badRequest() throws Exception {
      caseOn714();

      new Call().add("EGS-714", "{\"text\":\"más\"}").status(400);
      new Call().add("EGS-714", "{\"chatId\":\"" + CHAT_ID + "\",\"text\":\"  \"}").status(400);
      assertNothingWritten();
    }

    @Test
    @DisplayName("A ticket no conversation follows is linked to a chat without one, without human takeover")
    void linksAFreeTicket() throws Exception {
      caseOn714();
      jira.ticket("EGS-700", ANA, EMAIL, "Open", "new", "2026-12-19T09:00:00.000+0100");
      SupportConversation created = conversation(OTHER_CHAT_ID, user, CLIENT_ID, null, null, null);
      when(store.newConversation()).thenReturn(created);

      new Call().add("EGS-700", addition(OTHER_CHAT_ID, "más")).status(200);

      verify(created).setJiraTicketKey("EGS-700");
      verify(created).setJiraReporterAccountId(ANA);
      verify(created).setHumanTakeover(false);
      verify(created, never()).setHumanTakeover(true);
      verify(store).saveConversation(created);
    }

    @Test
    @DisplayName("Not linked when the chat already has a ticket or another conversation follows it")
    void doesNotRelink() throws Exception {
      SupportConversation here = caseOn714();
      jira.ticket("EGS-700", ANA, EMAIL, "Open", "new", "2026-12-19T09:00:00.000+0100");

      new Call().add("EGS-700", addition(CHAT_ID, "más")).status(200);
      verify(here, never()).setJiraTicketKey(any());

      new Call().add("EGS-714", addition(OTHER_CHAT_ID, "otra cosa")).status(200);
      verify(store, never()).newConversation();
    }
  }

  // --- the real case, and closed tickets ---

  @Nested
  @DisplayName("Follow-up through the escalation")
  class FollowUp {

    private static final String SUGGESTION = "{\"reason\":\"Filtrar por cliente\",\"kind\":\"suggestion\"";

    @Test
    @DisplayName("EGS-714/715: the next day, the same chat asks for the reply and adds more: it reads EGS-714 and adds to "
        + "it, and no second ticket is created")
    void theRealCase() throws Exception {
      caseOn714();
      jira.comment("EGS-714", true, "acc-sofia", "atlassian", "Lo estamos revisando", "2026-12-21T12:00:00.000+0100");

      JSONObject list = new Call().param("chatId", CHAT_ID).list().json();
      assertEquals("EGS-714", list.getJSONArray("tickets").getJSONObject(0).getString("key"));
      assertTrue(list.getJSONArray("tickets").getJSONObject(0).getBoolean("thisChat"));

      JSONObject ticket = new Call().read("EGS-714").json().getJSONObject("ticket");
      assertEquals("Lo estamos revisando", ticket.getJSONArray("replies").getJSONObject(0).getString("text"));

      new Call().add("EGS-714", addition(CHAT_ID, "Quisiera agregar que también por fecha")).status(200);

      assertTrue(jira.to("POST", "/rest/servicedeskapi/request").isEmpty());
      assertEquals(2, jira.to("POST", "/rest/api/3/issue/EGS-714/comment").size());
    }

    @Test
    @DisplayName("A closed ticket of the user: the new one says it follows it, is linked to it and takes the case")
    void followsAClosedTicket() throws Exception {
      SupportConversation conv = caseOn714();
      jira.ticket("EGS-714", ANA, EMAIL, "Done", "done", "2026-12-21T09:00:00.000+0100");

      Call call = new Call().escalate(SUGGESTION + ",\"previousTicket\":\"EGS-714\"}");

      call.status(200);
      assertEquals("EGS-800", call.json().getString("ticket"));
      assertTrue(jira.to("POST", "/rest/servicedeskapi/request").get(0)[2].contains("[Seguimiento de EGS-714]"));
      String link = jira.to("POST", "/rest/api/3/issueLink").get(0)[2];
      assertTrue(link.contains("EGS-800") && link.contains("EGS-714") && link.contains("Relates"), link);
      assertEquals("EGS-800", conv.getJiraTicketKey());
      assertEquals("EGS-714", conv.getPreviousJiraTicketKey());
    }

    @Test
    @DisplayName("A case under a person on a ticket that is now closed still gets the follow-up ticket")
    void closedUnderTakeover() throws Exception {
      SupportConversation conv = caseOn714();
      when(conv.isHumanTakeover()).thenReturn(true);
      jira.ticket("EGS-714", ANA, EMAIL, "Done", "done", "2026-12-21T09:00:00.000+0100");

      Call call = new Call().escalate("{\"reason\":\"Sigue fallando\",\"previousTicket\":\"EGS-714\"}");

      call.status(200);
      assertEquals("EGS-800", call.json().getString("ticket"));
      assertEquals("EGS-800", conv.getJiraTicketKey());
    }

    @Test
    @DisplayName("With the background creation (support-jira-create-verify) the case also moves to the new ticket")
    void followsAClosedTicketInBackground() throws Exception {
      SupportConversation conv = caseOn714();
      jira.ticket("EGS-714", ANA, EMAIL, "Done", "done", "2026-12-21T09:00:00.000+0100");
      SupportJiraEscalation.Request req = new SupportJiraEscalation.Request();
      req.reason = "Filtrar por cliente";
      req.kind = SupportJiraEscalation.KIND_SUGGESTION;
      req.previousKey = "EGS-714";
      req.closedKey = "EGS-714";
      SupportEscalationJob.Dispatcher previousDispatcher = SupportEscalationJob.dispatcher;
      long previousWait = SupportEscalationJob.turnWaitMs;
      SupportEscalationJob.turnWaitMs = 0;
      SupportEscalationJob.dispatcher = new SupportEscalationJob.Dispatcher() {
        @Override
        public void run(String name, Runnable task) {
          task.run();
        }

        @Override
        public void later(String name, long delayMs, Runnable task) {
          task.run();
        }
      };
      SupportMessage notice = mock(SupportMessage.class);
      when(store.newMessage()).thenReturn(notice);
      try (MockedStatic<OBDal> dal = mockStatic(OBDal.class)) {
        dal.when(OBDal::getInstance).thenReturn(mock(OBDal.class));
        new SupportEscalationJob(store, new SupportConversationsServlet.AuthContext(USER_ID, "ROLE1", CLIENT_ID,
            "ORG1"), CHAT_ID, req.reason, req.kind, req, new ArrayList<>()).start();
      } finally {
        SupportEscalationJob.dispatcher = previousDispatcher;
        SupportEscalationJob.turnWaitMs = previousWait;
        SupportEscalationJob.reset();
      }

      assertEquals("EGS-800", conv.getJiraTicketKey());
      assertEquals("EGS-714", conv.getPreviousJiraTicketKey());
    }

    @Test
    @DisplayName("previousTicket of someone else is ignored: a plain new ticket, no link, the case untouched")
    void notOwnedPreviousTicket() throws Exception {
      SupportConversation conv = caseOn714();
      jira.ticket("EGS-900", "acc-other", "other@client.test", "Done", "done", "2026-12-19T09:00:00.000+0100");

      new Call().escalate(SUGGESTION + ",\"previousTicket\":\"EGS-900\"}").status(200);

      assertFalse(jira.to("POST", "/rest/servicedeskapi/request").get(0)[2].contains("EGS-900"));
      assertTrue(jira.to("POST", "/rest/api/3/issueLink").isEmpty());
      assertEquals("EGS-714", conv.getJiraTicketKey());
    }

    @Test
    @DisplayName("Flag off: previousTicket is ignored and Jira sees exactly the calls it saw before")
    void flagOffIgnoresPreviousTicket() throws Exception {
      caseOn714();
      jira.ticket("EGS-714", ANA, EMAIL, "Done", "done", "2026-12-21T09:00:00.000+0100");
      flagOn = false;

      new Call().escalate(SUGGESTION + "}").status(200);
      List<String> without = describe(jira.calls);
      jira.calls.clear();
      SupportDiagnostics.resetRateLimit();
      new Call().escalate(SUGGESTION + ",\"previousTicket\":\"EGS-714\"}").status(200);

      assertEquals(without, describe(jira.calls));
    }

    private List<String> describe(List<String[]> calls) {
      List<String> out = new ArrayList<>();
      for (String[] call : calls) {
        out.add(String.join(" ", call));
      }
      return out;
    }
  }
}
