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

package com.etendoerp.go.attributes;

import static org.junit.Assert.assertEquals;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.TimeZone;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * The calendar day a stored date attribute value is read back as: the day the writer stored, whatever the server
 * default zone (a value must never move a day when it is read through UTC).
 *
 * @covers com.etendoerp.go.attributes.AttributeGridPayload
 */
public class AttributeGridPayloadTest {

  private static final String[] ZONES = { "UTC", "Europe/Madrid", "America/Argentina/Buenos_Aires",
      "Pacific/Auckland", "America/Los_Angeles" };

  private TimeZone original;

  @Before
  public void rememberTheDefaultZone() {
    original = TimeZone.getDefault();
  }

  @After
  public void restoreTheDefaultZone() {
    TimeZone.setDefault(original);
  }

  private static java.util.Date localInstant(String zone, LocalDateTime local) {
    return java.util.Date.from(local.atZone(ZoneId.of(zone)).toInstant());
  }

  @Test
  public void aSqlDateReadsAsTheStoredDayInEveryZone() {
    for (String zone : ZONES) {
      TimeZone.setDefault(TimeZone.getTimeZone(zone));

      assertEquals(zone, "2026-12-04", AttributeGridPayload.calendarDate(Date.valueOf(LocalDate.of(2026, 12, 4))));
    }
  }

  @Test
  public void aTimestampAtLocalMidnightReadsAsThatDayInEveryZone() {
    for (String zone : ZONES) {
      TimeZone.setDefault(TimeZone.getTimeZone(zone));

      assertEquals(zone, "2026-12-04",
          AttributeGridPayload.calendarDate(Timestamp.valueOf(LocalDateTime.of(2026, 12, 4, 0, 0, 0))));
    }
  }

  @Test
  public void aTimestampJustBeforeMidnightStaysOnItsDay() {
    for (String zone : ZONES) {
      TimeZone.setDefault(TimeZone.getTimeZone(zone));

      assertEquals(zone, "2026-12-04",
          AttributeGridPayload.calendarDate(Timestamp.valueOf(LocalDateTime.of(2026, 12, 4, 23, 59, 59))));
    }
  }

  @Test
  public void aPlainUtilDateReadsAsTheDayItDenotesInTheServerZone() {
    for (String zone : new String[] { "Europe/Madrid", "America/Argentina/Buenos_Aires", "Pacific/Auckland" }) {
      TimeZone.setDefault(TimeZone.getTimeZone(zone));

      assertEquals(zone + " local midnight", "2026-12-04",
          AttributeGridPayload.calendarDate(localInstant(zone, LocalDateTime.of(2026, 12, 4, 0, 0))));
      assertEquals(zone + " late evening", "2026-12-04",
          AttributeGridPayload.calendarDate(localInstant(zone, LocalDateTime.of(2026, 12, 4, 23, 30))));
    }
  }

  @Test
  public void midnightInAnEasternZoneWouldBeThePreviousDayThroughUtc() {
    // The regression this method exists for: Madrid midnight is 23:00Z of the previous day.
    TimeZone.setDefault(TimeZone.getTimeZone("Europe/Madrid"));
    java.util.Date madridMidnight = localInstant("Europe/Madrid", LocalDateTime.of(2026, 12, 4, 0, 0));

    assertEquals("2026-12-03", madridMidnight.toInstant().atZone(ZoneId.of("UTC")).toLocalDate().toString());
    assertEquals("2026-12-04", AttributeGridPayload.calendarDate(madridMidnight));
  }
}
