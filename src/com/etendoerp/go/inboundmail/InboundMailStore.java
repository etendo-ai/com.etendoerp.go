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

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Locale;
import java.util.UUID;

import org.codehaus.jettison.json.JSONArray;

/** Platform-owned mail metadata. The caller owns the database transaction. */
final class InboundMailStore {
  private static final String SYSTEM_ID = "0";

  enum State {
    READY, INVALID_ALIAS, AMBIGUOUS_ALIAS, REJECTED_AUTHENTICATION, REJECTED_CONTENT,
    INDETERMINATE, MISSING_NOTIFICATION, DELIVERED
  }

  record Organization(String clientId, String orgId) {
    private static final Organization SYSTEM = new Organization(SYSTEM_ID, SYSTEM_ID);
  }

  record Route(State state, Organization organization) {
  }

  record Receipt(String messageId, String objectKey, State state, Organization organization) {
  }

  /**
   * Resolve every recipient against the same database snapshot and keep the first authoritative
   * result for a delivery. A reconciliation placeholder can be replaced by trusted SES metadata.
   */
  Receipt register(Connection connection, String environment, SesReceipt notification)
      throws SQLException {
    Route route = resolve(connection, notification);
    return save(connection, environment, notification.messageId(), notification.objectKey(),
        new JSONArray(notification.recipients()).toString(), route.state(), route.organization());
  }

  Receipt registerMissingNotification(Connection connection, String environment, String messageId,
      String objectKey) throws SQLException {
    return save(connection, environment, messageId, objectKey, null, State.MISSING_NOTIFICATION,
        Organization.SYSTEM);
  }

  private Receipt save(Connection connection, String environment, String messageId, String objectKey,
      String recipients, State state, Organization organization) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement("""
        INSERT INTO etgo_mail_receipt (etgo_mail_receipt_id, ad_client_id, ad_org_id,
            environment_key, ses_message_id, object_key, envelope_recipients, receipt_state)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT (environment_key, ses_message_id) DO UPDATE SET
            ad_client_id = EXCLUDED.ad_client_id, ad_org_id = EXCLUDED.ad_org_id,
            envelope_recipients = EXCLUDED.envelope_recipients,
            receipt_state = EXCLUDED.receipt_state, updated = now()
        WHERE etgo_mail_receipt.receipt_state = 'MISSING_NOTIFICATION'
          AND EXCLUDED.receipt_state <> 'MISSING_NOTIFICATION'
          AND etgo_mail_receipt.object_key = EXCLUDED.object_key
        """)) {
      statement.setString(1, newId());
      statement.setString(2, organization.clientId());
      statement.setString(3, organization.orgId());
      statement.setString(4, environment);
      statement.setString(5, messageId);
      statement.setString(6, objectKey);
      statement.setString(7, recipients);
      statement.setString(8, state.name());
      statement.executeUpdate();
    }
    try (PreparedStatement statement = connection.prepareStatement("""
        SELECT object_key, receipt_state, ad_client_id, ad_org_id
          FROM etgo_mail_receipt WHERE environment_key = ? AND ses_message_id = ?
        """)) {
      statement.setString(1, environment);
      statement.setString(2, messageId);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next() || !objectKey.equals(rows.getString(1))) {
          throw new SQLException("Inbound mail receipt locator mismatch");
        }
        return new Receipt(messageId, objectKey, State.valueOf(rows.getString(2)),
            new Organization(rows.getString(3), rows.getString(4)));
      }
    }
  }

  private Route resolve(Connection connection, SesReceipt receipt) throws SQLException {
    Array recipients = connection.createArrayOf("varchar", receipt.recipients().toArray());
    try (PreparedStatement statement = connection.prepareStatement("""
        SELECT DISTINCT valid.ad_client_id, valid.ad_org_id
          FROM unnest(CAST(? AS varchar[])) AS envelope(address)
          LEFT JOIN (
            SELECT alias.address, alias.ad_client_id, alias.ad_org_id
              FROM etgo_mail_alias alias
              JOIN ad_org org ON org.ad_org_id = alias.ad_org_id
                             AND org.ad_client_id = alias.ad_client_id AND org.isactive = 'Y'
              JOIN ad_client client ON client.ad_client_id = alias.ad_client_id
                                   AND client.isactive = 'Y'
             WHERE alias.isactive = 'Y' AND org.ad_org_id <> '0' AND client.ad_client_id <> '0'
          ) valid ON valid.address = envelope.address
         ORDER BY valid.ad_org_id NULLS LAST
        """)) {
      statement.setArray(1, recipients);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next() || rows.getString(2) == null) {
          return new Route(State.INVALID_ALIAS, Organization.SYSTEM);
        }
        Organization organization = new Organization(rows.getString(1), rows.getString(2));
        if (rows.next()) {
          State failure = rows.getString(2) == null ? State.INVALID_ALIAS : State.AMBIGUOUS_ALIAS;
          return new Route(failure, Organization.SYSTEM);
        }
        State state = switch (receipt.verdict()) {
          case ACCEPTED -> State.READY;
          case REJECTED_AUTHENTICATION -> State.REJECTED_AUTHENTICATION;
          case REJECTED_CONTENT -> State.REJECTED_CONTENT;
          case INDETERMINATE -> State.INDETERMINATE;
        };
        return new Route(state, organization);
      }
    } finally {
      recipients.free();
    }
  }

  /** Generate an opaque stable alias on first enablement and retain it across disablement. */
  String enableAlias(Connection connection, Organization organization, String domain)
      throws SQLException {
    String normalizedDomain = domain.toLowerCase(Locale.ROOT);
    if (normalizedDomain.length() > 221
        || !normalizedDomain.matches("[a-z0-9-]++(?:\\.[a-z0-9-]++)++")) {
      throw new IllegalArgumentException("Invalid inbound mail domain");
    }
    try (PreparedStatement statement = connection.prepareStatement("""
        INSERT INTO etgo_mail_alias (etgo_mail_alias_id, ad_client_id, ad_org_id, address)
        SELECT ?, org.ad_client_id, org.ad_org_id, ?
          FROM ad_org org JOIN ad_client client ON client.ad_client_id = org.ad_client_id
         WHERE org.ad_client_id = ? AND org.ad_org_id = ? AND org.ad_org_id <> '0'
           AND client.ad_client_id <> '0' AND org.isactive = 'Y' AND client.isactive = 'Y'
        ON CONFLICT (ad_org_id) DO UPDATE SET isactive = 'Y', updated = now()
        WHERE etgo_mail_alias.ad_client_id = EXCLUDED.ad_client_id
        RETURNING address
        """)) {
      statement.setString(1, newId());
      statement.setString(2, newId() + "@" + normalizedDomain);
      statement.setString(3, organization.clientId());
      statement.setString(4, organization.orgId());
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          throw new SQLException("Cannot enable inbound mail for this organization");
        }
        return rows.getString(1);
      }
    }
  }
  private static String newId() {
    return UUID.randomUUID().toString().replace("-", "");
  }
}
