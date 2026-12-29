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
package com.etendoerp.go.accounts;

import java.util.Locale;
import java.util.regex.Pattern;

import org.apache.commons.lang3.StringUtils;

import com.etendoerp.go.common.ConfigPropertyReader;
import com.etendoerp.go.schemaforge.telemetry.NeoInternalTenant;

/**
 * Whether an account belongs to the team or is a test account, so marketing can leave its traffic
 * out of Google Analytics ({@code traffic_type: 'internal'}, marketing's request of Dec 2026). The
 * browser only gets the answer, never the criteria, so the list of test accounts stays on the
 * server.
 *
 * <p>An address is internal when any of these holds:
 * <ul>
 * <li>its domain is internal: the list the {@code internal} analytics property already uses
 * ({@code etendo.go.kpi.internal.email.domains}, see {@link NeoInternalTenant});</li>
 * <li>it has a test pattern: an alias starting with {@code qa} or {@code test} ({@code +qa},
 * {@code +test2}…) or the {@code mailinator.com} domain;</li>
 * <li>it is in {@value #PROP_TEST_ACCOUNTS} ({@value #ENV_TEST_ACCOUNTS}), a comma-separated list
 * of addresses kept in the server's configuration.</li>
 * </ul>
 */
public final class InternalAccounts {

  static final String PROP_TEST_ACCOUNTS = "etendo.go.internal.test.accounts";
  static final String ENV_TEST_ACCOUNTS = "ETGO_INTERNAL_TEST_ACCOUNTS";
  private static final Pattern TEST_ALIAS = Pattern.compile("\\+(qa|test)[^@]*@");
  private static final String TEST_DOMAIN = "mailinator.com";

  private InternalAccounts() {
  }

  /**
   * Whether an address is internal.
   *
   * @param email the address, possibly {@code null}
   * @return {@code true} when it is the team's or a test account
   */
  public static boolean isInternal(String email) {
    String address = StringUtils.lowerCase(StringUtils.trimToNull(email), Locale.ROOT);
    if (address == null || !address.contains("@")) {
      return false;
    }
    return NeoInternalTenant.isInternalDomain(address)
        || TEST_DOMAIN.equals(StringUtils.substringAfterLast(address, "@"))
        || TEST_ALIAS.matcher(address).find()
        || isListedTestAccount(address);
  }

  private static boolean isListedTestAccount(String address) {
    String configured = ConfigPropertyReader.readConfigValue(PROP_TEST_ACCOUNTS,
        ENV_TEST_ACCOUNTS, "");
    for (String listed : StringUtils.split(StringUtils.lowerCase(configured, Locale.ROOT), ",")) {
      if (address.equals(listed.trim())) {
        return true;
      }
    }
    return false;
  }
}
