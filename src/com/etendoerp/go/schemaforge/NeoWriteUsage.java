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
 * All portions are Copyright (C) 2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */

package com.etendoerp.go.schemaforge;

import java.util.Locale;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.usageevents.UsageEvent;
import com.etendoerp.go.usageevents.UsageEventRecorder;
import com.etendoerp.go.usageevents.UsageEventTypes;

/**
 * ETP-6557 — records one {@value UsageEventTypes#NEO_WRITE_COMPLETED} usage event per business write,
 * whatever the channel, so the share of writes made by agents can be measured against every write.
 *
 * <p>One row per write: {@code source} is the {@link NeoWriteChannel} of the thread
 * ({@code rest}, {@code mcp}, {@code rest_batch}, {@code mcp_batch}), {@code target} the
 * {@code spec/entity}, {@code action} one of {@link #ACTION_CREATE}, {@link #ACTION_UPDATE},
 * {@link #ACTION_DELETE}, {@link #ACTION_ACTION}, {@code outcome} {@code ok}/{@code error}.
 * {@code properties} carry the {@code recordId} (to count distinct documents), the MCP client name
 * on an MCP channel and the agent chat conversation when the caller named one.</p>
 *
 * <p>The call sites are the entry points of a write, never the DAL layer, so a write that touches
 * many rows (a header and its lines) is still one event:</p>
 * <ul>
 *   <li>a single REST CRUD write — {@code NeoTelemetryService#measureBackendOperation};</li>
 *   <li>a single REST action — {@code NeoSubEndpointDispatcher} on {@code POST .../action/...};</li>
 *   <li>every operation of a batch (REST or MCP, sync or job row) — {@code BatchService
 *       #executeBatch}, once the batch committed or failed;</li>
 *   <li>a single MCP create, update, delete or action, and each document of
 *       {@code etendo_action_batch} — {@code McpToolRouter}.</li>
 * </ul>
 *
 * <p>Non-blocking and total: {@link UsageEventRecorder#submit} only enqueues, and nothing here may
 * throw into the write it describes.</p>
 */
public final class NeoWriteUsage {

  private static final Logger log = LogManager.getLogger(NeoWriteUsage.class);

  /** A record was created. */
  public static final String ACTION_CREATE = "create";
  /** A record was updated. */
  public static final String ACTION_UPDATE = "update";
  /** A record was deleted. */
  public static final String ACTION_DELETE = "delete";
  /** A record action (button, document action) ran. */
  public static final String ACTION_ACTION = "action";

  static final String PROP_RECORD_ID = "recordId";
  static final String PROP_CLIENT_NAME = "clientName";
  static final String PROP_CONVERSATION_KEY = "conversationKey";

  /** Error code of a write that threw instead of answering. */
  static final String ERROR_EXCEPTION = "server_error";
  /** Longest {@code error.code} kept as is; anything longer is not a canonical code. */
  private static final int MAX_ERROR_CODE = 60;

  private NeoWriteUsage() {
  }

  /**
   * One business write, as its entry point saw it.
   *
   * @param spec       the spec addressed
   * @param entity     the entity of the spec, or null when the spec is the whole target
   * @param action     {@link #ACTION_CREATE}, {@link #ACTION_UPDATE}, {@link #ACTION_DELETE} or
   *                   {@link #ACTION_ACTION}
   * @param ok         whether the write succeeded
   * @param errorCode  canonical error code of a failed write, or null
   * @param recordId   the record written, or null when unknown (a failed create)
   * @param durationMs how long the write took, or null when not measured
   */
  public record Write(String spec, String entity, String action, boolean ok, String errorCode,
      String recordId, Long durationMs) {
  }

  /**
   * Records one write on the current thread's channel and caller. Never throws.
   *
   * @param write the write; ignored when null
   */
  public static void recordWrite(Write write) {
    if (write == null) {
      return;
    }
    try {
      UsageEventRecorder.submit(build(write, NeoWriteChannel.current(),
          NeoWriteChannel.currentCaller()).fromContext().build());
    } catch (Throwable t) { // NOSONAR — usage recording must never fail the write it describes.
      log.debug("Could not record a business write usage event.", t);
    }
  }

