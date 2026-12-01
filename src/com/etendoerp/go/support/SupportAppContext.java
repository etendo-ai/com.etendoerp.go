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

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.access.Role;

import com.etendoerp.go.payment.TenantPlanService;

/**
 * App context for ValerIA ("capa 1"): what the app knows about the user at the moment they write
 * to support — current screen, open record, last actions, recent failed calls — plus a few
 * server-side account facts the browser can't be trusted to report (plan, role, environment).
 *
 * <p>Delivered to the ADK as a text block prepended to the user's message, right AFTER the
 * existing VALERIA_* markers and right BEFORE the user's text:
 * <pre>
 * [[VALERIA_CONTEXT]]
 * {"screen":"...","record":{...},"actions":[...],"errors":[...],"account":{...},"findings":[...]}
 * [[/VALERIA_CONTEXT]]
 * user text
 * </pre>
 * Not via stateDelta, for the same reason as the markers: a stateDelta sent with POST /run is not
 * visible to that same turn's callbacks in this ADK version. The agent strips the block before
 * any model sees the message ({@code agent/app_context.py} in support-agent-go-adk) and re-validates
 * it with the same field whitelist and limits as here.
 *
 * <p>Rules: names, never values (the front sends field/action NAMES and server error messages,
 * never record contents); closed field whitelist; every string trimmed; hard size cap. The user's
 * own text is scrubbed of the block delimiters so nobody can type a fake context into the chat.
 */
final class SupportAppContext {

  private static final Logger log = LogManager.getLogger(SupportAppContext.class);

  static final String START = "[[VALERIA_CONTEXT]]";
  static final String END = "[[/VALERIA_CONTEXT]]";
  static final String FIELD_CONTEXT = "context";

  static final int MAX_STR = 300;
  static final int MAX_ERROR_MSG = 500;
  static final int MAX_ACTIONS = 20;
  static final int MAX_ERRORS = 5;
  /** Unified Copilot (11-26): facts the Copilot read with the user's session before asking support. */
  static final int MAX_FINDINGS = 10;
  static final int MAX_FINDING = 200;
  /** Hard cap on the serialized block; past it, actions and then errors are dropped oldest-first. */
  static final int MAX_JSON_CHARS = 6000;

  private static final Pattern CONTROL_CHARS = Pattern.compile("[\\x00-\\x08\\x0b-\\x1f\\x7f]");
  private static final String[] RECORD_FIELDS = { "type", "identifier", "status" };
  private static final String[] ERROR_STR_FIELDS = { "message", "method", "path", "at", "request_id",
      "screen" };

  private SupportAppContext() {
  }

  /** Server-side account facts, resolved by {@link #resolveAccount}. All may be null. */
  static final class Account {
    final String plan;
    final String role;
    final String environment;
    final String language;

    Account(String plan, String role, String environment, String language) {
      this.plan = plan;
      this.role = role;
      this.environment = environment;
      this.language = language;
    }
  }

  /**
   * Resolves the account facts for the block. Never throws: any piece that fails is left out —
   * support must keep working even if, say, the plan lookup breaks.
   */
  static Account resolveAccount(String clientId, String roleId, String environment, String locale) {
    String plan = null;
    try {
      plan = new TenantPlanService().resolvePlan(clientId);
    } catch (RuntimeException e) {
      log.debug("Support context: plan lookup failed for client {}", clientId, e);
    }
    return new Account(plan, roleName(roleId), environment, locale);
  }

  private static String roleName(String roleId) {
    if (roleId == null) {
      return null;
    }
    boolean adminMode = false;
    try {
      OBContext.setAdminMode(true);
      adminMode = true;
      Role r = OBDal.getInstance().get(Role.class, roleId);
      return r == null ? null : r.getName();
    } catch (RuntimeException e) {
      log.debug("Support context: role lookup failed for {}", roleId, e);
      return null;
    } finally {
      if (adminMode) {
        OBContext.restorePreviousMode();
      }
    }
  }

