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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.util.List;

import org.codehaus.jettison.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.openbravo.dal.service.OBDal;

import com.etendoerp.go.attributes.AttributeRecordValues;
import com.etendoerp.go.attributes.ConfigurableAttributeRules;
import com.etendoerp.go.attributes.CustomFieldTargets;
import com.etendoerp.go.attributes.CustomFieldsFlag;
import com.etendoerp.go.schemaforge.NeoContext;
import com.etendoerp.go.schemaforge.NeoMessageText;
import com.etendoerp.go.schemaforge.NeoResponse;
import com.etendoerp.go.schemaforge.data.ETGOAttrDef;

/**
 * The {@code attributeValue} customization of the {@code attribute-definition} spec: the flag gate and the
 * record-outside-window check of a create or update, in both flag states.
 *
 * @covers com.etendoerp.go.schemaforge.handlers.AttributeValueHandler
 */
public class AttributeValueHandlerTest {

  private static final String DEFINITION = "DDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDD";
  private static final String RECORD = "RRRRRRRRRRRRRRRRRRRRRRRRRRRRRRRR";
  private static final NeoResponse DISABLED = NeoResponse.error(403, "disabled");
  private static final NeoResponse OUTSIDE = NeoResponse.error(422, "outside");

  private final AttributeValueHandler handler = new AttributeValueHandler();
  private MockedStatic<CustomFieldsFlag> flag;
  private MockedStatic<CustomFieldTargets> targets;

  @Before
  public void mockTheCollaborators() {
    flag = mockStatic(CustomFieldsFlag.class);
    targets = mockStatic(CustomFieldTargets.class);
  }

  @After
  public void close() {
    flag.close();
    targets.close();
  }

  private void flagOn() {
    flag.when(CustomFieldsFlag::refusalIfDisabled).thenReturn(null);
    flag.when(CustomFieldsFlag::readPredicatesIfDisabled).thenReturn(List.of());
  }

  private void flagOff() {
    flag.when(CustomFieldsFlag::refusalIfDisabled).thenReturn(DISABLED);
    flag.when(CustomFieldsFlag::readPredicatesIfDisabled).thenReturn(List.of("1 = 0"));
  }

  private void recordIsOutsideTheWindow() {
    targets.when(() -> CustomFieldTargets.refusalIfRecordOutsideWindow(DEFINITION, RECORD)).thenReturn(OUTSIDE);
  }

  private static NeoContext request(String method, JSONObject body) {
    return NeoContext.builder().specName("attribute-definition").entityName("attributeValue").httpMethod(method)
        .requestBody(body).build();
  }

  private static JSONObject body(Object definition, Object recordId) throws Exception {
    JSONObject body = new JSONObject();
    body.put("attributeDefinition", definition);
    body.put("recordId", recordId);
    return body;
  }

  @Test
  public void whenOffEveryRequestIsRefusedWithoutTouchingTheWindowCheck() throws Exception {
    flagOff();

    assertSame(DISABLED, handler.handle(request("POST", body(DEFINITION, RECORD))));
    assertSame(DISABLED, handler.handle(request("GET", null)));
    assertSame(DISABLED, handler.handle(null));
    targets.verifyNoInteractions();
  }

  @Test
  public void aCreateForARecordOutsideTheDefinitionWindowIsRefused() throws Exception {
    flagOn();
    recordIsOutsideTheWindow();

    assertSame(OUTSIDE, handler.handle(request("POST", body(DEFINITION, RECORD))));
  }

  @Test
  public void anUpdateForARecordOutsideTheDefinitionWindowIsRefused() throws Exception {
    flagOn();
    recordIsOutsideTheWindow();

    assertSame(OUTSIDE, handler.handle(request("PUT", body(DEFINITION, RECORD))));
  }

  @Test
  public void aCreateForARecordInsideTheWindowProceeds() throws Exception {
    flagOn();
    targets.when(() -> CustomFieldTargets.refusalIfRecordOutsideWindow(DEFINITION, RECORD)).thenReturn(null);

    assertNull(handler.handle(request("POST", body(DEFINITION, RECORD))));
  }

  @Test
  public void aDefinitionGivenAsAnObjectIsReadByItsId() throws Exception {
    flagOn();
    recordIsOutsideTheWindow();

    assertSame(OUTSIDE,
        handler.handle(request("POST", body(new JSONObject().put("id", DEFINITION), RECORD))));
  }

