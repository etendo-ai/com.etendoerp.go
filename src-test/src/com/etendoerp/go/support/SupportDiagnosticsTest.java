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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Tests for the Copilot's support diagnostics (plan 11-30, F3): {@link SupportGithubInsights},
 * {@link SupportKnownErrors}, {@link SupportBackendLogs} and {@link SupportDiagnostics}. GitHub and
 * Datadog are replaced by {@link FakeHttp}, and the settings by a fixed {@link SupportDiagnosticsConfig},
 * so nothing touches the network or the machine's own settings.
 *
 * @covers com.etendoerp.go.support.SupportDiagnostics
 * @covers com.etendoerp.go.support.SupportGithubInsights
 * @covers com.etendoerp.go.support.SupportKnownErrors
 * @covers com.etendoerp.go.support.SupportBackendLogs
 */
class SupportDiagnosticsTest {

  /** Every outbound call, and what to answer to it. */
  static final class FakeHttp implements SupportDiagnostics.Http {
    static final class Call {
      final String method;
      final String url;
      final Map<String, String> headers;
      final String body;

      Call(String method, String url, Map<String, String> headers, String body) {
        this.method = method;
        this.url = url;
        this.headers = headers;
        this.body = body == null ? "" : body;
      }

      String decodedUrl() {
        return URLDecoder.decode(url, StandardCharsets.UTF_8);
      }
    }

    final List<Call> calls = Collections.synchronizedList(new ArrayList<>());
    Function<Call, SupportDiagnostics.Reply> responder = c -> new SupportDiagnostics.Reply(200, "{}");

    @Override
    public SupportDiagnostics.Reply exec(String method, String url, Map<String, String> headers, String body,
        Duration timeout) {
      Call call = new Call(method, url, headers, body);
      calls.add(call);
      return responder.apply(call);
    }

    List<Call> to(String part) {
      List<Call> out = new ArrayList<>();
      synchronized (calls) {
        for (Call c : calls) {
          if (c.url.contains(part)) {
            out.add(c);
          }
        }
      }
      return out;
    }
  }

  static final SupportDiagnosticsConfig ALL_ON = SupportDiagnosticsConfig.builder()
      .githubToken("ghp_secret").githubRepo("etendo-ai/etendo-ai").roadmapOwner("etendo-ai").roadmapNumber(1)
      .bffSecret("bff-secret").datadogApiKey("dd-api").datadogAppKey("dd-app").datadogApiUrl("https://api.datadog.test")
      .datadogLogsQuery("@aws.awslogs.logGroup:\"/ecs/etendo-production\"")
      .datadogLogsEnvironments("app.etendo.ai, app.etendo.software").build();
  static final SupportDiagnosticsConfig ALL_OFF = SupportDiagnosticsConfig.builder()
      .githubRepo("etendo-ai/etendo-ai").roadmapOwner("etendo-ai").roadmapNumber(1)
      .datadogApiUrl("https://api.datadog.test").datadogLogsQuery("q").datadogLogsEnvironments("app.etendo.ai")
      .build();

  FakeHttp fake;
  private SupportDiagnostics.Http previousHttp;
  private java.util.function.Supplier<SupportDiagnosticsConfig> previousConfig;
  private Duration previousBudget;
  private List<SupportKnownErrors.Entry> previousTable;
  private java.util.function.Supplier<Instant> previousNow;

  @BeforeEach
  void install() {
    fake = new FakeHttp();
    previousHttp = SupportDiagnostics.http;
    previousConfig = SupportDiagnostics.configSource;
    previousBudget = SupportDiagnostics.totalBudget;
    previousTable = SupportKnownErrors.entries.get();
    SupportDiagnostics.http = fake;
    SupportDiagnostics.configSource = () -> ALL_ON;
    SupportGithubInsights.resetCache();
    SupportBackendLogs.clearCache();
    SupportDiagnostics.resetRateLimit();
    previousNow = SupportBackendLogs.nowSource;
    SupportBackendLogs.nowSource = () -> Instant.parse("2026-11-30T12:00:00Z");
  }

  @AfterEach
  void uninstall() {
    SupportDiagnostics.http = previousHttp;
    SupportDiagnostics.configSource = previousConfig;
    SupportDiagnostics.totalBudget = previousBudget;
    SupportKnownErrors.entries.set(previousTable);
    SupportGithubInsights.resetCache();
    SupportBackendLogs.clearCache();
    SupportBackendLogs.nowSource = previousNow;
    SupportDiagnostics.resetRateLimit();
  }

  static SupportDiagnostics.Reply ok(String body) {
    return new SupportDiagnostics.Reply(200, body);
  }

  static JSONObject json(String text) throws Exception {
    return new JSONObject(text);
  }

  // -------------------------------------------------------------------------
  // GitHub: roadmap and open issues
  // -------------------------------------------------------------------------
  @Nested
  @DisplayName("GitHub: roadmap and known failures")
  class Github {

