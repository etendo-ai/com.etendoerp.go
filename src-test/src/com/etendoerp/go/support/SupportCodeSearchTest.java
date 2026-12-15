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

import java.util.ArrayList;
import java.util.List;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The read-only code lookup of the Copilot's {@code search_code} tool (Epic ETP-3504, 12-14; flag
 * {@code support-code-search}): the org-restricted query, the limits, the masking of credentials and of
 * secret-looking files, and the unavailable answers (a token without contents:read, a failing GitHub). GitHub is
 * replaced by {@link SupportDiagnosticsTest.FakeHttp}.
 *
 * @covers com.etendoerp.go.support.SupportCodeSearch
 */
class SupportCodeSearchTest {

  private SupportDiagnosticsTest.FakeHttp fake;
  private SupportDiagnostics.Http previousHttp;

  @BeforeEach
  void install() {
    fake = new SupportDiagnosticsTest.FakeHttp();
    previousHttp = SupportDiagnostics.http;
    SupportDiagnostics.http = fake;
    SupportCodeSearch.reset();
  }

  @AfterEach
  void uninstall() {
    SupportDiagnostics.http = previousHttp;
    SupportCodeSearch.clock = System::currentTimeMillis;
    SupportCodeSearch.reset();
  }

  private static String hit(String repo, String path, String fragment) {
    return "{\"path\":" + JSONObject.quote(path) + ",\"repository\":{\"full_name\":" + JSONObject.quote(repo)
        + "},\"text_matches\":[{\"fragment\":" + JSONObject.quote(fragment) + "}]}";
  }

  private void answer(String... hits) {
    fake.responder = c -> SupportDiagnosticsTest.ok("{\"items\":[" + String.join(",", hits) + "]}");
  }

  private static JSONObject search(String query) {
    return SupportCodeSearch.search(query, SupportDiagnosticsTest.ALL_ON);
  }

  @Test
  @DisplayName("A hit comes back as repo, path and a short fragment, from one org-restricted search with the text-match media type")
  void foundShape() throws Exception {
    answer(hit("etendo-ai/com.etendoerp.go", "src/FinancialAccountService.java",
        "private static final String[] CURRENCIES = {\"EUR\", \"USD\", \"GBP\"};"));

    JSONObject out = search("financial account currency EUR");

    assertEquals("found", out.getString("status"));
    JSONObject first = out.getJSONArray("results").getJSONObject(0);
    assertEquals("etendo-ai/com.etendoerp.go", first.getString("repo"));
    assertEquals("src/FinancialAccountService.java", first.getString("path"));
    assertTrue(first.getString("fragmento").contains("EUR"));
    assertEquals(2, fake.calls.size(), "all the terms, then the heaviest three");
    String url = fake.calls.get(0).decodedUrl();
    assertTrue(url.contains("/search/code?"), url);
    assertTrue(url.contains("org:etendo-ai") && url.contains("per_page=100"), url);
    assertTrue(fake.calls.get(0).headers.get("Accept").contains("text-match"));
    assertTrue(fake.calls.get(0).headers.get("Authorization").startsWith("Bearer "));
  }

  @Test
  @DisplayName("The query is built from plain words only: no qualifier of the model's text (repo:, org:, path:) gets into the search")
  void noQualifierGetsThrough() {
    assertEquals(List.of("currency", "repo", "other", "secrets"), SupportCodeSearch.words("currency repo:other/secrets"));
    answer();

    search("currency org:someone-else repo:x/y path:/etc \"quoted\"");

    String url = fake.calls.get(0).decodedUrl();
    assertEquals(1, url.split("org:", -1).length - 1, "only our own org qualifier: " + url);
    assertFalse(url.contains("repo:") || url.contains("path:"), url);
  }

  @Test
  @DisplayName("At most five results, whatever GitHub sends")
  void atMostFive() throws Exception {
    String[] hits = new String[8];
    for (int i = 0; i < hits.length; i++) {
      hits[i] = hit("etendo-ai/r", "src/File" + i + ".java", "int x = " + i + ";");
    }
    answer(hits);

    assertEquals(SupportCodeSearch.MAX_RESULTS, search("currency").getJSONArray("results").length());
  }

