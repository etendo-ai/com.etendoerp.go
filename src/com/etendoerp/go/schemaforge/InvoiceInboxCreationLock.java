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

package com.etendoerp.go.schemaforge;

import java.sql.PreparedStatement;

import org.openbravo.dal.service.OBDal;

/**
 * The transaction-scoped advisory lock that serializes the creation of a vendor or a product by the
 * confirmations of the invoice inbox (ETP-6843), the pattern of {@link InvoiceInboxPaymentTermProposal} in its two-key form:
 * the second confirmation of the same supplier waits here until the first one committed, and only then
 * asks again whether the record exists. Released by the database at the end of the transaction.
 */
final class InvoiceInboxCreationLock {

  /**
   * The first key of the two-key advisory lock: the namespace of the inbox's creation locks, so they
   * can never collide with another feature's single-key locks. The second key is the hash of the
   * record's key.
   */
  static final int NAMESPACE = 0x45544731;
  private static final String SQL_LOCK = """
      select cast(pg_advisory_xact_lock(?, hashtext(?)) as text)
      """;
  private static final String PREFIX = "invoice-inbox:";

  private InvoiceInboxCreationLock() {
  }

  /**
   * Takes the lock of one record kind of one client.
   *
   * @param kind     {@code vendor} or {@code product}
   * @param clientId the tenant
   * @param key      what identifies the record: the vendor key or the normalized product name
   */
  static void take(String kind, String clientId, String key) {
    String lockKey = PREFIX + kind + ":" + clientId + ":" + key;
    OBDal.getInstance().getSession().doWork(connection -> {
      try (PreparedStatement statement = connection.prepareStatement(SQL_LOCK)) {
        statement.setInt(1, NAMESPACE);
        statement.setString(2, lockKey);
        statement.execute();
      }
    });
  }
}