    static final String ROADMAP = "{\"data\":{\"organization\":{\"projectV2\":{\"items\":{\"nodes\":["
        + "{\"content\":{\"title\":\"Remesas de cobros y pagos\"},\"fieldValueByName\":{\"name\":\"In Progress\"}},"
        + "{\"content\":{\"title\":\"Informe de ventas por cliente\"},\"fieldValueByName\":{\"name\":\"Done\"}},"
        + "{\"content\":{\"title\":\"Importar facturas desde Excel\"},\"fieldValueByName\":{\"name\":\"Todo\"}},"
        + "{\"content\":{\"title\":\"Firma electrónica de albaranes\"},\"fieldValueByName\":{\"name\":\"Dropped / Archived\"}},"
        + "{\"content\":{\"title\":\"Beta de conciliación bancaria\"},\"fieldValueByName\":{\"name\":\"Beta\"}},"
        + "{\"content\":{\"title\":\"Nueva pantalla\"},\"fieldValueByName\":null},"
        + "{\"content\":{\"title\":\"OKR 2026 de producto\"},\"fieldValueByName\":{\"name\":\"Todo\"}},"
        + "{\"content\":{\"title\":\"[MCP] Servidor de herramientas\"},\"fieldValueByName\":{\"name\":\"Todo\"}},"
        + "{\"content\":{\"title\":\"Servidor MCP para agentes\"},\"fieldValueByName\":{\"name\":\"Todo\"}},"
        + "{\"content\":{\"title\":\"Precios por planes\"},\"fieldValueByName\":{\"name\":\"Todo\"}},"
        + "{\"content\":{\"title\":\"Trial de 30 días\"},\"fieldValueByName\":{\"name\":\"Done\"}},"
        + "{\"content\":{\"title\":\"Compatibilidad con Etendo Classic\"},\"fieldValueByName\":{\"name\":\"Done\"}},"
        + "{\"content\":{\"title\":\"Pago en cuotas\"},\"fieldValueByName\":{\"name\":\"Todo\"}},"
        + "{\"content\":{\"title\":\"Gestión de suscripción\"},\"fieldValueByName\":{\"name\":\"Todo\"}},"
        + "{\"content\":null,\"fieldValueByName\":{\"name\":\"Todo\"}}"
        + "]}}}}}";

    @Test
    @DisplayName("Status: delivered is available; any other status reads 'being evaluated'; dropped items are not sent")
    void statusPhrases() throws Exception {
      fake.responder = c -> ok(ROADMAP);

      JSONArray roadmap = SupportGithubInsights.roadmap("remesas de cobros", ALL_ON);

      assertEquals("lo estamos evaluando", estado(roadmap, "Remesas de cobros y pagos"));
      assertEquals("ya está disponible", estado(roadmap, "Informe de ventas por cliente"));
      assertEquals("lo estamos evaluando", estado(roadmap, "Importar facturas desde Excel"));
      assertEquals("lo estamos evaluando", estado(roadmap, "Beta de conciliación bancaria"));
      assertEquals("lo estamos evaluando", estado(roadmap, "Nueva pantalla"));
      assertFalse(roadmap.toString().contains("Firma electrónica"), "dropped items must not be sent: " + roadmap);
      assertEquals("lo estamos evaluando", SupportGithubInsights.statusPhrase("  IN PROGRESS "));
      assertEquals("lo estamos evaluando", SupportGithubInsights.statusPhrase("Planned"));
      assertEquals("lo estamos evaluando", SupportGithubInsights.statusPhrase("Something new"));
      assertEquals("lo estamos evaluando", SupportGithubInsights.statusPhrase(null));
      assertEquals("ya está disponible", SupportGithubInsights.statusPhrase(" DONE "));
      String all = roadmap.toString();
      for (String banned : new String[] { "trabajando", "previsto", "contemplado" }) {
        assertFalse(all.contains(banned), banned + " must not appear: " + all);
      }
    }

    @Test
    @DisplayName("Deny-list: OKR, MCP, Classic, per plan, trial, subscription, instalments and [tagged] items never leave")
    void denyList() throws Exception {
      fake.responder = c -> ok(ROADMAP);

      JSONArray roadmap = SupportGithubInsights.roadmap("remesas de cobros", ALL_ON);

      String all = roadmap.toString();
      for (String hidden : new String[] { "OKR", "MCP", "Classic", "planes", "Trial", "cuotas", "suscripción" }) {
        assertFalse(all.contains(hidden), hidden + " must not leave: " + all);
      }
      assertEquals(5, roadmap.length(), "the 5 public, non-dropped items stay: " + all);
      assertTrue(SupportGithubInsights.internalRoadmap("Suscripción mensual"), "accents do not dodge it");
      assertTrue(SupportGithubInsights.internalRoadmap("  [Interno] algo"));
      assertTrue(SupportGithubInsights.internalRoadmap("Soporte MCP"));
      assertFalse(SupportGithubInsights.internalRoadmap("Lamcpa"), "MCP matches whole words only");
      assertFalse(SupportGithubInsights.internalRoadmap("Trialeros"), "trial matches whole words only");
    }

    @Test
    @DisplayName("The roadmap goes with no dates and no ids: only title and phrase")
    void roadmapShape() throws Exception {
      fake.responder = c -> ok(ROADMAP);

      JSONObject first = SupportGithubInsights.roadmap("remesas", ALL_ON).getJSONObject(0);

      assertEquals(2, first.length());
      assertTrue(first.has("titulo") && first.has("estado"));
    }

    @Test
    @DisplayName("The roadmap is read with GraphQL for the configured project, and cached for 10 minutes")
    void roadmapRequestAndCache() throws Exception {
      fake.responder = c -> ok(ROADMAP);

      SupportGithubInsights.roadmap("remesas", ALL_ON);
      SupportGithubInsights.roadmap("facturas", ALL_ON);

      List<FakeHttp.Call> calls = fake.to("/graphql");
      assertEquals(1, calls.size(), "the second one came from the cache");
      JSONObject request = json(calls.get(0).body);
      assertTrue(request.getString("query").contains("projectV2"));
      assertEquals("etendo-ai", request.getJSONObject("variables").getString("owner"));
      assertEquals(1, request.getJSONObject("variables").getInt("number"));
      assertEquals("Bearer ghp_secret", calls.get(0).headers.get("Authorization"));
      assertEquals("POST", calls.get(0).method);
    }

    @Test
    @DisplayName("A failed or empty roadmap is not cached")
    void failureNotCached() throws Exception {
      fake.responder = c -> new SupportDiagnostics.Reply(502, "");
      assertEquals(0, SupportGithubInsights.roadmap("remesas", ALL_ON).length());
      fake.responder = c -> ok(ROADMAP);
      assertEquals(5, SupportGithubInsights.roadmap("remesas", ALL_ON).length());
      assertEquals(2, fake.to("/graphql").size());
    }

