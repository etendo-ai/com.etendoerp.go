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

package com.etendoerp.go.schemaforge;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.List;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.common.invoice.Invoice;
import org.openbravo.module.sii.utils.SIIRecordStatus;

/**
 * ETP-6284 — what the AEAT answered about each record of an invoice that "Enviar a SII" just sent,
 * so a send the AEAT only partly accepted is not reported as a plain success.
 *
 * <p><b>Why.</b> The Classic {@code MultiEnvioFactura} counts successes per AEAT response line,
 * not per invoice: an import invoice sent as F1 + F5 whose F1 was rejected (1117) and whose F5 was
 * accepted ends with one success, so the process answers {@code severity: success} although the
 * header is now {@code IN}. A record accepted with errors ({@code AE}) is a success there too.
 *
 * <p><b>Source of truth.</b> The {@code aeatsii_facturas} rows this send wrote (created at or after
 * the moment the send started), read through {@link SIIRecordStatus}: the newest row of each record
 * holds the AEAT verdict and message. Rows of records this send did not touch (an accepted record
 * that is never resent) are left out, so an old {@code AE} is not reported again on every resend
 * of a pending record. An invoice without identified records (one unit, as before records existed)
 * falls back to its header status.
 *
 * <p><b>Effect.</b> Only on a 2xx answer (a refused send is already an error) with at least one
 * {@code IN} or {@code AE} record: the body gets {@code status: "warning"}, a {@code message}
 * worded in the request language that names each such record and its AEAT error, the same text as
 * a {@code warning} entry of {@code messages}, and {@code siiRecordIssues}
 * ({@code [{type, number, estado, motivo}]}) for a client that words it itself (the SPA send modal).
 * The answer stays 200: the invoice was sent. This is the {@code sii-send} action's own behaviour,
 * so REST and MCP (which both reach it through the invoice header customization) get the same.
 */
final class SiiSendOutcome {

  private static final Logger log = LogManager.getLogger(SiiSendOutcome.class);

  static final String STATUS_REJECTED = "IN";
  static final String STATUS_ACCEPTED_WITH_ERRORS = "AE";
  static final String KEY_REJECTED = "ETGO_SiiSendRecordsRejected";
  static final String KEY_ACCEPTED_WITH_ERRORS = "ETGO_SiiSendRecordsAcceptedWithErrors";
  static final String FIELD_ISSUES = "siiRecordIssues";
  private static final String FIELD_STATUS = "status";
  private static final String FIELD_MESSAGE = "message";
  private static final String FIELD_ESTADO = "estado";
  private static final String FIELD_MOTIVO = "motivo";
  private static final String WARNING = "warning";

  private SiiSendOutcome() {
  }

  /**
   * Turns a successful send answer into a warning when the AEAT rejected, or accepted with errors,
   * a record this send wrote. Total: any failure leaves {@code response} as it was.
   *
   * @param response  the answer of the Classic send process
   * @param invoiceId the invoice just sent
   * @param since     the moment the send started
   * @param language  the request language, captured before the Classic call
   * @return {@code response}, its body updated in place when it applies
   */
  static NeoResponse apply(NeoResponse response, String invoiceId, Date since, String language) {
    if (!isSuccessful(response)) {
      return response;
    }
    try {
      Invoice invoice = OBDal.getInstance().get(Invoice.class, invoiceId);
      if (invoice == null) {
        return response;
      }
      SIIRecordStatus.History history = SIIRecordStatus.of(SIIRecordStatus.loadRows(invoice));
      JSONArray issues = history != null ? issuesOf(history.getLatestRows(), since)
          : headerIssues(invoice);
      return withIssues(response, issues, language);
    } catch (Exception | LinkageError e) {
      log.debug("Could not read the SII record outcome of invoice {}: {}", invoiceId,
          e.getMessage());
      return response;
    }
  }

