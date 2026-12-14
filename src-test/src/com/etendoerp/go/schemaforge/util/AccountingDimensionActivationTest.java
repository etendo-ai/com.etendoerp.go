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
 * All portions are Copyright © 2021–2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */

package com.etendoerp.go.schemaforge.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import org.hibernate.Session;
import org.hibernate.query.Query;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.MockedStatic;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.erpCommon.utility.DimensionDisplayUtility;
import org.openbravo.model.ad.system.Client;

/**
 * Unit tests for {@link AccountingDimensionActivation}: the one answer behind the
 * {@code @ACCT_DIMENSION_DISPLAY@} display logic and the server-side gate of the inactive
 * accounting dimensions.
 *
 * @covers com.etendoerp.go.schemaforge.util.AccountingDimensionActivation
 */
class AccountingDimensionActivationTest {

  private static final String CENTRAL = DimensionDisplayUtility.IsAcctDimCentrally;

  private static Map<String, Object> flags(String... keyValues) {
    Map<String, Object> flags = new HashMap<>();
    for (int i = 0; i < keyValues.length; i += 2) {
      flags.put(keyValues[i], keyValues[i + 1]);
    }
    return flags;
  }

  /** Rows: case, flags, candidate document base types, level, expected. */
  static Stream<Arguments> decisions() {
    return Stream.of(
        Arguments.of("not central: the element flag is on", flags(CENTRAL, "N", "$Element_PJ", "Y"),
            null, null, true),
        Arguments.of("not central: the element flag is off", flags(CENTRAL, "N", "$Element_PJ", "N"),
            List.of("SOO"), "H", false),
        Arguments.of("not central: no flag at all is inactive", flags(CENTRAL, "N"), null, null,
            false),
        Arguments.of("no central flag is read as not central", flags("$Element_PJ", "Y"), null, null,
            true),
        Arguments.of("central: configured for the document type and level",
            flags(CENTRAL, "Y", "$Element_PJ_SOO_H", "Y"), List.of("SOO"), "H", true),
        Arguments.of("central: configured off for the document type",
            flags(CENTRAL, "Y", "$Element_PJ_SOO_H", "N"), List.of("SOO"), "H", false),
        Arguments.of("central: configured for another level only",
            flags(CENTRAL, "Y", "$Element_PJ_SOO_L", "Y"), List.of("SOO"), "H", false),
        Arguments.of("central: active for any one of the candidate types",
            flags(CENTRAL, "Y", "$Element_PJ_ARC_H", "Y"), List.of("ARI", "ARC"), "H", true),
        Arguments.of("central: active for none of the candidate types",
            flags(CENTRAL, "Y", "$Element_PJ_ARF_H", "Y"), List.of("ARI", "ARC"), "H", false),
        Arguments.of("central: unknown document type fails open", flags(CENTRAL, "Y"), null, "H",
            true),
        Arguments.of("central: no candidate types fails open", flags(CENTRAL, "Y"), List.of(), "H",
            true),
        Arguments.of("central: unknown level fails open", flags(CENTRAL, "Y"), List.of("SOO"), null,
            true));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("decisions")
  @DisplayName("isActive follows the display logic of each client type")
  void isActiveFollowsTheDisplayLogic(String scenario, Map<String, Object> flags,
      List<String> docBaseTypes, String level, boolean expected) {
    assertEquals(expected, AccountingDimensionActivation.isActive(flags, "PJ", docBaseTypes, level),
        scenario);
  }

  @Test
  @DisplayName("levelOf has no level for an unknown table")
  void levelOfWithoutATableIsNull() {
    assertNull(AccountingDimensionActivation.levelOf(null, "PJ"));
  }

  /**
   * The gate's whole decision, end to end over the DAL boundary: a centrally maintained client
   * that shows the project but not the cost center on sales orders gets only the cost center
   * back, in the order asked.
   */
  @Test
  @DisplayName("inactiveElements returns only the dimensions the client config turns off")
  void inactiveElementsReturnsTheDeactivatedDimensions() {
    Client client = mock(Client.class);
    when(client.isAcctdimCentrallyMaintained()).thenReturn(true);
    Client currentClient = mock(Client.class);
    when(currentClient.getId()).thenReturn("CLIENT-1");
    OBContext obContext = mock(OBContext.class);
    when(obContext.getCurrentClient()).thenReturn(currentClient);
    Map<String, String> configuration = Map.of("$Element_PJ_SOO_H", "Y", "$Element_CC_SOO_H", "N");
    @SuppressWarnings("unchecked")
    Query<String> levelQuery = mock(Query.class, RETURNS_SELF);
    List<String> levels = List.of("H");
    when(levelQuery.list()).thenReturn(levels);
    Session session = mock(Session.class);
    when(session.createQuery(anyString(), eq(String.class))).thenReturn(levelQuery);
    OBDal dal = mock(OBDal.class);
    when(dal.get(Client.class, "CLIENT-1")).thenReturn(client);
    when(dal.getSession()).thenReturn(session);

    try (MockedStatic<OBContext> context = mockStatic(OBContext.class);
        MockedStatic<OBDal> dalStatic = mockStatic(OBDal.class);
        MockedStatic<NeoAdminMode> admin = mockStatic(NeoAdminMode.class);
        MockedStatic<DimensionDisplayUtility> display = mockStatic(DimensionDisplayUtility.class)) {
      context.when(OBContext::getOBContext).thenReturn(obContext);
      dalStatic.when(OBDal::getInstance).thenReturn(dal);
      display.when(() -> DimensionDisplayUtility.getAccountingDimensionConfiguration(client))
          .thenReturn(configuration);

      Set<String> inactive = AccountingDimensionActivation.inactiveElements(
          List.of("PJ", "CC"), "TABLE-1", List.of("SOO"));

      assertEquals(Set.of("CC"), inactive);
    }
  }
}