    @Test
    @DisplayName("Open issues: one search pinned to the repo, only the content words, at most 5 per page")
    void issuesRequest() throws Exception {
      fake.responder = c -> ok("{\"items\":[]}");

      SupportGithubInsights.issues("Hola, ¿cómo anulo una factura? repo:otro/secreto label:x", ALL_ON);

      List<FakeHttp.Call> calls = fake.to("/search/issues");
      assertEquals(1, calls.size());
      String url = calls.get(0).decodedUrl();
      assertTrue(url.startsWith("https://api.github.com/search/issues?per_page=5&q=repo:etendo-ai/etendo-ai is:issue is:open ("),
          url);
      assertTrue(url.contains("anulo") && url.contains("factura"), url);
      assertFalse(url.contains("otro/secreto"), "a typed qualifier never reaches GitHub: " + url);
      assertFalse(url.contains("label:"), url);
      assertEquals("GET", calls.get(0).method);
      assertEquals("Bearer ghp_secret", calls.get(0).headers.get("Authorization"));
      assertTrue(calls.get(0).headers.containsKey("User-Agent"));
    }

    @Test
    @DisplayName("Issue titles are cleaned: no [tags], no CamelCase or snake_case identifiers, no dangling words")
    void titleCleaning() {
      assertEquals("Falla al contabilizar", SupportGithubInsights.cleanIssueTitle(
          "[Datadog] Falla al contabilizar en DocumentPostingService"));
      assertEquals("Error al guardar", SupportGithubInsights.cleanIssueTitle("[Bug][P1]: Error al guardar en ad_column"));
      assertEquals("Los albaranes no se pueden duplicar", SupportGithubInsights.cleanIssueTitle(
          "  Los   albaranes no se pueden duplicar  "));
      assertEquals("", SupportGithubInsights.cleanIssueTitle("[Datadog] OrderLineService"));
    }

    @Test
    @DisplayName("Issues leave as the title ONLY: the body (it may hold other customers' data) never goes to the model")
    void issueMasking() throws Exception {
      String body = "Lo reportó ana@cliente.test sobre 0123456789ABCDEF0123456789ABCDEF en https://x.example/a?b=1 "
          + "(ETP-6046) con el IBAN 12345678901234 y mucho texto " + "x".repeat(400);
      fake.responder = c -> ok("{\"items\":[{\"number\":12,\"html_url\":\"https://github.com/o/r/issues/12\","
          + "\"user\":{\"login\":\"persona\"},\"created_at\":\"2026-01-01T00:00:00Z\","
          + "\"title\":\"[Datadog] Falla la factura en InvoiceService\","
          + "\"labels\":[{\"name\":\"interna\"}],\"body\":\"" + body + "\"},"
          + "{\"title\":\"[Datadog] ServiceOnly\",\"body\":null},"
          + "{\"title\":\"Sin cuerpo\",\"body\":null}]}");

      JSONArray issues = SupportGithubInsights.issues("factura falla", ALL_ON);

      assertEquals(2, issues.length(), "the one whose title is only an identifier is dropped");
      JSONObject first = issues.getJSONObject(0);
      assertEquals("Falla la factura", first.getString("titulo"));
      assertEquals(1, first.length(), "only the title: no body, no excerpt");
      String all = issues.toString();
      for (String leak : new String[] { "persona", "interna", "issues/12", "2026-01-01", "number", "labels",
          "ana@cliente.test", "0123456789ABCDEF", "https://", "ETP-6046", "12345678901234", "extracto", "Lo report" }) {
        assertFalse(all.contains(leak), leak + " leaked: " + all);
      }
      assertFalse(issues.getJSONObject(1).has("extracto"));
    }

    @Test
    @DisplayName("At most 5 issues, whatever GitHub answers")
    void issuesCapped() throws Exception {
      StringBuilder items = new StringBuilder("{\"items\":[");
      for (int i = 0; i < 9; i++) {
        items.append(i > 0 ? "," : "").append("{\"title\":\"Fallo ").append(i).append("\"}");
      }
      fake.responder = c -> ok(items + "]}");

      assertEquals(5, SupportGithubInsights.issues("fallo", ALL_ON).length());
    }

    @Test
    @DisplayName("Keywords: no accents, no stopwords, at most 5, no repeats; nothing to look up is no call")
    void keywords() {
      assertEquals(List.of("anular", "factura", "albaran"),
          SupportGithubInsights.keywords("Hola, ¿cómo puedo anular la factura del albarán? Gracias"));
      assertEquals(List.of("alfa1", "beta2", "gamma", "delta", "omega"),
          SupportGithubInsights.keywords("alfa1 beta2 gamma delta omega sigma alfa1"));
      assertTrue(SupportGithubInsights.keywords("hola, gracias. ¿cómo?").isEmpty());

      fake.responder = c -> ok("{}");
      assertEquals(0, SupportGithubInsights.issues("hola gracias", ALL_ON).length());
      assertEquals(0, SupportGithubInsights.roadmap("hola gracias", ALL_ON).length());
      assertTrue(fake.calls.isEmpty());
    }

    @Test
    @DisplayName("Without a GitHub token nothing is called")
    void disabled() {
      assertEquals(0, SupportGithubInsights.issues("factura", ALL_OFF).length());
      assertEquals(0, SupportGithubInsights.roadmap("factura", ALL_OFF).length());
      assertTrue(fake.calls.isEmpty());
    }

    @Test
    @DisplayName("Fail-soft: HTTP errors, network failures, malformed or GraphQL-error answers read empty")
    void failSoft() {
      for (SupportDiagnostics.Reply bad : new SupportDiagnostics.Reply[] { new SupportDiagnostics.Reply(500, "boom"),
          new SupportDiagnostics.Reply(-1, ""), ok("not json"), ok("{\"data\":null,\"errors\":[{\"message\":\"x\"}]}"),
          ok("{\"items\":\"nope\"}") }) {
        SupportGithubInsights.resetCache();
        fake.responder = c -> bad;
        assertEquals(0, SupportGithubInsights.issues("factura", ALL_ON).length());
        assertEquals(0, SupportGithubInsights.roadmap("factura", ALL_ON).length());
      }
      fake.responder = c -> {
        throw new IllegalStateException("transport exploded");
      };
      assertEquals(0, SupportGithubInsights.issues("factura", ALL_ON).length());
      assertEquals(0, SupportGithubInsights.roadmap("factura", ALL_ON).length());
    }

