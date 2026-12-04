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

package com.etendoerp.go.schemaforge.handlers;

import java.util.List;

import com.etendoerp.go.attributes.CustomFieldsFlag;
import com.etendoerp.go.schemaforge.NeoContext;
import com.etendoerp.go.schemaforge.NeoExtension;
import com.etendoerp.go.schemaforge.NeoHandler;
import com.etendoerp.go.schemaforge.NeoResponse;

/**
 * ETP-6587 — keeps the {@code attributeValue} entity of the {@code attribute-definition} spec
 * (the typed values of a record, {@code ETGO_ATTR_RECORD_VALUE}) behind the {@code custom-fields} flag.
 *
 * <p>Bound with {@link NeoExtension}, which {@code NeoExtensionDispatcher} resolves for every
 * surface on every channel (REST single and batch, MCP), so the pre-hook refusal covers reads,
 * creates, updates and deletes alike. {@link CustomFieldsFlag} stays the one evaluator of the
 * key. With the flag on it answers {@code null} and the default handling runs unchanged.</p>
 */
@NeoExtension(spec = "attribute-definition", entity = "attributeValue")
public class AttributeValueHandler implements NeoHandler {

  @Override
  public NeoResponse handle(NeoContext context) {
    return CustomFieldsFlag.refusalIfDisabled();
  }

  /**
   * Off, matches no row: closes the {@code ?_distinct=} value fetch, which never runs
   * {@link #handle}.
   */
  @Override
  public List<String> readPredicates(NeoContext context) {
    return CustomFieldsFlag.readPredicatesIfDisabled();
  }
}
