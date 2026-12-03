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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;

import org.junit.BeforeClass;
import org.junit.Test;
import org.openbravo.base.session.OBPropertiesProvider;

import com.etendoerp.go.payment.AccountDemoExpiry;
import com.etendoerp.go.payment.TenantEnvironmentLifecycleService;
import com.etendoerp.go.schemaforge.data.Account;

/**
 * Unit tests for the extended access rules shared by Classic and the signup API.
 *
 * @covers com.etendoerp.go.accounts.AccessGrantService
 */
public class AccessGrantServiceTest {

  private static final String CLIENT_ID = "C1";
  private static final LocalDate TODAY = LocalDate.now(ZoneOffset.UTC);

  private final AccessGrantService service = spy(new AccessGrantService(
      mock(TenantEnvironmentLifecycleService.class), mock(AccountDemoExpiry.class)));

  /** Reads the Openbravo properties with the real provider before anything is mocked. */
  @BeforeClass
  public static void loadOpenbravoProperties() {
    OBPropertiesProvider.getInstance().getOpenbravoProperties();
  }

  private static Account account(String email, boolean verified) {
    Account account = mock(Account.class);
    when(account.getId()).thenReturn("A1");
    when(account.getEmail()).thenReturn(email);
    when(account.getEmailVerified()).thenReturn(verified ? new Date() : null);
    return account;
  }

  private static AccessGrantService.Grant grantFor(String clientId, LocalDate until,
      boolean dateChanged) {
    return new AccessGrantService.Grant("G1", clientId, until, dateChanged, true);
  }

  @Test
  public void onlyTheConfiguredDomainsAreInternalAndSubdomainsAreNot() {
    assertTrue(AccessGrantService.isAllowedEmail("qa@etendo.ai"));
    assertTrue(AccessGrantService.isAllowedEmail(" QA@SMFConsulting.es "));
    assertTrue(AccessGrantService.isAllowedEmail("qa+1@etendo.software"));
    assertFalse(AccessGrantService.isAllowedEmail("qa@mail.etendo.ai"));
    assertFalse(AccessGrantService.isAllowedEmail("qa@etendo.ai.evil.com"));
    assertFalse(AccessGrantService.isAllowedEmail("customer@gmail.com"));
    assertFalse(AccessGrantService.isAllowedEmail("etendo.ai"));
    assertFalse(AccessGrantService.isAllowedEmail(null));
  }

  @Test
  public void aCustomerAccountIsRefusedAndGetsNoGrantableEnvironment() {
    Account customer = account("owner@customer.com", true);

    assertEquals(AccessGrantService.MSG_DOMAIN_NOT_ALLOWED,
        service.refusalOf(customer, grantFor(CLIENT_ID, TODAY, true)));
    assertEquals(List.of(), service.grantableClientIds(customer));
  }

  @Test
  public void anUnverifiedInternalAccountIsRefused() {
    assertEquals(AccessGrantService.MSG_EMAIL_NOT_VERIFIED,
        service.refusalOf(account("qa@etendo.ai", false), grantFor(CLIENT_ID, TODAY, true)));
  }

  @Test
  public void aNewOrMovedDateBeforeTodayIsRefusedButAnUntouchedOneIsNot() {
    Account qa = account("qa@etendo.ai", true);
    doReturn(List.of()).when(service).grantableClientIds(qa);

    assertEquals(AccessGrantService.MSG_PAST_DATE,
        service.refusalOf(qa, grantFor(CLIENT_ID, TODAY.minusDays(1), true)));
    // An untouched past date goes on to the next rule instead of being refused for its date.
    assertEquals(AccessGrantService.MSG_NOT_OWNED_PRODUCTIVE,
        service.refusalOf(qa, grantFor(CLIENT_ID, TODAY.minusDays(1), false)));
  }

  @Test
  public void anEnvironmentTheAccountDoesNotOwnAsProductiveIsRefused() {
    Account qa = account("qa@etendo.ai", true);
    doReturn(List.of("OTHER")).when(service).grantableClientIds(qa);

    assertEquals(AccessGrantService.MSG_NOT_OWNED_PRODUCTIVE,
        service.refusalOf(qa, grantFor(CLIENT_ID, TODAY.plusDays(30), true)));
  }

  @Test
  public void anInactiveGrantIsNeverChecked() {
    assertNull(service.refusalOf(account("owner@customer.com", false),
        new AccessGrantService.Grant("G1", CLIENT_ID, TODAY.minusDays(10), true, false)));
  }
}
