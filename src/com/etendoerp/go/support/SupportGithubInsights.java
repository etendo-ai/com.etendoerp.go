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
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

/**
 * GitHub for the Copilot's support (plan 11-30, F3): known failures (the open issues of the product
 * repo that match the user's words) and the product roadmap (the org's "Etendo AI Roadmap" project, with
 * the Status of each item). Port of ValerIA's {@code agent/github_tools.py} (decisions of Lucas, 11-19):
 * only that repo and that roadmap, read-only, and never dates from the roadmap, only its status. ValerIA
 * goes through GitHub's remote MCP server; here the REST (issues search) and GraphQL (Projects v2) APIs
 * are called directly with a token.
 *
 * <p>Everything is trimmed before it leaves: no issue numbers, links, people or dates, the roadmap
 * statuses are turned into the two phrases the Copilot may say (available / being evaluated), internal items never leave
 * ({@link #ROADMAP_DENY_PATTERNS}), and the issue excerpt is short and masked (issues can quote
 * customer data). The query is built here from the content words of the message: the model never writes
 * it and no search qualifier can get through.
 */
final class SupportGithubInsights {

  private static final Logger log = LogManager.getLogger(SupportGithubInsights.class);

  static final int MAX_ISSUES = 5;
  static final int MAX_TITLE = 200;
  static final int MAX_KEYWORDS = 5;
  static final int MAX_QUESTION = 1000;
  /** The roadmap changes a few times a week. */
  static final long ROADMAP_TTL_MS = 10 * 60 * 1000L;
  private static final String FIELD_ITEMS = "items";
  static final String API_BASE = "https://api.github.com";

  /**
   * Roadmap "Status" (lower case) to what the Copilot may tell the user. Product decision (12-01): a
   * delivered item is "available"; ANY other status (not started, in progress, beta, planned, unknown...) reads
   * the same, "being evaluated": no status distinctions, no dates, no promises. Dropped / archived items
   * are not sent at all (see {@link #HIDDEN_STATUSES}).
   */
  static final Map<String, String> STATUS_PHRASES = new LinkedHashMap<>();
  static final String STATUS_AVAILABLE = "ya está disponible";
  static final String STATUS_UNKNOWN = "lo estamos evaluando";
  /** Items in these statuses never reach the model: the Copilot must not claim anything about them. */
  static final Set<String> HIDDEN_STATUSES = new HashSet<>(Arrays.asList("dropped / archived", "dropped",
      "archived"));

  static {
    STATUS_PHRASES.put("done", STATUS_AVAILABLE);
  }

  /**
   * ROADMAP DENY-LIST. Roadmap items whose title matches any of these never reach the model (nor the
   * customer). A stopgap: the proper fix is a "public" field in the GitHub project so product decides
   * what is shareable. Matched against the title without accents and in lower case; "MCP" and "trial"
   * match whole words only. Titles starting with "[" (internal tags such as "[MCP]") are dropped too.
   */
  static final List<String> ROADMAP_DENY_PATTERNS = List.of(
      "okr",
      "\\bmcp\\b",
      "etendo classic",
      "\\bpor plan(es)?\\b",
      "\\btrial\\b",
      "suscripcion",
      "cuotas");
  private static final Pattern ROADMAP_DENY = Pattern.compile(String.join("|", ROADMAP_DENY_PATTERNS));

  /** One leading {@code [tag]} (with its separator); {@link #cleanIssueTitle} strips as many as there are. */
  private static final Pattern BRACKET_PREFIX = Pattern.compile("^\\s*\\[[^\\]]*\\]\\s*:?\\s*");
  /** CamelCase identifiers (DocumentPostingService, ad_column...) are technical, not for the customer. */
  private static final Pattern TECH_TOKEN = Pattern.compile(
      "\\b[A-Za-z]*[a-z][A-Z][A-Za-z0-9]*\\b|\\b[A-Za-z]+_\\w+\\b");
  /** Connectors that must not end a cleaned title ("falla de" once the technical name is gone). */
  private static final Set<String> DANGLING_WORDS = Set.of(
      "en", "de", "del", "la", "el", "los", "las", "a", "al", "con", "para", "por", "y", "o");
  private static final Pattern WHITESPACE = Pattern.compile("\\s+");

