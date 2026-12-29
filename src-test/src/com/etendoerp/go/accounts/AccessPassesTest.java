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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import java.util.function.Supplier;

import org.hibernate.Session;
import org.hibernate.query.NativeQuery;
import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.openbravo.base.session.OBPropertiesProvider;
import org.openbravo.dal.service.OBDal;

import com.etendoerp.go.payment.AccountDemoExpiry;
import com.etendoerp.go.payment.SystemContext;
import com.etendoerp.go.schemaforge.data.Account;

/**
 * Unit tests for the guards of the cardless-purchase pass: who may use one, which pass is still
 * usable, and that a failed read sends the purchase through the provider instead of failing.
 *
 * @covers com.etendoerp.go.accounts.AccessPasses
 */
public class AccessPassesTest {

  private static final LocalDate TODAY = LocalDate.now(ZoneOffset.UTC);

  private final OBDal dal = mock(OBDal.class);
  private final Session session = mock(Session.class);
  @SuppressWarnings("rawtypes")
  private final NativeQuery query = mock(NativeQuery.class);
  private final AccessPasses passes = new AccessPasses();
  private MockedStatic<OBDal> obDal;
  private MockedStatic<SystemContext> systemContext;

  /** Reads the Openbravo properties with the real provider before anything is mocked. */
  @BeforeClass
  public static void loadOpenbravoProperties() {
    OBPropertiesProvider.getInstance().getOpenbravoProperties();
  }

  @Before
  @SuppressWarnings("unchecked")
  public void setUp() {
    obDal = mockStatic(OBDal.class);
    obDal.when(OBDal::getInstance).thenReturn(dal);
    systemContext = mockStatic(SystemContext.class);
    systemContext.when(() -> SystemContext.call(anyString(), any()))
        .thenAnswer(invocation -> ((Supplier<?>) invocation.getArgument(1)).get());
    when(dal.getSession()).thenReturn(session);
    when(session.createNativeQuery(anyString())).thenReturn(query);
  }

  @After
  public void tearDown() {
    systemContext.close();
    obDal.close();
  }

  private static Account account(String email, boolean verified) {
    Account account = mock(Account.class);
    when(account.getId()).thenReturn("A1");
    when(account.getEmail()).thenReturn(email);
    when(account.getEmailVerified()).thenReturn(verified ? new Date() : null);
    return account;
  }

  @Test
  public void onlyAVerifiedInternalAccountMayUseAPass() {
    assertNull(passes.usablePassId(null));
    assertNull(passes.usablePassId(account("qa@etendo.ai", false)));
    assertNull(passes.usablePassId(account("qa@customer.example", true)));
  }

  @Test
  @SuppressWarnings("unchecked")
  public void anExpiredPassIsSkippedForTheNextOneStillValid() {
    when(query.getResultList()).thenReturn(List.of(
        new Object[] { "EXPIRED", AccountDemoExpiry.toStored(TODAY.minusDays(1)) },
        new Object[] { "VALID", AccountDemoExpiry.toStored(TODAY) }));

    assertEquals("VALID", passes.usablePassId(account("qa@etendo.ai", true)));
  }

  @Test
  public void aFailedReadSendsThePurchaseThroughTheProvider() {
    when(session.createNativeQuery(anyString())).thenThrow(new IllegalStateException("db down"));

    assertNull(passes.usablePassId(account("qa@etendo.ai", true)));
    assertTrue(passes.passRequestIds("A1").isEmpty());
  }

  @Test
  public void aBlankIdentifierReadsNothing() {
    assertFalse(passes.isPassPurchase(" "));
    assertTrue(passes.passRequestIds(null).isEmpty());
  }
}
