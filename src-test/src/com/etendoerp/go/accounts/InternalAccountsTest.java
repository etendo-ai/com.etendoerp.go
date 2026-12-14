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

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Test;

/**
 * @covers com.etendoerp.go.accounts.InternalAccounts
 */
public class InternalAccountsTest {

  @After
  public void clearConfiguration() {
    System.clearProperty(InternalAccounts.PROP_TEST_ACCOUNTS);
  }

  @Test
  public void theTeamsDomainsAreInternal() {
    assertTrue(InternalAccounts.isInternal("ana@etendo.ai"));
    assertTrue(InternalAccounts.isInternal(" Ana@Etendo.Software "));
  }

  @Test
  public void testPatternsAreInternal() {
    assertTrue(InternalAccounts.isInternal("ana+qa@gmail.com"));
    assertTrue(InternalAccounts.isInternal("ana+test3@empresa.es"));
    assertTrue(InternalAccounts.isInternal("ANA+QA_1@gmail.com"));
    assertTrue(InternalAccounts.isInternal("cualquiera@mailinator.com"));
  }

  @Test
  public void listedTestAccountsAreInternal() {
    System.setProperty(InternalAccounts.PROP_TEST_ACCOUNTS, " demo@cliente.es , otra@x.com");

    assertTrue(InternalAccounts.isInternal("Demo@Cliente.es"));
    assertTrue(InternalAccounts.isInternal("otra@x.com"));
    assertFalse(InternalAccounts.isInternal("demo2@cliente.es"));
  }

  @Test
  public void realAccountsAreNot() {
    assertFalse(InternalAccounts.isInternal("ana@gmail.com"));
    assertFalse(InternalAccounts.isInternal("ana+promo@gmail.com"));
    assertFalse(InternalAccounts.isInternal("testing@empresa.es"));
    assertFalse(InternalAccounts.isInternal("ana@notmailinator.com"));
    assertFalse(InternalAccounts.isInternal("ana@etendo.ai.fake.com"));
    assertFalse(InternalAccounts.isInternal(null));
    assertFalse(InternalAccounts.isInternal("sin-arroba"));
  }
}
