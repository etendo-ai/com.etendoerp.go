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
import java.util.Date;

import org.junit.Test;

/**
 * The pure rules of configurable attributes (ETP-5977): supported types, typed-value validation and the strict
 * check of the request text of a date or a number. Each refusal is a {@code neo_hints} message key.
 *
 * @covers com.etendoerp.go.attributes.ConfigurableAttributeRules
 */
public class ConfigurableAttributeRulesTest {

  private static final String MISMATCH = ConfigurableAttributeRules.MSG_VALUE_TYPE_MISMATCH;
  private static final String EMPTY = ConfigurableAttributeRules.MSG_VALUE_EMPTY;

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

  // --- the code of a definition (ETP-6584) ------------------------------------------------------------

  @Test
  public void aCodeOfOneToSixtyLettersDigitsOrUnderscoresIsAccepted() {
    for (String code : new String[] { "a", "Z", "7", "_", "CF_Colour_01", repeat('x', 60) }) {
      assertNull(code, ConfigurableAttributeRules.checkDefinitionCode(code));
    }
  }

  @Test
  public void aCodeOutsideThePatternIsRefused() {
    for (String code : new String[] { null, "", repeat('x', 61), "with space", "dash-ed", "dot.ted", "año",
        "colour\n", "\ncolour", "custom_fields.code" }) {
      assertEquals(String.valueOf(code), ConfigurableAttributeRules.MSG_CODE_INVALID,
          ConfigurableAttributeRules.checkDefinitionCode(code));
    }
  }

  private static String repeat(char c, int times) {
    return String.valueOf(c).repeat(times);
  }

  @Test
  public void aTextDefinitionNeedsExactlyATextValue() {
    assertNull(ConfigurableAttributeRules.checkValueColumns("T", "red", null));
    assertEquals(MISMATCH, ConfigurableAttributeRules.checkValueColumns("T", null, BigDecimal.ONE));
  }

  @Test
  public void aNumberDefinitionNeedsExactlyANumberValue() {
    assertNull(ConfigurableAttributeRules.checkValueColumns("N", null, new BigDecimal("12.5")));
    assertNull(ConfigurableAttributeRules.checkValueColumns("N", null, BigDecimal.ZERO));
    assertEquals(MISMATCH, ConfigurableAttributeRules.checkValueColumns("N", "x", null));
  }

  @Test
  public void aDateDefinitionNeedsExactlyADateValue() {
    assertNull(ConfigurableAttributeRules.checkValueColumns("D", null, null, new Date()));
    assertEquals(MISMATCH, ConfigurableAttributeRules.checkValueColumns("D", "x", null, null));
  }

  @Test
  public void anEnumDefinitionNeedsATextValue() {
    assertNull(ConfigurableAttributeRules.checkValueColumns("L", "OPT", null));
    assertEquals(MISMATCH, ConfigurableAttributeRules.checkValueColumns("L", null, BigDecimal.ONE));
  }

  /** Clearing a value by sending nothing, an empty or a blank text is refused: the value row is deleted instead. */
  @Test
  public void anEmptyValueIsRefusedWhateverTheType() {
    for (String type : new String[] { "T", "N", "D", "L" }) {
      assertEquals(type, EMPTY, ConfigurableAttributeRules.checkValueColumns(type, null, null, null));
    }
    assertEquals(EMPTY, ConfigurableAttributeRules.checkValueColumns("T", "", null));
    assertEquals(EMPTY, ConfigurableAttributeRules.checkValueColumns("T", "   ", null));
  }

  @Test
  public void bothValueColumnsSetIsRefusedWhateverTheType() {
    assertEquals(ConfigurableAttributeRules.MSG_ONE_VALUE_COLUMN,
        ConfigurableAttributeRules.checkValueColumns("T", "x", BigDecimal.ONE));
    assertEquals(ConfigurableAttributeRules.MSG_ONE_VALUE_COLUMN,
        ConfigurableAttributeRules.checkValueColumns("N", "x", BigDecimal.ONE));
  }