    private String estado(JSONArray roadmap, String title) throws Exception {
      for (int i = 0; i < roadmap.length(); i++) {
        if (title.equals(roadmap.getJSONObject(i).getString("titulo"))) {
          return roadmap.getJSONObject(i).getString("estado");
        }
      }
      throw new AssertionError(title + " is not in " + roadmap);
    }
  }

  // -------------------------------------------------------------------------
  // Known errors
  // -------------------------------------------------------------------------
  @Nested
  @DisplayName("Known errors")
  class KnownErrors {

    static final String TABLE = "{\"errors\":["
        + "{\"id\":\"a\",\"match\":\"no standard cost\",\"explicacion\":\"Falta el coste del producto.\","
        + "\"que_hacer\":\"Define el coste en la ficha del producto.\",\"ticket\":\"ETP-1\"},"
        + "{\"id\":\"b\",\"match\":\"timeout\",\"path\":\"/sws/neo/invoice\",\"explicacion\":\"La factura tarda.\"},"
        + "{\"id\":\"off\",\"match\":\".*\",\"explicacion\":\"No debería salir.\",\"activo\":false},"
        + "{\"id\":\"a\",\"match\":\"cost\",\"explicacion\":\"Repetida.\"},"
        + "{\"id\":\"badrx\",\"match\":\"(unclosed\",\"explicacion\":\"Mala.\"},"
        + "{\"id\":\"nomatch\",\"explicacion\":\"Sin match.\"},"
        + "{\"match\":\"x\",\"explicacion\":\"Sin id.\"},"
        + "\"not an object\"]}";

    private JSONObject context(String... messagesAndPaths) throws Exception {
      JSONArray errors = new JSONArray();
      for (int i = 0; i < messagesAndPaths.length; i += 2) {
        errors.put(new JSONObject().put("message", messagesAndPaths[i]).put("path", messagesAndPaths[i + 1]));
      }
      return new JSONObject().put("errors", errors);
    }

    @Test
    @DisplayName("Malformed, repeated and switched-off entries are dropped; the rest load")
    void loading() {
      List<SupportKnownErrors.Entry> table = SupportKnownErrors.load(TABLE);

      assertEquals(2, table.size());
      assertEquals("a", table.get(0).id);
      assertEquals("b", table.get(1).id);
      assertEquals("Falta el coste del producto.", table.get(0).explicacion, "the first one with an id wins");
    }

    @Test
    @DisplayName("A broken table or one without an errors list is empty, not an exception")
    void brokenTable() {
      assertTrue(SupportKnownErrors.load("{not json").isEmpty());
      assertTrue(SupportKnownErrors.load("{\"errors\":\"x\"}").isEmpty());
      assertTrue(SupportKnownErrors.load("{}").isEmpty());
    }

    @Test
    @DisplayName("The shipped table (known-errors.json) loads, and is empty today")
    void shippedTable() {
      assertTrue(SupportKnownErrors.loadResource().isEmpty());
      assertEquals(0, SupportKnownErrors.render(SupportKnownErrors.find(new JSONObject())).length());
    }

    @Test
    @DisplayName("Match is a case-insensitive regex on the message; path narrows it; newest error first")
    void matching() throws Exception {
      List<SupportKnownErrors.Entry> table = SupportKnownErrors.load(TABLE);

      List<SupportKnownErrors.Entry> found = SupportKnownErrors.find(
          context("Connection TIMEOUT", "/sws/neo/invoice/:id", "No Standard Cost defined", "/sws/neo/product"), table);
      assertEquals(List.of("a", "b"), ids(found), "the most recent error's entry comes first");

      assertTrue(SupportKnownErrors.find(context("Connection timeout", "/sws/neo/order"), table).isEmpty(),
          "the path does not match");
      assertEquals(List.of("a"), ids(SupportKnownErrors.find(
          context("no standard cost", "/x", "No standard cost again", "/y"), table)), "no repeats");
      assertTrue(SupportKnownErrors.find(context("", "/x"), table).isEmpty());
      assertTrue(SupportKnownErrors.find(new JSONObject(), table).isEmpty());
      assertTrue(SupportKnownErrors.find(null, table).isEmpty());
    }

    @Test
    @DisplayName("What leaves is the explanation and what to do: never the id or the ticket; tracked ones say the team is on it")
    void rendering() throws Exception {
      SupportKnownErrors.entries.set(SupportKnownErrors.load(TABLE));

      JSONArray out = SupportKnownErrors.render(SupportKnownErrors.find(
          context("No standard cost defined", "/x", "timeout", "/sws/neo/invoice")));

      assertEquals(2, out.length());
      JSONObject b = out.getJSONObject(0); // the newest error's entry first
      assertEquals("La factura tarda.", b.getString("explicacion"));
      assertFalse(b.has("queHacer"));
      JSONObject a = out.getJSONObject(1);
      assertEquals("Falta el coste del producto. El equipo ya lo conoce y lo está arreglando.", a.getString("explicacion"));
      assertEquals("Define el coste en la ficha del producto.", a.getString("queHacer"));
      assertFalse(out.toString().contains("ETP-1"));
      assertFalse(out.toString().contains("\"id\""));
    }

    @Test
    @DisplayName("At most 3 entries go to the prompt")
    void capped() throws Exception {
      StringBuilder table = new StringBuilder("{\"errors\":[");
      for (int i = 0; i < 5; i++) {
        table.append(i > 0 ? "," : "").append("{\"id\":\"e").append(i).append("\",\"match\":\"fallo\",\"explicacion\":\"E")
            .append(i).append("\"}");
      }
      table.append("]}");
      JSONArray out = SupportKnownErrors.render(SupportKnownErrors.find(context("fallo", "/x"),
          SupportKnownErrors.load(table.toString())));
      assertEquals(3, out.length());
    }

