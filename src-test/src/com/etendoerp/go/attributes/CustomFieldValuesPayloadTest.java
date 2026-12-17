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
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.hibernate.Session;
import org.hibernate.query.Query;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.openbravo.base.model.Entity;
import org.openbravo.base.model.Property;
import org.openbravo.base.structure.BaseOBObject;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.datamodel.Table;

import com.etendoerp.go.schemaforge.NeoContext;
import com.etendoerp.go.schemaforge.NeoResponse;
import com.etendoerp.go.schemaforge.data.ETGOAttrDef;
import com.etendoerp.go.schemaforge.data.SFEntity;
import com.etendoerp.go.schemaforge.data.SFSpec;

/**
 * The custom fields a REST response carries for the public API: the definitions of the window (even on an empty
 * page), the values and version of each row (active values of active definitions only), and the version itself,
 * which changes exactly when a value or the set of active definitions changes, and whether each row's values can be
 * written now under its window's lock rule ({@code _customFieldsEditable}). The DAL is mocked.
 *
 * @covers com.etendoerp.go.attributes.CustomFieldValuesPayload
 */
public class CustomFieldValuesPayloadTest {

  private static final String RECORD = "RRRRRRRRRRRRRRRRRRRRRRRRRRRRRRRR";
  private static final String ACTIVE = "D1";
  private static final String INACTIVE = "D2";

  private final SFSpec spec = mock(SFSpec.class);
  private final Session session = mock(Session.class);
  private final OBDal dal = mock(OBDal.class);
  private Query<ETGOAttrDef> definitionsQuery;
  private Query<BaseOBObject> valuesQuery;

  private MockedStatic<CustomFieldTargets> targets;
  private MockedStatic<CustomFieldsFlag> flag;
  private MockedStatic<OBContext> obContext;
  private MockedStatic<OBDal> obDal;
  private MockedStatic<AttributeGridPayload> grid;

  @Before
  @SuppressWarnings("unchecked")
  public void wire() throws Exception {
    when(spec.getId()).thenReturn("SPEC");
    when(spec.getName()).thenReturn("sales-order");
    definitionsQuery = mock(Query.class);
    valuesQuery = mock(Query.class);
    when(session.createQuery(anyString(), eq(ETGOAttrDef.class))).thenReturn(definitionsQuery);
    when(session.createQuery(anyString(), eq(BaseOBObject.class))).thenReturn(valuesQuery);
    when(valuesQuery.list()).thenReturn(List.of());
    List<ETGOAttrDef> definitions = List.of(definition(ACTIVE, true), definition(INACTIVE, false));
    when(definitionsQuery.list()).thenReturn(definitions);

    OBContext context = mock(OBContext.class);
    when(context.getReadableClients()).thenReturn(new String[] { "C" });
    when(context.getReadableOrganizations()).thenReturn(new String[] { "O" });
    when(dal.getSession()).thenReturn(session);

    targets = mockStatic(CustomFieldTargets.class);
    flag = mockStatic(CustomFieldsFlag.class);
    obContext = mockStatic(OBContext.class);
    obDal = mockStatic(OBDal.class);
    grid = mockStatic(AttributeGridPayload.class);
    targets.when(() -> CustomFieldTargets.isHeaderRequest(any())).thenReturn(true);
    // A window without a lock rule: the editable flag needs no record read here.
    targets.when(() -> CustomFieldTargets.lock(anyString())).thenReturn(CustomFieldLock.NONE);
    flag.when(CustomFieldsFlag::isEnabled).thenReturn(true);
    obContext.when(OBContext::getOBContext).thenReturn(context);
    obDal.when(OBDal::getInstance).thenReturn(dal);
    grid.when(() -> AttributeGridPayload.definitions(anyList())).thenAnswer(inv -> {
      JSONArray json = new JSONArray();
      for (Object definition : (List<?>) inv.getArgument(0)) {
        json.put(new JSONObject().put("id", ((ETGOAttrDef) definition).getId()));
      }
      return json;
    });
    grid.when(() -> AttributeGridPayload.enumOptions(anyList(), anyList(), anyList())).thenReturn(Map.of());
  }

