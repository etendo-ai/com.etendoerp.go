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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

/**
 * The read-only code lookup of the Copilot's {@code search_code} tool ({@code POST /sws/support/code-search},
 * Epic ETP-3504, 12-14; flag {@code support-code-search}). It lets the agent understand, INTERNALLY, how a
 * feature behaves, which currencies or values are allowed, or whether a behaviour is a bug. It never
 * shows anything to the customer: the prompt tells the agent to translate what it finds into plain product
 * language.
 *
 * <p>GitHub's code search ({@code GET /search/code}), restricted to the product organization
 * ({@code org:} of {@link SupportDiagnosticsConfig#roadmapOwner}), at most {@link #MAX_RESULTS} results, each
 * as {@code {repo, path, fragmento}}. The query is built here from plain words (letters, digits, underscore)
 * of the model's text, so no search qualifier ({@code repo:}, {@code org:}, {@code path:}...) can get through.
 * Same token as {@link SupportGithubInsights} ({@code ETGO_SUPPORT_GITHUB_TOKEN}); code search needs
 * {@code contents:read} on it, so a 401, 403 or 422 reads {@code unavailable} and logs a warning.
 *
 * <p>What never leaves: paths that look like secret stores ({@link #isSecretPath}), and in the fragments
 * anything that looks like a credential ({@link #maskSecrets}) or a link, email or ticket key
 * ({@link SupportGithubInsights#mask}). Never throws: every failure reads {@code unavailable}.
 */
final class SupportCodeSearch {

  private static final Logger log = LogManager.getLogger(SupportCodeSearch.class);

  static final String STATUS_FOUND = "found";
  static final String STATUS_NOT_FOUND = "not_found";
  static final String STATUS_UNAVAILABLE = "unavailable";

  static final int MAX_RESULTS = 5;
  static final int MAX_FRAGMENT = 300;
  static final int MAX_PATH = 200;
  static final int MAX_QUERY = 300;
  static final int MAX_WORDS = 8;
  static final String SECRET_MASK = "<secreto>";
  private static final String FIELD_ITEMS = "items";

  private static final List<String> SECRET_NAME_PARTS = List.of("secret", "credential");
  private static final List<String> SECRET_NAME_PREFIXES = List.of(".env", "id_rsa", "id_dsa");
  private static final List<String> SECRET_NAME_SUFFIXES = List.of(
      ".pem", ".key", ".p12", ".pfx", ".jks", ".keystore", ".crt", ".tfstate", ".tfvars");
  private static final Set<String> SECRET_NAMES = Set.of(".npmrc", ".netrc", ".ssh", ".aws", ".gnupg");

  /**
   * True for files that hold secrets or keys, or that sit anywhere under a directory that does (any segment of the
   * path): never sent. Checked segment by segment, case insensitive: {@code .env*}, {@code *.pem / .key / .p12 /
   * .pfx / .jks / .keystore / .crt / .tfstate / .tfvars}, any name with {@code secret} or {@code credential} in it,
   * {@code id_rsa* / id_dsa*}, {@code .npmrc .netrc .ssh .aws .gnupg}.
   *
   * @param path the path of a file in a repository
   * @return whether any segment of it looks like a secret store
   */
  static boolean isSecretPath(String path) {
    for (String segment : path.toLowerCase(Locale.ROOT).split("/", -1)) {
      if (isSecretName(segment)) {
        return true;
      }
    }
    return false;
  }

  private static boolean isSecretName(String name) {
    return SECRET_NAMES.contains(name) || startsWithAny(name, SECRET_NAME_PREFIXES)
        || endsWithAny(name, SECRET_NAME_SUFFIXES) || containsAny(name, SECRET_NAME_PARTS);
  }

  private static boolean startsWithAny(String text, List<String> prefixes) {
    for (String prefix : prefixes) {
      if (text.startsWith(prefix)) {
        return true;
      }
    }
    return false;
  }

  private static boolean endsWithAny(String text, List<String> suffixes) {
    for (String suffix : suffixes) {
      if (text.endsWith(suffix)) {
        return true;
      }
    }
    return false;
  }

  private static boolean containsAny(String text, List<String> parts) {
    for (String part : parts) {
      if (text.contains(part)) {
        return true;
      }
    }
    return false;
  }

