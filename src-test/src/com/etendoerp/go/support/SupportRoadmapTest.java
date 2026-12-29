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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * The roadmap lookup of the Copilot's {@code check_roadmap} tool (Epic ETP-3504, 12-14; flag
 * {@code support-roadmap-tool}): matching of the topic, the plain-language statuses, the generic project
 * fields, paging past 100 items, the related issues and the answers when nothing is found or GitHub fails.
 * GitHub is replaced by {@link SupportDiagnosticsTest.FakeHttp} and the settings by a fixed
 * {@link SupportDiagnosticsConfig}, with fixtures shaped like the GraphQL answer of a Projects v2 board.
 *
 * @covers com.etendoerp.go.support.SupportRoadmap
 * @covers com.etendoerp.go.support.SupportRoadmapMatcher
 */
class SupportRoadmapTest {

  /** The case of the 10-12 production test, in the words a model would give the tool. */
  private static final String ARS_TOPIC = "cuentas financieras que se puedan crear en todas las monedas activas (ARS)";

  private SupportDiagnosticsTest.FakeHttp fake;
  private SupportDiagnostics.Http previousHttp;
  private Duration previousBudget;

  @BeforeEach
  void install() {
    fake = new SupportDiagnosticsTest.FakeHttp();
    previousHttp = SupportDiagnostics.http;
    previousBudget = SupportRoadmap.budget;
    SupportDiagnostics.http = fake;
    SupportRoadmap.resetCache();
  }

  @AfterEach
  void uninstall() {
    SupportDiagnostics.http = previousHttp;
    SupportRoadmap.budget = previousBudget;
    SupportRoadmap.resetCache();
  }

  // --- fixtures: the shape of the GraphQL answer ---

  private static String single(String field, String name) {
    return "{\"__typename\":\"ProjectV2ItemFieldSingleSelectValue\",\"name\":\"" + name + "\",\"field\":{\"name\":\""
        + field + "\"}}";
  }

  private static String date(String field, String date) {
    return "{\"__typename\":\"ProjectV2ItemFieldDateValue\",\"date\":\"" + date + "\",\"field\":{\"name\":\"" + field
        + "\"}}";
  }

  private static String iteration(String field, String title, String start, int days) {
    return "{\"__typename\":\"ProjectV2ItemFieldIterationValue\",\"title\":\"" + title + "\",\"startDate\":\"" + start
        + "\",\"duration\":" + days + ",\"field\":{\"name\":\"" + field + "\"}}";
  }

  private static String text(String field, String text) {
    return "{\"__typename\":\"ProjectV2ItemFieldTextValue\",\"text\":\"" + text + "\",\"field\":{\"name\":\"" + field
        + "\"}}";
  }

  private static String node(String title, String body, String... fieldValues) {
    return "{\"content\":{\"title\":\"" + title + "\",\"body\":" + JSONObject.quote(body)
        + "},\"fieldValues\":{\"nodes\":[" + String.join(",", fieldValues) + "]}}";
  }

  private static String page(boolean hasNext, String cursor, String... nodes) {
    return "{\"data\":{\"organization\":{\"projectV2\":{\"items\":{\"pageInfo\":{\"hasNextPage\":" + hasNext
        + ",\"endCursor\":" + (cursor == null ? "null" : "\"" + cursor + "\"") + "},\"nodes\":["
        + String.join(",", nodes) + "]}}}}}";
  }

  private static String issues(String... items) {
    return "{\"items\":[" + String.join(",", items) + "]}";
  }

  private static String issue(String title, String body) {
    return "{\"title\":" + JSONObject.quote(title) + ",\"body\":" + JSONObject.quote(body) + "}";
  }

  /** GitHub with one page of roadmap items, one list of open issues and no open pull requests. */
  private void github(String projectPage, String issueList) {
    github(projectPage, issueList, issues());
  }

  /** GitHub with one page of roadmap items, one list of open issues and one of open pull requests. */
  private void github(String projectPage, String issueList, String pullList) {
    fake.responder = c -> {
      if (c.url.contains("/graphql")) {
        return SupportDiagnosticsTest.ok(projectPage);
      }
      return SupportDiagnosticsTest.ok(c.decodedUrl().contains("is:pr") ? pullList : issueList);
    };
  }

  private static JSONObject lookup(String topic) throws Exception {
    return SupportRoadmap.lookup(topic, SupportDiagnosticsTest.ALL_ON);
  }

  // ---------------------------------------------------------------------------------------------
  // Matching
  // ---------------------------------------------------------------------------------------------

  @Nested
  @DisplayName("Topic matching")
  class Matching {

