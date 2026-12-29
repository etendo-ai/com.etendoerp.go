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

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

/**
 * The server log of the user's failed calls, read from Datadog by request id (port of ValerIA's
 * {@code agent/backend_logs.py}, plan 11-05, decisions 11-12).
 *
 * <p>The app context carries, for each failed call, the random request id the front sent in
 * {@code X-Request-Id}. The core writes it on every log line of that request ({@code ... [rid=<id>]
 * LEVEL logger - message}) and the Datadog pipeline "etendo-go - etendo-core" extracts it as
 * {@code @etendo.request_id}.
 *
 * <p>Safety rules: the query is built here, never by the model (it has no Datadog tool); only request ids
 * that came in the app context are used, never one the user typed, and only ids shaped like the ones the
 * core accepts; a window of 15 minutes either side of the error; the answer is a short masked summary
 * (level, component, message, the pipeline's own classification), never the raw log, and the Copilot is told
 * never to show it; production logs only ({@code support.datadog.logs.environments}). Never throws:
 * any failure means "no server log".
 */
final class SupportBackendLogs {
  private static final String LEVEL_ERROR = "ERROR";


  private static final Logger log = LogManager.getLogger(SupportBackendLogs.class);

  /**
   * The exact shape the front generates ({@code crypto.randomUUID()}: a lower case v4 UUID). The core
   * accepts looser ids, but this one comes from the browser and goes into a Datadog query: anything
   * that is not an unguessable random id (a word, a pattern, somebody else's guessable id) is ignored.
   */
  private static final Pattern REQUEST_ID = Pattern.compile(
      "^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$");
  static final Duration WINDOW = Duration.ofMinutes(15);
  /** Oldest error looked up: older (or future) times are ignored, as the id is not the user's recent work. */
  static final Duration MAX_AGE = Duration.ofHours(6);
  /** Tolerated clock difference between the browser and the server for an error time "in the future". */
  private static final Duration MAX_SKEW = Duration.ofMinutes(5);
  /** How long the Datadog answer of one request id is reused (the Copilot asks again on every turn). */
  static final Duration CACHE_TTL = Duration.ofSeconds(60);
  private static final int CACHE_MAX = 200;
  static final int MAX_REQUEST_IDS = 3;  // newest errors first
  static final int MAX_EVENTS = 50;      // per request id
  static final int MAX_LINES = 6;        // per request id, after de-duplication
  static final int MAX_MSG = 300;

  /** Pipeline attribute {@code etendo.error_owner}: what it means for the user. */
  private static final Map<String, String> OWNER = new LinkedHashMap<>();

  static {
    OWNER.put("func", "datos o configuración de la cuenta del usuario");
    OWNER.put("infra", "entorno o infraestructura de Etendo");
    OWNER.put("platform", "fallo de la aplicación");
  }

  private static final Pattern[] MASK_PATTERNS = {
      Pattern.compile("\\b[0-9A-Fa-f]{32}\\b"),
      Pattern.compile("\\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\b"),
      Pattern.compile("[\\w.+-]+@[\\w-]+\\.[\\w.-]+", Pattern.UNICODE_CHARACTER_CLASS),
      Pattern.compile("\\b\\d{9,}\\b"),
      // Links never reach the answer (a log line could carry one the user did not write).
      Pattern.compile("(?i)\\b(?:https?|ftp)://\\S+"),
  };
  private static final String[] MASK_REPLACEMENTS = { "<id>", "<id>", "<email>", "<n>", "<enlace>" };
  /** SQL text tells nothing the user can act on and may carry other rows' values. */
  private static final Pattern SQL = Pattern.compile(
      "\\b(select|insert\\s+into|update\\s+\\w+\\s+set|delete\\s+from)\\b", Pattern.CASE_INSENSITIVE);

  private SupportBackendLogs() {
  }

  /** One summarized line of the server log. */
  static final class Line {
    final String level;
    final String component;
    final String message;
    final String known;
    final boolean fresh;
    final String owner;

    Line(String level, String component, String message, String known, boolean fresh, String owner) {
      this.level = level;
      this.component = component;
      this.message = message;
      this.known = known;
      this.fresh = fresh;
      this.owner = owner;
    }
  }

  /** What Datadog had for one request id. */
  static final class RequestLog {
    final boolean found;
    final List<Line> lines;