  @Test
  public void aValueForAReservedTypeIsRefusedAsAnUnsupportedType() {
    assertEquals(ConfigurableAttributeRules.MSG_UNSUPPORTED_TYPE,
        ConfigurableAttributeRules.checkValueColumns("R", "x", null));
    assertEquals(ConfigurableAttributeRules.MSG_UNSUPPORTED_TYPE, ConfigurableAttributeRules.checkDefinitionType("R"));
  }

  /** Core parses dates leniently (2026-13-45 became 2027-02-14): the request text is checked strictly first. */
  @Test
  public void anImpossibleOrMalformedDateIsRefusedBeforeCoreRollsItOver() {
    for (String bad : new String[] { "2026-13-45", "2026-02-30", "not-a-date", "", "01/03/2026", "2026-3-1" }) {
      assertEquals(bad, ConfigurableAttributeRules.MSG_INVALID_DATE,
          ConfigurableAttributeRules.checkValueInput(null, bad));
    }
    assertEquals(ConfigurableAttributeRules.MSG_INVALID_DATE, ConfigurableAttributeRules.checkValueInput(null, 20260301));
    assertNull(ConfigurableAttributeRules.checkValueInput(null, "2026-03-01"));
    assertNull(ConfigurableAttributeRules.checkValueInput(null, "2024-02-29"));
    assertNull(ConfigurableAttributeRules.checkValueInput(null, "2026-03-01T01:00:00Z"));
    assertNull(ConfigurableAttributeRules.checkValueInput(null, null));
  }

  @Test
  public void aNumberThatIsNotANumberIsRefused() {
    for (Object bad : new Object[] { "abc", "", "1,5", Boolean.TRUE }) {
      assertEquals(String.valueOf(bad), ConfigurableAttributeRules.MSG_INVALID_NUMBER,
          ConfigurableAttributeRules.checkValueInput(bad, null));
    }
    assertNull(ConfigurableAttributeRules.checkValueInput("42", null));
    assertNull(ConfigurableAttributeRules.checkValueInput(-0.000123456789, null));
    assertNull(ConfigurableAttributeRules.checkValueInput(7, null));
  }

  /** ETP-6747: the DAL refused a longer text with a raw 500; the rule counts as the DAL does. */
  @Test
  public void aTextLongerThanTheLimitIsRefusedAndOneOfTheLimitFits() {
    assertEquals(ConfigurableAttributeRules.MSG_VALUE_TOO_LONG,
        ConfigurableAttributeRules.checkTextLength("x".repeat(2001), 2000));
    assertNull(ConfigurableAttributeRules.checkTextLength("x".repeat(2000), 2000));
    assertNull(ConfigurableAttributeRules.checkTextLength("", 2000));
    assertNull(ConfigurableAttributeRules.checkTextLength(null, 2000));
    assertNull(ConfigurableAttributeRules.checkTextLength(123456, 3));
  }

  @Test
  public void theTextLimitIsTheFieldLengthOfTheModelColumn() {
    org.openbravo.base.model.Property property = org.mockito.Mockito.mock(org.openbravo.base.model.Property.class);
    org.mockito.Mockito.when(property.getFieldLength()).thenReturn(2000);
    org.openbravo.base.model.Entity entity = org.mockito.Mockito.mock(org.openbravo.base.model.Entity.class);
    org.mockito.Mockito.when(entity.getProperty("textValue")).thenReturn(property);
    org.openbravo.base.model.ModelProvider provider = org.mockito.Mockito.mock(
        org.openbravo.base.model.ModelProvider.class);
    org.mockito.Mockito.when(provider.getEntity("ETGO_Attr_Record_Value")).thenReturn(entity);
    try (org.mockito.MockedStatic<org.openbravo.base.model.ModelProvider> model = org.mockito.Mockito.mockStatic(
        org.openbravo.base.model.ModelProvider.class)) {
      model.when(org.openbravo.base.model.ModelProvider::getInstance).thenReturn(provider);

      assertEquals(2000, ConfigurableAttributeRules.textValueMaxLength());
    }
  }
}