  @Test
  @DisplayName("Credentials in a fragment are masked: GitHub and AWS keys, bearer and JWT tokens, private keys, password assignments")
  void secretsAreMasked() throws Exception {
    String fragment = "token=ghp_abcdefghijklmnopqrstuvwxyz0123456789 aws=AKIAABCDEFGHIJKLMNOP "
        + "Authorization: Bearer abcdef1234567890abcdef12 jwt=eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.abcdefghijk "
        + "password = \"hunter2hunter2\" \"apiKey\": \"zz-not-seen\" client_secret=abc123 "
        + "-----BEGIN RSA PRIVATE KEY-----\nMIIEvQIBADANBgkqhkiG9w0BAQEFAASC\n-----END RSA PRIVATE KEY----- "
        + "opaque=Zm9vYmFyYmF6cXV4Zm9vYmFyYmF6cXV4Zm9vYmFyYmF6cXV4";
    answer(hit("etendo-ai/r", "src/Config.java", fragment));

    String shown = search("config").getJSONArray("results").getJSONObject(0).getString("fragmento");

    for (String leak : new String[] { "ghp_", "AKIAABCDEFGHIJKLMNOP", "abcdef1234567890abcdef12", "eyJhbGci", "hunter2",
        "zz-not-seen", "abc123", "MIIEvQ", "Zm9vYmFy" }) {
      assertFalse(shown.contains(leak), leak + " leaked: " + shown);
    }
    assertTrue(shown.contains(SupportCodeSearch.SECRET_MASK));
    assertTrue(shown.contains("password"), "the name of the setting stays: " + shown);
  }

  @Test
  @DisplayName("Links, emails and ticket keys of a fragment are masked too, and a fragment is one short line")
  void linksAndLongTextAreCut() throws Exception {
    answer(hit("etendo-ai/r", "src/A.java", "// see https://internal.example/x mail ana@cliente.test ETP-123\n" + "x".repeat(600)));

    String shown = search("anything").getJSONArray("results").getJSONObject(0).getString("fragmento");

    assertFalse(shown.contains("https") || shown.contains("ana@") || shown.contains("ETP-123"), shown);
    assertFalse(shown.contains("\n"));
    assertTrue(shown.length() <= SupportCodeSearch.MAX_FRAGMENT, "" + shown.length());
  }

  @Test
  @DisplayName("Files that look like secret stores (.env, keys, credentials, tfstate), or sit under a directory that is one (any segment of the path), are never returned")
  void secretPathsAreDropped() throws Exception {
    answer(hit("etendo-ai/r", ".env.production", "API=1"), hit("etendo-ai/r", "deploy/server.pem", "x"),
        hit("etendo-ai/r", "config/credentials.json", "x"), hit("etendo-ai/r", "infra/terraform.tfstate", "x"),
        hit("etendo-ai/r", "k8s/secrets/prod.yml", "x"), hit("etendo-ai/r", "ops/.ssh/config", "x"),
        hit("etendo-ai/r", "deploy/Credentials/db.properties", "x"), hit("etendo-ai/r", ".aws/config", "x"),
        hit("etendo-ai/r", "src/Currency.java", "int a;"));

    JSONArray results = search("currency").getJSONArray("results");

    assertEquals(1, results.length());
    assertEquals("src/Currency.java", results.getJSONObject(0).getString("path"));
  }

  @Test
  @DisplayName("Nothing found is not_found; a query without any usable word is not_found and costs no call")
  void notFound() throws Exception {
    answer();
    assertEquals("not_found", search("currency").getString("status"));

    fake.calls.clear();
    assertEquals("not_found", search("¿?! -- ").getString("status"));
    assertTrue(fake.calls.isEmpty());
  }

