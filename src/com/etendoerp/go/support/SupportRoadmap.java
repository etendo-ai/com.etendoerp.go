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
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

/**
 * The roadmap lookup of the Copilot's {@code check_roadmap} tool ({@code POST /sws/support/roadmap}, Epic
 * ETP-3504, 12-14; flag {@code support-roadmap-tool}). The model gives the feature in its own words and
 * gets, for the items of the org's GitHub Projects v2 roadmap that match it: the title, the REAL status
 * (every option of the project's Status field in plain language, {@link #statusPhrase}), a short
 * description (the body of the issue or draft, cleaned), and the date / iteration / text / number / option
 * fields the project has, read generically ({@link #fields}). It also gives the open issues of the product
 * repo that look related (title and an extract). Unlike {@link SupportGithubInsights#roadmap}, which
 * serves the per-turn prefetch of {@code /diagnostics} (first 100 items, status reduced to "available" or
 * "being evaluated", never a date), this one pages through the whole project and does not hide the
 * status; the product decision (12-14) is that a date the team put in the project may be told, as a plan
 * that can change.
 *
 * <p>What still never leaves, as in the prefetch: the internal items ({@link SupportGithubInsights#ROADMAP_DENY_PATTERNS}),
 * dropped / archived items, links, emails, ticket keys, {@code @mentions} (people), and fields that look
 * personal, financial or internal planning ({@link #HIDDEN_FIELD_NAMES}). Never throws: every failure
 * reads as {@code unavailable}.
 */
final class SupportRoadmap {

  private static final Logger log = LogManager.getLogger(SupportRoadmap.class);

  static final String STATUS_FOUND = "found";
  static final String STATUS_ISSUES_ONLY = "issues_only";
  static final String STATUS_NOT_FOUND = "not_found";
  static final String STATUS_UNAVAILABLE = "unavailable";

  /** Plain-language statuses; the labels are Spanish, the Copilot says them in the user's language. */
  static final String ST_AVAILABLE = "disponible";
  static final String ST_TESTING = "en pruebas";
  static final String ST_DEVELOPMENT = "en desarrollo";
  static final String ST_PLANNED = "planificado";
  static final String ST_EVALUATING = "en evaluación";

  private static final String FIELD_NUMBER = "number";
  private static final String FIELD_ITEMS = "items";
  private static final String FIELD_TITLE = "title";
  private static final String FIELD_TITULO = "titulo";
  private static final String FIELD_ESTADO = "estado";

  static final int MAX_PAGES = 10;
  static final int PAGE_SIZE = 100;
  static final int MAX_ITEMS = 5;
  static final int MAX_ISSUES = 3;
  /** Open pull requests that match the topic: in the answer as items "en desarrollo". */
  static final int MAX_PULL_REQUESTS = 3;
  /** What kind of source an item or issue came from (the {@code tipo} of the answer). */
  static final String KIND_ROADMAP = "roadmap";
  static final String KIND_ISSUE = "issue";
  static final String KIND_PULL_REQUEST = "pr";
  /** State of an open issue: a request or report is registered, nothing more is known. */
  static final String ST_OPEN_REQUEST = "solicitud abierta";
  static final int MAX_DESCRIPTION = 400;
  static final int MAX_EXTRACT = 200;
  static final int MAX_FIELD_VALUE = 120;
  static final int MAX_FIELDS = 6;
  static final int MAX_TOPIC = 500;
  /** Same as the roadmap of the prefetch: it changes a few times a week. */
  static final long CACHE_TTL_MS = SupportGithubInsights.ROADMAP_TTL_MS;

  /** The whole lookup (all the pages and the issue search); swappable for tests. */
  static Duration budget = Duration.ofSeconds(8);

  /** Status options (lower case) that read as hidden: the item never leaves. */
  private static final List<String> HIDDEN = List.of("dropped", "archived", "dropped / archived", "cancelled",
      "canceled", "descartado", "archivado");

  /** Fields never sent: people, money and internal planning. A field is hidden when its name (lower case) contains any of these. */
  static final List<String> HIDDEN_FIELD_NAMES = List.of(
      "assign", "owner", "respons", "lead", "reporter", "author", "autor", "dev", "person", "people", "persona", "team",
      "equipo", "cost", "coste", "price", "precio", "revenue", "customer", "cliente", "budget", "presupuesto", "effort",
      "esfuerzo", "size", "estimate", "estimac", "point", "priority", "prioridad", "status", FIELD_ESTADO);

