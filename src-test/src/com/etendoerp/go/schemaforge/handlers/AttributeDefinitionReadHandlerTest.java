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
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.codehaus.jettison.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.openbravo.dal.service.OBDal;

import com.etendoerp.go.attributes.AttributeDefinitionValueCount;
import com.etendoerp.go.attributes.AttributeRecordValues;
import com.etendoerp.go.attributes.CustomFieldTargets;
import com.etendoerp.go.attributes.CustomFieldsAdminGate;
import com.etendoerp.go.attributes.CustomFieldsFlag;
import com.etendoerp.go.schemaforge.NeoContext;
import com.etendoerp.go.schemaforge.NeoEndpointType;
import com.etendoerp.go.schemaforge.NeoMessageText;
import com.etendoerp.go.schemaforge.NeoResponse;
import com.etendoerp.go.schemaforge.data.SFSpec;

/**
 * The {@code attributeDefinition} customization of the {@code attribute-definition} spec: the flag gate, the
 * window a definition may be written for (422) or listed by ({@code ?attrSpec=}, 400), and the read predicate that
 * scopes the list to one window, in both flag states.
 *
 * @covers com.etendoerp.go.schemaforge.handlers.AttributeDefinitionReadHandler
 */
public class AttributeDefinitionReadHandlerTest {

  private static final NeoResponse DISABLED = NeoResponse.error(403, "disabled");

  private final AttributeDefinitionReadHandler handler = new AttributeDefinitionReadHandler();
  private MockedStatic<CustomFieldsFlag> flag;
  private MockedStatic<CustomFieldsAdminGate> adminGate;
  private MockedStatic<CustomFieldTargets> targets;
  private MockedStatic<NeoMessageText> messages;
  private MockedStatic<OBDal> dalStatic;
  private OBDal dal;

  @Before
  public void mockTheCollaborators() {
    flag = mockStatic(CustomFieldsFlag.class);
    adminGate = mockStatic(CustomFieldsAdminGate.class); // unstubbed: every role passes
    targets = mockStatic(CustomFieldTargets.class, CALLS_REAL_METHODS);
    messages = mockStatic(NeoMessageText.class);
    messages.when(() -> NeoMessageText.text(any(String.class))).thenAnswer(i -> i.getArgument(0));
    dal = mock(OBDal.class);
    dalStatic = mockStatic(OBDal.class);
    dalStatic.when(OBDal::getInstance).thenReturn(dal);
  }

  @After
  public void close() {
    flag.close();
    adminGate.close();
    targets.close();
    messages.close();
    dalStatic.close();
  }

  private void flagOn() {
    flag.when(CustomFieldsFlag::refusalIfDisabled).thenReturn(null);
    flag.when(CustomFieldsFlag::readPredicatesIfDisabled).thenReturn(List.of());
  }

  private void flagOff() {
    flag.when(CustomFieldsFlag::refusalIfDisabled).thenReturn(DISABLED);
    flag.when(CustomFieldsFlag::readPredicatesIfDisabled).thenReturn(List.of("1 = 0"));
  }

  private static NeoContext request(String method, Map<String, String> params, JSONObject body) {
    return NeoContext.builder().specName("attribute-definition").entityName("attributeDefinition")
        .httpMethod(method).queryParams(params).requestBody(body).build();
  }

  private static Map<String, String> attrSpec(String name) {
    Map<String, String> params = new HashMap<>();
    params.put("attrSpec", name);
    return params;
  }

  private SFSpec specWithId(String id, String name) {
    SFSpec spec = mock(SFSpec.class);
    when(spec.getId()).thenReturn(id);
    when(spec.getName()).thenReturn(name);
    when(dal.get(SFSpec.class, id)).thenReturn(spec);
    return spec;
  }

  private static String errorCode(NeoResponse response) throws Exception {
    return response.getBody().getJSONObject("error").getString("code");
  }

  // --- handle() -------------------------------------------------------------------------------

  @Test
  public void whenOffEverythingIsRefusedBeforeAnythingElseIsRead() {
    flagOff();

    assertSame(DISABLED, handler.handle(request("GET", attrSpec("bank-statement"), null)));
    assertSame(DISABLED, handler.handle(null));
  }

