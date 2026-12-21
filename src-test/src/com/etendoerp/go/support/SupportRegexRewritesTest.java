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
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The regular expressions of the support code that were rewritten as plain string scanning (path classifiers of the
 * code ranker, secret paths and assignments of the code search, technical tokens of the roadmap descriptions, status
 * words and title tags): each rewrite is checked against the regex it replaced (kept here as the reference) on the
 * same inputs, a seeded random corpus included, and on long pathological inputs, which must stay fast.
 *
 * @covers com.etendoerp.go.support.SupportCodeRanker
 * @covers com.etendoerp.go.support.SupportCodeSearch
 * @covers com.etendoerp.go.support.SupportCodeTerms
 * @covers com.etendoerp.go.support.SupportRoadmap
 */
class SupportRegexRewritesTest {

  private static final Duration FAST = Duration.ofSeconds(5);

  // --- the replaced regexes, as they were ---

  private static final Pattern OLD_TEST_PATH = Pattern.compile(
      "(?i)(^|/)(tests?|__tests__|src-test|e2e|mcp-tests|fixtures?|mocks?|testdata|cypress)(/|$)|\\.(test|spec)\\.[a-z]+$|Tests?\\.java$");
  private static final Pattern OLD_DOC_PATH = Pattern.compile(
      "(?i)\\.(md|mdx|txt|rst|adoc)$|(^|/)(docs?|plans?|pending|artifacts|agent-prompts|\\.claude|\\.agents|\\.omp|proposals?)(/|$)"
          + "|(^|/)(feedback|proposal|readme|changelog)[^/]*$");
  private static final Pattern OLD_GENERATED_PATH = Pattern.compile(
      "(?i)(^|/)(dist|build|node_modules|coverage|\\.next|out)(/|$)|(^|/)(package-lock\\.json|yarn\\.lock|pnpm-lock\\.yaml|"
          + "composer\\.lock|gradle\\.lockfile)$|\\.(min\\.js|map|snap|lock)$");
  private static final Pattern OLD_I18N_PATH = Pattern.compile(
      "(?i)(^|/)(i18n|locales?|translations?|lang|languages)(/|$)|_[a-z]{2}_[A-Z]{2}\\.(xml|properties)$|\\.po$|(^|/)messages?[._-][a-z]{2}(_[a-z]{2})?\\.(json|js)$");
  private static final Pattern OLD_MODEL_XML = Pattern.compile(
      "(?i)(^|/)src-db/database/(model|sourcedata)/.+\\.xml$|\\.xsql$");

  private static final Pattern OLD_SECRET_PATH = Pattern.compile(
      "(?i)(^|/)(\\.env[^/]*|[^/]*\\.(pem|key|p12|pfx|jks|keystore|crt)|[^/]*secrets?[^/]*|[^/]*credentials?[^/]*"
          + "|id_[rd]sa[^/]*|[^/]*\\.tfstate|[^/]*\\.tfvars|\\.npmrc|\\.netrc|\\.ssh|\\.aws|\\.gnupg)(/|$)");
  private static final Pattern[] OLD_TOKEN_SHAPES = {
      Pattern.compile("-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?(-----END [A-Z ]*PRIVATE KEY-----|$)"),
      Pattern.compile("\\bgh[pousr]_[A-Za-z0-9]{20,}\\b"),
      Pattern.compile("\\bgithub_pat_[A-Za-z0-9_]{20,}\\b"),
      Pattern.compile("\\b(AKIA|ASIA)[0-9A-Z]{16}\\b"),
      Pattern.compile("\\bsk-[A-Za-z0-9_-]{16,}\\b"),
      Pattern.compile("\\bxox[abprs]-[A-Za-z0-9-]{10,}\\b"),
      Pattern.compile("\\beyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{4,}\\b"),
      Pattern.compile("(?i)\\bbearer\\s+[A-Za-z0-9._~+/=-]{12,}"),
      Pattern.compile("\\b[A-Za-z0-9+/_=-]{40,}\\b"),
  };
  private static final Pattern OLD_ASSIGNMENT = Pattern.compile(
      "(?i)(pass(?:word|wd)?|pwd|secret|token|api[_-]?key|access[_-]?key|private[_-]?key|client[_-]?secret|"
          + "authorization|credential)([\"']?\\s*[:=]\\s*)([\"']?)[^\\s\"',;)}]+");

