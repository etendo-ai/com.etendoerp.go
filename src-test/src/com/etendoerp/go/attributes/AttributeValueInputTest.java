
package com.etendoerp.go.attributes;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.math.BigDecimal;
import java.time.LocalDate;

import org.codehaus.jettison.json.JSONObject;
import org.junit.Test;

/**
 * The typed value a record write stores for each custom field type, and the refusal (code and message key) for an input
 * the type cannot hold.
 *
 * @covers com.etendoerp.go.attributes.AttributeValueInput
 */
public class AttributeValueInputTest {

  private static void assertRefusal(String code, String key, Object result) {
    assertTrue("expected a refusal but got " + result, result instanceof AttributeValueInput.Refusal);
    AttributeValueInput.Refusal refusal = (AttributeValueInput.Refusal) result;
    assertEquals(code, refusal.code());
    assertEquals(key, refusal.messageKey());
  }

  @Test
  public void textAndListKeepTheirString() {
    assertEquals("red", AttributeValueInput.typed("T", "red"));
    assertEquals("OPT_A", AttributeValueInput.typed("L", "OPT_A"));
  }

  @Test
  public void blankTextIsRefusedAsEmpty() {
    assertRefusal("business_rule", ConfigurableAttributeRules.MSG_VALUE_EMPTY, AttributeValueInput.typed("T", " "));
    assertRefusal("business_rule", ConfigurableAttributeRules.MSG_VALUE_EMPTY, AttributeValueInput.typed("L", ""));
  }

  @Test
  public void aNonStringForTextOrListIsATypeMismatch() {
    assertRefusal("business_rule", ConfigurableAttributeRules.MSG_VALUE_TYPE_MISMATCH,
        AttributeValueInput.typed("T", 5));
    assertRefusal("business_rule", ConfigurableAttributeRules.MSG_VALUE_TYPE_MISMATCH,
        AttributeValueInput.typed("L", Boolean.TRUE));
    assertRefusal("business_rule", ConfigurableAttributeRules.MSG_VALUE_TYPE_MISMATCH,
        AttributeValueInput.typed("T", new JSONObject()));
  }

  @Test
  public void aNumberIsABigDecimalWhetherSentAsANumberOrAString() {
    assertEquals(new BigDecimal("12.5"), AttributeValueInput.typed("N", 12.5d));
    assertEquals(new BigDecimal("7"), AttributeValueInput.typed("N", 7));
    assertEquals(new BigDecimal("3.10"), AttributeValueInput.typed("N", " 3.10 "));
    BigDecimal same = new BigDecimal("1.234");
    assertEquals(same, AttributeValueInput.typed("N", same));
  }

  @Test
  public void aMalformedNumberIsInvalidValue() {
    assertRefusal("invalid_value", ConfigurableAttributeRules.MSG_INVALID_NUMBER, AttributeValueInput.typed("N", "abc"));
    assertRefusal("invalid_value", ConfigurableAttributeRules.MSG_INVALID_NUMBER,
        AttributeValueInput.typed("N", Boolean.TRUE));
  }

  @Test
  public void aDateKeepsTheDayAndDropsATimePart() {
    assertEquals(LocalDate.of(2026, 12, 4), AttributeValueInput.typed("D", "2026-12-04"));
    assertEquals(LocalDate.of(2026, 12, 4), AttributeValueInput.typed("D", "2026-12-04T23:59:59"));
  }

  @Test
  public void anImpossibleOrMalformedDateIsInvalidValue() {
    for (Object raw : new Object[] { "2026-13-45", "2026-02-30", "04/12/2026", "2026-12-04 10:00", 20261204 }) {
      assertRefusal("invalid_value", ConfigurableAttributeRules.MSG_INVALID_DATE, AttributeValueInput.typed("D", raw));
    }
  }

  @Test
  public void anUnsupportedTypeIsARefusalNotAValue() {
    assertRefusal("business_rule", ConfigurableAttributeRules.MSG_UNSUPPORTED_TYPE,
        AttributeValueInput.typed("X", "anything"));
    assertRefusal("business_rule", ConfigurableAttributeRules.MSG_UNSUPPORTED_TYPE,
        AttributeValueInput.typed(null, "anything"));
  }
}
