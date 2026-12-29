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
 * All portions are Copyright © 2021–2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */

package com.etendoerp.go.schemaforge;

import java.io.BufferedReader;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import javax.servlet.http.HttpServletRequest;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.hibernate.Session;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;

import com.etendoerp.go.common.BoundedJsonParser;
import com.etendoerp.go.schemaforge.util.NeoAccessHelper;

/**
 * ETP-6615 — {@code POST /sws/neo/invoice-inbox/review-time}: the SPA reports how long a person
 * worked on documents, so the KPI can tell the person's time from the machine's. Body
 * {@code {"entries":[{"id","ms","source"}]}}, between 1 and {@value #MAX_ENTRIES} entries,
 * {@code source} {@code panel} (time with the review panel open and active) or {@code upload} (the
 * document's share of an upload operation).
 *
 * <p>The seconds are added to {@code REVIEW_SECONDS} with {@link InvoiceInboxTiming#addReview}: a
 * native statement that never sets {@code UPDATED}, so a ping never makes the open panel's token
 * stale. A report is clamped, never refused: a panel report to {@value #MAX_PANEL_MS} ms, the upload
 * share of a document to {@value #MAX_UPLOAD_MS} ms (ids repeated in the body are summed per source
 * BEFORE the cap), and the lifetime review time to 4 hours. A document in {@code PROCESSING} is
 * accepted on purpose: the upload share arrives while the documents are still being read. One
 * transaction per request; an entry that cannot be applied says why ({@code not_found},
 * {@code org_not_allowed}, {@code confirmed}, {@code discarded}, {@code not_measured}) and does not
 * stop the others.</p>
 *
 * <p>A built-in endpoint (and not an action of the spec) because it carries many documents per
 * call and an action run emits {@code neo.write.completed}: a ping every 30 seconds would pollute
 * the usage telemetry. Same precedent as the upload and the reprocess.</p>
 */
final class InvoiceInboxReviewTime {

  static final String SEGMENT = "review-time";
  static final int MAX_ENTRIES = 50;
  static final long MAX_PANEL_MS = InvoiceInboxTiming.MAX_PANEL_MS;
  static final long MAX_UPLOAD_MS = InvoiceInboxTiming.MAX_UPLOAD_MS;
  /** Largest request body read: 50 entries of about 80 characters fit a quarter of this. */
  private static final int MAX_BODY_CHARS = 16 * 1024;

  static final String CODE_INVALID_REQUEST = "invalid_request";
  static final String SOURCE_PANEL = "panel";
  static final String SOURCE_UPLOAD = "upload";
  static final String OUTCOME_APPLIED = "applied";
  static final String OUTCOME_IGNORED = "ignored";
  static final String REASON_CONFIRMED = "confirmed";
  static final String REASON_DISCARDED = "discarded";
  static final String REASON_NOT_FOUND = "not_found";
  static final String REASON_ORG_NOT_ALLOWED = "org_not_allowed";
  static final String REASON_NOT_MEASURED = "not_measured";

  private static final String SPEC_NAME = "invoice-inbox";
  private static final String K_ENTRIES = "entries";
  private static final String K_ID = "id";
  private static final String K_MS = "ms";
  private static final String K_SOURCE = "source";
  private static final String K_OUTCOME = "outcome";
  private static final String P_ID = "id";
  private static final String P_CLIENTS = "clients";
  private static final Pattern ID_PATTERN = Pattern.compile("[0-9A-Fa-f]{32}");
  private static final Set<String> SOURCES = Set.of(SOURCE_PANEL, SOURCE_UPLOAD);
  private static final Logger log = LogManager.getLogger(InvoiceInboxReviewTime.class);

  private InvoiceInboxReviewTime() {
  }

  /** The milliseconds a document gets in one request, per source, summed over its entries. */
  static final class Report {
    private long panelMs;
    private long uploadMs;

    /** The seconds to add: each source capped after the sum. */
    BigDecimal seconds() {
      long capped = Math.min(panelMs, MAX_PANEL_MS) + Math.min(uploadMs, MAX_UPLOAD_MS);
      return InvoiceInboxTiming.secondsOfMillis(capped);
    }

