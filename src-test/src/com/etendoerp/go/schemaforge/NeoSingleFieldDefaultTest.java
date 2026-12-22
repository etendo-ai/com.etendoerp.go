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

package com.etendoerp.go.schemaforge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.openbravo.base.model.Entity;
import org.openbravo.base.secureApp.VariablesSecureApp;
import org.openbravo.dal.core.OBContext;
import org.openbravo.model.ad.datamodel.Column;

import com.etendoerp.go.schemaforge.data.SFEntity;
import com.etendoerp.go.schemaforge.data.SFField;

/**
 * The default of ONE field resolved by the same chain as the {@code /defaults} endpoint (ETP-6360):
 * the field's own default expression first, then the endpoint's combo fallback, with the field and
 * parent handed over as the endpoint hands them.
 *
 * @covers com.etendoerp.go.schemaforge.NeoSingleFieldDefault
 */
class NeoSingleFieldDefaultTest {

  private static final String PROPERTY = "paymentTerms";

  private static final class Fixture {
    final SFEntity sfEntity = mock(SFEntity.class);
    final SFField sfField = mock(SFField.class);
    final Column column = mock(Column.class);
    final Entity dalEntity = mock(Entity.class);
    final NeoContext ctx;

    Fixture() {
      when(column.getDBColumnName()).thenReturn("C_PaymentTerm_ID");
      when(sfField.getADColumn()).thenReturn(column);
      when(sfField.getDefaultValue()).thenReturn("@SOME@");
      ctx = NeoContext.builder().sfEntity(sfEntity).obContext(mock(OBContext.class)).build();
    }
  }

  /** Runs the resolution with the endpoint's steps stubbed; {@code fallback} fills the result. */
  private Object resolve(Fixture f, Object columnDefault, Object fallbackValue)
      throws Exception {
    try (MockedStatic<OBContext> context = mockStatic(OBContext.class);
        MockedStatic<NeoDefaultsCascadeHelper> cascade = mockStatic(NeoDefaultsCascadeHelper.class);
        MockedStatic<NeoDefaultsService> defaults = mockStatic(NeoDefaultsService.class)) {
      cascade.when(() -> NeoDefaultsCascadeHelper.resolveDalEntity(f.sfEntity))
          .thenReturn(f.dalEntity);
      cascade.when(() -> NeoDefaultsCascadeHelper.resolvePropertyName(f.dalEntity,
          "C_PaymentTerm_ID")).thenReturn(PROPERTY);
      defaults.when(() -> NeoDefaultsService.buildVariablesSecureApp(any(), any()))
          .thenReturn(mock(VariablesSecureApp.class));
      defaults.when(() -> NeoDefaultsService.resolveWindowId(f.sfEntity)).thenReturn("W1");
      defaults.when(() -> NeoDefaultsService.resolveFieldDefault(any()))
          .thenReturn(columnDefault);
      defaults.when(() -> NeoDefaultsService.applyDefaultWithComboFallback(any(), eq(f.sfField),
          any(), any(), eq(PROPERTY), eq(f.dalEntity))).thenAnswer(inv -> {
            Object resolved = inv.getArgument(2);
            Object value = resolved != null ? resolved : fallbackValue;
            if (value != null) {
              ((JSONObject) inv.getArgument(3)).put(PROPERTY, value);
            }
            return null;
          });
      Object result = NeoSingleFieldDefault.resolve(f.ctx, f.sfField, "PARENT");
      defaults.verify(() -> NeoDefaultsService.resolveFieldDefault(any()));
      return result;
    }
  }

  @Test
  void answersTheValueTheEndpointsChainEndsWith() throws Exception {
    Fixture f = new Fixture();
    assertEquals("FIRST-OPTION", resolve(f, null, "FIRST-OPTION"));
  }

  @Test
  void aColumnDefaultWinsOverTheFallback() throws Exception {
    Fixture f = new Fixture();
    assertEquals("CONFIGURED", resolve(f, "CONFIGURED", "FIRST-OPTION"));
  }