  private static final Pattern STATUS_FIELD = Pattern.compile("(?i)^(status|estado)$");
  /** The alternatives are split over two patterns (a status matches when any of them finds it) to keep each simple. */
  private static final Pattern[] NOT_STARTED = {
      Pattern.compile("\\b(not started|no iniciad[oa]|sin empezar|todo|to do|por hacer|triage|idea|ideas|proposed|"
          + "propuest[oa])\\b"),
      Pattern.compile("\\b(new|nuevo|backlog|evaluating|evaluation|evaluacion|en evaluacion|research|investigacion|"
          + "discovery|unknown|under review)\\b"),
  };
  private static final Pattern TESTING = Pattern.compile("\\b(beta|testing|in test|qa|in review|validation|staging|"
      + "en pruebas|prueba|pruebas|ready for release|pending release|release candidate)\\b");
  private static final Pattern READY_TO_START = Pattern.compile("\\b(ready for|ready to|listo para|lista para)\\b");
  private static final Pattern DONE = Pattern.compile("\\b(done|shipped|released|complete|completed|finished|live|available|"
      + "hecho|terminado|terminada|listo|lista|disponible|entregado|entregada|lanzado|lanzada)\\b");
  private static final Pattern DEVELOPMENT = Pattern.compile("\\b(in progress|progress|doing|in development|"
      + "development|developing|en desarrollo|desarrollo|wip|en curso|working|implementing|building|started|"
      + "iniciado|iniciada|empezado|in dev)\\b");
  private static final Pattern[] PLANNED = {
      Pattern.compile("\\b(planned|planning|planificado|planificada|plan|ready|next|siguiente|roadmap|committed|"
          + "comprometido)\\b"),
      Pattern.compile("\\b(scheduled|programado|programada|approved|aprobado|aprobada|upcoming|prioritized|"
          + "priorizado|selected|seleccionado)\\b"),
  };

  private SupportRoadmap() {
  }

  // --- statuses ---

  /**
   * Plain language of a project Status option. {@code null} when the item must not leave (dropped /
   * archived). Any option this does not know, and an item without a Status, read as "being evaluated"
   * (the product's own default); the order matters: "not started" before "started", "beta" and "ready for release" before "done", "ready for" before "ready".
   *
   * @param raw the option's name as the project has it; may be null
   * @return one of the {@code ST_*} constants, or null for a hidden one
   */
  static String statusPhrase(String raw) {
    if (raw == null || raw.isBlank()) {
      return ST_EVALUATING;
    }
    String s = SupportRoadmapMatcher.normalize(raw);
    String lower = raw.trim().toLowerCase(Locale.ROOT);
    if (HIDDEN.contains(lower) || HIDDEN.contains(s)) {
      return null;
    }
    if (anyFinds(NOT_STARTED, s)) {
      return ST_EVALUATING;
    }
    if (TESTING.matcher(s).find()) {
      return ST_TESTING;
    }
    if (READY_TO_START.matcher(s).find()) {
      return ST_PLANNED;
    }
    if (DONE.matcher(s).find()) {
      return ST_AVAILABLE;
    }
    if (DEVELOPMENT.matcher(s).find()) {
      return ST_DEVELOPMENT;
    }
    if (anyFinds(PLANNED, s)) {
      return ST_PLANNED;
    }
    return ST_EVALUATING;
  }

  private static boolean anyFinds(Pattern[] patterns, String text) {
    for (Pattern pattern : patterns) {
      if (pattern.matcher(text).find()) {
        return true;
      }
    }
    return false;
  }

  // --- the project items ---

  /** One field value of a project item that is worth telling: {@code tipo} is fecha, iteracion, texto, numero or opcion. */
  static final class Field {
    final String name;
    final String type;
    final String value;

    Field(String name, String type, String value) {
      this.name = name;
      this.type = type;
      this.value = value;
    }
  }

  /** A roadmap item, already trimmed: it holds nothing that must not leave. */
  static final class Item {
    String title = "";
    String description = "";
    String status = ST_EVALUATING;
    final List<Field> fields = new ArrayList<>();
  }

