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
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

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
 * ETP-6361 — {@code POST /sws/neo/invoice-inbox/reprocess}: reads again the documents the user
 * selected. Body {@code {"ids": [...]}}, at most {@value #MAX_DOCUMENTS} distinct ids.
 *
 * <p>For each reprocessable document ({@code PENDING_REVIEW}, {@code READY}, {@code ERROR}) the row
 * goes back to {@code PROCESSING} in one conditional statement (lease cleared, passes reset, code
 * cleared, review flag cleared) and is handed to {@link InvoiceInboxProcessor}, the worker that
 * reads the main attachment with ONE new OCR call, matches it again and re-applies the user's edits
 * ({@link InvoiceInboxReprocessMerge}). The row carries a {@link #MARKER} in {@code ERROR_DETAIL}
 * while it waits, which is what tells the worker this pass is a reprocess; no schema change. A
 * document that cannot be reprocessed does not stop the others: its entry says why
 * ({@code processing}, {@code confirmed}, {@code discarded}, {@code not_found},
 * {@code org_not_allowed}).</p>
 *
 * <p>The tenant is judged on every row (an id of another client is {@code not_found}); the
 * organization must be writable by the role, as for {@code discard}. The request is refused as a
 * whole, queueing nothing, when it has no ids or more than {@value #MAX_DOCUMENTS}.</p>
 */
final class InvoiceInboxReprocess {

  static final String SEGMENT = "reprocess";
  static final int MAX_DOCUMENTS = 20;
  /** Largest request body read (20 ids of 32 characters fit in a tenth of this). */
  private static final int MAX_BODY_CHARS = 16 * 1024;

  static final String CODE_INVALID_REQUEST = "invalid_request";
  static final String CODE_TOO_MANY = "too_many_documents";

  static final String OUTCOME_QUEUED = "queued";
  static final String OUTCOME_SKIPPED = "skipped";
  static final String REASON_PROCESSING = "processing";
  static final String REASON_CONFIRMED = "confirmed";
  static final String REASON_DISCARDED = "discarded";
  static final String REASON_NOT_FOUND = "not_found";
  static final String REASON_ORG_NOT_ALLOWED = "org_not_allowed";

  /**
   * Stored in {@code ERROR_DETAIL} of a requeued row, in the format of
   * {@link InvoiceInboxFailureDetail} so any reader that parses the column understands it.
   */
  static final String MARKER_CODE = "reprocess";
  static final String MARKER = "{\"v\":1,\"code\":\"" + MARKER_CODE
      + "\",\"params\":{},\"text\":\"Reprocessing\"}";

  private static final String SPEC_NAME = "invoice-inbox";
  private static final String P_ID = "id";
  private static final String P_CLIENTS = "clients";
  private static final String P_STATES = "states";
  private static final String P_USER = "user";
  private static final String K_STATUS = "status";
  private static final String K_OUTCOME = "outcome";
  private static final Set<String> REPROCESSABLE = Set.of("PENDING_REVIEW", "READY", "ERROR");
  private static final Logger log = LogManager.getLogger(InvoiceInboxReprocess.class);

  private InvoiceInboxReprocess() {
  }

  /**
   * Whether the request is this endpoint.
   *
   * @param specName   the first path segment
   * @param entityName the second path segment
   * @param method     the HTTP method
   * @return {@code true} for {@code POST /invoice-inbox/reprocess}
   */
  static boolean serves(String specName, String entityName, String method) {
    return SPEC_NAME.equals(specName) && SEGMENT.equals(entityName) && "POST".equals(method);
  }

  /**
   * Whether a stored {@code ERROR_DETAIL} is the reprocess marker.
   *
   * @param errorDetail the column value, may be {@code null}
   * @return {@code true} for the marker
   */
  static boolean isMarker(String errorDetail) {
    return errorDetail != null && InvoiceInboxFailureDetail.parse(errorDetail)
        .map(detail -> MARKER_CODE.equals(detail.code())).orElse(false);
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
    return reprocess(readBody(request));
  }

  /**
   * Reprocesses the documents of a request body.
   *
   * @param text the raw JSON body, may be {@code null}
   * @return 200 with the per-document results; 400 {@code invalid_request} or
   *         {@code too_many_documents}
   */
  static NeoResponse reprocess(String text) {
    List<String> ids = parseIds(text);
    if (ids.isEmpty() || ids.size() > MAX_DOCUMENTS) {
      return refuseIds(ids);
    }
    JSONArray results = new JSONArray();
    List<String> queued = new ArrayList<>();
    try {
      for (String id : ids) {
        JSONObject result = requeue(id);
        results.put(result);
        if (OUTCOME_QUEUED.equals(result.getString(K_OUTCOME))) {
          queued.add(id);
        }
      }
      // Committed BEFORE the worker is told: it claims only rows it can see as PROCESSING.
      OBDal.getInstance().commitAndClose();
    } catch (JSONException e) {
      OBDal.getInstance().rollbackAndClose();
      throw new IllegalStateException("Could not build the reprocess answer", e);
    } catch (RuntimeException e) {
      OBDal.getInstance().rollbackAndClose();
      throw e;
    }
    queued.forEach(InvoiceInboxProcessor::submit);
    try {
      return NeoResponse.ok(new JSONObject().put(OUTCOME_QUEUED, queued.size())
          .put(OUTCOME_SKIPPED, ids.size() - queued.size()).put("results", results));
    } catch (JSONException e) {
      throw new IllegalStateException("Could not build the reprocess answer", e);
    }
  }

  /** The distinct ids of the body in request order; empty when the body is not the contract's. */
  static List<String> parseIds(String text) {
    if (text == null || text.isBlank()) {
      return List.of();
    }
    try {
      JSONArray array = BoundedJsonParser.parseObject(text).optJSONArray("ids");
      if (array == null) {
        return List.of();
      }
      Set<String> ids = new LinkedHashSet<>();
      for (int i = 0; i < array.length(); i++) {
        Object value = array.get(i);
        if (!(value instanceof String) || ((String) value).isBlank()) {
          return List.of();
        }
        ids.add(((String) value).trim());
      }
      return new ArrayList<>(ids);
    } catch (JSONException e) {
      return List.of();
    }
  }

  private static NeoResponse refuseIds(List<String> ids) {
    if (ids.size() > MAX_DOCUMENTS) {
      return NeoErrorResponses.toResponse(400, CODE_TOO_MANY,
          InvoiceInboxMessages.text(InvoiceInboxMessages.REPROCESS_TOO_MANY, "max",
              String.valueOf(MAX_DOCUMENTS), "count", String.valueOf(ids.size())),
          List.of(InvoiceInboxMessages.REPROCESS_TOO_MANY));
    }
    return NeoErrorResponses.toResponse(400, CODE_INVALID_REQUEST,
        InvoiceInboxMessages.text(InvoiceInboxMessages.REPROCESS_INVALID_REQUEST, "max",
            String.valueOf(MAX_DOCUMENTS)), List.of(InvoiceInboxMessages.REPROCESS_INVALID_REQUEST));
  }

  /** The outcome of one document: requeued in one conditional statement, or why it was not. */
  private static JSONObject requeue(String id) throws JSONException {
    Object[] row = read(id);
    if (row == null) {
      return skipped(id, REASON_NOT_FOUND, null);
    }
    String status = (String) row[0];
    if (!InvoiceInboxUploadEndpoint.isWritableOrganization(OBContext.getOBContext(),
        (String) row[1])) {
      return skipped(id, REASON_ORG_NOT_ALLOWED, status);
    }
    if (REPROCESSABLE.contains(status) && claim(id) == 1) {
      return new JSONObject().put(P_ID, id).put(K_OUTCOME, OUTCOME_QUEUED)
          .put(K_STATUS, "PROCESSING");
    }
    // Not reprocessable, or another request moved it first: judge by the state it has now.
    Object[] now = read(id);
    return skipped(id, reasonFor(now == null ? status : (String) now[0]),
        now == null ? status : (String) now[0]);
  }

  /** Why a document in this state cannot be reprocessed. */
  static String reasonFor(String status) {
    if ("CONFIRMED".equals(status)) {
      return REASON_CONFIRMED;
    }
    if ("DISCARDED".equals(status)) {
      return REASON_DISCARDED;
    }
    return REASON_PROCESSING;
  }

  private static JSONObject skipped(String id, String reason, String status) throws JSONException {
    JSONObject out = new JSONObject().put(P_ID, id).put(K_OUTCOME, OUTCOME_SKIPPED)
        .put("reason", reason);
    if (status != null) {
      out.put(K_STATUS, status);
    }
    return out;
  }

  /** {status, org} of the row when it belongs to a client the caller can read, else null. */
  private static Object[] read(String id) {
    return (Object[]) session().createNativeQuery("SELECT status, ad_org_id FROM"
        + " etgo_incoming_document WHERE etgo_incoming_document_id = :" + P_ID
        + " AND ad_client_id IN (:" + P_CLIENTS + ")").setParameter(P_ID, id)
        .setParameterList(P_CLIENTS, OBContext.getOBContext().getReadableClients())
        .uniqueResult();
  }

  /**
   * The atomic requeue: only while the row is in a reprocessable state. Keeps the stored extraction
   * and document (the baseline and the user's edits the worker needs); the previous failure detail
   * is replaced by the marker.
   */
  private static int claim(String id) {
    return session().createNativeQuery("UPDATE etgo_incoming_document SET status = 'PROCESSING',"
        + " error_code = NULL, error_detail = :marker, processing_lease = NULL,"
        + " processing_attempts = 0, reviewed = 'N', updated = now(), updatedby = :" + P_USER
        + ", " + InvoiceInboxTiming.START_EXTRACTION
        + " WHERE etgo_incoming_document_id = :" + P_ID + " AND status IN (:" + P_STATES + ")"
        + " AND ad_client_id IN (:" + P_CLIENTS + ")")
        .setParameter("marker", MARKER)
        .setParameter(P_USER, OBContext.getOBContext().getUser().getId())
        .setParameter(P_ID, id).setParameterList(P_STATES, REPROCESSABLE)
        .setParameterList(P_CLIENTS, OBContext.getOBContext().getReadableClients())
        .executeUpdate();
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
      log.warn("Invoice inbox reprocess: the body could not be read: {}", e.getMessage());
      return null;
    }
    return body.length() > MAX_BODY_CHARS ? null : body.toString();
  }

  private static Session session() {
    return OBDal.getInstance().getSession();
  }
}
