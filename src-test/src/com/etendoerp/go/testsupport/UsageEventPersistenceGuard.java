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

import java.util.Optional;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.TestSource;
import org.junit.platform.engine.support.descriptor.ClassSource;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;

import com.etendoerp.go.usageevents.UsageEventTestSupport;

/**
 * Keeps mocked tests from INSERTing usage events into {@code ETGO_USAGE_EVENT}.
 *
 * <p><b>Why.</b> Every usage event producer calls {@code UsageEventRecorder.submit}, which starts
 * the production JDBC writer on first use. A mocked test that drives a real write path —
 * {@code BatchService}, {@code NeoCrudHandler}, {@code NeoSubEndpointDispatcher},
 * {@code McpToolRouter}, {@code BatchJobService}, a login — runs that code in a JVM that has the
 * environment's {@code Openbravo.properties} and its database, so the fake events of the test
 * ({@code neo.write.completed} with ids such as {@code rec-1}, {@code session.login}, ...) were
 * persisted as real rows (ETP-6557). Patching each test class is a list somebody forgets to extend
 * with the next producer or the next test.</p>
 *
 * <p><b>How.</b> Registered through
 * {@code META-INF/services/org.junit.platform.launcher.TestExecutionListener}, like
 * {@link StaticStateLeakListener}. When a mocked test class, or one of its tests, starts, the
 * recorder's writer is replaced (through its existing test seam) by one that stores nothing; it is
 * installed again before every test because a test may reset the seam in its own teardown, and it
 * runs before {@code @Before}/{@code @BeforeEach}, so a test that installs its own capturing writer
 * still does. When the class finishes the recorder goes back to its default, so a DAL integration
 * test ({@code *IntegrationTest}, or any subclass of {@code OBBaseTest}) records exactly as before.
 * Production code is untouched.</p>
 *
 * <p>It never fails a test JVM: any problem is logged and swallowed.</p>
 *
 * <p>Guarded by {@code UsageEventPersistenceGuardTest}.</p>
 */
public class UsageEventPersistenceGuard implements TestExecutionListener {

  private static final Logger log = LogManager.getLogger();

  private static final String OB_BASE_TEST = "org.openbravo.test.base.OBBaseTest";

  @Override
  public void executionStarted(TestIdentifier testIdentifier) {
    try {
      if (isMockedTestClass(classNameOf(testIdentifier))) {
        UsageEventTestSupport.discardEvents();
      }
    } catch (Throwable t) { // NOSONAR a test-infrastructure hook must never break the JVM
      log.warn("Could not stop usage events from being stored for {}",
          testIdentifier.getLegacyReportingName(), t);
    }
  }

  @Override
  public void executionFinished(TestIdentifier testIdentifier,
      TestExecutionResult testExecutionResult) {
    try {
      Optional<TestSource> source = testIdentifier.getSource();
      boolean topLevelClass = source.filter(ClassSource.class::isInstance).isPresent()
          && !classNameOf(testIdentifier).contains("$");
      if (topLevelClass && isMockedTestClass(classNameOf(testIdentifier))) {
        UsageEventTestSupport.useProductionWriter();
      }
    } catch (Throwable t) { // NOSONAR a test-infrastructure hook must never break the JVM
      log.warn("Could not restore the usage event writer after {}",
          testIdentifier.getLegacyReportingName(), t);
    }
  }

  /** @return the class of a class or method test source, or null for any other node */
  static String classNameOf(TestIdentifier testIdentifier) {
    TestSource source = testIdentifier.getSource().orElse(null);
    if (source instanceof ClassSource) {
      return ((ClassSource) source).getClassName();
    }
    if (source instanceof MethodSource) {
      return ((MethodSource) source).getClassName();
    }
    return null;
  }

  /**
   * A test class that runs without the DAL: not an {@code *IntegrationTest} (the rule of the
   * {@code goCell*} tasks) and not an {@code OBBaseTest}. A nested class is judged by its outermost
   * class.
   *
   * @param className the binary name of the test class, may be null
   * @return true when usage events of this class must not be stored
   */
  static boolean isMockedTestClass(String className) {
    if (className == null) {
      return false;
    }
    String outer = className.contains("$") ? className.substring(0, className.indexOf('$'))
        : className;
    if (outer.endsWith("IntegrationTest")) {
      return false;
    }
    try {
      Class<?> type = Class.forName(outer, false,
          Thread.currentThread().getContextClassLoader());
      for (Class<?> c = type; c != null; c = c.getSuperclass()) {
        if (OB_BASE_TEST.equals(c.getName())) {
          return false;
        }
      }
    } catch (Throwable t) { // NOSONAR unknown class: the safe side is to store nothing
      log.debug("Could not load test class {}; its usage events are not stored", outer, t);
    }
    return true;
  }
}