  static final String QUERY = "query($owner:String!,$number:Int!,$after:String){organization(login:$owner)"
      + "{projectV2(number:$number){items(first:" + PAGE_SIZE + ",after:$after){pageInfo{hasNextPage endCursor} nodes{"
      + "content{... on Issue{title body} ... on PullRequest{title body} ... on DraftIssue{title body}} "
      + "fieldValues(first:30){nodes{__typename "
      + "... on ProjectV2ItemFieldSingleSelectValue{name field{... on ProjectV2FieldCommon{name}}} "
      + "... on ProjectV2ItemFieldDateValue{date field{... on ProjectV2FieldCommon{name}}} "
      + "... on ProjectV2ItemFieldIterationValue{title startDate duration field{... on ProjectV2FieldCommon{name}}} "
      + "... on ProjectV2ItemFieldTextValue{text field{... on ProjectV2FieldCommon{name}}} "
      + "... on ProjectV2ItemFieldNumberValue{number field{... on ProjectV2FieldCommon{name}}}"
      + "}}}}}}}";

  /** What one fetch of the project gave. */
  static final class Fetch {
    final List<Item> items = new ArrayList<>();
    /** All the pages were read (up to {@link #MAX_PAGES}) and nothing failed. */
    boolean complete;
    /** The first call already failed: nothing is known. */
    boolean failed;
  }

  private static final Object CACHE_LOCK = new Object();
  private static String cachedFor;
  private static long cachedAt;
  private static List<Item> cachedItems;

  /** Forgets the cached project (tests). */
  static void resetCache() {
    synchronized (CACHE_LOCK) {
      cachedFor = null;
      cachedAt = 0;
      cachedItems = null;
    }
  }

  /**
   * Every item of the roadmap project, paging with the cursor until there is no next page, the page limit
   * or the deadline. A complete read is cached for {@link #CACHE_TTL_MS}. Never throws.
   */
  static Fetch fetchProject(SupportDiagnosticsConfig config, long deadlineNanos) {
    String key = config.roadmapOwner + "/" + config.roadmapNumber;
    Fetch hit = cachedFetch(key);
    if (hit != null) {
      return hit;
    }
    Fetch fetch = new Fetch();
    try {
      readPages(config, deadlineNanos, fetch);
    } catch (JSONException | RuntimeException e) {
      log.warn("[GITHUB] roadmap lookup failed: {}", e.toString());
      fetch.failed = fetch.items.isEmpty();
      fetch.complete = false;
      return fetch;
    }
    if (fetch.complete && !fetch.items.isEmpty()) {
      synchronized (CACHE_LOCK) {
        cachedFor = key;
        cachedAt = System.currentTimeMillis();
        cachedItems = new ArrayList<>(fetch.items);
      }
    }
    return fetch;
  }

  /** The cached project of this owner / number when it is still fresh, as a complete fetch; else null. */
  private static Fetch cachedFetch(String key) {
    synchronized (CACHE_LOCK) {
      if (cachedItems != null && key.equals(cachedFor) && System.currentTimeMillis() - cachedAt < CACHE_TTL_MS) {
        Fetch hit = new Fetch();
        hit.items.addAll(cachedItems);
        hit.complete = true;
        return hit;
      }
    }
    return null;
  }

  /**
   * Reads the pages into {@code fetch} until there is no next page ({@code complete}), the page limit or the deadline;
   * {@code failed} when not even the first page could be read.
   */
  private static void readPages(SupportDiagnosticsConfig config, long deadlineNanos, Fetch fetch)
      throws JSONException {
    String cursor = null;
    for (int page = 0; page < MAX_PAGES; page++) {
      if (System.nanoTime() >= deadlineNanos) {
        log.warn("[GITHUB] roadmap lookup: out of time after {} page(s)", page);
        fetch.failed = page == 0;
        return;
      }
      JSONObject items = readPage(config, cursor);
      if (items == null) {
        fetch.failed = page == 0;
        return;
      }
      JSONArray nodes = items.optJSONArray("nodes");
      for (int i = 0; nodes != null && i < nodes.length(); i++) {
        Item item = toItem(nodes.optJSONObject(i));
        if (item != null) {
          fetch.items.add(item);
        }
      }
      cursor = nextCursor(items);
      if (cursor == null) {
        fetch.complete = true;
        return;
      }
    }
  }

