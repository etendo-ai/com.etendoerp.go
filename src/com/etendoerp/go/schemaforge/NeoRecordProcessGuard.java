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

import org.openbravo.model.ad.ui.Tab;

/**
 * A generic, CDI-discovered check that runs before a record's process (ETP-6693), for features that apply to any
 * window they declare (they are not one entity's customization, so they cannot be a {@link NeoHandler}). Modelled on
 * {@link NeoListContributor}.
 *
 * <p>Implementations live in their feature package, are annotated {@code @Dependent} and are found with
 * {@code WeldUtils.getInstances}; shared code reaches them only through {@link NeoRecordProcessGuards}. Both methods
 * must decline cheaply ({@code null}) for a process they do not care about, because they run before every DocAction
 * procedure and every button process. A refusal is answered 422 {@code business_rule} by
 * {@link NeoRecordProcessGuards#response}, so every guard answers in the same envelope.</p>
 */
public interface NeoRecordProcessGuard {

  /**
   * Why a process is refused.
   *
   * @param messageKey the {@code neo_hints} / {@code AD_MESSAGE} key, published in {@code messageKeys}
   * @param message    the text, already worded in the request language
   * @param field      the field the refusal is about, published in {@code error.field}; may be {@code null}
   */
  record Refusal(String messageKey, String message, String field) {
  }

  /**
   * Whether the guard can refuse anything at all right now (e.g. its feature flag is on). Checked before the runner
   * reads the record, so a guard that is off costs no query. Must be cheap.
   *
   * @return {@code false} to be skipped for this call
   */
  default boolean isActive() {
    return true;
  }

  /**
   * Before a DocAction-style procedure runs on a record (or the invoice completion that replaces it).
   *
   * @param tab       the AD tab whose table holds the record
   * @param recordId  the record id
   * @param docAction the DocAction value that will run (the effective one, not merely the requested one)
   * @return the refusal, or {@code null} to let the process run
   */
  default Refusal beforeDocAction(Tab tab, String recordId, String docAction) {
    return null;
  }

  /**
   * Before the process of a button column runs on a record.
   *
   * @param tab          the AD tab whose table holds the record
   * @param recordId     the record id
   * @param buttonColumn the database name of the button column
   * @return the refusal, or {@code null} to let the process run
   */
  default Refusal beforeButton(Tab tab, String recordId, String buttonColumn) {
    return null;
  }
}
