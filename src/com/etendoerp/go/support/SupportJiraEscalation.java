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

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.common.ConfigPropertyReader;

/**
 * The Jira side of "escalate to a person" for the Copilot's native support (Epic ETP-3504, fusion
 * Copilot + ValerIA, phase F2). It is the Java port of what ValerIA's {@code jira_client.py} and
 * {@code app_context.escalation_summary} do when she escalates: create the ticket in the Jira
 * Service Management service desk on behalf of the customer, link it to the ticket it continues,
 * post the conversation and an internal note with everything the app knows, move it to "Work in
 * progress" and assign it, and upload the files the user attached in the chat (last, with what is left
 * of the budget; {@link SupportJiraAttachments}).
 *
 * <p>All calls are synchronous and share one {@link #BUDGET_MS} time budget (each call's timeout is
 * capped by what is left), so the whole escalation stays near 15 s. Only the ticket creation is
 * fatal: every later step that fails is logged and the escalation still counts as done.
 *
 * <p>Credentials are {@link JiraConfig}'s ({@code support.jira.*}). New, all optional:
 * {@code support.jira.servicedesk.id} (default 103), {@code support.jira.requesttype.support}
 * (247), {@code support.jira.requesttype.bug} (248), {@code support.jira.escalation.transition}
 * (11, "Work in progress"), {@code support.jira.escalation.assignee} (accountId; unset = not
 * assigned) and {@code support.datadog.url} (unset = no log link in the internal note).
 */
final class SupportJiraEscalation {

  private static final Logger log = LogManager.getLogger(SupportJiraEscalation.class);

  static final String KIND_PERSON = "person";
  static final String KIND_SYSTEM_FAILURE = "system_failure";
  /** A product idea the user asks to pass to the team (flag support-roadmap-tool): a support-type ticket. */
  static final String KIND_SUGGESTION = "suggestion";
  /** A failure the user reports ("reporta este fallo", flag support-roadmap-tool): a bug-type ticket, no error in the context needed. */
  static final String KIND_BUG = "bug";

  static final String PROP_SERVICEDESK_ID = "support.jira.servicedesk.id";
  static final String PROP_REQUESTTYPE_SUPPORT = "support.jira.requesttype.support";
  static final String PROP_REQUESTTYPE_BUG = "support.jira.requesttype.bug";
  static final String PROP_TRANSITION = "support.jira.escalation.transition";
  static final String PROP_ASSIGNEE = "support.jira.escalation.assignee";
  static final String PROP_DATADOG_URL = "support.datadog.url";

  static final String ENV_SERVICEDESK_ID = "ETGO_SUPPORT_JIRA_SERVICEDESK_ID";
  static final String ENV_REQUESTTYPE_SUPPORT = "ETGO_SUPPORT_JIRA_REQUESTTYPE_SUPPORT";
  static final String ENV_REQUESTTYPE_BUG = "ETGO_SUPPORT_JIRA_REQUESTTYPE_BUG";
  static final String ENV_TRANSITION = "ETGO_SUPPORT_JIRA_ESCALATION_TRANSITION";
  static final String ENV_ASSIGNEE = "ETGO_SUPPORT_JIRA_ESCALATION_ASSIGNEE";
  static final String ENV_DATADOG_URL = "ETGO_SUPPORT_DATADOG_URL";

  /** Total time the Jira calls of one escalation may take, roughly. */
  static final long BUDGET_MS = 15_000;
  private static final long CREATE_TIMEOUT_MS = 8_000;
  /**
   * With {@link Request#createVerify} (flag support-jira-create-verify): a longer create call, and a budget that
   * still leaves room, after it, for looking the ticket up and for the rest of the escalation. The AI BFF waits
   * 60 s for the whole escalation, more than this.
   */
  static final long BUDGET_VERIFY_MS = 35_000;
  static final long CREATE_TIMEOUT_VERIFY_MS = 15_000;
  /** Searches for a ticket after a create that did not answer, and the wait between them (Jira's index lags a little). */
  static final int RECOVERY_SEARCHES = 3;
  static final long RECOVERY_WAIT_MS = 2_000;
  /** The unique reference a verified creation puts at the end of the description (letters and digits only, so a text search finds it as one word). */
  static final String REFERENCE_PREFIX = "etgoreq";
  private static final long STEP_TIMEOUT_MS = 4_000;
  private static final long MIN_TIMEOUT_MS = 1_000;

  static final int MAX_SUMMARY = 255;
  /**
   * The findings come from the browser (what the Copilot says it read in the user's data): nobody
   * here checked them, so the ticket says so instead of presenting them as facts.
   */
  static final String FINDINGS_HEADING_DESCRIPTION = "Reportado por el asistente a partir de los datos del usuario (sin verificar):";
  static final String FINDINGS_HEADING_NOTE = "Reportado por el asistente a partir de los datos del usuario, sin verificar:";
  static final String TRANSCRIPT_TITLE = "Conversación con el asistente";