  /** The cursor of the next page, or null when this was the last one. */
  private static String nextCursor(JSONObject items) {
    JSONObject pageInfo = items.optJSONObject("pageInfo");
    if (pageInfo == null || !pageInfo.optBoolean("hasNextPage", false)
        || pageInfo.optString("endCursor", "").isEmpty()) {
      return null;
    }
    return pageInfo.optString("endCursor");
  }

  /** One page of the project's items ({@code {pageInfo, nodes}}), or null when GitHub did not answer with one. */
  private static JSONObject readPage(SupportDiagnosticsConfig config, String cursor) throws JSONException {
    JSONObject variables = new JSONObject().put("owner", config.roadmapOwner).put(FIELD_NUMBER, config.roadmapNumber);
    if (cursor != null) {
      variables.put("after", cursor);
    }
    Map<String, String> h = SupportGithubInsights.headers(config);
    h.put("Content-Type", "application/json");
    SupportDiagnostics.Reply reply = SupportDiagnostics.http.exec("POST", SupportGithubInsights.API_BASE + "/graphql",
        h, new JSONObject().put("query", QUERY).put("variables", variables).toString(), SupportDiagnostics.HTTP_TIMEOUT);
    if (!reply.ok()) {
      log.warn("[GITHUB] roadmap lookup -> HTTP {}", reply.status);
      return null;
    }
    JSONObject payload = new JSONObject(reply.body);
    JSONObject data = payload.optJSONObject("data");
    JSONObject project = data == null ? null
        : SupportGithubInsights.child(SupportGithubInsights.child(data, "organization"), "projectV2");
    JSONObject items = SupportGithubInsights.child(project, FIELD_ITEMS);
    if (items == null) {
      log.warn("[GITHUB] roadmap lookup: no project {}/{} in the answer", config.roadmapOwner, config.roadmapNumber);
    }
    return items;
  }

  /** One node of the project as an {@link Item}, or null when it is empty, internal or hidden. */
  static Item toItem(JSONObject node) {
    if (node == null) {
      return null;
    }
    JSONObject content = node.optJSONObject("content");
    String title = content == null ? "" : SupportGithubInsights.str(content, FIELD_TITLE).trim();
    if (title.isEmpty() || SupportGithubInsights.internalRoadmap(title)) {
      return null;
    }
    Item item = new Item();
    JSONObject fv = node.optJSONObject("fieldValues");
    String rawStatus = readFields(fv == null ? null : fv.optJSONArray("nodes"), item);
    String status = statusPhrase(rawStatus);
    if (status == null) {
      return null;
    }
    item.status = status;
    item.title = SupportGithubInsights.mask(title, SupportGithubInsights.MAX_TITLE);
    item.description = describe(SupportGithubInsights.str(content, "body"), MAX_DESCRIPTION);
    return item.title.isEmpty() ? null : item;
  }

  /** Whether the name of a project field is one of the {@link #HIDDEN_FIELD_NAMES} (people, money, internal planning). */
  static boolean isHiddenField(String name) {
    String lower = name.toLowerCase(Locale.ROOT);
    for (String hidden : HIDDEN_FIELD_NAMES) {
      if (lower.contains(hidden)) {
        return true;
      }
    }
    return false;
  }

  /** Adds the worth-telling fields of the values to the item and returns the raw option of the Status field, or null. */
  private static String readFields(JSONArray values, Item item) {
    String rawStatus = null;
    for (int i = 0; values != null && i < values.length(); i++) {
      JSONObject value = values.optJSONObject(i);
      String fieldName = fieldName(value);
      if (value == null || fieldName.isEmpty()) {
        continue;
      }
      if (STATUS_FIELD.matcher(fieldName).matches()) {
        rawStatus = SupportGithubInsights.str(value, "name").trim();
      } else {
        Field f = field(fieldName, value);
        if (f != null && item.fields.size() < MAX_FIELDS) {
          item.fields.add(f);
        }
      }
    }
    return rawStatus;
  }

  private static String fieldName(JSONObject value) {
    JSONObject field = value == null ? null : value.optJSONObject("field");
    return field == null ? "" : SupportGithubInsights.str(field, "name").trim();
  }