    private List<String> ids(List<SupportKnownErrors.Entry> found) {
      List<String> ids = new ArrayList<>();
      for (SupportKnownErrors.Entry e : found) {
        ids.add(e.id);
      }
      return ids;
    }
  }

  // -------------------------------------------------------------------------
  // Server log (Datadog)
  // -------------------------------------------------------------------------
  @Nested
  @DisplayName("Server log (Datadog)")
  class BackendLogs {

    static final String RID = "a1b2c3d4-e5f6-4890-abcd-ef1234567890";

    private JSONObject context(String... ridsAndTimes) throws Exception {
      JSONArray errors = new JSONArray();
      for (int i = 0; i < ridsAndTimes.length; i += 2) {
        JSONObject e = new JSONObject().put("message", "error");
        if (ridsAndTimes[i] != null) {
          e.put("request_id", ridsAndTimes[i]);
        }
        if (ridsAndTimes[i + 1] != null) {
          e.put("at", ridsAndTimes[i + 1]);
        }
        errors.put(e);
      }
      return new JSONObject().put("errors", errors);
    }

    private String event(String level, String logger, String msg, String extraEtendo) {
      return "{\"attributes\":{\"status\":\"" + level.toLowerCase() + "\",\"message\":\"raw " + msg + "\","
          + "\"attributes\":{\"level\":\"" + level + "\",\"logger\":{\"name\":\"" + logger + "\"},"
          + "\"etendo\":{\"msg\":\"" + msg + "\"" + extraEtendo + "}}}}";
    }

    @Test
    @DisplayName("Only environments of the setting, and only with both Datadog keys")
    void enabledRules() {
      assertTrue(SupportBackendLogs.enabled("app.etendo.ai", ALL_ON));
      assertTrue(SupportBackendLogs.enabled("app.etendo.software", ALL_ON), "the list is trimmed");
      assertFalse(SupportBackendLogs.enabled("localhost", ALL_ON));
      assertFalse(SupportBackendLogs.enabled(null, ALL_ON));
      assertFalse(SupportBackendLogs.enabled("app.etendo.ai", ALL_OFF));
      assertFalse(SupportBackendLogs.enabled("app.etendo.ai", SupportDiagnosticsConfig.builder()
          .githubRepo("r/r").roadmapOwner("o").roadmapNumber(1).datadogApiKey("dd-api").datadogApiUrl("u")
          .datadogLogsQuery("q").datadogLogsEnvironments("app.etendo.ai").build()), "one key is not enough");
    }

    @Test
    @DisplayName("Request ids: only the front's own shape (a v4 UUID), newest first, no repeats, at most 3")
    void requestIds() throws Exception {
      String a = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
      String b = "bbbbbbbb-bbbb-4bbb-9bbb-bbbbbbbbbbbb";
      String c = "cccccccc-cccc-4ccc-accc-cccccccccccc";
      JSONObject ctx = context("short", null, "has space 12345", null, RID, "2026-11-30T10:00:00Z",
          RID, "2026-11-30T10:05:00Z", a, null, b, null, c, null);

      List<SupportBackendLogs.RequestRef> ids = SupportBackendLogs.requestIds(ctx);

      assertEquals(3, ids.size());
      assertEquals(c, ids.get(0).id);
      assertEquals(b, ids.get(1).id);
      assertEquals(a, ids.get(2).id);
      List<SupportBackendLogs.RequestRef> two = SupportBackendLogs.requestIds(context("short", null, RID, "x", RID, "y"));
      assertEquals(1, two.size());
      assertEquals("y", two.get(0).at, "of the repeated id, the newest error's time");
      assertTrue(SupportBackendLogs.requestIds(null).isEmpty());
    }

    @Test
    @DisplayName("Negative: anything that is not the exact UUID v4 shape is ignored (words, other lengths, upper case, "
        + "wrong version, extra characters, query syntax)")
    void requestIdsRejectNonUuid() throws Exception {
      String[] bad = { "abcdefgh12345678", "payments-service", "a1b2c3d4e5f64890abcdef1234567890",
          "A1B2C3D4-E5F6-4890-ABCD-EF1234567890", "a1b2c3d4-e5f6-1890-abcd-ef1234567890",
          "a1b2c3d4-e5f6-4890-cbcd-ef1234567890", RID + "x", " " + RID + "x", "*", "a1b2c3d4-e5f6-4890-abcd-ef12345678*",
          RID + " OR @client:other", "@etendo.request_id:*" };
      for (String id : bad) {
        assertTrue(SupportBackendLogs.requestIds(context(id, null)).isEmpty(), "accepted: " + id);
      }
      assertEquals(1, SupportBackendLogs.requestIds(context(RID, null)).size());
      assertEquals(1, SupportBackendLogs.requestIds(context("  " + RID + "  ", null)).size(), "trimmed");
    }

    @Test
    @DisplayName("Negative: an error time older than 6 hours (or in the future) is not looked up; a recent or unknown one is")
    void requestIdsLimitTheAge() throws Exception {
      // The test clock is 2026-11-30T12:00:00Z.
      assertTrue(SupportBackendLogs.requestIds(context(RID, "2026-11-30T05:59:00Z")).isEmpty(), "just over 6 h");
      assertTrue(SupportBackendLogs.requestIds(context(RID, "2026-11-01T10:00:00Z")).isEmpty(), "a month ago");
      assertTrue(SupportBackendLogs.requestIds(context(RID, "2026-11-30T12:30:00Z")).isEmpty(), "in the future");
      assertEquals(1, SupportBackendLogs.requestIds(context(RID, "2026-11-30T06:01:00Z")).size());
      assertEquals(1, SupportBackendLogs.requestIds(context(RID, "2026-11-30T12:03:00Z")).size(), "small clock skew");
      assertEquals(1, SupportBackendLogs.requestIds(context(RID, null)).size(), "no time: the last half hour");
      assertEquals(1, SupportBackendLogs.requestIds(context(RID, "yesterday")).size(), "unreadable: the last half hour");
      // End to end: an old error makes no Datadog call at all.
      assertEquals("", SupportBackendLogs.summary(context(RID, "2026-11-29T10:00:00Z"), "app.etendo.ai", ALL_ON));
      assertTrue(fake.calls.isEmpty());
    }