  @After
  public void release() {
    targets.close();
    flag.close();
    obContext.close();
    obDal.close();
    grid.close();
  }

  private static ETGOAttrDef definition(String id, boolean active) {
    ETGOAttrDef definition = mock(ETGOAttrDef.class);
    when(definition.getId()).thenReturn(id);
    when(definition.isActive()).thenReturn(active);
    when(definition.getDataType()).thenReturn("T");
    return definition;
  }

  private static BaseOBObject value(String id, String definitionId, String text, long updated) {
    BaseOBObject value = mock(BaseOBObject.class);
    ETGOAttrDef definition = mock(ETGOAttrDef.class);
    when(definition.getId()).thenReturn(definitionId);
    when(value.getId()).thenReturn(id);
    when(value.get("updated")).thenReturn(new Date(updated));
    when(value.get("recordId")).thenReturn(RECORD);
    when(value.get("attributeDefinition")).thenReturn(definition);
    when(value.get("textValue")).thenReturn(text);
    return value;
  }

  private NeoContext asked() {
    SFEntity entity = mock(SFEntity.class);
    when(entity.getETGOSFSpec()).thenReturn(spec);
    Map<String, String> params = new HashMap<>();
    params.put(CustomFieldValuesPayload.REQUEST_PARAMETER, "true");
    return NeoContext.builder().specName("sales-order").entityName("header").httpMethod("GET")
        .queryParams(params).sfEntity(entity).build();
  }

  private static NeoResponse page(JSONArray rows) throws Exception {
    return NeoResponse.ok(new JSONObject().put("response", new JSONObject().put("data", rows)));
  }

  private static NeoResponse oneRecordPage() throws Exception {
    return page(new JSONArray().put(new JSONObject().put("id", RECORD)));
  }

  private static JSONObject firstRow(NeoResponse response) throws Exception {
    return response.getBody().getJSONObject("response").getJSONArray("data").getJSONObject(0);
  }

  private static Property column(String columnName, String propertyName) {
    Property property = mock(Property.class);
    when(property.getColumnName()).thenReturn(columnName);
    when(property.getName()).thenReturn(propertyName);
    return property;
  }

  /** A DAL entity named {@code Order} with the given columns (DocStatus / Processed or neither). */
  private static Entity orderEntity(boolean withDocStatus, boolean withProcessed) {
    List<Property> properties = new ArrayList<>();
    properties.add(column("C_Order_ID", "id"));
    if (withDocStatus) {
      properties.add(column("DocStatus", "documentStatus"));
    }
    if (withProcessed) {
      properties.add(column("Processed", "processed"));
    }
    Entity entity = mock(Entity.class);
    when(entity.getName()).thenReturn("Order");
    when(entity.getProperties()).thenReturn(properties);
    return entity;
  }

  private static BaseOBObject mockRecord(Entity entity, String docStatus, Boolean processed) {
    BaseOBObject mockRecord = mock(BaseOBObject.class);
    when(mockRecord.getEntity()).thenReturn(entity);
    when(mockRecord.get("documentStatus")).thenReturn(docStatus);
    when(mockRecord.get("processed")).thenReturn(processed);
    return mockRecord;
  }