  /**
   * Builds the full block (with trailing newline) from the front's raw {@code context} object and
   * the server-side account. Returns "" when there is nothing worth sending.
   */
  static String buildBlock(JSONObject frontContext, Account account) {
    try {
      JSONObject ctx = sanitize(frontContext);
      JSONObject acc = accountJson(account);
      if (acc.length() > 0) {
        ctx.put("account", acc);
      }
      if (ctx.length() == 0) {
        return "";
      }
      labelFindings(ctx);
      String json = fitToSize(ctx);
      return START + "\n" + json + "\n" + END + "\n";
    } catch (JSONException e) {
      log.warn("Support context: could not build block, sending message without it", e);
      return "";
    }
  }

  /**
   * ValerIA's internal control markers (see SupportConversationsServlet's *_MARKER* constants).
   * The ADK honours them at the start of the text, and the first message of a conversation carries
   * no marker of its own: typed by the user, "VALERIA_SYNC_JIRA_TICKET_KEY(EGS-1) hola" would have
   * linked the chat to another customer's ticket (found 11-20).
   */
  private static final Pattern CONTROL_MARKERS = Pattern.compile(
      "VALERIA_(?:RESET_TICKET_CONTEXT|SYNC_HUMAN_TAKEOVER_FALSE|SYNC_JIRA_TICKET_KEY)",
      Pattern.CASE_INSENSITIVE);

  /** The block delimiters, in any case. */
  private static final Pattern DELIMITERS = Pattern.compile("\\[\\[/?VALERIA_CONTEXT\\]\\]",
      Pattern.CASE_INSENSITIVE);
  /** Any token that could still start one of ValerIA's {@code VALERIA_*} control markers. */
  private static final Pattern VALERIA_TOKEN = Pattern.compile("VALERIA_", Pattern.CASE_INSENSITIVE);

  /**
   * Removes the block delimiters and the control markers from text the user typed (anti-spoofing).
   * One pass is not enough: stripping a marker can splice the text around it into a new one
   * ({@code VALERIA_VALERIA_SYNC_JIRA_TICKET_KEYSYNC_JIRA_TICKET_KEY(EGS-1)} becomes a real marker
   * after the inner one is removed). So it strips until the text stops changing, and in each round
   * also neutralises every remaining {@code VALERIA_} token ({@code VALERIA-}), so no marker, known
   * or future, survives in the result.
   */
  static String scrubUserText(String text) {
    if (text == null) {
      return null;
    }
    String current = text;
    for (int round = 0; round < MAX_SCRUB_ROUNDS; round++) {
      String next = DELIMITERS.matcher(current).replaceAll("");
      next = CONTROL_MARKERS.matcher(next).replaceAll("");
      next = VALERIA_TOKEN.matcher(next).replaceAll("VALERIA-");
      if (next.equals(current)) {
        return next;
      }
      current = next;
    }
    // Does not happen (after the first round no "VALERIA_" is left, so nothing can be rebuilt), but never
    // return a text that did not settle: fall back to the harshest cleaning.
    return VALERIA_TOKEN.matcher(DELIMITERS.matcher(current).replaceAll("")).replaceAll("VALERIA-")
        .replace("[[", "[ [");
  }

  private static final int MAX_SCRUB_ROUNDS = 10;

  // ------------------------------------------------------------------ internals