  /** Masks of the issue text. The last one removes internal ticket keys (ETP-6046, EGS-587...). */
  private static final Pattern[] MASK_PATTERNS = {
      Pattern.compile("[\\w.+-]+@[\\w-]+\\.[\\w.-]+", Pattern.UNICODE_CHARACTER_CLASS),
      Pattern.compile("\\b[0-9A-Fa-f]{32}\\b"),
      Pattern.compile("https?://\\S+"),
      Pattern.compile("\\b\\d{9,}\\b"),
      Pattern.compile("\\s*\\(?\\b[A-Z][A-Z0-9]{1,9}-\\d+\\b\\)?"),
  };
  private static final String[] MASK_REPLACEMENTS = { "<email>", "<id>", "<enlace>", "<n>", "" };

  static final Set<String> STOPWORDS = new HashSet<>(Arrays.asList((
      "hola buenas buenos dias tardes noches gracias favor porfa ayuda ayudar consulta pregunta otra "
      + "como cómo cual cuál cuales cuando cuándo donde dónde porque porqué por para pero sino desde hasta "
      + "sobre entre este esta esto estos estas ese esa eso esos esas aquel aqui aquí alli allí acá aca "
      + "tengo tiene tienen tenemos tienes tenés puedo puede pueden podemos puedes podés quiero quieres "
      + "querés necesito necesita hace hacer hago hacen esta está estan están estoy sale salen pasa pasó "
      + "algo nada todo todos todas mucho muchos muchas poco poca mismo misma otro otros otras muy mas más "
      + "también tambien solo sólo ahora antes despues después siempre nunca aún todavia todavía bien mal "
      + "vais van vamos voy previsto prevista planificado tener poder sería seria será sera habrá habra "
      + "etendo app aplicación aplicacion sistema error errores problema problemas funciona funcionar").split("\\s+")));
  private static final Pattern WORD = Pattern.compile("[A-Za-zÁÉÍÓÚÜÑáéíóúüñ0-9]+");

  private static final Object CACHE_LOCK = new Object();
  private static String cachedFor;
  private static long cachedAt;
  private static JSONArray cachedRoadmap;

  private SupportGithubInsights() {
  }

  // --- text helpers ---

  /** Without accents and in lower case, for the deny-list. */
  static String fold(String text) {
    return Normalizer.normalize(text, Normalizer.Form.NFKD).replaceAll("[^\\x00-\\x7F]", "")
        .toLowerCase(Locale.ROOT);
  }

  /** Without accents (kept in the case it has). */
  static String plain(String word) {
    return Normalizer.normalize(word, Normalizer.Form.NFD).replaceAll("\\p{Mn}", "");
  }

  static boolean internalRoadmap(String title) {
    return title.stripLeading().startsWith("[") || ROADMAP_DENY.matcher(fold(title)).find();
  }

  /** The technical identifiers (CamelCase, snake_case) of a text removed; whitespace is left as is. */
  static String stripTechTokens(String text) {
    return TECH_TOKEN.matcher(text).replaceAll("");
  }

  /** Incident titles ("[Datadog] Falla X en DocumentPostingService") in plain user language. */
  static String cleanIssueTitle(String title) {
    String t = title;
    Matcher tag = BRACKET_PREFIX.matcher(t);
    while (tag.find()) {
      t = t.substring(tag.end());
      tag = BRACKET_PREFIX.matcher(t);
    }
    t = TECH_TOKEN.matcher(t).replaceAll("");
    t = WHITESPACE.matcher(t).replaceAll(" ").trim();
    int end = t.length();
    while (end > 0 && ":.,;-".indexOf(t.charAt(end - 1)) >= 0) {
      end--;
    }
    t = stripDanglingWords(t, end);
    return t.trim();
  }

  /**
   * Cuts the connectors ({@link #DANGLING_WORDS}) that end {@code t[0, end)}, together with the
   * punctuation that followed the last one. Returns {@code t} unchanged when it does not end in one.
   */
  private static String stripDanglingWords(String t, int end) {
    String head = t.substring(0, end).stripTrailing();
    boolean cut = false;
    while (true) {
      int space = head.lastIndexOf(' ');
      if (space < 0 || !DANGLING_WORDS.contains(head.substring(space + 1).toLowerCase(Locale.ROOT))) {
        break;
      }
      head = head.substring(0, space).stripTrailing();
      cut = true;
    }
    return cut ? head : t;
  }