  /** Words of the query: identifiers and plain words only. */
  private static final Pattern WORD = Pattern.compile("\\w{2,40}");

  /** Credential shapes that are recognisable on their own, wherever they appear. */
  private static final Pattern[] TOKEN_SHAPES = {
      Pattern.compile("-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?(-----END [A-Z ]*PRIVATE KEY-----|$)"),
      Pattern.compile("\\bgh[pousr]_[A-Za-z0-9]{20,}\\b"),
      Pattern.compile("\\bgithub_pat_\\w{20,}\\b"),
      Pattern.compile("\\b(AKIA|ASIA)[0-9A-Z]{16}\\b"),
      Pattern.compile("\\bsk-[A-Za-z0-9_-]{16,}\\b"),
      Pattern.compile("\\bxox[abprs]-[A-Za-z0-9-]{10,}\\b"),
      Pattern.compile("\\beyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{4,}\\b"),
      Pattern.compile("(?i)\\bbearer\\s+[a-z0-9._~+/=-]{12,}"),
      // Long opaque strings (keys, hashes, base64 blobs); an identifier of 40+ characters is rare enough to lose.
      Pattern.compile("\\b[A-Za-z0-9+/_=-]{40,}\\b"),
  };
  /**
   * {@code password = "x"}, {@code "apiKey": "x"}, {@code client_secret=x}: the value goes, the name stays. Split in
   * three small patterns (they share the tail: separator, optional quote, value) so that none of them is complex.
   */
  private static final String ASSIGNMENT_TAIL = "([\"']?\\s*[:=]\\s*[\"']?)[^\\s\"',;)}]+";
  private static final Pattern[] ASSIGNMENTS = {
      Pattern.compile("(?i)(pass(?:word|wd)?|pwd|secret|token|credential)" + ASSIGNMENT_TAIL),
      Pattern.compile("(?i)((?:api|access|private)[_-]?key)" + ASSIGNMENT_TAIL),
      Pattern.compile("(?i)(client[_-]?secret|authorization)" + ASSIGNMENT_TAIL),
  };

  private SupportCodeSearch() {
  }

  /**
   * Masks everything in {@code text} that looks like a credential: private key blocks, well-known token
   * shapes, long opaque strings and the value of {@code password / secret / token / api key ...} assignments.
   *
   * @param text a code fragment; may be null
   * @return the text with each credential replaced by {@link #SECRET_MASK}
   */
  static String maskSecrets(String text) {
    if (text == null) {
      return "";
    }
    String t = text;
    for (Pattern p : TOKEN_SHAPES) {
      t = p.matcher(t).replaceAll(SECRET_MASK);
    }
    return maskAssignments(t);
  }

  /**
   * Masks the value of every assignment: the leftmost one of the three patterns each time, so that what one of them
   * takes as a value is never looked into by another (the same result as one pattern with all the names).
   */
  private static String maskAssignments(String text) {
    Matcher[] matchers = new Matcher[ASSIGNMENTS.length];
    int[] nextStart = new int[ASSIGNMENTS.length];
    for (int i = 0; i < matchers.length; i++) {
      matchers[i] = ASSIGNMENTS[i].matcher(text);
      nextStart[i] = -1;
    }
    StringBuilder out = new StringBuilder(text.length());
    int copied = 0;
    int from = 0;
    while (true) {
      int best = leftmost(matchers, nextStart, from);
      if (best < 0) {
        return out.append(text, copied, text.length()).toString();
      }
      Matcher m = matchers[best];
      out.append(text, copied, m.start()).append(m.group(1)).append(m.group(2)).append(SECRET_MASK);
      copied = m.end();
      from = m.end();
    }
  }

  /**
   * The index of the matcher whose next match (from {@code from} on) starts first, or -1 when none has one. The start
   * of each matcher's current match is kept in {@code nextStart} and looked for again only once it is behind {@code from}.
   */
  private static int leftmost(Matcher[] matchers, int[] nextStart, int from) {
    int best = -1;
    for (int i = 0; i < matchers.length; i++) {
      if (nextStart[i] < from) {
        nextStart[i] = matchers[i].find(from) ? matchers[i].start() : Integer.MAX_VALUE;
      }
      if (nextStart[i] != Integer.MAX_VALUE && (best < 0 || nextStart[i] < nextStart[best])) {
        best = i;
      }
    }
    return best;
  }

