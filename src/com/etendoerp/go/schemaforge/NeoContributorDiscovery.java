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

package com.etendoerp.go.schemaforge;

import java.lang.reflect.Field;
import java.util.List;

import javax.enterprise.inject.spi.BeanManager;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.openbravo.base.weld.WeldUtils;
import org.openbravo.dal.core.DalContextListener;

/**
 * The one CDI lookup of the contributor runners ({@link NeoListContributors}, {@link NeoWriteContributors}):
 * the beans of a type, or none when this JVM has no CDI container to ask.
 *
 * <p>{@link WeldUtils#getStaticInstanceBeanManager()} reads the bean manager from the servlet context the first
 * time and fails (NullPointerException) when there is none, as in a plain unit test of a caller. Production always
 * has a servlet context. A Weld test base ({@code WeldBaseTest}) has none either but sets the bean manager directly
 * ({@link WeldUtils#setStaticInstanceBeanManager}); its suites drive the real REST paths through these runners, so
 * that case must still find the beans. WeldUtils exposes no accessor for "already set", hence the field read.</p>
 */
final class NeoContributorDiscovery {

  private static final Logger log = LogManager.getLogger(NeoContributorDiscovery.class);
  private static final String STATIC_BEAN_MANAGER_FIELD = "staticBeanManager";

  private NeoContributorDiscovery() {
  }

  /**
   * The beans of {@code type} CDI knows, or none without a container.
   *
   * @param type the contributor interface
   * @param <T>  its type
   * @return the beans, in discovery order; empty without a servlet context and without a bean manager
   */
  static <T> List<T> instances(Class<T> type) {
    if (!containerAvailable()) {
      return List.of();
    }
    return WeldUtils.getInstances(type);
  }

  /** Whether {@link WeldUtils} can resolve a bean manager without failing. */
  static boolean containerAvailable() {
    return DalContextListener.getServletContext() != null || staticBeanManagerSet();
  }

  private static boolean staticBeanManagerSet() {
    try {
      Field field = WeldUtils.class.getDeclaredField(STATIC_BEAN_MANAGER_FIELD);
      field.setAccessible(true); // NOSONAR the only way to ask WeldUtils whether a test set its bean manager
      return field.get(null) instanceof BeanManager;
    } catch (ReflectiveOperationException e) {
      log.debug("Cannot read WeldUtils.{}: {}", STATIC_BEAN_MANAGER_FIELD, e.getMessage());
      return false;
    }
  }
}