  @Test
  public void aMissingOrNullIdReachesTheCheckAsNull() throws Exception {
    flagOn();
    targets.when(() -> CustomFieldTargets.refusalIfRecordOutsideWindow(null, null)).thenReturn(null);
    JSONObject nulls = body(JSONObject.NULL, JSONObject.NULL);

    assertNull(handler.handle(request("POST", nulls)));
    assertNull(handler.handle(request("POST", new JSONObject())));
    targets.verify(() -> CustomFieldTargets.refusalIfRecordOutsideWindow(null, null),
        org.mockito.Mockito.times(2));
  }

  /** Core parses a date leniently (2026-13-45 was stored as 2027-02-14): the request text is refused first. */
  @Test
  public void anImpossibleDateOrANonNumericNumberIsRefusedBeforeTheWindowCheck() throws Exception {
    flagOn();
    try (MockedStatic<NeoMessageText> messages = mockStatic(NeoMessageText.class)) {
      messages.when(() -> NeoMessageText.text(org.mockito.ArgumentMatchers.anyString()))
          .thenAnswer(invocation -> invocation.getArgument(0));

      NeoResponse date = handler.handle(request("PUT", body(DEFINITION, RECORD).put("dateValue", "2026-13-45")));
      assertEquals(422, date.getHttpStatus());
      JSONObject error = date.getBody().getJSONObject("error");
      assertEquals("invalid_value", error.getString("code"));
      assertEquals(ConfigurableAttributeRules.MSG_INVALID_DATE, error.getJSONArray("messageKeys").getString(0));

      NeoResponse number = handler.handle(request("POST", body(DEFINITION, RECORD).put("numberValue", "abc")));
      assertEquals(ConfigurableAttributeRules.MSG_INVALID_NUMBER,
          number.getBody().getJSONObject("error").getJSONArray("messageKeys").getString(0));
    }
    targets.verifyNoInteractions();
  }

  /**
   * ETP-6747: a textValue longer than the column reached the DAL, whose length check answered a raw 500. It is
   * refused first, as invalid_value naming the definition and pointing at textValue, before the window check.
   */
  @Test
  public void aTextLongerThanTheValueColumnIsRefusedBeforeTheWindowCheckNamingTheField() throws Exception {
    flagOn();
    ETGOAttrDef definition = mock(ETGOAttrDef.class);
    when(definition.getName()).thenReturn("Customer note");
    OBDal dal = mock(OBDal.class);
    when(dal.get(ETGOAttrDef.class, DEFINITION)).thenReturn(definition);
    try (MockedStatic<ConfigurableAttributeRules> rules = mockStatic(ConfigurableAttributeRules.class,
            CALLS_REAL_METHODS);
        MockedStatic<OBDal> dalStatic = mockStatic(OBDal.class);
        MockedStatic<NeoMessageText> messages = mockStatic(NeoMessageText.class)) {
      rules.when(ConfigurableAttributeRules::textValueMaxLength).thenReturn(2000);
      dalStatic.when(OBDal::getInstance).thenReturn(dal);
      messages.when(() -> NeoMessageText.text(org.mockito.ArgumentMatchers.anyString(),
          org.mockito.ArgumentMatchers.any(Object[].class))).thenAnswer(invocation -> invocation.getArgument(0));

      NeoResponse response = handler.handle(
          request("POST", body(DEFINITION, RECORD).put("textValue", "x".repeat(2001))));

      assertEquals(422, response.getHttpStatus());
      JSONObject error = response.getBody().getJSONObject("error");
      assertEquals("invalid_value", error.getString("code"));
      assertEquals("textValue", error.getString("field"));
      assertEquals(ConfigurableAttributeRules.MSG_VALUE_TOO_LONG, error.getJSONArray("messageKeys").getString(0));
      messages.verify(() -> NeoMessageText.text(ConfigurableAttributeRules.MSG_VALUE_TOO_LONG,
          new Object[] { "Customer note", 2000 }));
    }
    targets.verifyNoInteractions();
  }

  @Test
  public void aTextOfExactlyTheColumnLengthReachesTheWindowCheck() throws Exception {
    flagOn();
    targets.when(() -> CustomFieldTargets.refusalIfRecordOutsideWindow(DEFINITION, RECORD)).thenReturn(null);
    try (MockedStatic<ConfigurableAttributeRules> rules = mockStatic(ConfigurableAttributeRules.class,
        CALLS_REAL_METHODS)) {
      rules.when(ConfigurableAttributeRules::textValueMaxLength).thenReturn(2000);

      assertNull(handler.handle(request("PUT", body(DEFINITION, RECORD).put("textValue", "x".repeat(2000)))));
    }
  }

