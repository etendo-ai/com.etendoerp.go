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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
 * <p>What never leaves: paths that look like secret stores ({@link #SECRET_PATH}), and in the fragments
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

  /** Files that hold secrets or keys, or sit anywhere under a directory that does (any segment of the path): never sent. */
  static final Pattern SECRET_PATH = Pattern.compile(
      "(?i)(^|/)(\\.env[^/]*|[^/]*\\.(pem|key|p12|pfx|jks|keystore|crt)|[^/]*secrets?[^/]*|[^/]*credentials?[^/]*"
          + "|id_[rd]sa[^/]*|[^/]*\\.tfstate|[^/]*\\.tfvars|\\.npmrc|\\.netrc|\\.ssh|\\.aws|\\.gnupg)(/|$)");

  /** Words of the query: identifiers and plain words only. */
  private static final Pattern WORD = Pattern.compile("[A-Za-z0-9_]{2,40}");

  /** Credential shapes that are recognisable on their own, wherever they appear. */
  private static final Pattern[] TOKEN_SHAPES = {
      Pattern.compile("-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?(-----END [A-Z ]*PRIVATE KEY-----|$)"),
      Pattern.compile("\\bgh[pousr]_[A-Za-z0-9]{20,}\\b"),
      Pattern.compile("\\bgithub_pat_[A-Za-z0-9_]{20,}\\b"),
      Pattern.compile("\\b(AKIA|ASIA)[0-9A-Z]{16}\\b"),
      Pattern.compile("\\bsk-[A-Za-z0-9_-]{16,}\\b"),
      Pattern.compile("\\bxox[abprs]-[A-Za-z0-9-]{10,}\\b"),
      Pattern.compile("\\beyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{4,}\\b"),
      Pattern.compile("(?i)\\bbearer\\s+[A-Za-z0-9._~+/=-]{12,}"),
      // Long opaque strings (keys, hashes, base64 blobs); an identifier of 40+ characters is rare enough to lose.
      Pattern.compile("\\b[A-Za-z0-9+/_=-]{40,}\\b"),
  };
  /** {@code password = "x"}, {@code "apiKey": "x"}, {@code client_secret=x}: the value goes, the name stays. */
  private static final Pattern ASSIGNMENT = Pattern.compile(
      "(?i)(pass(?:word|wd)?|pwd|secret|token|api[_-]?key|access[_-]?key|private[_-]?key|client[_-]?secret|"
          + "authorization|credential)([\"']?\\s*[:=]\\s*)([\"']?)[^\\s\"',;)}]+");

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
    Matcher m = ASSIGNMENT.matcher(t);
    StringBuffer out = new StringBuffer();
    while (m.find()) {
      m.appendReplacement(out, Matcher.quoteReplacement(m.group(1) + m.group(2) + m.group(3) + SECRET_MASK));
    }
    m.appendTail(out);
    return out.toString();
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

  /**
   * Searches the code of the organization.
   *
   * @param query what to look for, in plain words (identifiers, values, terms)
   * @param config the GitHub settings
   * @return {@code {status, results:[{repo, path, fragmento}]}}; {@code status} is found, not_found (nothing
   *     matches, or the query has no usable word) or unavailable (GitHub is off, refused the token
   *     (401 / 403 / 422) or failed). Never null.
   */
  static JSONObject search(String query, SupportDiagnosticsConfig config) {
    try {
      if (!config.githubEnabled()) {
        return result(STATUS_UNAVAILABLE, new JSONArray());
      }
      List<String> words = words(query);
      if (words.isEmpty()) {
        return result(STATUS_NOT_FOUND, new JSONArray());
      }
      String q = String.join(" ", words) + " org:" + config.roadmapOwner;
      String url = SupportGithubInsights.API_BASE + "/search/code?per_page=" + MAX_RESULTS + "&q="
          + URLEncoder.encode(q, StandardCharsets.UTF_8);
      Map<String, String> headers = SupportGithubInsights.headers(config);
      // The text-match media type adds the matching fragments of each file.
      headers.put("Accept", "application/vnd.github.text-match+json");
      SupportDiagnostics.Reply reply = SupportDiagnostics.http.exec("GET", url, headers, null,
          SupportDiagnostics.HTTP_TIMEOUT);
      if (!reply.ok()) {
        warnRefused(reply.status);
        return result(STATUS_UNAVAILABLE, new JSONArray());
      }
      JSONArray results = trim(new JSONObject(reply.body).optJSONArray(FIELD_ITEMS));
      return result(results.length() > 0 ? STATUS_FOUND : STATUS_NOT_FOUND, results);
    } catch (JSONException | RuntimeException e) {
      log.warn("[GITHUB] code search failed: {}", e.toString());
      try {
        return result(STATUS_UNAVAILABLE, new JSONArray());
      } catch (JSONException ex) {
        return new JSONObject();
      }
    }
  }

  private static void warnRefused(int status) {
    if (status == 401 || status == 403 || status == 422) {
      log.warn("[GITHUB] code search -> HTTP {}: the token ({}) may lack contents:read, or the search was refused",
          status, SupportDiagnosticsConfig.ENV_GITHUB_TOKEN);
    } else {
      log.warn("[GITHUB] code search -> HTTP {}", status);
    }
  }

  /** The files of GitHub's answer as {@code [{repo, path, fragmento}]}: no secret paths, masked fragments. */
  static JSONArray trim(JSONArray items) throws JSONException {
    JSONArray out = new JSONArray();
    for (int i = 0; items != null && i < items.length() && out.length() < MAX_RESULTS; i++) {
      JSONObject it = items.optJSONObject(i);
      if (it == null) {
        continue;
      }
      String path = SupportGithubInsights.str(it, "path");
      if (path.isEmpty() || SECRET_PATH.matcher(path).find()) {
        continue;
      }
      JSONObject repository = it.optJSONObject("repository");
      String repo = repository == null ? "" : SupportGithubInsights.str(repository, "full_name");
      JSONObject entry = new JSONObject()
          .put("repo", repo)
          .put("path", path.length() > MAX_PATH ? path.substring(0, MAX_PATH) : path);
      String fragment = fragment(it.optJSONArray("text_matches"));
      if (!fragment.isEmpty()) {
        entry.put("fragmento", fragment);
      }
      out.put(entry);
    }
    return out;
  }

  /** The first non-empty fragment of the text matches, with credentials, links and emails masked, in one line. */
  private static String fragment(JSONArray matches) {
    for (int i = 0; matches != null && i < matches.length(); i++) {
      JSONObject m = matches.optJSONObject(i);
      String raw = m == null ? "" : SupportGithubInsights.str(m, "fragment");
      if (!raw.isBlank()) {
        return SupportGithubInsights.mask(maskSecrets(raw), MAX_FRAGMENT);
      }
    }
    return "";
  }

  private static JSONObject result(String status, JSONArray results) throws JSONException {
    return new JSONObject().put("status", status).put("results", results);
  }
}
