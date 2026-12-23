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

package com.etendoerp.go.payment;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hibernate.query.NativeQuery;
import org.openbravo.dal.service.OBDal;

/**
 * ETP-6515 — the extended access of a productive environment, {@code ETGO_ENV_ACCESS_GRANT}.
 *
 * <p>An operator grants it by hand (Classic, under the owner's account, or the signup API) to an
 * internal environment that must not be blocked for not paying, such as a QA environment. While it
 * lasts the access check allows the environment whatever its subscription says. It lives apart from
 * {@code ETGO_SUBSCRIPTION} on purpose: environments that predate the subscription rows have none
 * until the R37 data-fix runs, and the Stripe reconciler, which rewrites the rows, never touches it.
 *
 * <p><b>The date is a calendar day, in UTC, and is included.</b> Access granted until
 * {@code 2026-12-31} ends at {@code 2027-01-01T00:00:00Z}. The column stores the day at local
 * midnight, as Classic's date fields do, and is read back as the same day whatever the server's
 * time zone ({@link AccountDemoExpiry#dateOf}).
 *
 * <p>A row with no environment is a pass waiting to be used by a purchase without a card; it
 * grants nothing until a checkout assigns it its new environment.
 */
public class EnvironmentAccessGrants {

  private static final Logger log = LogManager.getLogger(EnvironmentAccessGrants.class);

  /** The latest active grant of the environment; several rows simply extend each other. */
  private static final String GRANTED_UNTIL_SQL = "SELECT max(g.granted_until)"
      + " FROM etgo_env_access_grant g"
      + " WHERE g.environment_client_id = :clientId AND g.isactive = 'Y'";

  /** The latest active grant of each environment of a set, in one read. */
  private static final String GRANTED_UNTIL_AMONG_SQL = "SELECT g.environment_client_id,"
      + " max(g.granted_until)"
      + " FROM etgo_env_access_grant g"
      + " WHERE g.environment_client_id IN (:clientIds) AND g.isactive = 'Y'"
      + " GROUP BY g.environment_client_id";

  /**
   * The instant an environment's extended access ends.
   *
   * <p>A read that fails is logged and reads as "no grant": the environment then keeps the access
   * its subscription gives it, which is what it had before grants existed.
   *
   * @param clientId the environment's {@code AD_Client_ID}
   * @return the instant the latest active grant ends, or null when it has none
   */
  public Instant findGrantedUntil(String clientId) {
    if (StringUtils.isBlank(clientId)) {
      return null;
    }
    try {
      NativeQuery<Object> query = OBDal.getInstance().getSession()
          .createNativeQuery(GRANTED_UNTIL_SQL);
      query.setParameter("clientId", clientId);
      List<Object> rows = query.getResultList();
      if (rows.isEmpty() || !(rows.get(0) instanceof Date)) {
        return null;
      }
      return accessEndOf(AccountDemoExpiry.dateOf((Date) rows.get(0)));
    } catch (RuntimeException e) {
      log.warn("Could not read the extended access of client {}; its subscription decides",
          clientId, e);
      return null;
    }
  }

  /**
   * ETP-6878 — the environments of a set whose extended access still lasts at {@code now}.
   *
   * <p>One read for the whole set, so a list of environments can treat the ones with a grant as
   * paid without asking per row. A read that fails is logged and reads as "no grant", as in
   * {@link #findGrantedUntil(String)}.
   *
   * @param clientIds the environments' {@code AD_Client_ID}s; may be null or empty
   * @param now the instant the access is checked at
   * @return the ids with a grant that ends after {@code now}; never null
   */
  public Set<String> findGrantedAmong(Collection<String> clientIds, Instant now) {
    if (clientIds == null || clientIds.isEmpty() || now == null) {
      return Collections.emptySet();
    }
    try {
      NativeQuery<Object[]> query = OBDal.getInstance().getSession()
          .createNativeQuery(GRANTED_UNTIL_AMONG_SQL);
      query.setParameterList("clientIds", clientIds);
      Set<String> granted = new LinkedHashSet<>();
      for (Object[] row : query.getResultList()) {
        if (row != null && row.length > 1 && row[0] != null && row[1] instanceof Date
            && accessEndOf(AccountDemoExpiry.dateOf((Date) row[1])).isAfter(now)) {
          granted.add(row[0].toString());
        }
      }
      return granted;
    } catch (RuntimeException e) {
      log.warn("Could not read the extended access of clients {}; their subscriptions decide",
          clientIds, e);
      return Collections.emptySet();
    }
  }

  /**
   * Converts the last day of a grant to the instant its access ends.
   *
   * @param grantedUntil the last day the environment is allowed
   * @return the start of the following day, in UTC
   */
  public static Instant accessEndOf(LocalDate grantedUntil) {
    return grantedUntil.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
  }
}