  /** Jira issue REST path; the same setting {@link SupportIntegrationClient} reads, so both stay in step. */
  private static final String JIRA_ISSUE_PATH = ConfigPropertyReader.readConfigValue(
      "support.jira.issuePath", "ETGO_SUPPORT_JIRA_ISSUE_PATH", "/rest/api/3/issue/");
  private static final String HEADER_CONTENT_TYPE = "Content-Type";
  private static final String HEADER_AUTHORIZATION = "Authorization";
  private static final String HEADER_EXPERIMENTAL = "X-ExperimentalApi";
  private static final String JSON = "application/json";
  private static final String TEXT = "text";
  private static final String TYPE = "type";
  private static final String CONTENT = "content";
  private static final Pattern INLINE = Pattern.compile("(\\*\\*[^*\\n]+\\*\\*|`[^`\\n]+`)");
  private static final Duration LOG_WINDOW = Duration.ofMinutes(15);

  private SupportJiraEscalation() {
  }

  // --- Transport seam (tests replace it; the real one is one shared HttpClient) ---

  /** A Jira answer: status and body ({@code status = -1} when the call itself failed). */
  static final class Reply {
    final int status;
    final String body;

    Reply(int status, String body) {
      this.status = status;
      this.body = body == null ? "" : body;
    }

    boolean ok() {
      return status >= 200 && status < 300;
    }
  }

  /** One Jira HTTP call. */
  @FunctionalInterface
  interface Transport {
    /**
     * Sends one request to Jira.
     *
     * @param method       the HTTP method
     * @param url          the full URL
     * @param body         the JSON body; null for none
     * @param experimental whether to send the experimental-API header
     * @param timeout      how long to wait for the answer
     * @return the status and body of the answer
     */
    Reply exec(String method, String url, String body, boolean experimental, Duration timeout);
  }

  private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
      .connectTimeout(Duration.ofSeconds(5))
      .build();

  /** Time source for the budget (nanoseconds); package-private and swappable so tests can move time without sleeping. */
  static LongSupplier nanoClock = System::nanoTime;

