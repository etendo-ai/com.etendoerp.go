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


package com.etendoerp.go.inboundmail;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.UUID;

import com.etendoerp.go.inboundmail.InboundMailStore.Organization;

/** Creates a non-interactive Invoice Inbox identity in the caller's alias activation transaction. */
final class InvoiceMailIdentity {
  private InvoiceMailIdentity() {
  }

  // The settings update holds the alias row lock. Never reuse a role or a user by name.
  static void createAndAssign(Connection connection, Organization scope, String actor)
      throws SQLException {
    String roleId = UUID.randomUUID().toString().replace("-", "");
    String userId = UUID.randomUUID().toString().replace("-", "");
    String name = "Invoice mail " + roleId;

    // A manual organization role gets no automatic window grants or access to future organizations.
    write(connection, """
        INSERT INTO ad_role (ad_role_id, ad_client_id, ad_org_id, createdby, updatedby, name,
                             userlevel, ismanual, is_client_admin, isrestrictbackend)
        VALUES (?, ?, '0', ?, ?, ?, '  O', 'Y', 'N', 'Y')
        """, roleId, scope.clientId(), actor, actor, name);
    write(connection, """
        INSERT INTO ad_role_orgaccess (ad_role_orgaccess_id, ad_client_id, ad_org_id, createdby,
                                       updatedby, ad_role_id, is_org_admin)
        VALUES (get_uuid(), ?, ?, ?, ?, ?, 'N')
        """, scope.clientId(), scope.orgId(), actor, actor, roleId);
    // OCR's similarity search checks Product read access even in DAL admin mode.
    write(connection, """
        INSERT INTO ad_table_access (ad_table_access_id, ad_client_id, ad_org_id, createdby,
                                     updatedby, ad_role_id, ad_table_id, isreadonly, isexclude)
        SELECT get_uuid(), ?, '0', ?, ?, ?, ad_table_id, 'Y', 'N'
          FROM ad_table WHERE tablename = 'M_Product' AND isactive = 'Y'
        """, scope.clientId(), actor, actor, roleId);

    // No login, password, email or invitation. The worker resolves the active user's default role.
    write(connection, """
        INSERT INTO ad_user (ad_user_id, ad_client_id, ad_org_id, createdby, updatedby, name,
                             islocked, default_ad_client_id, default_ad_org_id, default_ad_role_id)
        VALUES (?, ?, '0', ?, ?, ?, 'Y', ?, ?, ?)
        """, userId, scope.clientId(), actor, actor, name, scope.clientId(), scope.orgId(), roleId);
    write(connection, """
        INSERT INTO ad_user_roles (ad_user_roles_id, ad_client_id, ad_org_id, createdby, updatedby,
                                   ad_user_id, ad_role_id, is_role_admin)
        VALUES (get_uuid(), ?, '0', ?, ?, ?, ?, 'N')
        """, scope.clientId(), actor, actor, userId, roleId);
    write(connection, """
        UPDATE etgo_mail_alias SET invoice_user_id = ?
         WHERE ad_client_id = ? AND ad_org_id = ? AND isactive = 'Y' AND invoice_user_id IS NULL
        """, userId, scope.clientId(), scope.orgId());
  }

  private static void write(Connection connection, String sql, String... values) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      for (int i = 0; i < values.length; i++) {
        statement.setString(i + 1, values[i]);
      }
      if (statement.executeUpdate() != 1) {
        throw new SQLException("Could not assign the invoice mail identity");
      }
    }
  }
}