    private boolean matches(String topic, String title) {
      return SupportRoadmapMatcher.score(SupportRoadmapMatcher.parse(topic), title, "").isMatch();
    }

    @Test
    @DisplayName("The 10-12 case: 'financial accounts in all active currencies (ARS)' finds the team's own wording")
    void arsCase() {
      assertTrue(matches(ARS_TOPIC, "Multimoneda en cuentas bancarias"));
      assertTrue(matches(ARS_TOPIC, "Cuentas financieras en cualquier moneda"));
      assertTrue(matches("multi-currency bank accounts", "Multimoneda en cuentas financieras"));
      assertTrue(matches("financial accounts in every currency", "Cuentas bancarias en divisas"));
    }

    @Test
    @DisplayName("Negative: unrelated items, or items that share only one of the two ideas, do not match")
    void unrelatedItemsDoNotMatch() {
      assertFalse(matches(ARS_TOPIC, "Informes de ventas por cliente"));
      assertFalse(matches(ARS_TOPIC, "Cuentas por cobrar"));
      assertFalse(matches("cuentas financieras en monedas", "Facturas recurrentes"));
    }

    @Test
    @DisplayName("12-15: sharing only generic words (clientes, facturas, portal) is not covering the idea: no false 'already covered'")
    void genericOverlapDoesNotCover() {
      // Bizum payments in the portal vs the portal's document consultation: shares 'cliente' and 'portal' only.
      assertFalse(matches("pagar facturas con Bizum en el portal del cliente", "Portal del cliente: consulta de documentos de venta"));
      assertFalse(matches("recordatorios por WhatsApp a clientes con facturas vencidas", "Portal del cliente: consulta de documentos de venta"));
      assertFalse(matches("recordatorios por WhatsApp a clientes con facturas vencidas", "Facturas recurrentes a clientes"));
      assertFalse(matches("avisar a un cliente por WhatsApp cuando su factura vence", "Factura electronica para clientes"));
      // The body counts for the generic part only: a body that names the customers and invoices is still not WhatsApp.
      assertFalse(SupportRoadmapMatcher.score(SupportRoadmapMatcher.parse("recordatorios por WhatsApp a clientes con facturas vencidas"),
          "Cobros", "Seguimiento de clientes y facturas vencidas").isMatch());
    }

    @Test
    @DisplayName("12-15: true positives stay: the item names the core of the suggestion")
    void coreOfTheSuggestionStillCovers() {
      assertTrue(matches("campos personalizados en clientes", "Campos Personalizados"));
      assertTrue(matches("campos personalizados en clientes", "Campos personalizados en la ficha de clientes"));
      assertTrue(matches("recordatorios por WhatsApp a clientes con facturas vencidas", "Recordatorios de facturas vencidas por WhatsApp"));
      assertTrue(matches("hay mejoras del portal del cliente", "Portal del cliente: consulta de documentos de venta"));
      assertTrue(matches("informe de impuestos", "Informe de impuestos"));
    }

    @Test
    @DisplayName("12-17: the user's own sentence ('generar remesas de cobros para mandar al banco') finds 'Remesas de cobros y pagos'")
    void remittanceQuestionFindsTheItem() {
      String item = "Remesas de cobros y pagos";
      assertTrue(matches("¿Puedo generar remesas de cobros para mandar al banco?", item));
      assertTrue(matches("generar remesas de cobros para enviar al banco", item));
      assertTrue(matches("remesas de cobros bancarias", item));
      assertTrue(matches("remesa de cobro", item));
      assertTrue(matches("remesas", item));
      // Still negative: the same intent verbs and the bank alone do not match an unrelated item.
      assertFalse(matches("¿Puedo generar remesas de cobros para mandar al banco?", "Informes de ventas por cliente"));
      assertFalse(matches("¿Puedo generar remesas de cobros para mandar al banco?", "Cobros y pagos recurrentes"));
    }

    @Test
    @DisplayName("12-17: intent verbs (generar, enviar, emitir...) are noise, not part of the distinctive terms")
    void intentVerbsAreNotDistinctive() {
      SupportRoadmapMatcher.Topic topic = SupportRoadmapMatcher.parse("generar y enviar remesas");
      assertEquals(java.util.Set.of("remesa"), topic.words);
      assertEquals(0, SupportRoadmapMatcher.parse("¿puedo emitir o mandar?").units());
    }

