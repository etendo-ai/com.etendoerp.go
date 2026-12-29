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
import static org.junit.Assert.assertNull;

import java.util.UUID;

import org.hibernate.query.NativeQuery;
import org.junit.After;
import org.junit.Test;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.test.base.OBBaseTest;

/**
 * DB-backed proof of the functions behind the stored computed columns of {@code C_Year}
 * (ETP-5592): {@code ETGO_YEAR_PERIOD_STATUS} ({@code EM_Etgo_Period_Status}) and
 * {@code ETGO_YEAR_IS_CLOSED} ({@code EM_Etgo_Is_Closed}). They run synchronously inside the
 * period open/close and Close Year transactions, so they must be total: any exception would
 * roll those back.
 *
 * <p>Fixtures are inserted with native SQL (copying an existing row for the mandatory columns)
 * and rolled back in {@code @After}.
 *
 * @covers com.etendoerp.go.schemaforge.EtgoYearStoredFunctionsIntegrationTest
 */
public class EtgoYearStoredFunctionsIntegrationTest extends OBBaseTest {

  @After
  public void rollbackChanges() {
    while (OBContext.getOBContext() != null
        && OBContext.getOBContext().isInAdministratorMode()) {
      OBContext.restorePreviousMode();
    }
    OBDal.getInstance().rollbackAndClose();
  }

  private static String newId() {
    return UUID.randomUUID().toString().replace("-", "").toUpperCase();
  }

  private void exec(String sql, String... idParams) {
    NativeQuery<?> q = OBDal.getInstance().getSession().createNativeQuery(sql);
    for (int i = 0; i + 1 < idParams.length; i += 2) {
      q.setParameter(idParams[i], idParams[i + 1]);
    }
    q.executeUpdate();
  }

  private String status(String yearId) {
    NativeQuery<?> q = yearId == null
        ? OBDal.getInstance().getSession().createNativeQuery("SELECT etgo_year_period_status(NULL)")
        : OBDal.getInstance().getSession()
            .createNativeQuery("SELECT etgo_year_period_status(:id)").setParameter("id", yearId);
    return (String) q.uniqueResult();
  }

  private String newYear() {
    String id = newId();
    exec("INSERT INTO c_year (c_year_id, ad_client_id, ad_org_id, createdby, updatedby, year,"
        + " c_calendar_id) SELECT :id, ad_client_id, ad_org_id, createdby, updatedby, :yr,"
        + " c_calendar_id FROM c_year LIMIT 1", "id", id, "yr", id.substring(0, 10));
    return id;
  }

  private String newPeriod(String yearId) {
    String id = newId();
    // current_date, not now(): C_PERIOD_TRG2 sets the end date to the month's last day at 00:00,
    // so a start with a time of day on that day raised @DatesWrong@ (about 1 insert in 30).
    exec("INSERT INTO c_period (c_period_id, ad_client_id, ad_org_id, createdby, updatedby, name,"
        + " periodno, c_year_id, startdate, periodtype) SELECT :id, ad_client_id, ad_org_id,"
        + " createdby, updatedby, :nm, floor(random() * 1000000), :year, current_date + floor(random() * 100000) * interval '1 day', periodtype FROM c_period LIMIT 1",
        "id", id, "year", yearId, "nm", id.substring(0, 10));
    // Inserting a period makes core create its period controls; the tests own them instead.
    exec("DELETE FROM c_periodcontrol WHERE c_period_id = :id", "id", id);
    return id;
  }

  private void addControl(String periodId, String docBase, String periodStatus) {
    exec("INSERT INTO c_periodcontrol (c_periodcontrol_id, ad_client_id, ad_org_id, createdby,"
        + " updatedby, c_period_id, docbasetype, periodstatus, periodaction) SELECT :id,"
        + " ad_client_id, ad_org_id, createdby, updatedby, :period, :doc, :st, periodaction"
        + " FROM c_periodcontrol LIMIT 1",
        "id", newId(), "period", periodId, "doc", docBase, "st", periodStatus);
  }

