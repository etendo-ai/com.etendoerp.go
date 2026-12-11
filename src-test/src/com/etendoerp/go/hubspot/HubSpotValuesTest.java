/*
 *************************************************************************
 * The contents of this file are subject to the Etendo License
 * (the "License"), you may not use this file except in compliance
 * with the License.
 * You may obtain a copy of the License at
 * https://github.com/etendosoftware/etendo_core/blob/main/legal/Etendo_license.txt
 * Software distributed under the License is distributed on an
 * "AS IS" basis, WITHOUT WARRANTY OF ANY KIND, either express or
 * implied. See the License for the specific language governing rights
 * and limitations under the License.
 * All portions are Copyright (C) 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 *************************************************************************
 */
package com.etendoerp.go.hubspot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The deal's {@code etendo_plan}: the plan family a catalog key names, whatever its interval, and
 * nothing HubSpot's enumeration would refuse.
 *
 * @covers com.etendoerp.go.hubspot.HubSpotValues
 */
class HubSpotValuesTest {

  private static final String ACCOUNT = "ACC-1";

  @ParameterizedTest
  @CsvSource({
      "pro, pro",
      "start, start",
      "pro-annual, pro",
      "core-monthly, core",
      "scale_yearly, scale",
      "PRO-ANNUAL, pro",
      "' core ', core",
  })
  void mapsACatalogKeyToItsPlanFamily(String planKey, String expected) {
    assertEquals(expected, HubSpotValues.hubSpotPlan(planKey, ACCOUNT));
  }

  @ParameterizedTest
  @ValueSource(strings = { "legacy-productive", "premium", "professional", "-pro" })
  void dropsAKeyOutsideHubSpotsEnumeration(String planKey) {
    assertNull(HubSpotValues.hubSpotPlan(planKey, ACCOUNT));
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = { "   " })
  void sendsNoPlanWithoutAKey(String planKey) {
    assertNull(HubSpotValues.hubSpotPlan(planKey, ACCOUNT));
  }
}
