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
 * All portions are Copyright (C) 2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */

package com.etendoerp.go.rest;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.atomic.AtomicLong;

import org.junit.Test;

/**
 * Budgets of the register and verification-resend endpoints (ETP-6780).
 *
 * @covers com.etendoerp.go.rest.SignupRateLimits
 */
public class SignupRateLimitsTest {

  private final AtomicLong clock = new AtomicLong(1_000_000L);
  private final SignupRateLimits limits = new SignupRateLimits(clock::get);

  @Test
  public void fiveRegistrationsFromOneIpPassAndTheSixthIsRefused() {
    for (int i = 1; i <= 5; i++) {
      assertTrue("register " + i, limits.allowRegister("1.1.1.1", "u" + i + "@x.com").allowed());
    }
    SignupRateLimits.Decision sixth = limits.allowRegister("1.1.1.1", "u6@x.com");
    assertFalse(sixth.allowed());
    assertEquals(900L, sixth.retryAfterSeconds());
  }

  @Test
  public void theIpIsAllowedAgainOnceTheWindowElapsed() {
    for (int i = 1; i <= 6; i++) {
      limits.allowRegister("1.1.1.1", "u" + i + "@x.com");
    }
    clock.addAndGet(900_000L);
    assertTrue(limits.allowRegister("1.1.1.1", "u7@x.com").allowed());
  }

  @Test
  public void aliasesOfOneMailboxShareABudgetAcrossIps() {
    assertTrue(limits.allowRegister("1.1.1.1", "a+1@x.com").allowed());
    assertTrue(limits.allowRegister("1.1.1.2", "A+2@X.com").allowed());
    assertTrue(limits.allowRegister("1.1.1.3", "a+3@x.com").allowed());
    SignupRateLimits.Decision fourth = limits.allowRegister("1.1.1.4", "a@x.com");
    assertFalse(fourth.allowed());
    assertEquals(3600L, fourth.retryAfterSeconds());
  }

  @Test
  public void aCallRefusedByItsIpDoesNotChargeTheMailbox() {
    for (int i = 1; i <= 5; i++) {
      limits.allowRegister("1.1.1.1", "u" + i + "@x.com");
    }
    for (int i = 1; i <= 3; i++) {
      SignupRateLimits.Decision refused = limits.allowRegister("1.1.1.1", "t@x.com");
      assertFalse("spent IP, call " + i, refused.allowed());
      assertEquals(900L, refused.retryAfterSeconds());
    }
    for (int i = 2; i <= 4; i++) {
      assertTrue("owner from IP " + i, limits.allowRegister("1.1.1." + i, "t@x.com").allowed());
    }
    assertFalse(limits.allowRegister("1.1.1.5", "t@x.com").allowed());
  }

  @Test
  public void canonicalMailboxDropsThePlusTagAndLowerCases() {
    assertEquals("name@example.com", SignupRateLimits.canonicalMailbox("Name+tag@Example.com"));
    assertEquals("name@example.com", SignupRateLimits.canonicalMailbox("name@example.com"));
    assertEquals("+x@d.com", SignupRateLimits.canonicalMailbox("+x@d.com"));
    assertEquals("noat", SignupRateLimits.canonicalMailbox("NoAt"));
    assertEquals("", SignupRateLimits.canonicalMailbox(null));
  }

  @Test
  public void threeResendsPerAccountPassAndTheFourthIsRefused() {
    for (int i = 1; i <= 3; i++) {
      assertTrue("resend " + i, limits.allowResend("2.2.2." + i, "acct").allowed());
    }
    assertFalse(limits.allowResend("2.2.2.9", "acct").allowed());
  }

  @Test
  public void otherAccountsFromOneIpPassUntilTheIpBudget() {
    for (int i = 1; i <= 10; i++) {
      assertTrue("account " + i, limits.allowResend("2.2.2.2", "acct" + i).allowed());
    }
    assertFalse(limits.allowResend("2.2.2.2", "acct11").allowed());
  }

  @Test
  public void aBlankRemoteAddressIsStillLimited() {
    for (int i = 1; i <= 5; i++) {
      assertTrue(limits.allowRegister(null, "u" + i + "@x.com").allowed());
    }
    assertFalse(limits.allowRegister("", "u6@x.com").allowed());
  }
}
