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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Test;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.datamodel.Column;
import org.openbravo.test.base.OBBaseTest;

import com.etendoerp.go.schemaforge.data.SFEntity;

/**
 * The batch memo against a real Hibernate session: {@code session.clear()} keeps the same session
 * but detaches every object in it, so a remembered {@link SFEntity} whose graph holds an
 * uninitialized lazy proxy would throw {@code LazyInitializationException} on its next read.
 *
 * <p>Fixture, shipped with every database: the {@code sales-order}/{@code header} entity
 * ({@code ETGO_SF_ENTITY} {@value #SALES_ORDER_HEADER_ENTITY_ID}) and core column
 * {@value #BPARTNER_LOCATION_COLUMN_ID} ({@code C_Order.C_BPartner_Location_ID}, whose validation
 * rule is a lazy many-to-one).
 *
 * @covers com.etendoerp.go.schemaforge.NeoBatchScope
 */
public class NeoBatchScopeSessionIntegrationTest extends OBBaseTest {

  private static final String SALES_ORDER_HEADER_ENTITY_ID = "3B006BDF3E704510B38D814A703AD8A1";
  private static final String BPARTNER_LOCATION_COLUMN_ID = "3400";
  private static final String KEY = NeoBatchScope.class.getName() + "|entity|test";

  @After
  public void rollBack() {
    OBDal.getInstance().rollbackAndClose();
  }

  @Test
  public void memoizeReturnsAnAttachedEntityAfterTheSessionIsCleared() {
    OBContext.setAdminMode(true);
    NeoBatchScope previous = NeoBatchScope.open(false);
    try {
      SFEntity first = NeoBatchScope.memoize(KEY,
          () -> OBDal.getInstance().get(SFEntity.class, SALES_ORDER_HEADER_ENTITY_ID));
      assertNotNull("the sales-order header entity ships with the module", first);
      // Walk the column list the way the write preflight does, WITHOUT reading getValidation():
      // the proxy must stay uninitialized so a detached graph would fail on it.
      assertNotNull(columnOf(first));

      OBDal.getInstance().getSession().clear();

      SFEntity second = NeoBatchScope.memoize(KEY,
          () -> OBDal.getInstance().get(SFEntity.class, SALES_ORDER_HEADER_ENTITY_ID));
      assertNotSame("the cleared entity is reloaded", first, second);
      assertTrue("the reloaded entity belongs to the session",
          OBDal.getInstance().getSession().contains(second));
      Column column = columnOf(second);
      assertEquals("the validation rule is readable (167)", "167",
          column.getValidation().getId());
    } finally {
      NeoBatchScope.close(previous);
      OBContext.restorePreviousMode();
    }
  }

  private static Column columnOf(SFEntity entity) {
    for (Column column : entity.getADTab().getTable().getADColumnList()) {
      if (BPARTNER_LOCATION_COLUMN_ID.equals(column.getId())) {
        return column;
      }
    }
    throw new AssertionError("column " + BPARTNER_LOCATION_COLUMN_ID + " is not in the entity's table");
  }
}