  /**
   * Runs attach on a one-record page of a window with the given lock rule, whose table maps to {@code entity} and whose
   * record reads as {@code stored} ({@code null}: unreadable), and returns the row's editable flag. The resolver is a
   * partial mock: only {@code entity(Table)} is stubbed, {@code isEditable} runs for real.
   */
  private boolean editableFlag(CustomFieldLock lock, Entity entity, BaseOBObject stored) throws Exception {
    Table table = mock(Table.class);
    targets.when(() -> CustomFieldTargets.lock(anyString())).thenReturn(lock);
    targets.when(() -> CustomFieldTargets.table(spec)).thenReturn(table);
    when(dal.get("Order", RECORD)).thenReturn(stored);
    NeoResponse response = oneRecordPage();
    try (MockedStatic<AttributeTargetResolver> resolver = mockStatic(AttributeTargetResolver.class,
        CALLS_REAL_METHODS)) {
      resolver.when(() -> AttributeTargetResolver.entity(table)).thenReturn(entity);
      CustomFieldValuesPayload.attach(asked(), response);
    }
    verify(dal).get("Order", RECORD);
    return firstRow(response).getBoolean(CustomFieldValuesPayload.FIELD_EDITABLE);
  }

  // --- attach -----------------------------------------------------------------------------------------

  @Test
  public void anEmptyPageStillCarriesEveryDefinitionOfTheWindow() throws Exception {
    NeoResponse response = page(new JSONArray());

    assertSame(response, CustomFieldValuesPayload.attach(asked(), response));

    JSONObject payload = response.getBody().getJSONObject("response")
        .getJSONObject(CustomFieldValuesPayload.FIELD_DEFINITIONS);
    assertEquals("sales-order", payload.getString("spec"));
    JSONArray definitions = payload.getJSONArray("definitions");
    assertEquals(2, definitions.length());
    assertEquals(ACTIVE, definitions.getJSONObject(0).getString("id"));
    assertTrue(definitions.getJSONObject(0).getBoolean("active"));
    assertEquals(INACTIVE, definitions.getJSONObject(1).getString("id"));
    assertFalse(definitions.getJSONObject(1).getBoolean("active"));
    verify(session, never()).createQuery(anyString(), eq(BaseOBObject.class));
  }

  @Test
  @SuppressWarnings("unchecked")
  public void aRowCarriesOnlyActiveValuesOfActiveDefinitionsAndItsVersion() throws Exception {
    BaseOBObject red = value("V1", ACTIVE, "red", 1000L);
    when(valuesQuery.list()).thenReturn(List.of(red));
    NeoResponse response = page(new JSONArray().put(new JSONObject().put("id", RECORD)));

    CustomFieldValuesPayload.attach(asked(), response);

    ArgumentCaptor<String> hql = ArgumentCaptor.forClass(String.class);
    verify(session).createQuery(hql.capture(), eq(BaseOBObject.class));
    assertTrue(hql.getValue(), hql.getValue().contains("v.active = true"));
    ArgumentCaptor<java.util.Collection<?>> definitionIds = ArgumentCaptor.forClass(java.util.Collection.class);
    verify(valuesQuery).setParameterList(eq("definitions"), definitionIds.capture());
    assertEquals("an inactive definition's values are never read", List.of(ACTIVE),
        new ArrayList<>(definitionIds.getValue()));

    JSONObject row = response.getBody().getJSONObject("response").getJSONArray("data").getJSONObject(0);
    JSONObject fields = row.getJSONObject(CustomFieldValuesPayload.FIELD_VALUES);
    assertEquals("red", fields.getString(ACTIVE));
    assertFalse(fields.has(INACTIVE));
    assertEquals(CustomFieldValuesPayload.version(List.of(ACTIVE), Map.of(ACTIVE, red)),
        row.getString(CustomFieldValuesPayload.FIELD_VERSION));
  }

  @Test
  public void currentVersionIsTheVersionTheRowCarries() throws Exception {
    BaseOBObject red = value("V1", ACTIVE, "red", 1000L);
    when(valuesQuery.list()).thenReturn(List.of(red));
    NeoResponse response = page(new JSONArray().put(new JSONObject().put("id", RECORD)));
    CustomFieldValuesPayload.attach(asked(), response);
    String carried = response.getBody().getJSONObject("response").getJSONArray("data").getJSONObject(0)
        .getString(CustomFieldValuesPayload.FIELD_VERSION);

    assertEquals(carried, CustomFieldValuesPayload.currentVersion(spec, RECORD));
  }

