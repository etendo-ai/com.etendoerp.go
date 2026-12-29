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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.financialmgmt.calendar.Calendar;
import org.openbravo.model.financialmgmt.calendar.PeriodControl;
import org.openbravo.model.financialmgmt.calendar.Year;
import org.openbravo.test.base.OBBaseTest;

/**
 * Real-HQL checks of the period-control helpers {@code YearCloseHandler.closableControls},
 * {@code restoreControls} and {@code closeOpenPeriods}, which {@link YearCloseHandlerTest} can
 * only mock. Nothing is committed: the handler's {@code commit()} is neutralised and the
 * transaction is rolled back in {@link #rollBack()}, so existing tenant data is never changed.
 *
 * @covers com.etendoerp.go.schemaforge.YearCloseHandler
 */
public class YearCloseHandlerPeriodControlsIntegrationTest extends OBBaseTest {

  private YearCloseHandler handler;
  private Year year;
  /** Ids of the year's controls, all initially open (O). */
  private List<String> controlIds;

  @Before
  public void pickYear() {
    handler = new YearCloseHandler() {
      @Override
      void commit() {
        OBDal.getInstance().flush(); // keep the work inside the test transaction
      }

      @Override
      void normalizePeriodControls(Year y) {
        // period flags are not under test here
      }
    };
    setQAAdminContext(); // the QA Testing tenant ships fiscal years with open periods
    String yearId = (String) OBDal.getInstance().getSession().createQuery(
        "select pc.period.year.id from " + PeriodControl.ENTITY_NAME
            + " pc where pc.periodStatus = 'O' and pc.period.year.client.id = :c order by pc.period.year.id")
        .setParameter("c", QA_TEST_CLIENT_ID).setMaxResults(1).uniqueResult();
    assertNotNull("The database must hold a year with open period controls", yearId);
    year = OBDal.getInstance().get(Year.class, yearId);
    assertNotNull("The database must hold a year with open period controls", year);
    controlIds = ids("pc.periodStatus = 'O'", 4);
    assertEquals("need 4 open controls in the year", 4, controlIds.size());
  }

  @After
  public void rollBack() {
    OBDal.getInstance().rollbackAndClose();
  }

  @Test
  public void closableControlsReturnsEveryNonClosedNonPermanentControlOfTheYear() {
    setStatus(controlIds.get(0), "C", "C");
    setStatus(controlIds.get(1), "P", "C");
    setStatus(controlIds.get(2), "N", "O");

    Map<String, String> snapshot = handler.closableControls(year);

    assertFalse("closed controls are skipped", snapshot.containsKey(controlIds.get(0)));
    assertFalse("permanently closed controls are skipped", snapshot.containsKey(controlIds.get(1)));
    assertEquals("N", snapshot.get(controlIds.get(2)));
    assertEquals("O", snapshot.get(controlIds.get(3)));
    assertTrue(snapshot.values().stream().allMatch(s -> "O".equals(s) || "N".equals(s)));
    long expected = (Long) OBDal.getInstance().getSession().createQuery(
        "select count(pc) from " + PeriodControl.ENTITY_NAME + " pc where pc.period.year.id = :y"
            + " and pc.periodStatus not in ('C','P')").setParameter("y", year.getId())
        .uniqueResult();
    assertEquals(expected, snapshot.size());
  }

  @Test
  public void restoreControlsPutsEachControlBackToItsSnapshotStatus() {
    String wasOpen = controlIds.get(0);
    String wasNever = controlIds.get(1);
    String untouched = controlIds.get(2);
    setStatus(wasOpen, "C", "C");
    setStatus(wasNever, "C", "C");
    setStatus(untouched, "C", "C");
    Map<String, String> snapshot = new LinkedHashMap<>();
    snapshot.put(wasOpen, "O");
    snapshot.put(wasNever, "N");

    assertTrue(handler.restoreControls(year, snapshot));

    assertEquals("O/C", state(wasOpen));
    assertEquals("N/O", state(wasNever));
    assertEquals("a control outside the snapshot is not touched", "C/C", state(untouched));
  }

