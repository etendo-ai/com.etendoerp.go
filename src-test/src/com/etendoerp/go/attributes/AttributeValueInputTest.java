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
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import org.codehaus.jettison.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.openbravo.base.model.Entity;
import org.openbravo.base.model.ModelProvider;
import org.openbravo.base.model.Property;

import com.etendoerp.go.schemaforge.data.ETGOAttrRecordValue;

/**
 * The typed value a record write stores for each custom field type, and the refusal (code and message key) for an input
 * the type cannot hold.
 *
 * @covers com.etendoerp.go.attributes.AttributeValueInput
 */
public class AttributeValueInputTest {

  private static final String FIELD = "Customer note";
  /** The text column length the model reports: small, so a value over it proves the limit is read from the model. */
  private static final int TEXT_COLUMN_LENGTH = 5;

  private MockedStatic<ModelProvider> modelProvider;

  @Before
  public void textColumnOfTheModel() {
    Property property = mock(Property.class);
    when(property.getFieldLength()).thenReturn(TEXT_COLUMN_LENGTH);
    Entity entity = mock(Entity.class);
    when(entity.getProperty(ETGOAttrRecordValue.PROPERTY_TEXTVALUE)).thenReturn(property);
    ModelProvider provider = mock(ModelProvider.class);
    when(provider.getEntity(ETGOAttrRecordValue.ENTITY_NAME)).thenReturn(entity);
    modelProvider = mockStatic(ModelProvider.class);
    modelProvider.when(ModelProvider::getInstance).thenReturn(provider);
  }

  @After
  public void release() {
    modelProvider.close();
  }

  private static void assertRefusal(String code, String key, Object result) {
    assertTrue("expected a refusal but got " + result, result instanceof AttributeValueInput.Refusal);
    AttributeValueInput.Refusal refusal = (AttributeValueInput.Refusal) result;
    assertEquals(code, refusal.code());
    assertEquals(key, refusal.messageKey());
  }

  @Test
  public void textAndListKeepTheirString() {
    assertEquals("red", AttributeValueInput.typed("T", "red", FIELD));
    assertEquals("OPT_A", AttributeValueInput.typed("L", "OPT_A", FIELD));
  }

  @Test
  public void blankTextIsRefusedAsEmpty() {
    assertRefusal("business_rule", ConfigurableAttributeRules.MSG_VALUE_EMPTY,
        AttributeValueInput.typed("T", " ", FIELD));
    assertRefusal("business_rule", ConfigurableAttributeRules.MSG_VALUE_EMPTY,
        AttributeValueInput.typed("L", "", FIELD));
  }

  @Test
  public void aNonStringForTextOrListIsATypeMismatch() {
    assertRefusal("business_rule", ConfigurableAttributeRules.MSG_VALUE_TYPE_MISMATCH,
        AttributeValueInput.typed("T", 5, FIELD));
    assertRefusal("business_rule", ConfigurableAttributeRules.MSG_VALUE_TYPE_MISMATCH,
        AttributeValueInput.typed("L", Boolean.TRUE, FIELD));
    assertRefusal("business_rule", ConfigurableAttributeRules.MSG_VALUE_TYPE_MISMATCH,
        AttributeValueInput.typed("T", new JSONObject(), FIELD));
  }

  @Test
  public void aNumberIsABigDecimalWhetherSentAsANumberOrAString() {
    assertEquals(new BigDecimal("12.5"), AttributeValueInput.typed("N", 12.5d, FIELD));
    assertEquals(new BigDecimal("7"), AttributeValueInput.typed("N", 7, FIELD));
    assertEquals(new BigDecimal("3.10"), AttributeValueInput.typed("N", " 3.10 ", FIELD));
    BigDecimal same = new BigDecimal("1.234");
    assertEquals(same, AttributeValueInput.typed("N", same, FIELD));
  }

  @Test
  public void aMalformedNumberIsInvalidValue() {
    assertRefusal("invalid_value", ConfigurableAttributeRules.MSG_INVALID_NUMBER,
        AttributeValueInput.typed("N", "abc", FIELD));
    assertRefusal("invalid_value", ConfigurableAttributeRules.MSG_INVALID_NUMBER,
        AttributeValueInput.typed("N", Boolean.TRUE, FIELD));
  }

  @Test
  public void aDateKeepsTheDayAndDropsATimePart() {
    assertEquals(LocalDate.of(2026, 12, 4), AttributeValueInput.typed("D", "2026-12-04", FIELD));
    assertEquals(LocalDate.of(2026, 12, 4), AttributeValueInput.typed("D", "2026-12-04T23:59:59", FIELD));
  }

  @Test
  public void anImpossibleOrMalformedDateIsInvalidValue() {
    for (Object raw : new Object[] { "2026-13-45", "2026-02-30", "04/12/2026", "2026-12-04 10:00", 20261204 }) {
      assertRefusal("invalid_value", ConfigurableAttributeRules.MSG_INVALID_DATE,
          AttributeValueInput.typed("D", raw, FIELD));
    }
  }

  @Test
  public void anUnsupportedTypeIsARefusalNotAValue() {
    assertRefusal("business_rule", ConfigurableAttributeRules.MSG_UNSUPPORTED_TYPE,
        AttributeValueInput.typed("X", "anything", FIELD));
    assertRefusal("business_rule", ConfigurableAttributeRules.MSG_UNSUPPORTED_TYPE,
        AttributeValueInput.typed(null, "anything", FIELD));
  }

  /** ETP-6747: the DAL refused a longer text with a raw 500; the input answers a refusal that names the field. */
  @Test
  public void aTextOrListLongerThanTheModelColumnIsInvalidValueNamingTheFieldAndTheLimit() {
    for (String type : new String[] { "T", "L" }) {
      Object result = AttributeValueInput.typed(type, "123456", FIELD);

      assertRefusal("invalid_value", ConfigurableAttributeRules.MSG_VALUE_TOO_LONG, result);
      assertEquals(List.of(FIELD, TEXT_COLUMN_LENGTH), ((AttributeValueInput.Refusal) result).args());
    }
  }

  @Test
  public void aTextOfExactlyTheColumnLengthIsKept() {
    assertEquals("12345", AttributeValueInput.typed("T", "12345", FIELD));
    assertEquals("ABCDE", AttributeValueInput.typed("L", "ABCDE", FIELD));
  }

  @Test
  public void aRefusalWithoutPlaceholdersCarriesNoArguments() {
    Object result = AttributeValueInput.typed("N", "abc", FIELD);

    assertTrue(((AttributeValueInput.Refusal) result).args().isEmpty());
  }
}