  private static final Pattern OLD_SLASH_TOKEN = Pattern.compile(
      "(?<![\\w/])(?:\\.{1,2}/|/)?[A-Za-z_][\\w.-]*(?:/[\\w.-]*[\\w-])+");
  private static final Pattern PATH_HINT = Pattern.compile(
      "(?i)(?:^|/)(?:src|src-test|lib|libs|modules|web|build|node_modules)/|\\.[a-z0-9]{1,6}(?:/|$)|[-_.]");
  private static final Pattern OLD_FILE_NAME = Pattern.compile(
      "\\b[\\w-]+\\.(?:java|js|jsx|ts|tsx|mjs|json|xml|ya?ml|sql|py|md|html|css|gradle|properties|sh|txt|csv)\\b",
      Pattern.CASE_INSENSITIVE);
  private static final Pattern OLD_PACKAGE_NAME = Pattern.compile("\\b[a-z][a-z0-9]*(?:\\.[A-Za-z_]\\w*){2,}\\b");
  private static final Pattern OLD_INDENTED_CODE = Pattern.compile("(?m)^(?: {4,}|\\t).*$");
  private static final Pattern OLD_TITLE_TAG = Pattern.compile(
      "(?i)^\\s*(?:feature|bug|fix|hotfix|chore|task|story|epic)\\s*(?:[A-Z][A-Z0-9]{1,9}-\\d+\\s*:?|:)\\s*");
  private static final Pattern OLD_HIDDEN_FIELD_NAMES = Pattern.compile(
      "assign|owner|respons|lead|reporter|author|autor|dev|person|people|persona|team|equipo|cost|coste|price|precio"
          + "|revenue|customer|cliente|budget|presupuesto|effort|esfuerzo|size|estimate|estimac|point|priority|prioridad"
          + "|status|estado");
  private static final Pattern OLD_NOT_STARTED = Pattern.compile("\\b(not started|no iniciad[oa]|sin empezar|todo|to do|por hacer|"
      + "triage|idea|ideas|proposed|propuest[oa]|new|nuevo|backlog|evaluating|evaluation|evaluacion|en evaluacion|"
      + "research|investigacion|discovery|unknown|under review)\\b");
  private static final Pattern OLD_PLANNED = Pattern.compile("\\b(planned|planning|planificado|planificada|plan|ready|next|"
      + "siguiente|roadmap|committed|comprometido|scheduled|programado|programada|approved|aprobado|aprobada|"
      + "upcoming|prioritized|priorizado|selected|seleccionado)\\b");

  // --- corpora ---

  private static final String[] PATH_PIECES = {
      "src", "test", "tests", "Tests", "__tests__", "src-test", "e2e", "fixtures", "mock", "docs", "doc", "plans",
      "pending", ".claude", "readme", "README.md", "feedback-1.txt", "proposal.md", "Foo", "Foo.java", "FooTest.java",
      "a.test.ts", "a.spec.js", "dist", "build", "out", "node_modules", "package-lock.json", "yarn.lock", "x.min.js",
      "x.map", "x.snap", "a.lock", "i18n", "locale", "lang", "messages_es.json", "messages-es_es.js", "x_es_ES.xml",
      "x_es_es.properties", "x.po", "src-db", "database", "model", "sourcedata", "C_Invoice.xml", "a.xsql", ".xml",
      ".env", ".env.local", "id_rsa", "id_dsa.pub", "my.pem", "k.key", "secrets", "my_secret.txt", "credentials.json",
      ".npmrc", ".netrc", ".ssh", ".aws", ".gnupg", "x.tfstate", "x.tfvars", "ok", "api", "..", ".", "", "Es", "CSV"
  };