    @Test
    @DisplayName("12-17: Spanish plurals fold to the singular on both sides (-s, -es after -ion / -or)")
    void spanishPluralsFold() {
      assertEquals("remesa", SupportRoadmapMatcher.stem("remesas"));
      assertEquals("cobro", SupportRoadmapMatcher.stem("cobros"));
      assertEquals("conciliacion", SupportRoadmapMatcher.stem("conciliaciones"));
      assertEquals("error", SupportRoadmapMatcher.stem("errores"));
      assertEquals("tipo", SupportRoadmapMatcher.stem("tipos"));
      assertEquals("clase", SupportRoadmapMatcher.stem("clase"));
      assertEquals(SupportRoadmapMatcher.tokens("remesas de cobros"), SupportRoadmapMatcher.tokens("REMESA de Cobro"));
      assertTrue(matches("conciliaciones de extractos", "Conciliacion de extracto"));
    }

    @Test
    @DisplayName("Plurals, accents and case are folded; ES and EN synonyms are one concept")
    void normalisation() {
      assertEquals(SupportRoadmapMatcher.stem("currencies"), SupportRoadmapMatcher.stem("currency"));
      assertEquals(SupportRoadmapMatcher.tokens("cuentas"), SupportRoadmapMatcher.tokens("CUENTA"));
      assertEquals("cuenta financiera ars", SupportRoadmapMatcher.normalize("Cuenta Financiera, ARS!"));
      assertEquals(SupportRoadmapMatcher.parse("monedas").concepts, SupportRoadmapMatcher.parse("currency").concepts);
      assertEquals(SupportRoadmapMatcher.parse("cuenta bancaria").concepts,
          SupportRoadmapMatcher.parse("financial account").concepts);
    }

    @Test
    @DisplayName("A topic made only of question words has nothing to look up")
    void noiseOnly() {
      assertEquals(0, SupportRoadmapMatcher.parse("¿se va a desarrollar? ¿está previsto?").units());
      assertEquals(0, SupportRoadmapMatcher.parse("").units());
      assertEquals(0, SupportRoadmapMatcher.parse(null).units());
    }

    @Test
    @DisplayName("A word that no synonym group covers is matched as itself (title weighs more than description)")
    void plainWords() {
      SupportRoadmapMatcher.Topic topic = SupportRoadmapMatcher.parse("remesas SEPA");
      SupportRoadmapMatcher.Score inTitle = SupportRoadmapMatcher.score(topic, "Remesas SEPA", "");
      SupportRoadmapMatcher.Score inBody = SupportRoadmapMatcher.score(topic, "Cobros", "Soporta remesas SEPA");
      assertTrue(inTitle.isMatch() && inBody.isMatch());
      assertTrue(inTitle.value > inBody.value);
    }

    @Test
    @DisplayName("12-14 e2e: 'pesos argentinos' is the currency concept, so the team's own item still matches")
    void currencyNamesAreTheCurrencyConcept() {
      String topic = "cuentas financieras en pesos argentinos o cualquier moneda";
      assertTrue(matches(topic, "Conversión de divisas: facturar en cualquier moneda con divisas y tasas manuales"));
      assertTrue(matches(topic, "Financial Account Currency Picker Beyond EUR USD GBP"));
      assertFalse(matches(topic, "Informes de ventas por cliente"));
    }

    @Test
    @DisplayName("12-14 e2e: the issue search never has more than 5 OR/AND/NOT operators (GitHub answers 422 above that)")
    void searchQueryStaysWithinGithubOperatorLimit() {
      SupportRoadmapMatcher.Topic topic = SupportRoadmapMatcher.parse(
          "cuentas financieras en pesos argentinos o cualquier moneda divisa currency dolar euro");
      assertTrue(topic.searchTerms.size() - 1 <= 5, "operators: " + (topic.searchTerms.size() - 1));
    }