  /** The plain words of the query, at most {@link #MAX_WORDS}, without duplicates. */
  static List<String> words(String query) {
    List<String> out = new ArrayList<>();
    if (query == null) {
      return out;
    }
    String bounded = query.length() > MAX_QUERY ? query.substring(0, MAX_QUERY) : query;
    Matcher m = WORD.matcher(bounded);
    while (m.find() && out.size() < MAX_WORDS) {
      String w = m.group();
      if (!out.contains(w)) {
        out.add(w);
      }
    }
    return out;
  }

  // --- seams and state (tests replace the clock and reset the state) ---

  /** Milliseconds, for the cache and the GitHub rate window. */
  static LongSupplier clock = System::currentTimeMillis;

  /** A search answered in the last {@link #CACHE_TTL_MS} is served again: code search is limited to 10 calls a minute. */
  static final long CACHE_TTL_MS = 10 * 60 * 1000L;
  static final int CACHE_MAX = 200;
  /** GitHub allows 10 code searches a minute per token; one is kept spare. */
  static final int GITHUB_PER_WINDOW = 9;
  static final long GITHUB_WINDOW_MS = 60_000L;
  /** After a 429 (or a 403 that says rate limit) no search is made for this long. */
  static final long BACKOFF_MS = 60_000L;
  /** Files asked from GitHub per search: far more than five, to re-rank them here. */
  static final int PER_PAGE = 100;
  /** A best candidate that holds this share of the terms is good enough: no further search. */
  static final double GOOD_COVERAGE = 0.7;

  private static final Map<String, Object[]> CACHE = new LinkedHashMap<>(16, 0.75f, true) {
    @Override
    protected boolean removeEldestEntry(Map.Entry<String, Object[]> eldest) {
      return size() > CACHE_MAX;
    }
  };
  private static final Deque<Long> GITHUB_CALLS = new ArrayDeque<>();
  private static long blockedUntil;

  /** Empties the cache and the rate window (tests). */
  static synchronized void reset() {
    CACHE.clear();
    GITHUB_CALLS.clear();
    blockedUntil = 0;
  }

  /** Takes one GitHub call from the window; false when it is spent or GitHub asked us to wait. */
  private static synchronized boolean acquire() {
    long now = clock.getAsLong();
    if (now < blockedUntil) {
      return false;
    }
    while (!GITHUB_CALLS.isEmpty() && now - GITHUB_CALLS.peekFirst() >= GITHUB_WINDOW_MS) {
      GITHUB_CALLS.pollFirst();
    }
    if (GITHUB_CALLS.size() >= GITHUB_PER_WINDOW) {
      return false;
    }
    GITHUB_CALLS.addLast(now);
    return true;
  }

  private static synchronized void backOff() {
    blockedUntil = clock.getAsLong() + BACKOFF_MS;
  }

  private static synchronized JSONObject cached(String key) {
    Object[] hit = CACHE.get(key);
    if (hit == null) {
      return null;
    }
    if (clock.getAsLong() - (Long) hit[0] > CACHE_TTL_MS) {
      CACHE.remove(key);
      return null;
    }
    try {
      return new JSONObject(hit[1].toString());
    } catch (JSONException e) {
      return null;
    }
  }

  private static synchronized void remember(String key, JSONObject value) {
    CACHE.put(key, new Object[] { clock.getAsLong(), value.toString() });
  }

  /**
   * Searches the code of the organization with the old free-text query.
   *
   * @param query what to look for, in plain words (identifiers, values, terms)
   * @param config the GitHub settings
   * @return see {@link #search(List, String, String, SupportDiagnosticsConfig)}
   */
  static JSONObject search(String query, SupportDiagnosticsConfig config) {
    return search(null, null, query, config);
  }