  /** ETP-6858: a write by a role that is not an administrator is refused before any rule of the definition. */
  @Test
  public void whenOnTheAdminGateRefusalIsReturned() {
    flagOn();
    NeoResponse notAdmin = NeoResponse.error(403, "admin only");
    NeoContext write = request("POST", null, new JSONObject());
    adminGate.when(() -> CustomFieldsAdminGate.refusalUnlessAdminWrite(write)).thenReturn(notAdmin);

    assertSame(notAdmin, handler.handle(write));
  }

  @Test
  public void whenOffTheFlagRefusalWinsOverTheAdminGate() {
    flagOff();
    adminGate.when(() -> CustomFieldsAdminGate.refusalUnlessAdminWrite(any()))
        .thenReturn(NeoResponse.error(403, "admin only"));

    assertSame(DISABLED, handler.handle(request("POST", null, new JSONObject())));
  }

  @Test
  public void whenOnANullContextProceeds() {
    flagOn();

    assertNull(handler.handle(null));
  }

  @Test
  public void anAttrSpecThatIsNotAllowedIsRefusedWith400() throws Exception {
    flagOn();

    NeoResponse response = handler.handle(request("GET", attrSpec("bank-statement"), null));

    assertNotNull(response);
    assertEquals(400, response.getHttpStatus());
    assertEquals("custom_fields_window_not_allowed", errorCode(response));
  }

  /** The retired ?attrTable= was silently ignored and listed every definition (QA LOW). */
  @Test
  public void theRetiredAttrTableParameterIsRefusedWith400() throws Exception {
    flagOn();
    Map<String, String> params = new HashMap<>();
    params.put("attrTable", "259");

    NeoResponse response = handler.handle(request("GET", params, null));

    assertNotNull(response);
    assertEquals(400, response.getHttpStatus());
    assertEquals("custom_fields_orphan_parameter", errorCode(response));
    assertEquals("ETGO_CustomFieldsRetiredParameter",
        response.getBody().getJSONObject("error").getJSONArray("messageKeys").getString(0));
  }

  @Test
  public void anAllowedOrBlankAttrSpecProceeds() {
    flagOn();

    assertNull(handler.handle(request("GET", attrSpec("sales-order"), null)));
    assertNull(handler.handle(request("GET", attrSpec(" "), null)));
    assertNull(handler.handle(request("GET", null, null)));
  }

  @Test
  public void aWriteNamingANonAllowedWindowIsRefusedWith422() throws Exception {
    flagOn();
    specWithId("SPEC1", "bank-statement");

    NeoResponse response = handler.handle(request("POST", null, new JSONObject().put("spec", "SPEC1")));

    assertNotNull(response);
    assertEquals(422, response.getHttpStatus());
    assertEquals("custom_fields_window_not_allowed", errorCode(response));
  }

  @Test
  public void aWriteNamingAnAllowedWindowProceedsWhetherTheSpecIsAnIdOrAnObject() throws Exception {
    flagOn();
    specWithId("SPEC2", "purchase-order");

    assertNull(handler.handle(request("POST", null, new JSONObject().put("spec", "SPEC2"))));
    assertNull(handler.handle(request("PUT", null,
        new JSONObject().put("spec", new JSONObject().put("id", "SPEC2")))));
  }

  @Test
  public void aWriteNamingAnUnknownOrNullSpecIsRefusedWith422() throws Exception {
    flagOn();
    when(dal.get(SFSpec.class, "GHOST")).thenReturn(null);

    assertEquals(422, handler.handle(request("POST", null, new JSONObject().put("spec", "GHOST"))).getHttpStatus());
    assertEquals(422,
        handler.handle(request("POST", null, new JSONObject().put("spec", JSONObject.NULL))).getHttpStatus());
    assertEquals(422, handler.handle(request("PUT", null, new JSONObject().put("spec", ""))).getHttpStatus());
  }

  @Test
  public void aWriteWithoutASpecFieldAndAGetWithABodyProceed() throws Exception {
    flagOn();

    assertNull(handler.handle(request("PUT", null, new JSONObject().put("name", "x"))));
    assertNull(handler.handle(request("GET", null, new JSONObject().put("spec", "bank"))));
    assertNull(handler.handle(request("POST", null, null)));
  }