    @Test
    @DisplayName("The window is 15 minutes either side of the error; without a usable time, the last half hour")
    void window() {
      Instant now = Instant.parse("2026-11-30T12:00:00Z");

      Instant[] w = SupportBackendLogs.timeRange("2026-11-30T10:00:00.000Z", now);
      assertEquals(Instant.parse("2026-11-30T09:45:00Z"), w[0]);
      assertEquals(Instant.parse("2026-11-30T10:15:00Z"), w[1]);

      Instant[] noZone = SupportBackendLogs.timeRange("2026-11-30T10:00:00", now);
      assertEquals(Instant.parse("2026-11-30T09:45:00Z"), noZone[0], "no zone reads as UTC");

      for (String bad : new String[] { null, "", "yesterday" }) {
        Instant[] fallback = SupportBackendLogs.timeRange(bad, now);
        assertEquals(Instant.parse("2026-11-30T11:30:00Z"), fallback[0]);
        assertEquals(Instant.parse("2026-11-30T12:00:00Z"), fallback[1]);
      }
    }

    @Test
    @DisplayName("The summary keeps WARN/ERROR only, de-duplicated, ERROR first, and masks ids, emails, links, numbers and SQL")
    void summaryMasking() throws Exception {
      JSONArray events = new JSONArray("["
          + event("INFO", "com.etendoerp.go.Foo", "all good", "") + ","
          + event("WARN", "com.etendoerp.go.invoice.InvoiceService", "Aviso de ana@cliente.test", ",\"error_owner\":\"func\"") + ","
          + event("ERROR", "com.etendoerp.go.invoice.InvoiceService", "Falla el 0123456789ABCDEF0123456789ABCDEF "
              + "con a1b2c3d4-e5f6-7890-abcd-ef1234567890 en https://x.example/y y 12345678901 ok", ",\"error_owner\":\"platform\",\"error_known\":\"nuevo\"") + ","
          + event("ERROR", "com.etendoerp.go.invoice.InvoiceService", "Falla el 0123456789ABCDEF0123456789ABCDEF "
              + "con a1b2c3d4-e5f6-7890-abcd-ef1234567890 en https://x.example/y y 12345678901 ok", ",\"error_owner\":\"platform\",\"error_known\":\"nuevo\"") + ","
          + event("ERROR", "com.etendoerp.go.db.Dao", "could not execute: select * from c_invoice where email = 'x@y.z'", ",\"error_known\":\"conocido-12\"")
          + "]");

      List<SupportBackendLogs.Line> lines = SupportBackendLogs.summarize(events);

      assertEquals(3, lines.size(), "INFO dropped, the repeated ERROR merged");
      assertEquals("ERROR", lines.get(0).level);
      assertEquals("ERROR", lines.get(1).level);
      assertEquals("WARN", lines.get(2).level);
      assertEquals("InvoiceService", lines.get(0).component, "the short class name");
      assertEquals("Falla el <id> con <id> en <enlace> y <n> ok", lines.get(0).message);
      assertTrue(lines.get(0).fresh);
      assertEquals("fallo de la aplicación", lines.get(0).owner);
      assertEquals("could not execute: … (consulta SQL omitida)", lines.get(1).message);
      assertEquals("conocido-12", lines.get(1).known);
      assertEquals("Aviso de <email>", lines.get(2).message);
      assertEquals("datos o configuración de la cuenta del usuario", lines.get(2).owner);
    }

    @Test
    @DisplayName("At most 6 lines and 300 characters per message")
    void summaryCaps() throws Exception {
      StringBuilder events = new StringBuilder("[");
      for (int i = 0; i < 10; i++) {
        events.append(i > 0 ? "," : "").append(event("ERROR", "a.B" + i, "m" + i + " " + "z".repeat(400), ""));
      }
      List<SupportBackendLogs.Line> lines = SupportBackendLogs.summarize(new JSONArray(events + "]"));
      assertEquals(6, lines.size());
      assertTrue(lines.get(0).message.length() <= 300);
    }

    @Test
    @DisplayName("The search is built by the core: log group + the ATTRIBUTE request id (not full text), +-15 min, 50 events; keys in headers")
    void searchRequest() throws Exception {
      fake.responder = c -> ok("{\"data\":[" + event("ERROR", "a.Svc", "Falla", "") + "]}");

      String text = SupportBackendLogs.summary(context(RID, "2026-11-30T10:00:00Z"), "app.etendo.ai", ALL_ON);

      List<FakeHttp.Call> calls = fake.to("/api/v2/logs/events/search");
      assertEquals(1, calls.size());
      assertEquals("https://api.datadog.test/api/v2/logs/events/search", calls.get(0).url);
      assertEquals("dd-api", calls.get(0).headers.get("DD-API-KEY"));
      assertEquals("dd-app", calls.get(0).headers.get("DD-APPLICATION-KEY"));
      JSONObject body = json(calls.get(0).body);
      assertEquals("@aws.awslogs.logGroup:\"/ecs/etendo-production\" @etendo.request_id:\"" + RID + "\"",
          body.getJSONObject("filter").getString("query"));
      assertEquals("2026-11-30T09:45:00Z", body.getJSONObject("filter").getString("from"));
      assertEquals("2026-11-30T10:15:00Z", body.getJSONObject("filter").getString("to"));
      assertEquals(50, body.getJSONObject("page").getInt("limit"));
      assertEquals("- Petición 1:\n  - ERROR en Svc: «Falla»", text);
      assertFalse(text.contains(RID), "the request id never goes to the Copilot");
    }

