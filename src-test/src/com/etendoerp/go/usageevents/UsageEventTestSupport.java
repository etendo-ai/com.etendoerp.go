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

package com.etendoerp.go.usageevents;

import java.lang.reflect.Field;
import java.util.List;

/**
 * Test-only access to the recorder's existing writer seam ({@link UsageEventRecorder#setWriter},
 * {@link UsageEventWriter#start(int, UsageEventWriter.Sink, java.util.function.LongSupplier)}),
 * for test infrastructure outside this package.
 *
 * <p>Used by {@code com.etendoerp.go.testsupport.UsageEventPersistenceGuard} so that a mocked test
 * never INSERTs into {@code ETGO_USAGE_EVENT}: every producer (business writes, batch jobs, logins,
 * ratings, ...) calls {@link UsageEventRecorder#submit}, which in a JVM with an
 * {@code Openbravo.properties} and a reachable database would otherwise start the production JDBC
 * writer and persist the fake events of the test.</p>
 */
public final class UsageEventTestSupport {

  /** One per JVM: a writer whose sink accepts every batch and stores nothing. */
  private static volatile UsageEventWriter discarding;

  private UsageEventTestSupport() {
  }

  /** Make the recorder hand every event to a writer that stores nothing. */
  public static void discardEvents() {
    UsageEventRecorder.setWriter(discardingWriter());
  }

  /** Go back to the lazily started production writer (the recorder's default). */
  public static void useProductionWriter() {
    UsageEventRecorder.setWriter(null);
  }

  /** @return true when the recorder currently hands events to the discarding writer */
  public static boolean isDiscarding() {
    try {
      Field field = UsageEventRecorder.class.getDeclaredField("writer");
      field.setAccessible(true);
      Object current = field.get(null);
      return current != null && current == discarding;
    } catch (ReflectiveOperationException e) {
      return false;
    }
  }

  private static UsageEventWriter discardingWriter() {
    UsageEventWriter local = discarding;
    if (local == null) {
      synchronized (UsageEventTestSupport.class) {
        local = discarding;
        if (local == null) {
          local = UsageEventWriter.start(UsageEventWriter.QUEUE_CAPACITY, List::size,
              System::currentTimeMillis);
          discarding = local;
        }
      }
    }
    return local;
  }
}
