/*
 *************************************************************************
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
 *************************************************************************
 */
package com.etendoerp.go.oauth2;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Deactivates dynamically registered OAuth clients nobody uses (ETP-6583).
 *
 * <p>{@code POST /oauth2/register} is public and MCP clients such as Claude register a new client
 * on every fresh connection, so {@code ETGO_OAUTH2_CLIENT} grows with no bound. This sweep runs
 * from the registration endpoint itself — the only thing that grows the table — at most once per
 * {@link #INTERVAL_MS} per JVM, and sets {@code ISACTIVE = 'N'} (rows are kept, so the history of
 * which clients connected stays queryable).</p>
 *
 * <p>A client is swept when it was registered dynamically (created by {@code 0} with no secret, on
 * client {@code 0}), is older than {@link #UNUSED_DAYS} days, and has no token that is either
 * recent ({@link #IDLE_DAYS} days) or still usable as an access token (not revoked, and no expiry
 * or a future one). A never-authorized registration therefore goes after a week; an authorized one
 * after three idle months — every refresh inserts a new token row, so an active client always has
 * a recent one, and a non-expiring token keeps its client alive however old it is. A user whose
 * client was swept signs in again.</p>
 *
 * <p>The sweep never fails the registration: it runs inside a savepoint, and any error rolls back
 * to it and is logged.</p>
 */
final class DcrClientJanitor {

  private static final Logger log = LogManager.getLogger(DcrClientJanitor.class);

  /** Minimum time between two sweeps in one JVM. */
  static final long INTERVAL_MS = 60L * 60L * 1000L;
  /** Age after which a registration that never obtained a token is deactivated. */
  static final int UNUSED_DAYS = 7;
  /** Idle time after which an authorized registration is deactivated. */
  static final int IDLE_DAYS = 90;

  static final String SQL_DEACTIVATE_STALE =
      "UPDATE etgo_oauth2_client c SET isactive = 'N', updated = now() "
      + "WHERE c.isactive = 'Y' AND c.ad_client_id = '0' AND c.createdby = '0' "
      + "AND COALESCE(c.client_secret_hash, '') = '' "
      + "AND c.created < now() - make_interval(days => " + UNUSED_DAYS + ") "
      + "AND NOT EXISTS (SELECT 1 FROM etgo_oauth2_token t "
      + "WHERE t.etgo_oauth2_client_id = c.etgo_oauth2_client_id "
      + "AND (t.created >= now() - make_interval(days => " + IDLE_DAYS + ") "
      + "OR (t.is_revoked = 'N' AND (t.expires_at IS NULL OR t.expires_at > now()))))";

  private static final AtomicLong lastRun = new AtomicLong(Long.MIN_VALUE / 2);

  private DcrClientJanitor() {
  }

  /**
   * Runs the sweep on {@code conn} when the last one in this JVM is older than
   * {@link #INTERVAL_MS}; otherwise does nothing.
   *
   * @param conn the request's connection; the sweep joins its transaction
   * @param nowMs the current time in milliseconds
   * @return the number of clients deactivated, or {@code -1} when the sweep did not run or failed
   */
  static int sweepIfDue(Connection conn, long nowMs) {
    long last = lastRun.get();
    if (nowMs - last < INTERVAL_MS || !lastRun.compareAndSet(last, nowMs)) {
      return -1;
    }
    Savepoint savepoint = null;
    try {
      savepoint = conn.setSavepoint();
      try (PreparedStatement ps = conn.prepareStatement(SQL_DEACTIVATE_STALE)) {
        int deactivated = ps.executeUpdate();
        if (deactivated > 0) {
          log.info("Deactivated {} unused dynamically registered OAuth client(s)", deactivated);
        }
        return deactivated;
      }
    } catch (SQLException | RuntimeException e) {
      rollbackTo(conn, savepoint);
      log.warn("Sweep of unused DCR clients failed; registration continues: {}", e.getMessage());
      return -1;
    }
  }

  private static void rollbackTo(Connection conn, Savepoint savepoint) {
    if (savepoint == null) {
      return;
    }
    try {
      conn.rollback(savepoint);
    } catch (SQLException e) {
      log.warn("Could not roll back the DCR sweep savepoint: {}", e.getMessage());
    }
  }

  /** Test hook: forget the last run so the next call sweeps. */
  static void resetForTest() {
    lastRun.set(Long.MIN_VALUE / 2);
  }
}