  private static List<String> pathCorpus() {
    Random random = new Random(20261215L);
    List<String> out = new ArrayList<>();
    for (String piece : PATH_PIECES) {
      out.add(piece);
    }
    for (int i = 0; i < 20000; i++) {
      int parts = 1 + random.nextInt(5);
      StringBuilder sb = new StringBuilder();
      for (int j = 0; j < parts; j++) {
        if (j > 0) {
          sb.append('/');
        }
        sb.append(PATH_PIECES[random.nextInt(PATH_PIECES.length)]);
      }
      out.add(sb.toString());
      out.add(sb.toString().toUpperCase(Locale.ROOT));
    }
    return out;
  }

  private static final String[] TEXT_PIECES = {
      "a", "b", "Ab", "x_y", "1", "-", ".", "/", "./", "../", " ", "\n", "com", "etendoerp", "Foo", "java", "json",
      "xyz", "sql", "yml", "yaml", "Foo.java", "src/", "lib/", "a/b", "a/b.", "/usr/lib", "build.gradle", "data.CSV",
      "run()", "#12", "@me", "  ", "\t", "é", "́"
  };

  private static List<String> textCorpus() {
    Random random = new Random(1214L);
    List<String> out = new ArrayList<>();
    for (int i = 0; i < 40000; i++) {
      int parts = 1 + random.nextInt(12);
      StringBuilder sb = new StringBuilder();
      for (int j = 0; j < parts; j++) {
        sb.append(TEXT_PIECES[random.nextInt(TEXT_PIECES.length)]);
      }
      out.add(sb.toString());
    }
    return out;
  }

  // --- SupportCodeRanker path classifiers ---

  @Test
  @DisplayName("ranker path classifiers: the segment and suffix checks agree with the regexes they replaced")
  void rankerPathClassifiersMatchTheOldRegexes() {
    for (String path : pathCorpus()) {
      assertEquals(OLD_TEST_PATH.matcher(path).find(), SupportCodeRanker.isTest(path), "test: " + path);
      assertEquals(OLD_DOC_PATH.matcher(path).find(), SupportCodeRanker.isDoc(path), "doc: " + path);
      assertEquals(OLD_GENERATED_PATH.matcher(path).find(), SupportCodeRanker.isGenerated(path), "generated: " + path);
      assertEquals(OLD_I18N_PATH.matcher(path).find(), SupportCodeRanker.isI18n(path), "i18n: " + path);
      assertEquals(OLD_MODEL_XML.matcher(path).find(), SupportCodeRanker.isModelXml(path), "model: " + path);
    }
  }

  @Test
  @DisplayName("ranker path classifiers: the known cases, and a path of a million characters is classified at once")
  void rankerPathClassifiersKnownCases() {
    assertTrue(SupportCodeRanker.isTest("modules/x/src-test/src/FooTest.java"));
    assertTrue(SupportCodeRanker.isTest("web/a.spec.ts"));
    assertFalse(SupportCodeRanker.isTest("src/com/x/Contest.javax"));
    assertTrue(SupportCodeRanker.isDoc("docs/plan.txt"));
    assertTrue(SupportCodeRanker.isDoc("a/README"));
    assertFalse(SupportCodeRanker.isDoc("a/src/Reader.java"));
    assertTrue(SupportCodeRanker.isGenerated("a/node_modules/x/y.js"));
    assertTrue(SupportCodeRanker.isGenerated("pnpm-lock.yaml"));
    assertTrue(SupportCodeRanker.isI18n("src-db/x/i18n/a.xml"));
    assertTrue(SupportCodeRanker.isI18n("web/messages-es.json"));
    assertTrue(SupportCodeRanker.isModelXml("src-db/database/model/tables/C_Invoice.xml"));
    assertTrue(SupportCodeRanker.isModelXml("x/Foo.xsql"));
    assertFalse(SupportCodeRanker.isModelXml("src-db/database/model/.xml"));
    String huge = "a/".repeat(500_000) + "src-test/" + "b/".repeat(10) + "x";
    assertTimeoutPreemptively(FAST, () -> {
      assertTrue(SupportCodeRanker.isTest(huge));
      assertFalse(SupportCodeRanker.isDoc(huge));
      assertFalse(SupportCodeRanker.isGenerated(huge));
      assertFalse(SupportCodeRanker.isI18n(huge));
      assertFalse(SupportCodeRanker.isModelXml(huge));
    });
  }