    @Test
    @DisplayName("The issue search terms are plain [a-z0-9] words, a few: no qualifier can get in")
    void searchTermsAreSafe() {
      SupportRoadmapMatcher.Topic topic = SupportRoadmapMatcher.parse(
          ARS_TOPIC + " repo:secret/other label:bug is:closed");
      assertFalse(topic.searchTerms.isEmpty());
      assertTrue(topic.searchTerms.size() <= SupportRoadmapMatcher.MAX_SEARCH_TERMS);
      for (String term : topic.searchTerms) {
        assertTrue(term.matches("[a-z0-9]+"), term);
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Statuses
  // ---------------------------------------------------------------------------------------------

  @Nested
  @DisplayName("Status of a roadmap item in plain language")
  class Statuses {

    @Test
    @DisplayName("Every common option of a project Status field maps to one of the five phrases")
    void mapping() {
      assertEquals(SupportRoadmap.ST_EVALUATING, SupportRoadmap.statusPhrase("Todo"));
      assertEquals(SupportRoadmap.ST_EVALUATING, SupportRoadmap.statusPhrase("Not started"));
      assertEquals(SupportRoadmap.ST_EVALUATING, SupportRoadmap.statusPhrase("Backlog"));
      assertEquals(SupportRoadmap.ST_PLANNED, SupportRoadmap.statusPhrase("Planned"));
      assertEquals(SupportRoadmap.ST_PLANNED, SupportRoadmap.statusPhrase("Ready"));
      assertEquals(SupportRoadmap.ST_PLANNED, SupportRoadmap.statusPhrase("Next"));
      assertEquals(SupportRoadmap.ST_PLANNED, SupportRoadmap.statusPhrase("Ready for dev"));
      assertEquals(SupportRoadmap.ST_DEVELOPMENT, SupportRoadmap.statusPhrase("In Progress"));
      assertEquals(SupportRoadmap.ST_DEVELOPMENT, SupportRoadmap.statusPhrase("En desarrollo"));
      assertEquals(SupportRoadmap.ST_TESTING, SupportRoadmap.statusPhrase("Beta"));
      assertEquals(SupportRoadmap.ST_TESTING, SupportRoadmap.statusPhrase("In review"));
      assertEquals(SupportRoadmap.ST_TESTING, SupportRoadmap.statusPhrase("Ready for release"));
      assertEquals(SupportRoadmap.ST_AVAILABLE, SupportRoadmap.statusPhrase("Done"));
      assertEquals(SupportRoadmap.ST_AVAILABLE, SupportRoadmap.statusPhrase("Shipped"));
      assertEquals(SupportRoadmap.ST_AVAILABLE, SupportRoadmap.statusPhrase("Released"));
    }

    @Test
    @DisplayName("An item with no status, or with an option this does not know, reads as being evaluated")
    void unknownAndMissing() {
      assertEquals(SupportRoadmap.ST_EVALUATING, SupportRoadmap.statusPhrase(null));
      assertEquals(SupportRoadmap.ST_EVALUATING, SupportRoadmap.statusPhrase("  "));
      assertEquals(SupportRoadmap.ST_EVALUATING, SupportRoadmap.statusPhrase("Quarantine"));
    }

    @Test
    @DisplayName("Negative: dropped and archived items are hidden (null), whatever their case")
    void hidden() {
      assertNull(SupportRoadmap.statusPhrase("Dropped / Archived"));
      assertNull(SupportRoadmap.statusPhrase("Archived"));
      assertNull(SupportRoadmap.statusPhrase("DROPPED"));
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Items and their generic fields
  // ---------------------------------------------------------------------------------------------

  @Nested
  @DisplayName("Reading one project item")
  class Items {

    @Test
    @DisplayName("Date, iteration, text and option fields are read generically; the Status field is the status")
    void genericFields() throws Exception {
      JSONObject n = new JSONObject(node("Multimoneda en cuentas bancarias", "Permite crear la cuenta en cualquier moneda.",
          single("Status", "In Progress"), date("Target date", "2026-03-31"),
          iteration("Sprint", "Sprint 12", "2026-02-02", 14), text("Notes", "Primera fase: ARS y USD"),
          single("Area", "Tesorería")));

      SupportRoadmap.Item item = SupportRoadmap.toItem(n);

      assertNotNull(item);
      assertEquals(SupportRoadmap.ST_DEVELOPMENT, item.status);
      assertEquals(4, item.fields.size());
      assertEquals("fecha", item.fields.get(0).type);
      assertEquals("2026-03-31", item.fields.get(0).value);
      assertEquals("iteracion", item.fields.get(1).type);
      assertEquals("Sprint 12 (2026-02-02 – 2026-02-15)", item.fields.get(1).value);
      assertEquals("texto", item.fields.get(2).type);
      assertEquals("opcion", item.fields.get(3).type);
      assertEquals("Tesorería", item.fields.get(3).value);
    }

    @Test
    @DisplayName("Negative: fields about people, money or internal planning are never read")
    void hiddenFields() throws Exception {
      JSONObject n = new JSONObject(node("Remesas", "",
          single("Status", "Planned"), text("Owner", "Pepe Pérez"), text("Cost", "12000"), single("Priority", "P0"),
          single("Assignee team", "Core"), text("Quarter", "Q2")));

      SupportRoadmap.Item item = SupportRoadmap.toItem(n);

      assertNotNull(item);
      assertEquals(1, item.fields.size());
      assertEquals("Quarter", item.fields.get(0).name);
    }

    @Test
    @DisplayName("The description is the issue body cleaned: no links, people, emails, tickets or markdown, and short")
    void descriptionIsCleaned() {
      String body = "## Objetivo\n- [x] Crear cuentas en **cualquier moneda**\n"
          + "Pedido por @pepe-perez, ver [la issue](https://github.com/etendo-ai/etendo-ai/issues/12) y ETP-6001.\n"
          + "Contacto: pepe@cliente.com ![img](https://x/y.png)\n```sql\nselect 1\n```\n" + "x".repeat(900);

      String d = SupportRoadmap.describe(body, SupportRoadmap.MAX_DESCRIPTION);

      assertTrue(d.contains("Objetivo"));
      assertTrue(d.contains("Crear cuentas en cualquier moneda"));
      assertTrue(d.contains("la issue"));
      for (String leak : new String[] { "@pepe", "github.com", "ETP-6001", "pepe@cliente", "select 1", "![", "**", "http" }) {
        assertFalse(d.contains(leak), leak + " in " + d);
      }
      assertTrue(d.length() <= SupportRoadmap.MAX_DESCRIPTION);
      assertFalse(d.contains("\n"));
    }

    @Test
    @DisplayName("The description drops inline code, indented code, an unclosed fence, paths, org/repo names, file and class names and calls")
    void descriptionDropsTechnicalText() {
      String body = "Permite elegir cualquier moneda activa en las cuentas financieras de la empresa.\n"
          + "Cambia `FinancialAccountCurrency.pick()` y el selector.\n"
          + "    String[] CURRENCIES = {\"EUR\"};\n"
          + "Ver etendo-ai/com.etendoerp.go y etendo-ai/etendo-ai y src/main/java/Foo.java y web/js/picker.js.\n"
          + "Tocamos FooBarService.java, BankPicker() y load_accounts, com.etendoerp.go.support.Foo.\n"
          + "Se mantiene la opción de cliente/proveedor y de ingresos/gastos.\n"
          + "```java\nclass A {}";

      String d = SupportRoadmap.describe(body, SupportRoadmap.MAX_DESCRIPTION);

      assertTrue(d.contains("Permite elegir cualquier moneda activa"), d);
      assertTrue(d.contains("cliente/proveedor"), "plain words around a slash stay: " + d);
      for (String leak : new String[] { "FinancialAccountCurrency", "pick", "CURRENCIES", "etendo-ai", "com.etendoerp", "src/",
          "Foo", "picker.js", "BankPicker", "load_accounts", "class A", "`", "()" }) {
        assertFalse(d.contains(leak), leak + " in " + d);
      }
    }

    @Test
    @DisplayName("What is left of a body that is mostly code is too short to say anything: empty, so the cleaned title alone is used")
    void mostlyCodeFallsBackToTheTitle() {
      assertEquals("", SupportRoadmap.describe("Ver `Foo.bar()` en src/main/Foo.java", SupportRoadmap.MAX_DESCRIPTION));
      assertEquals("", SupportRoadmap.describe("```\ncode\n```\nSee etendo-ai/etendo-ai#12", SupportRoadmap.MAX_DESCRIPTION));
      assertEquals("", SupportRoadmap.describe(null, 10));
    }

    @Test
    @DisplayName("Negative: internal items (deny-list, [tag] titles), dropped items and items without a title are not read")
    void hiddenItems() throws Exception {
      assertNull(SupportRoadmap.toItem(new JSONObject(node("[MCP] Herramienta interna", "", single("Status", "Done")))));
      assertNull(SupportRoadmap.toItem(new JSONObject(node("OKR del trimestre", "", single("Status", "Done")))));
      assertNull(SupportRoadmap.toItem(new JSONObject(node("Cuentas en ARS", "", single("Status", "Dropped / Archived")))));
      assertNull(SupportRoadmap.toItem(new JSONObject(node("  ", "", single("Status", "Done")))));
      assertNull(SupportRoadmap.toItem(null));
    }

    @Test
    @DisplayName("A draft with no fields at all is read: status evaluating, no fields, no description")
    void bareItem() throws Exception {
      SupportRoadmap.Item item = SupportRoadmap.toItem(new JSONObject("{\"content\":{\"title\":\"Idea suelta\"}}"));

      assertNotNull(item);
      assertEquals(SupportRoadmap.ST_EVALUATING, item.status);
      assertTrue(item.fields.isEmpty());
      assertEquals("", item.description);
    }
  }

  // ---------------------------------------------------------------------------------------------
  // The lookup
  // ---------------------------------------------------------------------------------------------

  @Nested
  @DisplayName("The lookup")
  class Lookup {

    @Test
    @DisplayName("The 10-12 case end to end: the item, its real status, its date and the related issue; unrelated issues dropped")
    void arsCaseEndToEnd() throws Exception {
      github(page(false, null,
          node("Multimoneda en cuentas bancarias", "Crear cuentas financieras en cualquier moneda activa.",
              single("Status", "In Progress"), date("Target date", "2026-03-31")),
          node("Informes de ventas", "", single("Status", "Done"))),
          issues(issue("Permitir cuentas financieras en moneda extranjera (ARS)", "Un cliente de Argentina lo pide."),
              issue("Falla el login con Google", "No entra")));

      JSONObject out = lookup(ARS_TOPIC);

      assertEquals("found", out.getString("status"));
      JSONArray items = out.getJSONArray("items");
      assertEquals(1, items.length());
      JSONObject item = items.getJSONObject(0);
      assertEquals("Multimoneda en cuentas bancarias", item.getString("titulo"));
      assertEquals("en desarrollo", item.getString("estado"));
      assertTrue(item.getString("descripcion").contains("cualquier moneda"));
      assertEquals("fecha", item.getJSONArray("campos").getJSONObject(0).getString("tipo"));
      assertEquals("2026-03-31", item.getJSONArray("campos").getJSONObject(0).getString("valor"));
      JSONArray related = out.getJSONArray("issues");
      assertEquals(1, related.length());
      assertTrue(related.getJSONObject(0).getString("titulo").startsWith("Permitir cuentas financieras"));
      assertTrue(related.getJSONObject(0).getString("extracto").contains("Argentina"));
      assertEquals("issue", related.getJSONObject(0).getString("tipo"));
      assertEquals("solicitud abierta", related.getJSONObject(0).getString("estado"));
      assertEquals("roadmap", item.getString("tipo"));
      List<String> queries = new ArrayList<>();
      fake.to("/search/issues").forEach(c -> queries.add(c.decodedUrl()));
      assertEquals(2, queries.size(), "one search for the issues and one for the pull requests");
      assertTrue(queries.stream().anyMatch(q -> q.contains("org:etendo-ai is:issue is:open") && q.contains("moneda")),
          queries.toString());
      assertTrue(queries.stream().anyMatch(q -> q.contains("org:etendo-ai is:pr is:open") && q.contains("moneda")),
          queries.toString());
      assertTrue(queries.stream().noneMatch(q -> q.contains("repo:")), "the whole organization, not one repo");
    }

    private static final String PR_TITLE = "Feature ETP-6665: Financial Account Currency Picker Beyond EUR USD GBP";
    private static final String PR_BODY = "## Summary\nLets the user pick any active currency when creating a financial account, "
        + "not only EUR, USD and GBP.\n\nCloses #226 and etendo-ai/etendo-ai#326. See https://github.com/etendo-ai/com.etendoerp.go/pull/219 "
        + "```java\nFinancialAccountCurrencyService.list();\n```";

    @Test
    @DisplayName("An open pull request that matches is a feature 'en desarrollo' (the 10-12 case: ETP-6665); no number, link, ticket key or repository leaves")
    void openPullRequestMeansInDevelopment() throws Exception {
      github(page(false, null, node("Informes de ventas", "", single("Status", "Done"))), issues(), issues(issue(PR_TITLE, PR_BODY)));

      JSONObject out = lookup(ARS_TOPIC);

      assertEquals("found", out.getString("status"));
      JSONArray items = out.getJSONArray("items");
      assertEquals(1, items.length());
      JSONObject pr = items.getJSONObject(0);
      assertEquals("pr", pr.getString("tipo"));
      assertEquals("en desarrollo", pr.getString("estado"));
      assertEquals("Financial Account Currency Picker Beyond EUR USD GBP", pr.getString("titulo"));
      assertTrue(pr.getString("descripcion").contains("pick any active currency"), pr.getString("descripcion"));
      String all = out.toString();
      for (String leak : new String[] { "http", "#226", "#326", "ETP-6665", "etendo-ai/", "github", "FinancialAccountCurrencyService" }) {
        assertFalse(all.contains(leak), leak + " leaked: " + all);
      }
    }

    @Test
    @DisplayName("A pull request is development even when the project says the same feature is only being evaluated: both come back")
    void pullRequestAndProjectItem() throws Exception {
      github(page(false, null, node("Multimoneda en cuentas bancarias", "", single("Status", "Triage"))), issues(),
          issues(issue(PR_TITLE, PR_BODY)));

      JSONObject out = lookup(ARS_TOPIC);

      assertEquals("found", out.getString("status"));
      JSONArray items = out.getJSONArray("items");
      assertEquals(2, items.length());
      assertEquals("roadmap", items.getJSONObject(0).getString("tipo"));
      assertEquals("en evaluación", items.getJSONObject(0).getString("estado"));
      assertEquals("pr", items.getJSONObject(1).getString("tipo"));
      assertEquals("en desarrollo", items.getJSONObject(1).getString("estado"));
    }

    @Test
    @DisplayName("Negative: a pull request about something else is not a match; the lookup stays not_found")
    void unrelatedPullRequestIsDropped() throws Exception {
      github(page(false, null, node("Informes de ventas", "", single("Status", "Done"))), issues(),
          issues(issue("Feature ETP-1: Fix login redirect with Google", "Keeps the session after the redirect.")));

      JSONObject out = lookup(ARS_TOPIC);

      assertEquals("not_found", out.getString("status"));
      assertEquals(0, out.getJSONArray("items").length());
    }

    @Test
    @DisplayName("A pull request is found even when the project cannot be read; with nothing else failing it is not 'unavailable'")
    void pullRequestWithoutProject() throws Exception {
      fake.responder = c -> c.url.contains("/graphql") ? new SupportDiagnostics.Reply(502, "")
          : SupportDiagnosticsTest.ok(c.decodedUrl().contains("is:pr") ? issues(issue(PR_TITLE, PR_BODY)) : issues());

      JSONObject out = lookup(ARS_TOPIC);

      assertEquals("found", out.getString("status"));
      assertEquals("pr", out.getJSONArray("items").getJSONObject(0).getString("tipo"));
    }

    @Test
    @DisplayName("A failing pull request search does not spoil the roadmap answer")
    void pullRequestSearchFails() throws Exception {
      fake.responder = c -> c.url.contains("/graphql")
          ? SupportDiagnosticsTest.ok(page(false, null, node("Multimoneda en cuentas bancarias", "", single("Status", "Planned"))))
          : c.decodedUrl().contains("is:pr") ? new SupportDiagnostics.Reply(500, "") : SupportDiagnosticsTest.ok(issues());

      JSONObject out = lookup(ARS_TOPIC);

      assertEquals("found", out.getString("status"));
      assertEquals(1, out.getJSONArray("items").length());
    }

    @Test
    @DisplayName("Titles lose their 'Feature ETP-123:' / 'Bug:' tag and keep the words")
    void workTitles() {
      assertEquals("Financial Account Currency Picker Beyond EUR USD GBP", SupportRoadmap.cleanWorkTitle(PR_TITLE));
      assertEquals("Wrong total in invoices", SupportRoadmap.cleanWorkTitle("Bug: Wrong total in invoices"));
      assertEquals("Feature flags for the picker", SupportRoadmap.cleanWorkTitle("Feature flags for the picker"));
    }

    @Test
    @DisplayName("Paging: items past the first 100 are found; the second call carries the cursor of the first")
    void pagesPastOneHundred() throws Exception {
      List<String> filler = new ArrayList<>();
      for (int i = 0; i < SupportRoadmap.PAGE_SIZE; i++) {
        filler.add(node("Tarea interna número " + i, "", single("Status", "Todo")));
      }
      fake.responder = c -> {
        if (!c.url.contains("/graphql")) {
          return SupportDiagnosticsTest.ok(issues());
        }
        return SupportDiagnosticsTest.ok(c.body.contains("\"after\":\"cursor-1\"")
            ? page(false, null, node("Multimoneda en cuentas bancarias", "", single("Status", "Beta")))
            : page(true, "cursor-1", filler.toArray(new String[0])));
      };

      JSONObject out = lookup(ARS_TOPIC);

      assertEquals("found", out.getString("status"));
      assertEquals("en pruebas", out.getJSONArray("items").getJSONObject(0).getString("estado"));
      assertEquals(2, fake.to("/graphql").size());
      assertFalse(fake.to("/graphql").get(0).body.contains("\"after\""), "the first page has no cursor");
    }

    @Test
    @DisplayName("Top N: at most five items, best score first")
    void topFive() throws Exception {
      List<String> nodes = new ArrayList<>();
      for (int i = 0; i < 8; i++) {
        nodes.add(node("Monedas extra " + i, "Soporte de moneda " + i, single("Status", "Planned")));
      }
      nodes.add(node("Multimoneda", "", single("Status", "Done")));
      github(page(false, null, nodes.toArray(new String[0])), issues());

      JSONObject out = lookup("multimoneda");

      JSONArray items = out.getJSONArray("items");
      assertEquals(SupportRoadmap.MAX_ITEMS, items.length());
      assertEquals("Multimoneda", items.getJSONObject(0).getString("titulo"));
      assertEquals("disponible", items.getJSONObject(0).getString("estado"));
    }

    @Test
    @DisplayName("Not found: the whole project was read and nothing matches (no related issue either)")
    void notFound() throws Exception {
      github(page(false, null, node("Informes de ventas", "", single("Status", "Done"))), issues());

      JSONObject out = lookup(ARS_TOPIC);

      assertEquals("not_found", out.getString("status"));
      assertEquals(0, out.getJSONArray("items").length());
    }

    @Test
    @DisplayName("Issues only: nothing on the roadmap but an open related issue")
    void issuesOnly() throws Exception {
      github(page(false, null, node("Informes de ventas", "", single("Status", "Done"))),
          issues(issue("Cuentas financieras en monedas distintas del euro", "")));

      JSONObject out = lookup(ARS_TOPIC);

      assertEquals("issues_only", out.getString("status"));
      assertEquals(1, out.getJSONArray("issues").length());
    }

    @Test
    @DisplayName("Negative: dropped items and internal items never come back, even when they match")
    void hiddenItemsDoNotLeak() throws Exception {
      github(page(false, null,
          node("Multimoneda en cuentas bancarias", "", single("Status", "Dropped / Archived")),
          node("[MCP] Multimoneda en cuentas bancarias", "", single("Status", "Done"))), issues());

      JSONObject out = lookup(ARS_TOPIC);

      assertEquals("not_found", out.getString("status"));
      assertFalse(out.toString().contains("Multimoneda"));
    }

    @Test
    @DisplayName("Unavailable: GitHub answers an error, answers nothing usable, or has no token; never an exception")
    void unavailable() throws Exception {
      fake.responder = c -> new SupportDiagnostics.Reply(502, "");
      assertEquals("unavailable", lookup(ARS_TOPIC).getString("status"));

      fake.responder = c -> SupportDiagnosticsTest.ok("{\"data\":{\"organization\":null}}");
      SupportRoadmap.resetCache();
      assertEquals("unavailable", lookup(ARS_TOPIC).getString("status"));

      fake.responder = c -> SupportDiagnosticsTest.ok("not json");
      SupportRoadmap.resetCache();
      assertEquals("unavailable", lookup(ARS_TOPIC).getString("status"));

      fake.calls.clear();
      assertEquals("unavailable", SupportRoadmap.lookup(ARS_TOPIC, SupportDiagnosticsTest.ALL_OFF).getString("status"));
      assertTrue(fake.calls.isEmpty(), "no token: not a single call");
    }

    @Test
    @DisplayName("A project that is only partly read (page limit) and has no match is unavailable, not 'not found'")
    void partialReadWithoutMatchIsNotAnAbsence() throws Exception {
      fake.responder = c -> c.url.contains("/graphql")
          ? SupportDiagnosticsTest.ok(page(true, "again", node("Informes de ventas", "", single("Status", "Done"))))
          : SupportDiagnosticsTest.ok(issues());

      JSONObject out = lookup(ARS_TOPIC);

      assertEquals("unavailable", out.getString("status"));
      assertEquals(SupportRoadmap.MAX_PAGES, fake.to("/graphql").size());
    }

    @Test
    @DisplayName("A partial read that already has a match still answers with it")
    void partialReadWithMatch() throws Exception {
      fake.responder = c -> c.url.contains("/graphql")
          ? SupportDiagnosticsTest.ok(page(true, "again", node("Multimoneda en cuentas bancarias", "", single("Status", "Planned"))))
          : SupportDiagnosticsTest.ok(issues());

      assertEquals("found", lookup(ARS_TOPIC).getString("status"));
    }

    @Test
    @DisplayName("A topic with nothing to look up is not_found and costs no call")
    void emptyTopic() throws Exception {
      assertEquals("not_found", lookup("¿se va a hacer?").getString("status"));
      assertEquals("not_found", lookup("").getString("status"));
      assertTrue(fake.calls.isEmpty());
    }

    @Test
    @DisplayName("The complete project is cached: a second lookup does not call the GraphQL API again")
    void projectIsCached() throws Exception {
      github(page(false, null, node("Multimoneda en cuentas bancarias", "", single("Status", "Planned"))), issues());

      lookup(ARS_TOPIC);
      lookup("cuentas bancarias multimoneda");

      assertEquals(1, fake.to("/graphql").size());
    }

    @Test
    @DisplayName("A slow GitHub is cut by the budget: unavailable, within the time")
    void budgetCutsASlowGithub() throws Exception {
      SupportRoadmap.budget = Duration.ofMillis(300);
      fake.responder = c -> {
        try {
          Thread.sleep(2_000);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        return SupportDiagnosticsTest.ok(page(false, null));
      };
      long start = System.nanoTime();

      JSONObject out = lookup(ARS_TOPIC);

      assertEquals("unavailable", out.getString("status"));
      assertTrue(Duration.ofNanos(System.nanoTime() - start).toMillis() < 1_500);
    }
  }
}