  @Test
  void answersNothingWhenTheEndpointWouldLeaveTheFieldEmpty() throws Exception {
    Fixture f = new Fixture();
    assertNull(resolve(f, null, null));
  }

  /** Like {@link #resolve} but through {@code resolveAccepted}, with the combo options scripted. */
  private Object resolveAccepted(Fixture f, Object endpointValue, java.util.List<String> options,
      java.util.function.Predicate<String> accept, java.util.List<Integer> scans) throws Exception {
    try (MockedStatic<OBContext> context = mockStatic(OBContext.class);
        MockedStatic<NeoDefaultsCascadeHelper> cascade = mockStatic(NeoDefaultsCascadeHelper.class);
        MockedStatic<NeoDefaultsService> defaults = mockStatic(NeoDefaultsService.class);
        MockedStatic<NeoSingleFieldDefault> self = mockStatic(NeoSingleFieldDefault.class,
            org.mockito.Mockito.CALLS_REAL_METHODS)) {
      cascade.when(() -> NeoDefaultsCascadeHelper.resolveDalEntity(f.sfEntity))
          .thenReturn(f.dalEntity);
      cascade.when(() -> NeoDefaultsCascadeHelper.resolvePropertyName(f.dalEntity,
          "C_PaymentTerm_ID")).thenReturn(PROPERTY);
      defaults.when(() -> NeoDefaultsService.buildVariablesSecureApp(any(), any()))
          .thenReturn(mock(VariablesSecureApp.class));
      defaults.when(() -> NeoDefaultsService.resolveWindowId(f.sfEntity)).thenReturn("W1");
      defaults.when(() -> NeoDefaultsService.resolveFieldDefault(any())).thenReturn(endpointValue);
      defaults.when(() -> NeoDefaultsService.applyDefaultWithComboFallback(any(), eq(f.sfField),
          any(), any(), eq(PROPERTY), eq(f.dalEntity))).thenAnswer(inv -> {
            Object resolved = inv.getArgument(2);
            if (resolved != null) {
              ((JSONObject) inv.getArgument(3)).put(PROPERTY, resolved);
            }
            return null;
          });
      self.when(() -> NeoSingleFieldDefault.comboOptionIds(any(), any(), any(), anyInt()))
          .thenAnswer(inv -> {
            scans.add(inv.getArgument(3));
            return options;
          });
      return NeoSingleFieldDefault.resolveAccepted(f.ctx, f.sfField, "PARENT", accept, 200);
    }
  }

  @Test
  void anAcceptedEndpointValueIsKeptWithoutScanningTheOptions() throws Exception {
    java.util.List<Integer> scans = new java.util.ArrayList<>();

    assertEquals("ENDPOINT", resolveAccepted(new Fixture(), "ENDPOINT", java.util.List.of("A"),
        id -> true, scans));
    assertEquals(0, scans.size());
  }

  @Test
  void anUnacceptedFirstOptionDoesNotHideTheAcceptedOnesAfterIt() throws Exception {
    java.util.List<Integer> scans = new java.util.ArrayList<>();

    Object value = resolveAccepted(new Fixture(), "BAD", java.util.List.of("BAD", "ALSO-BAD", "GOOD",
        "LATER"), id -> id.startsWith("GOOD") || id.equals("LATER"), scans);

    assertEquals("GOOD", value);
    assertEquals(java.util.List.of(200), scans, "the scan size is the caller's");
  }

  @Test
  void anEmptyEndpointValueFallsBackToTheFirstAcceptedOption() throws Exception {
    assertEquals("B", resolveAccepted(new Fixture(), null, java.util.List.of("A", "B"),
        id -> id.equals("B"), new java.util.ArrayList<>()));
  }

  @Test
  void whenNothingIsAcceptedTheAnswerIsNull() throws Exception {
    assertNull(resolveAccepted(new Fixture(), "X", java.util.List.of("A", "B"), id -> false,
        new java.util.ArrayList<>()));
    assertNull(resolveAccepted(new Fixture(), null, java.util.List.of(), id -> true,
        new java.util.ArrayList<>()));
  }
}