  /**
   * One generic field value: a date, an iteration (title and, when it has a start, its dates), a text, a number or
   * a single-select option. {@code null} for anything else, empty, or whose name is hidden
   * ({@link #HIDDEN_FIELD_NAMES}).
   */
  static Field field(String name, JSONObject value) {
    if (isHiddenField(name)) {
      return null;
    }
    String shown = SupportGithubInsights.mask(name, 60);
    if (value.has("date") && !value.isNull("date")) {
      return of(shown, "fecha", SupportGithubInsights.str(value, "date"));
    }
    if (value.has("startDate") || (value.has("duration") && value.has(FIELD_TITLE))) {
      return of(shown, "iteracion", iteration(value));
    }
    if (value.has("text") && !value.isNull("text")) {
      return of(shown, "texto", SupportGithubInsights.mask(SupportGithubInsights.str(value, "text"), MAX_FIELD_VALUE));
    }
    if (value.has(FIELD_NUMBER) && !value.isNull(FIELD_NUMBER)) {
      return of(shown, "numero", String.valueOf(value.opt(FIELD_NUMBER)));
    }
    if (value.has("name") && !value.isNull("name")) {
      return of(shown, "opcion", SupportGithubInsights.mask(SupportGithubInsights.str(value, "name"), MAX_FIELD_VALUE));
    }
    return null;
  }

  private static Field of(String name, String type, String value) {
    return value == null || value.isBlank() ? null : new Field(name, type, value.trim());
  }

  /** {@code "Sprint 12 (2026-02-02 – 2026-02-15)"}; just the title when there is no start date. */
  private static String iteration(JSONObject value) {
    String title = SupportGithubInsights.mask(SupportGithubInsights.str(value, FIELD_TITLE), 60);
    String start = SupportGithubInsights.str(value, "startDate");
    if (start.isEmpty()) {
      return title;
    }
    try {
      LocalDate from = LocalDate.parse(start);
      int days = value.optInt("duration", 0);
      String range = days > 0 ? from + " – " + from.plusDays(days - 1L) : from.toString();
      return (title.isEmpty() ? "" : title + " ") + "(" + range + ")";
    } catch (DateTimeParseException e) {
      return title;
    }
  }

  // --- description and extract ---

  private static final Pattern FENCED_CODE = Pattern.compile("(?s)```.*?```");
  private static final Pattern IMAGE = Pattern.compile("!\\[[^\\]]*\\]\\([^)]*\\)");
  private static final Pattern LINK = Pattern.compile("\\[([^\\]]*)\\]\\([^)]*\\)");
  private static final Pattern HTML = Pattern.compile("(?s)<!--.*?-->|<[^>]+>");
  private static final Pattern MARKDOWN_NOISE = Pattern.compile("(?m)^\\s{0,3}(#{1,6}|>|[-*+]\\s+\\[[ xX]\\]|[-*+]|\\d+[.)])\\s*");
  private static final Pattern MENTION = Pattern.compile("(^|\\s)@[\\w-]+");
  private static final Pattern ISSUE_REF = Pattern.compile("(^|\\s)[\\w./-]*#\\d+\\b");
  private static final Pattern EMPHASIS = Pattern.compile("[*_`~]{1,3}");
  /** An opened fence with no closing one: everything after it is code. */
  private static final Pattern OPEN_FENCE = Pattern.compile("(?s)```.*$");
  private static final Pattern INLINE_CODE = Pattern.compile("`[^`\\n]*`");
  /** Markdown indented code (four spaces or a tab). */
  private static final Pattern INDENTED_CODE = Pattern.compile("(?m)^(?: {4,}+|\\t).*+$");
  private static final Pattern URL = Pattern.compile("https?://\\S+");
  /**
   * A path or an org/repo name is a slash-joined run of words ({@link #slashTokenEnd}); dropped when it has a file
   * extension, a dir like src/ or a - _ . in it.
   */
  /** Files and Java/JS names: Foo.java, com.etendoerp.go.Foo, run(), doThing(x); the scans are in {@link SupportTechnicalTokens}. */
  private static final Pattern CALL = Pattern.compile("\\b\\w+\\([^)\\n]{0,40}\\)");
  private static final Pattern EMPTY_PARENS = Pattern.compile("\\(\\s*\\)");
  /** Below this many characters what is left says nothing: the cleaned title alone is used. */
  static final int MIN_DESCRIPTION = 25;