  @Test
  @DisplayName("A token that cannot read contents (401, 403) or a refused search (422) is unavailable, not an error, and nothing is returned")
  void refusedByGithubIsUnavailable() throws Exception {
    for (int status : new int[] { 401, 403, 422, 429, 500, -1 }) {
      SupportCodeSearch.reset();
      fake.responder = c -> new SupportDiagnostics.Reply(status, "{\"message\":\"Resource not accessible by personal access token\"}");

      JSONObject out = search("currency");

      assertEquals("unavailable", out.getString("status"), "HTTP " + status);
      assertEquals(0, out.getJSONArray("results").length());
    }
  }

  @Test
  @DisplayName("No GitHub token or an answer that is not JSON reads unavailable; with no token not a single call is made")
  void noTokenOrBadJson() throws Exception {
    assertEquals("unavailable", SupportCodeSearch.search("currency", SupportDiagnosticsTest.ALL_OFF).getString("status"));
    assertTrue(fake.calls.isEmpty());

    fake.responder = c -> SupportDiagnosticsTest.ok("not json");
    assertEquals("unavailable", search("currency").getString("status"));
  }

  @Test
  @DisplayName("maskSecrets keeps ordinary code untouched")
  void ordinaryCodeIsKept() {
    String code = "if (currency.isActive()) { list.add(currency.getISOCode()); }";
    assertEquals(code, SupportCodeSearch.maskSecrets(code));
    assertEquals("", SupportCodeSearch.maskSecrets(null));
  }

  // --- precision of the search (12-15): terms, several searches, local re-ranking, cache, rate limit ---

  private static String items(String... hits) {
    return "{\"items\":[" + String.join(",", hits) + "]}";
  }

  private static List<String> paths(JSONObject out) throws Exception {
    List<String> paths = new ArrayList<>();
    JSONArray results = out.getJSONArray("results");
    for (int i = 0; i < results.length(); i++) {
      paths.add(results.getJSONObject(i).getString("path"));
    }
    return paths;
  }

  @Test
  @DisplayName("Terms: Spanish product words become the English technical ones, filler and duplicates go, at most six")
  void termsAreFoldedToEnglish() {
    List<SupportCodeTerms.Term> t = SupportCodeTerms.parse(List.of("factura", "número", "borrador", "Extracto bancario"), null);
    List<String> primaries = new ArrayList<>();
    t.forEach(x -> primaries.add(x.primary));
    assertEquals(List.of("invoice", "documentno", "draft", "statement", "bank"), primaries);
    assertTrue(t.get(1).aliases.contains("sequence"));
    assertTrue(t.get(3).aliases.contains("extracto"));
    assertEquals(0.5, t.get(2).weight, "generic words weigh half");
    assertEquals(1.5, SupportCodeTerms.weight("c_invoice"), "identifiers weigh more");
    assertTrue(SupportCodeTerms.parse(List.of("¿qué", "pasa", "si", "the"), null).isEmpty());
    assertEquals(6, SupportCodeTerms.parse(List.of("aaa bbb ccc ddd eee fff ggg hhh"), null).size());
    assertEquals(List.of("invoice"), SupportCodeTerms.heaviest(SupportCodeTerms.parse(List.of("invoice", "delete"), null), 1));
  }

  @Test
  @DisplayName("Re-ranking: source beats plans, docs, tests, generated files and lockfiles; the same path in two repos counts once")
  void sourceBeatsNoise() throws Exception {
    answer(
        hit("etendo-ai/etendo_schema_forge", "docs/plans/ETP-1-invoice-number-sequence.md", "invoice number sequence plan"),
        hit("etendo-ai/etendo_schema_forge", "tools/app-shell/src/__tests__/invoiceNumber.test.js", "invoice number sequence"),
        hit("etendo-ai/etendo_schema_forge", "package-lock.json", "invoice number sequence"),
        hit("etendo-ai/etendo_schema_forge", "artifacts/x/generated/dist/invoice.js", "invoice number sequence"),
        hit("etendo-ai/etendo_schema_forge", "src/com/x/InvoiceNumberSequence.java", "nextNumber(sequence) for the invoice number"),
        hit("etendo-ai/other", "src/com/x/InvoiceNumberSequence.java", "invoice number sequence"));

    List<String> paths = paths(search("invoice number sequence"));

    assertEquals("src/com/x/InvoiceNumberSequence.java", paths.get(0));
    assertEquals(1, paths.stream().filter(p -> p.endsWith("InvoiceNumberSequence.java")).count());
    assertTrue(paths.indexOf("package-lock.json") > paths.indexOf("docs/plans/ETP-1-invoice-number-sequence.md"));
    assertEquals(5, paths.size());
  }

