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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;

import java.lang.reflect.Field;
import java.util.List;

import javax.enterprise.inject.spi.BeanManager;
import javax.servlet.ServletContext;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.openbravo.base.weld.WeldUtils;
import org.openbravo.dal.core.DalContextListener;

/**
 * The one CDI lookup of the contributor runners: no beans and no call into {@link WeldUtils} when the JVM has
 * neither a servlet context nor a bean manager (a plain unit test), the beans when either is there (production, a
 * {@code WeldBaseTest}).
 *
 * @covers com.etendoerp.go.schemaforge.NeoContributorDiscovery
 */
public class NeoContributorDiscoveryTest {

  private Field staticBeanManager;
  private Object savedBeanManager;

  @Before
  public void saveTheStaticBeanManager() throws Exception {
    staticBeanManager = WeldUtils.class.getDeclaredField("staticBeanManager");
    staticBeanManager.setAccessible(true);
    savedBeanManager = staticBeanManager.get(null);
    staticBeanManager.set(null, null);
  }

  @After
  public void restoreTheStaticBeanManager() throws Exception {
    staticBeanManager.set(null, savedBeanManager);
  }

  @Test
  public void withoutServletContextNorBeanManagerThereAreNoBeansAndWeldIsNeverAsked() {
    try (MockedStatic<DalContextListener> listener = mockStatic(DalContextListener.class);
         MockedStatic<WeldUtils> weld = mockStatic(WeldUtils.class)) {
      listener.when(DalContextListener::getServletContext).thenReturn(null);

      assertTrue(NeoContributorDiscovery.instances(NeoWriteContributor.class).isEmpty());
      assertFalse(NeoContributorDiscovery.containerAvailable());
      weld.verify(() -> WeldUtils.getInstances(any()), never());
    }
  }

  @Test
  public void aBeanManagerSetByAWeldTestBaseFindsTheBeans() throws Exception {
    NeoWriteContributor bean = ctx -> null;
    staticBeanManager.set(null, mock(BeanManager.class));
    try (MockedStatic<DalContextListener> listener = mockStatic(DalContextListener.class);
         MockedStatic<WeldUtils> weld = mockStatic(WeldUtils.class)) {
      listener.when(DalContextListener::getServletContext).thenReturn(null);
      weld.when(() -> WeldUtils.getInstances(NeoWriteContributor.class)).thenReturn(List.of(bean));

      assertEquals(List.of(bean), NeoContributorDiscovery.instances(NeoWriteContributor.class));
    }
  }

  @Test
  public void aServletContextFindsTheBeans() {
    NeoListContributor bean = new NeoListContributor() { };
    try (MockedStatic<DalContextListener> listener = mockStatic(DalContextListener.class);
         MockedStatic<WeldUtils> weld = mockStatic(WeldUtils.class)) {
      listener.when(DalContextListener::getServletContext).thenReturn(mock(ServletContext.class));
      weld.when(() -> WeldUtils.getInstances(NeoListContributor.class)).thenReturn(List.of(bean));

      assertEquals(List.of(bean), NeoContributorDiscovery.instances(NeoListContributor.class));
    }
  }
}
