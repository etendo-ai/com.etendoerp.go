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

package com.etendoerp.go.attributes;

/**
 * When the custom fields of a record stop being editable, declared per window in {@link CustomFieldTargets}
 * (ETP-6588). The rule names columns, never entities: {@link AttributeTargetResolver#isEditable} reads them from the
 * record generically.
 */
public enum CustomFieldLock {

  /** A document: editable only while {@code DocStatus} is draft and, when the table has it, {@code Processed} is not Y. */
  DOCUMENT(ConfigurableAttributeRules.MSG_RECORD_NOT_EDITABLE),

  /** A document without a {@code DocStatus} column: editable only while {@code Processed} is not Y. */
  PROCESSED(ConfigurableAttributeRules.MSG_RECORD_PROCESSED),

  /** A master, asset or project: always editable, so its key is never shown. */
  NONE(ConfigurableAttributeRules.MSG_RECORD_NOT_EDITABLE);

  private final String messageKey;

  CustomFieldLock(String messageKey) {
    this.messageKey = messageKey;
  }

  /** @return the message key of the refusal of a write on a record this rule closes */
  public String messageKey() {
    return messageKey;
  }
}