  @Test
  @DisplayName("Re-ranking: more distinct terms in the path and the fragment wins over GitHub's own order, and the area hint breaks ties")
  void moreTermsWin() throws Exception {
    answer(
        hit("r", "src/A.java", "only tax here"),
        hit("r", "src/payment/B.java", "tax rounding precision of the line"),
        hit("r", "src/invoice/C.java", "tax rounding precision of the line"));
    List<SupportCodeTerms.Term> terms = SupportCodeTerms.parse(List.of("tax", "rounding", "precision"), null);
    assertEquals(List.of("src/invoice/C.java", "src/payment/B.java", "src/A.java"),
        SupportCodeRanker.rank(List.of(
            new SupportCodeRanker.Candidate("r", "src/A.java", List.of("only tax here"), 0),
            new SupportCodeRanker.Candidate("r", "src/payment/B.java", List.of("tax rounding precision of the line"), 1),
            new SupportCodeRanker.Candidate("r", "src/invoice/C.java", List.of("tax rounding precision of the line"), 2)),
            terms, "invoice").stream().map(c -> c.path).collect(java.util.stream.Collectors.toList()));
    assertEquals("src/payment/B.java", paths(search("tax rounding precision")).get(0));
  }

  @Test
  @DisplayName("Strategy: all the terms, then the heaviest three, then (best file still lacking most terms) the heaviest two; results merged")
  void severalSearchesMerged() throws Exception {
    java.util.concurrent.atomic.AtomicInteger n = new java.util.concurrent.atomic.AtomicInteger();
    fake.responder = c -> {
      int call = n.getAndIncrement();
      return SupportDiagnosticsTest.ok(call == 0 ? items() : call == 1
          ? items(hit("r", "src/Weak.java", "only invoice")) : items(hit("r", "src/Good.java", "documentno sequence invoice")));
    };

    JSONObject out = SupportCodeSearch.search(List.of("documentno", "sequence", "invoice", "delete", "draft"), null, null,
        SupportDiagnosticsTest.ALL_ON);

    assertEquals(3, fake.calls.size());
    assertTrue(fake.calls.get(0).decodedUrl().contains("q=documentno sequence invoice delete draft org:"), fake.calls.get(0).decodedUrl());
    assertTrue(fake.calls.get(1).decodedUrl().contains("q=documentno sequence invoice org:"), fake.calls.get(1).decodedUrl());
    assertTrue(fake.calls.get(2).decodedUrl().contains("q=documentno sequence org:"), fake.calls.get(2).decodedUrl());
    assertEquals("src/Good.java", paths(out).get(0));
    assertEquals(2, paths(out).size());
  }

  @Test
  @DisplayName("Strategy: the full search and the heaviest three always run (two calls); the heaviest two only when the best file still lacks most terms; three terms or fewer make one call")
  void goodSearchesStop() throws Exception {
    answer(hit("r", "src/documentno/Sequence.java", "documentno sequence invoice"));
    search("documentno sequence invoice delete");
    assertEquals(2, fake.calls.size());
    fake.calls.clear();
    SupportCodeSearch.reset();
    search("documentno sequence");
    assertEquals(1, fake.calls.size());
  }

  @Test
  @DisplayName("The fragment is the one with most terms, cut around the first of them, masked and one short line")
  void fragmentAroundTheMatch() throws Exception {
    String far = "x ".repeat(400) + "the documentno sequence is only incremented " + "y ".repeat(400);
    answer(hit("r", "src/A.java", "nothing here"), hit("r", "src/B.java", far));
    JSONObject out = search("documentno sequence");
    JSONArray results = out.getJSONArray("results");
    JSONObject b = null;
    for (int i = 0; i < results.length(); i++) {
      if (results.getJSONObject(i).getString("path").equals("src/B.java")) {
        b = results.getJSONObject(i);
      }
    }
    assertTrue(b.getString("fragmento").contains("documentno sequence is only incremented"), b.getString("fragmento"));
    assertTrue(b.getString("fragmento").length() <= SupportCodeSearch.MAX_FRAGMENT);
  }

