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

import com.etendoerp.go.attributes.CustomFieldsAdminGate;
import com.etendoerp.go.attributes.CustomFieldsFlag;
import com.etendoerp.go.schemaforge.NeoContext;
import com.etendoerp.go.schemaforge.NeoExtension;
import com.etendoerp.go.schemaforge.NeoHandler;
import com.etendoerp.go.schemaforge.NeoResponse;

/**
 * ETP-6587 — keeps the {@code enumOption} entity of the {@code attribute-definition} spec
 * (the options of an enum definition, {@code ETGO_ATTR_DEF_OPTION}) behind the {@code custom-fields} flag.
 *
 * <p>Bound with {@link NeoExtension}, which {@code NeoExtensionDispatcher} resolves for every
 * surface on every channel (REST single and batch, MCP), so the pre-hook refusal covers reads,
 * creates, updates and deletes alike. {@link CustomFieldsFlag} stays the one evaluator of the
 * key. With the flag on, a write by a role that is not an administrator is refused
 * ({@link CustomFieldsAdminGate}, ETP-6858); otherwise the default handling runs unchanged.</p>
 */
@NeoExtension(spec = "attribute-definition", entity = "enumOption")
public class AttributeEnumOptionHandler implements NeoHandler {

  @Override
  public NeoResponse handle(NeoContext context) {
    NeoResponse disabled = CustomFieldsFlag.refusalIfDisabled();
    return disabled != null ? disabled : CustomFieldsAdminGate.refusalUnlessAdminWrite(context);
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
