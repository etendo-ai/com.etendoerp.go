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

package com.etendoerp.go.oauth2;

import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * The one definition of an active identity for every OAuth2 token, public API keys and MCP clients
 * alike. Active means that the user, the role, the user's assignment to that role, the organization
 * and the tenant are all active. Token lookup, the {@code client_credentials} grant and the
 * {@code refresh_token} grant require it. The {@code authorization_code} exchange does not evaluate
 * it: a token issued there for an inactive identity is refused when it is used.
 *
 * <p>It is evaluated on each lookup and never writes: deactivating any part refuses the token from
 * the next request on, and reactivating it makes the same token usable again.</p>
 */
final class OAuth2ActiveIdentity {

  /**
   * SQL expression answering {@code 'Y'} or {@code 'N'}. The enclosing query must expose the
   * {@code etgo_oauth2_client} row as {@code c} and the {@code ad_org} row as {@code o}. The tenant
   * is the organization's client or, for organization {@code *} (client {@code 0}), the role's.
   * A compile-time constant, so the queries built with it stay plain constants (Sonar S2077).
   */
  static final String SQL_CONDITION =
      "CASE WHEN o.isactive = 'Y' AND EXISTS (SELECT 1 FROM ad_user_roles iur "
          + "JOIN ad_user iu ON iu.ad_user_id = iur.ad_user_id "
          + "JOIN ad_role ir ON ir.ad_role_id = iur.ad_role_id "
          + "JOIN ad_client ic ON ic.ad_client_id = "
          + "CASE WHEN o.ad_client_id = '0' THEN ir.ad_client_id ELSE o.ad_client_id END "
          + "WHERE iur.ad_user_id = c.ad_user_id AND iur.ad_role_id = c.ad_role_id "
          + "AND iur.isactive = 'Y' AND iu.isactive = 'Y' AND ir.isactive = 'Y' "
          + "AND ic.isactive = 'Y') THEN 'Y' ELSE 'N' END";

  /** Column under which each query selects {@link #SQL_CONDITION}. */
  static final String COLUMN = "identity_active";

  /**
   * What the caller is told. Generic on purpose, the same text NEO answers for any unusable token:
   * the actual cause goes to the server log only.
   */
  static final String MSG_INACTIVE = "Invalid or expired token";

  private OAuth2ActiveIdentity() {
  }

  /** @return whether the row's identity is active; anything other than {@code Y} is not */
  static boolean isActive(ResultSet rs) throws SQLException {
    return "Y".equals(rs.getString(COLUMN));
  }
}