  /**
   * Searches the code of the organization: up to three GitHub searches (all the terms; then the heaviest three;
   * then the heaviest two), stopped as soon as the best file holds most of the terms, their files merged and
   * re-ranked here ({@link SupportCodeRanker}); the best {@link #MAX_RESULTS} come back, each with a short
   * fragment around its best match. Results are cached for ten minutes; the GitHub calls are held to the
   * token's rate limit, and on a rate limit what was gathered so far is returned.
   *
   * @param terms two to four technical terms (English; Spanish product words are folded), may be null
   * @param area a hint of the area ({@code invoice, payment, bank, product, tax, accounting}), may be null
   * @param query the old free-text query, may be null (used when there are no terms, or added to them)
   * @param config the GitHub settings
   * @return {@code {status, results:[{repo, path, fragmento}]}}; {@code status} is found, not_found (nothing
   *     matches, or there is no usable word) or unavailable (GitHub is off, refused the token (401 / 403 /
   *     422), is rate limited with nothing gathered, or failed). Never null.
   */
  static JSONObject search(List<String> terms, String area, String query, SupportDiagnosticsConfig config) {
    try {
      if (!config.githubEnabled()) {
        return result(STATUS_UNAVAILABLE, new JSONArray());
      }
      List<SupportCodeTerms.Term> parsed = SupportCodeTerms.parse(terms, query);
      if (parsed.isEmpty()) {
        return result(STATUS_NOT_FOUND, new JSONArray());
      }
      String key = cacheKey(parsed, area);
      JSONObject hit = cached(key);
      if (hit != null) {
        return hit;
      }
      List<SupportCodeRanker.Candidate> ranked = gather(parsed, area, config);
      if (ranked == null) {
        return result(STATUS_UNAVAILABLE, new JSONArray());
      }
      JSONObject out = result(ranked.isEmpty() ? STATUS_NOT_FOUND : STATUS_FOUND, present(ranked, parsed));
      remember(key, out);
      return out;
    } catch (JSONException | RuntimeException e) {
      log.warn("[GITHUB] code search failed: {}", e.toString());
      try {
        return result(STATUS_UNAVAILABLE, new JSONArray());
      } catch (JSONException ex) {
        return new JSONObject();
      }
    }
  }

  /**
   * Runs the planned GitHub searches and returns the files gathered so far, ranked; null when nothing could be
   * gathered because GitHub is off limits (rate window spent, backing off, or the first answer was a refusal).
   */
  private static List<SupportCodeRanker.Candidate> gather(List<SupportCodeTerms.Term> parsed, String area,
      SupportDiagnosticsConfig config) throws JSONException {
    List<SupportCodeRanker.Candidate> gathered = new ArrayList<>();
    List<SupportCodeRanker.Candidate> ranked = new ArrayList<>();
    int searches = 0;
    for (String q : plan(parsed)) {
      if (searches > 1 && !ranked.isEmpty() && SupportCodeRanker.coverage(ranked.get(0), parsed) >= GOOD_COVERAGE) {
        break;
      }
      if (!acquire()) {
        return unlessUnavailable(searches == 0, ranked);
      }
      searches++;
      SupportDiagnostics.Reply reply = githubSearch(q, config);
      if (!reply.ok()) {
        onRefused(reply);
        return unlessUnavailable(gathered.isEmpty(), ranked);
      }
      collect(new JSONObject(reply.body).optJSONArray(FIELD_ITEMS), gathered);
      ranked = SupportCodeRanker.rank(gathered, parsed, area);
    }
    return ranked;
  }

  /** The value, or null when GitHub is unavailable (nothing could be gathered). */
  private static List<SupportCodeRanker.Candidate> unlessUnavailable(boolean unavailable,
      List<SupportCodeRanker.Candidate> ranked) {
    return unavailable ? null : ranked;
  }

  /** GitHub refused or failed: logs it, and holds off further searches when it is a rate limit. */
  private static void onRefused(SupportDiagnostics.Reply reply) {
    warnRefused(reply.status);
    if (reply.status == 429 || reply.status == 403 && reply.body.toLowerCase(Locale.ROOT).contains("rate limit")) {
      backOff();
    }
  }

  private static String cacheKey(List<SupportCodeTerms.Term> terms, String area) {
    List<String> names = new ArrayList<>();
    for (SupportCodeTerms.Term t : terms) {
      names.add(t.primary);
    }
    Collections.sort(names);
    return (area == null ? "" : area.toLowerCase(Locale.ROOT)) + "|" + String.join(" ", names);
  }