    RequestLog(boolean found, List<Line> lines) {
      this.found = found;
      this.lines = lines;
    }
  }

  /** A request id of the context and the time of its error (may be null). */
  static final class RequestRef {
    final String id;
    final String at;

    RequestRef(String id, String at) {
      this.id = id;
      this.at = at;
    }
  }

  /** Datadog is read only with both keys set, and only for the environments listed in the settings. */
  static boolean enabled(String environment, SupportDiagnosticsConfig config) {
    if (!config.datadogConfigured()) {
      return false;
    }
    String env = environment == null ? "" : environment;
    for (String allowed : (config.datadogLogsEnvironments == null ? "" : config.datadogLogsEnvironments)
        .split(",")) {
      if (!allowed.trim().isEmpty() && allowed.trim().equals(env)) {
        return true;
      }
    }
    return false;
  }

  /** Request ids of the context's errors, newest first, valid ones only, no repeats. */
  static List<RequestRef> requestIds(JSONObject context) {
    return requestIds(context, nowSource.get());
  }

  /**
   * Same with the clock given. Skips an id whose error time is known and older than {@link #MAX_AGE}
   * (or in the future): the lookup is for what just failed, not an archive of the logs.
   */
  static List<RequestRef> requestIds(JSONObject context, Instant now) {
    List<RequestRef> out = new ArrayList<>();
    JSONArray errors = context == null ? null : context.optJSONArray("errors");
    Set<String> seen = new HashSet<>();
    for (int i = errors == null ? -1 : errors.length() - 1; i >= 0 && out.size() < MAX_REQUEST_IDS; i--) {
      RequestRef ref = requestRef(errors.optJSONObject(i), seen, now);
      if (ref != null) {
        out.add(ref);
      }
    }
    return out;
  }

  /** The reference of one error, or null when its id is missing, invalid, repeated or too old. */
  private static RequestRef requestRef(JSONObject err, Set<String> seen, Instant now) {
    String rid = err == null ? "" : err.optString("request_id", "").trim();
    if (rid.isEmpty() || !REQUEST_ID.matcher(rid).matches() || !seen.add(rid)) {
      return null;
    }
    String at = err.optString("at", null);
    if (!recentEnough(at, now)) {
      log.info("[DD] request id skipped: error time outside the last {} hours", MAX_AGE.toHours());
      return null;
    }
    return new RequestRef(rid, at);
  }

  /** False only when {@code at} is a valid time older than {@link #MAX_AGE} or ahead of the clock. */
  static boolean recentEnough(String at, Instant now) {
    Instant when;
    try {
      when = at == null || at.isBlank() ? null : parseInstant(at.trim());
    } catch (DateTimeParseException e) {
      when = null;
    }
    return when == null || (!when.isBefore(now.minus(MAX_AGE)) && !when.isAfter(now.plus(MAX_SKEW)));
  }

  /** {@code [from, to]} around the error; with no usable time, the last half hour. */
  static Instant[] timeRange(String at, Instant now) {
    Instant when;
    try {
      when = at == null ? null : parseInstant(at.trim());
    } catch (DateTimeParseException e) {
      when = null;
    }
    if (when == null) {
      when = now.minus(WINDOW);
    }
    return new Instant[] { when.minus(WINDOW), when.plus(WINDOW) };
  }

  private static Instant parseInstant(String at) {
    try {
      return OffsetDateTime.parse(at).toInstant();
    } catch (DateTimeParseException e) {
      return LocalDateTime.parse(at).toInstant(ZoneOffset.UTC);  // no zone: UTC, as the front sends it
    }
  }

  static String mask(String text) {
    String t = text;
    Matcher sql = SQL.matcher(t);
    if (sql.find()) {
      t = t.substring(0, sql.start()).stripTrailing() + " … (consulta SQL omitida)";
    }
    for (int i = 0; i < MASK_PATTERNS.length; i++) {
      t = MASK_PATTERNS[i].matcher(t).replaceAll(MASK_REPLACEMENTS[i]);
    }
    t = t.trim();
    return t.length() <= MAX_MSG ? t : t.substring(0, MAX_MSG - 1) + "…";
  }

