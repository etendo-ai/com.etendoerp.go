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

import java.sql.DriverManager;
import java.util.Properties;

/** Preview only. Simulate each claim in one transaction so duplicate names get distinct suffixes. */
public final class LegacyAliasPlan {
  private LegacyAliasPlan() {
  }

  public static void main(String[] args) throws Exception {
    if (args.length != 1 || args[0].isBlank()) {
      throw new IllegalArgumentException("Supply the receiving domain");
    }
    String domain = args[0].toLowerCase(java.util.Locale.ROOT);
    Properties properties = new Properties();
    properties.setProperty("user", System.getenv("PGUSER"));
    properties.setProperty("password", System.getenv("PGPASSWORD"));
    try (var connection = DriverManager.getConnection(System.getenv("JDBC_URL"), properties)) {
      connection.setAutoCommit(false);
      try (var query = connection.prepareStatement("""
          SELECT a.ad_client_id, a.ad_org_id, a.address, o.name
            FROM etgo_mail_alias a
            JOIN ad_org o ON o.ad_org_id = a.ad_org_id AND o.ad_client_id = a.ad_client_id
            JOIN ad_client c ON c.ad_client_id = a.ad_client_id
           WHERE split_part(a.address, '@', 2) = ?
             AND a.address ~ '^[0-9a-f]{12}4[0-9a-f]{3}[89ab][0-9a-f]{15}@[^@]+$'
             AND o.isactive = 'Y' AND c.isactive = 'Y'
             AND NOT EXISTS (SELECT 1 FROM etgo_mail_reservation r WHERE r.address = a.address)
           ORDER BY a.ad_client_id, a.ad_org_id
          """)) {
        query.setString(1, domain);
        var store = new InboundMailStore();
        try (var rows = query.executeQuery()) {
          System.out.println("client_id,org_id,current_address,proposed_address");
          while (rows.next()) {
            var org = new InboundMailStore.Organization(rows.getString(1), rows.getString(2));
            String part = InboundMailStore.suggestion(connection, org, domain, rows.getString(4));
            String proposed = store.enableAlias(connection, org, domain, part);
            System.out.printf("%s,%s,%s,%s%n", org.clientId(), org.orgId(), rows.getString(3), proposed);
          }
        }
      } finally {
        connection.rollback();
      }
    }
  }
}