  /** Pause between the searches of a recovery; swappable so tests do not sleep. */
  static java.util.function.LongConsumer sleeper = ms -> {
    try {
      Thread.sleep(ms);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  };

  /** Package-private and swappable so tests never touch the network. */
  static Transport transport = SupportJiraEscalation::realCall;

  /**
   * One file upload to a ticket ({@code POST {issue}/attachments}, multipart). Separate from
   * {@link Transport} because its body is binary.
   */
  @FunctionalInterface
  interface FileTransport {
    /**
     * Uploads one file to a ticket.
     *
     * @param url      the ticket's attachments URL
     * @param filename the file name
     * @param mimeType the file's media type
     * @param data     the file's bytes
     * @param timeout  how long to wait for the answer
     * @return the status and body of the answer
     */
    Reply upload(String url, String filename, String mimeType, byte[] data, Duration timeout);
  }

  /** Package-private and swappable so tests never touch the network. */
  static FileTransport fileTransport = SupportJiraEscalation::realUpload;

  /** Where the Jira credentials come from; swappable so tests never read (or use) the real ones. */
  static java.util.function.Supplier<JiraConfig> configSource = JiraConfig::fromRuntime;

  private static Reply realCall(String method, String url, String body, boolean experimental,
      Duration timeout) {
    JiraConfig config = configSource.get();
    try {
      HttpRequest.Builder b = HttpRequest.newBuilder()
          .uri(URI.create(url))
          .header(HEADER_AUTHORIZATION, "Basic " + config.basicAuthCredentials())
          .header("Accept", JSON)
          .timeout(timeout);
      if (experimental) {
        b.header(HEADER_EXPERIMENTAL, "opt-in");
      }
      if (body == null) {
        b.method(method, HttpRequest.BodyPublishers.noBody());
      } else {
        b.header(HEADER_CONTENT_TYPE, JSON);
        b.method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
      }
      HttpResponse<String> resp = HTTP_CLIENT.send(b.build(), HttpResponse.BodyHandlers.ofString());
      return new Reply(resp.statusCode(), resp.body());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      log.warn("Jira {} call interrupted: {}", method, e.getMessage());
      return new Reply(-1, "");
    } catch (Exception e) {
      log.warn("Jira {} call failed: {}", method, e.getMessage());
      return new Reply(-1, "");
    }
  }

  /** Header Jira requires on an attachment upload (it refuses the call without it). */
  static final String HEADER_ATLASSIAN_TOKEN = "X-Atlassian-Token";
  static final String ATLASSIAN_TOKEN_NO_CHECK = "no-check";
  private static final String CRLF = "\r\n";

  /** The multipart body of a one-file upload, field name {@code file} as Jira expects. */
  static byte[] multipartBody(String boundary, String filename, String mimeType, byte[] data) {
    byte[] head = ("--" + boundary + CRLF
        + "Content-Disposition: form-data; name=\"file\"; filename=\"" + filename + "\"" + CRLF
        + "Content-Type: " + mimeType + CRLF + CRLF).getBytes(StandardCharsets.UTF_8);
    byte[] tail = (CRLF + "--" + boundary + "--" + CRLF).getBytes(StandardCharsets.UTF_8);
    byte[] out = new byte[head.length + data.length + tail.length];
    System.arraycopy(head, 0, out, 0, head.length);
    System.arraycopy(data, 0, out, head.length, data.length);
    System.arraycopy(tail, 0, out, head.length + data.length, tail.length);
    return out;
  }

  private static Reply realUpload(String url, String filename, String mimeType, byte[] data, Duration timeout) {
    JiraConfig config = configSource.get();
    try {
      String boundary = "----etgo" + UUID.randomUUID().toString().replace("-", "");
      HttpRequest request = HttpRequest.newBuilder()
          .uri(URI.create(url))
          .header(HEADER_AUTHORIZATION, "Basic " + config.basicAuthCredentials())
          .header("Accept", JSON)
          .header(HEADER_ATLASSIAN_TOKEN, ATLASSIAN_TOKEN_NO_CHECK)
          .header(HEADER_CONTENT_TYPE, "multipart/form-data; boundary=" + boundary)
          .timeout(timeout)
          .POST(HttpRequest.BodyPublishers.ofByteArray(multipartBody(boundary, filename, mimeType, data)))
          .build();
      HttpResponse<String> resp = HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
      return new Reply(resp.statusCode(), resp.body());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      log.warn("Jira attachment upload interrupted: {}", e.getMessage());
      return new Reply(-1, "");
    } catch (Exception e) {
      log.warn("Jira attachment upload failed: {}", e.getMessage());
      return new Reply(-1, "");
    }
  }

  // --- Settings ---

  /** One setting lookup: property, environment variable, default. */
  @FunctionalInterface
  interface ConfigReader {
    /**
     * Reads one setting.
     *
     * @param property     the property name
     * @param env          the environment variable name
     * @param defaultValue what to return when neither is set
     * @return the setting's value
     */
    String read(String property, String env, String defaultValue);
  }

  /** Where the escalation settings come from; swappable so tests do not depend on the machine's Openbravo.properties. */
  static ConfigReader configReader = ConfigPropertyReader::readConfigValue;

  /** Escalation settings, re-read on every call so a config change needs no restart. */
  static final class Settings {
    final String serviceDeskId;
    final String supportRequestType;
    final String bugRequestType;
    final String transitionId;
    final String assigneeAccountId;
    final String datadogUrl;

    private Settings() {
      ConfigReader reader = configReader;
      serviceDeskId = reader.read(PROP_SERVICEDESK_ID, ENV_SERVICEDESK_ID, "103");
      supportRequestType = reader.read(PROP_REQUESTTYPE_SUPPORT,
          ENV_REQUESTTYPE_SUPPORT, "247");
      bugRequestType = reader.read(PROP_REQUESTTYPE_BUG, ENV_REQUESTTYPE_BUG, "248");
      transitionId = reader.read(PROP_TRANSITION, ENV_TRANSITION, "11");
      assigneeAccountId = reader.read(PROP_ASSIGNEE, ENV_ASSIGNEE, null);
      datadogUrl = reader.read(PROP_DATADOG_URL, ENV_DATADOG_URL, null);
    }

    static Settings fromRuntime() {
      return new Settings();
    }

    String requestTypeFor(String kind) {
      return KIND_SYSTEM_FAILURE.equals(kind) || KIND_BUG.equals(kind) ? bugRequestType : supportRequestType;
    }
  }

  static boolean isConfigured() {
    return configSource.get().isConfigured();
  }

  // --- What to escalate ---

  /** Everything {@link #escalate} needs; plain data. */
  static final class Request {
    String reporterEmail;
    String reason;
    List<String> findings = new ArrayList<>();
    String kind = KIND_PERSON;
    /** The ticket this one continues (a reopened case): linked with "Relates". */
    String previousKey;
    /** The case already has a ticket that was not escalated: reuse it instead of creating another. */
    String existingKey;
    /** The Copilot chat as labelled turns ("Cliente: …"); empty = no comment. */
    List<String> transcript = new ArrayList<>();
    /** Markdown-ish internal note, see {@link #buildInternalNote}; null/blank = no note. */
    String internalNote;
    /**
     * Flag {@code support-jira-create-verify}: the create call waits longer and carries a unique reference, and when
     * it times out (or fails in transport, or with a 5xx) the ticket is looked up by that reference before a failure
     * is reported (Jira may have created it anyway).
     */
    boolean createVerify;
    /**
     * The unique reference this request's ticket carries in its description (set on the first create when
     * {@link #createVerify}); kept so a later attempt of the same request finds the ticket an earlier one made.
     */
    String reference;
    /** A retry (flag support-jira-create-verify): look the ticket up by {@link #reference} before creating another. */
    boolean recoverFirst;
    /** The files the user attached in the chat, already validated ({@link SupportJiraAttachments#select}); uploaded last. */
    List<SupportJiraAttachments.FileToUpload> attachments = new ArrayList<>();
    /**
     * Called with the key of a ticket this escalation has just CREATED, before anything else is done to
     * it (link, comments, transition, assignment, files). The servlet uses it to save and commit the
     * link between the case and the ticket at once: Jira's webhooks about our own comments arrive within
     * moments, and until the case holds the key they find nothing and are dropped. A failure in it is
     * only logged. Not called when an existing ticket is reused.
     */
    java.util.function.Consumer<String> onTicketCreated;
  }

  /** What came out: the ticket and the reporter's accountId (may be null). */
  static final class Result {
    final String ticketKey;
    final String reporterAccountId;

    Result(String ticketKey, String reporterAccountId) {
      this.ticketKey = ticketKey;
      this.reporterAccountId = reporterAccountId;
    }
  }

  /**
   * Creates (or reuses) the ticket and escalates it. Returns {@code null} when Jira is not
   * configured or the ticket cannot be created; any step after the creation that fails is only logged.
   */
  static Result escalate(Request req) {
    JiraConfig config = configSource.get();
    if (!config.isConfigured()) {
      log.warn("Escalation NOT done: Jira integration is not configured (support.jira.url/username/token)");
      return null;
    }
    Settings settings = Settings.fromRuntime();
    String base = stripTrailingSlash(config.getUrl());
    long deadline = nanoClock.getAsLong() + (req.createVerify ? BUDGET_VERIFY_MS : BUDGET_MS) * 1_000_000L;

    String key = req.existingKey;
    if (key == null || key.isEmpty()) {
      key = createAndRecordTicket(base, settings, req, deadline);
      if (key == null) {
        return null;
      }
    }
    String reporter = getReporterAccountId(base, key, deadline);
    if (!req.transcript.isEmpty()) {
      postComment(base, key, transcriptAdf(req.transcript), false, deadline);
    }
    if (req.internalNote != null && !req.internalNote.isBlank()) {
      postComment(base, key, markdownAdf(req.internalNote), true, deadline);
    }
    // An idea or a failure report is only a ticket in the queue: no "work in progress" and no assignee, so
    // nothing can read it as a person handling the chat (the takeover sync follows the assignee).
    if (!isUserReport(req.kind)) {
      transition(base, key, settings.transitionId, deadline);
      assign(base, key, settings.assigneeAccountId, deadline);
    }
    // Last, with what is left of the budget: the ticket is already escalated whatever happens here.
    uploadAttachments(base, key, req.attachments, deadline);
    return new Result(key, reporter);
  }

  /** Creates the ticket, tells the caller its key right away and links it to the previous one, if any; null when it cannot be created. */
  private static String createAndRecordTicket(String base, Settings settings, Request req, long deadline) {
    String key = createTicket(base, settings, req, deadline);
    if (key == null) {
      return null;
    }
    if (req.onTicketCreated != null) {
      try {
        req.onTicketCreated.accept(key);
      } catch (RuntimeException e) {
        log.warn("Escalation: could not record ticket {} right after creating it: {}", key, e.toString());
      }
    }
    if (req.previousKey != null && !req.previousKey.isEmpty()) {
      linkTickets(base, key, req.previousKey, deadline);
    }
    return key;
  }

  /** Longest wait for one file; a file also never waits longer than what is left of the budget. */
  private static final long UPLOAD_TIMEOUT_MS = 10_000;
  /** Budget for the files of one message sent while a person handles the case (a background task). */
  static final long MESSAGE_UPLOAD_BUDGET_MS = 30_000;

  /**
   * Uploads the files to the ticket, one request each, in order ({@code upload_attachments_sync}).
   * Fail-soft: a file that fails is logged and the next one is tried; once the budget is spent
   * (less than {@link #MIN_TIMEOUT_MS} left) the rest are skipped, logged.
   *
   * @return how many files were uploaded
   */
  static int uploadAttachments(String base, String key, List<SupportJiraAttachments.FileToUpload> files,
      long deadlineNanos) {
    if (files == null || files.isEmpty()) {
      return 0;
    }
    int uploaded = 0;
    for (int i = 0; i < files.size(); i++) {
      SupportJiraAttachments.FileToUpload file = files.get(i);
      long leftMs = (deadlineNanos - nanoClock.getAsLong()) / 1_000_000L;
      if (leftMs < MIN_TIMEOUT_MS) {
        log.warn("Jira attachments of {}: out of time, {} of {} files NOT uploaded", key, files.size() - i,
            files.size());
        break;
      }
      Reply r = fileTransport.upload(base + JIRA_ISSUE_PATH + key + "/attachments", file.name, file.mimeType,
          file.bytes, Duration.ofMillis(Math.min(UPLOAD_TIMEOUT_MS, leftMs)));
      if (r.ok()) {
        uploaded++;
      } else {
        log.warn("Jira attachment '{}' on {} FAILED ← {}: {}", file.name, key, r.status, abbreviate(r.body));
      }
    }
    return uploaded;
  }

  /**
   * The files of a message the user sent while a person handles the case: uploads them to the case's
   * ticket with their own budget ({@link #MESSAGE_UPLOAD_BUDGET_MS}). Never throws.
   *
   * @return how many files were uploaded; 0 when Jira is not configured
   */
  static int uploadToTicket(String key, List<SupportJiraAttachments.FileToUpload> files) {
    if (key == null || key.isEmpty() || files == null || files.isEmpty()) {
      return 0;
    }
    try {
      JiraConfig config = configSource.get();
      if (!config.isConfigured()) {
        log.warn("Attachments for {} NOT uploaded: Jira integration is not configured", key);
        return 0;
      }
      return uploadAttachments(stripTrailingSlash(config.getUrl()), key, files,
          nanoClock.getAsLong() + MESSAGE_UPLOAD_BUDGET_MS * 1_000_000L);
    } catch (RuntimeException e) {
      log.warn("Attachments for {} NOT uploaded: {}", key, e.getMessage());
      return 0;
    }
  }

  // --- Jira calls (ports of jira_client.py) ---

  private static Duration timeout(long capMs, long deadlineNanos) {
    long left = (deadlineNanos - nanoClock.getAsLong()) / 1_000_000L;
    return Duration.ofMillis(Math.max(MIN_TIMEOUT_MS, Math.min(capMs, left)));
  }

  /** {@code create_ticket}: POST servicedeskapi/request on behalf of the customer. */
  private static String createTicket(String base, Settings s, Request req, long deadline) {
    try {
      String tag = kindTag(req.kind);
      String summary = tag + sanitizeSummary(req.reason);
      if (summary.length() > MAX_SUMMARY) {
        summary = summary.substring(0, MAX_SUMMARY);
      }
      StringBuilder description = new StringBuilder(tag);
      if (req.previousKey != null && !req.previousKey.isEmpty()) {
        description.append("[Seguimiento de ").append(req.previousKey).append("] ");
      }
      description.append(req.reason == null ? "" : req.reason.trim());
      if (!req.findings.isEmpty()) {
        description.append("\n\n" + FINDINGS_HEADING_DESCRIPTION);
        for (String f : req.findings) {
          description.append("\n- ").append(f);
        }
      }
      if (req.createVerify && req.reference == null) {
        req.reference = REFERENCE_PREFIX + UUID.randomUUID().toString().replace("-", "");
      }
      String reference = req.createVerify ? req.reference : null;
      if (reference != null && req.recoverFirst) {
        // A retry: an earlier attempt may have created the ticket after all (its answer was lost).
        String earlier = recoverByReference(base, reference, deadline);
        if (earlier != null) {
          return earlier;
        }
      }
      if (reference != null) {
        description.append("\n\nRef: ").append(reference);
      }
      JSONObject fields = new JSONObject().put("summary", summary).put("description", description.toString());
      JSONObject payload = new JSONObject()
          .put("serviceDeskId", s.serviceDeskId)
          .put("requestTypeId", s.requestTypeFor(req.kind))
          .put("requestFieldValues", fields);
      if (req.reporterEmail != null && !req.reporterEmail.isEmpty()) {
        payload.put("raiseOnBehalfOf", req.reporterEmail);
      }
      Reply r = transport.exec("POST", base + "/rest/servicedeskapi/request", payload.toString(), true,
          timeout(req.createVerify ? CREATE_TIMEOUT_VERIFY_MS : CREATE_TIMEOUT_MS, deadline));
      if (r.status != 201) {
        log.warn("Jira create ticket FAILED ← {}: {}", r.status, abbreviate(r.body));
        // A timeout or a transport error (-1), or a 5xx: Jira may have created the ticket all the same.
        return reference != null && (r.status == -1 || r.status >= 500)
            ? recoverByReference(base, reference, deadline) : null;
      }
      String key = new JSONObject(r.body).optString("issueKey", "");
      if (key.isEmpty()) {
        log.warn("Jira create ticket answered 201 without an issueKey: {}", abbreviate(r.body));
        return null;
      }
      log.info("Jira ticket {} created ({})", key, req.kind);
      return key;
    } catch (JSONException e) {
      log.warn("Jira create ticket: unusable answer or payload: {}", e.getMessage());
      return null;
    }
  }

  /**
   * After a create call that did not answer (timeout, transport error or 5xx): looks for the ticket by the unique
   * reference that call carried in its description (JQL text search), up to {@link #RECOVERY_SEARCHES} times with
   * {@link #RECOVERY_WAIT_MS} between them (a new ticket takes a moment to be indexed) and only while the budget
   * allows. Never throws.
   *
   * @return the key of the ticket Jira did create, or null when it cannot be found (the creation failed)
   */
  private static String recoverByReference(String base, String reference, long deadline) {
    String url = base + "/rest/api/3/search/jql?fields=key&maxResults=1&jql="
        + URLEncoder.encode("description ~ \"" + reference + "\"", StandardCharsets.UTF_8);
    for (int attempt = 1; attempt <= RECOVERY_SEARCHES; attempt++) {
      long leftMs = (deadline - nanoClock.getAsLong()) / 1_000_000L;
      if (leftMs < MIN_TIMEOUT_MS) {
        break;
      }
      Reply r = transport.exec("GET", url, null, false, timeout(STEP_TIMEOUT_MS, deadline));
      if (r.ok()) {
        try {
          JSONArray issues = new JSONObject(r.body).optJSONArray("issues");
          String key = issues == null || issues.length() == 0 ? "" : issues.getJSONObject(0).optString("key", "");
          if (!key.isEmpty()) {
            log.info("Jira ticket {} recovered after the create call did not answer (found by reference, attempt {})",
                key, attempt);
            return key;
          }
        } catch (JSONException e) {
          log.warn("Jira recovery search: unusable answer: {}", e.getMessage());
          break;
        }
      } else if (r.status >= 400 && r.status < 500) {
        log.warn("Jira recovery search refused ← {}: {}", r.status, abbreviate(r.body));
        break;
      }
      if (attempt < RECOVERY_SEARCHES) {
        sleeper.accept(RECOVERY_WAIT_MS);
      }
    }
    log.warn("Jira create ticket: not found after the create call did not answer, reported as failed");
    return null;
  }

  /**
   * Whether the kind is an idea or a failure report the user asked to pass on ({@link #KIND_SUGGESTION},
   * {@link #KIND_BUG}): the ticket is opened but the chat is not handed to a person.
   */
  static boolean isUserReport(String kind) {
    return KIND_SUGGESTION.equals(kind) || KIND_BUG.equals(kind);
  }

  /** What a ticket of a user-sent idea or report starts with, so support tells it at a glance; empty for the other kinds. */
  static String kindTag(String kind) {
    if (KIND_SUGGESTION.equals(kind)) {
      return "[Sugerencia de producto] ";
    }
    return KIND_BUG.equals(kind) ? "[Fallo reportado por el usuario] " : "";
  }

  /** {@code link_tickets}: "Relates" link between the new ticket and the one it continues. */
  private static void linkTickets(String base, String key, String previousKey, long deadline) {
    try {
      JSONObject payload = new JSONObject()
          .put(TYPE, new JSONObject().put("name", "Relates"))
          .put("inwardIssue", new JSONObject().put("key", key))
          .put("outwardIssue", new JSONObject().put("key", previousKey));
      Reply r = transport.exec("POST", base + "/rest/api/3/issueLink", payload.toString(), false,
          timeout(STEP_TIMEOUT_MS, deadline));
      if (!r.ok()) {
        log.warn("Jira link {} <-> {} FAILED ← {}: {}", key, previousKey, r.status, abbreviate(r.body));
      }
    } catch (JSONException e) {
      log.warn("Jira link {} <-> {} not built: {}", key, previousKey, e.getMessage());
    }
  }

  /** {@code get_reporter_account_id}: the reporter's accountId (always present, unlike the email). */
  private static String getReporterAccountId(String base, String key, long deadline) {
    Reply r = transport.exec("GET", base + JIRA_ISSUE_PATH + key + "?fields=reporter", null, false,
        timeout(STEP_TIMEOUT_MS, deadline));
    if (!r.ok()) {
      log.warn("Jira get reporter of {} FAILED ← {}", key, r.status);
      return null;
    }
    try {
      JSONObject fields = new JSONObject(r.body).optJSONObject("fields");
      JSONObject reporter = fields == null ? null : fields.optJSONObject("reporter");
      String id = reporter == null ? null : reporter.optString("accountId", null);
      return id == null || id.isEmpty() ? null : id;
    } catch (JSONException e) {
      log.warn("Jira get reporter of {}: unusable answer: {}", key, e.getMessage());
      return null;
    }
  }

  private static void postComment(String base, String key, JSONObject adf, boolean internal, long deadline) {
    try {
      JSONObject property = new JSONObject().put("key", "sd.public.comment")
          .put("value", new JSONObject().put("internal", internal));
      JSONObject payload = new JSONObject().put("body", adf).put("properties", new JSONArray().put(property));
      Reply r = transport.exec("POST", base + JIRA_ISSUE_PATH + key + "/comment", payload.toString(), false,
          timeout(STEP_TIMEOUT_MS, deadline));
      if (!r.ok()) {
        log.warn("Jira {} comment on {} FAILED ← {}: {}", internal ? "internal" : "public", key, r.status,
            abbreviate(r.body));
      }
    } catch (JSONException e) {
      log.warn("Jira comment on {} not built: {}", key, e.getMessage());
    }
  }

  /** {@code escalate_ticket_sync}, first half: "Work in progress". */
  private static void transition(String base, String key, String transitionId, long deadline) {
    try {
      JSONObject payload = new JSONObject().put("transition", new JSONObject().put("id", transitionId));
      Reply r = transport.exec("POST", base + JIRA_ISSUE_PATH + key + "/transitions", payload.toString(), false,
          timeout(STEP_TIMEOUT_MS, deadline));
      if (!r.ok()) {
        log.warn("Jira transition of {} FAILED ← {}: {}", key, r.status, abbreviate(r.body));
      }
    } catch (JSONException e) {
      log.warn("Jira transition of {} not built: {}", key, e.getMessage());
    }
  }

  /** {@code escalate_ticket_sync}, second half: assign to the escalation account (skipped when unset). */
  private static void assign(String base, String key, String accountId, long deadline) {
    if (accountId == null || accountId.isEmpty()) {
      log.warn("Jira ticket {} NOT assigned: support.jira.escalation.assignee is not configured", key);
      return;
    }
    try {
      Reply r = transport.exec("PUT", base + JIRA_ISSUE_PATH + key + "/assignee",
          new JSONObject().put("accountId", accountId).toString(), false, timeout(STEP_TIMEOUT_MS, deadline));
      if (!r.ok()) {
        log.warn("Jira assign of {} FAILED ← {}: {}", key, r.status, abbreviate(r.body));
      }
    } catch (JSONException e) {
      log.warn("Jira assign of {} not built: {}", key, e.getMessage());
    }
  }

  // --- Guard ---

  /** An Etendo validation message carries a code between at-signs ({@code @NoOrderDocType@}). */
  private static final Pattern VALIDATION_CODE = Pattern.compile("@[A-Za-z]\\w*@");

  /**
   * Port of ValerIA's {@code system_failure_allowed}: a direct "system failure" escalation is only
   * honoured when the app context carries at least one error that is not an Etendo validation code
   * (those the user or their admin can fix, even when the server answers 500). A model talked into
   * the kind by injected text, or a user asking for it, cannot open escalations out of nothing.
   * (ValerIA's extra check against her known-errors catalogue is not ported: that catalogue is F3.)
   *
   * @param ctx the sanitized app context
   */
  static boolean systemFailureAllowed(JSONObject ctx) {
    JSONArray errors = ctx == null ? null : ctx.optJSONArray("errors");
    if (errors == null) {
      return false;
    }
    for (int i = 0; i < errors.length(); i++) {
      JSONObject e = errors.optJSONObject(i);
      if (e != null && !VALIDATION_CODE.matcher(e.optString("message", "")).find()) {
        return true;
      }
    }
    return false;
  }

  // --- Text builders ---

  /** {@code _sanitize_summary}: one line, no markdown images or HTML, at most 255 characters. */
  static String sanitizeSummary(String text) {
    String s = text == null ? "" : text;
    s = s.replaceAll("!\\[[^\\]\\r\\n]*+\\]\\([^)\\r\\n]*+\\)", "")
        .replaceAll("<[^>]+>", "").replaceAll("\\s+", " ").trim();
    if (s.length() > MAX_SUMMARY) {
      s = s.substring(0, MAX_SUMMARY);
    }
    return s.isEmpty() ? "Consulta de soporte" : s;
  }

  /** Link to the server log lines of one request, ±15 minutes around the error ({@code datadog_logs_url}). */
  static String datadogLogsUrl(String requestId, String at, String baseUrl) {
    StringBuilder url = new StringBuilder(stripTrailingSlash(baseUrl)).append("/logs?query=")
        .append(URLEncoder.encode("\"" + requestId + "\"", StandardCharsets.UTF_8));
    try {
      Instant when = Instant.parse(at == null ? "" : at.trim());
      url.append("&from_ts=").append(when.minus(LOG_WINDOW).toEpochMilli())
          .append("&to_ts=").append(when.plus(LOG_WINDOW).toEpochMilli())
          .append("&live=false");
    } catch (RuntimeException e) {
      // no usable time: Datadog's default window
    }
    return url.toString();
  }

  /**
   * The internal note for whoever takes the ticket ({@code escalation_summary}): what the customer
   * wants, screen, record, last actions, account, errors with their request id (and Datadog link when
   * a base URL is configured) and what the Copilot checked in the user's data.
   *
   * @param reason what the customer needs, in short
   * @param ctx the sanitized app context ({@link SupportAppContext#sanitizeWithAccount}); may be empty
   * @param datadogBaseUrl Datadog base URL, or null/blank for no log link
   */
  static String buildInternalNote(String reason, JSONObject ctx, String datadogBaseUrl) {
    JSONObject c = ctx == null ? new JSONObject() : ctx;
    List<String> lines = new ArrayList<>();
    lines.add("**Contexto de la aplicación (nota interna del asistente, el cliente no la ve)**");
    lines.add("");
    if (reason != null && !reason.isBlank()) {
      lines.add("**Qué necesita:** " + reason.trim());
    }
    if (c.has("screen")) {
      lines.add("**Pantalla:** " + c.optString("screen"));
    }
    SupportNoteSections.appendRecord(lines, c.optJSONObject("record"));
    JSONArray actions = c.optJSONArray("actions");
    if (actions != null && actions.length() > 0) {
      lines.add("**Últimas acciones:** " + join(actions, " → "));
    }
    SupportNoteSections.appendAccount(lines, c.optJSONObject("account"));
    appendErrors(lines, c.optJSONArray("errors"), datadogBaseUrl);
    appendFindings(lines, c.optJSONArray("findings"));
    if (lines.size() <= 2) {
      lines.add("(La aplicación no envió contexto en esta conversación.)");
    }
    return String.join("\n", lines);
  }

  private static void appendFindings(List<String> lines, JSONArray findings) {
    if (findings == null || findings.length() == 0) {
      return;
    }
    lines.add("");
    lines.add("**" + FINDINGS_HEADING_NOTE + "**");
    for (int i = 0; i < findings.length(); i++) {
      lines.add("- " + findings.optString(i));
    }
  }

  private static void appendErrors(List<String> lines, JSONArray errors, String datadogBaseUrl) {
    if (errors == null || errors.length() == 0) {
      return;
    }
    lines.add("");
    lines.add("**Errores recientes** (del más antiguo al más reciente):");
    for (int i = 0; i < errors.length(); i++) {
      JSONObject e = errors.optJSONObject(i);
      if (e != null) {
        lines.add(errorLine(e, datadogBaseUrl));
      }
    }
  }

  private static String errorLine(JSONObject e, String datadogBaseUrl) {
    List<String> head = new ArrayList<>();
    if (e.optInt("http_status", 0) > 0) {
      head.add("HTTP " + e.optInt("http_status"));
    }
    String where = (e.optString("method", "") + " " + e.optString("path", "")).trim();
    if (!where.isEmpty()) {
      head.add(where);
    }
    if (e.has("at")) {
      head.add(e.optString("at"));
    }
    String message = e.optString("message", "");
    StringBuilder line = new StringBuilder("- ").append(String.join(" · ", head)).append(": «")
        .append(message.isEmpty() ? "(sin mensaje)" : message).append('»');
    String requestId = e.optString("request_id", "");
    if (!requestId.isEmpty()) {
      line.append(" — request_id `").append(requestId).append('`');
      if (datadogBaseUrl != null && !datadogBaseUrl.isBlank()) {
        line.append(" — log del servidor: ")
            .append(datadogLogsUrl(requestId, e.optString("at", null), datadogBaseUrl));
      }
    }
    return line.toString();
  }

  private static String join(JSONArray arr, String sep) {
    List<String> parts = new ArrayList<>();
    for (int i = 0; i < arr.length(); i++) {
      parts.add(arr.optString(i));
    }
    return String.join(sep, parts);
  }

  // --- ADF ---

  /** The public comment with the Copilot conversation: a bold title and one paragraph per turn. */
  static JSONObject transcriptAdf(List<String> turns) {
    try {
      JSONArray blocks = new JSONArray();
      blocks.put(paragraph(new JSONArray().put(textNode(TRANSCRIPT_TITLE, "strong"))));
      for (String turn : turns) {
        blocks.put(paragraph(plainNodes(turn)));
      }
      return doc(blocks);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Markdown subset (bold, code, "- " bullets) as ADF, like {@code _md_to_adf_content}. */
  static JSONObject markdownAdf(String markdown) {
    try {
      JSONArray blocks = new JSONArray();
      JSONArray items = null;
      for (String raw : markdown.split("\n")) {
        String line = raw.strip();
        if (line.isEmpty()) {
          items = flushList(blocks, items);
          continue;
        }
        if (line.startsWith("- ")) {
          if (items == null) {
            items = new JSONArray();
          }
          items.put(new JSONObject().put(TYPE, "listItem")
              .put(CONTENT, new JSONArray().put(paragraph(inlineNodes(line.substring(2))))));
        } else {
          items = flushList(blocks, items);
          blocks.put(paragraph(inlineNodes(line)));
        }
      }
      flushList(blocks, items);
      if (blocks.length() == 0) {
        blocks.put(paragraph(new JSONArray().put(textNode(markdown, null))));
      }
      return doc(blocks);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  private static JSONArray flushList(JSONArray blocks, JSONArray items) throws JSONException {
    if (items != null) {
      blocks.put(new JSONObject().put(TYPE, "bulletList").put(CONTENT, items));
    }
    return null;
  }

  private static JSONObject doc(JSONArray blocks) throws JSONException {
    return new JSONObject().put(TYPE, "doc").put("version", 1).put(CONTENT, blocks);
  }

  private static JSONObject paragraph(JSONArray inline) throws JSONException {
    return new JSONObject().put(TYPE, "paragraph").put(CONTENT, inline);
  }

  private static JSONObject textNode(String text, String mark) throws JSONException {
    JSONObject n = new JSONObject().put(TYPE, TEXT).put(TEXT, text);
    if (mark != null) {
      n.put("marks", new JSONArray().put(new JSONObject().put(TYPE, mark)));
    }
    return n;
  }

  private static JSONArray inlineNodes(String text) throws JSONException {
    JSONArray nodes = new JSONArray();
    Matcher m = INLINE.matcher(text);
    int last = 0;
    while (m.find()) {
      if (m.start() > last) {
        nodes.put(textNode(text.substring(last, m.start()), null));
      }
      String part = m.group();
      if (part.startsWith("**")) {
        nodes.put(textNode(part.substring(2, part.length() - 2), "strong"));
      } else {
        nodes.put(textNode(part.substring(1, part.length() - 1), "code"));
      }
      last = m.end();
    }
    if (last < text.length()) {
      nodes.put(textNode(text.substring(last), null));
    }
    if (nodes.length() == 0) {
      nodes.put(textNode(text.isEmpty() ? " " : text, null));
    }
    return nodes;
  }

  /** Text nodes separated by hard breaks (ADF text cannot hold a newline); no markdown interpretation. */
  private static JSONArray plainNodes(String text) throws JSONException {
    JSONArray nodes = new JSONArray();
    boolean first = true;
    for (String line : text.split("\n")) {
      if (line.isEmpty()) {
        continue;
      }
      if (!first) {
        nodes.put(new JSONObject().put(TYPE, "hardBreak"));
      }
      nodes.put(textNode(line, null));
      first = false;
    }
    if (nodes.length() == 0) {
      nodes.put(textNode(" ", null));
    }
    return nodes;
  }

  // --- small helpers ---

  private static String stripTrailingSlash(String url) {
    String u = url == null ? "" : url;
    return u.endsWith("/") ? u.substring(0, u.length() - 1) : u;
  }

  private static String abbreviate(String body) {
    return body == null ? "" : body.substring(0, Math.min(200, body.length()));
  }
}