  /** Datadog events to de-duplicated WARN/ERROR lines (ERROR first), masked. */
  static List<Line> summarize(JSONArray events) {
    List<Line> lines = new ArrayList<>();
    Set<String> seen = new HashSet<>();
    for (int i = 0; events != null && i < events.length(); i++) {
      Line line = toLine(events.optJSONObject(i), seen);
      if (line != null) {
        lines.add(line);
      }
    }
    lines.sort(Comparator.comparingInt(l -> l.level.equals(LEVEL_ERROR) ? 0 : 1));  // stable: keeps time order
    return lines.size() > MAX_LINES ? new ArrayList<>(lines.subList(0, MAX_LINES)) : lines;
  }

  /** One event as a line, or null when it is not a WARN/ERROR or repeats one already {@code seen}. */
  private static Line toLine(JSONObject event, Set<String> seen) {
    JSONObject attrs = sub(event, FIELD_ATTRIBUTES);
    JSONObject inner = sub(attrs, FIELD_ATTRIBUTES);
    String level = firstNonEmpty(text(inner, "level"), text(attrs, "status")).toUpperCase(Locale.ROOT);
    if (!level.equals(LEVEL_ERROR) && !level.equals("WARN") && !level.equals("WARNING") && !level.equals("FATAL")) {
      return null;
    }
    JSONObject etendo = sub(inner, "etendo");
    String msg = firstNonEmpty(text(etendo, "msg"), text(attrs, "message"));
    String name = text(sub(inner, "logger"), "name");
    String component = name.substring(name.lastIndexOf('.') + 1);
    String msgKey = firstNonEmpty(text(etendo, "msg_key"), msg.length() > 60 ? msg.substring(0, 60) : msg);
    if (!seen.add(level + "|" + component + "|" + msgKey)) {
      return null;
    }
    String known = text(etendo, "error_known");
    String normalized = level.equals("FATAL") ? LEVEL_ERROR : level.replace("WARNING", "WARN");
    return new Line(normalized, component.length() > 80 ? component.substring(0, 80) : component,
        mask(msg), known.isEmpty() || known.equals("nuevo") ? null : mask(known), known.equals("nuevo"),
        OWNER.get(text(etendo, "error_owner")));
  }

  private static JSONObject sub(JSONObject o, String key) {
    JSONObject child = o == null ? null : o.optJSONObject(key);
    return child == null ? new JSONObject() : child;
  }

  private static String text(JSONObject o, String key) {
    Object v = o == null ? null : o.opt(key);
    return v instanceof String ? (String) v : "";
  }

  private static String firstNonEmpty(String a, String b) {
    return a.isEmpty() ? b : a;
  }

  private static final class Cached {
    final RequestLog value;
    final long expiresAtMs;

    Cached(RequestLog value, long expiresAtMs) {
      this.value = value;
      this.expiresAtMs = expiresAtMs;
    }
  }

  private static final String FIELD_ATTRIBUTES = "attributes";
  private static final Map<String, Cached> CACHE = new LinkedHashMap<>();
  /** The current time; swappable for tests (the 6 hour limit on the error time depends on it). */
  static java.util.function.Supplier<Instant> nowSource = Instant::now;
  /** Clock of the cache in milliseconds; swappable for tests. */
  static java.util.function.LongSupplier clockMs = System::currentTimeMillis;

  /** Forgets every cached answer (tests). */
  static void clearCache() {
    synchronized (CACHE) {
      CACHE.clear();
    }
  }

  private static RequestLog cached(String id) {
    synchronized (CACHE) {
      Cached c = CACHE.get(id);
      if (c == null) {
        return null;
      }
      if (c.expiresAtMs <= clockMs.getAsLong()) {
        CACHE.remove(id);
        return null;
      }
      return c.value;
    }
  }

  private static void remember(String id, RequestLog value) {
    synchronized (CACHE) {
      long now = clockMs.getAsLong();
      CACHE.values().removeIf(c -> c.expiresAtMs <= now);
      while (CACHE.size() >= CACHE_MAX) {
        CACHE.remove(CACHE.keySet().iterator().next());
      }
      CACHE.put(id, new Cached(value, now + CACHE_TTL.toMillis()));
    }
  }