  /**
   * The records written at or after {@code since} whose newest state is rejected or accepted with
   * errors, rejected ones first, each as {@code {type, number, estado, motivo}}.
   *
   * @param latestRows the newest row of each record ({@link SIIRecordStatus.History#getLatestRows})
   * @param since      the moment the send started; {@code null} takes every row
   * @return the issues, empty when every record of this send was accepted
   */
  static JSONArray issuesOf(Collection<SIIRecordStatus.Row> latestRows, Date since)
      throws JSONException {
    List<SIIRecordStatus.Row> rejected = new ArrayList<>();
    List<SIIRecordStatus.Row> withErrors = new ArrayList<>();
    for (SIIRecordStatus.Row row : latestRows) {
      if (since != null && (row.getCreated() == null || row.getCreated().before(since))) {
        continue;
      }
      if (STATUS_REJECTED.equals(row.getStatus())) {
        rejected.add(row);
      } else if (STATUS_ACCEPTED_WITH_ERRORS.equals(row.getStatus())) {
        withErrors.add(row);
      }
    }
    JSONArray issues = new JSONArray();
    for (SIIRecordStatus.Row row : rejected) {
      issues.put(issue(row.getKey().getType(), row.getKey().getNumber(), row.getStatus(),
          row.getReason()));
    }
    for (SIIRecordStatus.Row row : withErrors) {
      issues.put(issue(row.getKey().getType(), row.getKey().getNumber(), row.getStatus(),
          row.getReason()));
    }
    return issues;
  }

  /** An invoice without identified records: its header status, when rejected or with errors. */
  private static JSONArray headerIssues(Invoice invoice) throws JSONException {
    JSONArray issues = new JSONArray();
    String estado = invoice.getAeatsiiEstado();
    if (STATUS_REJECTED.equals(estado) || STATUS_ACCEPTED_WITH_ERRORS.equals(estado)) {
      issues.put(issue("", "", estado, invoice.getAeatsiiErrorMsg()));
    }
    return issues;
  }

  private static JSONObject issue(String type, String number, String estado, String motivo)
      throws JSONException {
    return new JSONObject()
        .put("type", StringUtils.defaultString(type))
        .put("number", StringUtils.defaultString(number))
        .put(FIELD_ESTADO, StringUtils.defaultString(estado))
        .put(FIELD_MOTIVO, StringUtils.defaultString(motivo));
  }

  /**
   * Marks {@code response} as a warning carrying {@code issues}, or leaves it as it is when there
   * are none.
   *
   * @param response a successful send answer
   * @param issues   from {@link #issuesOf}
   * @param language the request language
   * @return {@code response}
   */
  static NeoResponse withIssues(NeoResponse response, JSONArray issues, String language)
      throws JSONException {
    if (issues == null || issues.length() == 0 || response.getBody() == null) {
      return response;
    }
    String text = describe(issues, language);
    JSONObject body = response.getBody();
    body.put(FIELD_STATUS, WARNING);
    body.put(FIELD_MESSAGE, text);
    body.put(FIELD_ISSUES, issues);
    NeoHints.addMessage(body, false, NeoHints.TYPE_WARNING, text);
    return response;
  }

  /**
   * One sentence per kind present, rejected first, each listing its records as
   * {@code "F1: <AEAT error>"}.
   */
  static String describe(JSONArray issues, String language) throws JSONException {
    List<String> rejected = new ArrayList<>();
    List<String> withErrors = new ArrayList<>();
    for (int i = 0; i < issues.length(); i++) {
      JSONObject issue = issues.getJSONObject(i);
      String line = label(issue);
      if (STATUS_REJECTED.equals(issue.optString(FIELD_ESTADO))) {
        rejected.add(line);
      } else {
        withErrors.add(line);
      }
    }
    List<String> sentences = new ArrayList<>();
    if (!rejected.isEmpty()) {
      sentences.add(NeoMessageText.text(KEY_REJECTED, language, String.join("; ", rejected)));
    }
    if (!withErrors.isEmpty()) {
      sentences.add(NeoMessageText.text(KEY_ACCEPTED_WITH_ERRORS, language,
          String.join("; ", withErrors)));
    }
    return String.join(" ", sentences);
  }

  private static String label(JSONObject issue) {
    String type = issue.optString("type");
    String motivo = issue.optString(FIELD_MOTIVO);
    if (StringUtils.isBlank(type)) {
      return motivo;
    }
    return StringUtils.isBlank(motivo) ? type : type + ": " + motivo;
  }

  private static boolean isSuccessful(NeoResponse response) {
    return response != null && response.getHttpStatus() >= 200 && response.getHttpStatus() < 300
        && response.getBody() != null;
  }
}