  // --- SupportCodeSearch ---

  @Test
  @DisplayName("code search: secret paths agree with the regex they replaced")
  void secretPathsMatchTheOldRegex() {
    for (String path : pathCorpus()) {
      assertEquals(OLD_SECRET_PATH.matcher(path).find(), SupportCodeSearch.isSecretPath(path), path);
    }
    assertTrue(SupportCodeSearch.isSecretPath("deploy/.ssh/config"));
    assertTrue(SupportCodeSearch.isSecretPath("a/Credentials.json"));
    assertFalse(SupportCodeSearch.isSecretPath("src/com/x/Foo.java"));
    String huge = "a/".repeat(500_000) + ".env";
    assertTimeoutPreemptively(FAST, () -> assertTrue(SupportCodeSearch.isSecretPath(huge)));
  }

  private static String oldMaskSecrets(String text) {
    String t = text;
    for (Pattern p : OLD_TOKEN_SHAPES) {
      t = p.matcher(t).replaceAll(SupportCodeSearch.SECRET_MASK);
    }
    Matcher m = OLD_ASSIGNMENT.matcher(t);
    StringBuffer out = new StringBuffer();
    while (m.find()) {
      m.appendReplacement(out, Matcher.quoteReplacement(m.group(1) + m.group(2) + m.group(3) + SupportCodeSearch.SECRET_MASK));
    }
    m.appendTail(out);
    return out.toString();
  }

  @Test
  @DisplayName("code search: maskSecrets gives what the single-regex version gave, on credentials of every shape")
  void maskSecretsMatchesTheOldRegexes() {
    String[] samples = {
        "password = \"hunter2\"", "\"apiKey\": \"abc123\"", "client_secret=xyz;", "token: abc", "PASSWD:'x'",
        "api-key=1", "access_key = k", "private_key:\"p\"", "authorization: Basic abc", "credential=zzz",
        "my_password=abc client_secret=def", "token=secret=abc", "secret", "secret=", "Bearer abcdefghijklmnop",
        "github_pat_" + "a".repeat(30), "ghp_" + "b".repeat(24), "Bearer ABCdef123456._~+/=-xyz", "no secrets here",
        "pwd=1,token=2;secret=3)", "x = {\"password\":\"p\", \"token\":\"t\"}", "client-secret : 'q'",
        "api_key=\"a\" and apikey=b and ApiKey: c", "authorization=\"Bearer eyJhbGciOi.eyJzdWIiOi.abcd\""
    };
    for (String sample : samples) {
      assertEquals(oldMaskSecrets(sample), SupportCodeSearch.maskSecrets(sample), sample);
    }
    String[] words = {"password", "secret", "token", "client_secret", "api-key", "ApiKey", "authorization", "credential",
        "=", ":", " ", "\"", "'", "x", "1", ";", ")", "pwd", "private_key", "access-key", "Bearer ", "ghp_", "a".repeat(22)};
    Random random = new Random(99L);
    for (int i = 0; i < 20000; i++) {
      StringBuilder sb = new StringBuilder();
      for (int j = 0, n = 1 + random.nextInt(10); j < n; j++) {
        sb.append(words[random.nextInt(words.length)]);
      }
      String text = sb.toString();
      assertEquals(oldMaskSecrets(text), SupportCodeSearch.maskSecrets(text), text);
    }
  }