    long panelMs() {
      return panelMs;
    }

    long uploadMs() {
      return uploadMs;
    }
  }

  /**
   * Whether the request is this endpoint.
   *
   * @param specName   the first path segment
   * @param entityName the second path segment
   * @param method     the HTTP method
   * @return {@code true} for {@code POST /invoice-inbox/review-time}
   */
  static boolean serves(String specName, String entityName, String method) {
    return SPEC_NAME.equals(specName) && SEGMENT.equals(entityName) && "POST".equals(method);
  }

  /**
   * Runs the endpoint for the current request: the flag first, then the window access, then the body.
   *
   * @param request the POST
   * @return the answer to write; never {@code null}
   */
  static NeoResponse handle(HttpServletRequest request) {
    if (!InvoiceInboxFlag.isEnabled()) {
      return InvoiceInboxUploadEndpoint.featureDisabled();
    }
    if (!NeoAccessHelper.hasWindowAccess(InvoiceInboxUploadEndpoint.WINDOW_ID, "POST")) {
      return NeoErrorResponses.toResponse(403, InvoiceInboxUploadEndpoint.CODE_ACCESS_DENIED,
          NeoAttachmentAuthorizer.ACCESS_DENIED, null);
    }
    return apply(readBody(request));
  }

  /**
   * Applies the reports of a request body.
   *
   * @param text the raw JSON body, may be {@code null}
   * @return 200 with the per-document results; 400 {@code invalid_request}
   */
  static NeoResponse apply(String text) {
    Map<String, Report> reports = parse(text);
    if (reports.isEmpty()) {
      return NeoErrorResponses.toResponse(400, CODE_INVALID_REQUEST,
          InvoiceInboxMessages.text(InvoiceInboxMessages.REVIEW_TIME_INVALID_REQUEST, "max",
              String.valueOf(MAX_ENTRIES)),
          List.of(InvoiceInboxMessages.REVIEW_TIME_INVALID_REQUEST));
    }
    JSONArray results = new JSONArray();
    int applied = 0;
    try {
      for (Map.Entry<String, Report> entry : reports.entrySet()) {
        JSONObject result = applyOne(entry.getKey(), entry.getValue());
        results.put(result);
        if (OUTCOME_APPLIED.equals(result.getString(K_OUTCOME))) {
          applied++;
        }
      }
      OBDal.getInstance().commitAndClose();
    } catch (JSONException e) {
      OBDal.getInstance().rollbackAndClose();
      throw new IllegalStateException("Could not build the review-time answer", e);
    } catch (RuntimeException e) {
      OBDal.getInstance().rollbackAndClose();
      throw e;
    }
    try {
      return NeoResponse.ok(new JSONObject().put(OUTCOME_APPLIED, applied)
          .put(OUTCOME_IGNORED, reports.size() - applied).put("results", results));
    } catch (JSONException e) {
      throw new IllegalStateException("Could not build the review-time answer", e);
    }
  }

  /**
   * The reports of the body by document id, in request order, ids repeated summed per source;
   * empty when the body is not the contract's: not an object, no {@code entries}, none or
   * more than {@value #MAX_ENTRIES}, an id that is not 32 hex characters, a {@code ms} that is not a
   * finite whole number of at least 0, or a {@code source} other than {@code panel} / {@code upload}.
   */
  static Map<String, Report> parse(String text) {
    if (text == null || text.isBlank()) {
      return Map.of();
    }
    try {
      JSONArray array = BoundedJsonParser.parseObject(text).optJSONArray(K_ENTRIES);
      if (array == null || array.length() == 0 || array.length() > MAX_ENTRIES) {
        return Map.of();
      }
      Map<String, Report> reports = new LinkedHashMap<>();
      for (int i = 0; i < array.length(); i++) {
        if (!collect(array.opt(i), reports)) {
          return Map.of();
        }
      }
      return reports;
    } catch (JSONException e) {
      return Map.of();
    }
  }