  /** The GitHub queries, in order: every term, the heaviest three, the heaviest two (each only when it differs). */
  static List<String> plan(List<SupportCodeTerms.Term> terms) {
    List<String> all = new ArrayList<>();
    for (SupportCodeTerms.Term t : terms) {
      all.add(t.primary);
    }
    List<String> out = new ArrayList<>();
    out.add(String.join(" ", all));
    for (int n = 3; n >= 2; n--) {
      if (all.size() > n) {
        String q = String.join(" ", SupportCodeTerms.heaviest(terms, n));
        if (!out.contains(q)) {
          out.add(q);
        }
      }
    }
    return out;
  }

  private static SupportDiagnostics.Reply githubSearch(String words, SupportDiagnosticsConfig config) {
    String q = words + " org:" + config.roadmapOwner;
    String url = SupportGithubInsights.API_BASE + "/search/code?per_page=" + PER_PAGE + "&q="
        + URLEncoder.encode(q, StandardCharsets.UTF_8);
    Map<String, String> headers = SupportGithubInsights.headers(config);
    // The text-match media type adds the matching fragments of each file.
    headers.put("Accept", "application/vnd.github.text-match+json");
    return SupportDiagnostics.http.exec("GET", url, headers, null, SupportDiagnostics.HTTP_TIMEOUT);
  }

  /** The files of one GitHub answer, without secret paths, appended in GitHub's order. */
  private static void collect(JSONArray items, List<SupportCodeRanker.Candidate> into) {
    for (int i = 0; items != null && i < items.length(); i++) {
      SupportCodeRanker.Candidate candidate = candidate(items.optJSONObject(i), into.size());
      if (candidate != null) {
        into.add(candidate);
      }
    }
  }

  /** One file of a GitHub answer, or null when it is not an object, has no path or sits on a secret path. */
  private static SupportCodeRanker.Candidate candidate(JSONObject item, int order) {
    if (item == null) {
      return null;
    }
    String path = SupportGithubInsights.str(item, "path");
    if (path.isEmpty() || isSecretPath(path)) {
      return null;
    }
    JSONObject repository = item.optJSONObject("repository");
    String repo = repository == null ? "" : SupportGithubInsights.str(repository, "full_name");
    List<String> fragments = new ArrayList<>();
    JSONArray matches = item.optJSONArray("text_matches");
    for (int j = 0; matches != null && j < matches.length(); j++) {
      JSONObject m = matches.optJSONObject(j);
      String raw = m == null ? "" : SupportGithubInsights.str(m, "fragment");
      if (!raw.isBlank()) {
        // Masked BEFORE any cut, so a credential is never left half visible.
        fragments.add(maskSecrets(raw));
      }
    }
    return new SupportCodeRanker.Candidate(repo, path, fragments, order);
  }

  /** The best {@link #MAX_RESULTS} candidates as {@code [{repo, path, fragmento}]}, fragments masked. */
  private static JSONArray present(List<SupportCodeRanker.Candidate> ranked, List<SupportCodeTerms.Term> terms)
      throws JSONException {
    JSONArray out = new JSONArray();
    for (int i = 0; i < ranked.size() && out.length() < MAX_RESULTS; i++) {
      SupportCodeRanker.Candidate c = ranked.get(i);
      JSONObject entry = new JSONObject()
          .put("repo", c.repo)
          .put("path", c.path.length() > MAX_PATH ? c.path.substring(0, MAX_PATH) : c.path);
      String fragment = SupportGithubInsights.mask(
          SupportCodeRanker.bestFragment(c, terms, MAX_FRAGMENT + 80), MAX_FRAGMENT);
      if (!fragment.isEmpty()) {
        entry.put("fragmento", fragment);
      }
      out.put(entry);
    }
    return out;
  }

  private static void warnRefused(int status) {
    if (status == 401 || status == 403 || status == 422) {
      log.warn("[GITHUB] code search -> HTTP {}: the token ({}) may lack contents:read, or the search was refused",
          status, SupportDiagnosticsConfig.ENV_GITHUB_TOKEN);
    } else {
      log.warn("[GITHUB] code search -> HTTP {}", status);
    }
  }

  private static JSONObject result(String status, JSONArray results) throws JSONException {
    return new JSONObject().put("status", status).put("results", results);
  }
}
