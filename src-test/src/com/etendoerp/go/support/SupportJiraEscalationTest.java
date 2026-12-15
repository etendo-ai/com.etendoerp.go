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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link SupportJiraEscalation} (the Jira calls of the Copilot's native escalation, ported
 * from ValerIA's {@code jira_client.py}) and {@link SupportCopilotTranscript#format}. The transport is
 * replaced by {@link FakeJira}, so nothing touches the network.
 *
 * @covers com.etendoerp.go.support.SupportJiraEscalation
 * @covers com.etendoerp.go.support.SupportCopilotTranscript
 */
class SupportJiraEscalationTest {

  /**
   * Test double for {@link SupportJiraEscalation#transport}: answers like a healthy Jira unless told
   * otherwise and records every call. {@link #install()} also sets the {@code support.jira.*}
   * credentials as system properties; {@link #uninstall()} undoes both. Shared with
   * {@code SupportConversationsServletTest}.
   */
  static final class FakeJira implements SupportJiraEscalation.Transport {

    static final class Call {
      final String method;
      final String url;
      final String body;
      final boolean experimental;
      final Duration timeout;

      Call(String method, String url, String body, boolean experimental, Duration timeout) {
        this.method = method;
        this.url = url;
        this.body = body == null ? "" : body;
        this.experimental = experimental;
        this.timeout = timeout;
      }
    }

    static final String BASE = "https://jira.example.test";

    final List<Call> calls = new ArrayList<>();
    int createStatus = 201;
    String createdKey = "EGS-77";
    /** Status returned for every call whose url contains the key; -1 simulates a network failure. */
    final java.util.Map<String, Integer> statusByUrlPart = new java.util.HashMap<>();
    /** Answers of the recovery searches (JQL), in order; once empty, the search finds nothing. */
    /** Runs when the ticket create call arrives (a test moves its fake clock here). */
    Runnable onCreate;
    final java.util.ArrayDeque<SupportJiraEscalation.Reply> searchReplies = new java.util.ArrayDeque<>();

    private SupportJiraEscalation.Transport previous;
    private java.util.function.Supplier<JiraConfig> previousConfig;
    private SupportJiraEscalation.ConfigReader previousReader;

    FakeJira install() {
      previousReader = SupportJiraEscalation.configReader;
      // Only JVM system properties (which the tests set) and the defaults: never the machine's
      // Openbravo.properties or environment.
      SupportJiraEscalation.configReader = (prop, env, def) -> {
        String v = System.getProperty(prop);
        return v == null || v.trim().isEmpty() ? def : v.trim();
      };
      previous = SupportJiraEscalation.transport;
      previousConfig = SupportJiraEscalation.configSource;
      SupportJiraEscalation.transport = this;
      useConfig(JiraConfig.of(BASE, "bot@example.test", "secret-token"));
      return this;
    }

    /** Replaces the Jira credentials (never the machine's real ones). */
    void useConfig(JiraConfig config) {
      SupportJiraEscalation.configSource = () -> config;
    }

    void uninstall() {
      if (previous != null) {
        SupportJiraEscalation.transport = previous;
        SupportJiraEscalation.configSource = previousConfig;
        SupportJiraEscalation.configReader = previousReader;
      }
      for (String p : new String[] { "support.jira.servicedesk.id", "support.jira.requesttype.support", "support.jira.requesttype.bug",
          "support.jira.escalation.transition", "support.jira.escalation.assignee", "support.datadog.url" }) {
        System.clearProperty(p);
      }
    }

    @Override
    public SupportJiraEscalation.Reply exec(String method, String url, String body, boolean experimental,
        Duration timeout) {
      calls.add(new Call(method, url, body, experimental, timeout));
      if (url.contains("/rest/api/3/search/jql")) {
        return searchReplies.isEmpty() ? new SupportJiraEscalation.Reply(200, "{\"issues\":[]}") : searchReplies.poll();
      }
      for (java.util.Map.Entry<String, Integer> e : statusByUrlPart.entrySet()) {
        if (url.contains(e.getKey())) {
          return new SupportJiraEscalation.Reply(e.getValue(), "");
        }
      }
      if (url.endsWith("/rest/servicedeskapi/request")) {
        if (onCreate != null) {
          onCreate.run();
        }
        return new SupportJiraEscalation.Reply(createStatus,
            createStatus == 201 ? "{\"issueKey\":\"" + createdKey + "\"}" : "{\"errorMessage\":\"nope\"}");
      }
      if (url.contains("?fields=reporter")) {
        return new SupportJiraEscalation.Reply(200,
            "{\"fields\":{\"reporter\":{\"accountId\":\"acc-reporter\"}}}");
      }
      if (url.endsWith("/comment") || url.endsWith("/issueLink")) {
        return new SupportJiraEscalation.Reply(201, "{}");
      }
      return new SupportJiraEscalation.Reply(204, "");
    }

    /** Calls whose url contains {@code part}. */
    List<Call> to(String part) {
      List<Call> out = new ArrayList<>();
      for (Call c : calls) {
        if (c.url.contains(part)) {
          out.add(c);
        }
      }
      return out;
    }
  }

  /**
   * Test double for {@link SupportJiraEscalation#fileTransport}: records every upload (and the order
   * against the other Jira calls, through {@link FakeJira#calls} — it adds a marker call per upload).
   * Shared with {@code SupportConversationsServletTest}.
   */
  static final class FakeFiles implements SupportJiraEscalation.FileTransport {

    static final class Upload {
      final String url;
      final String filename;
      final String mimeType;
      final byte[] data;
      final Duration timeout;

      Upload(String url, String filename, String mimeType, byte[] data, Duration timeout) {
        this.url = url;
        this.filename = filename;
        this.mimeType = mimeType;
        this.data = data;
        this.timeout = timeout;
      }
    }

    final List<Upload> uploads = new ArrayList<>();
    /** Status answered per file name; absent = 200. -1 simulates a network failure. */
    final java.util.Map<String, Integer> statusByName = new java.util.HashMap<>();
    /** When set, every upload also records a marker in this Jira fake, to check the order. */
    FakeJira order;
    /** Pretends every upload takes this long (nanoTime is not faked: it only burns the budget). */
    /** Runs on every upload; a test uses it to move its fake clock. */
    Runnable onUpload;

    private SupportJiraEscalation.FileTransport previous;

    FakeFiles install() {
      previous = SupportJiraEscalation.fileTransport;
      SupportJiraEscalation.fileTransport = this;
      return this;
    }

    void uninstall() {
      if (previous != null) {
        SupportJiraEscalation.fileTransport = previous;
      }
    }

    @Override
    public SupportJiraEscalation.Reply upload(String url, String filename, String mimeType, byte[] data,
        Duration timeout) {
      uploads.add(new Upload(url, filename, mimeType, data, timeout));
      if (order != null) {
        order.calls.add(new FakeJira.Call("UPLOAD", url, filename, false, timeout));
      }
      if (onUpload != null) {
        onUpload.run();
      }
      int status = statusByName.getOrDefault(filename, 200);
      return new SupportJiraEscalation.Reply(status, status == 200 ? "[{}]" : "{\"errorMessages\":[\"nope\"]}");
    }
  }

  private FakeJira jira;
  private FakeFiles files;

  @BeforeEach
  void installFake() {
    jira = new FakeJira().install();
    files = new FakeFiles().install();
    files.order = jira;
  }

  @AfterEach
  void removeFake() {
    files.uninstall();
    jira.uninstall();
  }

  private static SupportJiraEscalation.Request request() {
    SupportJiraEscalation.Request r = new SupportJiraEscalation.Request();
    r.reporterEmail = "ana@cliente.test";
    r.reason = "No me deja emitir la factura";
    return r;
  }

  // --- the whole sequence ---

  @Test
  @DisplayName("Happy path: create, reporter, transcript, internal note, transition, assign — in that order")
  void happyPathCallsInOrder() throws Exception {
    System.setProperty("support.jira.escalation.assignee", "712020:agent");
    SupportJiraEscalation.Request r = request();
    r.transcript = Arrays.asList("Cliente: hola", "Asistente: dime");
    r.internalNote = "**Contexto**\n- uno";

    SupportJiraEscalation.Result res = SupportJiraEscalation.escalate(r);

    assertNotNull(res);
    assertEquals("EGS-77", res.ticketKey);
    assertEquals("acc-reporter", res.reporterAccountId);
    List<String> seq = new ArrayList<>();
    for (FakeJira.Call c : jira.calls) {
      seq.add(c.method + " " + c.url.substring(FakeJira.BASE.length()));
    }
    assertEquals(Arrays.asList(
        "POST /rest/servicedeskapi/request",
        "GET /rest/api/3/issue/EGS-77?fields=reporter",
        "POST /rest/api/3/issue/EGS-77/comment",
        "POST /rest/api/3/issue/EGS-77/comment",
        "POST /rest/api/3/issue/EGS-77/transitions",
        "PUT /rest/api/3/issue/EGS-77/assignee"), seq);
  }

  @Test
  @DisplayName("onTicketCreated runs with the new key right after the creation, before link, comments, transition and "
      + "assignment; a failing callback never stops the escalation; it is not called when an existing ticket is reused")
  void onTicketCreatedRunsFirst() throws Exception {
    System.setProperty("support.jira.escalation.assignee", "712020:agent");
    SupportJiraEscalation.Request r = request();
    r.previousKey = "EGS-5";
    r.transcript = Arrays.asList("Cliente: hola");
    r.internalNote = "nota";
    List<Integer> callsSeen = new ArrayList<>();
    List<String> keys = new ArrayList<>();
    r.onTicketCreated = key -> {
      keys.add(key);
      callsSeen.add(jira.calls.size());
      throw new IllegalStateException("commit failed");
    };

    SupportJiraEscalation.Result res = SupportJiraEscalation.escalate(r);

    assertNotNull(res);
    assertEquals(Arrays.asList("EGS-77"), keys);
    assertEquals(Arrays.asList(1), callsSeen, "only the create call had been made");
    assertTrue(jira.calls.size() > 4, "the rest of the escalation went on");

    FakeJira second = jira;
    second.calls.clear();
    SupportJiraEscalation.Request reuse = request();
    reuse.existingKey = "EGS-9";
    List<String> none = new ArrayList<>();
    reuse.onTicketCreated = none::add;
    SupportJiraEscalation.escalate(reuse);
    assertTrue(none.isEmpty(), "an existing ticket was not created here");
  }

  @Test
  @DisplayName("The ticket is created in the service desk on behalf of the customer, with the experimental header")
  void createPayload() throws Exception {
    SupportJiraEscalation.Request r = request();
    r.findings = Arrays.asList("El pedido 123 está facturado");

    SupportJiraEscalation.escalate(r);

    FakeJira.Call create = jira.calls.get(0);
    assertTrue(create.experimental);
    JSONObject p = new JSONObject(create.body);
    assertEquals("103", p.getString("serviceDeskId"));
    assertEquals("247", p.getString("requestTypeId"));
    assertEquals("ana@cliente.test", p.getString("raiseOnBehalfOf"));
    JSONObject f = p.getJSONObject("requestFieldValues");
    assertEquals("No me deja emitir la factura", f.getString("summary"));
    assertTrue(f.getString("description").startsWith("No me deja emitir la factura"));
    assertTrue(f.getString("description").contains("- El pedido 123 está facturado"));
    assertFalse(jira.calls.get(1).experimental, "only the create call opts into the experimental API");
    assertTrue(jira.calls.get(1).url.startsWith(FakeJira.BASE));
  }

  @Test
  @DisplayName("system_failure creates a Bug request; the service desk and request types are configurable")
  void bugKindAndConfigurableIds() throws Exception {
    System.setProperty("support.jira.servicedesk.id", "999");
    System.setProperty("support.jira.requesttype.bug", "555");
    SupportJiraEscalation.Request r = request();
    r.kind = SupportJiraEscalation.KIND_SYSTEM_FAILURE;

    SupportJiraEscalation.escalate(r);

    JSONObject p = new JSONObject(jira.calls.get(0).body);
    assertEquals("999", p.getString("serviceDeskId"));
    assertEquals("555", p.getString("requestTypeId"));
  }

  @Test
  @DisplayName("suggestion is a support request, bug a Bug request; both are tagged in the summary and the description")
  void userIdeaAndUserReportAreTagged() throws Exception {
    SupportJiraEscalation.Request idea = request();
    idea.kind = SupportJiraEscalation.KIND_SUGGESTION;
    idea.reason = "Que las cuentas financieras admitan ARS";
    SupportJiraEscalation.escalate(idea);
    JSONObject p = new JSONObject(jira.calls.get(0).body);
    assertEquals("247", p.getString("requestTypeId"));
    JSONObject f = p.getJSONObject("requestFieldValues");
    assertEquals("[Sugerencia de producto] Que las cuentas financieras admitan ARS", f.getString("summary"));
    assertTrue(f.getString("description").startsWith("[Sugerencia de producto] Que las cuentas"));

    jira.calls.clear();
    SupportJiraEscalation.Request bug = request();
    bug.kind = SupportJiraEscalation.KIND_BUG;
    bug.reason = "El asistente se contradice";
    SupportJiraEscalation.escalate(bug);
    p = new JSONObject(jira.calls.get(0).body);
    assertEquals("248", p.getString("requestTypeId"));
    assertEquals("[Fallo reportado por el usuario] El asistente se contradice",
        p.getJSONObject("requestFieldValues").getString("summary"));
  }

  @Test
  @DisplayName("An idea or a failure report is not moved to Work in progress nor assigned (nothing may read it as a person handling the chat); "
      + "the other kinds still are")
  void userReportsAreNeitherTransitionedNorAssigned() {
    for (String kind : new String[] { SupportJiraEscalation.KIND_SUGGESTION, SupportJiraEscalation.KIND_BUG }) {
      jira.calls.clear();
      SupportJiraEscalation.Request r = request();
      r.kind = kind;
      SupportJiraEscalation.escalate(r);
      assertTrue(jira.to("/transitions").isEmpty(), kind);
      assertTrue(jira.to("/assignee").isEmpty(), kind);
      assertEquals(1, jira.to("/rest/servicedeskapi/request").size(), kind);
    }
    for (String kind : new String[] { SupportJiraEscalation.KIND_PERSON, SupportJiraEscalation.KIND_SYSTEM_FAILURE }) {
      jira.calls.clear();
      SupportJiraEscalation.Request r = request();
      r.kind = kind;
      SupportJiraEscalation.escalate(r);
      assertEquals(1, jira.to("/transitions").size(), kind);
    }
  }

  // --- flag support-jira-create-verify: a create that does not answer may still have created the ticket ---

  private final List<Long> sleeps = new ArrayList<>();
  private java.util.function.LongConsumer previousSleeper;

  @BeforeEach
  void noRealSleeping() {
    previousSleeper = SupportJiraEscalation.sleeper;
    SupportJiraEscalation.sleeper = sleeps::add;
  }

  @AfterEach
  void restoreSleeper() {
    SupportJiraEscalation.sleeper = previousSleeper;
  }

  private static SupportJiraEscalation.Request verified() {
    SupportJiraEscalation.Request r = request();
    r.kind = SupportJiraEscalation.KIND_SUGGESTION;
    r.reason = "Que el agente pueda consultar el roadmap";
    r.createVerify = true;
    return r;
  }

  private String referenceOf(FakeJira.Call create) throws Exception {
    String description = new JSONObject(create.body).getJSONObject("requestFieldValues").getString("description");
    Matcher m = Pattern.compile("Ref: (etgoreq[0-9a-f]{32})$").matcher(description);
    assertTrue(m.find(), description);
    return m.group(1);
  }

  @Test
  @DisplayName("Flag off: a create that times out is a failure at once, with no reference in the description, no search, and the old 8 s wait")
  void createTimeoutWithoutTheFlagIsAFailure() throws Exception {
    jira.createStatus = -1;
    SupportJiraEscalation.Request r = request();
    r.createVerify = false;

    assertNull(SupportJiraEscalation.escalate(r));

    assertEquals(1, jira.calls.size());
    assertFalse(jira.calls.get(0).body.contains("Ref:"));
    assertEquals(Duration.ofSeconds(8), jira.calls.get(0).timeout);
    assertTrue(jira.to("/search/jql").isEmpty());
  }

  @Test
  @DisplayName("Flag on: the create waits longer and carries a unique reference; a normal creation does not search")
  void verifiedCreateCarriesAReference() throws Exception {
    SupportJiraEscalation.Result a = SupportJiraEscalation.escalate(verified());
    String first = referenceOf(jira.calls.get(0));
    jira.calls.clear();
    SupportJiraEscalation.escalate(verified());

    assertEquals("EGS-77", a.ticketKey);
    assertEquals(Duration.ofSeconds(15), jira.calls.get(0).timeout);
    assertNotEquals(first, referenceOf(jira.calls.get(0)), "a new reference each time");
    assertTrue(jira.to("/search/jql").isEmpty());
  }

  @Test
  @DisplayName("Flag on: the create times out, Jira did create the ticket: found by its reference (after the index catches up) "
      + "and the escalation goes on with that key")
  void timeoutThenTheSearchFindsTheTicket() throws Exception {
    jira.createStatus = -1;
    jira.searchReplies.add(new SupportJiraEscalation.Reply(200, "{\"issues\":[]}"));
    jira.searchReplies.add(new SupportJiraEscalation.Reply(200, "{\"issues\":[{\"key\":\"EGS-680\"}]}"));
    List<String> created = new ArrayList<>();
    SupportJiraEscalation.Request r = verified();
    r.onTicketCreated = created::add;

    SupportJiraEscalation.Result result = SupportJiraEscalation.escalate(r);

    assertEquals("EGS-680", result.ticketKey);
    assertEquals(List.of("EGS-680"), created, "the case is linked to the recovered ticket");
    List<FakeJira.Call> searches = jira.to("/search/jql");
    assertEquals(2, searches.size());
    assertEquals("GET", searches.get(0).method);
    String jql = java.net.URLDecoder.decode(searches.get(0).url, java.nio.charset.StandardCharsets.UTF_8);
    assertTrue(jql.contains("description ~ \"" + referenceOf(jira.calls.get(0)) + "\""), jql);
    assertEquals(List.of(SupportJiraEscalation.RECOVERY_WAIT_MS), sleeps);
    assertFalse(jira.to("EGS-680").isEmpty());
  }

  @Test
  @DisplayName("Flag on: a 5xx on the create is recovered the same way; a 4xx (Jira refused it) is not searched for")
  void serverErrorIsRecoveredButARefusalIsNot() throws Exception {
    jira.createStatus = 502;
    jira.searchReplies.add(new SupportJiraEscalation.Reply(200, "{\"issues\":[{\"key\":\"EGS-681\"}]}"));
    assertEquals("EGS-681", SupportJiraEscalation.escalate(verified()).ticketKey);

    jira.calls.clear();
    jira.createStatus = 400;
    assertNull(SupportJiraEscalation.escalate(verified()));
    assertTrue(jira.to("/search/jql").isEmpty());
  }

  @Test
  @DisplayName("Flag on: the create times out and the ticket is not there after the searches: a failure, as today (three searches, waits between)")
  void timeoutAndNothingFoundIsAFailure() throws Exception {
    jira.createStatus = -1;

    assertNull(SupportJiraEscalation.escalate(verified()));

    assertEquals(SupportJiraEscalation.RECOVERY_SEARCHES, jira.to("/search/jql").size());
    assertEquals(SupportJiraEscalation.RECOVERY_SEARCHES - 1, sleeps.size());
    assertTrue(jira.to("/comment").isEmpty() && jira.to("/transitions").isEmpty(), "nothing done to a ticket that does not exist");
  }

  @Test
  @DisplayName("Flag on: a search that is refused (403) or answers rubbish stops at once and reads as a failure; a failing search is retried")
  void brokenSearchesEndTheRecovery() throws Exception {
    jira.createStatus = -1;
    jira.searchReplies.add(new SupportJiraEscalation.Reply(403, "{}"));
    assertNull(SupportJiraEscalation.escalate(verified()));
    assertEquals(1, jira.to("/search/jql").size());

    jira.calls.clear();
    jira.searchReplies.add(new SupportJiraEscalation.Reply(200, "not json"));
    assertNull(SupportJiraEscalation.escalate(verified()));
    assertEquals(1, jira.to("/search/jql").size());

    jira.calls.clear();
    jira.searchReplies.add(new SupportJiraEscalation.Reply(-1, ""));
    jira.searchReplies.add(new SupportJiraEscalation.Reply(200, "{\"issues\":[{\"key\":\"EGS-682\"}]}"));
    assertEquals("EGS-682", SupportJiraEscalation.escalate(verified()).ticketKey);
  }

  @Test
  @DisplayName("Flag on: the budget is never exceeded by the recovery: with no time left no search is made")
  void noSearchWithoutBudget() throws Exception {
    long[] now = { 0 };
    SupportJiraEscalation.nanoClock = () -> now[0];
    try {
      jira.createStatus = -1;
      jira.onCreate = () -> now[0] += SupportJiraEscalation.BUDGET_VERIFY_MS * 1_000_000L;

      assertNull(SupportJiraEscalation.escalate(verified()));

      assertTrue(jira.to("/search/jql").isEmpty());
    } finally {
      SupportJiraEscalation.nanoClock = System::nanoTime;
    }
  }

  @Test
  @DisplayName("The other kinds keep their summary and description untagged, and the summary of a tagged one still fits 255")
  void untaggedKindsAndLongSummary() throws Exception {
    SupportJiraEscalation.Request person = request();
    SupportJiraEscalation.escalate(person);
    assertEquals("", SupportJiraEscalation.kindTag(SupportJiraEscalation.KIND_PERSON));
    assertEquals("", SupportJiraEscalation.kindTag(SupportJiraEscalation.KIND_SYSTEM_FAILURE));
    assertEquals("No me deja emitir la factura",
        new JSONObject(jira.calls.get(0).body).getJSONObject("requestFieldValues").getString("summary"));

    jira.calls.clear();
    SupportJiraEscalation.Request longIdea = request();
    longIdea.kind = SupportJiraEscalation.KIND_SUGGESTION;
    longIdea.reason = "x".repeat(400);
    SupportJiraEscalation.escalate(longIdea);
    assertTrue(new JSONObject(jira.calls.get(0).body).getJSONObject("requestFieldValues").getString("summary")
        .length() <= SupportJiraEscalation.MAX_SUMMARY);
  }

  @Test
  @DisplayName("A ticket that continues a previous one is linked to it with Relates; the description says so")
  void previousTicketIsLinked() throws Exception {
    SupportJiraEscalation.Request r = request();
    r.previousKey = "EGS-5";

    SupportJiraEscalation.escalate(r);

    List<FakeJira.Call> links = jira.to("/rest/api/3/issueLink");
    assertEquals(1, links.size());
    JSONObject l = new JSONObject(links.get(0).body);
    assertEquals("Relates", l.getJSONObject("type").getString("name"));
    assertEquals("EGS-77", l.getJSONObject("inwardIssue").getString("key"));
    assertEquals("EGS-5", l.getJSONObject("outwardIssue").getString("key"));
    assertTrue(new JSONObject(jira.calls.get(0).body).getJSONObject("requestFieldValues")
        .getString("description").startsWith("[Seguimiento de EGS-5] "));
  }

  @Test
  @DisplayName("An existing ticket is reused: no create, no link, the rest of the escalation still runs")
  void existingTicketIsReused() {
    SupportJiraEscalation.Request r = request();
    r.existingKey = "EGS-9";
    r.previousKey = "EGS-5";
    r.internalNote = "nota";

    SupportJiraEscalation.Result res = SupportJiraEscalation.escalate(r);

    assertEquals("EGS-9", res.ticketKey);
    assertTrue(jira.to("/rest/servicedeskapi/").isEmpty());
    assertTrue(jira.to("/issueLink").isEmpty());
    assertEquals(1, jira.to("EGS-9/transitions").size());
  }

  @Test
  @DisplayName("Transition uses the configured id (default 11) and the assignee is set only when configured")
  void transitionAndAssignee() throws Exception {
    SupportJiraEscalation.escalate(request());
    assertEquals("11", new JSONObject(jira.to("/transitions").get(0).body)
        .getJSONObject("transition").getString("id"));
    assertTrue(jira.to("/assignee").isEmpty(), "no assignee configured: nobody is assigned");

    jira.calls.clear();
    System.setProperty("support.jira.escalation.transition", "31");
    System.setProperty("support.jira.escalation.assignee", "712020:agent");
    SupportJiraEscalation.escalate(request());
    assertEquals("31", new JSONObject(jira.to("/transitions").get(0).body)
        .getJSONObject("transition").getString("id"));
    assertEquals("PUT", jira.to("/assignee").get(0).method);
    assertEquals("712020:agent", new JSONObject(jira.to("/assignee").get(0).body).getString("accountId"));
  }

  @Test
  @DisplayName("The conversation comment is public and the internal note is internal (sd.public.comment)")
  void commentVisibility() throws Exception {
    SupportJiraEscalation.Request r = request();
    r.transcript = Arrays.asList("Cliente: hola");
    r.internalNote = "nota";

    SupportJiraEscalation.escalate(r);

    List<FakeJira.Call> comments = jira.to("/comment");
    assertEquals(2, comments.size());
    JSONObject pub = new JSONObject(comments.get(0).body);
    JSONObject internal = new JSONObject(comments.get(1).body);
    assertFalse(pub.getJSONArray("properties").getJSONObject(0).getJSONObject("value").getBoolean("internal"));
    assertTrue(internal.getJSONArray("properties").getJSONObject(0).getJSONObject("value").getBoolean("internal"));
    assertEquals("sd.public.comment", pub.getJSONArray("properties").getJSONObject(0).getString("key"));
    assertTrue(pub.toString().contains(SupportJiraEscalation.TRANSCRIPT_TITLE));
  }

  @Test
  @DisplayName("No transcript and no note: no comments at all")
  void noCommentsWhenNothingToPost() {
    SupportJiraEscalation.escalate(request());
    assertTrue(jira.to("/comment").isEmpty());
  }

  // --- failures ---

  @Test
  @DisplayName("Jira not configured: null, and not one call is made")
  void notConfigured() {
    jira.useConfig(JiraConfig.of(FakeJira.BASE, "bot@example.test", null));
    assertNull(SupportJiraEscalation.escalate(request()));
    assertTrue(jira.calls.isEmpty());
  }

  @Test
  @DisplayName("Ticket creation fails (500, 201 without key, network): null and nothing else is attempted")
  void createFails() {
    jira.createStatus = 500;
    assertNull(SupportJiraEscalation.escalate(request()));
    assertEquals(1, jira.calls.size());

    jira.calls.clear();
    jira.createStatus = 201;
    jira.createdKey = "";
    assertNull(SupportJiraEscalation.escalate(request()));
    assertEquals(1, jira.calls.size());

    jira.calls.clear();
    jira.statusByUrlPart.put("/rest/servicedeskapi/request", -1);
    assertNull(SupportJiraEscalation.escalate(request()));
    assertEquals(1, jira.calls.size());
  }

  @Test
  @DisplayName("Failures after the creation (reporter, comments, transition, assign, link) do not undo the escalation")
  void partialFailuresStillSucceed() {
    jira.statusByUrlPart.put("?fields=reporter", 500);
    jira.statusByUrlPart.put("/comment", 400);
    jira.statusByUrlPart.put("/transitions", -1);
    jira.statusByUrlPart.put("/assignee", 403);
    jira.statusByUrlPart.put("/issueLink", 404);
    System.setProperty("support.jira.escalation.assignee", "712020:agent");
    SupportJiraEscalation.Request r = request();
    r.previousKey = "EGS-5";
    r.transcript = Arrays.asList("Cliente: hola");
    r.internalNote = "nota";

    SupportJiraEscalation.Result res = SupportJiraEscalation.escalate(r);

    assertNotNull(res);
    assertEquals("EGS-77", res.ticketKey);
    assertNull(res.reporterAccountId);
    assertEquals(7, jira.calls.size(), "every step was still attempted");
  }

  @Test
  @DisplayName("Every call has a timeout of at most 8 s (create) / 4 s (rest) and at least 1 s")
  void timeoutsAreBounded() {
    SupportJiraEscalation.Request r = request();
    r.internalNote = "nota";
    SupportJiraEscalation.escalate(r);
    assertTrue(jira.calls.get(0).timeout.toMillis() <= 8_000);
    for (FakeJira.Call c : jira.calls.subList(1, jira.calls.size())) {
      assertTrue(c.timeout.toMillis() <= 4_000 && c.timeout.toMillis() >= 1_000, c.url);
    }
  }

  // --- guard ---

  @Test
  @DisplayName("systemFailureAllowed: needs one error that is not an Etendo validation code")
  void systemFailureGuard() throws Exception {
    assertFalse(SupportJiraEscalation.systemFailureAllowed(null));
    assertFalse(SupportJiraEscalation.systemFailureAllowed(new JSONObject()));
    assertFalse(SupportJiraEscalation.systemFailureAllowed(new JSONObject("{\"errors\":[]}")));
    assertFalse(SupportJiraEscalation.systemFailureAllowed(
        new JSONObject("{\"errors\":[{\"http_status\":500,\"message\":\"@NoOrderDocType@\"}]}")));
    assertTrue(SupportJiraEscalation.systemFailureAllowed(
        new JSONObject("{\"errors\":[{\"message\":\"@NoOrderDocType@\"},{\"message\":\"NullPointerException\"}]}")));
    assertTrue(SupportJiraEscalation.systemFailureAllowed(
        new JSONObject("{\"errors\":[{\"http_status\":502}]}")), "no message at all is not a validation code");
    assertTrue(SupportJiraEscalation.systemFailureAllowed(
        new JSONObject("{\"errors\":[{\"message\":\"mail@example.com no existe\"}]}")),
        "an email's at-sign is not a validation code");
  }

  // --- text builders ---

  @Test
  @DisplayName("sanitizeSummary: one line, no html or images, at most 255, never empty")
  void summary() {
    assertEquals("a b", SupportJiraEscalation.sanitizeSummary("a\n  b"));
    assertEquals("x y", SupportJiraEscalation.sanitizeSummary("x <b>y</b> ![i](http://a/b.png)"));
    assertEquals(255, SupportJiraEscalation.sanitizeSummary("z".repeat(400)).length());
    assertEquals("Consulta de soporte", SupportJiraEscalation.sanitizeSummary("  "));
    assertEquals("Consulta de soporte", SupportJiraEscalation.sanitizeSummary(null));
  }

  @Test
  @DisplayName("datadogLogsUrl: request id quoted, ±15 min around the error")
  void datadogUrl() {
    String url = SupportJiraEscalation.datadogLogsUrl("req-1", "2026-11-30T10:00:00Z", "https://dd.example/");
    assertTrue(url.startsWith("https://dd.example/logs?query=%22req-1%22"), url);
    assertTrue(url.contains("&from_ts=1796031900000&to_ts=1796033700000&live=false"), url);
    assertEquals("https://dd.example/logs?query=%22r%22",
        SupportJiraEscalation.datadogLogsUrl("r", "not a date", "https://dd.example"));
  }

  @Test
  @DisplayName("The internal note carries reason, screen, record, actions, account, errors (with request id and "
      + "Datadog link when configured) and findings")
  void internalNote() throws Exception {
    JSONObject ctx = new JSONObject("{\"screen\":\"Factura de venta\","
        + "\"record\":{\"type\":\"Invoice\",\"identifier\":\"F-1\",\"status\":\"Borrador\"},"
        + "\"actions\":[\"abrió\",\"guardó\"],\"account\":{\"plan\":\"pro\",\"role\":\"Admin\"},"
        + "\"errors\":[{\"http_status\":500,\"method\":\"POST\",\"path\":\"/sws/x\",\"at\":\"2026-11-30T10:00:00Z\","
        + "\"message\":\"boom\",\"request_id\":\"rid-9\"}],\"findings\":[\"El saldo es 0\"]}");

    String withDd = SupportJiraEscalation.buildInternalNote("No cuadra el saldo", ctx, "https://dd.example");
    String noDd = SupportJiraEscalation.buildInternalNote("No cuadra el saldo", ctx, null);

    for (String expected : new String[] { "**Qué necesita:** No cuadra el saldo", "**Pantalla:** Factura de venta",
        "**Registro abierto:** Invoice F-1 (estado: Borrador)", "**Últimas acciones:** abrió → guardó",
        "plan: pro", "role: Admin", "- HTTP 500 · POST /sws/x · 2026-11-30T10:00:00Z: «boom» — request_id `rid-9`",
        "- El saldo es 0" }) {
      assertTrue(withDd.contains(expected), expected + "\n" + withDd);
    }
    assertTrue(withDd.contains("https://dd.example/logs?query=%22rid-9%22"));
    assertFalse(noDd.contains("dd.example"));
    assertTrue(SupportJiraEscalation.buildInternalNote(null, new JSONObject(), null)
        .contains("(La aplicación no envió contexto"));
  }

  @Test
  @DisplayName("markdownAdf: bold, code and bullets become ADF; transcriptAdf is a bold title plus one paragraph per turn")
  void adf() throws Exception {
    JSONObject md = SupportJiraEscalation.markdownAdf("**Título**\n\n- uno `x`\n- dos\nfin");
    assertEquals("doc", md.getString("type"));
    JSONArray blocks = md.getJSONArray("content");
    assertEquals(3, blocks.length());
    assertEquals("strong", blocks.getJSONObject(0).getJSONArray("content").getJSONObject(0)
        .getJSONArray("marks").getJSONObject(0).getString("type"));
    assertEquals("bulletList", blocks.getJSONObject(1).getString("type"));
    assertEquals(2, blocks.getJSONObject(1).getJSONArray("content").length());

    JSONObject tr = SupportJiraEscalation.transcriptAdf(Arrays.asList("Cliente: a\nb", "Asistente: c"));
    JSONArray t = tr.getJSONArray("content");
    assertEquals(3, t.length());
    assertTrue(t.toString().contains("hardBreak"));
  }

  // --- transcript formatting ---

  @Test
  @DisplayName("Transcript: only USER/ASSISTANT turns with text, labelled, in order")
  void transcriptLabelsAndFilters() {
    List<String[]> turns = Arrays.asList(
        new String[] { "USER", "hola" }, new String[] { "SYSTEM", "prompt" },
        new String[] { "ASSISTANT", "¿en qué te ayudo?" }, new String[] { "ERROR", "x" },
        new String[] { "USER", "  " }, new String[] { "user", "factura" });
    assertEquals(Arrays.asList("Cliente: hola", "Asistente: ¿en qué te ayudo?", "Cliente: factura"),
        SupportCopilotTranscript.format(turns));
  }

  @Test
  @DisplayName("Transcript: a long chat keeps the latest turns within 20k chars and says it was trimmed")
  void transcriptCap() {
    List<String[]> turns = new ArrayList<>();
    for (int i = 0; i < 40; i++) {
      turns.add(new String[] { i % 2 == 0 ? "USER" : "ASSISTANT", i + ":" + "x".repeat(1_000) });
    }
    List<String> out = SupportCopilotTranscript.format(turns);
    assertEquals(SupportCopilotTranscript.TRIM_NOTICE, out.get(0));
    int total = 0;
    for (String s : out.subList(1, out.size())) {
      total += s.length();
    }
    assertTrue(total <= SupportCopilotTranscript.MAX_CHARS);
    assertTrue(out.get(out.size() - 1).contains("39:"), "the latest turn is kept");
    assertFalse(out.toString().contains("Cliente: 0:"), "the oldest are dropped");
  }

  @Test
  @DisplayName("Transcript: one huge turn is cut to 3000 chars; the chat id maps to the dashed UUID")
  void transcriptTurnCapAndUuid() {
    List<String> out = SupportCopilotTranscript.format(
        Arrays.<String[]>asList(new String[] { "USER", "y".repeat(10_000) }));
    assertEquals(("Cliente: ").length() + SupportCopilotTranscript.MAX_TURN_CHARS, out.get(0).length());
    assertEquals("01234567-89ab-cdef-0123-456789abcdef",
        SupportCopilotTranscript.toDashedUuid("0123456789ABCDEF0123456789ABCDEF"));
    assertNull(SupportCopilotTranscript.toDashedUuid("nope"));
    assertNull(SupportCopilotTranscript.toDashedUuid(null));
  }
  // --- attachments (F4) ---

  private static SupportJiraAttachments.FileToUpload file(String name, String mime, String content) {
    return new SupportJiraAttachments.FileToUpload(name, mime, content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
  }

  @Test
  @DisplayName("Attachments: uploaded last (after transition and assign), one multipart request per file, in order")
  void attachmentsAreUploadedLastInOrder() {
    System.setProperty("support.jira.escalation.assignee", "712020:agent");
    SupportJiraEscalation.Request r = request();
    r.attachments = Arrays.asList(file("pantallazo.png", "image/png", "PNGDATA"),
        file("factura.pdf", "application/pdf", "%PDF-1.4"));

    SupportJiraEscalation.Result res = SupportJiraEscalation.escalate(r);

    assertNotNull(res);
    List<String> seq = new ArrayList<>();
    for (FakeJira.Call c : jira.calls) {
      seq.add(c.method);
    }
    // create, reporter, transition, assign, then the files: nothing else after them.
    assertEquals(Arrays.asList("POST", "GET", "POST", "PUT", "UPLOAD", "UPLOAD"), seq);
    assertEquals(2, files.uploads.size());
    FakeFiles.Upload first = files.uploads.get(0);
    assertEquals(FakeJira.BASE + "/rest/api/3/issue/EGS-77/attachments", first.url);
    assertEquals("pantallazo.png", first.filename);
    assertEquals("image/png", first.mimeType);
    assertEquals("PNGDATA", new String(first.data, java.nio.charset.StandardCharsets.UTF_8));
    assertEquals("factura.pdf", files.uploads.get(1).filename);
    assertTrue(first.timeout.toMillis() <= 10_000 && first.timeout.toMillis() >= 1_000);
  }

  @Test
  @DisplayName("Attachments: without files nothing is uploaded; an existing ticket also gets its files")
  void noFilesNoUploadAndExistingTicket() {
    SupportJiraEscalation.escalate(request());
    assertTrue(files.uploads.isEmpty());

    SupportJiraEscalation.Request r = request();
    r.existingKey = "EGS-5";
    r.attachments = Arrays.asList(file("a.txt", "text/plain", "hola"));
    SupportJiraEscalation.escalate(r);
    assertEquals(1, files.uploads.size());
    assertTrue(files.uploads.get(0).url.endsWith("/issue/EGS-5/attachments"));
  }

  @Test
  @DisplayName("Attachments fail-soft: a failing file (HTTP error or network) is logged, the next is tried, the escalation still succeeds")
  void attachmentFailureIsFailSoft() {
    files.statusByName.put("bad.pdf", 500);
    files.statusByName.put("down.csv", -1);
    SupportJiraEscalation.Request r = request();
    r.attachments = Arrays.asList(file("bad.pdf", "application/pdf", "x"), file("down.csv", "text/csv", "a,b"),
        file("ok.txt", "text/plain", "ok"));

    SupportJiraEscalation.Result res = SupportJiraEscalation.escalate(r);

    assertNotNull(res, "the ticket is escalated whatever happens to the files");
    assertEquals("EGS-77", res.ticketKey);
    assertEquals(3, files.uploads.size(), "every file was tried");
    assertEquals(1, SupportJiraEscalation.uploadAttachments(FakeJira.BASE, "EGS-77", r.attachments.subList(2, 3),
        System.nanoTime() + 5_000_000_000L));
  }

  @Test
  @DisplayName("Attachments budget: out of time skips the files (nothing is sent); each upload waits at most what is left, capped at 10 s")
  void attachmentsRespectTheBudget() {
    List<SupportJiraAttachments.FileToUpload> two = Arrays.asList(file("a.txt", "text/plain", "a"),
        file("b.txt", "text/plain", "b"));

    // Deadline already past: nothing is sent.
    assertEquals(0, SupportJiraEscalation.uploadAttachments(FakeJira.BASE, "EGS-1", two, System.nanoTime() - 1));
    assertTrue(files.uploads.isEmpty());

    // 3 s left: the timeout is what is left, not 10 s.
    assertEquals(2, SupportJiraEscalation.uploadAttachments(FakeJira.BASE, "EGS-1", two,
        System.nanoTime() + 3_000_000_000L));
    assertTrue(files.uploads.get(0).timeout.toMillis() <= 3_000);

    // Plenty left: capped at 10 s.
    files.uploads.clear();
    SupportJiraEscalation.uploadAttachments(FakeJira.BASE, "EGS-1", two, System.nanoTime() + 60_000_000_000L);
    assertEquals(10_000, files.uploads.get(0).timeout.toMillis());

    // The budget runs out DURING the uploads: the first goes, the rest are skipped.
    files.uploads.clear();
    // A fake clock: each upload "takes" 1.3 s, so the test is deterministic and does not sleep.
    long[] now = { System.nanoTime() };
    SupportJiraEscalation.nanoClock = () -> now[0];
    files.onUpload = () -> now[0] += 1_300_000_000L;
    try {
      int sent = SupportJiraEscalation.uploadAttachments(FakeJira.BASE, "EGS-1",
          Arrays.asList(file("1.txt", "text/plain", "1"), file("2.txt", "text/plain", "2"),
              file("3.txt", "text/plain", "3")),
          now[0] + 1_800_000_000L);
      assertEquals(1, sent);
      assertEquals(1, files.uploads.size());
    } finally {
      SupportJiraEscalation.nanoClock = System::nanoTime;
      files.onUpload = null;
    }
  }

  @Test
  @DisplayName("The whole escalation with a slow Jira: the files take only what is left of the 15 s budget")
  void escalationBudgetCoversTheFiles() {
    // Create + steps are instant in the fake; what matters is the files get a timeout under the budget.
    SupportJiraEscalation.Request r = request();
    r.attachments = Arrays.asList(file("a.txt", "text/plain", "a"));
    SupportJiraEscalation.escalate(r);
    assertTrue(files.uploads.get(0).timeout.toMillis() <= SupportJiraEscalation.BUDGET_MS);
  }

  @Test
  @DisplayName("uploadToTicket (a message while a person handles the case): uploads, and never throws when Jira is not configured")
  void uploadToTicket() {
    assertEquals(2, SupportJiraEscalation.uploadToTicket("EGS-9",
        Arrays.asList(file("a.png", "image/png", "a"), file("b.pdf", "application/pdf", "b"))));
    assertTrue(files.uploads.get(0).url.endsWith("/issue/EGS-9/attachments"));
    assertEquals(0, SupportJiraEscalation.uploadToTicket("", Arrays.asList(file("a.png", "image/png", "a"))));
    assertEquals(0, SupportJiraEscalation.uploadToTicket("EGS-9", new ArrayList<>()));

    files.uploads.clear();
    jira.useConfig(JiraConfig.of(null, null, null));
    assertEquals(0, SupportJiraEscalation.uploadToTicket("EGS-9", Arrays.asList(file("a.png", "image/png", "a"))));
    assertTrue(files.uploads.isEmpty());
  }

  @Test
  @DisplayName("Multipart body: one part named file, with the file name, its type and its exact bytes")
  void multipartShape() {
    byte[] data = new byte[] { 0, 1, 2, (byte) 255, 13, 10, 45, 45 };
    byte[] body = SupportJiraEscalation.multipartBody("BOUND", "informe 1.pdf", "application/pdf", data);

    String text = new String(body, java.nio.charset.StandardCharsets.ISO_8859_1);
    assertTrue(text.startsWith("--BOUND\r\nContent-Disposition: form-data; name=\"file\"; filename=\"informe 1.pdf\"\r\n"
        + "Content-Type: application/pdf\r\n\r\n"));
    assertTrue(text.endsWith("\r\n--BOUND--\r\n"));
    int start = text.indexOf("\r\n\r\n") + 4;
    byte[] inside = Arrays.copyOfRange(body, start, start + data.length);
    assertTrue(Arrays.equals(data, inside), "the bytes travel untouched");
    assertEquals("X-Atlassian-Token", SupportJiraEscalation.HEADER_ATLASSIAN_TOKEN);
    assertEquals("no-check", SupportJiraEscalation.ATLASSIAN_TOKEN_NO_CHECK);
  }
}