  private String yearWithControls(String... statuses) {
    String year = newYear();
    String period = newPeriod(year);
    for (int i = 0; i < statuses.length; i++) {
      addControl(period, "T" + i, statuses[i]);
    }
    return year;
  }

  private void addClosing(String yearId, String isActive) {
    exec("INSERT INTO ad_org_closing (ad_org_closing_id, ad_client_id, ad_org_id, isactive,"
        + " created, createdby, updated, updatedby, c_year_id) SELECT :id, ad_client_id, ad_org_id,"
        + " :act, now(), createdby, now(), updatedby, :year FROM c_year LIMIT 1",
        "id", newId(), "act", isActive, "year", yearId);
  }

  private String isClosed(String yearId) {
    NativeQuery<?> q = yearId == null
        ? OBDal.getInstance().getSession().createNativeQuery("SELECT etgo_year_is_closed(NULL)")
        : OBDal.getInstance().getSession()
            .createNativeQuery("SELECT etgo_year_is_closed(:id)").setParameter("id", yearId);
    return String.valueOf(q.uniqueResult()); // CHAR(1) comes back as Character
  }

  private void inAdminMode(Runnable body) {
    setTestUserContext();
    OBContext.setAdminMode(true);
    try {
      body.run();
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  @Test
  public void nullIdYieldsNull() {
    inAdminMode(() -> assertNull(status(null)));
  }

  @Test
  public void unknownYearYieldsNull() {
    inAdminMode(() -> assertNull(status(newId())));
  }

  @Test
  public void yearWithoutPeriodsYieldsNull() {
    inAdminMode(() -> assertNull(status(newYear())));
  }

  @Test
  public void periodWithoutControlsYieldsNull() {
    inAdminMode(() -> {
      String year = newYear();
      newPeriod(year);
      assertNull(status(year));
    });
  }

  @Test
  public void uniformStatusIsReturnedAsIs() {
    inAdminMode(() -> {
      for (String st : new String[] { "N", "O", "C", "P" }) {
        assertEquals(st, status(yearWithControls(st, st)));
      }
    });
  }

  @Test
  public void mixedStatusesYieldM() {
    inAdminMode(() -> assertEquals("M", status(yearWithControls("O", "C"))));
  }

  @Test
  public void statusesAcrossPeriodsOfTheYearAreCombined() {
    inAdminMode(() -> {
      String year = newYear();
      addControl(newPeriod(year), "T0", "O");
      addControl(newPeriod(year), "T0", "C");
      assertEquals("M", status(year));
    });
  }

  @Test
  public void isClosedNullIdYieldsN() {
    inAdminMode(() -> assertEquals("N", isClosed(null)));
  }

  @Test
  public void isClosedUnknownYearYieldsN() {
    inAdminMode(() -> assertEquals("N", isClosed(newId())));
  }

  @Test
  public void isClosedYearWithoutClosingRowsYieldsN() {
    inAdminMode(() -> assertEquals("N", isClosed(newYear())));
  }

  @Test
  public void isClosedActiveClosingRowYieldsY() {
    inAdminMode(() -> {
      String year = newYear();
      addClosing(year, "Y");
      assertEquals("Y", isClosed(year));
    });
  }

  @Test
  public void isClosedOnlyInactiveClosingRowsYieldsN() {
    inAdminMode(() -> {
      String year = newYear();
      addClosing(year, "N");
      addClosing(year, "N");
      assertEquals("N", isClosed(year));
    });
  }

  @Test
  public void isClosedSeveralClosingRowsYieldsY() {
    inAdminMode(() -> {
      String year = newYear();
      addClosing(year, "N");
      addClosing(year, "Y");
      addClosing(year, "Y");
      assertEquals("Y", isClosed(year));
    });
  }
}