  @Test
  public void closeOpenPeriodsClosesOpenAndNeverOpenedControlsAndLeavesPermanentOnes() {
    String open = controlIds.get(0);
    String never = controlIds.get(1);
    String permanent = controlIds.get(2);
    setStatus(never, "N", "O");
    setStatus(permanent, "P", "C");
    Map<String, String> snapshot = handler.closableControls(year);

    handler.closeOpenPeriods(year, snapshot);

    OBDal.getInstance().getSession().clear();
    assertEquals("C", state(open).substring(0, 1));
    assertEquals("C", state(never).substring(0, 1));
    assertEquals("P", state(permanent).substring(0, 1));
  }

  @Test
  public void existsDuplicateYearMatchesCalendarAndYearAndExcludesTheEditedYear() {
    Object[] own = (Object[]) OBDal.getInstance().getSession().createQuery(
        "select y.calendar.id, y.fiscalYear from " + Year.ENTITY_NAME + " y where y.id = :y")
        .setParameter("y", year.getId()).uniqueResult();
    String calendarId = (String) own[0];
    String ownYear = (String) own[1];
    @SuppressWarnings("unchecked")
    List<String> others = OBDal.getInstance().getSession().createQuery(
        "select y.fiscalYear from " + Year.ENTITY_NAME
            + " y where y.calendar.id = :c and y.id <> :y").setParameter("c", calendarId)
        .setParameter("y", year.getId()).setMaxResults(1).list();

    assertTrue("create shape: existing year", handler.existsDuplicateYear(calendarId, ownYear, null));
    @SuppressWarnings("unchecked")
    List<String> otherCalendars = OBDal.getInstance().getSession().createQuery(
        "select c.id from " + Calendar.ENTITY_NAME + " c where c.id <> :c and not exists ("
            + "select 1 from " + Year.ENTITY_NAME + " y where y.calendar = c and y.fiscalYear = :fy)")
        .setParameter("c", calendarId).setParameter("fy", ownYear).setMaxResults(1).list();
    assertFalse("fixture needs a calendar without " + ownYear, otherCalendars.isEmpty());
    assertFalse("create shape: same year in another calendar is not a duplicate",
        handler.existsDuplicateYear(otherCalendars.get(0), ownYear, null));
    assertFalse("create shape: unknown year", handler.existsDuplicateYear(calendarId, "1801", null));
    assertFalse("update shape: own year is excluded",
        handler.existsDuplicateYear(null, ownYear, year.getId()));
    assertFalse("update shape: unknown year",
        handler.existsDuplicateYear(null, "1801", year.getId()));
    assertFalse("fixture needs a second year in the calendar", others.isEmpty());
    assertTrue("update shape: another year of the same calendar",
        handler.existsDuplicateYear(null, others.get(0), year.getId()));
  }

  private List<String> ids(String where, int max) {
    @SuppressWarnings("unchecked")
    List<String> rows = OBDal.getInstance().getSession().createQuery(
        "select pc.id from " + PeriodControl.ENTITY_NAME + " pc where pc.period.year.id = :y and "
            + where + " order by pc.id").setParameter("y", year.getId()).setMaxResults(max).list();
    return rows;
  }

  private void setStatus(String id, String status, String openClose) {
    OBDal.getInstance().getSession().createQuery("update " + PeriodControl.ENTITY_NAME
        + " set periodStatus = :s, openClose = :o where id = :id")
        .setParameter("s", status).setParameter("o", openClose).setParameter("id", id)
        .executeUpdate();
  }

  /** "periodStatus/openClose" read fresh from the database. */
  private String state(String id) {
    Object[] row = (Object[]) OBDal.getInstance().getSession().createQuery(
        "select pc.periodStatus, pc.openClose from " + PeriodControl.ENTITY_NAME
            + " pc where pc.id = :id").setParameter("id", id).uniqueResult();
    return row[0] + "/" + row[1];
  }
}