  /** Masked, one line, at most {@code limit} characters. */
  static String mask(String text, int limit) {
    String t = text;
    for (int i = 0; i < MASK_PATTERNS.length; i++) {
      t = MASK_PATTERNS[i].matcher(t).replaceAll(MASK_REPLACEMENTS[i]);
    }
    t = WHITESPACE.matcher(t).replaceAll(" ").trim();
    return t.length() <= limit ? t : t.substring(0, limit - 1) + "…";
  }

  /** The content words of a message (no accents, no stopwords), at most {@link #MAX_KEYWORDS}. */
  static List<String> keywords(String text) {
    List<String> out = new ArrayList<>();
    if (text == null) {
      return out;
    }
    String bounded = text.length() > MAX_QUESTION ? text.substring(0, MAX_QUESTION) : text;
    Matcher m = WORD.matcher(bounded);
    while (m.find() && out.size() < MAX_KEYWORDS) {
      String lw = m.group().toLowerCase(Locale.ROOT);
      String p = plain(lw);
      if (lw.length() < 4 || STOPWORDS.contains(lw) || STOPWORDS.contains(p)) {
        continue;
      }
      if (!out.contains(p)) {
        out.add(p);
      }
    }
    return out;
  }

  /** What the Copilot may say about a roadmap status; anything not delivered reads as "being evaluated". */
  static String statusPhrase(String status) {
    String phrase = status == null ? null : STATUS_PHRASES.get(status.trim().toLowerCase(Locale.ROOT));
    return phrase == null ? STATUS_UNKNOWN : phrase;
  }

  static Map<String, String> headers(SupportDiagnosticsConfig config) {
    Map<String, String> h = new LinkedHashMap<>();
    h.put("Authorization", "Bearer " + config.githubToken);
    h.put("Accept", "application/vnd.github+json");
    h.put("X-GitHub-Api-Version", "2022-11-28");
    // GitHub rejects requests without a User-Agent.
    h.put("User-Agent", "etendo-go-support");
    return h;
  }

  // --- known failures: open issues ---

  /**
   * {@code [{titulo}]}: the open issues of the configured repo that match the words of the
   * question, at most {@link #MAX_ISSUES}. Empty when GitHub is off, there are no content words, or on
   * any failure. Never throws.
   */
  static JSONArray issues(String question, SupportDiagnosticsConfig config) {
    JSONArray out = new JSONArray();
    if (!config.githubEnabled()) {
      return out;
    }
    List<String> words = keywords(question);
    if (words.isEmpty()) {
      return out;
    }
    try {
      // OR: a message's words rarely ALL appear in an issue; the Copilot drops the noise. Only
      // [a-z0-9] words go in, so nobody can add a qualifier (repo:, org:, label:...) to the search.
      String query = "repo:" + config.githubRepo + " is:issue is:open (" + String.join(" OR ", words) + ")";
      String url = API_BASE + "/search/issues?per_page=" + MAX_ISSUES + "&q="
          + URLEncoder.encode(query, StandardCharsets.UTF_8);
      SupportDiagnostics.Reply reply = SupportDiagnostics.http.exec("GET", url, headers(config), null,
          SupportDiagnostics.HTTP_TIMEOUT);
      if (!reply.ok()) {
        log.warn("[GITHUB] issues search -> HTTP {}", reply.status);
        return out;
      }
      return trimIssues(new JSONObject(reply.body).optJSONArray(FIELD_ITEMS));
    } catch (JSONException | RuntimeException e) {
      log.warn("[GITHUB] issues search failed: {}", e.toString());
      return new JSONArray();
    }
  }

  static JSONArray trimIssues(JSONArray items) throws JSONException {
    JSONArray out = new JSONArray();
    for (int i = 0; items != null && i < items.length() && out.length() < MAX_ISSUES; i++) {
      JSONObject it = items.optJSONObject(i);
      String title = it == null ? "" : mask(cleanIssueTitle(str(it, "title")), MAX_TITLE);
      if (!title.isEmpty()) {
        // Titles only: an issue body can hold another customer's data (screens, ids, names), and it must
        // never be sent to the model.
        out.put(new JSONObject().put("titulo", title));
      }
    }
    return out;
  }

  /** A string field; a missing or JSON-null one reads as "". */
  static String str(JSONObject o, String key) {
    Object v = o.opt(key);
    return v instanceof String ? (String) v : "";
  }

  // --- roadmap ---

