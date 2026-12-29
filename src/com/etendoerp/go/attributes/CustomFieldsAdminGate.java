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

import java.util.List;

import org.openbravo.model.ad.access.Role;

import com.etendoerp.go.schemaforge.MessageKeyedException;
import com.etendoerp.go.schemaforge.NeoContext;
import com.etendoerp.go.schemaforge.NeoErrorResponses;
import com.etendoerp.go.schemaforge.NeoMessageText;
import com.etendoerp.go.schemaforge.NeoResponse;
import com.etendoerp.go.schemaforge.util.NeoAccessHelper;

/**
 * Who may configure custom fields (ETP-6858): writes to the definitions and their list options are for the System
 * Administrator or a client admin role ({@link NeoAccessHelper#isAdminOrClientAdmin}), the same rule the SPA uses to
 * show Settings › Custom fields ({@code capabilities.isAdminOrClientAdmin}). Role access to the AD window
 * "Attribute Definition" alone is not enough. Reads stay open to every role the spec lets through.
 *
 * <p>Applied as the pre-hook of the {@code attributeDefinition} and {@code enumOption} customizations, so every NEO
 * channel (REST single, batch, MCP) reaches it. The {@code attributeValue} entity is not gated: values are filled by
 * every user who can edit the record.</p>
 *
 * <p>The same rule guards every other write path (Classic, {@code /ws/dal}, any DAL write) in the observers of the
 * definitions and their options through {@link #requireAdmin()} (ETP-6865). This pre-hook stays: it refuses before
 * anything is persisted, with the clean {@code 403 access_denied} envelope NEO clients read.</p>
 *
 * <p>The gate keys on the HTTP method only, not on the endpoint type: a non-admin write method to a selector,
 * callout or defaults sub-endpoint of these entities is refused too. Intended: only the admin Settings page uses
 * them.</p>
 */
public final class CustomFieldsAdminGate {

  /** The {@code error.code} of the refusal. */
  public static final String CODE_ACCESS_DENIED = "access_denied";

  /** The message key of the refusal ({@code neo_hints_*.properties}). */
  public static final String MSG_ADMIN_ONLY = "ETGO_CustomFieldsAdminOnly";

  private CustomFieldsAdminGate() {
  }

  /**
   * The refusal of a write by a role that is not an administrator.
   *
   * @param context the NEO request; {@code null} or a read proceeds
   * @return {@code 403 access_denied} with {@code messageKeys = [ETGO_CustomFieldsAdminOnly]} for a write
   *     ({@code POST}, {@code PUT}, {@code PATCH}, {@code DELETE}) whose role is not an administrator, otherwise
   *     {@code null}
   */
  public static NeoResponse refusalUnlessAdminWrite(NeoContext context) {
    if (context == null || !NeoAccessHelper.isWriteMethod(context.getHttpMethod())) {
      return null;
    }
    if (currentRoleIsAdmin()) {
      return null;
    }
    return NeoErrorResponses.toResponse(403, CODE_ACCESS_DENIED, NeoMessageText.text(MSG_ADMIN_ONLY),
        List.of(MSG_ADMIN_ONLY));
  }

  /**
   * The refusal of a DAL write by a role that is not an administrator, for the observers of the definitions and their
   * options (ETP-6865). The rule is the session's role, not the administrator mode: code that writes in admin mode
   * on behalf of a non-admin user is refused too.
   *
   * @throws MessageKeyedException {@code ETGO_CustomFieldsAdminOnly} when the current role is not an administrator
   */
  static void requireAdmin() {
    if (!currentRoleIsAdmin()) {
      throw MessageKeyedException.withArgs(MSG_ADMIN_ONLY);
    }
  }

  /** Whether the session's role is the System Administrator or a client admin: the one rule of every path. */
  private static boolean currentRoleIsAdmin() {
    Role role = NeoAccessHelper.resolveCurrentRole();
    return role != null && NeoAccessHelper.isAdminOrClientAdmin(role);
  }
}
