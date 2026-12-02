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

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

/**
 * The team's known-errors catalogue (port of ValerIA's {@code agent/known_errors.py}). A table
 * ({@code known-errors.json}, next to this class) relates the error message the user saw (the one
 * that arrives in the app context) to an explanation in user language, what the user can do
 * meanwhile and, when the team is fixing it, its ticket (which never leaves the core).
 *
 * <p>Entry fields: {@code id} (required, short and unique), {@code match} (required, a regular
 * expression, case-insensitive, against the message), {@code explicacion} (required), {@code que_hacer},
 * {@code path} (a regular expression against the request path), {@code ticket}, {@code activo}
 * ({@code false} switches an entry off). A malformed entry is dropped with a warning: it never breaks
 * the diagnostics.
 */
final class SupportKnownErrors {

  private static final Logger log = LogManager.getLogger(SupportKnownErrors.class);

  static final String RESOURCE = "known-errors.json";
  static final int MAX_ENTRIES = 3;
  /** Case-insensitive, accents included. */
  private static final int FLAGS = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;

  /** The table the diagnostics read; swappable so a test never depends on the shipped (empty) one. */
  static final AtomicReference<List<Entry>> entries = new AtomicReference<>(loadResource());

  private SupportKnownErrors() {
  }

  /** One validated entry. */
  static final class Entry {
    final String id;
    final String explicacion;
    final String queHacer;
    final boolean tracked;
    final Pattern match;
    final Pattern path;

    Entry(String id, String explicacion, String queHacer, boolean tracked, Pattern match, Pattern path) {
      this.id = id;
      this.explicacion = explicacion;
      this.queHacer = queHacer;
      this.tracked = tracked;
      this.match = match;
      this.path = path;
    }
  }

  static List<Entry> loadResource() {
    try (InputStream in = SupportKnownErrors.class.getResourceAsStream(RESOURCE)) {
      if (in == null) {
        return List.of();
      }
      return load(new String(in.readAllBytes(), StandardCharsets.UTF_8));
    } catch (Exception e) {
      log.warn("[KNOWN_ERRORS] could not read {}: {} - no known errors", RESOURCE, e.toString());
      return List.of();
    }
  }

  /** Reads and validates a table; a broken one is an empty table (with a warning). */
  static List<Entry> load(String json) {
    JSONArray raw;
    try {
      raw = new JSONObject(json).optJSONArray("errors");
    } catch (JSONException e) {
      log.warn("[KNOWN_ERRORS] the table is not valid JSON: {} - no known errors", e.getMessage());
      return List.of();
    }
    if (raw == null) {
      log.warn("[KNOWN_ERRORS] the table has no 'errors' list - no known errors");
      return List.of();
    }
    List<Entry> out = new ArrayList<>();
    Set<String> seen = new HashSet<>();
    for (int i = 0; i < raw.length(); i++) {
      Entry entry = parse(raw.optJSONObject(i), seen);
      if (entry != null) {
        seen.add(entry.id);
        out.add(entry);
      }
    }
    return out;
  }

  private static Entry parse(JSONObject raw, Set<String> seen) {
    if (raw == null) {
      return null;
    }
    String id = text(raw, "id");
    String match = text(raw, "match");
    String explicacion = text(raw, "explicacion");
    if (id.isEmpty() || match.isEmpty() || explicacion.isEmpty()) {
      log.warn("[KNOWN_ERRORS] entry without id, match or explicacion - dropped");
      return null;
    }
    if (seen.contains(id)) {
      log.warn("[KNOWN_ERRORS] repeated id {} - only the first one is used", id);
      return null;
    }
    if (raw.has("activo") && !raw.optBoolean("activo", true)) {
      return null;
    }
    Pattern rx = compile(match, id, "match");
    String pathText = text(raw, "path");
    Pattern pathRx = pathText.isEmpty() ? null : compile(pathText, id, "path");
    if (rx == null || (!pathText.isEmpty() && pathRx == null)) {
      return null;
    }
    return new Entry(id, explicacion, text(raw, "que_hacer"), !text(raw, "ticket").isEmpty(), rx, pathRx);
  }

  private static String text(JSONObject raw, String field) {
    Object value = raw.opt(field);
    return value instanceof String ? ((String) value).trim() : "";
  }

  private static Pattern compile(String regex, String id, String field) {
    try {
      return Pattern.compile(regex, FLAGS);
    } catch (PatternSyntaxException e) {
      log.warn("[KNOWN_ERRORS] {}: {} is not a valid expression ({}) - entry dropped", id, field,
          e.getDescription());
      return null;
    }
  }

  /** The entries that match the context's errors, most recent error first, without repeats. */
  static List<Entry> find(JSONObject context) {
    return find(context, entries.get());
  }

  static List<Entry> find(JSONObject context, List<Entry> table) {
    List<Entry> found = new ArrayList<>();
    JSONArray errors = context == null ? null : context.optJSONArray("errors");
    if (errors == null || table.isEmpty()) {
      return found;
    }
    Set<String> seen = new HashSet<>();
    for (int i = errors.length() - 1; i >= 0; i--) {
      JSONObject err = errors.optJSONObject(i);
      String message = err == null ? "" : err.optString("message", "");
      if (message.isEmpty()) {
        continue;
      }
      String path = err.optString("path", "");
      for (Entry entry : table) {
        if (!seen.contains(entry.id) && matches(entry, message, path)) {
          seen.add(entry.id);
          found.add(entry);
        }
      }
    }
    return found;
  }

  private static boolean matches(Entry entry, String message, String path) {
    return entry.match.matcher(message).find() && (entry.path == null || entry.path.matcher(path).find());
  }

  /**
   * What leaves the core: {@code {explicacion, queHacer?}} of at most {@link #MAX_ENTRIES} entries.
   * The id and the ticket never do; a tracked entry says only that the team is fixing it.
   */
  static JSONArray render(List<Entry> found) {
    JSONArray out = new JSONArray();
    try {
      for (Entry entry : found.subList(0, Math.min(found.size(), MAX_ENTRIES))) {
        JSONObject o = new JSONObject();
        String explanation = entry.explicacion;
        if (entry.tracked) {
          explanation += " El equipo ya lo conoce y lo está arreglando.";
        }
        o.put("explicacion", explanation);
        if (!entry.queHacer.isEmpty()) {
          o.put("queHacer", entry.queHacer);
        }
        out.put(o);
      }
    } catch (JSONException e) {
      // Cannot happen with string keys and values.
    }
    return out;
  }
}
