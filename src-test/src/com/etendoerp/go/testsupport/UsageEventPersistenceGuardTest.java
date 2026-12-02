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

package com.etendoerp.go.testsupport;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import com.etendoerp.go.schemaforge.NeoWriteUsage;
import com.etendoerp.go.usageevents.UsageEventTestSupport;

/**
 * Guards the JVM-wide rule that a mocked test never stores usage events (ETP-6557): the fake
 * events of BatchService, NeoCrudHandler, McpToolRouter, BatchJobService... tests reached
 * {@code ETGO_USAGE_EVENT} of the environment the tests ran against.
 *
 * @covers com.etendoerp.go.testsupport.UsageEventPersistenceGuard
 */
public class UsageEventPersistenceGuardTest {

  /** Without the listener registered, the recorder would start the production JDBC writer here. */
  @Test
  public void aMockedTestRecordsThroughTheDiscardingWriter() {
    assertTrue("the UsageEventPersistenceGuard listener did not run in this JVM",
        UsageEventTestSupport.isDiscarding());

    NeoWriteUsage.recordWrite(new NeoWriteUsage.Write("product", "product",
        NeoWriteUsage.ACTION_CREATE, true, null, "guard-test", null));

    assertTrue("recording must not swap the discarding writer for the production one",
        UsageEventTestSupport.isDiscarding());
  }

  @Test
  public void onlyMockedTestClassesAreGuarded() {
    assertTrue(UsageEventPersistenceGuard.isMockedTestClass(
        "com.etendoerp.go.schemaforge.BatchServiceTest"));
    assertTrue(UsageEventPersistenceGuard.isMockedTestClass(
        "com.etendoerp.go.usageevents.UsageEventTest$BuilderDefaults"));
    assertTrue("an unknown class stores nothing",
        UsageEventPersistenceGuard.isMockedTestClass("com.example.DoesNotExistTest"));
    assertFalse(UsageEventPersistenceGuard.isMockedTestClass(
        "com.etendoerp.go.schemaforge.SomethingIntegrationTest"));
    assertFalse(UsageEventPersistenceGuard.isMockedTestClass(
        "com.etendoerp.go.schemaforge.SomethingIntegrationTest$Nested"));
    assertFalse("an OBBaseTest runs against the DAL and records as before",
        UsageEventPersistenceGuard.isMockedTestClass("org.openbravo.test.base.OBBaseTest"));
    assertFalse(UsageEventPersistenceGuard.isMockedTestClass(null));
  }
}