  static final String ROADMAP_QUERY = "query($owner:String!,$number:Int!){organization(login:$owner)"
      + "{projectV2(number:$number){items(first:100){nodes{"
      + "content{... on Issue{title} ... on PullRequest{title} ... on DraftIssue{title}} "
      + "fieldValueByName(name:\"Status\"){... on ProjectV2ItemFieldSingleSelectValue{name}}}}}}}";

  /**
   * {@code [{titulo, estado}]}: the roadmap items that are not internal, each with the phrase for its
   * status (never a date). The whole roadmap (about 30 items), not a selection: it is cheaper and more
   * reliable than guessing words, and it is cached for {@link #ROADMAP_TTL_MS}. Empty when GitHub is off,
   * there are no content words in the question (as ValerIA, nothing is looked up then), or on any
   * failure. Never throws.
   */
  static JSONArray roadmap(String question, SupportDiagnosticsConfig config) {
    if (!config.githubEnabled() || keywords(question).isEmpty()) {
      return new JSONArray();
    }
    String key = config.roadmapOwner + "/" + config.roadmapNumber;
    synchronized (CACHE_LOCK) {
      if (cachedRoadmap != null && key.equals(cachedFor) && System.currentTimeMillis() - cachedAt < ROADMAP_TTL_MS) {
        return copy(cachedRoadmap);
      }
    }
    try {
      JSONObject request = new JSONObject();
      request.put("query", ROADMAP_QUERY);
      request.put("variables", new JSONObject().put("owner", config.roadmapOwner).put("number",
          config.roadmapNumber));
      Map<String, String> h = headers(config);
      h.put("Content-Type", "application/json");
      SupportDiagnostics.Reply reply = SupportDiagnostics.http.exec("POST", API_BASE + "/graphql", h,
          request.toString(), SupportDiagnostics.HTTP_TIMEOUT);
      if (!reply.ok()) {
        log.warn("[GITHUB] roadmap -> HTTP {}", reply.status);
        return new JSONArray();
      }
      JSONObject payload = new JSONObject(reply.body);
      JSONObject project = payload.optJSONObject("data") == null ? null
          : child(child(payload.optJSONObject("data"), "organization"), "projectV2");
      if (project == null) {
        log.warn("[GITHUB] roadmap: no project {} in the answer", key);
        return new JSONArray();
      }
      JSONArray roadmap = trimRoadmap(child(project, FIELD_ITEMS) == null ? null
          : child(project, FIELD_ITEMS).optJSONArray("nodes"));
      if (roadmap.length() > 0) {
        synchronized (CACHE_LOCK) {
          cachedFor = key;
          cachedAt = System.currentTimeMillis();
          cachedRoadmap = copy(roadmap);
        }
      }
      return roadmap;
    } catch (JSONException | RuntimeException e) {
      log.warn("[GITHUB] roadmap failed: {}", e.toString());
      return new JSONArray();
    }
  }

  static JSONObject child(JSONObject o, String key) {
    return o == null ? null : o.optJSONObject(key);
  }

  static JSONArray trimRoadmap(JSONArray nodes) throws JSONException {
    JSONArray out = new JSONArray();
    for (int i = 0; nodes != null && i < nodes.length(); i++) {
      JSONObject entry = roadmapEntry(nodes.optJSONObject(i));
      if (entry != null) {
        out.put(entry);
      }
    }
    return out;
  }

  /** One roadmap item as {@code {titulo, estado}}, or null when it is empty, internal or hidden. */
  private static JSONObject roadmapEntry(JSONObject node) throws JSONException {
    if (node == null) {
      return null;
    }
    JSONObject content = node.optJSONObject("content");
    JSONObject status = node.optJSONObject("fieldValueByName");
    String title = content == null ? "" : str(content, "title").trim();
    String statusName = status == null ? null : str(status, "name").trim().toLowerCase(Locale.ROOT);
    if (title.isEmpty() || internalRoadmap(title) || (statusName != null && HIDDEN_STATUSES.contains(statusName))) {
      return null;
    }
    return new JSONObject().put("titulo", mask(title, MAX_TITLE)).put("estado", statusPhrase(statusName));
  }

  private static JSONArray copy(JSONArray a) {
    try {
      return new JSONArray(a.toString());
    } catch (JSONException e) {
      return new JSONArray();
    }
  }

  /** Forgets the cached roadmap (tests). */
  static void resetCache() {
    synchronized (CACHE_LOCK) {
      cachedFor = null;
      cachedAt = 0;
      cachedRoadmap = null;
    }
  }
}
