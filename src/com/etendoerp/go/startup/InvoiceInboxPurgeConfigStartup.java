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


package com.etendoerp.go.startup;

import javax.enterprise.context.ApplicationScoped;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.openbravo.client.kernel.ComponentProvider;
import org.openbravo.dal.service.OBDal;

/**
 * ETP-6361 — makes sure the Log Clean Up utility has the row that purges discarded invoice inbox
 * documents: table {@code ETGO_INCOMING_DOCUMENT}, column {@code DISCARDED_AT}, older than
 * {@value #DAYS} days, only {@code status = 'DISCARDED'}, for every client (system level, as the
 * utility's own default rows). The cleaner that does the work, deleting the attachments too, is
 * {@code InvoiceInboxCleanEntity}.
 *
 * <p>Idempotent and additive: the row is created only when the table has NO configuration row at all,
 * so an administrator who changes the days, or deactivates the row, is never overridden (to stop
 * the purge, deactivate the row; do not delete it, or the next startup creates it again). A database
 * without the Log Clean Up module, or without the inbox table, is left as it is. The id is fixed so
 * two nodes starting together cannot create two rows.</p>
 */
@ApplicationScoped
@ComponentProvider.Qualifier(InvoiceInboxPurgeConfigStartup.QUALIFIER)
public class InvoiceInboxPurgeConfigStartup extends SessionAwareStartup {

  static final String QUALIFIER = "com.etendoerp.go.startup.InvoiceInboxPurgeConfigStartup";
  /** Days a discarded document is kept before the purge deletes it. */
  static final int DAYS = 90;
  /** The id of the configuration row. */
  static final String CONFIG_ID = "BF500BA6669D4054A6CA0474E86D0F23";
  /** The extra condition of the row: only discarded documents. */
  static final String WHERE_CLAUSE = "status = 'DISCARDED'";

  /** Creates the row when the table has none. Parameters: id, days, where clause. */
  static final String INSERT_SQL = "INSERT INTO obulog_config (obulog_config_id, ad_client_id,"
      + " ad_org_id, isactive, created, createdby, updated, updatedby, ad_table_id, older_than,"
      + " ad_column_id, hqlwhereclause, istruncate) SELECT :id, '0', '0', 'Y', now(), '0', now(),"
      + " '0', t.ad_table_id, :days, c.ad_column_id, :where, 'N' FROM ad_table t JOIN ad_column c"
      + " ON c.ad_table_id = t.ad_table_id AND upper(c.columnname) = 'DISCARDED_AT'"
      + " WHERE upper(t.tablename) = 'ETGO_INCOMING_DOCUMENT' AND NOT EXISTS (SELECT 1 FROM"
      + " obulog_config o WHERE o.ad_table_id = t.ad_table_id)"
      + " AND NOT EXISTS (SELECT 1 FROM obulog_config o WHERE o.obulog_config_id = :id)";

  private static final Logger log = LogManager.getLogger(InvoiceInboxPurgeConfigStartup.class);
  private static final String NAME = "InvoiceInboxPurgeConfigStartup";

  @Override
  protected Logger log() {
    return log;
  }

  @Override
  protected String name() {
    return NAME;
  }

  @Override
  protected void runPass() {
    int created = OBDal.getInstance().getSession().createNativeQuery(INSERT_SQL)
        .setParameter("id", CONFIG_ID).setParameter("days", DAYS)
        .setParameter("where", WHERE_CLAUSE).executeUpdate();
    OBDal.getInstance().commitAndClose();
    if (created > 0) {
      log.info("{}: created the Log Clean Up row of the discarded inbox documents ({} days)",
          NAME, DAYS);
    }
  }
}
