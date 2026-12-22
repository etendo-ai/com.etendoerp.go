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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import org.hibernate.Session;
import org.hibernate.query.NativeQuery;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.openbravo.dal.service.OBDal;

/**
 * Unit tests for reading an environment's extended access: the end instant of its latest grant,
 * which environments of a set still have one (ETP-6878), and "no grant" whenever the row is
 * missing or the read fails.
 *
 * @covers com.etendoerp.go.payment.EnvironmentAccessGrants
 */
public class EnvironmentAccessGrantsTest {

  private static final String CLIENT_ID = "C1";

  private final OBDal dal = mock(OBDal.class);
  private final Session session = mock(Session.class);
  @SuppressWarnings("unchecked")
  private final NativeQuery<Object> query = mock(NativeQuery.class);
  private final EnvironmentAccessGrants grants = new EnvironmentAccessGrants();
  private MockedStatic<OBDal> obDal;

  @Before
  public void setUp() {
    obDal = mockStatic(OBDal.class);
    obDal.when(OBDal::getInstance).thenReturn(dal);
    when(dal.getSession()).thenReturn(session);
    when(session.createNativeQuery(anyString())).thenReturn(query);
  }

  @After
  public void tearDown() {
    obDal.close();
  }

  @Test
  public void theLatestGrantEndsAtTheStartOfTheDayAfterIt() {
    LocalDate lastDay = LocalDate.parse("2026-12-31");
    when(query.getResultList()).thenReturn(List.of(AccountDemoExpiry.toStored(lastDay)));

    assertEquals(Instant.parse("2027-01-01T00:00:00Z"), grants.findGrantedUntil(CLIENT_ID));
  }

  @Test
  public void anEnvironmentWithoutAGrantHasNone() {
    when(query.getResultList()).thenReturn(java.util.Collections.singletonList(null));

    assertNull(grants.findGrantedUntil(CLIENT_ID));
    assertNull(grants.findGrantedUntil(" "));
  }

  @Test
  public void aFailedReadLeavesTheSubscriptionToDecide() {
    when(query.getResultList()).thenThrow(new IllegalStateException("db down"));

    assertNull(grants.findGrantedUntil(CLIENT_ID));
  }

  @Test
  public void onlyTheEnvironmentsWhoseGrantStillLastsAreGranted() {
    Instant now = Instant.parse("2026-12-21T15:00:00Z");
    when(query.getResultList()).thenReturn(List.of(
        new Object[] { "LIVE", AccountDemoExpiry.toStored(LocalDate.parse("2027-01-16")) },
        new Object[] { "LAST_DAY", AccountDemoExpiry.toStored(LocalDate.parse("2026-12-21")) },
        new Object[] { "ENDED", AccountDemoExpiry.toStored(LocalDate.parse("2026-12-20")) },
        new Object[] { "NO_DATE", null }));

    Set<String> granted = grants.findGrantedAmong(
        List.of("LIVE", "LAST_DAY", "ENDED", "NO_DATE", "NONE"), now);

    assertEquals(Set.of("LIVE", "LAST_DAY"), granted);
    verify(query).setParameterList(eq("clientIds"), anyCollection());
  }

  @Test
  public void noEnvironmentsAskNothing() {
    assertTrue(grants.findGrantedAmong(Collections.emptyList(), Instant.now()).isEmpty());
    assertTrue(grants.findGrantedAmong(null, Instant.now()).isEmpty());

    verify(session, never()).createNativeQuery(anyString());
  }

  @Test
  public void aFailedBatchReadGrantsNothing() {
    when(query.getResultList()).thenThrow(new IllegalStateException("db down"));

    assertTrue(grants.findGrantedAmong(List.of(CLIENT_ID), Instant.now()).isEmpty());
  }
}