  @Test
  @DisplayName("code search: a long run of assignment words does not make maskSecrets slow")
  void maskSecretsIsFastOnLongInput() {
    String text = "token ".repeat(100_000) + "= x " + "password=".repeat(50_000);
    assertTimeoutPreemptively(FAST, () -> assertTrue(SupportCodeSearch.maskSecrets(text).contains(SupportCodeSearch.SECRET_MASK)));
  }

  // --- SupportCodeTerms ---

  @Test
  @DisplayName("code terms: a term with a digit weighs as an identifier, one without does not")
  void weightOfTermsWithDigits() {
    assertEquals(1.5, SupportCodeTerms.weight("c_invoice"));
    assertEquals(1.5, SupportCodeTerms.weight("form1099"));
    assertEquals(1.5, SupportCodeTerms.weight("a1"));
    assertEquals(1.0, SupportCodeTerms.weight("short"));
    assertEquals(0.5, SupportCodeTerms.weight("delete"));
    assertEquals(1.5, SupportCodeTerms.weight("x".repeat(300_000) + "7"));
  }

  @Test
  @DisplayName("code terms: the same primary is kept once and at most six terms are returned, filler dropped")
  void termsAreFilteredAndBounded() {
    List<SupportCodeTerms.Term> terms = SupportCodeTerms.parse(
        List.of("factura", "invoice", "de", "la", "ab", "vat", "pago", "cobro", "iva", "moneda", "periodo", "banco"), null);
    assertEquals(6, terms.size());
    assertEquals("invoice", terms.get(0).primary);
    assertEquals("vat", terms.get(1).primary);
    assertEquals("payment", terms.get(2).primary);
    assertEquals("receipt", terms.get(3).primary);
  }

  // --- SupportRoadmap ---

  private static final String[] STATUS_WORDS = {
      "not started", "no iniciado", "sin empezar", "todo", "to do", "por hacer", "triage", "idea", "proposed",
      "propuesta", "new", "nuevo", "backlog", "evaluating", "evaluation", "en evaluacion", "research", "discovery",
      "unknown", "under review", "planned", "planning", "planificado", "plan", "ready", "next", "siguiente", "roadmap",
      "committed", "comprometido", "scheduled", "programado", "approved", "aprobado", "upcoming", "prioritized",
      "priorizado", "selected", "seleccionado", "done", "beta", "in progress", "wip", "xplanx", "newer", "plans"
  };

  private static Pattern roadmapPattern(String name) throws Exception {
    java.lang.reflect.Field field = SupportRoadmap.class.getDeclaredField(name);
    field.setAccessible(true);
    return (Pattern) field.get(null);
  }

  /** The chain of statusPhrase as it was with the two big patterns (the unchanged ones are read from the class). */
  private static String oldStatusPhrase(String raw) throws Exception {
    String s = SupportRoadmapMatcher.normalize(raw);
    if (OLD_NOT_STARTED.matcher(s).find()) {
      return SupportRoadmap.ST_EVALUATING;
    }
    if (roadmapPattern("TESTING").matcher(s).find()) {
      return SupportRoadmap.ST_TESTING;
    }
    if (roadmapPattern("READY_TO_START").matcher(s).find()) {
      return SupportRoadmap.ST_PLANNED;
    }
    if (roadmapPattern("DONE").matcher(s).find()) {
      return SupportRoadmap.ST_AVAILABLE;
    }
    if (roadmapPattern("DEVELOPMENT").matcher(s).find()) {
      return SupportRoadmap.ST_DEVELOPMENT;
    }
    return OLD_PLANNED.matcher(s).find() ? SupportRoadmap.ST_PLANNED : SupportRoadmap.ST_EVALUATING;
  }