  /**
   * An issue, pull request or draft body as a short plain description: no code (fenced, inline or indented),
   * images, links, HTML, markdown marks, {@code @mentions} (people), issue references, emails, ticket keys,
   * file paths, org/repo names or technical identifiers (Foo.java, FooBar(), snake_case), in one line of at
   * most {@code limit} characters. Empty when what is left is too short to mean anything (the caller then
   * falls back to the cleaned title alone).
   */
  static String describe(String body, int limit) {
    if (body == null || body.isBlank()) {
      return "";
    }
    String t = FENCED_CODE.matcher(body).replaceAll(" ");
    t = OPEN_FENCE.matcher(t).replaceAll(" ");
    t = INDENTED_CODE.matcher(t).replaceAll(" ");
    t = INLINE_CODE.matcher(t).replaceAll(" ");
    t = IMAGE.matcher(t).replaceAll(" ");
    t = LINK.matcher(t).replaceAll("$1");
    t = URL.matcher(t).replaceAll(" ");
    t = HTML.matcher(t).replaceAll(" ");
    t = SupportTechnicalTokens.dropPaths(t);
    t = SupportTechnicalTokens.dropFileNames(t);
    t = SupportTechnicalTokens.dropPackageNames(t);
    t = CALL.matcher(t).replaceAll(" ");
    t = SupportGithubInsights.stripTechTokens(t);
    t = EMPTY_PARENS.matcher(t).replaceAll(" ");
    t = MARKDOWN_NOISE.matcher(t).replaceAll("");
    t = MENTION.matcher(t).replaceAll("$1");
    t = ISSUE_REF.matcher(t).replaceAll("$1");
    t = EMPHASIS.matcher(t).replaceAll("");
    String out = SupportGithubInsights.mask(t, limit);
    return out.length() < MIN_DESCRIPTION ? "" : out;
  }

  // --- open issues and pull requests of the organization ---

  /** A leading "Feature ETP-6665:" / "Bug:" / "Fix:" tag of a title, which means nothing to a customer: its word... */
  private static final Pattern TITLE_TAG_WORD = Pattern.compile(
      "(?i)^\\s*(?:feature|bug|fix|hotfix|chore|task|story|epic)");
  /** ...and what must follow the word: an optional ticket key, then the colon (or the key without it). */
  private static final Pattern TITLE_TAG_REST = Pattern.compile(
      "(?i)\\s*(?:[A-Z][A-Z0-9]{1,9}-\\d+\\s*:?|:)\\s*");

  /** An issue or pull request title in plain words: no tag, ticket key, technical name or link. */
  static String cleanWorkTitle(String title) {
    String t = title == null ? "" : title;
    Matcher word = TITLE_TAG_WORD.matcher(t);
    if (word.find()) {
      Matcher rest = TITLE_TAG_REST.matcher(t).region(word.end(), t.length());
      if (rest.lookingAt()) {
        t = t.substring(rest.end());
      }
    }
    return SupportGithubInsights.mask(SupportGithubInsights.cleanIssueTitle(t), SupportGithubInsights.MAX_TITLE);
  }

  /**
   * The open issues of the organization that match the topic's terms and, scored again with the same
   * matcher, really look related: {@code [{tipo:"issue", titulo, estado:"solicitud abierta", extracto?}]}.
   * Empty when GitHub is off or on any failure.
   */
  static JSONArray relatedIssues(SupportRoadmapMatcher.Topic topic, SupportDiagnosticsConfig config) {
    JSONArray out = new JSONArray();
    try {
      List<Object[]> ranked = searchOpenWork(topic, config, KIND_ISSUE, MAX_EXTRACT);
      for (int i = 0; i < ranked.size() && out.length() < MAX_ISSUES; i++) {
        JSONObject issue = new JSONObject().put("tipo", KIND_ISSUE).put(FIELD_TITULO, ranked.get(i)[1])
            .put(FIELD_ESTADO, ST_OPEN_REQUEST);
        if (!((String) ranked.get(i)[2]).isEmpty()) {
          issue.put("extracto", ranked.get(i)[2]);
        }
        out.put(issue);
      }
      return out;
    } catch (JSONException | RuntimeException e) {
      log.warn("[GITHUB] roadmap issues search failed: {}", e.toString());
      return new JSONArray();
    }
  }

