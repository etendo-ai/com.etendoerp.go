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

package com.etendoerp.go.schemaforge.handlers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mockStatic;

import java.util.List;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;

import com.etendoerp.go.attributes.CustomFieldsAdminGate;
import com.etendoerp.go.attributes.CustomFieldsFlag;
import com.etendoerp.go.schemaforge.NeoContext;
import com.etendoerp.go.schemaforge.NeoResponse;

/**
 * The {@code enumOption} customization of the {@code attribute-definition} spec only gates on the
 * {@code custom-fields} flag: a refusal when off, the default handling and no read predicate when on.
 *
 * @covers com.etendoerp.go.schemaforge.handlers.AttributeEnumOptionHandler
 */
public class AttributeEnumOptionHandlerTest {

  private static final NeoResponse DISABLED = NeoResponse.error(403, "disabled");

  private final AttributeEnumOptionHandler handler = new AttributeEnumOptionHandler();
  private MockedStatic<CustomFieldsFlag> flag;
  private MockedStatic<CustomFieldsAdminGate> adminGate;

  @Before
  public void mockTheGate() {
    flag = mockStatic(CustomFieldsFlag.class);
    adminGate = mockStatic(CustomFieldsAdminGate.class); // unstubbed: every role passes
  }

  @After
  public void closeTheGate() {
    flag.close();
    adminGate.close();
  }

  private void flagOn() {
    flag.when(CustomFieldsFlag::refusalIfDisabled).thenReturn(null);
    flag.when(CustomFieldsFlag::readPredicatesIfDisabled).thenReturn(List.of());
  }

  private void flagOff() {
    flag.when(CustomFieldsFlag::refusalIfDisabled).thenReturn(DISABLED);
    flag.when(CustomFieldsFlag::readPredicatesIfDisabled).thenReturn(List.of("1 = 0"));
  }

  private static NeoContext get() {
    return NeoContext.builder().specName("attribute-definition").entityName("enumOption").httpMethod("GET").build();
  }

  @Test
  public void handleRefusesWithTheFlagRefusalWhenOff() {
    flagOff();

    assertSame(DISABLED, handler.handle(get()));
  }

  @Test
  public void handleContinuesToTheDefaultHandlingWhenOn() {
    flagOn();

    assertNull(handler.handle(get()));
  }

  /** ETP-6858: with the flag on, a write by a role that is not an administrator is refused. */
  @Test
  public void handleReturnsTheAdminGateRefusalWhenOn() {
    flagOn();
    NeoResponse notAdmin = NeoResponse.error(403, "admin only");
    NeoContext write = NeoContext.builder().specName("attribute-definition").entityName("enumOption")
        .httpMethod("POST").build();
    adminGate.when(() -> CustomFieldsAdminGate.refusalUnlessAdminWrite(write)).thenReturn(notAdmin);

    assertSame(notAdmin, handler.handle(write));
  }

  /** With the flag off a non-admin write gets feature_disabled, not access_denied: the flag check runs first. */
  @Test
  public void whenOffTheFlagRefusalWinsOverTheAdminGate() {
    flagOff();
    adminGate.when(() -> CustomFieldsAdminGate.refusalUnlessAdminWrite(any()))
        .thenReturn(NeoResponse.error(403, "admin only"));
    NeoContext write = NeoContext.builder().specName("attribute-definition").entityName("enumOption")
        .httpMethod("POST").build();

    assertSame(DISABLED, handler.handle(write));
  }

  @Test
  public void handleRefusesEvenWithoutAContextWhenOff() {
    flagOff();

    assertNotNull(handler.handle(null));
  }

  @Test
  public void readPredicatesMatchNoRowWhenOff() {
    flagOff();

    assertEquals(List.of("1 = 0"), handler.readPredicates(get()));
  }

  @Test
  public void readPredicatesAreEmptyWhenOn() {
    flagOn();

    assertTrue(handler.readPredicates(get()).isEmpty());
  }
}