  // --- readPredicates() -----------------------------------------------------------------------

  @Test
  public void readPredicatesMatchNoRowWhenOffWhateverAttrSpecSays() {
    flagOff();

    assertEquals(List.of("1 = 0"), handler.readPredicates(request("GET", attrSpec("bank-statement"), null)));
  }

  @Test
  public void readPredicatesAreEmptyWithoutAnAttrSpec() {
    flagOn();

    assertTrue(handler.readPredicates(request("GET", null, null)).isEmpty());
    assertTrue(handler.readPredicates(request("GET", attrSpec(""), null)).isEmpty());
  }

  @Test
  /** Inactive definitions are listed too: the settings page must show and reactivate them (QA BUG-6). */
  public void readPredicatesScopeTheListToEveryDefinitionOfTheWindowActiveOrNot() {
    flagOn();
    SFSpec spec = mock(SFSpec.class);
    when(spec.getId()).thenReturn("SPEC3");
    targets.when(() -> CustomFieldTargets.spec("sales-order")).thenReturn(spec);

    List<String> predicates = handler.readPredicates(request("GET", attrSpec("sales-order"), null));

    assertEquals(List.of("e.spec.id = 'SPEC3'"), predicates);
  }

  @Test
  public void theSpecIdIsEscapedBeforeItIsSplicedIntoTheHql() {
    flagOn();
    SFSpec spec = mock(SFSpec.class);
    when(spec.getId()).thenReturn("A'B");
    targets.when(() -> CustomFieldTargets.spec("sales-order")).thenReturn(spec);

    assertEquals("e.spec.id = 'A''B'",
        handler.readPredicates(request("GET", attrSpec("sales-order"), null)).get(0));
  }