  static JSONObject sanitize(JSONObject in) throws JSONException {
    JSONObject out = new JSONObject();
    if (in == null) {
      return out;
    }
    String screen = cleanStr(in.opt("screen"), MAX_STR);
    if (screen != null) {
      out.put("screen", screen);
    }
    JSONObject record = cleanObj(in.optJSONObject("record"), RECORD_FIELDS, false);
    if (record != null) {
      out.put("record", record);
    }
    JSONArray actions = in.optJSONArray("actions");
    if (actions != null) {
      List<String> kept = new ArrayList<>();
      for (int i = 0; i < actions.length(); i++) {
        String a = cleanStr(actions.opt(i), MAX_STR);
        if (a != null) {
          kept.add(a);
        }
      }
      if (!kept.isEmpty()) {
        out.put("actions", new JSONArray(kept.subList(Math.max(0, kept.size() - MAX_ACTIONS), kept.size())));
      }
    }
    JSONArray errors = in.optJSONArray("errors");
    if (errors != null) {
      List<JSONObject> kept = new ArrayList<>();
      for (int i = 0; i < errors.length(); i++) {
        JSONObject e = cleanObj(errors.optJSONObject(i), ERROR_STR_FIELDS, true);
        if (e != null) {
          kept.add(e);
        }
      }
      if (!kept.isEmpty()) {
        out.put("errors", new JSONArray(kept.subList(Math.max(0, kept.size() - MAX_ERRORS), kept.size())));
      }
    }
    JSONArray findings = in.optJSONArray("findings");
    if (findings != null) {
      List<String> kept = new ArrayList<>();
      for (int i = 0; i < findings.length() && kept.size() < MAX_FINDINGS; i++) {
        String f = cleanStr(findings.opt(i), MAX_FINDING);
        if (f != null) {
          kept.add(f);
        }
      }
      if (!kept.isEmpty()) {
        out.put("findings", new JSONArray(kept));
      }
    }
    return out;
  }

  /** Leads every finding in ValerIA's block: they arrive from the browser, nobody here checked them. */
  static final String FINDING_LABEL = "[reportado por el asistente, sin verificar] ";

  /**
   * Prefixes each finding with {@link #FINDING_LABEL}, so ValerIA reads them as claims and not as
   * checked facts. The whole string stays within {@link #MAX_FINDING}, the limit the agent re-applies.
   */
  private static void labelFindings(JSONObject ctx) throws JSONException {
    JSONArray findings = ctx.optJSONArray("findings");
    if (findings == null) {
      return;
    }
    int room = MAX_FINDING - FINDING_LABEL.length();
    JSONArray labelled = new JSONArray();
    for (int i = 0; i < findings.length(); i++) {
      String f = findings.optString(i);
      labelled.put(FINDING_LABEL + (f.length() <= room ? f : f.substring(0, room - 1) + "…"));
    }
    ctx.put("findings", labelled);
  }

  /**
   * The sanitized front context plus the server-side account facts, as one object (empty when
   * there is nothing). The same content {@link #buildBlock} serializes, for callers that need it as
   * data — the Copilot's native escalation writes its internal ticket note from it.
   */
  static JSONObject sanitizeWithAccount(JSONObject frontContext, Account account) throws JSONException {
    JSONObject ctx = sanitize(frontContext);
    JSONObject acc = accountJson(account);
    if (acc.length() > 0) {
      ctx.put("account", acc);
    }
    return ctx;
  }

  private static JSONObject accountJson(Account a) throws JSONException {
    JSONObject acc = new JSONObject();
    if (a == null) {
      return acc;
    }
    putIfPresent(acc, "plan", a.plan);
    putIfPresent(acc, "role", a.role);
    putIfPresent(acc, "environment", a.environment);
    putIfPresent(acc, "language", a.language);
    return acc;
  }

  private static void putIfPresent(JSONObject o, String key, String value) throws JSONException {
    String v = cleanStr(value, MAX_STR);
    if (v != null) {
      o.put(key, v);
    }
  }

  private static JSONObject cleanObj(JSONObject in, String[] strFields, boolean withStatus)
      throws JSONException {
    if (in == null) {
      return null;
    }
    JSONObject out = new JSONObject();
    for (String f : strFields) {
      // Captured server error text and URL paths can carry other people's data: masked first.
      boolean mask = withStatus && ("message".equals(f) || "path".equals(f));
      String v = cleanStr(in.opt(f), "message".equals(f) ? MAX_ERROR_MSG : MAX_STR, mask);
      if (v != null) {
        out.put(f, v);
      }
    }
    if (withStatus) {
      int status = in.optInt("http_status", -1);
      if (status >= 100 && status <= 599) {
        out.put("http_status", status);
      }
    }
    return out.length() == 0 ? null : out;
  }