  private static RequestLog search(RequestRef ref, SupportDiagnosticsConfig config) {
    RequestLog hit = cached(ref.id);
    if (hit != null) {
      return hit;
    }
    RequestLog fresh = searchDatadog(ref, config);
    if (fresh != null) {
      remember(ref.id, fresh);  // a failure is not remembered: the next turn tries again
    }
    return fresh;
  }

  private static RequestLog searchDatadog(RequestRef ref, SupportDiagnosticsConfig config) {
    try {
      Instant[] w = timeRange(ref.at, nowSource.get());
      // On the attribute the pipeline extracts, never full text: the id is one exact random value,
      // and a full text search would also match a word or fragment that is not an id. The log group in
      // the query pins it to the core of production.
      JSONObject body = new JSONObject()
          .put("filter", new JSONObject()
              .put("query", config.datadogLogsQuery + " @etendo.request_id:\"" + ref.id + "\"")
              .put("from", w[0].toString())
              .put("to", w[1].toString()))
          .put("page", new JSONObject().put("limit", MAX_EVENTS))
          .put("sort", "timestamp");
      Map<String, String> headers = new LinkedHashMap<>();
      headers.put("DD-API-KEY", config.datadogApiKey);
      headers.put("DD-APPLICATION-KEY", config.datadogAppKey);
      headers.put("Content-Type", "application/json");
      headers.put("Accept", "application/json");
      String base = config.datadogApiUrl.endsWith("/") ? config.datadogApiUrl.substring(0,
          config.datadogApiUrl.length() - 1) : config.datadogApiUrl;
      SupportDiagnostics.Reply reply = SupportDiagnostics.http.exec("POST", base + "/api/v2/logs/events/search",
          headers, body.toString(), SupportDiagnostics.HTTP_TIMEOUT);
      if (!reply.ok()) {
        log.warn("[DD] search -> HTTP {}", reply.status);
        return null;
      }
      JSONArray data = new JSONObject(reply.body).optJSONArray("data");
      return new RequestLog(data != null && data.length() > 0, summarize(data));
    } catch (JSONException | RuntimeException e) {
      log.warn("[DD] search failed: {}", e.toString());
      return null;
    }
  }

  /**
   * The summary text for the Copilot's instructions, or "" (disabled, nothing to look up, nothing worth
   * saying, or any failure). The searches of the request ids run in parallel.
   */
  static String summary(JSONObject context, String environment, SupportDiagnosticsConfig config) {
    List<RequestRef> ids = requestIds(context);
    if (ids.isEmpty() || !enabled(environment, config)) {
      return "";
    }
    long deadline = System.nanoTime() + SupportDiagnostics.HTTP_TIMEOUT.toNanos();
    List<Future<RequestLog>> parts = new ArrayList<>();
    for (RequestRef ref : ids) {
      parts.add(SupportDiagnostics.submit(() -> search(ref, config)));
    }
    List<RequestLog> results = new ArrayList<>();
    for (Future<RequestLog> part : parts) {
      RequestLog r = SupportDiagnostics.await(part, deadline, null, "datadog");
      if (r != null) {
        results.add(r);
      }
    }
    return render(results);
  }

  private static void appendLine(StringBuilder b, Line ln) {
    List<String> extra = new ArrayList<>();
    if (ln.known != null) {
      extra.add("error ya conocido por el equipo (" + ln.known + ")");
    } else if (ln.fresh) {
      extra.add("error no clasificado todavía");
    }
    if (ln.owner != null) {
      extra.add("origen probable: " + ln.owner);
    }
    b.append("\n  - ").append(ln.level).append(" en ").append(ln.component.isEmpty() ? "?" : ln.component)
        .append(": «").append(ln.message).append('»')
        .append(extra.isEmpty() ? "" : " [" + String.join("; ", extra) + "]");
  }

  /** The text for the Copilot; empty when there is nothing worth saying. No request id in it. */
  static String render(List<RequestLog> results) {
    List<String> blocks = new ArrayList<>();
    int n = 0;
    for (RequestLog res : results) {
      if (!res.found) {
        continue;
      }
      n++;
      StringBuilder b = new StringBuilder("- Petición ").append(n).append(':');
      if (res.lines.isEmpty()) {
        b.append(" el servidor no registró errores ni avisos.");
      }
      for (Line ln : res.lines) {
        appendLine(b, ln);
      }
      blocks.add(b.toString());
    }
    return String.join("\n", blocks);
  }
}