  @Test
  @DisplayName("Cache: the same terms (any order, any case, Spanish or English) are served from memory for ten minutes, then searched again")
  void cachedForTenMinutes() throws Exception {
    long[] now = { 1_000_000L };
    SupportCodeSearch.clock = () -> now[0];
    answer(hit("r", "src/documentno/A.java", "documentno sequence"));
    assertEquals("found", search("documentno sequence").getString("status"));
    assertEquals("found", search("Sequence DOCUMENTNO").getString("status"));
    assertEquals(1, fake.calls.size());
    now[0] += SupportCodeSearch.CACHE_TTL_MS + 1;
    search("documentno sequence");
    assertEquals(2, fake.calls.size());
    // an unavailable answer is never remembered
    SupportCodeSearch.reset();
    fake.responder = c -> new SupportDiagnostics.Reply(500, "{}");
    assertEquals("unavailable", search("other words").getString("status"));
    answer(hit("r", "src/A.java", "other words"));
    assertEquals("found", search("other words").getString("status"));
  }

  @Test
  @DisplayName("Rate limit: at most nine GitHub searches a minute (the tenth read unavailable, no call); a 429 stops the searches for a minute and returns what was gathered")
  void rateLimitedAndBackedOff() throws Exception {
    long[] now = { 5_000_000L };
    SupportCodeSearch.clock = () -> now[0];
    answer();
    for (int i = 0; i < SupportCodeSearch.GITHUB_PER_WINDOW; i++) {
      assertEquals("not_found", search("word" + i + " other").getString("status"));
    }
    int made = fake.calls.size();
    assertEquals("unavailable", search("one more word").getString("status"));
    assertEquals(made, fake.calls.size(), "no call over the limit");
    now[0] += SupportCodeSearch.GITHUB_WINDOW_MS;
    assertEquals("not_found", search("fresh terms").getString("status"));

    // A 429 on the second search of a call: the first search's files are returned, then a minute of no searches.
    SupportCodeSearch.reset();
    fake.calls.clear();
    java.util.concurrent.atomic.AtomicInteger n = new java.util.concurrent.atomic.AtomicInteger();
    fake.responder = c -> n.getAndIncrement() == 0 ? SupportDiagnosticsTest.ok(items(hit("r", "src/Weak.java", "alpha")))
        : new SupportDiagnostics.Reply(429, "{\"message\":\"rate limit\"}");
    JSONObject out = SupportCodeSearch.search(List.of("alpha", "beta", "gamma", "delta"), null, null, SupportDiagnosticsTest.ALL_ON);
    assertEquals("found", out.getString("status"));
    assertEquals(List.of("src/Weak.java"), paths(out));
    assertEquals(2, fake.calls.size());
    fake.calls.clear();
    assertEquals("unavailable", search("brand new words").getString("status"));
    assertTrue(fake.calls.isEmpty(), "backing off");
    now[0] += SupportCodeSearch.BACKOFF_MS;
    answer(hit("r", "src/A.java", "brand new words"));
    assertEquals("found", search("brand new words").getString("status"));
  }

  @Test
  @DisplayName("Endpoint terms: at most six short strings; anything that is not a string is ignored")
  void endpointTerms() throws Exception {
    JSONArray raw = new JSONArray("[\"documentno\", null, \"" + "x".repeat(100) + "\", \"a\", \"b\", \"c\", \"d\", \"e\"]");
    List<String> terms = SupportCodeSearchEndpoint.terms(raw);
    assertEquals(SupportCodeTerms.MAX_TERMS, terms.size());
    assertEquals("documentno", terms.get(0));
    assertEquals(40, terms.get(1).length());
    assertTrue(SupportCodeSearchEndpoint.terms(null).isEmpty());
  }
}