  @Test
  @DisplayName("roadmap statuses: the status words split over two patterns read as the single pattern did")
  void statusWordsMatchTheOldRegexes() throws Exception {
    Random random = new Random(7L);
    for (int i = 0; i < 20000; i++) {
      StringBuilder sb = new StringBuilder();
      for (int j = 0, n = 1 + random.nextInt(3); j < n; j++) {
        sb.append(j > 0 ? (random.nextBoolean() ? " " : "-") : "").append(STATUS_WORDS[random.nextInt(STATUS_WORDS.length)]);
      }
      String raw = sb.toString();
      assertEquals(oldStatusPhrase(raw), SupportRoadmap.statusPhrase(raw), raw);
    }
    assertEquals(SupportRoadmap.ST_PLANNED, SupportRoadmap.statusPhrase("Scheduled"));
    assertEquals(SupportRoadmap.ST_PLANNED, SupportRoadmap.statusPhrase("Approved"));
    assertEquals(SupportRoadmap.ST_EVALUATING, SupportRoadmap.statusPhrase("Under review"));
    assertEquals(SupportRoadmap.ST_EVALUATING, SupportRoadmap.statusPhrase("Propuesta"));
    assertEquals(SupportRoadmap.ST_EVALUATING, SupportRoadmap.statusPhrase("something unknown to us"));
    assertNull(SupportRoadmap.statusPhrase("Dropped"));
  }

  @Test
  @DisplayName("roadmap fields: a field is hidden when its name contains any of the people / money / planning words")
  void hiddenFieldNamesMatchTheOldRegex() {
    Random random = new Random(5L);
    String[] names = {"Assignees", "Owner", "Sprint", "Cost", "Fecha", "Equipo", "Target date", "Priority", "Size",
        "Estimate", "Iteration", "Status", "Estado", "Notes", "Developer", "Customer", "Budget", "Quarter", "Area", "x"};
    for (int i = 0; i < 5000; i++) {
      String name = names[random.nextInt(names.length)] + (random.nextBoolean() ? names[random.nextInt(names.length)] : "");
      assertEquals(OLD_HIDDEN_FIELD_NAMES.matcher(name.toLowerCase(Locale.ROOT)).find(), SupportRoadmap.isHiddenField(name), name);
    }
  }

  @Test
  @DisplayName("roadmap descriptions: paths and org/repo names are dropped as the regex did, on random text")
  void dropPathsMatchesTheOldRegex() {
    for (String text : textCorpus()) {
      String old = OLD_SLASH_TOKEN.matcher(text).replaceAll(
          m -> PATH_HINT.matcher(m.group()).find() ? " " : Matcher.quoteReplacement(m.group()));
      assertEquals(old, SupportTechnicalTokens.dropPaths(text), text);
    }
    assertEquals("see   now", SupportTechnicalTokens.dropPaths("see /usr/lib/x now"));
    assertEquals("an org/repo? no", SupportTechnicalTokens.dropPaths("an org/repo? no"));
  }

  @Test
  @DisplayName("roadmap descriptions: file names are dropped as the regex did, on random text")
  void dropFileNamesMatchesTheOldRegex() {
    for (String text : textCorpus()) {
      assertEquals(OLD_FILE_NAME.matcher(text).replaceAll(" "), SupportTechnicalTokens.dropFileNames(text), text);
    }
    assertEquals("open   now", SupportTechnicalTokens.dropFileNames("open Foo.java now"));
    assertEquals("a. ", SupportTechnicalTokens.dropFileNames("a.xyz.json"));
  }