  private static boolean collect(Object item, Map<String, Report> reports) {
    if (!(item instanceof JSONObject)) {
      return false;
    }
    JSONObject entry = (JSONObject) item;
    Object id = entry.opt(K_ID);
    Object ms = entry.opt(K_MS);
    Object source = entry.opt(K_SOURCE);
    if (!(id instanceof String) || !ID_PATTERN.matcher((String) id).matches()
        || !(source instanceof String) || !SOURCES.contains(source) || !isWholeMillis(ms)) {
      return false;
    }
    // Clamped, in double, to the larger cap BEFORE the long cast, then summed in long: a huge value
    // (9e9, 1e300) must neither overflow nor throw (50 entries of at most 600000 fit a long). The
    // per-source cap is applied to the sum, in seconds().
    long value = (long) Math.min(((Number) ms).doubleValue(), MAX_UPLOAD_MS);
    Report report = reports.computeIfAbsent((String) id, key -> new Report());
    if (SOURCE_PANEL.equals(source)) {
      report.panelMs += value;
    } else {
      report.uploadMs += value;
    }
    return true;
  }

  /** A finite number, whole, at least 0 (Number only: a numeric string is not accepted). */
  private static boolean isWholeMillis(Object ms) {
    if (!(ms instanceof Number)) {
      return false;
    }
    double value = ((Number) ms).doubleValue();
    return Double.isFinite(value) && value >= 0 && value == Math.floor(value);
  }

  /** The outcome of one document: its seconds added, or why they were not. */
  private static JSONObject applyOne(String id, Report report) throws JSONException {
    Object[] row = read(id);
    if (row == null) {
      return ignored(id, REASON_NOT_FOUND);
    }
    if (!InvoiceInboxUploadEndpoint.isWritableOrganization(OBContext.getOBContext(),
        (String) row[1])) {
      return ignored(id, REASON_ORG_NOT_ALLOWED);
    }
    if (InvoiceInboxTiming.addReview(id, clients(), report.seconds()) == 1) {
      return new JSONObject().put(K_ID, id).put(K_OUTCOME, OUTCOME_APPLIED);
    }
    // Not applied: judge by the state it has now (another request may have moved it first).
    Object[] now = read(id);
    return ignored(id, reasonFor(now == null ? row : now));
  }

  /** Why a row cannot take review time: its status, else that it was never measured. */
  static String reasonFor(Object[] row) {
    String status = (String) row[0];
    if ("CONFIRMED".equals(status)) {
      return REASON_CONFIRMED;
    }
    if ("DISCARDED".equals(status)) {
      return REASON_DISCARDED;
    }
    return REASON_NOT_MEASURED;
  }

  private static JSONObject ignored(String id, String reason) throws JSONException {
    return new JSONObject().put(K_ID, id).put(K_OUTCOME, OUTCOME_IGNORED).put("reason", reason);
  }

  /** {status, org} of the row when it belongs to a client the caller can read, else null. */
  private static Object[] read(String id) {
    return (Object[]) session().createNativeQuery("SELECT status, ad_org_id FROM"
        + " etgo_incoming_document WHERE etgo_incoming_document_id = :" + P_ID
        + " AND ad_client_id IN (:" + P_CLIENTS + ")").setParameter(P_ID, id)
        .setParameterList(P_CLIENTS, clients()).uniqueResult();
  }

  private static String[] clients() {
    return OBContext.getOBContext().getReadableClients();
  }

  private static String readBody(HttpServletRequest request) {
    StringBuilder body = new StringBuilder();
    try (BufferedReader reader = request.getReader()) {
      char[] buffer = new char[1024];
      int read;
      while ((read = reader.read(buffer)) != -1 && body.length() <= MAX_BODY_CHARS) {
        body.append(buffer, 0, read);
      }
    } catch (IOException e) {
      log.warn("Invoice inbox review-time: the body could not be read: {}", e.getMessage());
      return null;
    }
    return body.length() > MAX_BODY_CHARS ? null : body.toString();
  }

  private static Session session() {
    return OBDal.getInstance().getSession();
  }
}
