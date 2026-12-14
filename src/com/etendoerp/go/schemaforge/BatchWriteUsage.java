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

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;

/**
 * ETP-6557 — the business write usage events of one {@link BatchService} batch, on the batch's
 * channel ({@code rest_batch} or {@code mcp_batch}, read while its scope is open).
 */
final class BatchWriteUsage {

  private static final Logger log = LogManager.getLogger(BatchWriteUsage.class);

  private BatchWriteUsage() {
  }

  /**
   * A committed batch records every operation as {@code ok}; a refused one records only the
   * refused operation as {@code error}, because the rollback undid the ones before it; a batch that
   * failed as a whole (the commit itself, index -1) records each operation that had run as
   * {@code error}. Never throws.
   *
   * @param operations the operations of the batch
   * @param opResults  the per-operation results, one per operation that succeeded, in order
   * @param failure    the failure body, or null for a committed batch
   */
  static void recordBatchWrites(JSONArray operations, JSONArray opResults, JSONObject failure) {
    try {
      if (failure == null) {
        for (int i = 0; i < opResults.length(); i++) {
          JSONObject result = opResults.optJSONObject(i);
          recordBatchWrite(operations.optJSONObject(i), true, null,
              result != null ? result.optString(BatchService.FIELD_RECORD_ID, null) : null);
        }
        return;
      }
      JSONObject failedAt = failure.optJSONObject("failedAt");
      int index = failedAt != null ? failedAt.optInt("index", -1) : -1;
      String errorCode = batchErrorCode(failure.optJSONObject(BatchService.KEY_ERROR));
      if (index >= 0) {
        recordBatchWrite(operations.optJSONObject(index), false, errorCode, null);
        return;
      }
      for (int i = 0; i < opResults.length(); i++) {
        recordBatchWrite(operations.optJSONObject(i), false, errorCode, null);
      }
    } catch (RuntimeException e) {
      log.debug("[BATCH] could not record the batch write usage events", e);
    }
  }

  private static void recordBatchWrite(JSONObject op, boolean ok, String errorCode,
      String recordId) {
    if (op == null) {
      return;
    }
    boolean delete = BatchService.isDeleteOperation(op);
    String id = recordId != null || !delete ? recordId
        : op.optString(BatchService.FIELD_RECORD_ID, null);
    NeoWriteUsage.recordWrite(new NeoWriteUsage.Write(op.optString(BatchService.FIELD_SPEC, null),
        op.optString(BatchService.FIELD_ENTITY, null),
        delete ? NeoWriteUsage.ACTION_DELETE : NeoWriteUsage.ACTION_CREATE, ok, errorCode, id,
        null));
  }

  /** The canonical code of a batch failure: the operation's own error code, else its status. */
  private static String batchErrorCode(JSONObject error) {
    if (error == null) {
      return NeoWriteUsage.ERROR_EXCEPTION;
    }
    JSONObject detail = error.optJSONObject("detail");
    JSONObject nested = detail != null ? detail.optJSONObject(BatchService.KEY_ERROR) : null;
    String code = nested != null ? StringUtils.trimToNull(nested.optString("code", null)) : null;
    return code != null ? code : "http_" + error.optInt("status", 500);
  }
}