  /**
   * The open pull requests of the organization that match the topic: a change for it is being worked on, so
   * each is an item {@code {tipo:"pr", titulo, estado:"en desarrollo", descripcion?}} with a short plain summary of
   * what it covers (its body, cleaned like a roadmap description). Never a number, link or repository.
   * Empty when GitHub is off or on any failure.
   */
  static JSONArray relatedPullRequests(SupportRoadmapMatcher.Topic topic, SupportDiagnosticsConfig config) {
    JSONArray out = new JSONArray();
    try {
      List<Object[]> ranked = searchOpenWork(topic, config, KIND_PULL_REQUEST, MAX_DESCRIPTION);
      for (int i = 0; i < ranked.size() && out.length() < MAX_PULL_REQUESTS; i++) {
        JSONObject pr = new JSONObject().put("tipo", KIND_PULL_REQUEST).put(FIELD_TITULO, ranked.get(i)[1])
            .put(FIELD_ESTADO, ST_DEVELOPMENT);
        if (!((String) ranked.get(i)[2]).isEmpty()) {
          pr.put("descripcion", ranked.get(i)[2]);
        }
        out.put(pr);
      }
      return out;
    } catch (JSONException | RuntimeException e) {
      log.warn("[GITHUB] roadmap pull requests search failed: {}", e.toString());
      return new JSONArray();
    }
  }

  /**
   * One GitHub issue search ({@code org:} owner, {@code is:open}, {@code is:issue} or {@code is:pr}) for the
   * topic's terms, each result scored again with the matcher; {@code [score, cleaned title, cleaned body]},
   * best first. Only the matcher's own terms go into the query, so no qualifier can get through.
   */
  private static List<Object[]> searchOpenWork(SupportRoadmapMatcher.Topic topic, SupportDiagnosticsConfig config,
      String type, int extractLimit) throws JSONException {
    List<Object[]> ranked = new ArrayList<>();
    if (!config.githubEnabled() || topic.searchTerms.isEmpty()) {
      return ranked;
    }
    String query = "org:" + config.roadmapOwner + " is:" + type + " is:open archived:false ("
        + String.join(" OR ", topic.searchTerms) + ")";
    String url = SupportGithubInsights.API_BASE + "/search/issues?per_page=20&q="
        + URLEncoder.encode(query, StandardCharsets.UTF_8);
    SupportDiagnostics.Reply reply = SupportDiagnostics.http.exec("GET", url, SupportGithubInsights.headers(config),
        null, SupportDiagnostics.HTTP_TIMEOUT);
    if (!reply.ok()) {
      log.warn("[GITHUB] roadmap {} search -> HTTP {}", type, reply.status);
      return ranked;
    }
    JSONArray found = new JSONObject(reply.body).optJSONArray(FIELD_ITEMS);
    for (int i = 0; found != null && i < found.length(); i++) {
      JSONObject it = found.optJSONObject(i);
      if (it == null) {
        continue;
      }
      String title = cleanWorkTitle(SupportGithubInsights.str(it, FIELD_TITLE));
      String extract = describe(SupportGithubInsights.str(it, "body"), extractLimit);
      SupportRoadmapMatcher.Score score = SupportRoadmapMatcher.score(topic, title, extract);
      if (!title.isEmpty() && score.isMatch()) {
        ranked.add(new Object[] { score.value, title, extract });
      }
    }
    ranked.sort(Comparator.comparingDouble((Object[] r) -> (Double) r[0]).reversed());
    return ranked;
  }

  // --- the lookup ---

