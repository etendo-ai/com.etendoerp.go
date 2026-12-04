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
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.math.BigDecimal;

import org.junit.Test;

/**
 * The pure rules of configurable attributes (ETP-5977): supported types and typed-value validation.
 *
 * @covers com.etendoerp.go.attributes.ConfigurableAttributeRules
 */
public class ConfigurableAttributeRulesTest {

  @Test
  public void textNumberDateAndEnumAreTheSupportedTypes() {
    for (String type : new String[] { "T", "N", "D", "L" }) {
      assertTrue(type, ConfigurableAttributeRules.isSupportedType(type));
      assertNull(type, ConfigurableAttributeRules.checkDefinitionType(type));
    }
  }

  @Test
  public void reservedAndUnknownTypesAreRefused() {
    for (String type : new String[] { "R", "X", "", null }) {
      assertFalse(String.valueOf(type), ConfigurableAttributeRules.isSupportedType(type));
      assertNotNull(ConfigurableAttributeRules.checkDefinitionType(type));
    }
  }

  @Test
  public void aTextDefinitionNeedsExactlyATextValue() {
    assertNull(ConfigurableAttributeRules.checkValueColumns("T", "red", null));
    assertTrue(ConfigurableAttributeRules.checkValueColumns("T", null, BigDecimal.ONE).contains("text value"));
    assertTrue(ConfigurableAttributeRules.checkValueColumns("T", null, null).contains("text value"));
  }

  @Test
  public void aNumberDefinitionNeedsExactlyANumberValue() {
    assertNull(ConfigurableAttributeRules.checkValueColumns("N", null, new BigDecimal("12.5")));
    assertNull(ConfigurableAttributeRules.checkValueColumns("N", null, BigDecimal.ZERO));
    assertTrue(ConfigurableAttributeRules.checkValueColumns("N", "x", null).contains("number value"));
    assertTrue(ConfigurableAttributeRules.checkValueColumns("N", null, null).contains("number value"));
  }

  @Test
  public void aDateDefinitionNeedsExactlyADateValue() {
    assertNull(ConfigurableAttributeRules.checkValueColumns("D", null, null, new java.util.Date()));
    assertTrue(ConfigurableAttributeRules.checkValueColumns("D", null, null, null).contains("date value"));
    assertTrue(ConfigurableAttributeRules.checkValueColumns("D", "x", null, null).contains("date value"));
  }

  @Test
  public void anEnumDefinitionNeedsATextValue() {
    assertNull(ConfigurableAttributeRules.checkValueColumns("L", "OPT", null));
    assertTrue(ConfigurableAttributeRules.checkValueColumns("L", null, BigDecimal.ONE).contains("text value"));
  }

  @Test
  public void bothValueColumnsSetIsRefusedWhateverTheType() {
    assertEquals("Only one typed value column may be set",
        ConfigurableAttributeRules.checkValueColumns("T", "x", BigDecimal.ONE));
    assertEquals("Only one typed value column may be set",
        ConfigurableAttributeRules.checkValueColumns("N", "x", BigDecimal.ONE));
  }

  @Test
  public void aValueForAReservedTypeIsRefusedAsAnUnsupportedType() {
    assertTrue(ConfigurableAttributeRules.checkValueColumns("R", "x", null).contains("not supported"));
  }
}