  @Test
  public void withTheFlagOffTheResponseIsLeftUntouched() throws Exception {
    flag.when(CustomFieldsFlag::isEnabled).thenReturn(false);
    NeoResponse response = page(new JSONArray().put(new JSONObject().put("id", RECORD)));
    String before = response.getBody().toString();

    assertSame(response, CustomFieldValuesPayload.attach(asked(), response));
    assertEquals(before, response.getBody().toString());
    obDal.verifyNoInteractions();
  }

  // --- _customFieldsEditable (ETP-6747) ---------------------------------------------------------------

  @Test
  public void aWindowWithoutALockRuleIsEditableWithoutReadingTheRecord() throws Exception {
    NeoResponse response = oneRecordPage();

    CustomFieldValuesPayload.attach(asked(), response);

    assertTrue(firstRow(response).getBoolean(CustomFieldValuesPayload.FIELD_EDITABLE));
    verify(dal, never()).get(anyString(), any());
    targets.verify(() -> CustomFieldTargets.table(any()), never());
  }

  @Test
  public void aDraftDocumentIsEditable() throws Exception {
    Entity entity = orderEntity(true, true);

    assertTrue(editableFlag(CustomFieldLock.DOCUMENT, entity, mockRecord(entity, "DR", false)));
  }

  @Test
  public void aCompletedDocumentIsNotEditable() throws Exception {
    Entity entity = orderEntity(true, true);

    assertFalse(editableFlag(CustomFieldLock.DOCUMENT, entity, mockRecord(entity, "CO", true)));
  }

  @Test
  public void aProcessedRecordIsNotEditableUnderTheProcessedRule() throws Exception {
    Entity entity = orderEntity(false, true);

    assertFalse(editableFlag(CustomFieldLock.PROCESSED, entity, mockRecord(entity, null, true)));
  }

  @Test
  public void anUnprocessedRecordIsEditableUnderTheProcessedRule() throws Exception {
    Entity entity = orderEntity(false, true);

    assertTrue(editableFlag(CustomFieldLock.PROCESSED, entity, mockRecord(entity, null, false)));
  }

  @Test
  public void theProcessedRuleOnATableWithoutAProcessedColumnIsNotEditable() throws Exception {
    Entity entity = orderEntity(false, false);

    assertFalse(editableFlag(CustomFieldLock.PROCESSED, entity, mockRecord(entity, null, null)));
  }

  @Test
  public void aRecordThatCannotBeReadIsNotEditable() throws Exception {
    assertFalse(editableFlag(CustomFieldLock.DOCUMENT, orderEntity(true, true), null));
  }

  @Test
  public void theRecordAWriteEchoesBackAlsoCarriesTheEditableFlag() throws Exception {
    // A write echo is response.data as one object (CustomFieldsWriteContributor calls attach with it).
    JSONObject echoed = new JSONObject().put("id", RECORD);
    NeoResponse response = NeoResponse.ok(new JSONObject().put("response", new JSONObject().put("data", echoed)));
    Entity entity = orderEntity(true, true);
    Table table = mock(Table.class);
    targets.when(() -> CustomFieldTargets.lock(anyString())).thenReturn(CustomFieldLock.DOCUMENT);
    targets.when(() -> CustomFieldTargets.table(spec)).thenReturn(table);
    BaseOBObject draft = mockRecord(entity, "DR", false);
    when(dal.get("Order", RECORD)).thenReturn(draft);

    try (MockedStatic<AttributeTargetResolver> resolver = mockStatic(AttributeTargetResolver.class,
        CALLS_REAL_METHODS)) {
      resolver.when(() -> AttributeTargetResolver.entity(table)).thenReturn(entity);
      CustomFieldValuesPayload.attach(asked(), response);
    }

    assertTrue(echoed.getBoolean(CustomFieldValuesPayload.FIELD_EDITABLE));
    verify(dal, times(1)).get("Order", RECORD);
  }

