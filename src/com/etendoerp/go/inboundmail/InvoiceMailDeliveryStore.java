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
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;

/** Claims invoice mail work without keeping a transaction open across S3 reads or attachment writes. */
final class InvoiceMailDeliveryStore {
  private static final int MAX_ATTEMPTS = 5;

  record Delivery(String receiptId, String leaseId, String messageId, String objectKey,
                  String clientId, String orgId, String userId, String senderAllowlist) {
  }

  Optional<Delivery> claim(Connection connection, String environment) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement("""
        WITH next_receipt AS (
          SELECT receipt.etgo_mail_receipt_id, alias.invoice_user_id, alias.invoice_senders
            FROM etgo_mail_receipt receipt
            JOIN etgo_mail_alias alias ON alias.ad_client_id = receipt.ad_client_id
                                      AND alias.ad_org_id = receipt.ad_org_id
            JOIN ad_user identity ON identity.ad_user_id = alias.invoice_user_id
                                 AND identity.ad_client_id = receipt.ad_client_id
           WHERE receipt.environment_key = ? AND receipt.receipt_state = 'READY'
             AND receipt.invoice_attempts < ?
             AND (receipt.invoice_next_attempt IS NULL OR receipt.invoice_next_attempt <= now())
             AND alias.isactive = 'Y' AND identity.isactive = 'Y'
           ORDER BY receipt.created, receipt.etgo_mail_receipt_id
           LIMIT 1 FOR UPDATE OF receipt SKIP LOCKED
        )
        UPDATE etgo_mail_receipt receipt
           SET invoice_lease_id = ?, invoice_next_attempt = now() + interval '5 minutes',
               invoice_attempts = receipt.invoice_attempts + 1, updated = now()
          FROM next_receipt
         WHERE receipt.etgo_mail_receipt_id = next_receipt.etgo_mail_receipt_id
     RETURNING receipt.etgo_mail_receipt_id, receipt.invoice_lease_id, receipt.ses_message_id,
               receipt.object_key, receipt.ad_client_id, receipt.ad_org_id,
               next_receipt.invoice_user_id, next_receipt.invoice_senders
        """)) {
      statement.setString(1, environment);
      statement.setInt(2, MAX_ATTEMPTS);
      statement.setString(3, UUID.randomUUID().toString().replace("-", ""));
      try (ResultSet rows = statement.executeQuery()) {
        if (rows.next()) {
          return Optional.of(new Delivery(rows.getString(1), rows.getString(2), rows.getString(3),
              rows.getString(4), rows.getString(5), rows.getString(6), rows.getString(7),
              rows.getString(8)));
        }
        return Optional.empty();
      }
    }
  }

  void recordProgress(Connection connection, Delivery delivery, String sender, String results)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement("""
        UPDATE etgo_mail_receipt SET invoice_sender = ?, invoice_results = ?,
            invoice_next_attempt = now() + interval '5 minutes', updated = now()
         WHERE etgo_mail_receipt_id = ? AND invoice_lease_id = ? AND receipt_state = 'READY'
        """)) {
      statement.setString(1, sender);
      statement.setString(2, results);
      statement.setString(3, delivery.receiptId());
      statement.setString(4, delivery.leaseId());
      if (statement.executeUpdate() != 1) {
        throw new SQLException("Invoice delivery lease expired");
      }
    }
  }

  void recordOutcome(Connection connection, Delivery delivery, String state, String sender,
      String results, String reason) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement("""
        UPDATE etgo_mail_receipt
           SET receipt_state = ?, invoice_sender = ?, invoice_results = ?, invoice_reason = ?,
               invoice_lease_id = NULL, invoice_next_attempt = NULL, updated = now()
         WHERE etgo_mail_receipt_id = ? AND invoice_lease_id = ? AND receipt_state = 'READY'
        """)) {
      statement.setString(1, state);
      statement.setString(2, sender);
      statement.setString(3, results);
      statement.setString(4, reason);
      statement.setString(5, delivery.receiptId());
      statement.setString(6, delivery.leaseId());
      statement.executeUpdate();
    }
  }

  /** A final attempt abandoned by a dead process becomes visible in the organization's history. */
  void expireExhausted(Connection connection, String environment) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement("""
        UPDATE etgo_mail_receipt
           SET receipt_state = 'DELIVERY_FAILED', invoice_reason = 'retry_exhausted',
               invoice_lease_id = NULL, invoice_next_attempt = NULL, updated = now()
         WHERE environment_key = ? AND receipt_state = 'READY'
           AND invoice_attempts >= ? AND invoice_next_attempt <= now()
        """)) {
      statement.setString(1, environment);
      statement.setInt(2, MAX_ATTEMPTS);
      statement.executeUpdate();
    }
  }
}