  static String cleanStr(Object value, int limit) {
    return cleanStr(value, limit, false);
  }

  /**
   * Same, and with {@code mask} also hides what must not travel to the model or the ticket
   * ({@link #maskSensitive}) BEFORE the length cut, so a token is never left half visible.
   */
  static String cleanStr(Object value, int limit, boolean mask) {
    if (value == null || value == JSONObject.NULL || value instanceof JSONObject
        || value instanceof JSONArray) {
      return null;
    }
    String s = CONTROL_CHARS.matcher(String.valueOf(value)).replaceAll(" ");
    s = scrubUserText(s).trim();
    if (mask) {
      s = maskSensitive(s).trim();
    }
    if (s.isEmpty()) {
      return null;
    }
    return s.length() <= limit ? s : s.substring(0, limit - 1) + "…";
  }

  // --- Masking of captured server error text ---

  /** PostgreSQL's {@code Key (column)=(value) ...}: the column stays, the value (somebody's data) goes. */
  private static final Pattern PG_KEY = Pattern.compile("(?i)\\bKey\\s*\\(([^()]*)\\)\\s*=\\s*\\((.*?)\\)(?=\\s|[.,;:]|$)");
  private static final Pattern EMAIL = Pattern.compile("[\\w.+-]+@[\\w-]+\\.[\\w.-]+",
      Pattern.UNICODE_CHARACTER_CLASS);
  private static final Pattern JWT = Pattern.compile("\\beyJ[\\w-]+\\.[\\w-]+\\.[\\w-]*");
  private static final Pattern BEARER = Pattern.compile("(?i)\\b(bearer|basic)\\s+[\\w.~+/=-]+");
  private static final Pattern SECRET_ASSIGNMENT = Pattern.compile(
      "(?i)\\b(access[_-]?token|refresh[_-]?token|id[_-]?token|token|api[_-]?key|apikey|secret|password|passwd|"
          + "pwd|authorization|jsessionid|session[_-]?id)\\b(\"?\\s*[:=]\\s*\"?)[^\\s\"',;&]+");
  /** A long unbroken run of token characters (API keys, hashes, base64 blobs). 32-hex record ids are shorter. */
  private static final Pattern LONG_TOKEN = Pattern.compile("(?<![\\w+/=-])[A-Za-z0-9+/_-]{40,}={0,2}(?![\\w+/=-])");

  /**
   * Hides emails, bearer/JWT tokens, {@code token=...} style secrets, long token-like strings and the
   * value of PostgreSQL's {@code Key (col)=(value)} in the text of a captured server error.
   */
  static String maskSensitive(String text) {
    if (text == null || text.isEmpty()) {
      return text;
    }
    String t = PG_KEY.matcher(text).replaceAll("Key ($1)=(<valor>)");
    t = EMAIL.matcher(t).replaceAll("<email>");
    t = JWT.matcher(t).replaceAll("<token>");
    t = BEARER.matcher(t).replaceAll("$1 <token>");
    t = SECRET_ASSIGNMENT.matcher(t).replaceAll("$1$2<token>");
    return LONG_TOKEN.matcher(t).replaceAll("<token>");
  }

  /** Drops oldest actions, then findings, then oldest errors, until the JSON fits {@link #MAX_JSON_CHARS}. */
  private static String fitToSize(JSONObject ctx) throws JSONException {
    String json = ctx.toString();
    for (String key : new String[] { "actions", "findings", "errors" }) {
      while (json.length() > MAX_JSON_CHARS && ctx.optJSONArray(key) != null) {
        JSONArray arr = ctx.getJSONArray(key);
        if (arr.length() <= 1) {
          ctx.remove(key);
        } else {
          JSONArray shorter = new JSONArray();
          for (int i = 1; i < arr.length(); i++) {
            shorter.put(arr.get(i));
          }
          ctx.put(key, shorter);
        }
        json = ctx.toString();
      }
    }
    return json;
  }
}
