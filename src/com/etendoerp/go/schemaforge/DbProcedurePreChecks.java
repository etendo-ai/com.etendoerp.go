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

import org.codehaus.jettison.json.JSONObject;
import org.openbravo.model.ad.ui.Process;

/**
 * The refusals of a DB procedure call ({@code NeoProcessService.executeDbProcedure}), answered before anything is
 * written on the record: the DocAction rules of a requested action, then the generic record-process guards.
 * Extracted from {@link NeoProcessService} to keep that class within its method budget (ETP-6693).
 *
 * <p>Pure structure: it names no entity and no action value.</p>
 */
final class DbProcedurePreChecks {

  private DbProcedurePreChecks() {
  }

  /**
   * The first refusal of a DB procedure call, or {@code null} to let the procedure run.
   *
   * @param process   the procedure about to run
   * @param params    the process parameters
   * @param tabId     the {@code inpTabId} of the call, or {@code null}
   * @param recordId  the record id
   * @param docAction the requested DocAction ({@link DocActionResolution#requestedDocAction}), or {@code null}
   * @return the refusal, or {@code null}
   */
  static NeoResponse refusal(Process process, JSONObject params, String tabId, String recordId, String docAction) {
    if (docAction != null && tabId != null) {
      // ETP-6013 — Reactivate on a draft is refused with an explanation, not the procedure's
      // ActionNotSupported. Before anything is written on the record.
      NeoResponse notReactivatable = DocActionReactivationRule.refusal(tabId, recordId, docAction);
      if (notReactivatable != null) {
        return notReactivatable;
      }
      // ETP-5783 — a document already in the status this action leads to has nothing to run.
      NeoResponse alreadyApplied = DocActionIdempotency.alreadyApplied(tabId, recordId, docAction);
      if (alreadyApplied != null) {
        return alreadyApplied;
      }
    }
    // ETP-6693 — the generic record-process guards (custom fields: mandatory ones filled before completing),
    // on the DocAction value that will run, only for the DocAction procedure itself. Also when the request names
    // no docAction: the SPA's Confirm sends fieldValues.documentAction and the procedure runs the stored value.
    return NeoRecordProcessGuards.beforeDocAction(tabId, recordId, params, process);
  }
}