  /**
   * Records one write answered by a {@link NeoResponse} (the REST entry points). Never throws.
   *
   * @param spec           the spec addressed
   * @param entity         the entity addressed
   * @param action         the write action; nothing is recorded when null
   * @param response       the answer, or null when the write threw
   * @param recordId       the record addressed by the path, or null (a create reads it from the
   *                       answer)
   * @param startedAtNanos {@link System#nanoTime()} when the write started
   */
  public static void recordResponse(String spec, String entity, String action,
      NeoResponse response, String recordId, long startedAtNanos) {
    if (action == null) {
      return;
    }
    try {
      boolean ok = response != null && response.getHttpStatus() >= 200
          && response.getHttpStatus() < 300;
      String id = recordId;
      if (id == null && ok) {
        id = BatchService.extractRecordId(response.getBody());
      }
      long durationMs = Math.max(0L, (System.nanoTime() - startedAtNanos) / 1_000_000L);
      recordWrite(new Write(spec, entity, action, ok, ok ? null : errorCodeOf(response), id,
          durationMs));
    } catch (Throwable t) { // NOSONAR — usage recording must never fail the write it describes.
      log.debug("Could not record a business write usage event.", t);
    }
  }

  /**
   * A canonical code for a failed answer: the {@code error.code} the body carries, else
   * {@code http_<status>}; {@value #ERROR_EXCEPTION} when the write threw. Never a message.
   */
  static String errorCodeOf(NeoResponse response) {
    if (response == null) {
      return ERROR_EXCEPTION;
    }
    JSONObject body = response.getBody();
    JSONObject error = body != null ? body.optJSONObject("error") : null;
    String code = error != null ? StringUtils.trimToNull(error.optString("code", null)) : null;
    return code != null && code.length() <= MAX_ERROR_CODE ? code
        : "http_" + response.getHttpStatus();
  }

  /**
   * The event without its who-columns.
   *
   * @param write   the write
   * @param channel the write channel, used as the source
   * @param caller  the MCP caller, {@link NeoWriteChannel.Caller#NONE} when none
   * @return the builder, ready for {@code fromContext()}
   */
  static UsageEvent.Builder build(Write write, String channel, NeoWriteChannel.Caller caller) {
    NeoWriteChannel.Caller who = caller != null ? caller : NeoWriteChannel.Caller.NONE;
    UsageEvent.Builder builder = UsageEvent.builder()
        .eventType(UsageEventTypes.NEO_WRITE_COMPLETED)
        .source(channel)
        .target(target(write.spec(), write.entity()))
        .action(write.action())
        .outcome(write.ok() ? UsageEvent.OUTCOME_OK : UsageEvent.OUTCOME_ERROR)
        .errorCode(write.ok() ? null : StringUtils.trimToNull(write.errorCode()))
        .durationMs(write.durationMs())
        .property(PROP_RECORD_ID, StringUtils.trimToNull(write.recordId()))
        .property(PROP_CONVERSATION_KEY, who.conversationKey());
    if (StringUtils.startsWith(channel, NeoWriteChannel.MCP)) {
      builder.property(PROP_CLIENT_NAME, who.clientName());
    }
    return builder;
  }

  /**
   * The write action of an HTTP method.
   *
   * @param httpMethod the method of the write
   * @return {@link #ACTION_CREATE} for POST, {@link #ACTION_UPDATE} for PUT/PATCH,
   *     {@link #ACTION_DELETE} for DELETE, null otherwise
   */
  public static String actionForMethod(String httpMethod) {
    switch (StringUtils.defaultString(httpMethod).toUpperCase(Locale.ROOT)) {
      case "POST":
        return ACTION_CREATE;
      case "PUT":
      case "PATCH":
        return ACTION_UPDATE;
      case "DELETE":
        return ACTION_DELETE;
      default:
        return null;
    }
  }

  /** @return {@code spec/entity}, {@code spec} alone, or null */
  static String target(String spec, String entity) {
    String s = StringUtils.trimToNull(spec);
    String e = StringUtils.trimToNull(entity);
    if (s == null) {
      return e;
    }
    return e == null ? s : s + "/" + e;
  }
}
