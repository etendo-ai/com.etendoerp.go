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

package com.etendoerp.go.schemaforge.telemetry;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.openbravo.database.ExternalConnectionPool;

import com.etendoerp.go.common.ConfigPropertyReader;

/**
 * The {@code internal} KPI property (ETP-6230, shared since ETP-6365): {@code true} when the
 * tenant owner's e-mail domain is in {@value #PROP_INTERNAL_DOMAINS} (default
 * {@value #DEFAULT_INTERNAL_DOMAINS}). The owner is the earliest-created active user of the tenant
 * with an e-mail. The address is reduced to a boolean, cached per tenant ({@code true} forever,
 * {@code false} for {@value #INTERNAL_FALSE_TTL_MS} ms) and never leaves the server.
 *
 * <p>Read on a sender thread through its own auto-commit connection from
 * {@link ExternalConnectionPool}, never through the request's transaction. Extracted from
 * {@link AccountingKpiTelemetry}, whose behaviour is unchanged.</p>
 */
public final class NeoInternalTenant {

  private static final Logger log = LogManager.getLogger(NeoInternalTenant.class);

  static final String PROP_INTERNAL_DOMAINS = "etendo.go.kpi.internal.email.domains";
  static final String ENV_INTERNAL_DOMAINS = "ETGO_KPI_INTERNAL_EMAIL_DOMAINS";
  static final String DEFAULT_INTERNAL_DOMAINS = "etendo.software,etendo.ai,smfconsulting.es";
  static final long INTERNAL_FALSE_TTL_MS = 3_600_000L;

  private static final String OWNER_EMAIL_SQL = "SELECT email FROM ad_user WHERE ad_client_id = ?"
      + " AND isactive = 'Y' AND email IS NOT NULL ORDER BY created, ad_user_id LIMIT 1";

  /** Tenant to expiry (epoch ms) of its cached {@code false} answer. */
  private static final Map<String, Long> INTERNAL_UNTIL = new ConcurrentHashMap<>();
  /** Tenants found internal; never expires. */
  private static final Set<String> INTERNAL_TRUE = ConcurrentHashMap.newKeySet();

  private NeoInternalTenant() {
  }

  /**
   * Whether the tenant's answer is cached, so {@link #isInternal(Connection, String)} needs no
   * connection.
   *
   * @param clientId the tenant
   * @return {@code true} when a cached answer is still valid
   */
  static boolean isCached(String clientId) {
    return INTERNAL_TRUE.contains(clientId)
        || System.currentTimeMillis() < INTERNAL_UNTIL.getOrDefault(clientId, 0L);
  }

  /**
   * The {@code internal} answer, opening its own pool connection when it is not cached. Meant for
   * a sender thread. Never throws; a failed read answers {@code false} and is not cached.
   *
   * @param clientId the tenant
   * @return whether the tenant owner is on an internal domain
   */
  public static boolean isInternal(String clientId) {
    if (clientId == null) {
      return false;
    }
    if (isCached(clientId)) {
      return isInternal(null, clientId);
    }
    try (Connection conn = openPoolConnection()) {
      return isInternal(conn, clientId);
    } catch (SQLException | RuntimeException e) {
      log.debug("Internal tenant check failed: {}", e.getMessage());
      return false;
    }
  }

  /**
   * Owner e-mail domain in the configured list; cached per tenant, the address is not kept.
   *
   * @param conn     the connection to read the owner with; {@code null} answers from the cache only
   * @param clientId the tenant
   * @return whether the tenant owner is on an internal domain
   */
  static boolean isInternal(Connection conn, String clientId) {
    if (INTERNAL_TRUE.contains(clientId)) {
      return true;
    }
    if (System.currentTimeMillis() < INTERNAL_UNTIL.getOrDefault(clientId, 0L)) {
      return false;
    }
    boolean internal = false;
    if (conn != null) {
      try (PreparedStatement ps = conn.prepareStatement(OWNER_EMAIL_SQL)) {
        ps.setString(1, clientId);
        try (ResultSet rs = ps.executeQuery()) {
          internal = rs.next() && isInternalDomain(rs.getString(1));
        }
      } catch (SQLException e) {
        log.debug("Internal tenant check: could not read the owner: {}", e.getMessage());
        return false; // not cached: try again next time
      }
      if (internal) {
        INTERNAL_TRUE.add(clientId);
      } else {
        // a tenant with no e-mail user yet may get one: re-read after the TTL
        INTERNAL_UNTIL.put(clientId, System.currentTimeMillis() + INTERNAL_FALSE_TTL_MS);
      }
    }
    return internal;
  }

  /**
   * Whether an address is on one of the configured internal domains (the part after its last
   * {@code @}, case ignored).
   *
   * @param email the address, possibly {@code null}
   * @return {@code true} when its domain is internal
   */
  public static boolean isInternalDomain(String email) {
    String domain = StringUtils.lowerCase(
        StringUtils.substringAfterLast(StringUtils.trimToEmpty(email), "@"), Locale.ROOT);
    if (domain.isEmpty()) {
      return false;
    }
    String configured = ConfigPropertyReader.readConfigValue(PROP_INTERNAL_DOMAINS,
        ENV_INTERNAL_DOMAINS, DEFAULT_INTERNAL_DOMAINS);
    for (String candidate : StringUtils.split(StringUtils.lowerCase(configured, Locale.ROOT),
        ",")) {
      if (domain.equals(candidate.trim())) {
        return true;
      }
    }
    return false;
  }

  /**
   * An auto-commit connection from {@link ExternalConnectionPool}, or {@code null} without a pool.
   *
   * @return the connection; the caller closes it
   * @throws SQLException when the pool fails
   */
  static Connection openPoolConnection() throws SQLException {
    ExternalConnectionPool pool = ExternalConnectionPool.getInstance();
    if (pool == null) {
      return null;
    }
    Connection conn = pool.getConnection();
    try {
      conn.setAutoCommit(true);
    } catch (SQLException | RuntimeException e) {
      try {
        conn.close();
      } catch (SQLException ignored) {
        // the original failure is the one that matters
      }
      throw e;
    }
    return conn;
  }

  /** Package-private seam for tests: clears the per-tenant cache. */
  static void resetForTests() {
    INTERNAL_UNTIL.clear();
    INTERNAL_TRUE.clear();
  }
}