  // --- version ----------------------------------------------------------------------------------------

  @Test
  public void theVersionDoesNotDependOnTheOrderOfDefinitionsOrValues() {
    BaseOBObject a = value("V1", "A", "x", 1000L);
    BaseOBObject b = value("V2", "B", "y", 2000L);
    Map<String, BaseOBObject> ab = new LinkedHashMap<>();
    ab.put("A", a);
    ab.put("B", b);
    Map<String, BaseOBObject> ba = new LinkedHashMap<>();
    ba.put("B", b);
    ba.put("A", a);

    String version = CustomFieldValuesPayload.version(List.of("A", "B"), ab);

    assertEquals(version, CustomFieldValuesPayload.version(List.of("B", "A"), ba));
    assertEquals(22, version.length());
    assertTrue(version, version.matches("[A-Za-z0-9_-]{22}"));
  }

  @Test
  public void theVersionChangesWhenAValueIsCreatedUpdatedOrDeleted() {
    List<String> definitions = List.of("A", "B");
    String none = CustomFieldValuesPayload.version(definitions, Map.of());
    String created = CustomFieldValuesPayload.version(definitions, Map.of("A", value("V1", "A", "x", 1000L)));
    String updated = CustomFieldValuesPayload.version(definitions, Map.of("A", value("V1", "A", "y", 2000L)));
    String recreated = CustomFieldValuesPayload.version(definitions, Map.of("A", value("V9", "A", "x", 1000L)));
    String second = CustomFieldValuesPayload.version(definitions,
        Map.of("A", value("V1", "A", "y", 2000L), "B", value("V2", "B", "z", 3000L)));

    assertNotEquals("created", none, created);
    assertNotEquals("updated", created, updated);
    assertNotEquals("deleted and created again", created, recreated);
    assertNotEquals("another value created", updated, second);
    assertEquals("deleted again", none, CustomFieldValuesPayload.version(definitions, Map.of()));
  }

  @Test
  public void theVersionChangesWhenADefinitionIsActivatedOrDeactivated() {
    String one = CustomFieldValuesPayload.version(List.of("A"), Map.of());
    String two = CustomFieldValuesPayload.version(List.of("A", "B"), Map.of());

    assertNotEquals("activated", one, two);
    assertEquals("deactivated again", one, CustomFieldValuesPayload.version(List.of("A"), Map.of()));
  }

  // --- matchesWindowWithoutDefinitions ----------------------------------------------------------------

  @Test
  public void aWindowWithoutActiveDefinitionsMatchesOnlyTheEmptyVersion() {
    List<ETGOAttrDef> onlyInactive = List.of(definition(INACTIVE, false));
    when(definitionsQuery.list()).thenReturn(onlyInactive);
    String empty = CustomFieldValuesPayload.version(List.of(), Map.of());

    assertTrue(CustomFieldValuesPayload.matchesWindowWithoutDefinitions(spec, empty));
    assertFalse("a version read while a definition was active",
        CustomFieldValuesPayload.matchesWindowWithoutDefinitions(spec,
            CustomFieldValuesPayload.version(List.of(INACTIVE), Map.of())));
    assertFalse(CustomFieldValuesPayload.matchesWindowWithoutDefinitions(spec, null));
  }

  @Test
  public void aWindowWithAnActiveDefinitionNeverMatches() {
    assertFalse(CustomFieldValuesPayload.matchesWindowWithoutDefinitions(spec,
        CustomFieldValuesPayload.version(List.of(), Map.of())));
  }

  @Test
  public void theVersionIgnoresTheValueTextItself() {
    assertEquals(CustomFieldValuesPayload.version(List.of("A"), Map.of("A", value("V1", "A", "x", 1000L))),
        CustomFieldValuesPayload.version(List.of("A"), Map.of("A", value("V1", "A", "other", 1000L))));
  }
}
