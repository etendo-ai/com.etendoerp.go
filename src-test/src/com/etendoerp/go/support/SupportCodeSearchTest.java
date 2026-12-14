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
  }

  @AfterEach
  void uninstall() {
    SupportDiagnostics.http = previousHttp;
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
    assertEquals(1, fake.calls.size());
    String url = fake.calls.get(0).decodedUrl();
    assertTrue(url.contains("/search/code?"), url);
    assertTrue(url.contains("org:etendo-ai") && url.contains("per_page=5"), url);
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
}