  @Test
  public void aBodyWithoutATextNeverReadsTheColumnLength() throws Exception {
    flagOn();
    targets.when(() -> CustomFieldTargets.refusalIfRecordOutsideWindow(DEFINITION, RECORD)).thenReturn(null);
    try (MockedStatic<ConfigurableAttributeRules> rules = mockStatic(ConfigurableAttributeRules.class,
        CALLS_REAL_METHODS)) {
      assertNull(handler.handle(request("POST", body(DEFINITION, RECORD).put("numberValue", 5))));
      rules.verify(ConfigurableAttributeRules::textValueMaxLength, org.mockito.Mockito.never());
    }
  }

  @Test
  public void readsAndDeletesAreNeverWindowChecked() throws Exception {
    flagOn();

    assertNull(handler.handle(request("GET", body(DEFINITION, RECORD))));
    assertNull(handler.handle(request("DELETE", body(DEFINITION, RECORD))));
    assertNull(handler.handle(request("POST", null)));
    assertNull(handler.handle(null));
    targets.verifyNoInteractions();
  }

  @Test
  public void readPredicatesFollowTheFlag() {
    flagOff();
    assertEquals(List.of("1 = 0"), handler.readPredicates(request("GET", null)));

    flagOn();
    assertTrue(handler.readPredicates(request("GET", null)).isEmpty());
  }

  // --- a record write: {"attrSpec", "recordId", "values"} -----------------------------------------

  private static final NeoResponse WRITTEN = NeoResponse.ok(new JSONObject());

  private static JSONObject recordWrite() throws Exception {
    return new JSONObject().put("attrSpec", "sales-order").put("recordId", RECORD).put("values",
        new JSONObject().put(DEFINITION, "red"));
  }

  @Test
  public void aPostWithValuesIsARecordWriteAndNeverReachesTheSingleValueChecks() throws Exception {
    flagOn();
    JSONObject body = recordWrite();
    try (MockedStatic<AttributeRecordValues> values = mockStatic(AttributeRecordValues.class, CALLS_REAL_METHODS)) {
      values.when(() -> AttributeRecordValues.write(org.mockito.ArgumentMatchers.any(JSONObject.class)))
          .thenReturn(WRITTEN);

      assertSame(WRITTEN, handler.handle(request("POST", body)));
    }
    targets.verifyNoInteractions();
  }

  @Test
  public void theSameBodyOnAnotherMethodIsAnInvalidRequest() throws Exception {
    flagOn();
    try (MockedStatic<AttributeRecordValues> values = mockStatic(AttributeRecordValues.class, CALLS_REAL_METHODS);
        MockedStatic<NeoMessageText> messages = mockStatic(NeoMessageText.class)) {
      messages.when(() -> NeoMessageText.text(org.mockito.ArgumentMatchers.anyString()))
          .thenAnswer(invocation -> invocation.getArgument(0));
      for (String method : new String[] { "PUT", "PATCH" }) {
        NeoResponse response = handler.handle(request(method, recordWrite()));

        assertEquals(400, response.getHttpStatus());
        assertEquals("custom_fields_invalid_request", response.getBody().getJSONObject("error").getString("code"));
      }
      values.verify(() -> AttributeRecordValues.write(org.mockito.ArgumentMatchers.any()),
          org.mockito.Mockito.never());
    }
  }

  @Test
  public void aRecordWriteWhileTheFlagIsOffIsRefusedBeforeAnythingIsRead() throws Exception {
    flagOff();
    try (MockedStatic<AttributeRecordValues> values = mockStatic(AttributeRecordValues.class, CALLS_REAL_METHODS)) {
      assertSame(DISABLED, handler.handle(request("POST", recordWrite())));

      values.verify(() -> AttributeRecordValues.write(org.mockito.ArgumentMatchers.any()),
          org.mockito.Mockito.never());
    }
  }

  @Test
  public void aBodyWithoutValuesIsStillTheSingleValueWrite() throws Exception {
    flagOn();
    targets.when(() -> CustomFieldTargets.refusalIfRecordOutsideWindow(DEFINITION, RECORD)).thenReturn(null);

    assertNull(handler.handle(request("POST", body(DEFINITION, RECORD))));
  }
}