  /**
   * Looks the topic up.
   *
   * @param topic the feature, in the model's own words
   * @param config the GitHub settings
   * @return {@code {status, items:[{tipo, titulo, estado, descripcion?, campos?:[{nombre, tipo, valor}]}],
   *     issues:[{tipo, titulo, estado, extracto?}]}}; {@code items} are the roadmap items ({@code tipo}
   *     "roadmap") plus the open pull requests of the organization ({@code tipo} "pr", always "en desarrollo");
   *     {@code issues} the open issues ({@code tipo} "issue"). {@code status} is found (roadmap items or open
   *     pull requests match), issues_only (only open issues match), not_found (the whole project was read and nothing matches) or unavailable (GitHub is
   *     off, failed, was too slow, or the project was only partly read and nothing matched). Never null.
   */
  static JSONObject lookup(String topic, SupportDiagnosticsConfig config) {
    try {
      if (!config.githubEnabled()) {
        return result(STATUS_UNAVAILABLE, new JSONArray(), new JSONArray());
      }
      SupportRoadmapMatcher.Topic parsed = SupportRoadmapMatcher.parse(topic == null ? "" : topic);
      if (parsed.units() == 0) {
        return result(STATUS_NOT_FOUND, new JSONArray(), new JSONArray());
      }
      long deadline = System.nanoTime() + budget.toNanos();
      Future<Fetch> project = SupportDiagnostics.submit(() -> fetchProject(config, deadline));
      Future<JSONArray> issues = SupportDiagnostics.submit(() -> relatedIssues(parsed, config));
      Future<JSONArray> pulls = SupportDiagnostics.submit(() -> relatedPullRequests(parsed, config));
      Fetch fetch = SupportDiagnostics.await(project, deadline, null, KIND_ROADMAP);
      JSONArray related = SupportDiagnostics.await(issues, deadline, new JSONArray(), "roadmap-issues");
      JSONArray inDevelopment = SupportDiagnostics.await(pulls, deadline, new JSONArray(), "roadmap-pulls");
      boolean projectFailed = fetch == null || fetch.failed;
      JSONArray items = projectFailed ? new JSONArray() : rank(parsed, fetch.items);
      // An open pull request for the feature means it is being developed, even when the project says nothing.
      for (int i = 0; i < inDevelopment.length(); i++) {
        items.put(inDevelopment.getJSONObject(i));
      }
      if (items.length() > 0) {
        return result(STATUS_FOUND, items, related);
      }
      if (projectFailed) {
        return result(STATUS_UNAVAILABLE, new JSONArray(), new JSONArray());
      }
      if (!fetch.complete) {
        return result(STATUS_UNAVAILABLE, items, related);
      }
      return result(related.length() > 0 ? STATUS_ISSUES_ONLY : STATUS_NOT_FOUND, items, related);
    } catch (JSONException | RuntimeException e) {
      log.warn("Roadmap lookup failed: {}", e.toString());
      try {
        return result(STATUS_UNAVAILABLE, new JSONArray(), new JSONArray());
      } catch (JSONException ex) {
        return new JSONObject();
      }
    }
  }

  /** The best {@link #MAX_ITEMS} items that match the topic, as JSON. */
  static JSONArray rank(SupportRoadmapMatcher.Topic topic, List<Item> items) throws JSONException {
    Map<Item, SupportRoadmapMatcher.Score> scores = new LinkedHashMap<>();
    for (Item item : items) {
      SupportRoadmapMatcher.Score score = SupportRoadmapMatcher.score(topic, item.title, item.description);
      if (score.isMatch()) {
        scores.put(item, score);
      }
    }
    List<Item> best = new ArrayList<>(scores.keySet());
    best.sort(Comparator.<Item>comparingDouble(i -> scores.get(i).value).reversed()
        .thenComparingInt(i -> i.title.length()));
    JSONArray out = new JSONArray();
    for (int i = 0; i < best.size() && i < MAX_ITEMS; i++) {
      out.put(toJson(best.get(i)));
    }
    return out;
  }

  private static JSONObject toJson(Item item) throws JSONException {
    JSONObject o = new JSONObject().put("tipo", KIND_ROADMAP).put(FIELD_TITULO, item.title).put(FIELD_ESTADO, item.status);
    if (!item.description.isEmpty()) {
      o.put("descripcion", item.description);
    }
    if (!item.fields.isEmpty()) {
      JSONArray fields = new JSONArray();
      for (Field f : item.fields) {
        fields.put(new JSONObject().put("nombre", f.name).put("tipo", f.type).put("valor", f.value));
      }
      o.put("campos", fields);
    }
    return o;
  }

  private static JSONObject result(String status, JSONArray items, JSONArray issues) throws JSONException {
    return new JSONObject().put("status", status).put(FIELD_ITEMS, items).put("issues", issues);
  }
}