  @Test
  public void aNonAllowedAttrSpecIsAnIllegalArgumentInReadPredicates() {
    flagOn();

    try {
      handler.readPredicates(request("GET", attrSpec("bank-statement"), null));
      fail("expected an IllegalArgumentException");
    } catch (IllegalArgumentException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("attrSpec"));
    }
  }

  @Test
  public void anAllowedAttrSpecWithoutAnActiveSpecRowIsAnIllegalArgument() {
    flagOn();
    targets.when(() -> CustomFieldTargets.spec("sales-order")).thenReturn(null);

    try {
      handler.readPredicates(request("GET", attrSpec("sales-order"), null));
      fail("expected an IllegalArgumentException");
    } catch (IllegalArgumentException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("attrSpec"));
    }
  }

  // --- one record's custom fields and valueCount ------------------------------------------------

  private static final NeoResponse RECORD = NeoResponse.ok(new JSONObject());

  private static Map<String, String> recordRead(String spec, String recordId) {
    Map<String, String> params = new HashMap<>();
    if (spec != null) {
      params.put("attrSpec", spec);
    }
    params.put("attrRecord", recordId);
    return params;
  }

  private static NeoContext crud(String method, Map<String, String> params, String recordId, NeoResponse previous) {
    return NeoContext.builder().specName("attribute-definition").entityName("attributeDefinition")
        .httpMethod(method).endpointType(NeoEndpointType.CRUD).queryParams(params).recordId(recordId)
        .previousResult(previous).build();
  }

  @Test
  public void aListReadWithAttrRecordAnswersTheRecordInsteadOfTheDefinitionList() {
    flagOn();
    Map<String, String> params = recordRead("sales-order", "REC1");
    try (MockedStatic<AttributeRecordValues> values = mockStatic(AttributeRecordValues.class, CALLS_REAL_METHODS)) {
      values.when(() -> AttributeRecordValues.read(any())).thenReturn(RECORD);

      assertSame(RECORD, handler.handle(request("GET", params, null)));
    }
  }

  @Test
  public void aRecordReadWithoutTheWindowStillGoesToTheRecordReadWhichRefusesTheOrphan() {
    flagOn();
    Map<String, String> params = recordRead(null, "REC1");
    try (MockedStatic<AttributeRecordValues> values = mockStatic(AttributeRecordValues.class, CALLS_REAL_METHODS)) {
      values.when(() -> AttributeRecordValues.read(any())).thenReturn(RECORD);

      assertSame(RECORD, handler.handle(request("GET", params, null)));
    }
  }

  @Test
  public void aRecordReadOnAWindowThatDoesNotAcceptCustomFieldsIsRefusedWith400BeforeTheRecordIsRead()
      throws Exception {
    flagOn();
    try (MockedStatic<AttributeRecordValues> values = mockStatic(AttributeRecordValues.class, CALLS_REAL_METHODS)) {
      NeoResponse response = handler.handle(request("GET", recordRead("bank-statement", "REC1"), null));

      assertEquals(400, response.getHttpStatus());
      assertEquals("custom_fields_window_not_allowed", errorCode(response));
      values.verify(() -> AttributeRecordValues.read(any()), never());
    }
  }

  @Test
  public void aRecordReadIsOnlyAGetOfTheList() {
    flagOn();
    Map<String, String> params = recordRead("sales-order", "REC1");
    try (MockedStatic<AttributeRecordValues> values = mockStatic(AttributeRecordValues.class, CALLS_REAL_METHODS)) {
      assertNull(handler.handle(request("POST", params, null)));
      assertNull(handler.handle(NeoContext.builder().specName("attribute-definition")
          .entityName("attributeDefinition").httpMethod("GET").queryParams(params).recordId("DEF1").build()));
      values.verify(() -> AttributeRecordValues.read(any()), never());
    }
  }

  @Test
  public void aFlagOffRecordReadIsRefusedLikeEverythingElse() {
    flagOff();

    assertSame(DISABLED, handler.handle(request("GET", recordRead("sales-order", "REC1"), null)));
  }

  @Test
  public void everyDefinitionReadGetsItsValueCount() {
    NeoResponse previous = NeoResponse.ok(new JSONObject());
    NeoResponse counted = NeoResponse.ok(new JSONObject());
    try (MockedStatic<AttributeDefinitionValueCount> count = mockStatic(AttributeDefinitionValueCount.class)) {
      count.when(() -> AttributeDefinitionValueCount.attach(previous)).thenReturn(counted);

      assertSame("a list", counted, handler.afterHandle(crud("GET", attrSpec("sales-order"), null, previous)));
      assertSame("a read by id", counted, handler.afterHandle(crud("GET", null, "DEF1", previous)));
      assertSame("a list without parameters", counted, handler.afterHandle(crud("GET", null, null, previous)));
    }
  }

  @Test
  public void aRecordReadKeepsItsAnswerUntouched() {
    try (MockedStatic<AttributeDefinitionValueCount> count = mockStatic(AttributeDefinitionValueCount.class)) {
      assertNull(handler.afterHandle(crud("GET", recordRead("sales-order", "REC1"), null, RECORD)));

      count.verify(() -> AttributeDefinitionValueCount.attach(any()), never());
    }
  }

  @Test
  public void writesAndNonCrudEndpointsGetNoValueCount() {
    try (MockedStatic<AttributeDefinitionValueCount> count = mockStatic(AttributeDefinitionValueCount.class)) {
      assertNull(handler.afterHandle(crud("POST", null, null, RECORD)));
      assertNull(handler.afterHandle(crud("DELETE", null, "DEF1", RECORD)));
      assertNull(handler.afterHandle(null));
      assertNull(handler.afterHandle(NeoContext.builder().specName("attribute-definition")
          .entityName("attributeDefinition").httpMethod("GET").endpointType(NeoEndpointType.ACTION).build()));

      count.verify(() -> AttributeDefinitionValueCount.attach(any()), never());
    }
  }

  @Test
  public void theWindowsListIsNotCountedEither() throws Exception {
    Map<String, String> params = new HashMap<>();
    params.put("attributeTargets", "true");
    targets.when(CustomFieldTargets::allowedSpecs).thenReturn(List.of());
    try (MockedStatic<AttributeDefinitionValueCount> count = mockStatic(AttributeDefinitionValueCount.class)) {
      NeoResponse response = handler.afterHandle(crud("GET", params, null, RECORD));

      assertEquals(0, response.getBody().getJSONObject("response").getJSONArray("data").length());
      count.verify(() -> AttributeDefinitionValueCount.attach(any()), never());
    }
  }
}