  @Test
  @DisplayName("roadmap descriptions: java package and class names are dropped as the regex did, on random text")
  void dropPackageNamesMatchesTheOldRegex() {
    for (String text : textCorpus()) {
      assertEquals(OLD_PACKAGE_NAME.matcher(text).replaceAll(" "), SupportTechnicalTokens.dropPackageNames(text), text);
    }
    assertEquals("uses   here", SupportTechnicalTokens.dropPackageNames("uses com.etendoerp.go.Foo here"));
    assertEquals("a.b is kept", SupportTechnicalTokens.dropPackageNames("a.b is kept"));
  }

  @Test
  @DisplayName("roadmap descriptions: indented code lines go as before (the possessive regex), and long lines are fast")
  void indentedCodeRegexMatchesTheOldOne() throws Exception {
    Pattern now = roadmapPattern("INDENTED_CODE");
    String[] pieces = {"    ", "\t", "  ", "x", " ", "\n", "\r\n", "code", "\u2028", "\u0085"};
    Random random = new Random(11L);
    for (int i = 0; i < 20000; i++) {
      StringBuilder sb = new StringBuilder();
      for (int j = 0, n = 1 + random.nextInt(10); j < n; j++) {
        sb.append(pieces[random.nextInt(pieces.length)]);
      }
      String text = sb.toString();
      assertEquals(OLD_INDENTED_CODE.matcher(text).replaceAll(" "), now.matcher(text).replaceAll(" "), text);
    }
    String spaces = " ".repeat(200_000);
    assertTimeoutPreemptively(FAST, () -> now.matcher(spaces + "\n" + spaces + "x\n" + spaces).replaceAll(" "));
  }

  @Test
  @DisplayName("roadmap descriptions: very long inputs (slashes, dots, hyphens, spaces) are scanned fast")
  void technicalTokenScansAreFastOnPathologicalInput() {
    String[] bodies = {
        "a/".repeat(60_000), "a/b".repeat(40_000), "a.".repeat(60_000), "a-".repeat(60_000) + ".xyz",
        "a.b".repeat(40_000), "x/".repeat(30_000) + "...", "a./".repeat(40_000), "../".repeat(40_000) + "a",
        " ".repeat(100_000) + "x", "    x\n".repeat(20_000), "a".repeat(100_000) + ".", "a.b.".repeat(30_000),
        "/".repeat(100_000), ".".repeat(100_000), "a/.".repeat(40_000)
    };
    for (String body : bodies) {
      assertTimeoutPreemptively(FAST, () -> SupportTechnicalTokens.dropPaths(body));
      assertTimeoutPreemptively(FAST, () -> SupportTechnicalTokens.dropFileNames(body));
      assertTimeoutPreemptively(FAST, () -> SupportTechnicalTokens.dropPackageNames(body));
    }
  }

  @Test
  @DisplayName("roadmap titles: the leading tag is stripped as the regex did")
  void cleanWorkTitleStripsTheTagLikeTheOldRegex() {
    String[] titles = {
        "Feature ETP-6665: Pago por lotes", "Bug: no guarda", "fix - algo", "  Hotfix ETP-1 : x", "chore:", "TASK ab-12",
        "Epic ETP-9 :Nueva cosa", "feature ETP-6665 Pago", "story: ", "bugfix: no", "Features: x", "Feature", "Fix",
        "feature:ETP-1", "BUG ETP-12345678901: algo", "BUG ABCDEFGHIJK-12: algo", "Pago de facturas", "", "   ", "epic:\tx"
    };
    for (String title : titles) {
      String old = OLD_TITLE_TAG.matcher(title).replaceFirst("");
      assertEquals(SupportGithubInsights.mask(SupportGithubInsights.cleanIssueTitle(old), SupportGithubInsights.MAX_TITLE),
          SupportRoadmap.cleanWorkTitle(title), "[" + title + "]");
    }
    assertEquals("", SupportRoadmap.cleanWorkTitle(null));
    assertTimeoutPreemptively(FAST, () -> SupportRoadmap.cleanWorkTitle(" ".repeat(300_000) + "feature" + " ".repeat(300_000)));
  }
}