    @Test
    @DisplayName("The answer for a request id is reused for a minute (one Datadog call), and a failure is not remembered")
    void searchCache() throws Exception {
      long[] clock = { 1_000_000L };
      java.util.function.LongSupplier previous = SupportBackendLogs.clockMs;
      SupportBackendLogs.clockMs = () -> clock[0];
      try {
        fake.responder = c -> ok("{\"data\":[" + event("ERROR", "a.Svc", "Falla", "") + "]}");
        String first = SupportBackendLogs.summary(context(RID, "2026-11-30T10:00:00Z"), "app.etendo.ai", ALL_ON);
        String second = SupportBackendLogs.summary(context(RID, "2026-11-30T10:00:00Z"), "app.etendo.ai", ALL_ON);
        assertEquals(first, second);
        assertEquals(1, fake.to("/api/v2/logs/events/search").size(), "second turn served from the cache");

        clock[0] += SupportBackendLogs.CACHE_TTL.toMillis() + 1;
        SupportBackendLogs.summary(context(RID, "2026-11-30T10:00:00Z"), "app.etendo.ai", ALL_ON);
        assertEquals(2, fake.to("/api/v2/logs/events/search").size(), "expired: asked again");

        SupportBackendLogs.clearCache();
        fake.calls.clear();
        fake.responder = c -> new SupportDiagnostics.Reply(500, "boom");
        assertEquals("", SupportBackendLogs.summary(context(RID, null), "app.etendo.ai", ALL_ON));
        SupportBackendLogs.summary(context(RID, null), "app.etendo.ai", ALL_ON);
        assertEquals(2, fake.to("/api/v2/logs/events/search").size(), "a failure is retried, not cached");
      } finally {
        SupportBackendLogs.clockMs = previous;
      }
    }

    @Test
    @DisplayName("Disabled (other environment, no keys, no request id): not a single call")
    void noCall() throws Exception {
      assertEquals("", SupportBackendLogs.summary(context(RID, null), "localhost", ALL_ON));
      assertEquals("", SupportBackendLogs.summary(context(RID, null), "app.etendo.ai", ALL_OFF));
      assertEquals("", SupportBackendLogs.summary(context("short", null), "app.etendo.ai", ALL_ON));
      assertEquals("", SupportBackendLogs.summary(new JSONObject(), "app.etendo.ai", ALL_ON));
      assertTrue(fake.calls.isEmpty());
    }

    @Test
    @DisplayName("Rendering: known and unclassified markers, origin, 'nothing logged' and nothing found")
    void rendering() {
      SupportBackendLogs.Line known = new SupportBackendLogs.Line("ERROR", "Svc", "Falla", "k-1", false, "fallo de la aplicación");
      SupportBackendLogs.Line fresh = new SupportBackendLogs.Line("WARN", "", "Aviso", null, true, null);

      String text = SupportBackendLogs.render(List.of(
          new SupportBackendLogs.RequestLog(true, List.of(known, fresh)),
          new SupportBackendLogs.RequestLog(false, List.of()),
          new SupportBackendLogs.RequestLog(true, List.of())));

      assertEquals("- Petición 1:\n"
          + "  - ERROR en Svc: «Falla» [error ya conocido por el equipo (k-1); origen probable: fallo de la aplicación]\n"
          + "  - WARN en ?: «Aviso» [error no clasificado todavía]\n"
          + "- Petición 2: el servidor no registró errores ni avisos.", text);
      assertEquals("", SupportBackendLogs.render(List.of(new SupportBackendLogs.RequestLog(false, List.of()))));
    }

    @Test
    @DisplayName("Fail-soft: HTTP error, network failure and malformed answer read as no log")
    void failSoft() throws Exception {
      for (SupportDiagnostics.Reply bad : new SupportDiagnostics.Reply[] { new SupportDiagnostics.Reply(403, "forbidden"),
          new SupportDiagnostics.Reply(-1, ""), ok("not json") }) {
        fake.responder = c -> bad;
        assertEquals("", SupportBackendLogs.summary(context(RID, null), "app.etendo.ai", ALL_ON));
      }
      fake.responder = c -> {
        throw new IllegalStateException("boom");
      };
      assertEquals("", SupportBackendLogs.summary(context(RID, null), "app.etendo.ai", ALL_ON));
    }
  }

  // -------------------------------------------------------------------------
  // The whole call
  // -------------------------------------------------------------------------
  @Nested
  @DisplayName("SupportDiagnostics.run")
  class Run {

    static final String RID = "a1b2c3d4-e5f6-4890-abcd-ef1234567890";

    private JSONObject context() throws Exception {
      return new JSONObject().put("errors", new JSONArray().put(new JSONObject()
          .put("message", "No standard cost defined").put("path", "/sws/neo/product").put("request_id", RID)));
    }

    private void respondEverything() {
      fake.responder = c -> {
        if (c.url.contains("/graphql")) {
          return ok(Github.ROADMAP);
        }
        if (c.url.contains("/search/issues")) {
          return ok("{\"items\":[{\"title\":\"Falla el coste\",\"body\":\"detalle\"}]}");
        }
        return ok("{\"data\":[{\"attributes\":{\"attributes\":{\"level\":\"ERROR\",\"logger\":{\"name\":\"a.CostService\"},"
            + "\"etendo\":{\"msg\":\"Sin coste\"}}}}]}");
      };
    }

    @Test
    @DisplayName("The four parts come back in the contract shape")
    void contract() throws Exception {
      SupportKnownErrors.entries.set(SupportKnownErrors.load(KnownErrors.TABLE));
      respondEverything();

      JSONObject out = SupportDiagnostics.run("¿Por qué falla el coste del producto?", context(), "app.etendo.ai");

      assertEquals(5, out.getJSONArray("roadmap").length());
      assertEquals("Falla el coste", out.getJSONArray("issues").getJSONObject(0).getString("titulo"));
      assertFalse(out.getJSONArray("issues").getJSONObject(0).has("extracto"), "titles only");
      assertEquals(1, out.getJSONArray("knownErrors").length());
      assertEquals("- Petición 1:\n  - ERROR en CostService: «Sin coste»", out.getString("serverLog"));
      assertEquals(4, out.length());
      assertFalse(out.toString().contains("ghp_secret") || out.toString().contains("dd-api")
          || out.toString().contains(RID), "no secret and no request id leave");
    }

    @Test
    @DisplayName("Nothing configured: empty parts and not a single call; serverLog is absent, not empty")
    void nothingConfigured() throws Exception {
      SupportDiagnostics.configSource = () -> ALL_OFF;

      JSONObject out = SupportDiagnostics.run("factura", context(), "app.etendo.ai");

      assertEquals(0, out.getJSONArray("roadmap").length());
      assertEquals(0, out.getJSONArray("issues").length());
      assertEquals(0, out.getJSONArray("knownErrors").length());
      assertFalse(out.has("serverLog"));
      assertTrue(fake.calls.isEmpty());
    }

    @Test
    @DisplayName("Fail-soft: a part that blows up or answers badly is empty and the others still come back")
    void oneFails() throws Exception {
      fake.responder = c -> {
        if (c.url.contains("/graphql")) {
          throw new IllegalStateException("github down");
        }
        if (c.url.contains("/search/issues")) {
          return ok("{\"items\":[{\"title\":\"Falla el coste\"}]}");
        }
        return new SupportDiagnostics.Reply(500, "");
      };

      JSONObject out = SupportDiagnostics.run("coste producto", context(), "app.etendo.ai");

      assertEquals(0, out.getJSONArray("roadmap").length());
      assertEquals(1, out.getJSONArray("issues").length());
      assertFalse(out.has("serverLog"));
    }

    @Test
    @DisplayName("Timeout: a part that never answers is cut at the total budget and the call still returns")
    void timeout() throws Exception {
      SupportDiagnostics.totalBudget = Duration.ofMillis(400);
      fake.responder = c -> {
        if (c.url.contains("/search/issues")) {
          return ok("{\"items\":[{\"title\":\"Falla el coste\"}]}");
        }
        try {
          Thread.sleep(20_000);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        return ok("{}");
      };

      long start = System.nanoTime();
      JSONObject out = SupportDiagnostics.run("coste producto", context(), "app.etendo.ai");
      long ms = (System.nanoTime() - start) / 1_000_000;

      assertTrue(ms < 3_000, "took " + ms + " ms");
      assertEquals(1, out.getJSONArray("issues").length(), "what was ready in time stays");
      assertEquals(0, out.getJSONArray("roadmap").length());
      assertFalse(out.has("serverLog"));
    }

    @Test
    @DisplayName("The parts run in parallel: three slow calls cost one wait, not three")
    void parallel() throws Exception {
      fake.responder = c -> {
        try {
          Thread.sleep(500);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        return ok("{}");
      };

      long start = System.nanoTime();
      SupportDiagnostics.run("coste producto", context(), "app.etendo.ai");
      long ms = (System.nanoTime() - start) / 1_000_000;

      assertEquals(3, fake.calls.size());
      assertTrue(ms < 1_300, "took " + ms + " ms");
    }

    @Test
    @DisplayName("Rate limit: 10 calls a minute per user, in memory; another user and the next minute are unaffected")
    void rateLimit() {
      long[] clock = { 5_000_000L };
      java.util.function.LongSupplier previous = SupportDiagnostics.clockMs;
      SupportDiagnostics.clockMs = () -> clock[0];
      try {
        for (int i = 0; i < SupportDiagnostics.RATE_LIMIT; i++) {
          assertTrue(SupportDiagnostics.allowCall("user-a"), "call " + (i + 1));
          clock[0] += 1_000;
        }
        assertFalse(SupportDiagnostics.allowCall("user-a"), "the 11th within the minute");
        assertTrue(SupportDiagnostics.allowCall("user-b"), "another user has its own count");
        clock[0] += 51_000;  // the first calls leave the window
        assertTrue(SupportDiagnostics.allowCall("user-a"));
        clock[0] += 120_000;
        for (int i = 0; i < SupportDiagnostics.RATE_LIMIT; i++) {
          assertTrue(SupportDiagnostics.allowCall("user-a"));
        }
        assertFalse(SupportDiagnostics.allowCall("user-a"));
      } finally {
        SupportDiagnostics.clockMs = previous;
        SupportDiagnostics.resetRateLimit();
      }
    }

    @Test
    @DisplayName("Bounded pool: when every thread is busy and the queue is full, a task is refused and its part reads empty")
    void boundedPool() throws Exception {
      // Its own pool, with the production bounds: saturating the shared one would make this test depend
      // on the tasks every other test left running there.
      java.util.concurrent.ExecutorService shared = SupportDiagnostics.pool.get();
      java.util.concurrent.ExecutorService own = SupportDiagnostics.newPool();
      SupportDiagnostics.pool.set(own);
      java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
      List<java.util.concurrent.Future<String>> held = new ArrayList<>();
      try {
        for (int i = 0; i < SupportDiagnostics.POOL_MAX_THREADS + SupportDiagnostics.POOL_QUEUE; i++) {
          held.add(SupportDiagnostics.submit(() -> {
            release.await();
            return "x";
          }));
        }
        java.util.concurrent.Future<String> refused = SupportDiagnostics.submit(() -> "never");
        assertTrue(refused.isDone(), "refused at once, no new thread");
        assertEquals("empty", SupportDiagnostics.await(refused, System.nanoTime() + 1_000_000_000L, "empty", "test"));
        release.countDown();
        for (java.util.concurrent.Future<String> f : held) {
          assertEquals("x", f.get(5, java.util.concurrent.TimeUnit.SECONDS));
        }
      } finally {
        release.countDown();
        SupportDiagnostics.pool.set(shared);
        own.shutdownNow();
      }
    }

    @Test
    @DisplayName("A question and a context with nothing in them still answer 'nothing', with the empty keys")
    void emptyInput() throws Exception {
      JSONObject out = SupportDiagnostics.run("", new JSONObject(), "app.etendo.ai");

      assertEquals(3, out.length());
      assertNull(out.optString("serverLog", null));
    }
  }
}
